"""Compare saved original-label and averaged-label policies on full VALIDATION."""

import argparse
import importlib.util
import json
import math
from pathlib import Path
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--average", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--device", choices=("cpu", "cuda"))
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/teacher_validate.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

import torch

from neural import self_play_train
from neural.self_play_cache import POWERS, integer, parse, require
from neural.self_play_model import load_start
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.experiment import completed, load, publish, snapshot_path, status
from training.learner import policy_settings
from training.models import inference_identity


SCHEMA = "jreferee-teacher-full-validation-v1"
AVERAGE_SCHEMA = "jreferee-teacher-average-ab-v1"
FIT_SCHEMA = "jreferee-fixed-data-distillation-check-v1"
HELPERS = ("teacher_rescore.py", "teacher_stability.py", "transfer_audit.py")
GROUPS = ("recorded_lambda", "unit_bucket", "power", "probe_cohort")
IDENTITY = ("key", "game", "seed", "position", "power", "collection_round", "units", "candidates", "recorded_type")


def reference_key(reference):
    game, index, ordinal = reference
    return f"{game.key}:{index}:{ordinal}"


def full_cohort(games, selection, teacher):
    require(set(selection["selection"]) == {game.key for game in games}, "Selected game cohort differs")
    references, metadata = [], {}
    for game in sorted(games, key=lambda g: (g.round, g.seed)):
        require(game.split == "VALIDATION", "Only VALIDATION games may be scored")
        indices = teacher.selected_positions(game, selection["positions_per_game"])
        require(indices == selection["selection"][game.key], "Saved position selection differs")
        for index in range(len(game.offsets)):
            for ordinal, root in enumerate(game.get(index).policies):
                reference = (game, index, ordinal)
                key = reference_key(reference)
                units = len(root.locations)
                opening = root.context[1:] == (1, 1901)
                require(not opening or index not in indices, "Probe includes an opening")
                references.append(reference)
                metadata[key] = {
                    "key": key, "game": game.key, "seed": str(game.seed), "position": index,
                    "power": POWERS[root.context[0]], "collection_round": str(game.round),
                    "units": units, "candidates": len(root.actions), "recorded_lambda": str(root.types[0]),
                    "recorded_type": f"{game.request['profile']}/lambda={root.types[0]}",
                    "unit_bucket": "1-3" if units <= 3 else "4-6" if units <= 6 else "7+",
                    "deployment_profile": "OPENING" if opening else "STANDARD",
                    "probe_cohort": "PROBED" if index in indices else "OPENING" if opening else "OTHER_NONOPENING",
                }
    selected = {key for key, row in metadata.items() if row["probe_cohort"] == "PROBED"}
    require(len(metadata) == len(references) and len(selected) == selection["cohort"]["power_roots"],
            "Full or selected root cohort differs")
    return references, metadata, selected


def saved_rows(path, metadata, selected, checkpoint, arm, probe):
    wanted = selected if probe else set(metadata)
    rows = {}
    with path.open("rb") as stream:
        for line in stream:
            require(len(line) <= 1024 * 1024, "Oversized saved metric row")
            row = parse(line)
            if not probe and row["split"] == "TRAIN":
                continue
            require(probe or row["split"] == "VALIDATION", "Unexpected saved metric split")
            key = row["key"]
            require(key in wanted and key not in rows
                    and all(row[name] == metadata[key][name] for name in IDENTITY),
                    "Saved validation root identity differs")
            if probe and arm == "CONTROL":
                require(row["checkpoint"] == checkpoint["name"], "Saved control checkpoint differs")
            else:
                require(row["epoch"] == checkpoint["epoch"], "Saved checkpoint epoch differs")
            if probe:
                require(row["recorded_lambda"] == metadata[key]["recorded_lambda"], "Saved conditioning differs")
            rows[key] = row
    require(set(rows) == wanted, "Missing saved validation roots")
    return rows


def grouped(rows, helper, rescore, intervals=False):
    return {
        "overall": rescore.summary(rows, helper, intervals),
        **{"by_" + field: {
            value: rescore.summary([row for row in rows if row[field] == value], helper, intervals)
            for value in sorted({row[field] for row in rows})} for field in GROUPS},
    }


