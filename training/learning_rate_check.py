"""Compare the original policy update with a fivefold lower learning rate."""

import argparse
from dataclasses import replace
import importlib.util
import io
import math
from pathlib import Path
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--validation", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--device", choices=("cpu", "cuda"))
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/learning_rate_check.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

import torch

from neural import self_play_train
from neural.self_play_cache import integer, require
from neural.self_play_model import load_start, save_typed_policy, snapshot
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.experiment import completed, load, publish, snapshot_path, status
from training.learner import policy_settings


SCHEMA = "jreferee-policy-learning-rate-ab-v1"
CONTROL_RATE = 1e-4
LOWER_RATE = 2e-5
HELPERS = ("teacher_rescore.py", "teacher_validate.py", "teacher_stability.py",
           "transfer_audit.py", "distillation_check.py", "teacher_average.py")


def matched_update(control, treatment):
    changed = {"online_ce", "first_learning_rate", "last_learning_rate"}
    require({k: v for k, v in control.items() if k not in changed}
            == {k: v for k, v in treatment.items() if k not in changed}, "Unmatched A/B fitting schedule")
    for name in ("first_learning_rate", "last_learning_rate"):
        left, right = control[name], treatment[name]
        require((left is None and right is None) or
                (left is not None and right is not None and math.isfinite(left) and left > 0
                 and math.isclose(right, left / 5, rel_tol=1e-12, abs_tol=0)),
                "Effective learning rate is not one fifth of control")


def summaries(rows, helper, rescore, validation, intervals=False):
    nonopening = [row for row in rows if row["deployment_profile"] != "OPENING"]
    require(nonopening, "No non-opening validation roots")
    return {name: validation.grouped(selected, helper, rescore, intervals)
            for name, selected in (("ALL", rows), ("NONOPENING", nonopening))}


def compare(before, after, helper, rescore, validation):
    return {
        "ALL": validation.compare(before, after, helper, rescore),
        "NONOPENING": validation.compare(
            [row for row in before if row["deployment_profile"] != "OPENING"],
            [row for row in after if row["deployment_profile"] != "OPENING"], helper, rescore),
    }


def reproduce_summary(actual, expected, helper, validation, name="metrics"):
    if type(expected) is dict:
        require(type(actual) is dict and actual.keys() == expected.keys(), f"Saved {name} fields differ")
        return max((reproduce_summary(actual[key], expected[key], helper, validation, name + "." + key)
                    for key in expected), default=0.0)
    if type(expected) is float:
        return validation.close(actual, expected, f"Saved {name} did not reproduce", helper)
    require(actual == expected, f"Saved {name} differs")
    return 0.0


def save_checkpoint(directory, model, optimizer, steps, data, specification, initial, settings,
                    protocol_hash, arm, record, fit):
    model_round = settings.rounds - 1 if arm == "PARENT" else settings.rounds
    score = record["validation"]["ALL"]["overall"]["root_mean"]["full_action_ce_nats"]
    save_typed_policy(directory / "policy.pt", model, data, specification, initial, model_round, score)
    state = {
        "schema": SCHEMA, "protocol_sha256": protocol_hash, "arm": arm, "source_round": settings.rounds,
        "base_learning_rate": settings.learning_rate, "policy_steps": steps,
        "policy_identity": fit.policy_identity(model), "optimizer": optimizer.state_dict(),
    }
    with (directory / "optimizer.pt").open("xb") as stream:
        torch.save(state, stream)
    restored, _, _ = load_start(directory / "policy.pt", data.spec, data.anchor_sha256, data.split_seed)
    readback = torch.load(io.BytesIO(snapshot(directory / "optimizer.pt")), map_location="cpu", weights_only=True)
    require(fit.policy_identity(restored) == state["policy_identity"] and not fit.differences(readback, state),
            "Policy or Adam readback differs")
    record["files"] = {name: receipt(directory / name) for name in
                       ("policy.pt", "optimizer.pt", "train-metrics.jsonl", "validation-metrics.jsonl")}
    write_json(directory / "metrics.json", record)


