"""Compare the final value update with its parent under one frozen policy."""

import argparse
import hashlib
import importlib.util
import math
import os
from pathlib import Path
import sys
import uuid

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--policy-match", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=12)
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/value_match.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

from neural.self_play_cache import SEED_POWERS, integer, require
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.experiment import attempt, completed, java_command, load, publish, snapshot_path, status
from training.runtime import jdk, parallel, process
from training.settings import ending_specification


SCHEMA = "jreferee-learning-value-playing-strength-v1"
PRIOR_SCHEMA = "jreferee-policy-learning-rate-playing-strength-v1"
APP = "_app.LearningMatchApp"
ARMS = {"REFERENCE": "PARENT_VALUE", "CANDIDATE": "FINAL_VALUE"}
HELPERS = ("teacher_rescore.py", "learning_rate_validate.py", "evaluation.py")
NATIVE_SOURCES = ("LearningMatchApp.java", "PolicyMatchApp.java")
PAYLOADS = ("manifest.json", "run.json", "phases.jsonl", "outcome.json")


def module_file(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    require(spec is not None and spec.loader is not None, f"Cannot import helper: {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def match_seeds(source_hash, policy, parent_value, final_value, rotations, reservations, excluded):
    integer(rotations, 2, 32, "rotations")
    prefix = "\n".join((SCHEMA, source_hash, policy, parent_value, final_value))
    digest = int.from_bytes(hashlib.sha256(prefix.encode("ascii")).digest()[:8], "big")
    # The native runner needs a contiguous range; leave space for all 224 pairs.
    first = (1 << 62) | (digest & ((1 << 62) - 1) & ~255)
    seeds = [str(first + index) for index in range(rotations * 7)]
    require(not set(seeds).intersection(excluded), "Value-match seed overlaps prior diagnostic games")
    last = int(seeds[-1])
    require(all(last < int(row["first"]) or first > int(row["last"]) for row in reservations),
            "Value-match seed overlaps an existing reservation")
    return seeds


def summarize(pairs, seeds, interval):
    require(len(pairs) == len(seeds) and len(seeds) % 7 == 0, "Incomplete matched rotations")
    integer(len(seeds) // 7, 2, 32, "rotations")
    values, endings = {side: [] for side in ARMS}, {side: {} for side in ARMS}
    for index, pair in enumerate(pairs):
        order = list(ARMS) if index % 2 == 0 else list(reversed(ARMS))
        require(pair["schema"] == "jreferee-policy-match-pair-v1" and pair["complete"] is True
                and pair["pair"] == index and [game["side"] for game in pair["games"]] == order,
                "Unmatched pair or duplicate arms")
        for game in pair["games"]:
            require(game["pair"] == index and game["rotation"] == index // 7
                    and game["power"] == SEED_POWERS[index % 7] and game["game_seed"] == seeds[index],
                    "Unmatched seed or focal power")
            score, ending, winner = game["focal_sos"], game["termination"], game["winner"]
            require(type(score) in (int, float) and math.isfinite(score) and 0 <= score <= 1
                    and ending in ("SOLO", "RULE_LIMIT", "ARTIFICIAL_CUTOFF")
                    and winner in (None, *SEED_POWERS) and (winner is not None) == (ending == "SOLO"),
                    "Invalid match outcome")
            values[game["side"]].append(score)
            counts = endings[game["side"]]
            counts[ending] = counts.get(ending, 0) + 1
            for name, won in (("focal_solo_wins", winner == game["power"]),
                              ("opponent_solo_wins", winner is not None and winner != game["power"])):
                counts[name] = counts.get(name, 0) + won

    def contrast(indices, width):
        deltas = [values["CANDIDATE"][i] - values["REFERENCE"][i] for i in indices]
        rotations = [math.fsum(deltas[start:start + width]) / width
                     for start in range(0, len(deltas), width)]
        return {**interval(rotations), "rotation_deltas": rotations,
                "reference_mean": math.fsum(values["REFERENCE"][i] for i in indices) / len(indices),
                "candidate_mean": math.fsum(values["CANDIDATE"][i] for i in indices) / len(indices)}

    comparison = contrast(list(range(len(seeds))), 7)
    low, high = comparison["rotation_t_interval_95"]
    return {
        "arms": {arm: {"games": len(seeds), "mean_sos": math.fsum(values[side]) / len(seeds),
                       "endings": endings[side]} for side, arm in ARMS.items()},
        "comparison": comparison,
        "by_power": {power: contrast(list(range(index, len(seeds), 7)), 1)
                     for index, power in enumerate(SEED_POWERS)},
        "evidence": "POSITIVE_FINAL_VALUE_EFFECT" if low > 0 else
                    "NEGATIVE_FINAL_VALUE_EFFECT" if high < 0 else "INCONCLUSIVE",
    }


def verify_files(root, files):
    require(all(receipt(relative_file(root, name)) == pin for name, pin in files.items()),
            f"Published artifact changed: {root}")


def check_plan(native, protocol):
    require(native["comparison"] == "LEARNER_SNAPSHOTS" and native["evaluation_only"] is True
            and native["rotations"] == protocol["rotations"]
            and native["first_pair_seed"] == protocol["seeds"][0]
            and ("game_ender" in native) != ("last_year" in native), "Native match schedule differs")
    ending = native["game_ender"] if "game_ender" in native else ending_specification(native["last_year"])
    require(ending == protocol["game_ender"], "Native ending rule differs")
    copies = protocol["copies"]
    for role, policy, value in (("reference", "policy/model.bin", "parent_value/model.bin"),
                                ("candidate", "policy/model.bin", "final_value/model.bin"),
                                ("opponent", "opponent_policy.bin", "opponent_value.bin")):
        seat = native[role + "_seat"]
        require(seat["movement_models"]["anchor"] == copies["anchor.bin"]["sha256"]
                and seat["movement_models"]["gru"] == copies[policy]["sha256"]
                and seat["value_model"]["model_sha256"] == copies[value]["sha256"]
                and all(seat[key] == expected for key, expected in {
                    "method": "DIL_PIKL", "candidate_limit": protocol["candidates"],
                    "iterations": protocol["iterations"], "rollout_count": 1,
                    "rollout_limit": protocol["candidates"], "configured_output": "AVERAGE",
                    "root_generator": "COHERENT_GRU_HYBRID", "rollout_generator": "UNIFORM",
                }.items()), "Native model, generator or budget differs")
    reference, candidate = native["reference_seat"], native["candidate_seat"]
    require(reference["evaluator"] == candidate["evaluator"] == "BOOTSTRAP_NEXT_MOVEMENT_UNIFORM_AUXILIARY"
            and {key: value for key, value in reference.items() if key != "value_model"}
            == {key: value for key, value in candidate.items() if key != "value_model"},
            "Focal arms differ beyond value")
    schedule = native["schedule"]
    require(len(schedule) == protocol["games"], "Incomplete native schedule")
    for ordinal, row in enumerate(schedule):
        pair, leg = divmod(ordinal, 2)
        side = list(ARMS)[(pair + leg) % 2]
        require(row["pair"] == pair and row["rotation"] == pair // 7
                and row["power"] == SEED_POWERS[pair % 7] and row["game_seed"] == protocol["seeds"][pair]
                and row["side"] == side and row["directory"] == f"archives/pair-{pair:05d}-{side.lower()}",
                "Native arm, seed or power assignment differs")


def prepare(output, protocol, command):
    container = output / "setup"
    marker = completed(container)
    if marker is None:
        work = attempt(container)
        for name, pin in protocol["copies"].items():
            target = relative_file(work, name)
            target.parent.mkdir(parents=True, exist_ok=True)
            require(freeze(pin["file"], target) == {key: pin[key] for key in ("bytes", "sha256")},
                    "Model changed while copying")
        classes, empty = work / "classes", work / "empty-sourcepath"
        classes.mkdir()
        empty.mkdir()
        process([protocol["compiler"]["file"], "--release", "25", "-encoding", "UTF-8",
                 "-classpath", command[-1], "-sourcepath", empty, "-implicit:none", "-d", classes,
                 *(output / "runner/src/_app" / name for name in NATIVE_SOURCES)],
                work / "compile.log", output, "VALUE MATCH BUILD")
        for name, app, extra in (
            ("policy", "testing.selfcheck.GruPolicySelfCheck", [work / "anchor.bin"]),
            ("parent_value", "testing.selfcheck.NeuralValueParitySelfCheck", []),
            ("final_value", "testing.selfcheck.NeuralValueParitySelfCheck", []),
        ):
            process(command + [app, work / name, *extra], work / f"{name}-parity.log", output, name.upper() + " PARITY")
        files = {path.relative_to(work).as_posix(): receipt(path) for path in sorted(work.rglob("*")) if path.is_file()}
        write_json(work / "setup.json", {"schema": SCHEMA, "protocol": receipt(output / "protocol.json"),
                                       "java_parity_verified": True, "files": files})
        publish(container, work / "setup.json")
        marker = completed(container)
    setup = read_json(marker)
    require(setup["schema"] == SCHEMA and setup["protocol"] == receipt(output / "protocol.json")
            and setup["java_parity_verified"] is True, "Saved setup differs")
    require({path.relative_to(marker.parent).as_posix() for path in marker.parent.rglob("*")
             if path.is_file() or path.is_symlink()} == {*setup["files"], "setup.json"}, "Saved setup file set changed")
    verify_files(marker.parent, setup["files"])
    verify_files(marker.parent, {name: {key: pin[key] for key in ("bytes", "sha256")}
                                for name, pin in protocol["copies"].items()})
    return marker.parent


def run(source, policy_match, output, workers=12, resume=False):
    source, policy_match, output = (Path(path).absolute() for path in (source, policy_match, output))
    integer(workers, 1, 12, "workers")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(location).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for location in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute value_match.py by file path to use the frozen packages")
    preliminary = read_json(relative_file(policy_match, "result.json"))
    require(preliminary["schema"] == PRIOR_SCHEMA, "Expected the completed three-policy playing-strength report")
    roots = {source, policy_match, Path(preliminary["rate_run"]), Path(preliminary["fresh_run"]),
             *(Path(name).parent for name in preliminary["input_receipts"] if Path(name).name == "result.json")}
    for root in roots:
        a, b = root.resolve(), output.resolve()
        require(a != b and a not in b.parents and b not in a.parents, "Use an output directory outside all inputs")
    relative_file(output, "protocol.json")
    require(output.parent.is_dir() and (output.is_dir() if resume else not output.exists()),
            "Use a new output directory, or --resume for an existing sealed experiment")
    if resume:
        require((output / "protocol.json").is_file() and receipt(output / ".run.lock")["bytes"] == 1,
                "Interrupted setup has no sealed protocol; preserve it and use a new output directory")
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "Source campaign must be complete")
        java, compiler = jdk(Path(plan["java"]).parent.parent)
        require(java == plan["java"], "Java executable differs")
        if not resume:
            output.mkdir()
        with locked(output / ".run.lock"):
            runner = output / "runner"
            runner.mkdir(parents=True, exist_ok=True)
            origins = {"training/value_match.py": Path(__file__)}
            origins.update({f"training/{name}": relative_file(policy_match, f"runner/training/{name}") for name in HELPERS})
            origins.update({f"src/_app/{name}": Path(__file__).parents[1] / "src/_app" / name for name in NATIVE_SOURCES})
            runner_pins = {}
            for name, origin in origins.items():
                pin = receipt(origin)
                require(Path(name).name not in HELPERS or pin == preliminary["runner"][name],
                        "Archived diagnostic helper changed")
                if not resume:
                    (runner / name).parent.mkdir(parents=True, exist_ok=True)
                    freeze(origin, runner / name)
                require(receipt(runner / name) == pin, "Experiment runner or helper changed")
                runner_pins[name] = pin
            helper, ledger_helper, statistics = [module_file(runner / "training" / name, "training.value_match_" + name[:-3])
                                                 for name in HELPERS]
            pins = {}
            source_pin = helper.remember(source / "protocol.json", pins)
            require(completed(policy_match) == policy_match / "result.json", "Policy match is not published")
            helper.remember(policy_match / "complete.json", pins)
            prior = helper.completed(policy_match, PRIOR_SCHEMA, source_pin, pins)
            require(prior == preliminary and prior["source_run"] == str(source)
                    and prior["source_settings"] == plan["settings"]
                    and prior["source_round"] == settings.rounds and prior["parent_round"] == settings.rounds - 1
                    and prior["java_parity_verified"] is True and prior["replay_verified"] is True
                    and all(prior[name] is False for name in
                            ("training_performed", "promotion_performed", "checkpoint_selection_performed")),
                    "Prior experiment boundary or source differs")
            snapshots = {role: snapshot_path(source, number) for role, number in
                         (("parent", settings.rounds - 1), ("final", settings.rounds))}
            parent, parent_meta = snapshots["parent"]
            final, final_meta = snapshots["final"]
            require(prior["policies"]["PARENT"]["policy_identity"] == parent_meta["inference_identities"]["policy"]
                    and prior["common_value_identity"] == parent_meta["inference_identities"]["value"]
                    and parent_meta["inference_identities"]["value"] != final_meta["inference_identities"]["value"],
                    "Expected the same parent and a genuinely changed final value model")
            copies = {}
            for role, (directory, metadata) in snapshots.items():
                helper.remember(directory / "snapshot.json", pins)
                for kind in (("policy", "value") if role == "parent" else ("value",)):
                    destination = "policy" if kind == "policy" else role + "_value"
                    for name in ("model.bin", "export.json", "parity.bin"):
                        path = relative_file(directory, f"{kind}-java/{name}")
                        pin = helper.remember(path, pins, metadata["files"][f"{kind}-java/{name}"])
                        copies[f"{destination}/{name}"] = {"file": str(path), **pin}
            for name, relative in (("anchor", "assets/anchor.bin"),
                                   ("opponent_policy", "assets/incumbent/policy-java/model.bin"),
                                   ("opponent_value", "assets/incumbent/value.bin")):
                path = relative_file(source, relative)
                copies[name + ".bin"] = {"file": str(path), **helper.remember(path, pins)}
            ledger = Path(plan["seeds"]["ledger"]).absolute()
            ledger_pin, reservations = ledger_helper.ledger_ranges(ledger)
            helper.remember(ledger, pins, ledger_pin)
            require({"run": plan["run_id"], "first": plan["seeds"]["first"], "last": plan["seeds"]["last"]} in reservations,
                    "Source seed reservation is absent")
            rotations = 2 if settings.development else 32
            excluded = [*prior["seeds"], *prior["excluded_validation_seeds"]]
            identities = parent_meta["inference_identities"]
            seeds = match_seeds(source_pin["sha256"], identities["policy"], identities["value"],
                                final_meta["inference_identities"]["value"], rotations, reservations, excluded)
            protocol = {
                "schema": SCHEMA, "source_run": str(source), "policy_match": str(policy_match),
                "source_protocol": source_pin, "source_settings": plan["settings"],
                "parent_round": settings.rounds - 1, "source_round": settings.rounds,
                "common_policy_identity": identities["policy"], "policy_choice": "PREDECLARED_FINAL_UPDATE_PARENT",
                "value_identities": {role.upper() + "_VALUE": meta["inference_identities"]["value"]
                                     for role, (_, meta) in snapshots.items()},
                "copies": copies, "input_receipts": pins, "runner": runner_pins,
                "compiler": {"file": compiler, **receipt(compiler)}, "workers": workers,
                "rotations": rotations, "matched_pairs": len(seeds), "games": len(seeds) * 2,
                "game_ender": settings.game_ender, "candidates": settings.candidates,
                "iterations": settings.evaluation_iterations, "conditioning": "PAPER_PROFILE_BY_ROOT_PHASE",
                "opponents": "SIX_FROZEN_SOURCE_INCUMBENTS", "arm_order": "ALTERNATING_WITHIN_MATCHED_PAIRS",
                "seeds": seeds, "seed_design": "SHA256_SOURCE_POLICY_AND_VALUES_UPPER_63_BIT_CONTIGUOUS_RANGE",
                "seed_scope": "EXPERIMENT_LOCAL", "excluded_diagnostic_seeds": excluded,
                "seed_ledger": {"file": str(ledger), **ledger_pin}, "screened_reservations": reservations,
                "seed_ledger_modified": False, "game_seeds_reserved": 0,
                "primary_comparison": "FINAL_VALUE_MINUS_PARENT_VALUE_FINAL_SOS",
                "uncertainty_unit": "COMPLETE_SEVEN_POWER_ROTATION", "interval": "PAIRED_ROTATION_T_95",
                "by_power_intervals": "EXPLORATORY_UNADJUSTED_FOR_MULTIPLE_COMPARISONS",
                "training_performed": False, "optimizer_states_loaded": False, "value_updates": 0,
                "source_game_archives_opened": False, "evaluation_archives_used_for_training": False,
                "checkpoint_selection_performed": False, "promotion_performed": False,
                "incumbent_updated": False, "early_stopping_performed": False,
            }
            if resume:
                require(read_json(output / "protocol.json") == protocol, "Sealed experiment inputs or settings changed")
            else:
                write_json(output / "protocol.json", protocol)
            protocol_hash = receipt(output / "protocol.json")["sha256"]

            def verify_inputs():
                require(receipt(output / "protocol.json")["sha256"] == protocol_hash, "Sealed protocol changed")
                load(source)
                for role, (directory, metadata) in snapshots.items():
                    require(snapshot_path(source, metadata["round"])[0] == directory, "Source snapshot changed")
                require(ledger_helper.ledger_ranges(ledger) == (ledger_pin, reservations), "Seed ledger changed")
                require(all(receipt(path) == pin for path, pin in pins.items()), "Input artifact changed")
                require(all(receipt(origins[name]) == pin == receipt(runner / name)
                            for name, pin in runner_pins.items()), "Runner or helper changed")
                require(receipt(compiler) == {key: protocol["compiler"][key] for key in ("bytes", "sha256")},
                        "Java compiler changed")

            command = java_command(source, plan)
            assets = prepare(output, protocol, command)
            command[-1] = str(assets / "classes") + os.pathsep + command[-1]
            prepared = completed(output / "match")
            if prepared is None:
                work = attempt(output / "match")
                match = work / "native"
            else:
                match = prepared.parent
            arguments = [
                assets / "opponent_value.bin", assets / "final_value/model.bin", assets / "anchor.bin",
                assets / "opponent_policy.bin", assets / "policy/model.bin", settings.ending_argument,
                settings.candidates, settings.evaluation_iterations, seeds[0], rotations, match,
                assets / "parent_value/model.bin", assets / "policy/model.bin",
            ]
            if prepared is None:
                process(command + [APP, "--prepare-comparison", *arguments], work / "prepare.log", output, "VALUE PLAN")
                check_plan(read_json(match / "plan.json"), protocol)
                publish(output / "match", match / "plan.json")
            native_plan = read_json(match / "plan.json")
            check_plan(native_plan, protocol)
            plan_hash = receipt(match / "plan.json")["sha256"]
            verify_inputs()
            published = completed(output)
            if published is not None:
                require(published == output / "result.json", "Unexpected completion marker")
                result = helper.completed(output, SCHEMA, source_pin, {})
                verify_files(output, result["artifacts"])
            else:
                result = None
                require(not (output / "result.json").exists(), "Unpublished result exists; preserve it and use a new output")

            def pair(index, stop):
                worker = match / "workers" / f"pair-{index:05d}"
                marker = completed(worker)
                reused = marker is not None
                if marker is None:
                    require(result is None and not (match / "manifest.json").exists(),
                            "Published match has a missing completed pair")
                    statistics.preserve([worker, *(match / "archives" / f"pair-{index:05d}-{side.lower()}"
                                                  for side in ARMS)],
                                        match / "abandoned" / f"pair-{index:05d}-{uuid.uuid4().hex}", "VALUE MATCH")
                    worker.mkdir()
                    process(command + [APP, "--pair-comparison", index, plan_hash, *arguments],
                            worker / "process.log", output, f"VALUE PAIR {index + 1}/{len(seeds)}", stop)
                    marker = worker / "pair.json"
                require(marker == worker / "pair.json", "Unexpected pair completion marker")
                row = read_json(marker)
                require(row["schema"] == "jreferee-policy-match-pair-v1" and row["complete"] is True
                        and row["plan_sha256"] == plan_hash and row["pair"] == index and len(row["games"]) == 2,
                        "Native pair differs")
                for actual, scheduled in zip(row["games"], native_plan["schedule"][index * 2:index * 2 + 2]):
                    require(all(actual[key] == value for key, value in scheduled.items()), "Native pair assignment differs")
                if not reused:
                    publish(worker, marker)
                return row, reused

            if result is None:
                print(f"[VALUE MATCH] {len(seeds) * 2} games; {workers} workers; policy and search budgets fixed.", flush=True)
                collected = parallel(list(range(len(seeds))), workers, pair, phase="VALUE MATCH", unit="matched pairs")
                if not (match / "manifest.json").exists():
                    statistics.preserve([match / "games.jsonl", match / "manifest.pending"],
                                        match / "abandoned" / ("finish-" + uuid.uuid4().hex), "VALUE MATCH")
                finish = attempt(output / "readback")
                process(command + [APP, "--finish", match], finish / "replay.log", output, "VALUE REPLAY")
            else:
                collected = [pair(index, None) for index in range(len(seeds))]
            pairs = [row for row, _ in collected]
            summary = summarize(pairs, seeds, statistics.rotation_interval)
            if settings.development:
                summary["evidence"] = "DEVELOPMENT_ONLY"
            native = read_json(match / "manifest.json")
            require(native["complete"] is True and native["evaluation_only"] is True
                    and native["comparison"] == "LEARNER_SNAPSHOTS" and native["rotations"] == rotations
                    and native["games"] == len(seeds) * 2, "Incomplete native replay")
            for key in ("reference_mean", "candidate_mean", "mean_delta", "standard_error"):
                require(math.isclose(native["overall"][key], summary["comparison"][key], rel_tol=1e-10, abs_tol=1e-12),
                        "Native statistics differ from paired outcomes")
            paths = [output / "setup/complete.json", output / "match/complete.json",
                     *[path for path in assets.rglob("*") if path.is_file()],
                     match / "plan.json", match / "manifest.json", match / "games.jsonl"]
            for index, row in enumerate(pairs):
                paths.extend(match / "workers" / f"pair-{index:05d}" / name for name in ("pair.json", "complete.json"))
                for game in row["games"]:
                    paths.extend(relative_file(match, game["directory"] + "/" + name) for name in PAYLOADS)
            artifacts = {path.relative_to(output).as_posix(): receipt(path) for path in paths}
            verify_files(output, artifacts)
            verify_inputs()
            if result is not None:
                require(result["pairs"] == pairs and all(result[key] == value for key, value in summary.items()),
                        "Saved outcomes or statistics differ")
                require(result["artifacts"] == artifacts and result["native_match"] == match.relative_to(output).as_posix()
                        and result["java_parity_verified"] is True and result["replay_verified"] is True,
                        "Saved artifact set or verification boundary differs")
                print(f"[VALUE MATCH] Already complete; send {published}", flush=True)
                return result
            result = {
                **protocol, "protocol_sha256": protocol_hash, "state": "COMPLETED", **summary,
                "java_parity_verified": True, "replay_verified": True, "pairs": pairs, "artifacts": artifacts,
                "native_match": match.relative_to(output).as_posix(),
                "reused_pairs": sum(reused for _, reused in collected),
                "generated_games_this_attempt": 2 * sum(not reused for _, reused in collected),
                "score_semantics": "FINAL_SOS_UNDER_THE_FROZEN_GAME_ENDER",
                "interpretation": "Positive FINAL_VALUE-minus-PARENT_VALUE SoS favors the final value update "
                                  "under the pre-update policy and fixed opponents/search. This measures the "
                                  "update's effect on play; neither model is a ground-truth evaluator. "
                                  "Candidate generation is unchanged, but game paths can diverge. "
                                  "Country intervals are exploratory. An interval containing zero does "
                                  "not establish equivalence or rule out a value bottleneck. No promotion.",
            }
            write_json(output / "result.json", result)
            require(read_json(output / "result.json") == result, "Result readback differs")
            publish(output, output / "result.json")
    print(f"[VALUE MATCH] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.policy_match, args.output, args.workers, args.resume)