def compare(before, after, helper, rescore):
    require(all(all(left[field] == right[field] for field in (*IDENTITY, *GROUPS))
                for left, right in zip(before, after)), "Paired validation metadata differs")
    return grouped(rescore.paired(before, after, helper), helper, rescore, True)


def close(actual, expected, message, helper):
    require(math.isfinite(actual) and math.isfinite(expected)
            and math.isclose(actual, expected, **helper.LOSS_TOLERANCE), message)
    return abs(actual - expected)


@torch.inference_mode()
def measure(model, references, metadata, saved, probe, runtime, helper, stream, checkpoint, arm):
    model.eval()
    rows, errors = [], dict.fromkeys(helper.METRICS, 0.0)
    probe_errors = dict.fromkeys(helper.METRICS, 0.0)
    loss_error = logp_error = 0.0
    for start in range(0, len(references), runtime.batch_size):
        batch = references[start:start + runtime.batch_size]
        roots = [game.get(index).policies[ordinal] for game, index, ordinal in batch]
        scores = helper.score_candidates(model, roots, runtime)
        losses = self_play_train._cross_entropies(model, roots, runtime)
        for reference, root, logp, loss in zip(batch, roots, scores, losses):
            key = reference_key(reference)
            values = helper.policy_metrics(logp, root.probabilities, len(root.locations))[0]
            loss_error = max(loss_error, close(values["full_action_ce_nats"], loss,
                                               "Full-validation scoring differs from the frozen loss", helper))
            if saved is not None:
                for name in helper.METRICS:
                    errors[name] = max(errors[name], close(values[name], saved[key][name],
                                       f"Saved control {name} did not reproduce at {key}", helper))
            if key in probe:
                prior = probe[key]
                require(prior["targets"]["ORIGINAL"] == list(root.probabilities)
                        and len(prior["log_probabilities"]) == len(logp), "Saved probe target or pool differs")
                expected = helper.policy_metrics(prior["log_probabilities"], root.probabilities, len(root.locations))[0]
                require(expected == prior["metrics"]["ORIGINAL"], "Saved probe arithmetic differs")
                for actual, old in zip(logp, prior["log_probabilities"]):
                    logp_error = max(logp_error, close(actual, old, f"Saved probe action score differs at {key}", helper))
                for name in helper.METRICS:
                    probe_errors[name] = max(probe_errors[name], close(values[name], expected[name],
                                             f"Saved probe {name} did not reproduce at {key}", helper))
            row = {**metadata[key], **values}
            rows.append(row)
            stream.write(json.dumps({
                "checkpoint": checkpoint["name"], "epoch": checkpoint["epoch"], "arm": arm,
                **row, "log_probabilities": logp, "target": list(root.probabilities),
            }, allow_nan=False) + "\n")
        if start == 0 or start + runtime.batch_size >= len(references) or start % (100 * runtime.batch_size) == 0:
            print(f"[FULL VALIDATION] {checkpoint['name']} {arm}: "
                  f"{min(start + runtime.batch_size, len(references))}/{len(references)} roots", flush=True)
    return rows, {
        "passed": True, "full_control_roots_reproduced": len(saved) if saved is not None else 0,
        "probe_roots_reproduced": len(probe), "maximum_control_metric_errors": errors if saved is not None else None,
        "maximum_probe_metric_errors": probe_errors, "maximum_probe_log_probability_error": logp_error,
        "maximum_frozen_loss_difference": loss_error,
    }


