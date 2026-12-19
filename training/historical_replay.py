"""Bounded immediate-parent TRAIN replay with frozen provenance and persistent Adam."""

import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("prepare", "run"):
        command = commands.add_parser(name)
        command.add_argument("--run", type=Path, required=True)
        if name == "prepare":
            command.add_argument("--source", type=Path, required=True)
            command.add_argument("--games-per-source-round", type=int, default=32)
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute historical_replay.py by file path.")
    sys.dont_write_bytecode = True
    sys.path.insert(0, str(args.run.absolute() / "runtime"))

from neural.self_play_cache import integer, require
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.data import GameTargets, ReplayData
from training.experiment import (
    attempt, collect, completed, load, parity, publish, read_collection, request_for,
    seal_snapshot, snapshot_path, status,
)


SCHEMA = "jreferee-historical-train-replay-v1"
CONTRACT = {
    "selection": "ROUND_STRATIFIED_SHA256_V1", "source": "IMMEDIATE_PARENT_FRESH_TRAIN",
    "targets": "ORIGINAL_FROZEN_LABELS", "uses_per_game": 2,
    "historical_validation_payloads_opened": 0, "evaluation_payloads_opened": 0,
}
PAYLOADS = (
    "manifest.json", "request.json", "movement-specification.json",
    "value-specification.json", "positions.jsonl", "history.json",
)


def reference_runner(run, plan, settings):
    root = run / "fixed-reference"
    declaration = completed(root)
    require(declaration is not None and declaration.name == "reference.json",
            "Prepare the fixed deployment reference first")
    saved = read_json(declaration)
    path = relative_file(root, "reference_compare.py")
    require(saved["runner"] == receipt(path), "Frozen comparison runner changed")
    spec = importlib.util.spec_from_file_location("historical_reference", path)
    require(spec is not None and spec.loader is not None, "Missing frozen comparison runner")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    require(module.read_reference(run, plan, settings)[1] == saved, "Fixed reference readback differs")
    module.checked_ledger(plan)
    return module, declaration, saved


def selected_rows(plan, collections, count, protocol):
    selected = []
    require(len(collections) == plan["settings"]["rounds"], "Incomplete source collections")
    for assigned, collection in zip(plan["rounds"], collections):
        number = assigned["round"]
        require(collection["schema"] == plan["schema"] and collection["complete"] is True
                and collection["round"] == number and collection["protocol_sha256"] == protocol
                and collection["historical_payloads_opened"] is False
                and collection["evaluation_games_opened"] is False
                and [{"seed": row["seed"], "split": row["split"]} for row in collection["games"]]
                == assigned["games"], "Source collection differs from its assigned fresh games")
        training = [row for row in collection["games"] if row["split"] == "TRAIN"]
        require(len(training) == plan["settings"]["train_games"] and len(training) >= count,
                "Insufficient source TRAIN games")
        ranked = sorted(training, key=lambda row: hashlib.sha256(
            f"{SCHEMA}:{protocol}:{number}:{row['seed']}".encode("ascii")).digest())
        selected.extend({"source_round": number, **row} for row in ranked[:count])
    require(len({row["seed"] for row in selected}) == len(selected), "Duplicate historical seed")
    return selected


def schedule(rows, rounds, count):
    integer(rounds, 2, 12, "historical replay rounds")
    integer(count, 1, 32, "games per source round")
    require(len(rows) == rounds * count
            and [row["source_round"] for row in rows] == [
                number for number in range(1, rounds + 1) for _ in range(count)],
            "Historical source strata differ")
    pool = [rows[number * count + index]["seed"] for index in range(count) for number in range(rounds)]
    require(len(set(pool)) == len(pool), "Duplicate historical schedule member")
    return [
        {"round": number + 1, "seeds": [
            pool[(number * 2 * count + index) % len(pool)] for index in range(2 * count)]}
        for number in range(rounds)
    ]


def check_settings(settings, count):
    integer(settings.rounds, 2, 12, "historical replay rounds")
    integer(count, 1, 32, "games per source round")
    require(settings.epochs == 1 and 2 * count <= settings.train_games,
            "Historical replay requires one epoch and at most one historical game per fresh game")
    require(settings.train_games * min(settings.rounds, settings.replay_rounds)
            + settings.validation_games + 2 * count <= 1024,
            "Scheduled historical replay exceeds the Java export dataset bound")


