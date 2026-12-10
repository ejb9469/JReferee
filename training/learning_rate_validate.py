"""Score the fixed learning-rate policies on fresh frozen-parent validation games."""

import argparse
from contextlib import closing
import hashlib
import importlib.util
from pathlib import Path
import sqlite3
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--rate-check", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--device", choices=("cpu", "cuda"))
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/learning_rate_validate.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

from neural import self_play_train
from neural.self_play_cache import integer, require
from neural.self_play_model import load_start
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.data import GameTargets
from training.experiment import (
    attempt, completed, java_command, load, publish, request_for, snapshot_path, status,
)
from training.learner import policy_settings
from training.models import inference_identity
from training.runtime import parallel, process


SCHEMA = "jreferee-policy-learning-rate-fresh-validation-v1"
ARMS = ("parent", "control", "lower_rate")
HELPERS = ("learning_rate_check.py", "teacher_validate.py", "teacher_rescore.py",
           "teacher_stability.py", "transfer_audit.py")


def ledger_ranges(path):
    path = Path(path).absolute()
    sidecars = [Path(str(path) + suffix) for suffix in ("-wal", "-shm", "-journal")]
    require(not any(item.exists() for item in sidecars), "Close seed-ledger writers before this diagnostic")
    pin = receipt(path)
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)) as connection:
        rows = connection.execute("SELECT run,first,last FROM reservations ORDER BY first").fetchall()
    require(rows and receipt(path) == pin and not any(item.exists() for item in sidecars),
            "Seed ledger changed while reading")
    result, previous = [], -1
    for name, first, last in rows:
        integer(first, 0, (1 << 63) - 1, "reserved first seed")
        integer(last, first, (1 << 63) - 1, "reserved last seed")
        require(type(name) is str and name and first > previous, "Invalid seed reservation history")
        result.append({"run": name, "first": str(first), "last": str(last)})
        previous = last
    return pin, result


def fresh_seeds(source_hash, identities, count, reservations):
    integer(count, 2, 96, "fixed validation game count")
    prefix = "\n".join((SCHEMA, source_hash, *(identities[arm] for arm in ARMS)))
    seeds = [str((1 << 62) | (int.from_bytes(
        hashlib.sha256(f"{prefix}\n{index}".encode("ascii")).digest()[:8], "big") & ((1 << 62) - 1)))
        for index in range(count)]
    require(len(set(seeds)) == count, "Duplicate fresh validation seed")
    require(all(not (int(row["first"]) <= int(seed) <= int(row["last"]))
                for seed in seeds for row in reservations), "Fresh seed overlaps an existing reservation")
    return seeds


def verify_artifacts(output, artifacts):
    require(all(receipt(relative_file(output, name)) == pin for name, pin in artifacts.items()),
            "Published fresh-validation artifact changed")