def run(source, validation_path, output, workers=8, device=None):
    source, validation_path, output = (Path(path).absolute() for path in (source, validation_path, output))
    integer(workers, 1, 8, "data-reading workers")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(location).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for location in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute learning_rate_check.py by file path to use the frozen packages")
    preliminary = read_json(relative_file(validation_path, "result.json"))
    distillation, average, stability = (
        Path(preliminary[name]).absolute() for name in ("distillation_run", "average_run", "stability_run"))
    for path in (source, validation_path, distillation, average, stability):
        a, b = path.resolve(), output.resolve()
        require(a != b and a not in b.parents and b not in a.parents, "Use an output directory outside all inputs")
        relative_file(path, "protocol.json")
    relative_file(output, "protocol.json")
    require(not output.exists() and output.parent.is_dir(), "Choose an unused output directory")
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "The source campaign must be complete")
        require(device is None or device == settings.device, "Use the original numerical runtime/device")
        require(settings.learning_rate == CONTROL_RATE, "This fixed comparison requires an original rate of 1e-4")
        output.mkdir()
        runner = output / "runner/training"
        runner.mkdir(parents=True)
        runner_pins = {name: freeze(Path(__file__).with_name(name), runner / name)
                       for name in ("learning_rate_check.py", *HELPERS)}
        modules = []
        for name in HELPERS:
            spec = importlib.util.spec_from_file_location("rate_" + name[:-3], runner / name)
            require(spec is not None and spec.loader is not None, "Cannot import diagnostic helper")
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
            modules.append(module)
        rescore, validation, teacher, helper, fit, averaging = modules
        pins = {}
        source_pin = rescore.remember(source / "protocol.json", pins)
        require(completed(validation_path) == validation_path / "result.json", "Full validation is not published")
        rescore.remember(validation_path / "complete.json", pins)
        prior = rescore.completed(validation_path, validation.SCHEMA, source_pin, pins)
        require(prior == preliminary and prior["all_saved_metrics_reproduced"] is True
                and prior["source_round"] == settings.rounds and prior["parent_round"] == settings.rounds - 1
                and prior["reference"] == "ORIGINAL_RECORDED_LABELS"
                and prior["conditioning"] == "RECORDED_TRAINING_TYPES", "Unexpected full-validation diagnostic")
        upstream = {}
        for path, schema in ((distillation, fit.SCHEMA), (average, averaging.SCHEMA), (stability, teacher.SCHEMA)):
            upstream[schema] = rescore.completed(path, schema, source_pin, pins)
            for name in ("protocol.json", "result.json"):
                require(pins[str(path / name)] == prior["input_receipts"][str(path / name)],
                        "Upstream diagnostic differs from the full-validation inputs")
        fitting, averaged, selection = (upstream[schema] for schema in (fit.SCHEMA, averaging.SCHEMA, teacher.SCHEMA))
        for name in ("teacher_validate.py", "teacher_rescore.py", "teacher_stability.py", "transfer_audit.py"):
            require(runner_pins[name] == prior["runner"][name], "Keep prior Python diagnostic helpers unchanged")
        require(runner_pins["distillation_check.py"] == fitting["runner"]["distillation_check.py"]
                and runner_pins["teacher_average.py"] == averaged["runner"]["training/teacher_average.py"],
                "Keep prior fitting helpers unchanged")
        snapshots = {number: snapshot_path(source, number) for number in (settings.rounds - 1, settings.rounds)}
        parent, parent_meta = snapshots[settings.rounds - 1]
        final, final_meta = snapshots[settings.rounds]
        training = rescore.document(final / "training.json", pins, final_meta["files"]["training.json"])
        require(fitting["source_round"] == settings.rounds and fitting["parent_round"] == settings.rounds - 1
                and fitting["source_settings"] == plan["settings"]
                and fitting["source_training"] == receipt(final / "training.json")
                and fitting["datasets"] == training["datasets"]
                and fitting["reproduction"]["passed"] is True
                and selection["validation_round"] == settings.rounds
                and selection["producer_snapshot"] == receipt(parent / "snapshot.json")
                and selection["producer_identities"] == parent_meta["inference_identities"], "Source update lineage differs")
        data, opened, replay_pins = fit.read_replay(source, plan, settings, training, workers)
        for name, pin in replay_pins.items():
            rescore.remember(relative_file(source, name), pins, pin)
        require(data.receipts() == fitting["datasets"], "Original TRAIN replay differs")
        references, metadata, selected = validation.full_cohort(data.games["VALIDATION"], selection, teacher)
        cohort = {split: {"games": len(data.games[split]), "positions": len(data.positions[split]),
                          "policy_roots": len(data.policies[split])} for split in ("TRAIN", "VALIDATION")}
        require(cohort == fitting["cohort"]
                and {**cohort["VALIDATION"], "split": "VALIDATION"} == prior["cohort"], "Experiment cohort differs")
        original = integer(fitting["original_epochs"], 1, settings.epochs, "original fitting epochs")
        records = fitting["epochs"][:original + 1]
        require([row["epoch"] for row in records] == list(range(original + 1))
                and records[0]["stage"] == "PARENT"
                and all(row["stage"] == "ORIGINAL_UPDATE" for row in records[1:])
                and records[0]["policy_identity"] == parent_meta["inference_identities"]["policy"]
                and records[-1]["policy_identity"] == final_meta["inference_identities"]["policy"],
                "Original checkpoint schedule differs")
        for row in records:
            directory = relative_file(distillation, f"epochs/{row['epoch']:04d}/metrics.json").parent
            require(rescore.document(directory / "metrics.json", pins) == row, "Saved original fitting record changed")
            for name in ("policy.pt", "optimizer.pt", "root-metrics.jsonl"):
                rescore.remember(directory / name, pins, row["files"][name])
        endpoints = {row["epoch"]: row for row in prior["results"] if row["checkpoint"] in ("PARENT", "ORIGINAL_UPDATE")}
        require(set(endpoints) == {0, original}, "Full-validation endpoints differ")
        lower = replace(settings, learning_rate=LOWER_RATE)
        runtime_settings = policy_settings(settings, settings.rounds)
        lower_runtime = policy_settings(lower, lower.rounds)
        runtime = self_play_train.configure(runtime_settings)
        require(runtime == prior["runtime"] == fitting["runtime"] == training["runtime"],
                "The original numerical runtime is required")
        cap = settings.max_train_generation_ratio * data.generated["policy"]
        require(cap == fitting["original_policy_example_cap"], "Original example cap differs")
        protocol = {
            "schema": SCHEMA, "source_run": str(source), "source_protocol": source_pin,
            "validation_run": str(validation_path), "distillation_run": str(distillation),
            "input_receipts": pins, "runner": runner_pins, "source_settings": plan["settings"],
            "parent_round": settings.rounds - 1, "source_round": settings.rounds,
            "data_read_workers": workers, "training_processes": 1, "runtime": runtime,
            "rates": {"CONTROL": CONTROL_RATE, "LOWER_RATE": LOWER_RATE}, "warmup_steps": settings.warmup_steps,
            "initial_policy_steps": fitting["initial_policy_steps"], "optimizer_resumed": training["optimizer_resumed"],
            "original_epochs": original, "extra_epochs": 0, "original_example_cap": cap,
            "datasets": data.receipts(), "cohort": cohort,
            "training_labels": "ORIGINAL_RECORDED", "conditioning": "RECORDED_TRAINING_TYPES",
            "loss": "ROOT_MEAN_FULL_ACTION_CROSS_ENTROPY", "only_changed_setting": "POLICY_BASE_LEARNING_RATE",
            "primary_comparison": "LOWER_RATE_MINUS_CONTROL_NONOPENING_VALIDATION_GAME_MEAN_CE",
            "secondary_comparisons": "BOTH_ENDPOINTS_MINUS_PARENT_ALL_AND_NONOPENING_VALIDATION",
            "bootstrap": prior["bootstrap"], "training_performed": True, "optimizer_states_loaded": True,
            "value_updates": 0, "new_searches": 0, "new_games": 0, "game_seeds_reserved": 0,
            "label_averaging_performed": False, "older_validation_payloads_opened": False,
            "evaluation_match_payloads_opened": False, "promotion_performed": False,
            "checkpoint_selection_performed": False, "validation_reused_for_diagnosis": True,
        }
        write_json(output / "protocol.json", protocol)
        protocol_hash = receipt(output / "protocol.json")["sha256"]

        def measure_endpoint(arm, model, optimizer, steps, specification, initial, arm_settings, epoch):
            directory = output / "checkpoints" / arm.lower()
            directory.mkdir(parents=True)
            identity = fit.policy_identity(model)
            with (directory / "train-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
                train = fit.measure(model, data, "TRAIN", runtime_settings, helper, stream, epoch)
            checkpoint = {"name": "PARENT" if epoch == 0 else "ORIGINAL_UPDATE", "epoch": epoch}
            saved = None
            if arm != "LOWER_RATE":
                saved = validation.saved_rows(distillation / "epochs" / f"{epoch:04d}" / "root-metrics.jsonl",
                                              metadata, selected, checkpoint, "CONTROL", False)
            with (directory / "validation-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
                rows, reproduction = validation.measure(
                    model, references, metadata, saved, {}, runtime_settings, helper, stream, checkpoint, arm)
            measured = summaries(rows, helper, rescore, validation)
            require(fit.policy_identity(model) == identity, "Measurement changed the policy")
            record = {
                "arm": arm, "epoch": epoch, "base_learning_rate": arm_settings.learning_rate,
                "policy_steps": steps, "policy_identity": identity, "train": train,
                "validation": measured, "scoring": reproduction,
            }
            if arm != "LOWER_RATE":
                record["saved_train_max_error"] = reproduce_summary(
                    train, records[epoch]["measurements"]["TRAIN"], helper, validation)
                record["saved_validation_max_error"] = reproduce_summary(
                    measured["ALL"], endpoints[epoch]["control"], helper, validation)
            save_checkpoint(directory, model, optimizer, steps, data, specification, initial, arm_settings,
                            protocol_hash, arm, record, fit)
            return rows, record

        model, optimizer, steps, specification, initial = averaging.start_policy(
            parent, parent_meta, data, settings, source_pin["sha256"], fit)
        require(steps == fitting["initial_policy_steps"], "Parent optimizer counter differs")
        averaging.check_control(model, optimizer, steps, distillation / "epochs/0000", records[0], data, settings, fit)
        parent_rows, parent_record = measure_endpoint("PARENT", model, optimizer, steps, specification, initial, settings, 0)
        control_updates, consumed = [], 0
        for epoch in range(1, original + 1):
            steps, update = fit.fit_epoch(model, optimizer, data, settings, runtime_settings, epoch, steps, cap - consumed)
            consumed += update["examples"]
            require(update == records[epoch]["update"], "Control update order, budget or online loss differs")
            averaging.check_control(model, optimizer, steps, distillation / "epochs" / f"{epoch:04d}",
                                    records[epoch], data, settings, fit)
            control_updates.append({"epoch": epoch, "policy_steps": steps, "update": update,
                                    "policy_and_adam_identical": True})
        require(consumed == training["consumed_training_examples"]["policy"]
                and steps == training["optimizer_steps"]["policy"], "Control budget differs from the campaign")
        control_rows, control_record = measure_endpoint(
            "CONTROL", model, optimizer, steps, specification, initial, settings, original)
        del model, optimizer
        print("[RATE CHECK] Original control policy and Adam reproduced; starting the 2e-5 arm.", flush=True)
        require(self_play_train.configure(lower_runtime) == runtime, "Numerical runtime changed")
        model, optimizer, steps, specification, initial = averaging.start_policy(
            parent, parent_meta, data, settings, source_pin["sha256"], fit)
        averaging.check_control(model, optimizer, steps, distillation / "epochs/0000", records[0], data, settings, fit)
        lower_updates, consumed = [], 0
        for epoch in range(1, original + 1):
            steps, update = fit.fit_epoch(model, optimizer, data, lower, lower_runtime, epoch, steps, cap - consumed)
            consumed += update["examples"]
            matched_update(control_updates[epoch - 1]["update"], update)
            require(steps == control_updates[epoch - 1]["policy_steps"], "Unmatched optimizer steps")
            lower_updates.append({"epoch": epoch, "policy_steps": steps, "update": update})
        lower_rows, lower_record = measure_endpoint(
            "LOWER_RATE", model, optimizer, steps, specification, initial, lower, original)
        del model, optimizer
        comparisons = {
            "lower_rate_minus_control": compare(control_rows, lower_rows, helper, rescore, validation),
            "control_minus_parent": compare(parent_rows, control_rows, helper, rescore, validation),
            "lower_rate_minus_parent": compare(parent_rows, lower_rows, helper, rescore, validation),
        }
        load(source)
        for number, (path, _) in snapshots.items():
            require(snapshot_path(source, number)[0] == path, "Published source snapshot changed")
        for game in opened:
            game.verify()
        require(all(receipt(Path(path)) == pin for path, pin in pins.items()), "Input artifact changed during the experiment")
        require(all(receipt(Path(__file__).with_name(name)) == pin == receipt(runner / name)
                    for name, pin in runner_pins.items()), "Experiment runner or helper changed")
        artifacts = {path.relative_to(output).as_posix(): receipt(path)
                     for path in (output / "checkpoints").rglob("*") if path.is_file()}
        result = {
            **protocol, "state": "COMPLETED", "protocol_sha256": protocol_hash,
            "evidence": "DEVELOPMENT_ONLY" if settings.development else "FIXED_LEARNING_RATE_AB",
            "control_reproduced": True, "initial_policy_and_adam_identical": True, "matched_schedule": True,
            "control_updates": control_updates, "lower_rate_updates": lower_updates,
            "parent": parent_record, "control": control_record, "lower_rate": lower_record,
            "comparisons": comparisons, "artifacts": artifacts,
            "interpretation": "Negative LOWER_RATE-minus-CONTROL non-opening CE favors the smaller update. "
                              "Compare both arms with the parent and their TRAIN loss changes to distinguish "
                              "better generalization from simply reducing all learning. The update budget is fixed; "
                              "no extra passes or checkpoint selection occur. Intervals are exploratory paired "
                              "game-bootstrap intervals on reused validation without multiplicity correction. "
                              "No independent playing-strength or promotion evidence.",
        }
        write_json(output / "result.json", result)
        require(read_json(output / "result.json") == result, "Result readback differs")
        publish(output, output / "result.json")
    print(f"[RATE CHECK] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.validation, args.output, args.workers, args.device)