def source_evidence(run, saved, directory):
    source = read_json(directory / "source/protocol.json", saved["source"]["protocol"])
    collections = [read_json(directory / f"source/collection-{number:04d}.json")
                   for number in range(1, source["settings"]["rounds"] + 1)]
    selected = selected_rows(source, collections, saved["games_per_source_round"],
                             saved["source"]["protocol"]["sha256"])
    require(selected == [row["origin"] for row in saved["games"]], "Historical selection changed")
    require(saved["schedule"] == schedule(selected, source["settings"]["rounds"],
                                           saved["games_per_source_round"]), "Historical schedule changed")
    for collection in collections:
        number = collection["round"]
        path = directory / f"source/snapshot-{number - 1:04d}.json"
        snapshot = read_json(path, collection["parent_snapshot"])
        require(snapshot["schema"] == source["schema"] and snapshot["round"] == number - 1
                and snapshot["protocol_sha256"] == saved["source"]["protocol"]["sha256"],
                "Historical producer snapshot differs")
        require(snapshot["inference_identities"] == collection["producer"]
                and snapshot["java_parity_verified"] is True, "Historical producer identity differs")
    final = directory / f"source/snapshot-{source['settings']['rounds']:04d}.json"
    require(receipt(final) == saved["source"]["final_snapshot"], "Historical source endpoint changed")
    parent = read_json(run / "protocol.json")["parent"]
    require(parent == {
        "protocol_sha256": saved["source"]["protocol"]["sha256"],
        "round": source["settings"]["rounds"], "snapshot": saved["source"]["final_snapshot"],
    }, "Historical source must be the immediate learner parent")
    return source


def read_history(run, plan, settings):
    root = run / "historical-replay"
    path = completed(root)
    require(path is not None and path.name == "replay.json", "Prepare historical TRAIN replay before learning")
    saved = read_json(path)
    require(saved["schema"] == SCHEMA and saved["contract"] == CONTRACT
            and saved["protocol_sha256"] == receipt(run / "protocol.json")["sha256"]
            and saved["runner"] == receipt(root / "historical_replay.py") == receipt(Path(__file__).resolve())
            and saved["preparation_training_performed"] is False and saved["preparation_games_played"] == 0
            and saved["preparation_seed_ledger_modified"] is False, "Historical replay declaration or runner changed")
    initial, _ = snapshot_path(run, 0)
    require(saved["initial_snapshot"] == receipt(initial / "snapshot.json"), "Initial learner changed")
    for name, pin in saved["evidence"].items():
        require(receipt(relative_file(path.parent, name)) == pin, "Historical evidence changed: " + name)
    expected = {"source/protocol.json"} | {
        f"source/{kind}-{number:04d}.json"
        for kind, numbers in (("snapshot", range(settings.rounds + 1)), ("collection", range(1, settings.rounds + 1)))
        for number in numbers
    }
    require(set(saved["evidence"]) == expected, "Historical evidence inventory differs")
    source = source_evidence(run, saved, path.parent)
    require(source["settings"] == plan["settings"], "Historical replay requires unchanged base settings")
    check_settings(settings, saved["games_per_source_round"])
    module, declaration, reference = reference_runner(run, plan, settings)
    require(saved["fixed_reference"] == receipt(declaration)
            and saved["reference_package"] == reference["package"], "Historical replay comparison reference changed")
    return path, saved, module


def train_game(path, expected):
    manifest = read_json(path / "manifest.json")
    require(expected["split"] == manifest["split"] == "TRAIN"
            and read_json(path / "request.json", manifest["files"]["request.json"]) == expected,
            "Historical replay accepts only the assigned TRAIN request")
    return GameTargets(path, expected)


def checked_game(directory, row, source):
    path = relative_file(directory, row["file"])
    require(path.name == "manifest.json" and receipt(path) == row["origin"]["receipt"],
            "Historical game publication changed")
    game = train_game(path.parent, row["request"])
    require(game.split == "TRAIN" and game.protocol == row["request"]["protocol_sha256"]
            == receipt(directory / "source/protocol.json")["sha256"]
            and str(game.seed) == row["origin"]["seed"] and game.round == row["origin"]["source_round"]
            and len(game.offsets) == row["positions"] and sum(game.policy_counts) == row["policy_roots"]
            and game.game_ender == source["game_ender"], "Historical game identity or counts differ")
    require({member.name for member in path.parent.iterdir()} == set(PAYLOADS),
            "Unexpected historical payload inventory")
    return game


