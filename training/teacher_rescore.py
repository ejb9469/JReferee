"""Rescore saved policies against original and fresh-seed-averaged teacher labels."""

import argparse
import importlib.util
import json
import math
from pathlib import Path
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--stability", type=Path, required=True)
    parser.add_argument("--distillation", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--device", choices=("cpu", "cuda"))
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/teacher_rescore.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

import numpy as np
import torch

from neural import self_play_train
from neural.self_play_cache import POWERS, integer, parse, require
from neural.self_play_model import load_start
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.experiment import load, snapshot_path, status
from training.learner import policy_settings
from training.models import inference_identity
from training.runtime import parallel


SCHEMA = "jreferee-teacher-rescore-v1"
TARGETS = ("ORIGINAL", "FRESH_BASE", "FRESH_LONG")
BOOTSTRAP_SAMPLES = 20000
BOOTSTRAP_SEED = 20261205
INTERVAL_METRICS = ("full_action_ce_nats", "conditional_pool_kl_nats")


def remember(path, pins, expected=None):
    pin = receipt(path)
    require(expected is None or pin == expected, f"Artifact receipt differs: {path}")
    require(str(path) not in pins or pins[str(path)] == pin, f"Artifact changed during reading: {path}")
    pins[str(path)] = pin
    return pin


def document(path, pins, expected=None):
    return read_json(path, remember(path, pins, expected))


def completed(directory, schema, source_pin, pins):
    protocol_path = relative_file(directory, "protocol.json")
    protocol = document(protocol_path, pins)
    result = document(relative_file(directory, "result.json"), pins)
    require(result["schema"] == protocol["schema"] == schema and result["state"] == "COMPLETED"
            and result["source_protocol"] == source_pin
            and result["protocol_sha256"] == pins[str(protocol_path)]["sha256"]
            and all(key in result and result[key] == value for key, value in protocol.items()),
            f"Diagnostic protocol or completion boundary differs: {directory}")
    return result


def helper_file(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    require(spec is not None and spec.loader is not None, f"Cannot import metric helper: {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def fresh_targets(root, power, position, budgets, repeats, teacher):
    targets = {"ORIGINAL": list(root.probabilities)}
    solves = position["solves"]
    require([solve["repeat"] for solve in solves] == list(range(repeats)), "Unpaired teacher streams")
    for name, budget in (("FRESH_BASE", budgets[0]), ("FRESH_LONG", budgets[-1])):
        samples = []
        for solve in solves[1:]:
            selected = [row for checkpoint in solve["checkpoints"] if checkpoint["iterations"] == budget
                        for row in checkpoint["policies"]
                        if row["power"] == power and row["lambda"] == root.types[0]]
            require(len(selected) == 1, "Missing or duplicate recorded-type teacher policy")
            samples.append(teacher.distribution(selected[0]["average"], len(root.actions)))
        require(len(samples) == repeats - 1 >= 2, "At least two fresh solver streams are required")
        targets[name] = teacher.distribution(teacher.centroid(samples), len(root.actions))
    return targets


def read_targets(directory, report, games, workers, teacher):
    require(len(report["native_results"]) == len(games), "Incomplete native teacher cohort")
    native = {row["game"]: row for row in report["native_results"]}
    require(len(native) == len(games) and set(native) == {game.key for game in games}
            and set(report["selection"]) == set(native), "Teacher game assignment differs")
    repeats = integer(report["repeats"], 3, 16, "teacher streams")

    def read(game, stop):
        require(not stop.is_set(), "Teacher read cancelled")
        pin, pins = native[game.key], {}
        require(pin["seed"] == str(game.seed) and pin["file"] == f"games/{game.seed}/native/result.json",
                "Unexpected native result location")
        path = relative_file(directory, pin["file"])
        result = document(path, pins, {key: pin[key] for key in ("bytes", "sha256")})
        request_path = relative_file(directory, f"games/{game.seed}/request.json")
        request = document(request_path, pins, result["request"])
        indices = teacher.selected_positions(game, report["positions_per_game"])
        require(indices == report["selection"][game.key] and request == {
            "schema": "jreferee-teacher-stability-request-v1", "protocol_sha256": report["protocol_sha256"],
            "source_protocol_sha256": game.protocol,
            "manifest": {"file": str(game.path / "manifest.json"), **game.pin},
            "indices": indices, "budgets": report["budgets"], "repeats": repeats,
        }, "Teacher request, source manifest or predeclared selection differs")
        measured = teacher.measurements(game, request, result)
        require(pin["reproduction_max_error"] == max(
            max(row["source_target_max_error"], row["source_trace_max_error"]) for row in result["positions"]),
            "Reported teacher reproduction differs")
        references = []
        for position in result["positions"]:
            index = position["index"]
            for ordinal, root in enumerate(game.get(index).policies):
                power = POWERS[root.context[0]]
                metadata = {
                    "key": f"{game.key}:{index}:{ordinal}", "game": game.key, "seed": str(game.seed),
                    "position": index, "power": power, "collection_round": str(game.round),
                    "units": len(root.locations), "candidates": len(root.actions),
                    "recorded_lambda": str(root.types[0]),
                    "recorded_type": f"{game.request['profile']}/lambda={root.types[0]}",
                }
                references.append((root, metadata, fresh_targets(
                    root, power, position, report["budgets"], repeats, teacher)))
        return references, measured, pins

    batches = parallel(games, workers, read, phase="RESCORE INPUT", unit="teacher games")
    require(teacher.aggregate([row for _, rows, _ in batches for row in rows]) == report["by_lambda"],
            "Saved teacher summaries differ from the native distributions")
    references = [row for rows, _, _ in batches for row in rows]
    require(len({row[1]["key"] for row in references}) == len(references) == report["cohort"]["power_roots"]
            and report["cohort"]["games"] == len(games)
            and report["cohort"]["positions"] == sum(map(len, report["selection"].values())),
            "Selected teacher cohort differs")
    return references, {path: pin for _, _, pins in batches for path, pin in pins.items()}


def checkpoint_inputs(distillation, report, snapshots, pins):
    original = integer(report["original_epochs"], 1, 100, "original epochs")
    extra = integer(report["extra_epochs"], 1, 10, "extra epochs")
    records = report["epochs"]
    require([row["epoch"] for row in records] == list(range(original + extra + 1))
            and records[0]["stage"] == "PARENT"
            and all(row["stage"] == "ORIGINAL_UPDATE" for row in records[1:original + 1])
            and all(row["stage"] == "EXTRA_FIXED_DATA" for row in records[original + 1:]),
            "Fixed-data checkpoint schedule differs")
    selected = [records[0], *records[original:]]
    checkpoints = []
    for record in selected:
        epoch = record["epoch"]
        directory = relative_file(distillation, f"epochs/{epoch:04d}/metrics.json").parent
        require(document(directory / "metrics.json", pins) == record, "Fixed-data epoch report differs")
        remember(directory / "policy.pt", pins, record["files"]["policy.pt"])
        remember(directory / "root-metrics.jsonl", pins, record["files"]["root-metrics.jsonl"])
        name = "PARENT" if epoch == 0 else "ORIGINAL_UPDATE" if epoch == original else f"EXTRA_{epoch - original}"
        policy = directory / "policy.pt"
        if epoch in (0, original):
            number = report["parent_round"] if epoch == 0 else report["source_round"]
            path, metadata = snapshots[number]
            require(record["policy_identity"] == metadata["inference_identities"]["policy"],
                    "Fixed-data endpoint differs from the source snapshot")
            policy = path / "policy.pt"
            remember(policy, pins, metadata["files"]["policy.pt"])
        checkpoints.append({
            "name": name, "epoch": epoch, "policy_steps": record["policy_steps"],
            "policy": {"file": str(policy), **pins[str(policy)]},
            "policy_identity": record["policy_identity"],
            "saved_metrics": {"file": str(directory / "root-metrics.jsonl"),
                              **pins[str(directory / "root-metrics.jsonl")]},
        })
    return checkpoints


def saved_rows(checkpoint, references):
    wanted = {metadata["key"]: metadata for _, metadata, _ in references}
    rows = {}
    with Path(checkpoint["saved_metrics"]["file"]).open("rb") as stream:
        for line in stream:
            require(len(line) <= 1024 * 1024, "Oversized saved metric row")
            row = parse(line)
            if row["split"] == "VALIDATION" and row["key"] in wanted:
                require(row["key"] not in rows and row["epoch"] == checkpoint["epoch"]
                        and all(row[key] == value for key, value in wanted[row["key"]].items()
                                if key != "recorded_lambda"), "Saved metric root identity differs")
                rows[row["key"]] = row
    require(set(rows) == set(wanted), "Selected validation roots are missing from the fixed-data metrics")
    return rows


def summary(rows, helper, intervals=False):
    result = helper.summary(rows, quantiles=False)
    groups = {}
    for row in rows:
        groups.setdefault(row["game"], []).append(row)
    result["per_game"] = {
        game: {"roots": len(group), "mean": {
            name: math.fsum(row[name] for row in group) / len(group) for name in helper.METRICS}}
        for game, group in sorted(groups.items())}
    if intervals:
        if len(groups) < 2:
            result["paired_game_bootstrap"] = {"status": "INSUFFICIENT_GAMES", "intervals": None}
        else:
            values = np.array([[row["mean"][name] for name in INTERVAL_METRICS]
                               for row in result["per_game"].values()], dtype=np.float64)
            draws = np.random.default_rng(BOOTSTRAP_SEED).integers(0, len(values), (BOOTSTRAP_SAMPLES, len(values)))
            bounds = np.quantile(values[draws].mean(axis=1), [0.025, 0.975], axis=0)
            result["paired_game_bootstrap"] = {
                "status": "EXPLORATORY", "intervals": {
                    name: bounds[:, index].tolist() for index, name in enumerate(INTERVAL_METRICS)}}
    return result


def grouped(rows, helper, intervals=False):
    return {"overall": summary(rows, helper, intervals), "by_recorded_lambda": {
        lambda_: summary([row for row in rows if row["recorded_lambda"] == lambda_], helper, intervals)
        for lambda_ in sorted({row["recorded_lambda"] for row in rows}, key=float)}}


def paired(before, after, helper):
    require(len(before) == len(after) and before, "Unpaired model measurements")
    rows = []
    for left, right in zip(before, after):
        require(all(left[key] == right[key] for key in ("key", "game", "recorded_lambda")),
                "Model comparisons use different roots or types")
        rows.append({**right, **{name: right[name] - left[name] for name in helper.METRICS}})
    return rows


def comparisons(before, after, helper):
    deltas = {target: paired(before[target], after[target], helper) for target in TARGETS}
    return {
        "by_target": {target: grouped(rows, helper, True) for target, rows in deltas.items()},
        "reference_effect_on_model_delta": {
            f"{after_target}_MINUS_{before_target}": grouped(
                paired(deltas[before_target], deltas[after_target], helper), helper, True)
            for before_target, after_target in (("ORIGINAL", "FRESH_BASE"), ("FRESH_BASE", "FRESH_LONG"))},
    }


@torch.inference_mode()
def measure(model, checkpoint, references, runtime, helper, stream):
    model.eval()
    wanted = saved_rows(checkpoint, references)
    measured = {name: [] for name in TARGETS}
    errors = dict.fromkeys(helper.METRICS, 0.0)
    loss_error = 0.0
    for start in range(0, len(references), runtime.batch_size):
        selected = references[start:start + runtime.batch_size]
        roots = [row[0] for row in selected]
        scores = helper.score_candidates(model, roots, runtime)
        frozen_losses = self_play_train._cross_entropies(model, roots, runtime)
        for (root, metadata, targets), logp, loss in zip(selected, scores, frozen_losses):
            metrics = {name: helper.policy_metrics(logp, targets[name], len(root.locations))[0] for name in TARGETS}
            for name in helper.METRICS:
                actual, expected = metrics["ORIGINAL"][name], wanted[metadata["key"]][name]
                errors[name] = max(errors[name], abs(actual - expected))
                require(math.isclose(actual, expected, **helper.LOSS_TOLERANCE),
                        f"Saved {name} did not reproduce for {checkpoint['name']} at {metadata['key']}: "
                        f"{actual} versus {expected}")
            loss_error = max(loss_error, abs(metrics["ORIGINAL"]["full_action_ce_nats"] - loss))
            require(math.isclose(metrics["ORIGINAL"]["full_action_ce_nats"], loss, **helper.LOSS_TOLERANCE),
                    "Rescore differs from the frozen full-action training loss")
            for name in TARGETS:
                measured[name].append({**metadata, **metrics[name]})
            stream.write(json.dumps({
                "checkpoint": checkpoint["name"], **metadata, "log_probabilities": logp,
                "targets": targets, "metrics": metrics,
            }, allow_nan=False) + "\n")
        if start == 0 or start + runtime.batch_size >= len(references) or start % (100 * runtime.batch_size) == 0:
            print(f"[RESCORE] {checkpoint['name']}: {min(start + runtime.batch_size, len(references))}"
                  f"/{len(references)} roots", flush=True)
    return measured, {"passed": True, "roots": len(references), "maximum_saved_metric_errors": errors,
                      "maximum_frozen_loss_difference": loss_error}


def run(source, stability, distillation, output, workers=8, device=None):
    source, stability, distillation, output = map(
        lambda path: Path(path).absolute(), (source, stability, distillation, output))
    integer(workers, 1, 8, "data-reading workers")
    for path in (source, stability, distillation):
        a, b = path.resolve(), output.resolve()
        require(a != b and a not in b.parents and b not in a.parents, "Use an output directory outside all inputs")
        relative_file(path, "protocol.json")
    relative_file(output, "protocol.json")
    require(not output.exists() and output.parent.is_dir(), "Choose an unused output directory")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(location).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for location in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute teacher_rescore.py by file path to use the frozen packages")
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "The source campaign must be complete")
        require(device is None or device == settings.device, "Saved-loss reproduction requires the original device")
        pins = {}
        source_pin = remember(source / "protocol.json", pins)
        teacher_report = completed(stability, "jreferee-teacher-stability-v1", source_pin, pins)
        fit_report = completed(distillation, "jreferee-fixed-data-distillation-check-v1", source_pin, pins)
        snapshots = {number: snapshot_path(source, number) for number in (settings.rounds - 1, settings.rounds)}
        parent, parent_meta = snapshots[settings.rounds - 1]
        final, final_meta = snapshots[settings.rounds]
        training = document(final / "training.json", pins, final_meta["files"]["training.json"])
        require(teacher_report["validation_round"] == fit_report["source_round"] == settings.rounds
                and teacher_report["producer_snapshot_round"] == fit_report["parent_round"] == settings.rounds - 1
                and teacher_report["producer_snapshot"] == receipt(parent / "snapshot.json")
                and teacher_report["producer_identities"] == parent_meta["inference_identities"]
                and teacher_report["source_targets_reproduced"] is True
                and teacher_report["budgets"] == [settings.iterations * factor for factor in (1, 4, 16)]
                and fit_report["source_settings"] == plan["settings"] and fit_report["datasets"] == training["datasets"]
                and fit_report["source_training"] == pins[str(final / "training.json")]
                and fit_report["conditioning"] == "RECORDED_TRAINING_TYPES"
                and all(fit_report["reproduction"][key] is True for key in
                        ("passed", "policy_tensors_identical", "optimizer_state_identical", "counts_match", "online_losses_match")),
                "Diagnostics do not describe the same reproduced campaign update")
        for name, pin in fit_report["source_inputs"].items():
            remember(relative_file(source, name), pins, pin)
        output.mkdir()
        runner = output / "runner/training"
        runner.mkdir(parents=True)
        inputs = {name: freeze(Path(__file__).with_name(name), runner / name)
                  for name in ("teacher_rescore.py", "teacher_stability.py", "transfer_audit.py")}
        require(inputs["teacher_stability.py"] == teacher_report["runner"]["training/teacher_stability.py"]
                and inputs["transfer_audit.py"] == teacher_report["runner"]["training/transfer_audit.py"]
                == fit_report["runner"]["transfer_audit.py"], "Use the unchanged helpers that produced the diagnostics")
        helper = helper_file(runner / "transfer_audit.py", "rescore_metrics")
        teacher = helper_file(runner / "teacher_stability.py", "rescore_teacher")
        games, collection, manifests = helper.validation_games(source, plan, settings, parent, workers)
        require(collection == teacher_report["collection"] and manifests == teacher_report["validation_manifests"],
                "Teacher and source validation cohorts differ")
        references, native_pins = read_targets(stability, teacher_report, games, workers, teacher)
        pins.update(native_pins)
        checkpoints = checkpoint_inputs(distillation, fit_report, snapshots, pins)
        runtime_settings = policy_settings(settings, settings.rounds)
        runtime = self_play_train.configure(runtime_settings)
        require(runtime == training["runtime"] == fit_report["runtime"], "The original numerical runtime is required")
        anchor = receipt(source / "assets/anchor.bin")["sha256"]
        protocol = {
            "schema": SCHEMA, "source_run": str(source), "source_protocol": source_pin,
            "stability_run": str(stability), "distillation_run": str(distillation),
            "source_round": settings.rounds, "parent_round": settings.rounds - 1,
            "input_receipts": pins, "runner": inputs, "checkpoints": checkpoints,
            "data_read_workers": workers, "inference_processes": 1, "runtime": runtime,
            "conditioning": "RECORDED_TRAINING_TYPES", "selection": teacher_report["selection"],
            "cohort": {**teacher_report["cohort"], "split": "VALIDATION"},
            "references": {
                "ORIGINAL": {"iterations": teacher_report["budgets"][0], "streams": [0]},
                "FRESH_BASE": {"iterations": teacher_report["budgets"][0],
                               "streams": list(range(1, teacher_report["repeats"]))},
                "FRESH_LONG": {"iterations": teacher_report["budgets"][-1],
                               "streams": list(range(1, teacher_report["repeats"]))},
            },
            "bootstrap": {"samples": BOOTSTRAP_SAMPLES, "seed": BOOTSTRAP_SEED,
                          "unit": "GAME", "interval": "PAIRED_PERCENTILE_95", "multiplicity_adjusted": False},
            "training_performed": False, "new_searches": 0, "new_games": 0, "game_seeds_reserved": 0,
            "optimizer_states_loaded": False, "train_game_payloads_opened": False,
            "evaluation_match_payloads_opened": False, "checkpoint_selection_performed": False,
            "promotion_performed": False, "validation_reused_for_diagnosis": True,
            "saved_metric_tolerance": helper.LOSS_TOLERANCE,
        }
        write_json(output / "protocol.json", protocol)
        results, baseline, original = {}, None, None
        with (output / "root-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
            for checkpoint in checkpoints:
                model, _, _ = load_start(Path(checkpoint["policy"]["file"]), games[0].spec, anchor, settings.seed)
                description = {"architecture": "typed-gru-v1", "hidden": model.hidden}
                require(inference_identity(model, description) == checkpoint["policy_identity"], "Policy identity differs")
                model.to(runtime_settings.device)
                measured, reproduction = measure(model, checkpoint, references, runtime_settings, helper, stream)
                require(inference_identity(model, description) == checkpoint["policy_identity"], "Inference changed the policy")
                del model
                record = {"epoch": checkpoint["epoch"], "saved_metrics_reproduced": reproduction,
                          "by_target": {name: grouped(rows, helper) for name, rows in measured.items()}}
                if baseline is None:
                    baseline = measured
                else:
                    record["change_from_parent"] = comparisons(baseline, measured, helper)
                if checkpoint["name"] == "ORIGINAL_UPDATE":
                    original = measured
                elif original is not None:
                    record["change_from_original_update"] = comparisons(original, measured, helper)
                results[checkpoint["name"]] = record
        load(source)
        for number, (path, _) in snapshots.items():
            require(snapshot_path(source, number)[0] == path, "Published source snapshot changed")
        for game in games:
            game.verify()
        require(all(receipt(Path(path)) == pin for path, pin in pins.items()), "Input artifact changed during rescoring")
        require(all(receipt(Path(__file__).with_name(name)) == pin == receipt(runner / name)
                    for name, pin in inputs.items()), "Rescore runner or helper changed")
        result = {
            **protocol, "state": "COMPLETED", "protocol_sha256": receipt(output / "protocol.json")["sha256"],
            "evidence": "DEVELOPMENT_ONLY" if settings.development else "EXISTING_COHORT_TEACHER_RESCORE",
            "results": results, "all_saved_metrics_reproduced": True,
            "root_metrics": {"file": "root-metrics.jsonl", **receipt(output / "root-metrics.jsonl")},
            "interpretation": "Negative within-reference CE/KL changes indicate improved agreement. Compare model "
                              "changes within each target reference; teacher entropy differs between references. "
                              "Intervals resample games and are exploratory, without multiple-comparison correction. "
                              "Fresh streams exclude the collection seed; positions, pools and evaluator remain fixed. "
                              "The reused validation cohort provides no new playing-strength or promotion evidence.",
        }
        write_json(output / "result.json", result)
    print(f"[RESCORE] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.stability, args.distillation, args.output, args.workers, args.device)