def run(source, rate_path, output, workers=8, device=None, resume=False):
    source, rate_path, output = (Path(path).absolute() for path in (source, rate_path, output))
    integer(workers, 1, 8, "workers")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(location).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for location in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute learning_rate_validate.py by file path to use the frozen packages")
    preliminary = read_json(relative_file(rate_path, "result.json"))
    validation_path = Path(preliminary["validation_run"]).absolute()
    full = read_json(relative_file(validation_path, "result.json"))
    stability = Path(full["stability_run"]).absolute()
    upstream = [Path(full[name]).absolute() for name in ("average_run", "distillation_run", "rescore_run")]
    for path in (source, rate_path, validation_path, stability, *upstream):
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
        require(status(source, plan)["learning_complete"] is True, "The source campaign must be complete")
        require(device is None or device == settings.device, "Use the original numerical runtime/device")
        if not resume:
            output.mkdir()
        with locked(output / ".run.lock"):
            runner = output / "runner/training"
            runner.mkdir(parents=True, exist_ok=True)
            runner_pins = {}
            for name in ("learning_rate_validate.py", *HELPERS):
                if not resume:
                    freeze(Path(__file__).with_name(name), runner / name)
                pin = receipt(runner / name)
                require(receipt(Path(__file__).with_name(name)) == pin, "Experiment runner or helper changed")
                runner_pins[name] = pin
            modules = []
            for name in HELPERS:
                spec = importlib.util.spec_from_file_location("fresh_" + name[:-3], runner / name)
                require(spec is not None and spec.loader is not None, "Cannot import diagnostic helper")
                module = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(module)
                modules.append(module)
            rate, validation, rescore, teacher, helper = modules
            pins = {}
            source_pin = rescore.remember(source / "protocol.json", pins)
            require(completed(rate_path) == rate_path / "result.json", "Learning-rate diagnostic is not published")
            rescore.remember(rate_path / "complete.json", pins)
            prior = rescore.completed(rate_path, rate.SCHEMA, source_pin, pins)
            require(prior == preliminary and prior["source_run"] == str(source)
                    and prior["source_settings"] == plan["settings"]
                    and prior["source_round"] == settings.rounds and prior["parent_round"] == settings.rounds - 1
                    and prior["rates"] == {"CONTROL": 1e-4, "LOWER_RATE": 2e-5}
                    and prior["training_labels"] == "ORIGINAL_RECORDED"
                    and prior["conditioning"] == "RECORDED_TRAINING_TYPES"
                    and prior["extra_epochs"] == 0
                    and all(prior[name] is True for name in (
                        "control_reproduced", "initial_policy_and_adam_identical", "matched_schedule")),
                    "Unexpected learning-rate experiment")
            require(full == rescore.document(validation_path / "result.json", pins,
                    prior["input_receipts"][str(validation_path / "result.json")]), "Prior validation report changed")
            selection = rescore.document(stability / "result.json", pins,
                                         prior["input_receipts"][str(stability / "result.json")])
            for name in HELPERS:
                require(runner_pins[name] == prior["runner"][name], "Keep prior Python diagnostic helpers unchanged")
            snapshots = {number: snapshot_path(source, number) for number in (settings.rounds - 1, settings.rounds)}
            parent, parent_meta = snapshots[settings.rounds - 1]
            final, final_meta = snapshots[settings.rounds]
            for path, _ in snapshots.values():
                rescore.remember(path / "snapshot.json", pins)
            training = rescore.document(final / "training.json", pins, final_meta["files"]["training.json"])
            require(prior["datasets"] == training["datasets"]
                    and prior["parent"]["policy_identity"] == parent_meta["inference_identities"]["policy"]
                    and prior["control"]["policy_identity"] == final_meta["inference_identities"]["policy"]
                    and selection["producer_snapshot"] == receipt(parent / "snapshot.json")
                    and selection["producer_identities"] == parent_meta["inference_identities"],
                    "Policy or teacher lineage differs")
            original = prior["original_epochs"]
            require(len(prior["control_updates"]) == len(prior["lower_rate_updates"]) == original,
                    "Incomplete saved update schedule")
            steps = prior["initial_policy_steps"]
            for epoch, (control, lower) in enumerate(zip(prior["control_updates"], prior["lower_rate_updates"]), 1):
                rate.matched_update(control["update"], lower["update"])
                steps += control["update"]["steps"]
                require(control["epoch"] == lower["epoch"] == epoch and control["policy_and_adam_identical"] is True
                        and control["policy_steps"] == lower["policy_steps"] == steps, "Saved update counters differ")
            require(steps == prior["control"]["policy_steps"] == prior["lower_rate"]["policy_steps"]
                    == training["optimizer_steps"]["policy"], "Original endpoint differs")
            checkpoints = {}
            for arm in ARMS:
                record = prior[arm]
                directory = relative_file(rate_path, f"checkpoints/{arm}/metrics.json").parent
                require(rescore.document(directory / "metrics.json", pins,
                        prior["artifacts"][f"checkpoints/{arm}/metrics.json"]) == record, "Saved endpoint changed")
                files = {}
                for name in ("policy.pt", "validation-metrics.jsonl"):
                    pin = rescore.remember(directory / name, pins, record["files"][name])
                    require(pin == prior["artifacts"][f"checkpoints/{arm}/{name}"], "Endpoint receipts differ")
                    files[name] = {"file": str(directory / name), **pin}
                checkpoints[arm] = {
                    "name": "PARENT" if arm == "parent" else "ORIGINAL_UPDATE",
                    "epoch": 0 if arm == "parent" else original, "policy_identity": record["policy_identity"],
                    "policy_steps": record["policy_steps"], "files": files,
                }
            old_games, collection, manifests = helper.validation_games(source, plan, settings, parent, workers)
            require(collection == selection["collection"] and manifests == selection["validation_manifests"],
                    "Original validation cohort differs")
            rescore.remember(Path(collection["file"]), pins, {key: collection[key] for key in ("bytes", "sha256")})
            for row in manifests:
                rescore.remember(relative_file(source, row["file"]), pins, row["receipt"])
            old_refs, old_metadata, _ = validation.full_cohort(old_games, selection, teacher)
            old_cohort = {"games": len(old_games), "positions": sum(len(game.offsets) for game in old_games),
                          "policy_roots": len(old_refs)}
            require(old_cohort == prior["cohort"]["VALIDATION"], "Saved validation counts differ")
            runtime_settings = policy_settings(settings, settings.rounds)
            runtime = self_play_train.configure(runtime_settings)
            require(runtime == prior["runtime"] == training["runtime"], "The original numerical runtime is required")
            ledger = Path(plan["seeds"]["ledger"]).absolute()
            ledger_pin, reservations = ledger_ranges(ledger)
            rescore.remember(ledger, pins, ledger_pin)
            require({"run": plan["run_id"], "first": plan["seeds"]["first"], "last": plan["seeds"]["last"]}
                    in reservations, "Source seed reservation is absent")
            count = 8 if settings.development else 96
            seeds = fresh_seeds(source_pin["sha256"],
                                {arm: checkpoints[arm]["policy_identity"] for arm in ARMS}, count, reservations)
            template = request_for(source, plan, settings, settings.rounds,
                                   {"seed": seeds[0], "split": "VALIDATION"}, parent)
            template.pop("seed")
            for role in ("anchor", "policy", "value"):
                pin = template[role]
                rescore.remember(Path(pin["file"]), pins, {key: pin[key] for key in ("bytes", "sha256")})
            requests = [{**template, "seed": seed} for seed in seeds]
            protocol = {
                "schema": SCHEMA, "source_run": str(source), "rate_run": str(rate_path),
                "source_protocol": source_pin, "input_receipts": pins, "runner": runner_pins,
                "source_round": settings.rounds, "parent_round": settings.rounds - 1,
                "source_settings": plan["settings"], "checkpoints": checkpoints,
                "producer": parent_meta["inference_identities"], "request_template": template,
                "generation_workers": workers, "data_read_workers": workers, "inference_processes": 1,
                "runtime": runtime, "fresh_games": count, "split": "VALIDATION", "seeds": seeds,
                "seed_design": "SHA256_SOURCE_AND_FIXED_POLICIES_UPPER_POSITIVE_63_BIT",
                "seed_ledger": {"file": str(ledger), **ledger_pin}, "screened_reservations": reservations,
                "seed_ledger_modified": False, "game_seeds_reserved": 0, "seed_scope": "EXPERIMENT_LOCAL",
                "old_validation": old_cohort, "reference": "FRESH_FROZEN_PARENT_RECORDED_LABELS",
                "conditioning": "RECORDED_TRAINING_TYPES",
                "primary_comparison": "LOWER_RATE_MINUS_CONTROL_FRESH_NONOPENING_VALIDATION_GAME_MEAN_CE",
                "secondary_comparisons": "BOTH_ENDPOINTS_MINUS_PARENT_ALL_AND_NONOPENING_VALIDATION",
                "bootstrap": prior["bootstrap"], "fresh_validation_reused_for_fitting_or_selection": False,
                "training_performed": False, "optimizer_states_loaded": False, "value_updates": 0,
                "label_averaging_performed": False, "train_game_payloads_opened": False,
                "older_validation_payloads_opened": False, "evaluation_match_payloads_opened": False,
                "checkpoint_selection_performed": False, "promotion_performed": False,
                "early_stopping_performed": False, "saved_metric_tolerance": helper.LOSS_TOLERANCE,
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
                for game in old_games:
                    game.verify()
                require(ledger_ranges(ledger) == (ledger_pin, reservations), "Seed ledger changed during validation")
                require(all(receipt(Path(path)) == pin for path, pin in pins.items()), "Input artifact changed")
                require(all(receipt(Path(__file__).with_name(name)) == pin == receipt(runner / name)
                            for name, pin in runner_pins.items()), "Experiment runner or helper changed")

            published = completed(output)
            if published is not None:
                require(published == output / "result.json", "Unexpected completion marker")
                result = rescore.completed(output, SCHEMA, source_pin, {})
                verify_inputs()
                verify_artifacts(output, result["artifacts"])
                print(f"[FRESH RATE] Already complete; send {published}", flush=True)
                return result
            require(not (output / "result.json").exists(),
                    "Unpublished result exists; preserve this output and use a new directory")
            scoring = attempt(output / "scoring")
            anchor = template["anchor"]["sha256"]

            def measure(arm, games, references, metadata, stream, saved=None):
                checkpoint = checkpoints[arm]
                path = Path(checkpoint["files"]["policy.pt"]["file"])
                model, _, _ = load_start(path, games[0].spec, anchor, settings.seed)
                semantics = {"architecture": "typed-gru-v1", "hidden": model.hidden}
                require(inference_identity(model, semantics) == checkpoint["policy_identity"], "Policy identity differs")
                model.to(runtime_settings.device)
                probe = {} if saved is None else {
                    key: {"targets": {"ORIGINAL": row["target"]}, "log_probabilities": row["log_probabilities"],
                          "metrics": {"ORIGINAL": {name: row[name] for name in helper.METRICS}}}
                    for key, row in saved.items()}
                rows, reproduction = validation.measure(
                    model, references, metadata, saved, probe, runtime_settings, helper, stream, checkpoint, arm.upper())
                require(inference_identity(model, semantics) == checkpoint["policy_identity"], "Inference changed policy")
                return rows, reproduction

            reproduced = {}
            with (scoring / "old-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
                for arm in ARMS:
                    checkpoint = checkpoints[arm]
                    saved = validation.saved_rows(Path(checkpoint["files"]["validation-metrics.jsonl"]["file"]),
                        old_metadata, set(old_metadata), checkpoint, arm.upper(), True)
                    require(all(all(row[name] == old_metadata[key][name]
                                    for name in (*validation.GROUPS, "deployment_profile"))
                                for key, row in saved.items()), "Saved validation metadata differs")
                    rate.reproduce_summary(rate.summaries(list(saved.values()), helper, rescore, validation),
                                           prior[arm]["validation"], helper, validation)
                    rows, reproduced[arm] = measure(arm, old_games, old_refs, old_metadata, stream, saved)
                    reproduced[arm]["saved_summary_max_error"] = rate.reproduce_summary(
                        rate.summaries(rows, helper, rescore, validation), prior[arm]["validation"], helper, validation)
            write_json(scoring / "reproduction.json", reproduced)
            verify_inputs()
            print(f"[FRESH RATE] All three saved policies reproduced. Collecting {count} fixed VALIDATION games.", flush=True)

            def collect(expected, stop):
                container = output / "games" / expected["seed"]
                marker = completed(container)
                reused = marker is not None
                if marker is None:
                    work = attempt(container)
                    write_json(work / "request.json", expected)
                    process(java_command(source, plan) + ["_app.LearningGameApp", work / "request.json", work / "cache"],
                            work / "process.log", source, f"FRESH VALIDATION {expected['seed']}", stop)
                    game = GameTargets(work / "cache", expected)
                    publish(container, game.path / "manifest.json")
                else:
                    game = GameTargets(marker.parent, expected)
                return game, reused

            collected = parallel(requests, workers, collect, phase="FRESH VALIDATION", unit="games")
            games = [game for game, _ in collected]
            require([str(game.seed) for game in games] == seeds
                    and not ({game.key for game in games} & {game.key for game in old_games}),
                    "Fresh validation assignment overlaps old games")
            game_records = [{"seed": str(game.seed), "split": game.split,
                             "file": (game.path / "manifest.json").relative_to(output).as_posix(),
                             "receipt": game.pin} for game in games]
            collection_report = {"schema": SCHEMA, "protocol_sha256": protocol_hash, "complete": True,
                                 "producer": parent_meta["inference_identities"], "games": game_records}
            if (output / "collection.json").exists():
                require(read_json(output / "collection.json") == collection_report, "Saved fresh collection changed")
            else:
                write_json(output / "collection.json", collection_report)
            no_probe = {"selection": {game.key: [] for game in games}, "positions_per_game": 0,
                        "cohort": {"power_roots": 0}}
            references, metadata, _ = validation.full_cohort(games, no_probe, teacher)
            require({row["game"] for row in metadata.values() if row["deployment_profile"] != "OPENING"}
                    == {game.key for game in games}, "Fresh game has no non-opening roots")
            measured, measurements = {}, {}
            with (scoring / "fresh-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
                for arm in ARMS:
                    measured[arm], reproduction = measure(arm, games, references, metadata, stream)
                    measurements[arm] = {"scoring": reproduction,
                                         "validation": rate.summaries(measured[arm], helper, rescore, validation)}
            comparisons = {
                name: rate.compare(measured[left], measured[right], helper, rescore, validation)
                for name, left, right in (("lower_rate_minus_control", "control", "lower_rate"),
                                         ("control_minus_parent", "parent", "control"),
                                         ("lower_rate_minus_parent", "parent", "lower_rate"))
            }
            verify_inputs()
            for game in games:
                game.verify()
            paths = [output / "collection.json", *(scoring / name for name in
                     ("old-metrics.jsonl", "reproduction.json", "fresh-metrics.jsonl"))]
            for game in games:
                paths.extend([output / "games" / str(game.seed) / "complete.json", game.path / "manifest.json",
                              *(game.path / name for name in game.manifest["files"])])
            artifacts = {path.relative_to(output).as_posix(): receipt(path) for path in paths}
            verify_artifacts(output, artifacts)
            result = {
                **protocol, "state": "COMPLETED", "protocol_sha256": protocol_hash,
                "evidence": "DEVELOPMENT_ONLY" if settings.development else "FRESH_COHORT_FIXED_LEARNING_RATE_CHECK",
                "all_saved_predictions_reproduced": True, "reproduction": reproduced,
                "new_games": len(games), "reused_games": sum(reused for _, reused in collected),
                "generated_games_this_attempt": sum(not reused for _, reused in collected),
                "fresh_movement_searches": sum(len(game.offsets) for game in games),
                "cohort": {"split": "VALIDATION", "games": len(games),
                           "positions": sum(len(game.offsets) for game in games), "policy_roots": len(references)},
                "results": measurements, "comparisons": comparisons, "collection": game_records,
                "scoring_attempt": scoring.relative_to(output).as_posix(), "artifacts": artifacts,
                "interpretation": "Negative LOWER_RATE-minus-CONTROL non-opening CE favors the fixed 2e-5 endpoint. "
                                  "Compare both endpoints with the parent. These games were generated by the same "
                                  "frozen parent teacher, with fresh seeds fixed before generation and no fitting. "
                                  "All games enter the report; no early stopping or replacement seeds. The "
                                  "primary endpoint is predeclared; secondary and subgroup intervals are exploratory "
                                  "without multiplicity correction. Recorded-type teacher-label loss is distinct "
                                  "from playing strength. No promotion is performed.",
            }
            write_json(output / "result.json", result)
            require(read_json(output / "result.json") == result, "Result readback differs")
            publish(output, output / "result.json")
    print(f"[FRESH RATE] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.rate_check, args.output, args.workers, args.device, args.resume)