def prepare(run, source, count=32):
    run, source = (Path(path).absolute() for path in (run, source))
    a, b = run.resolve(), source.resolve()
    require(a != b and a not in b.parents and b not in a.parents, "Keep campaigns in separate directories")
    integer(count, 1, 32, "games per source round")
    require(receipt(run / ".run.lock")["bytes"] == receipt(source / ".run.lock")["bytes"] == 1,
            "Missing existing campaign lock")
    with locked(run / ".run.lock"):
        plan, settings = load(run)
        reference, declaration, ref = reference_runner(run, plan, settings)
        root = run / "historical-replay"
        if completed(root) is not None:
            path, saved, _ = read_history(run, plan, settings)
            require(saved["source"]["directory"] == str(source) and saved["games_per_source_round"] == count,
                    "A different historical replay contract is already frozen")
            source_plan = read_json(path.parent / "source/protocol.json")
            for row in saved["games"]:
                checked_game(path.parent, row, source_plan)
            return saved
        require(not any((run / "rounds").iterdir()) and not (run / "comparison.json").exists()
                and all(path.name == "0000" for path in (run / "snapshots").iterdir()),
                "Declare historical replay before any new training collection")
        check_settings(settings, count)
        with locked(source / ".run.lock"):
            source_plan, source_settings = load(source)
            source_pin = receipt(source / "protocol.json")
            final, final_meta = snapshot_path(source, source_settings.rounds)
            require(settings == source_settings and plan["parent"] == {
                "protocol_sha256": source_pin["sha256"], "round": source_settings.rounds,
                "snapshot": receipt(final / "snapshot.json"),
            }, "Expected the unchanged immediate-parent learner")
            require(all(plan[name] == source_plan[name] for name in
                        ("java", "java_receipt", "classpath", "python_environment"))
                    and plan["seeds"]["ledger"] == source_plan["seeds"]["ledger"]
                    and int(plan["seeds"]["first"]) > int(source_plan["seeds"]["last"]),
                    "Historical continuation runtime or seed lineage differs")
            reference.checked_ledger(source_plan)
            require(plan["policy_initialization"] == plan["value_initialization"] == "PARENT_LEARNER",
                    "Historical replay requires carried learner and Adam state")
            initial, initial_meta = snapshot_path(run, 0)
            require(initial_meta["inference_identities"] == final_meta["inference_identities"]
                    and initial_meta["files"]["policy.pt"] == final_meta["files"]["policy.pt"]
                    and "optimizer.pt" in initial_meta["files"], "Initial learner or optimizer differs")
            initialization = read_json(initial / "training.json", initial_meta["files"]["training.json"])
            require(initialization["schema"] == "jreferee-bootstrap-initialization-v1"
                    and initialization["complete"] is True and initialization["parent"] == plan["parent"]
                    and initialization["optimizer_carried_forward"] is True
                    and initialization["weights_changed"] is False and initialization["training_performed"] is False,
                    "Expected the frozen carried-Adam initialization")
            for name in ("policy.pt", "value.pt", "optimizer.pt"):
                require(receipt(run / "assets/learner" / name) == final_meta["files"][name],
                        "Copied parent checkpoint differs: " + name)
            work = attempt(root)
            runner = root / "historical_replay.py"
            if runner.exists():
                require(receipt(runner) == receipt(Path(__file__).resolve()), "Preserve the existing frozen runner")
            else:
                freeze(Path(__file__).resolve(), runner)
            evidence, producers, collections = {}, {}, []

            def copy(path, name):
                target = relative_file(work, name)
                target.parent.mkdir(parents=True, exist_ok=True)
                evidence[name] = freeze(path, target)

            copy(source / "protocol.json", "source/protocol.json")
            for number in range(settings.rounds + 1):
                producer, _ = snapshot_path(source, number)
                producers[number] = producer
                copy(producer / "snapshot.json", f"source/snapshot-{number:04d}.json")
                if number:
                    path = source / f"rounds/{number:04d}/collection.json"
                    copy(path, f"source/collection-{number:04d}.json")
                    collections.append(read_json(path, evidence[f"source/collection-{number:04d}.json"]))
            selected = selected_rows(source_plan, collections, count, source_pin["sha256"])
            rows = []
            for origin in selected:
                number, seed = origin["source_round"], origin["seed"]
                path = relative_file(source, origin["file"])
                require(completed(source / f"rounds/{number:04d}/games/{seed}") == path
                        and receipt(path) == origin["receipt"], "Source TRAIN publication differs")
                expected = request_for(source, source_plan, settings, number,
                                       {"seed": seed, "split": "TRAIN"}, producers[number - 1])
                game = train_game(path.parent, expected)
                directory = work / "games" / seed
                directory.mkdir(parents=True)
                for name in PAYLOADS:
                    expected_pin = game.pin if name == "manifest.json" else game.manifest["files"][name]
                    require(freeze(relative_file(path.parent, name), directory / name) == expected_pin,
                            "Historical TRAIN copy differs")
                row = {
                    "origin": origin, "file": f"games/{seed}/manifest.json", "request": expected,
                    "positions": len(game.offsets), "policy_roots": sum(game.policy_counts),
                }
                checked_game(work, row, source_plan)
                rows.append(row)
                print(f"[HISTORY] Preserved {len(rows)}/{len(selected)} TRAIN games", flush=True)
            load(source)
            saved = {
                "schema": SCHEMA, "protocol_sha256": receipt(run / "protocol.json")["sha256"],
                "initial_snapshot": receipt(initial / "snapshot.json"), "runner": receipt(runner),
                "source": {"directory": str(source), "protocol": source_pin,
                           "final_snapshot": receipt(final / "snapshot.json")},
                "contract": CONTRACT, "games_per_source_round": count,
                "schedule": schedule(selected, settings.rounds, count), "games": rows, "evidence": evidence,
                "fixed_reference": receipt(declaration), "reference_package": ref["package"],
                "preparation_training_performed": False, "preparation_games_played": 0,
                "preparation_seed_ledger_modified": False,
            }
            source_evidence(run, saved, work)
            load(run)
            require(reference.read_reference(run, plan, settings)[1] == ref, "Fixed reference changed")
            write_json(work / "replay.json", saved)
            publish(root, work / "replay.json")
            require(read_history(run, plan, settings)[1] == saved, "Historical replay readback differs")
            return saved


