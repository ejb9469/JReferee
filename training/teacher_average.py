"""Controlled policy fitting with original versus fresh-seed-averaged TRAIN labels."""

import argparse
from dataclasses import replace
import hashlib
import importlib.util
import io
import json
import math
import os
from pathlib import Path
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--rescore", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--device", choices=("cpu", "cuda"))
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/teacher_average.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

import torch

from neural import self_play_train
from neural.self_play_cache import POWERS, integer, require
from neural.self_play_model import load_start, save_typed_policy, snapshot
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.experiment import attempt, completed, load, publish, snapshot_path, status
from training.learner import policy_settings
from training.runtime import jdk, parallel, process


SCHEMA = "jreferee-teacher-average-ab-v1"
REPEATS = 8
BATCH_POSITIONS = 4
HELPERS = ("distillation_check.py", "teacher_rescore.py", "teacher_stability.py", "transfer_audit.py")
JAVA_SOURCE = "src/_app/LearningTeacherStabilityApp.java"


def key(reference):
    game, index, power = reference
    return f"{game.key}:{index}:{power}"


class AveragedReplay:
    def __init__(self, data, targets, label_pin):
        require(set(targets) == {key(ref) for ref in data.policies["TRAIN"]}, "Incomplete TRAIN relabeling")
        self.base, self.targets, self.label_pin = data, targets, label_pin
        self.policies = {"TRAIN": data.policies["TRAIN"]}
        self.anchor_sha256, self.split_seed = data.anchor_sha256, data.split_seed

    def policy(self, reference):
        require(reference[0].split == "TRAIN", "Validation roots cannot enter the training overlay")
        return replace(self.base.policy(reference), probabilities=self.targets[key(reference)])

    def receipts(self):
        return [*self.base.receipts(), {
            "dataset_fingerprint": self.label_pin["sha256"], "cache_manifest_sha256": self.label_pin["sha256"]}]


