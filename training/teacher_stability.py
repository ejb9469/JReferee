"""Measure teacher-label repeatability on frozen non-opening validation positions."""

import argparse
import hashlib
import importlib.util
import itertools
import json
import math
import os
from pathlib import Path
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--positions-per-game", type=int, default=2)
    parser.add_argument("--repeats", type=int, default=8)
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/teacher_stability.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

from neural.self_play_cache import POWERS, integer, require
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.experiment import load, snapshot_path, status
from training.runtime import jdk, parallel, process


SCHEMA = "jreferee-teacher-stability-v1"
APP = "_app.LearningTeacherStabilityApp"
RNG_MASK = (1 << 48) - 1
TOLERANCE = 1e-12


def selected_positions(game, count):
    eligible = [index for index in range(1, len(game.offsets)) if game.policy_counts[index] > 0]
    require(len(eligible) >= count, f"Game {game.seed} has fewer than {count} non-opening positions")
    def rank(index):
        text = f"jreferee-teacher-stability-position-v1:{game.protocol}:{game.seed}:{index}"
        return hashlib.sha256(text.encode("ascii")).digest()
    return sorted(sorted(eligible, key=rank)[:count])


def distribution(values, size):
    require(isinstance(values, list) and len(values) == size and size > 0
            and all(type(value) in (float, int) and math.isfinite(value) and 0 <= value <= 1 for value in values)
            and math.isclose(math.fsum(values), 1, rel_tol=0, abs_tol=1e-9), "Invalid teacher distribution")
    return values


def entropy(values):
    return -math.fsum(value * math.log(value) for value in values if value > 0)


def tv(left, right):
    require(len(left) == len(right), "Unaligned candidate distributions")
    return math.fsum(abs(a - b) for a, b in zip(left, right)) / 2


def centroid(samples):
    return [math.fsum(values) / len(samples) for values in zip(*samples)]


def js(left, right):
    middle = [(a + b) / 2 for a, b in zip(left, right)]
    return math.fsum(p * math.log(p / m) for values in (left, right)
                     for p, m in zip(values, middle) if p > 0) / 2


def repeat_metrics(policies, lambda_):
    samples = [row["average"] for row in policies]
    pairs = list(itertools.combinations(samples, 2))
    center = centroid(samples)
    dispersion = math.fsum(p * math.log(p / m) for values in samples
                           for p, m in zip(values, center) if p > 0) / len(samples)
    return {
        "mean_pairwise_tv": math.fsum(tv(a, b) for a, b in pairs) / len(pairs),
        "mean_pairwise_js_nats": math.fsum(js(a, b) for a, b in pairs) / len(pairs),
        "seed_dispersion_nats": dispersion,
        "mean_entropy_nats": math.fsum(entropy(values) for values in samples) / len(samples),
        "mean_average_final_tv": math.fsum(tv(row["average"], row["final"]) for row in policies) / len(policies),
        "mean_temperature": math.fsum(row["temperature"] for row in policies) / len(policies),
        "mean_temperature_over_lambda": math.fsum(row["temperature"] / lambda_ for row in policies) / len(policies),
    }


def drift_metrics(before, after):
    return {
        "mean_paired_tv": math.fsum(tv(a["average"], b["average"]) for a, b in zip(before, after)) / len(before),
        "mean_paired_js_nats": math.fsum(js(a["average"], b["average"]) for a, b in zip(before, after)) / len(before),
        "centroid_tv": tv(centroid([row["average"] for row in before]), centroid([row["average"] for row in after])),
    }


def summarize(rows):
    require(rows, "Cannot summarize empty teacher measurements")
    names = tuple(rows[0]["metrics"])
    games = {}
    for row in rows:
        require(tuple(row["metrics"]) == names, "Mixed metric shapes")
        games.setdefault(row["game"], []).append(row["metrics"])
    per_game = {game: {name: math.fsum(row[name] for row in group) / len(group) for name in names}
                for game, group in sorted(games.items())}
    return {
        "roots": len(rows), "games": len(games),
        "root_mean": {name: math.fsum(row["metrics"][name] for row in rows) / len(rows) for name in names},
        "game_mean": {name: math.fsum(row[name] for row in per_game.values()) / len(per_game) for name in names},
        "per_game": per_game,
    }