class HistoricalReplay(ReplayData):
    def __init__(self, games, historical, round_number, settings, anchor_hash, source_protocol):
        super().__init__(games, round_number, settings, anchor_hash)
        require(historical and settings.epochs == 1, "Expected scheduled historical TRAIN games and one epoch")
        require(all(game.split == "TRAIN" and game.protocol == source_protocol
                    and game.protocol != games[0].protocol and game.game_ender == settings.game_ender
                    and game.spec == self.spec and game.value_spec == self.value_spec
                    and game.request["anchor"]["sha256"] == anchor_hash
                    and all(game.request[name] == getattr(settings, name) for name in
                            ("candidates", "iterations", "value_samples", "auxiliary_candidates", "exploration", "profile"))
                    for game in historical),
                "Historical replay split, producer contract or encoding differs")
        combined = [*self.games["TRAIN"], *self.games["VALIDATION"], *historical]
        require(len({game.seed for game in combined}) == len({game.key for game in combined}) == len(combined),
                "Historical replay overlaps a current or held-out game")
        require(len(combined) <= 1024, "Historical replay exceeds the Java export dataset bound")
        require(all(game.max_options <= settings.max_options for game in historical),
                "Historical options exceed the frozen bound")
        self.recent_examples = {"policy": len(self.policies["TRAIN"]), "value": len(self.positions["TRAIN"])}
        self.games["TRAIN"] = (*self.games["TRAIN"], *historical)
        positions = tuple((game, index) for game in historical for index in range(len(game.offsets)))
        policies = tuple((game, index, power) for game, index in positions
                         for power in range(game.policy_counts[index]))
        self.historical_examples = {"policy": len(policies), "value": len(positions)}
        self.positions["TRAIN"] += positions
        self.policies["TRAIN"] += policies
        require(len(self.positions["TRAIN"]) <= settings.buffer_positions,
                "Combined replay exceeds capacity; preserve the run and its frozen contract")
        require(all(self.recent_examples[name] + self.historical_examples[name]
                    <= settings.max_train_generation_ratio * self.generated[name] for name in self.generated),
                "Historical replay would truncate scheduled examples at the reuse cap")