def train_targets(game, request, result, teacher):
    require(game.split == "TRAIN" and result["schema"] == "jreferee-teacher-average-game-v1"
            and result["complete"] is True and result["game_seed"] == str(game.seed)
            and result["source_protocol_sha256"] == game.protocol
            and result["protocol_sha256"] == request["protocol_sha256"]
            and result["budgets"] == request["budgets"] == [game.request["iterations"]]
            and result["repeats"] == request["repeats"] == REPEATS
            and result["target_tolerance"] == teacher.TOLERANCE
            and [row["index"] for row in result["positions"]] == request["indices"],
            "Native TRAIN target identity or budget differs")
    targets, shifts = {}, []
    for position in result["positions"]:
        index = position["index"]
        require(0 <= position["source_target_max_error"] <= teacher.TOLERANCE
                and 0 <= position["source_trace_max_error"] <= teacher.TOLERANCE
                and position["repeated_evaluator_checks"] > 0, "Source TRAIN teacher did not reproduce")
        roots = {POWERS[root.context[0]]: (ordinal, root)
                 for ordinal, root in enumerate(game.get(index).policies)}
        pools = position["fixed_pools"]
        samples, streams = {power: [] for power in roots}, set()
        require(len(position["solves"]) == REPEATS, "Incomplete solver repetitions")
        for ordinal, solve in enumerate(position["solves"]):
            seed = int(solve["solver_seed"])
            require(solve["repeat"] == ordinal and (seed & teacher.RNG_MASK) not in streams,
                    "Repeated or misordered solver stream")
            streams.add(seed & teacher.RNG_MASK)
            if ordinal:
                text = f"jreferee-teacher-stability-seed-v1:{game.protocol}:{game.seed}:{index}:{ordinal}"
                expected = int.from_bytes(hashlib.sha256(text.encode("ascii")).digest()[:8], "big") & teacher.RNG_MASK
                require(seed == expected, "Fresh solver seed schedule differs")
            require(len(solve["checkpoints"]) == 1
                    and solve["checkpoints"][0]["iterations"] == game.request["iterations"],
                    "TRAIN labels use another search budget")
            seen = set()
            expected_grid = {(power, lambda_) for power, (_, root) in roots.items() for lambda_ in root.types[1:3]}
            for row in solve["checkpoints"][0]["policies"]:
                power, lambda_ = row["power"], row["lambda"]
                require((power, lambda_) in expected_grid and (power, lambda_) not in seen,
                        "Unexpected or duplicate TRAIN policy")
                seen.add((power, lambda_))
                _, root = roots[power]
                require(row["recorded_lambda"] == root.types[0] and row["units"] == len(root.locations)
                        and row["candidates"] == len(root.actions)
                        and pools[power]["actions"] == [list(action) for action in root.actions]
                        and pools[power]["types"] == list(root.types)
                        and pools[power]["type_ids"] == list(root.type_ids), "TRAIN pool or conditioning changed")
                teacher.distribution(row["average"], len(root.actions))
                teacher.distribution(row["final"], len(root.actions))
                require(math.isfinite(row["temperature"]) and row["temperature"] >= 0
                        and len(row["mean_values"]) == len(root.actions)
                        and all(math.isfinite(value) and -teacher.TOLERANCE <= value <= 1 + teacher.TOLERANCE
                                for value in row["mean_values"]), "Invalid native payoff or temperature")
                if lambda_ == root.types[0]:
                    if ordinal == 0:
                        require(max(abs(a - b) for a, b in zip(row["average"], root.probabilities))
                                <= teacher.TOLERANCE, "Original TRAIN label differs from stream zero")
                    else:
                        samples[power].append(row["average"])
            require(seen == expected_grid, "Incomplete native TRAIN policies")
        counts = position["cache"]
        cost = 1 + sum(len(pool["actions"]) - 1 for pool in pools.values())
        require(counts["failures"] == 0 and counts["requests"] == REPEATS * game.request["iterations"] * cost
                and counts["hits"] + counts["evaluations"] == counts["requests"], "Incomplete native search work")
        for power, (ordinal, root) in roots.items():
            require(len(samples[power]) == REPEATS - 1, "Original solver stream entered the target ensemble")
            average = teacher.distribution(teacher.centroid(samples[power]), len(root.actions))
            targets[key((game, index, ordinal))] = tuple(average)
            shifts.append({
                "game": game.key, "round": str(game.round), "lambda": str(root.types[0]),
                "metrics": {"original_to_average_tv": teacher.tv(root.probabilities, average),
                            "original_entropy": teacher.entropy(root.probabilities),
                            "average_entropy": teacher.entropy(average)},
            })
    return targets, shifts