def measurements(game, request, result):
    budgets, repeats = request["budgets"], request["repeats"]
    require(result["schema"] == "jreferee-teacher-stability-game-v1" and result["complete"] is True
            and result["source_protocol_sha256"] == game.protocol
            and result["protocol_sha256"] == request["protocol_sha256"] and result["game_seed"] == str(game.seed)
            and result["budgets"] == budgets and result["repeats"] == repeats
            and result["target_tolerance"] == TOLERANCE
            and [row["index"] for row in result["positions"]] == request["indices"], "Native experiment identity differs")
    output = []
    for position in result["positions"]:
        index = position["index"]
        require(0 <= position["source_target_max_error"] <= TOLERANCE
                and 0 <= position["source_trace_max_error"] <= TOLERANCE
                and position["repeated_evaluator_checks"] > 0, "Teacher reproduction or determinism check failed")
        roots = {POWERS[root.context[0]]: root for root in game.get(index).policies}
        lambdas = sorted({root.types[1] for root in roots.values()} | {root.types[2] for root in roots.values()})
        require(len(lambdas) == 2 and len(position["solves"]) == repeats, "Incomplete lambda/seed coverage")
        pools = position["fixed_pools"]
        cost = 1 + sum(len(pool["actions"]) - 1 for pool in pools.values())
        counts = position["cache"]
        require(counts["requests"] == repeats * budgets[-1] * cost and counts["failures"] == 0
                and counts["hits"] + counts["evaluations"] == counts["requests"], "Incomplete search work")
        samples, streams = {}, set()
        for ordinal, solve in enumerate(position["solves"]):
            seed = int(solve["solver_seed"])
            require(solve["repeat"] == ordinal and (seed & RNG_MASK) not in streams, "Repeated solver stream")
            streams.add(seed & RNG_MASK)
            if ordinal:
                text = f"jreferee-teacher-stability-seed-v1:{game.protocol}:{game.seed}:{index}:{ordinal}"
                require(seed == (int.from_bytes(hashlib.sha256(text.encode("ascii")).digest()[:8], "big") & RNG_MASK),
                        "Solver seed schedule changed")
            require([row["iterations"] for row in solve["checkpoints"]] == budgets, "Search checkpoints differ")
            for checkpoint in solve["checkpoints"]:
                seen = set()
                for row in checkpoint["policies"]:
                    power, lambda_ = row["power"], row["lambda"]
                    require(power in roots and lambda_ in lambdas and (power, lambda_) not in seen,
                            "Unexpected or duplicate teacher policy")
                    seen.add((power, lambda_))
                    root = roots[power]
                    require(row["recorded_lambda"] == root.types[0] and row["units"] == len(root.locations)
                            and row["candidates"] == len(root.actions)
                            and pools[power]["actions"] == [list(action) for action in root.actions]
                            and pools[power]["types"] == list(root.types)
                            and pools[power]["type_ids"] == list(root.type_ids), "Frozen pool or type changed")
                    for field in ("average", "final"):
                        distribution(row[field], len(root.actions))
                    require(math.isfinite(row["temperature"]) and row["temperature"] >= 0
                            and len(row["mean_values"]) == len(root.actions)
                            and all(math.isfinite(value) and -TOLERANCE <= value <= 1 + TOLERANCE
                                    for value in row["mean_values"]),
                            "Invalid solver value or temperature")
                    if ordinal == 0 and checkpoint["iterations"] == budgets[0] and lambda_ == root.types[0]:
                        require(max(abs(a - b) for a, b in zip(row["average"], root.probabilities)) <= TOLERANCE,
                                "Saved target differs from the original solver stream")
                    samples.setdefault((power, lambda_, checkpoint["iterations"]), []).append(row)
                require(seen == set(itertools.product(roots, lambdas)), "Incomplete policy coverage")
        for power, root in roots.items():
            for lambda_ in lambdas:
                common = {"game": game.key, "seed": str(game.seed), "position": index, "power": power,
                          "lambda": str(lambda_), "recorded": lambda_ == root.types[0],
                          "units": len(root.locations), "candidates": len(root.actions)}
                for budget in budgets:
                    output.append({**common, "comparison": str(budget),
                                   "metrics": repeat_metrics(samples[power, lambda_, budget], lambda_)})
                for low, high in ((budgets[0], budgets[1]), (budgets[1], budgets[2]), (budgets[0], budgets[2])):
                    output.append({**common, "comparison": f"{low}->{high}",
                                   "metrics": drift_metrics(samples[power, lambda_, low], samples[power, lambda_, high])})
    return output