def round_record(path, saved, number):
    return {
        "schema": SCHEMA, "declaration": receipt(path),
        "source_protocol_sha256": saved["source"]["protocol"]["sha256"],
        "round": number, "seeds": saved["schedule"][number - 1]["seeds"], "contract": CONTRACT,
    }


def replay_snapshot(run, number, path, saved):
    directory, metadata = snapshot_path(run, number)
    report = read_json(directory / "training.json", metadata["files"]["training.json"])
    require(report.get("historical_replay", {}).get("selection") == round_record(path, saved, number)
            and report["complete"] is True and report["round"] == number
            and report["protocol_sha256"] == saved["protocol_sha256"]
            and report["after"] == metadata["inference_identities"] and report["optimizer_resumed"] is True,
            "Published update used another historical replay contract or runner")
    return directory, metadata


def fit_round(run, plan, settings, number, path, saved, historical):
    from training.learner import fit
    from training.models import export_policy, export_value, value_cases

    games = []
    for earlier in range(max(1, number - settings.replay_rounds + 1), number + 1):
        games.extend(read_collection(run, plan, settings, earlier))
    data = HistoricalReplay(games, historical, number, settings, receipt(run / "assets/anchor.bin")["sha256"],
                            saved["source"]["protocol"]["sha256"])
    parent, parent_meta = snapshot_path(run, number - 1)
    output = attempt(run / f"snapshots/{number:04d}") / "model"
    protocol = receipt(run / "protocol.json")["sha256"]
    report = fit(data, parent, output, settings, protocol, number)
    require(report["optimizer_resumed"] is True and report["before"] == parent_meta["inference_identities"]
            and report["consumed_training_examples"] == {
        name: data.recent_examples[name] + data.historical_examples[name] for name in data.generated
    }, "Fitting did not preserve Adam or consume the exact recent and historical cohorts")
    report["historical_replay"] = {
        "selection": round_record(path, saved, number), "historical_games": len(historical),
        "recent_training_examples": data.recent_examples, "historical_training_examples": data.historical_examples,
    }
    write_json(output / "training.json", report, replace=True)
    export_policy(output / "policy.pt", output / "training.json", output / "policy-java", data)
    cases, count = value_cases(data)
    export_value(output / "value.pt", output / "training.json", output / "value-java",
                 cases, count, protocol, settings.game_ender)
    parity(run, plan, output)
    data.verify()
    load(run)
    require(read_history(run, plan, settings)[1] == saved, "Historical replay changed during fitting")
    seal_snapshot(run, number, output, report["after"])
    return replay_snapshot(run, number, path, saved)


def run_learning(run):
    run = Path(run).absolute()
    require(receipt(run / ".run.lock")["bytes"] == 1, "Missing existing campaign lock")
    with locked(run / ".run.lock"):
        try:
            plan, settings = load(run)
            path, saved, reference = read_history(run, plan, settings)
            source = read_json(path.parent / "source/protocol.json")
            history = {row["origin"]["seed"]: checked_game(path.parent, row, source) for row in saved["games"]}
            for number in range(1, settings.rounds + 1):
                if completed(run / f"snapshots/{number:04d}") is not None:
                    replay_snapshot(run, number, path, saved)
                    continue
                historical = [history[seed] for seed in saved["schedule"][number - 1]["seeds"]]
                for game in historical:
                    game.verify()
                collect(run, plan, settings, number)
                fit_round(run, plan, settings, number, path, saved, historical)
                write_json(run / "status.json", status(run, plan), replace=True)
            load(run)
            require(read_history(run, plan, settings)[1] == saved, "Historical replay changed during learning")
            write_json(run / "status.json", status(run, plan), replace=True)
        except Exception as error:
            write_json(run / "failure.json", {
                "complete": False, "stage": "historical-replay", "error_type": type(error).__name__,
                "error": str(error),
            }, replace=True)
            raise
    return reference.compare(run)


if __name__ == "__main__":
    result = (prepare(args.run, args.source, args.games_per_source_round)
              if args.command == "prepare" else run_learning(args.run))
    if args.command == "prepare":
        result = {key: value for key, value in result.items() if key not in ("games", "evidence")}
    print(json.dumps(result, indent=2, allow_nan=False))