def relabel(data, output, protocol_hash, command, workers, teacher):
    jobs = []
    for game in data.games["TRAIN"]:
        indices = [index for index, count in enumerate(game.policy_counts) if count]
        jobs.extend((game, indices[start:start + BATCH_POSITIONS])
                    for start in range(0, len(indices), BATCH_POSITIONS))

    def collect(job, stop):
        game, indices = job
        container = output / "labels" / f"{game.round:04d}-{game.seed}" / f"{indices[0]:04d}"
        container.mkdir(parents=True, exist_ok=True)
        request_path = container / "request.json"
        request = {
            "schema": "jreferee-teacher-average-request-v1", "protocol_sha256": protocol_hash,
            "source_protocol_sha256": game.protocol,
            "manifest": {"file": str(game.path / "manifest.json"), **game.pin},
            "indices": indices, "budgets": [game.request["iterations"]], "repeats": REPEATS,
        }
        if request_path.exists():
            require(read_json(request_path) == request, "Published TRAIN request changed")
        else:
            write_json(request_path, request)
        path = completed(container)
        reused = path is not None
        if path is None:
            directory = attempt(container)
            process(command + [request_path, directory / "native"], directory / "process.log", output,
                    f"RELABEL {game.seed} {indices[0]}-{indices[-1]}", stop)
            path = directory / "native/result.json"
        pin = receipt(path)
        result = read_json(path, pin)
        require(result["request"] == receipt(request_path), "Native request receipt differs")
        targets, shifts = train_targets(game, request, result, teacher)
        if not reused:
            publish(container, path)
        pins = {p.relative_to(output).as_posix(): receipt(p) for p in
                (path, request_path, container / "complete.json")}
        record = {"file": path.relative_to(output).as_posix(), **pin, "seed": str(game.seed),
                  "round": game.round, "indices": indices, "roots": len(targets),
                  "maximum_reproduction_error": max(
                      max(row["source_target_max_error"], row["source_trace_max_error"]) for row in result["positions"])}
        return targets, shifts, pins, record, reused

    batches = parallel(jobs, workers, collect, phase="RELABEL", unit="TRAIN batches")
    targets = {name: value for batch, _, _, _, _ in batches for name, value in batch.items()}
    require(len(targets) == sum(len(batch) for batch, _, _, _, _ in batches)
            and set(targets) == {key(ref) for ref in data.policies["TRAIN"]}, "Relabeled TRAIN roots differ")
    shifts = [row for _, rows, _, _, _ in batches for row in rows]
    manifest = {
        "schema": SCHEMA, "protocol_sha256": protocol_hash, "split": "TRAIN",
        "games": len(data.games["TRAIN"]), "positions": sum(len(indices) for _, indices in jobs),
        "roots": len(targets), "fresh_streams": list(range(1, REPEATS)),
        "leaves": [row for _, _, _, row, _ in batches],
        "target_shift": {"overall": teacher.summarize(shifts), **{
            "by_" + field: {value: teacher.summarize([row for row in shifts if row[field] == value])
                           for value in sorted({row[field] for row in shifts}, key=float)}
            for field in ("round", "lambda")}},
    }
    path = output / "label-index.json"
    if path.exists():
        require(read_json(path) == manifest, "Published label index changed")
    else:
        write_json(path, manifest)
    pins = {name: pin for _, _, group, _, _ in batches for name, pin in group.items()}
    pins["label-index.json"] = receipt(path)
    return AveragedReplay(data, targets, receipt(path)), manifest, pins, sum(row[-1] for row in batches)


def start_policy(parent, metadata, data, settings, source_hash, fit):
    model, specification, initial = load_start(parent / "policy.pt", data.spec, data.anchor_sha256, settings.seed)
    require(fit.policy_identity(model) == metadata["inference_identities"]["policy"], "Parent policy identity differs")
    model.to(settings.device)
    optimizer = torch.optim.Adam(model.parameters(), lr=settings.learning_rate)
    steps = 0
    if (parent / "optimizer.pt").is_file():
        state = fit.read_optimizer(parent, metadata, source_hash, settings.rounds - 1)
        optimizer.load_state_dict(state["policy"])
        steps = state["steps"]["policy"]
    else:
        require(settings.rounds == 1, "Missing persistent parent optimizer")
    return model, optimizer, steps, specification, initial


def check_control(model, optimizer, steps, directory, record, data, settings, fit):
    expected, _, _ = load_start(directory / "policy.pt", data.spec, data.anchor_sha256, settings.seed)
    state = torch.load(io.BytesIO(snapshot(directory / "optimizer.pt")), map_location="cpu", weights_only=True)
    require(state["schema"] == fit.SCHEMA and state["epoch"] == record["epoch"]
            and state["source_round"] == settings.rounds
            and state["policy_steps"] == steps == record["policy_steps"]
            and state["policy_identity"] == record["policy_identity"] == fit.policy_identity(model),
            "Control checkpoint identity or optimizer counters differ")
    errors = fit.differences(model.state_dict(), expected.state_dict(), "policy")
    errors += fit.differences(optimizer.state_dict(), state["optimizer"], "optimizer")
    require(not errors, "Control reproduction failed: " + "; ".join(errors[:5]))


@torch.inference_mode()
def measure_average(model, references, runtime, helper, stream, epoch):
    model.eval()
    measured = {name: [] for name in ("ORIGINAL", "FRESH_BASE", "FRESH_LONG")}
    for start in range(0, len(references), runtime.batch_size):
        selected = references[start:start + runtime.batch_size]
        roots = [row[0] for row in selected]
        scores = helper.score_candidates(model, roots, runtime)
        frozen = self_play_train._cross_entropies(model, roots, runtime)
        for (root, metadata, targets), logp, loss in zip(selected, scores, frozen):
            metrics = {name: helper.policy_metrics(logp, target, len(root.locations))[0]
                       for name, target in targets.items()}
            require(math.isclose(metrics["ORIGINAL"]["full_action_ce_nats"], loss, **helper.LOSS_TOLERANCE),
                    "Treatment scoring differs from the frozen policy loss")
            for name, values in metrics.items():
                measured[name].append({**metadata, **values})
            stream.write(json.dumps({"epoch": epoch, **metadata, "log_probabilities": logp,
                                     "targets": targets, "metrics": metrics}, allow_nan=False) + "\n")
    return measured


