"""Compare three frozen learning-rate policies in matched deployment games."""

import argparse
import hashlib
import importlib.util
import math
import os
from pathlib import Path
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--rate-check", type=Path, required=True)
    parser.add_argument("--fresh-validation", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=12)
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/learning_rate_match.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

import numpy as np
import torch

from neural import self_play_export as policy_export
from neural.self_play_cache import SEED_POWERS, integer, require
from neural.self_play_model import load_typed_policy
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.experiment import attempt, completed, java_command, load, publish, snapshot_path, status
from training.models import inference_identity
from training.runtime import jdk, parallel, process


SCHEMA = "jreferee-policy-learning-rate-playing-strength-v1"
APP = "_app.LearningRateMatchApp"
ARMS = ("PARENT", "CONTROL", "LOWER_RATE")
HELPERS = ("learning_rate_validate.py", "teacher_rescore.py", "transfer_audit.py")
CONTRASTS = (("lower_rate_minus_control", "CONTROL", "LOWER_RATE"),
             ("control_minus_parent", "PARENT", "CONTROL"),
             ("lower_rate_minus_parent", "PARENT", "LOWER_RATE"))
PAYLOADS = ("manifest.json", "run.json", "phases.jsonl", "outcome.json")


def module_file(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    require(spec is not None and spec.loader is not None, f"Cannot import helper: {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def match_seeds(source_hash, identities, rotations, reservations, validation_seeds):
    integer(rotations, 2, 32, "rotations")
    prefix = "\n".join((SCHEMA, source_hash, *(identities[arm] for arm in ARMS)))
    seeds = [str((1 << 62) | (int.from_bytes(
        hashlib.sha256(f"{prefix}\n{index}".encode("ascii")).digest()[:8], "big") & ((1 << 62) - 1)))
        for index in range(rotations * 7)]
    require(len(set(seeds)) == len(seeds) and not set(seeds).intersection(validation_seeds),
            "Duplicate or previously used validation seed")
    require(all(not int(row["first"]) <= int(seed) <= int(row["last"])
                for seed in seeds for row in reservations), "Match seed overlaps an existing reservation")
    return seeds


def arm_order(pair):
    offset = pair % len(ARMS)
    order = list(ARMS[offset:] + ARMS[:offset])
    return order[::-1] if pair // len(ARMS) % 2 else order


def summarize(blocks, seeds, interval):
    require(len(blocks) == len(seeds) and len(seeds) % 7 == 0, "Incomplete matched rotations")
    rotations = len(seeds) // 7
    integer(rotations, 2, 32, "rotations")
    values, endings = {arm: [] for arm in ARMS}, {arm: {} for arm in ARMS}
    for index, block in enumerate(blocks):
        require(block["pair"] == index and block["rotation"] == index // 7
                and block["power"] == SEED_POWERS[index % 7] and block["game_seed"] == seeds[index]
                and [game["arm"] for game in block["games"]] == list(ARMS), "Unmatched block or policy arms")
        for game in block["games"]:
            score = game["focal_sos"]
            require(type(score) in (int, float) and math.isfinite(score) and 0 <= score <= 1
                    and game["termination"] in ("SOLO", "RULE_LIMIT", "ARTIFICIAL_CUTOFF")
                    and game["winner"] in (None, *SEED_POWERS)
                    and (game["winner"] is not None) == (game["termination"] == "SOLO"), "Invalid match outcome")
            arm = game["arm"]
            values[arm].append(score)
            counts = endings[arm]
            key = game["termination"]
            counts[key] = counts.get(key, 0) + 1
            counts["focal_solo_wins"] = counts.get("focal_solo_wins", 0) + (game["winner"] == block["power"])
            counts["opponent_solo_wins"] = counts.get("opponent_solo_wins", 0) + (
                game["winner"] is not None and game["winner"] != block["power"])

    def contrasts(indices, width):
        result = {}
        for name, left, right in CONTRASTS:
            deltas = [values[right][index] - values[left][index] for index in indices]
            rotation_deltas = [math.fsum(deltas[start:start + width]) / width
                               for start in range(0, len(deltas), width)]
            result[name] = {**interval(rotation_deltas), "rotation_deltas": rotation_deltas,
                            "reference_mean": math.fsum(values[left][i] for i in indices) / len(indices),
                            "candidate_mean": math.fsum(values[right][i] for i in indices) / len(indices)}
        return result

    overall = contrasts(list(range(len(seeds))), 7)
    low, high = overall["lower_rate_minus_control"]["rotation_t_interval_95"]
    return {
        "arms": {arm: {"games": len(seeds), "mean_sos": math.fsum(values[arm]) / len(seeds),
                       "endings": endings[arm]} for arm in ARMS},
        "comparisons": overall,
        "by_power": {power: contrasts(list(range(index, len(seeds), 7)), 1)
                     for index, power in enumerate(SEED_POWERS)},
        "evidence": "POSITIVE_LOWER_RATE_EFFECT" if low > 0 else
                    "NEGATIVE_LOWER_RATE_EFFECT" if high < 0 else "INCONCLUSIVE",
    }


def verify_files(directory, files):
    require(all(receipt(relative_file(directory, name)) == pin for name, pin in files.items()),
            f"Published artifact changed: {directory}")


def check_block(path, expected, setup):
    result = read_json(path)
    require(result["schema"] == "jreferee-learning-rate-match-block-v1"
            and all(result[name] is True for name in ("complete", "evaluation_only", "replay_verified"))
            and all(result[name] == expected[name] for name in ("protocol_sha256", "pair", "power", "game_seed"))
            and result["rotation"] == expected["pair"] // 7
            and result["arm_order"] == arm_order(expected["pair"])
            and result["request"] == receipt(path.parent.parent / "request.json")
            and read_json(path.parent.parent / "request.json") == expected, "Native block assignment differs")
    require(set(result["files"]) == {f"{arm}/{name}" for arm in ARMS for name in PAYLOADS},
            "Native archive file set differs")
    verify_files(path.parent, result["files"])
    contract = result["seat_contract"]
    require(set(contract) == set(ARMS), "Native policy arms differ")
    focal = []
    for arm in ARMS:
        require(set(contract[arm]) == set(SEED_POWERS), "Native seat assignment differs")
        for power, seat in contract[arm].items():
            is_focal = power == expected["power"]
            policy = expected["policies"][arm] if is_focal else expected["opponent_policy"]
            value = expected["value"] if is_focal else expected["opponent_value"]
            require(seat["movement_models"]["anchor"] == expected["anchor"]["sha256"]
                    and seat["movement_models"]["gru"] == policy["sha256"]
                    and seat["value_model"]["model_sha256"] == value["sha256"]
                    and all(seat[name] == wanted for name, wanted in {
                        "method": "DIL_PIKL", "candidate_limit": expected["candidates"],
                        "iterations": expected["iterations"], "rollout_count": 1,
                        "rollout_limit": expected["candidates"], "configured_output": "AVERAGE",
                        "root_generator": "COHERENT_GRU_HYBRID", "rollout_generator": "UNIFORM",
                    }.items()), "Native model, generator or search budget differs")
            if is_focal:
                require(seat["movement_models"]["checkpoint"] == setup["exports"][arm]["checkpoint_sha256"]
                        and seat["movement_models"]["dataset"] == setup["exports"][arm]["dataset_cohort_sha256"],
                        "Native policy provenance differs")
                focal.append({name: value for name, value in seat.items() if name != "movement_models"})
            else:
                require(seat == contract["PARENT"][power], "Opponent seat changed between arms")
    require(focal[0] == focal[1] == focal[2], "Focal arms differ beyond policy")
    return result


def prepare(output, source, plan, settings, protocol, protocol_hash, parent, helper):
    container = output / "setup"
    marker = completed(container)
    if marker is None:
        work = attempt(container)
        assets = work / "assets"
        assets.mkdir()
        for role, pin in protocol["assets"].items():
            require(freeze(pin["file"], assets / f"{role}.bin") == {key: pin[key] for key in ("bytes", "sha256")},
                    "Model changed while copying")
        classes, empty = work / "classes", work / "empty-sourcepath"
        classes.mkdir()
        empty.mkdir()
        command = java_command(source, plan)
        process([protocol["compiler"]["file"], "--release", "25", "-encoding", "UTF-8",
                 "-classpath", command[-1], "-sourcepath", empty, "-implicit:none", "-d", classes,
                 output / "runner/src/_app/LearningRateMatchApp.java"],
                work / "compile.log", output, "MATCH BUILD")
        games, collection, manifests = helper.validation_games(source, plan, settings, parent, protocol["workers"])
        require(collection == protocol["parity_collection"] and manifests == protocol["parity_manifests"],
                "Original validation parity cohort changed")
        refs = [(game, position, power) for game in games for position, count in enumerate(game.policy_counts)
                for power in range(count)]
        require(refs, "No original validation parity roots")
        selected = [refs[index] for index in np.linspace(0, len(refs) - 1, min(16, len(refs)), dtype=np.int64)]
        cases = policy_export.synthetic_cases(games[0].spec)
        synthetic = len(cases)
        cases.extend(policy_export.validation_case(game.get(position).policies[power])
                     for game, position, power in selected)
        torch.set_num_threads(1)
        torch.use_deterministic_algorithms(True)
        exports = {}
        for arm in ARMS:
            pin = protocol["policies"][arm]
            model, payload, checksum = load_typed_policy(pin["checkpoint"]["file"], games[0].spec)
            semantics = {"architecture": "typed-gru-v1", "hidden": model.hidden}
            require(checksum == pin["checkpoint"]["sha256"]
                    and payload["anchor_sha256"] == protocol["assets"]["anchor"]["sha256"]
                    and payload["split_seed"] == str(settings.seed) and payload["datasets"] == protocol["datasets"]
                    and inference_identity(model, semantics) == pin["policy_identity"], "Fixed policy lineage differs")
            directory = work / arm
            directory.mkdir()
            cohort = policy_export.write_model(directory / "model.bin", model, payload, checksum,
                                               pin["endpoint_report"]["sha256"], payload["datasets"])
            paths, conditionals = policy_export.write_parity(
                directory / "parity.bin", model, receipt(directory / "model.bin")["sha256"], cases)
            require(inference_identity(model, semantics) == pin["policy_identity"], "Export changed policy weights")
            process(command + ["testing.selfcheck.GruPolicySelfCheck", directory, assets / "anchor.bin"],
                    directory / "parity.log", output, f"{arm} JAVA PARITY")
            exports[arm] = {
                "schema": (policy_export.EXPORT_SCHEMA if getattr(model, "proposal_profile", None) is None
                           else policy_export.export_schema(model)),
                "complete": True, "java_parity_verified": True,
                "policy_identity": pin["policy_identity"], "checkpoint_sha256": checksum,
                "dataset_cohort_sha256": cohort, "training_report_sha256": pin["endpoint_report"]["sha256"],
                "provenance_report_kind": "FROZEN_LEARNING_RATE_DIAGNOSTIC_ENDPOINT",
                "training_performed": False, "synthetic_cases": synthetic, "validation_cases": len(selected),
                "paths": paths, "conditionals": conditionals,
                "files": {name: receipt(directory / name) for name in ("model.bin", "parity.bin", "parity.log")},
            }
            write_json(directory / "export.json", exports[arm])
        for game in games:
            game.verify()
        files = {path.relative_to(work).as_posix(): receipt(path) for path in sorted(work.rglob("*")) if path.is_file()}
        write_json(work / "setup.json", {"schema": SCHEMA, "protocol_sha256": protocol_hash,
                   "complete": True, "exports": exports, "files": files})
        publish(container, work / "setup.json")
        marker = completed(container)
    setup = read_json(marker)
    require(setup["schema"] == SCHEMA and setup["protocol_sha256"] == protocol_hash
            and setup["complete"] is True and set(setup["exports"]) == set(ARMS)
            and all(setup["exports"][arm]["java_parity_verified"] is True
                    and setup["exports"][arm]["policy_identity"] == protocol["policies"][arm]["policy_identity"]
                    for arm in ARMS), "Frozen Java export setup differs")
    require({path.relative_to(marker.parent).as_posix() for path in marker.parent.rglob("*")
             if path.is_file() or path.is_symlink()} == {*setup["files"], "setup.json"},
            "Frozen Java setup file set changed")
    verify_files(marker.parent, setup["files"])
    return marker.parent, setup


def run(source, rate_path, fresh_path, output, workers=12, resume=False):
    source, rate_path, fresh_path, output = (
        Path(path).absolute() for path in (source, rate_path, fresh_path, output))
    integer(workers, 1, 12, "workers")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(location).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for location in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute learning_rate_match.py by file path to use the frozen packages")
    preliminary = read_json(relative_file(fresh_path, "result.json"))
    require(preliminary["schema"] == "jreferee-policy-learning-rate-fresh-validation-v1",
            "Expected the completed fresh-validation diagnostic")
    roots = {source, rate_path, fresh_path, *(Path(name).parent for name in preliminary["input_receipts"]
                                           if Path(name).name == "result.json")}
    for path in roots:
        a, b = path.resolve(), output.resolve()
        require(a != b and a not in b.parents and b not in a.parents, "Use an output directory outside all inputs")
        relative_file(path, "protocol.json")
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
            (runner / "training").mkdir(parents=True, exist_ok=True)
            (runner / "src/_app").mkdir(parents=True, exist_ok=True)
            origins = {"training/learning_rate_match.py": Path(__file__),
                       "training/evaluation.py": Path(__file__).with_name("evaluation.py"),
                       "src/_app/LearningRateMatchApp.java": Path(__file__).parents[1] / "src/_app/LearningRateMatchApp.java"}
            origins.update({f"training/{name}": relative_file(fresh_path, f"runner/training/{name}") for name in HELPERS})
            runner_pins = {}
            for name, origin in origins.items():
                pin = receipt(origin)
                if name.removeprefix("training/") in HELPERS:
                    require(pin == preliminary["runner"][Path(name).name], "Archived diagnostic helper changed")
                if not resume:
                    freeze(origin, runner / name)
                require(receipt(runner / name) == pin, "Experiment runner or helper changed")
                runner_pins[name] = pin
            fresh_helper, rescore, helper = [
                module_file(runner / "training" / name, "match_" + name[:-3]) for name in HELPERS]
            statistics = module_file(runner / "training/evaluation.py", "training.match_statistics")
            require(callable(getattr(statistics, "rotation_interval", None)),
                    "Keep the complete evaluation.py supplied with the earlier ablation")
            pins = {}
            source_pin = rescore.remember(source / "protocol.json", pins)
            require(completed(fresh_path) == fresh_path / "result.json"
                    and completed(rate_path) == rate_path / "result.json", "Prior diagnostic is not published")
            for path in (fresh_path, rate_path):
                rescore.remember(path / "complete.json", pins)
            fresh = rescore.completed(fresh_path, fresh_helper.SCHEMA, source_pin, pins)
            prior = rescore.completed(rate_path, "jreferee-policy-learning-rate-ab-v1", source_pin, pins)
            require(fresh == preliminary and fresh["source_run"] == prior["source_run"] == str(source)
                    and fresh["rate_run"] == str(rate_path) and prior["source_settings"] == fresh["source_settings"] == plan["settings"]
                    and fresh["parent_round"] == prior["parent_round"] == settings.rounds - 1
                    and fresh["source_round"] == prior["source_round"] == settings.rounds
                    and prior["rates"] == {"CONTROL": 1e-4, "LOWER_RATE": 2e-5}
                    and prior["extra_epochs"] == 0 and prior["matched_schedule"] is True
                    and prior["control_reproduced"] is True and prior["initial_policy_and_adam_identical"] is True
                    and fresh["all_saved_predictions_reproduced"] is True
                    and fresh["new_games"] == fresh["fresh_games"] == (8 if settings.development else 96)
                    and all(fresh[name] is False for name in ("training_performed", "promotion_performed",
                            "checkpoint_selection_performed", "fresh_validation_reused_for_fitting_or_selection")),
                    "Prior experiment boundary or policy selection differs")
            for name, pin in fresh["input_receipts"].items():
                rescore.remember(Path(name), pins, pin)
            for name, pin in fresh["runner"].items():
                rescore.remember(relative_file(fresh_path, f"runner/training/{name}"), pins, pin)
            snapshots = {number: snapshot_path(source, number) for number in (settings.rounds - 1, settings.rounds)}
            parent, parent_meta = snapshots[settings.rounds - 1]
            final, final_meta = snapshots[settings.rounds]
            for path, _ in snapshots.values():
                rescore.remember(path / "snapshot.json", pins)
            require(fresh["producer"] == parent_meta["inference_identities"]
                    and prior["parent"]["policy_identity"] == parent_meta["inference_identities"]["policy"]
                    and prior["control"]["policy_identity"] == final_meta["inference_identities"]["policy"],
                    "Fixed policies differ from the source snapshots")
            policies = {}
            for arm in ARMS:
                key = arm.lower()
                directory = relative_file(rate_path, f"checkpoints/{key}/metrics.json").parent
                report = rescore.document(directory / "metrics.json", pins,
                                          prior["artifacts"][f"checkpoints/{key}/metrics.json"])
                require(report == prior[key] and report["policy_identity"] == fresh["checkpoints"][key]["policy_identity"],
                        "Saved learning-rate endpoint changed")
                pin = rescore.remember(directory / "policy.pt", pins, report["files"]["policy.pt"])
                require(pin == prior["artifacts"][f"checkpoints/{key}/policy.pt"]
                        and {"file": str(directory / "policy.pt"), **pin} == fresh["checkpoints"][key]["files"]["policy.pt"],
                        "Saved policy differs from fresh validation")
                policies[arm] = {"checkpoint": {"file": str(directory / "policy.pt"), **pin},
                                 "policy_identity": report["policy_identity"], "policy_steps": report["policy_steps"],
                                 "endpoint_report": {"file": str(directory / "metrics.json"),
                                                     **pins[str(directory / "metrics.json")]}}
            require(len({pin["policy_identity"] for pin in policies.values()}) == 3, "Expected three distinct fixed policies")
            asset_paths = {"anchor": source / "assets/anchor.bin", "value": parent / "value-java/model.bin",
                           "opponent_policy": source / "assets/incumbent/policy-java/model.bin",
                           "opponent_value": source / "assets/incumbent/value.bin"}
            assets = {role: {"file": str(path), **rescore.remember(path, pins)} for role, path in asset_paths.items()}
            collection_path = source / "rounds" / f"{settings.rounds:04d}" / "collection.json"
            collection = rescore.document(collection_path, pins)
            manifests = [row for row in collection["games"] if row["split"] == "VALIDATION"]
            for row in manifests:
                rescore.remember(relative_file(source, row["file"]), pins, row["receipt"])
            ledger = Path(plan["seeds"]["ledger"]).absolute()
            ledger_pin, reservations = fresh_helper.ledger_ranges(ledger)
            rescore.remember(ledger, pins, ledger_pin)
            require({"run": plan["run_id"], "first": plan["seeds"]["first"], "last": plan["seeds"]["last"]} in reservations,
                    "Source seed reservation is absent")
            require(fresh["seeds"] == fresh_helper.fresh_seeds(
                source_pin["sha256"], {arm.lower(): policies[arm]["policy_identity"] for arm in ARMS},
                fresh["fresh_games"], fresh["screened_reservations"]), "Prior fresh-validation seed assignment differs")
            rotations = 2 if settings.development else 32
            seeds = match_seeds(source_pin["sha256"], {arm: policies[arm]["policy_identity"] for arm in ARMS},
                                rotations, reservations, fresh["seeds"])
            protocol = {
                "schema": SCHEMA, "source_run": str(source), "rate_run": str(rate_path), "fresh_run": str(fresh_path),
                "source_protocol": source_pin, "source_settings": plan["settings"], "source_round": settings.rounds,
                "parent_round": settings.rounds - 1, "input_receipts": pins, "runner": runner_pins,
                "compiler": {"file": compiler, **receipt(compiler)}, "workers": workers,
                "rotations": rotations, "matched_blocks": len(seeds), "games": len(seeds) * 3,
                "policies": policies, "assets": assets, "datasets": prior["datasets"],
                "common_value_identity": parent_meta["inference_identities"]["value"],
                "game_ender": settings.game_ender, "candidates": settings.candidates,
                "iterations": settings.evaluation_iterations, "conditioning": "PAPER_PROFILE_BY_ROOT_PHASE",
                "opponents": "SIX_FROZEN_SOURCE_INCUMBENTS", "arm_order": "CYCLIC_AND_REVERSED",
                "seeds": seeds, "seed_design": "SHA256_SOURCE_AND_FIXED_POLICIES_UPPER_POSITIVE_63_BIT",
                "seed_ledger": {"file": str(ledger), **ledger_pin}, "screened_reservations": reservations,
                "excluded_validation_seeds": fresh["seeds"], "seed_ledger_modified": False,
                "game_seeds_reserved": 0, "seed_scope": "EXPERIMENT_LOCAL",
                "parity_collection": {"file": str(collection_path), **pins[str(collection_path)]},
                "parity_manifests": manifests, "export_device": "cpu", "export_threads": 1,
                "primary_comparison": "LOWER_RATE_MINUS_CONTROL_FINAL_SOS",
                "secondary_comparisons": "BOTH_ENDPOINTS_MINUS_PARENT",
                "uncertainty_unit": "COMPLETE_SEVEN_POWER_ROTATION", "interval": "PAIRED_ROTATION_T_95",
                "by_power_intervals": "EXPLORATORY_UNADJUSTED_FOR_MULTIPLE_COMPARISONS",
                "training_performed": False, "optimizer_states_loaded": False, "value_updates": 0,
                "train_game_payloads_opened": False, "fresh_validation_payloads_opened": False,
                "evaluation_archives_used_for_training": False, "checkpoint_selection_performed": False,
                "promotion_performed": False, "incumbent_updated": False, "early_stopping_performed": False,
            }
            if resume:
                require(read_json(output / "protocol.json") == protocol, "Sealed experiment inputs or settings changed")
            else:
                write_json(output / "protocol.json", protocol)
            protocol_hash = receipt(output / "protocol.json")["sha256"]

            def verify_inputs():
                require(receipt(output / "protocol.json")["sha256"] == protocol_hash, "Sealed protocol changed")
                load(source)
                for number, (path, _) in snapshots.items():
                    require(snapshot_path(source, number)[0] == path, "Published source snapshot changed")
                require(fresh_helper.ledger_ranges(ledger) == (ledger_pin, reservations), "Seed ledger changed during matches")
                require(all(receipt(Path(path)) == pin for path, pin in pins.items()), "Input artifact changed")
                require(receipt(compiler) == {key: protocol["compiler"][key] for key in ("bytes", "sha256")}
                        and all(receipt(origins[name]) == pin == receipt(runner / name)
                                for name, pin in runner_pins.items()), "Experiment runner, helper or compiler changed")

            work, setup = prepare(output, source, plan, settings, protocol, protocol_hash, parent, helper)
            verify_inputs()
            command = java_command(source, plan)
            command[-1] = str(work / "classes") + os.pathsep + command[-1]
            template = {
                "schema": "jreferee-learning-rate-match-request-v1", "evaluation_only": True,
                "protocol_sha256": protocol_hash, "source_protocol_sha256": source_pin["sha256"],
                "rotations": rotations, "game_ender": settings.game_ender, "candidates": settings.candidates,
                "iterations": settings.evaluation_iterations,
                **{role: {"file": str(work / "assets" / f"{role}.bin"),
                          **receipt(work / "assets" / f"{role}.bin")} for role in assets},
                "policies": {arm: {"file": str(work / arm / "model.bin"), **receipt(work / arm / "model.bin")} for arm in ARMS},
            }
            requests = [{**template, "pair": index, "power": SEED_POWERS[index % 7], "game_seed": seed}
                        for index, seed in enumerate(seeds)]
            published = completed(output)
            if published is not None:
                require(published == output / "result.json", "Unexpected completion marker")
                result = rescore.completed(output, SCHEMA, source_pin, {})
                verify_files(output, result["artifacts"])
                require(len(result["blocks"]) == len(requests), "Saved matched block count differs")
                blocks = []
                for expected, row in zip(requests, result["blocks"]):
                    path = relative_file(output, row["directory"]) / "result.json"
                    require(receipt(path) == row["receipt"], "Native result changed")
                    native = check_block(path, expected, setup)
                    require(all(row[key] == native[key] for key in ("pair", "rotation", "power", "game_seed", "games")),
                            "Saved per-block outcomes differ")
                    blocks.append(native)
                rebuilt = summarize(blocks, seeds, statistics.rotation_interval)
                if settings.development:
                    rebuilt["evidence"] = "DEVELOPMENT_ONLY"
                require(all(result[key] == value for key, value in rebuilt.items()), "Saved match statistics differ")
                verify_inputs()
                print(f"[RATE MATCH] Already complete; send {published}", flush=True)
                return result
            require(not (output / "result.json").exists(), "Unpublished result exists; preserve it and use a new output")

            def collect(expected, stop):
                container = output / "blocks" / f"{expected['pair']:05d}"
                marker = completed(container)
                reused = marker is not None
                if marker is None:
                    trial = attempt(container)
                    write_json(trial / "request.json", expected)
                    process(command + [APP, trial / "request.json", trial / "match"],
                            trial / "process.log", output, f"MATCH BLOCK {expected['pair']}", stop)
                    marker = trial / "match/result.json"
                    native = check_block(marker, expected, setup)
                    publish(container, marker)
                else:
                    native = check_block(marker, expected, setup)
                    check = attempt(container / "verification")
                    process(command + [APP, "--verify", marker.parent.parent / "request.json", marker.parent],
                            check / "replay.log", output, f"REPLAY BLOCK {expected['pair']}", stop)
                row = {key: native[key] for key in ("pair", "rotation", "power", "game_seed", "games")}
                row.update({"directory": marker.parent.relative_to(output).as_posix(), "receipt": receipt(marker)})
                return row, reused

            print(f"[RATE MATCH] Java parity passed. {len(seeds)} blocks, {len(seeds) * 3} games, {workers} workers.", flush=True)
            collected = parallel(requests, workers, collect, phase="RATE MATCH", unit="matched blocks")
            blocks = [row for row, _ in collected]
            summary = summarize(blocks, seeds, statistics.rotation_interval)
            if settings.development:
                summary["evidence"] = "DEVELOPMENT_ONLY"
            paths = [output / "setup/complete.json", work / "setup.json",
                     *(relative_file(work, name) for name in setup["files"])]
            for expected, row in zip(requests, blocks):
                directory = relative_file(output, row["directory"])
                check_block(directory / "result.json", expected, setup)
                paths.extend([directory / "result.json", directory.parent / "request.json",
                              output / "blocks" / f"{row['pair']:05d}" / "complete.json",
                              *(directory / arm / name for arm in ARMS for name in PAYLOADS)])
            artifacts = {path.relative_to(output).as_posix(): receipt(path) for path in paths}
            verify_files(output, artifacts)
            verify_inputs()
            result = {
                **protocol, "state": "COMPLETED", "protocol_sha256": protocol_hash, **summary,
                "java_parity_verified": True, "replay_verified": True, "blocks": blocks, "artifacts": artifacts,
                "reused_blocks": sum(reused for _, reused in collected),
                "generated_games_this_attempt": 3 * sum(not reused for _, reused in collected),
                "score_semantics": "FINAL_SOS_UNDER_THE_FROZEN_GAME_ENDER",
                "interpretation": "Positive LOWER_RATE-minus-CONTROL final SoS favors the fixed 2e-5 policy. "
                                  "Compare both endpoints with the parent. Every arm uses the parent value and "
                                  "six frozen incumbent opponents under the source deployment search. "
                                  "All fixed seeds and powers enter the report. Uncertainty uses complete "
                                  "seven-power rotations; secondary and country intervals are exploratory. "
                                  "An interval containing zero does not establish equivalence. No promotion.",
            }
            write_json(output / "result.json", result)
            require(read_json(output / "result.json") == result, "Result readback differs")
            publish(output, output / "result.json")
    print(f"[RATE MATCH] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.rate_check, args.fresh_validation, args.output, args.workers, args.resume)