def run(source, average, output, workers=8, device=None):
    source, average, output = (Path(path).absolute() for path in (source, average, output))
    integer(workers, 1, 8, "validation read workers")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(location).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for location in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute teacher_validate.py by file path to use the frozen packages")
    preliminary = read_json(relative_file(average, "result.json"))
    rescore_path, stability, distillation = (
        Path(preliminary[name]).absolute() for name in ("rescore_run", "stability_run", "distillation_run"))
    for path in (source, average, rescore_path, stability, distillation):
        a, b = path.resolve(), output.resolve()
        require(a != b and a not in b.parents and b not in a.parents, "Use an output directory outside all inputs")
        relative_file(path, "protocol.json")
    relative_file(output, "protocol.json")
    require(not output.exists() and output.parent.is_dir(), "Choose an unused output directory")
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "The source campaign must be complete")
        require(device is None or device == settings.device, "Use the original numerical runtime/device")
        output.mkdir()
        runner = output / "runner/training"
        runner.mkdir(parents=True)
        runner_pins = {name: freeze(Path(__file__).with_name(name), runner / name)
                       for name in ("teacher_validate.py", *HELPERS)}
        modules = []
        for name in HELPERS:
            spec = importlib.util.spec_from_file_location("full_" + name[:-3], runner / name)
            require(spec is not None and spec.loader is not None, "Cannot import diagnostic helper")
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
            modules.append(module)
        rescore, teacher, helper = modules
        pins = {}
        source_pin = rescore.remember(source / "protocol.json", pins)
        require(completed(average) == average / "result.json", "Averaging experiment is not published")
        rescore.remember(average / "complete.json", pins)
        averaged = rescore.completed(average, AVERAGE_SCHEMA, source_pin, pins)
        require(averaged == preliminary and averaged["control_reproduced"] is True
                and averaged["source_round"] == settings.rounds and averaged["parent_round"] == settings.rounds - 1
                and averaged["validation_relabeling_performed"] is False, "Unexpected averaging experiment")
        prior = {}
        for path, schema in ((rescore_path, rescore.SCHEMA), (stability, teacher.SCHEMA), (distillation, FIT_SCHEMA)):
            prior[schema] = rescore.completed(path, schema, source_pin, pins)
            for name in ("protocol.json", "result.json"):
                require(pins[str(path / name)] == averaged["input_receipts"][str(path / name)],
                        "Upstream diagnostic differs from the averaging inputs")
        scoring, selection, fitting = (prior[schema] for schema in (rescore.SCHEMA, teacher.SCHEMA, FIT_SCHEMA))
        for name in HELPERS:
            require(runner_pins[name] == averaged["runner"]["training/" + name] == scoring["runner"][name],
                    "Keep the prior Python diagnostic helpers unchanged")
        labels = rescore.document(average / "label-index.json", pins, averaged["artifacts"]["label-index.json"])
        require(labels == averaged["labels"] and labels["split"] == "TRAIN"
                and labels["protocol_sha256"] == averaged["protocol_sha256"], "Averaged-label provenance differs")
        snapshots = {number: snapshot_path(source, number) for number in (settings.rounds - 1, settings.rounds)}
        parent, parent_meta = snapshots[settings.rounds - 1]
        final, final_meta = snapshots[settings.rounds]
        training = rescore.document(final / "training.json", pins, final_meta["files"]["training.json"])
        require(selection["validation_round"] == fitting["source_round"] == settings.rounds
                and selection["producer_snapshot_round"] == fitting["parent_round"] == settings.rounds - 1
                and selection["producer_snapshot"] == receipt(parent / "snapshot.json")
                and selection["producer_identities"] == parent_meta["inference_identities"]
                and fitting["source_settings"] == plan["settings"]
                and fitting["datasets"] == averaged["datasets"] == training["datasets"]
                and fitting["source_training"] == receipt(final / "training.json")
                and fitting["reproduction"]["passed"] is True and scoring["all_saved_metrics_reproduced"] is True
                and averaged["original_epochs"] == fitting["original_epochs"]
                and averaged["extra_epochs"] == fitting["extra_epochs"], "Source update lineage differs")
        games, collection, manifests = helper.validation_games(source, plan, settings, parent, workers)
        require(collection == selection["collection"] and manifests == selection["validation_manifests"],
                "Full validation assignment differs from the prior probe")
        rescore.remember(Path(collection["file"]), pins, {k: collection[k] for k in ("bytes", "sha256")})
        for row in manifests:
            rescore.remember(relative_file(source, row["file"]), pins, row["receipt"])
        references, metadata, selected = full_cohort(games, selection, teacher)
        cohort = {"games": len(games), "positions": sum(len(game.offsets) for game in games),
                  "policy_roots": len(references)}
        require(cohort == fitting["cohort"]["VALIDATION"] and averaged["validation_cohort"] == scoring["cohort"]
                and len(selected) == scoring["cohort"]["power_roots"], "Full or selected validation counts differ")
        checkpoints = rescore.checkpoint_inputs(distillation, fitting, snapshots, pins)
        require(checkpoints == scoring["checkpoints"], "Saved checkpoint schedule differs")
        epoch_records = {row["epoch"]: row for row in averaged["epochs"]}
        require(len(epoch_records) == len(averaged["epochs"]) == len(fitting["epochs"])
                and len(averaged["control_epochs"]) == len(fitting["epochs"]), "A/B epoch schedule differs")
        for old, control, treatment in zip(fitting["epochs"], averaged["control_epochs"], averaged["epochs"]):
            require(old["epoch"] == control["epoch"] == treatment["epoch"]
                    and old["policy_identity"] == control["policy_identity"] and control["policy_and_adam_identical"] is True
                    and old["policy_steps"] == control["policy_steps"] == treatment["policy_steps"]
                    and old["update"] == control["update"]
                    and {k: v for k, v in (control["update"] or {}).items() if k != "online_ce"}
                    == {k: v for k, v in (treatment["update"] or {}).items() if k != "online_ce"},
                    "Saved A/B control or matched schedule differs")
        for checkpoint in checkpoints:
            epoch = checkpoint["epoch"]
            record = epoch_records[epoch]
            stage = relative_file(average, averaged["fitting_attempt"])
            files = {
                "average_policy": stage / "average" / f"{epoch:04d}" / "policy.pt",
                "average_metrics": stage / "average" / f"{epoch:04d}" / "metrics.json",
                "control_probe": stage / "control" / f"{epoch:04d}" / "root-metrics.jsonl",
                "average_probe": stage / "average" / f"{epoch:04d}" / "root-metrics.jsonl",
            }
            for name, path in files.items():
                pin = rescore.remember(path, pins, averaged["artifacts"][path.relative_to(average).as_posix()])
                if name in ("average_policy", "average_probe"):
                    require(pin == record["files"][path.name], "Treatment checkpoint receipt differs")
            require(read_json(files["average_metrics"]) == record, "Treatment epoch report differs")
            checkpoint["average_policy"] = {"file": str(files["average_policy"]), **pins[str(files["average_policy"])]}
            checkpoint["average_identity"] = record["policy_identity"]
            checkpoint["probe_files"] = {arm: str(files[arm.lower() + "_probe"]) for arm in ("CONTROL", "AVERAGE")}
        runtime_settings = policy_settings(settings, settings.rounds)
        runtime = self_play_train.configure(runtime_settings)
        require(runtime == training["runtime"] == fitting["runtime"] == averaged["runtime"],
                "The original numerical runtime is required")
        anchor = receipt(source / "assets/anchor.bin")["sha256"]
        protocol = {
            "schema": SCHEMA, "source_run": str(source), "average_run": str(average), "source_protocol": source_pin,
            "distillation_run": str(distillation), "rescore_run": str(rescore_path), "stability_run": str(stability),
            "source_round": settings.rounds, "parent_round": settings.rounds - 1,
            "input_receipts": pins, "runner": runner_pins, "checkpoints": checkpoints,
            "data_read_workers": workers, "inference_processes": 1, "runtime": runtime,
            "cohort": {**cohort, "split": "VALIDATION"}, "previous_probe": scoring["cohort"],
            "reference": "ORIGINAL_RECORDED_LABELS", "conditioning": "RECORDED_TRAINING_TYPES",
            "primary_comparison": "AVERAGE_MINUS_CONTROL_AFTER_ORIGINAL_UPDATE_FULL_VALIDATION_GAME_MEAN_CE",
            "subgroup_fields": list(GROUPS), "bootstrap": scoring["bootstrap"],
            "training_performed": False, "optimizer_states_loaded": False, "new_searches": 0,
            "new_games": 0, "game_seeds_reserved": 0, "train_game_payloads_opened": False,
            "train_label_native_payloads_opened": False, "older_validation_payloads_opened": False,
            "evaluation_match_payloads_opened": False, "checkpoint_selection_performed": False,
            "promotion_performed": False, "validation_reused_for_diagnosis": True,
            "saved_metric_tolerance": helper.LOSS_TOLERANCE,
        }
        write_json(output / "protocol.json", protocol)
        results, baseline, original = [], None, None
        with (output / "root-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
            for checkpoint in checkpoints:
                epoch = checkpoint["epoch"]
                full = saved_rows(Path(checkpoint["saved_metrics"]["file"]), metadata, selected, checkpoint, "CONTROL", False)
                require(helper.summary(list(full.values())) == fitting["epochs"][epoch]["measurements"]["VALIDATION"]["overall"],
                        "Saved full-validation aggregate differs")
                measured, reproduction = {}, {}
                for arm in ("CONTROL", "AVERAGE"):
                    probe = saved_rows(Path(checkpoint["probe_files"][arm]), metadata, selected, checkpoint, arm, True)
                    probe_rows = [{**metadata[key], **row["metrics"]["ORIGINAL"]} for key, row in probe.items()]
                    require(rescore.grouped(probe_rows, helper) == epoch_records[epoch]["validation"][arm.lower()]["ORIGINAL"],
                            "Saved probe aggregate differs")
                    policy = checkpoint["policy" if arm == "CONTROL" else "average_policy"]["file"]
                    identity = checkpoint["policy_identity" if arm == "CONTROL" else "average_identity"]
                    model, _, _ = load_start(Path(policy), games[0].spec, anchor, settings.seed)
                    description = {"architecture": "typed-gru-v1", "hidden": model.hidden}
                    require(inference_identity(model, description) == identity, "Policy identity differs")
                    model.to(runtime_settings.device)
                    measured[arm], reproduction[arm] = measure(
                        model, references, metadata, full if arm == "CONTROL" else None, probe,
                        runtime_settings, helper, stream, checkpoint, arm)
                    require(inference_identity(model, description) == identity, "Inference changed the policy")
                    del model
                record = {
                    "checkpoint": checkpoint["name"], "epoch": epoch, "reproduction": reproduction,
                    "control": grouped(measured["CONTROL"], helper, rescore),
                    "average": grouped(measured["AVERAGE"], helper, rescore),
                    "average_minus_control": compare(measured["CONTROL"], measured["AVERAGE"], helper, rescore),
                }
                if baseline is None:
                    require(measured["CONTROL"] == measured["AVERAGE"], "A/B parent predictions differ")
                    baseline = measured
                else:
                    record["change_from_parent"] = {
                        arm: compare(baseline[arm], measured[arm], helper, rescore) for arm in measured}
                if checkpoint["name"] == "ORIGINAL_UPDATE":
                    original = measured
                elif original is not None:
                    record["change_from_original_update"] = {
                        arm: compare(original[arm], measured[arm], helper, rescore) for arm in measured}
                results.append(record)
        load(source)
        for number, (path, _) in snapshots.items():
            require(snapshot_path(source, number)[0] == path, "Published source snapshot changed")
        for game in games:
            game.verify()
        require(all(receipt(Path(path)) == pin for path, pin in pins.items()), "Input artifact changed during inference")
        require(all(receipt(Path(__file__).with_name(name)) == pin == receipt(runner / name)
                    for name, pin in runner_pins.items()), "Diagnostic runner or helper changed")
        result = {
            **protocol, "state": "COMPLETED", "protocol_sha256": receipt(output / "protocol.json")["sha256"],
            "evidence": "DEVELOPMENT_ONLY" if settings.development else "FULL_VALIDATION_LABEL_AVERAGING_CHECK",
            "all_saved_metrics_reproduced": True, "results": results,
            "root_metrics": {"file": "root-metrics.jsonl", **receipt(output / "root-metrics.jsonl")},
            "interpretation": "Negative paired CE/KL changes favor the later policy or AVERAGE arm. All roots use "
                              "original labels. PROBED, OTHER_NONOPENING and OPENING partition the same validation "
                              "games; the complement is not independent confirmation. Whole-action and per-unit "
                              "CE have different length weighting. Intervals are exploratory game-bootstrap "
                              "intervals without multiplicity correction. No playing-strength or promotion evidence.",
        }
        write_json(output / "result.json", result)
        require(read_json(output / "result.json") == result, "Result readback differs")
        publish(output, output / "result.json")
    print(f"[FULL VALIDATION] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.average, args.output, args.workers, args.device)