def save_average(directory, model, optimizer, data, specification, initial, settings, epoch, steps, score, fit):
    save_typed_policy(directory / "policy.pt", model, data, specification, initial, settings.rounds, score)
    state = {"schema": SCHEMA, "epoch": epoch, "policy_steps": steps, "policy_identity": fit.policy_identity(model),
             "labels": data.label_pin, "optimizer": optimizer.state_dict()}
    with (directory / "optimizer.pt").open("xb") as stream:
        torch.save(state, stream)
    restored, _, _ = load_start(directory / "policy.pt", data.base.spec, data.anchor_sha256, data.split_seed)
    readback = torch.load(io.BytesIO(snapshot(directory / "optimizer.pt")), map_location="cpu", weights_only=True)
    require(fit.policy_identity(restored) == state["policy_identity"] and not fit.differences(readback, state),
            "Treatment checkpoint readback differs")


def run(source, rescore_path, output, workers=8, device=None, resume=False):
    source, rescore_path, output = map(lambda p: Path(p).absolute(), (source, rescore_path, output))
    integer(workers, 1, 8, "workers")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(location).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for location in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute teacher_average.py by file path to use the frozen packages")
    preliminary = read_json(relative_file(rescore_path, "result.json"))
    stability, distillation = (Path(preliminary[name]).absolute() for name in ("stability_run", "distillation_run"))
    for path in (source, rescore_path, stability, distillation):
        a, b = path.resolve(), output.resolve()
        require(a != b and a not in b.parents and b not in a.parents, "Use an output directory outside all inputs")
        relative_file(path, "protocol.json")
    relative_file(output, "protocol.json")
    require(output.parent.is_dir() and (output.exists() if resume else not output.exists()),
            "Use a new output directory, or --resume for an existing sealed experiment")
    if resume:
        require((output / "protocol.json").is_file() and receipt(output / ".run.lock")["bytes"] == 1,
                "The interrupted setup has no sealed protocol; use a new output directory")
    root = Path(__file__).resolve().parent.parent
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "The source campaign must be complete")
        require(device is None or device == settings.device, "Use the original training device")
        if not resume:
            output.mkdir()
        with locked(output / ".run.lock"):
            sources = [*(f"training/{name}" for name in ("teacher_average.py", *HELPERS)), JAVA_SOURCE]
            runner_pins = {}
            for name in sources:
                destination = output / "runner" / name
                if not resume:
                    destination.parent.mkdir(parents=True, exist_ok=True)
                    freeze(root / name, destination)
                require(receipt(root / name) == receipt(destination), "Experiment runner changed; preserve this output")
                runner_pins[name] = receipt(destination)
            modules = {}
            for name in HELPERS:
                spec = importlib.util.spec_from_file_location("average_" + name[:-3], output / "runner/training" / name)
                require(spec is not None and spec.loader is not None, "Cannot import experiment helper")
                module = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(module)
                modules[name] = module
            fit, rescore, teacher, helper = (modules[name] for name in HELPERS)
            pins = {}
            source_pin = rescore.remember(source / "protocol.json", pins)
            scoring = rescore.completed(rescore_path, rescore.SCHEMA, source_pin, pins)
            fitting = rescore.completed(distillation, fit.SCHEMA, source_pin, pins)
            stability_report = rescore.completed(stability, teacher.SCHEMA, source_pin, pins)
            require(scoring == preliminary and scoring["source_round"] == fitting["source_round"] == settings.rounds
                    and scoring["parent_round"] == fitting["parent_round"] == settings.rounds - 1
                    and scoring["all_saved_metrics_reproduced"] is True and fitting["reproduction"]["passed"] is True
                    and fitting["source_settings"] == plan["settings"]
                    and scoring["references"] == {
                        "ORIGINAL": {"iterations": settings.iterations, "streams": [0]},
                        "FRESH_BASE": {"iterations": settings.iterations, "streams": list(range(1, REPEATS))},
                        "FRESH_LONG": {"iterations": settings.iterations * 16, "streams": list(range(1, REPEATS))}},
                    "Input diagnostics do not describe the prescribed experiment")
            for name in ("teacher_rescore.py", "teacher_stability.py", "transfer_audit.py"):
                require(runner_pins["training/" + name] == scoring["runner"][name], "Keep prior Python helpers unchanged")
            require(runner_pins["training/distillation_check.py"] == fitting["runner"]["distillation_check.py"],
                    "Keep the fixed-data fitting helper unchanged")
            for path, pin in scoring["input_receipts"].items():
                rescore.remember(Path(path), pins, pin)
            snapshots = {number: snapshot_path(source, number) for number in (settings.rounds - 1, settings.rounds)}
            parent, metadata = snapshots[settings.rounds - 1]
            final, final_meta = snapshots[settings.rounds]
            training = rescore.document(final / "training.json", pins, final_meta["files"]["training.json"])
            data, opened, replay_pins = fit.read_replay(source, plan, settings, training, workers)
            for name, pin in replay_pins.items():
                rescore.remember(relative_file(source, name), pins, pin)
            require(data.receipts() == fitting["datasets"] and fitting["source_training"] == receipt(final / "training.json"),
                    "Fixed-data replay differs")
            validation, native_pins = rescore.read_targets(stability, stability_report, data.games["VALIDATION"], workers, teacher)
            pins.update(native_pins)
            require({row[1]["game"] for row in validation}.isdisjoint(game.key for game in data.games["TRAIN"]),
                    "TRAIN and validation overlap")
            checkpoints = rescore.checkpoint_inputs(distillation, fitting, snapshots, pins)
            require(checkpoints == scoring["checkpoints"], "Control policy schedule differs from the rescore")
            original = integer(fitting["original_epochs"], 1, settings.epochs, "original fitting epochs")
            extra = integer(fitting["extra_epochs"], 1, 10, "extra fitting epochs")
            records = fitting["epochs"]
            for record in records:
                directory = distillation / "epochs" / f"{record['epoch']:04d}"
                require(rescore.document(directory / "metrics.json", pins) == record, "Saved fitting record changed")
                for name in ("policy.pt", "optimizer.pt"):
                    rescore.remember(directory / name, pins, record["files"][name])
            runtime_settings = policy_settings(settings, settings.rounds)
            runtime = self_play_train.configure(runtime_settings)
            require(runtime == scoring["runtime"] == fitting["runtime"] == training["runtime"],
                    "The original numerical runtime is required")
            java, compiler = jdk(Path(plan["java"]).parent.parent)
            require(java == plan["java"], "Java executable differs")
            classes, empty = output / "build/classes", output / "build/empty-sourcepath"
            classpath = os.pathsep.join(str(relative_file(source, pin["file"])) for pin in plan["classpath"])
            if not resume:
                classes.mkdir(parents=True)
                empty.mkdir()
                process([compiler, "--release", "25", "-encoding", "UTF-8", "-classpath", classpath,
                         "-sourcepath", empty, "-implicit:none", "-d", classes, output / "runner" / JAVA_SOURCE],
                        output / "build/compile.log", output, "AVERAGE BUILD")
            compiled = {path.relative_to(classes).as_posix(): receipt(path) for path in classes.rglob("*.class")}
            require(compiled, "Missing compiled native helper")
            cap = fitting["original_policy_example_cap"]
            require(cap == settings.max_train_generation_ratio * data.generated["policy"], "Original fitting cap differs")
            protocol = {
                "schema": SCHEMA, "source_run": str(source), "source_protocol": source_pin,
                "rescore_run": str(rescore_path), "stability_run": str(stability), "distillation_run": str(distillation),
                "input_receipts": pins, "runner": runner_pins, "compiled": compiled,
                "java": receipt(java), "compiler": receipt(compiler), "workers": workers, "runtime": runtime,
                "source_round": settings.rounds, "parent_round": settings.rounds - 1,
                "original_epochs": original, "extra_epochs": extra, "original_example_cap": cap,
                "extra_epoch_budget": "FULL_REPLAY_PASSES_OUTSIDE_THE_CAMPAIGN_GENERATION_CAP",
                "datasets": data.receipts(), "train_games": len(data.games["TRAIN"]),
                "train_positions": len(data.positions["TRAIN"]), "train_roots": len(data.policies["TRAIN"]),
                "validation_cohort": scoring["cohort"], "validation_references": scoring["references"],
                "iterations": settings.iterations, "fresh_streams": list(range(1, REPEATS)),
                "positions_per_native_batch": BATCH_POSITIONS,
                "producer_models": "ORIGINAL_PRODUCER_OF_EACH_REPLAY_GAME",
                "conditioning": "RECORDED_TRAINING_TYPES", "pool_generation": "ORIGINAL_FROZEN_POOLS_AND_PRIORS",
                "primary_comparison": "AVERAGE_MINUS_CONTROL_AFTER_ORIGINAL_UPDATE_ON_FRESH_BASE",
                "secondary_comparisons": "ALL_FIXED_EXTRA_EPOCHS_AND_ALL_THREE_VALIDATION_REFERENCES",
                "bootstrap": scoring["bootstrap"], "training_processes": 1, "value_updates": 0,
                "new_games": 0, "game_seeds_reserved": 0, "validation_relabeling_performed": False,
                "evaluation_match_payloads_opened": False, "promotion_performed": False,
                "checkpoint_selection_performed": False, "validation_reused_for_diagnosis": True,
            }
            if resume:
                require(read_json(output / "protocol.json") == protocol, "Resume protocol or pinned inputs changed")
            else:
                write_json(output / "protocol.json", protocol)
            protocol_hash = receipt(output / "protocol.json")["sha256"]
            published = completed(output)
            require(published is None or published == output / "result.json", "Unexpected experiment publication")
            if (output / "result.json").exists():
                result = rescore.completed(output, SCHEMA, source_pin, {})
                require(all(receipt(relative_file(output, name)) == pin for name, pin in result["artifacts"].items()),
                        "Completed experiment artifact changed")
                if published is None:
                    publish(output, output / "result.json")
                print(f"[AVERAGE] Already complete: {output / 'result.json'}", flush=True)
                return result
            fitting_path = attempt(output / "fitting")
            validation_checkpoints = {row["epoch"]: row for row in checkpoints}
            control, control_records = {}, []
            model, optimizer, steps, _, _ = start_policy(parent, metadata, data, settings, source_pin["sha256"], fit)
            require(steps == fitting["initial_policy_steps"], "Parent optimizer step counter differs")
            consumed = 0
            for epoch, expected in enumerate(records):
                update = None
                if epoch:
                    steps, update = fit.fit_epoch(model, optimizer, data, settings, runtime_settings, epoch, steps,
                                                 cap - consumed if epoch <= original else None)
                    if epoch <= original:
                        consumed += update["examples"]
                    require(update == expected["update"], "Control update order, budget or online loss differs")
                check_control(model, optimizer, steps, distillation / "epochs" / f"{epoch:04d}",
                              expected, data, settings, fit)
                directory = fitting_path / "control" / f"{epoch:04d}"
                directory.mkdir(parents=True)
                record = {"epoch": epoch, "update": update, "policy_steps": steps,
                          "policy_identity": fit.policy_identity(model), "policy_and_adam_identical": True}
                if epoch in validation_checkpoints:
                    with (directory / "root-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
                        control[epoch], record["saved_validation_reproduction"] = rescore.measure(
                            model, validation_checkpoints[epoch], validation, runtime_settings, helper, stream)
                write_json(directory / "metrics.json", record)
                control_records.append(record)
            del model, optimizer
            print("[AVERAGE] Every control policy and Adam state reproduced; starting TRAIN relabeling.", flush=True)
            command = [java, "-Xmx512m", "-XX:ActiveProcessorCount=1", "-cp",
                       str(classes) + os.pathsep + classpath, teacher.APP]
            averaged, labels, artifacts, reused = relabel(data, output, protocol_hash, command, workers, teacher)
            print("[AVERAGE] TRAIN labels sealed; fitting the averaged-label arm from the same parent.", flush=True)
            require(self_play_train.configure(runtime_settings) == runtime, "Numerical runtime changed")
            model, optimizer, steps, specification, initial = start_policy(
                parent, metadata, data, settings, source_pin["sha256"], fit)
            check_control(model, optimizer, steps, distillation / "epochs/0000", records[0], data, settings, fit)
            consumed, results = 0, []
            for epoch in range(original + extra + 1):
                update = None
                if epoch:
                    steps, update = fit.fit_epoch(model, optimizer, averaged, settings, runtime_settings, epoch, steps,
                                                 cap - consumed if epoch <= original else None)
                    if epoch <= original:
                        consumed += update["examples"]
                    require({k: v for k, v in update.items() if k != "online_ce"} ==
                            {k: v for k, v in control_records[epoch]["update"].items() if k != "online_ce"}
                            and steps == control_records[epoch]["policy_steps"], "Unmatched A/B fitting schedule")
                directory = fitting_path / "average" / f"{epoch:04d}"
                directory.mkdir(parents=True)
                record = {"epoch": epoch, "update": update, "policy_steps": steps, "policy_identity": fit.policy_identity(model)}
                if epoch in control:
                    with (directory / "root-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
                        measured = measure_average(model, validation, runtime_settings, helper, stream, epoch)
                    if epoch == 0:
                        require(measured == control[epoch], "A/B parent predictions differ")
                    record["validation"] = {
                        "control": {name: rescore.grouped(rows, helper) for name, rows in control[epoch].items()},
                        "average": {name: rescore.grouped(rows, helper) for name, rows in measured.items()},
                        "average_minus_control": rescore.comparisons(control[epoch], measured, helper),
                    }
                    score = record["validation"]["average"]["ORIGINAL"]["overall"]["root_mean"]["full_action_ce_nats"]
                    save_average(directory, model, optimizer, averaged, specification, initial,
                                 settings, epoch, steps, score, fit)
                    record["files"] = {name: receipt(directory / name)
                                       for name in ("policy.pt", "optimizer.pt", "root-metrics.jsonl")}
                write_json(directory / "metrics.json", record)
                results.append(record)
            del model, optimizer
            load(source)
            for game in opened:
                game.verify()
            require(all(receipt(Path(path)) == pin for path, pin in pins.items()), "Source or prior diagnostic changed")
            require(all(receipt(root / name) == pin == receipt(output / "runner" / name)
                        for name, pin in runner_pins.items()), "Experiment runner changed")
            require(all(receipt(classes / name) == pin for name, pin in compiled.items()), "Compiled helper changed")
            artifacts.update({path.relative_to(output).as_posix(): receipt(path)
                              for path in fitting_path.rglob("*") if path.is_file()})
            require(all(receipt(relative_file(output, name)) == pin for name, pin in artifacts.items()),
                    "Experiment artifact changed before publication")
            result = {
                **protocol, "protocol_sha256": protocol_hash, "state": "COMPLETED",
                "evidence": "DEVELOPMENT_ONLY" if settings.development else "FIXED_TRAIN_LABEL_AVERAGING_AB",
                "control_reproduced": True, "control_epochs": control_records, "labels": labels,
                "reused_label_batches": reused, "fitting_attempt": fitting_path.relative_to(output).as_posix(),
                "epochs": results, "artifacts": artifacts,
                "interpretation": "Negative AVERAGE-minus-CONTROL CE/KL changes favor averaged TRAIN labels. "
                                  "Compare arms at the same epoch and within the same validation reference. "
                                  "Intervals are exploratory paired game-bootstrap intervals without multiplicity correction. "
                                  "The reused validation cohort supplies no independent playing-strength or promotion evidence.",
            }
            write_json(output / "result.json", result)
            publish(output, output / "result.json")
    print(f"[AVERAGE] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.rescore, args.output, args.workers, args.device, args.resume)