def aggregate(rows):
    result = {}
    for lambda_ in sorted({row["lambda"] for row in rows}, key=float):
        selected = [row for row in rows if row["lambda"] == lambda_]
        comparisons = {}
        for name in dict.fromkeys(row["comparison"] for row in selected):
            group = [row for row in selected if row["comparison"] == name]
            comparisons[name] = {"all": summarize(group)}
            for label, subgroup in (
                    ("recorded_type_only", [row for row in group if row["recorded"]]),
                    ("nontrivial_pools", [row for row in group if row["candidates"] > 1])):
                comparisons[name][label] = summarize(subgroup) if subgroup else {"roots": 0, "games": 0}
        result[lambda_] = comparisons
    return result


def run(source, output, workers=8, positions_per_game=2, repeats=8):
    source, output = Path(source).absolute(), Path(output).absolute()
    integer(workers, 1, 8, "native workers")
    integer(positions_per_game, 1, 8, "positions per game")
    integer(repeats, 2, 16, "solver streams")
    a, b = source.resolve(), output.resolve()
    require(a != b and a not in b.parents and b not in a.parents, "Use a separate output directory")
    relative_file(source, "protocol.json")
    relative_file(output, "protocol.json")
    require(not output.exists() and output.parent.is_dir(), "Choose an unused output directory")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(location).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for location in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute teacher_stability.py by file path to use the frozen runtime")
    root = Path(__file__).resolve().parent.parent
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "The source campaign must be complete")
        budgets = [settings.iterations * factor for factor in (1, 4, 16)]
        require(budgets[-1] <= 16384, "The diagnostic iteration budget exceeds its bound")
        parent, metadata = snapshot_path(source, settings.rounds - 1)
        parent_pin, source_pin = receipt(parent / "snapshot.json"), receipt(source / "protocol.json")
        output.mkdir()
        files = ("training/teacher_stability.py", "training/transfer_audit.py", "src/_app/LearningTeacherStabilityApp.java")
        inputs = {}
        for name in files:
            path = output / "runner" / name
            path.parent.mkdir(parents=True, exist_ok=True)
            inputs[name] = freeze(root / name, path)
        spec = importlib.util.spec_from_file_location("teacher_stability_data", output / "runner/training/transfer_audit.py")
        require(spec is not None and spec.loader is not None, "Cannot load validation reader")
        helper = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(helper)
        games, collection_pin, manifests = helper.validation_games(source, plan, settings, parent, workers)
        selected = {game.key: selected_positions(game, positions_per_game) for game in games}
        java, compiler = jdk(Path(plan["java"]).parent.parent)
        require(java == plan["java"], "Java executable differs from the campaign")
        classes, empty = output / "build/classes", output / "build/empty-sourcepath"
        classes.mkdir(parents=True)
        empty.mkdir()
        classpath = os.pathsep.join(str(relative_file(source, pin["file"])) for pin in plan["classpath"])
        process([compiler, "--release", "25", "-encoding", "UTF-8", "-classpath", classpath,
                 "-sourcepath", empty, "-implicit:none", "-d", classes,
                 output / "runner/src/_app/LearningTeacherStabilityApp.java"],
                output / "build/compile.log", output, "TEACHER BUILD")
        compiled = {path.relative_to(classes).as_posix(): receipt(path) for path in classes.rglob("*.class")}
        require(compiled, "Compiler produced no native helper")
        protocol = {
            "schema": SCHEMA, "source_run": str(source), "source_protocol": source_pin,
            "validation_round": settings.rounds, "producer_snapshot_round": settings.rounds - 1,
            "producer_snapshot": parent_pin, "producer_identities": metadata["inference_identities"],
            "collection": collection_pin, "validation_manifests": manifests, "workers": workers,
            "positions_per_game": positions_per_game, "selection": selected, "budgets": budgets, "repeats": repeats,
            "position_selection": "SMALLEST_SHA256_NONOPENING_INDICES_PER_GAME_WITHOUT_TARGET_OR_LOSS_FILTERS",
            "solver_streams": "ORIGINAL_COLLECTION_STREAM_PLUS_DOMAIN_SEPARATED_DISTINCT_48_BIT_STREAMS",
            "paired_budgets": "PREFIX_CHECKPOINTS_OF_EACH_SOLVER_STREAM",
            "collection_types_and_all_player_pools": "FROZEN_AFTER_SOURCE_TARGET_REPRODUCTION",
            "evaluator_randomness": "ORIGINAL_FIXED_SEED_RESTARTED_FOR_EACH_SUCCESSOR",
            "solver_population_type_and_action_draws": "VARY_WITH_SOLVER_SEED",
            "type_comparison": "BOTH_POPULATION_LAMBDAS_ON_THE_SAME_POOLS",
            "runner": inputs, "compiled": compiled, "compiler": receipt(compiler),
            "java": receipt(java), "frozen_classpath": plan["classpath"], "target_tolerance": TOLERANCE,
            "training_performed": False, "new_games": 0, "game_seeds_reserved": 0,
            "train_payloads_opened": False, "evaluation_match_payloads_opened": False,
            "promotion_performed": False, "checkpoint_selection_performed": False,
        }
        write_json(output / "protocol.json", protocol)
        protocol_hash = receipt(output / "protocol.json")["sha256"]
        command = [java, "-Xmx512m", "-XX:ActiveProcessorCount=1", "-cp",
                   str(classes) + os.pathsep + classpath, APP]
        def job(game, stop):
            directory = output / "games" / str(game.seed)
            directory.mkdir(parents=True)
            request = {
                "schema": "jreferee-teacher-stability-request-v1", "protocol_sha256": protocol_hash,
                "source_protocol_sha256": game.protocol,
                "manifest": {"file": str(game.path / "manifest.json"), **game.pin},
                "indices": selected[game.key], "budgets": budgets, "repeats": repeats,
            }
            write_json(directory / "request.json", request)
            process(command + [directory / "request.json", directory / "native"],
                    directory / "process.log", output, f"TEACHER {game.seed}", stop)
            path = directory / "native/result.json"
            pin = receipt(path)
            result = read_json(path, pin)
            require(result["request"] == receipt(directory / "request.json"), "Native request receipt differs")
            rows = measurements(game, request, result)
            return rows, {"game": game.key, "seed": str(game.seed), "file": path.relative_to(output).as_posix(),
                          **pin, "reproduction_max_error": max(
                              max(row["source_target_max_error"], row["source_trace_max_error"])
                              for row in result["positions"])}
        batches = parallel(games, workers, job, phase="TEACHER", unit="validation games")
        rows = [row for batch, _ in batches for row in batch]
        summaries = aggregate(rows)
        with (output / "root-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
            for row in rows:
                stream.write(json.dumps(row, allow_nan=False) + "\n")
        load(source)
        require(receipt(source / "protocol.json") == source_pin and receipt(parent / "snapshot.json") == parent_pin
                and receipt(Path(collection_pin["file"])) == {key: collection_pin[key] for key in ("bytes", "sha256")},
                "Campaign inputs changed during the experiment")
        snapshot_path(source, settings.rounds - 1)
        for game in games:
            game.verify()
        require(all(receipt(relative_file(output, pin["file"])) == {key: pin[key] for key in ("bytes", "sha256")}
                    for _, pin in batches), "Native result changed before publication")
        require(all(receipt(root / name) == pin == receipt(output / "runner" / name) for name, pin in inputs.items())
                and all(receipt(classes / name) == pin for name, pin in compiled.items()),
                "Diagnostic runner or compiled helper changed")
        result = {
            **protocol, "state": "COMPLETED", "protocol_sha256": protocol_hash,
            "evidence": "DEVELOPMENT_ONLY" if settings.development else "FIXED_POOL_TEACHER_STABILITY_DIAGNOSTIC",
            "cohort": {"games": len(games), "positions": sum(map(len, selected.values())),
                       "power_roots": len({(row["game"], row["position"], row["power"]) for row in rows})},
            "source_targets_reproduced": True, "by_lambda": summaries, "native_results": [pin for _, pin in batches],
            "root_metrics": {"file": "root-metrics.jsonl", **receipt(output / "root-metrics.jsonl")},
            "interpretation": "Equal-game summaries are primary. Solver streams and powers within a game are dependent. "
                              "Seed dispersion is finite-ensemble disagreement, not an established irreducible loss. "
                              "Higher budgets are diagnostics, not ground truth. Candidate-generation, evaluator-seed "
                              "and model uncertainty are held fixed. No playing-strength change is measured.",
        }
        write_json(output / "result.json", result)
    print(f"[TEACHER] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.output, args.workers, args.positions_per_game, args.repeats)