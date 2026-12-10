"""Reproduce the last policy update, then fit its frozen replay data for a fixed budget."""

import argparse
import hashlib
import importlib.util
import io
import json
import math
from pathlib import Path
import random
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--extra-epochs", type=int, default=4)
    parser.add_argument("--device", choices=("cpu", "cuda"))
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/distillation_check.py as a file.")
    sys.dont_write_bytecode = True
    runtime_path = args.run.absolute() / "runtime"
    if not (runtime_path / "training/learner.py").is_file():
        parser.error("The source campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime_path))

import torch

from neural import self_play_train
from neural.self_play_cache import POWERS, integer, require
from neural.self_play_model import load_start, save_typed_policy, snapshot
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.data import GameTargets, ReplayData
from training.experiment import load, request_for, snapshot_path, status
from training.learner import chunks, policy_settings, update_rate
from training.models import inference_identity
from training.runtime import parallel


SCHEMA = "jreferee-fixed-data-distillation-check-v1"


def policy_identity(model):
    return inference_identity(model, {"architecture": "typed-gru-v1", "hidden": model.hidden})


def differences(actual, expected, name="state"):
    if isinstance(actual, torch.Tensor) and isinstance(expected, torch.Tensor):
        left, right = actual.detach().cpu(), expected.detach().cpu()
        if left.shape != right.shape or left.dtype != right.dtype:
            return [f"{name}: tensor shape or dtype differs"]
        if torch.equal(left, right):
            return []
        error = (left.double() - right.double()).abs().max().item()
        return [f"{name}: tensor differs; maximum absolute difference {error}"]
    if type(actual) is not type(expected):
        return [f"{name}: value types differ"]
    if isinstance(actual, dict):
        if actual.keys() != expected.keys():
            return [f"{name}: keys differ"]
        return [error for key in actual for error in differences(actual[key], expected[key], f"{name}.{key}")]
    if isinstance(actual, (list, tuple)):
        if len(actual) != len(expected):
            return [f"{name}: lengths differ"]
        return [error for index, (a, b) in enumerate(zip(actual, expected))
                for error in differences(a, b, f"{name}.{index}")]
    return [] if actual == expected else [f"{name}: {actual!r} differs from {expected!r}"]


def read_optimizer(directory, metadata, protocol, round_number):
    state = torch.load(io.BytesIO(snapshot(directory / "optimizer.pt")), map_location="cpu", weights_only=True)
    require(state["schema"] == "jreferee-policy-value-optimizer-v1"
            and state["protocol_sha256"] == protocol and state["round"] == round_number
            and state["model_identities"] == metadata["inference_identities"],
            "Optimizer does not belong to its source snapshot")
    integer(state["steps"]["policy"], 0, 1 << 63, "policy optimizer steps")
    return state


def read_replay(source, plan, settings, training, workers):
    jobs, pins = [], {}
    for number in range(max(1, settings.rounds - settings.replay_rounds + 1), settings.rounds + 1):
        parent, metadata = snapshot_path(source, number - 1)
        path = source / "rounds" / f"{number:04d}" / "collection.json"
        pin = receipt(path)
        report = read_json(path, pin)
        assigned = plan["rounds"][number - 1]["games"]
        require(report["schema"] == plan["schema"] and report["complete"] is True
                and report["round"] == number and report["protocol_sha256"] == training["protocol_sha256"]
                and report["parent_snapshot"] == receipt(parent / "snapshot.json")
                and report["producer"] == metadata["inference_identities"]
                and report["historical_payloads_opened"] is False and report["evaluation_games_opened"] is False
                and [{"seed": row["seed"], "split": row["split"]} for row in report["games"]] == assigned,
                f"Round {number} collection differs from its assigned producer or games")
        pins[path.relative_to(source).as_posix()] = pin
        pins[(parent / "snapshot.json").relative_to(source).as_posix()] = receipt(parent / "snapshot.json")
        jobs.extend((number, parent, row) for row in report["games"]
                    if row["split"] == "TRAIN" or number == settings.rounds)

    def read(job, stop):
        number, parent, row = job
        require(not stop.is_set(), "Replay read cancelled")
        manifest = relative_file(source, row["file"])
        require(receipt(manifest) == row["receipt"], "Replay manifest changed")
        expected = request_for(source, plan, settings, number,
                               {"seed": row["seed"], "split": row["split"]}, parent)
        return GameTargets(manifest.parent, expected)

    opened = parallel(jobs, workers, read, phase="FIXED DATA", unit="games")
    data = ReplayData(opened, settings.rounds, settings, receipt(source / "assets/anchor.bin")["sha256"])
    require(data.receipts() == training["datasets"] and data.generated == training["new_training_examples"],
            "Reconstructed replay window differs from the original training report")
    return data, opened, pins


def epoch_references(references, settings, epoch, remaining=None):
    selected = list(references)
    seed = settings.seed + settings.rounds * 10001 + epoch
    random.Random(seed).shuffle(selected)
    if remaining is not None:
        selected = selected[:max(0, remaining)]
    digest = hashlib.sha256()
    for game, position, power in selected:
        digest.update(f"{game.key}:{position}:{power}\n".encode("ascii"))
    return selected, seed, digest.hexdigest()


def fit_epoch(model, optimizer, data, settings, runtime, epoch, steps, remaining=None):
    references, seed, order_hash = epoch_references(data.policies["TRAIN"], settings, epoch, remaining)
    initial_steps, seen, total, rates = steps, 0, 0.0, []
    model.train()
    for selected in chunks(references, settings.batch_size):
        update_rate(optimizer, settings.learning_rate, steps, settings.warmup_steps)
        rates.append(optimizer.param_groups[0]["lr"])
        errors = self_play_train.train_batch(model, optimizer, [data.policy(ref) for ref in selected], runtime)
        total += math.fsum(errors)
        seen += len(selected)
        steps += 1
        if steps - initial_steps == 1 or steps - initial_steps % 100 == 0 or seen == len(references):
            print(f"[FIT CHECK] Epoch {epoch}: {seen}/{len(references)} roots; online CE {total / seen:.6f}",
                  flush=True)
    return steps, {
        "examples": seen, "steps": steps - initial_steps, "shuffle_seed": seed, "order_sha256": order_hash,
        "online_ce": total / seen if seen else None,
        "first_learning_rate": rates[0] if rates else None, "last_learning_rate": rates[-1] if rates else None,
    }


@torch.inference_mode()
def measure(model, data, split, runtime, helper, stream, epoch):
    model.eval()
    references, rows, largest_error = data.policies[split], [], 0.0
    for selected in chunks(references, runtime.batch_size):
        roots = [data.policy(ref) for ref in selected]
        scored = helper.score_candidates(model, roots, runtime)
        original = self_play_train._cross_entropies(model, roots, runtime)
        for (game, position, power), root, logp, loss in zip(selected, roots, scored, original):
            units = len(root.locations)
            metrics, _ = helper.policy_metrics(logp, root.probabilities, units)
            largest_error = max(largest_error, abs(metrics["full_action_ce_nats"] - loss))
            require(math.isclose(metrics["full_action_ce_nats"], loss, **helper.LOSS_TOLERANCE),
                    "Decomposed loss differs from the frozen training objective")
            row = {
                "key": f"{game.key}:{position}:{power}", "game": game.key, "seed": str(game.seed),
                "position": position, "power": POWERS[root.context[0]], "collection_round": str(game.round),
                "units": units, "candidates": len(root.actions),
                "unit_bucket": "1-3" if units <= 3 else "4-6" if units <= 6 else "7+",
                "recorded_type": f"{game.request['profile']}/lambda={root.types[0]}",
                "deployment_profile": helper.deployment_name(root), **metrics,
            }
            rows.append(row)
            stream.write(json.dumps({"epoch": epoch, "split": split, **row}, allow_nan=False) + "\n")
        if len(rows) == len(selected) or len(rows) % (100 * runtime.batch_size) == 0 or len(rows) == len(references):
            print(f"[MEASURE] Epoch {epoch} {split}: {len(rows)}/{len(references)} roots", flush=True)
    result = helper.grouped(rows)
    result["by_collection_round"] = {
        number: helper.summary([row for row in rows if row["collection_round"] == number])
        for number in sorted({row["collection_round"] for row in rows}, key=int)}
    result["maximum_frozen_loss_difference"] = largest_error
    return result


def saved_loss(measured, expected, helper):
    actual = measured["overall"]
    root_mean = actual["root_mean"]["full_action_ce_nats"]
    game_mean = actual["game_mean"]["full_action_ce_nats"]
    return {
        "passed": actual["roots"] == expected["examples"] and actual["games"] == expected["games"]
                  and math.isclose(root_mean, expected["mean"], **helper.LOSS_TOLERANCE)
                  and math.isclose(game_mean, expected["game_mean"], **helper.LOSS_TOLERANCE),
        "expected": expected,
        "actual": {"examples": actual["roots"], "games": actual["games"], "mean": root_mean, "game_mean": game_mean},
    }


def save_epoch(directory, model, optimizer, data, specification, initial, round_number, steps, record):
    policy_round = round_number - 1 if record["epoch"] == 0 else round_number
    save_typed_policy(directory / "policy.pt", model, data, specification, initial, policy_round,
                      record["measurements"]["VALIDATION"]["overall"]["root_mean"]["full_action_ce_nats"])
    state = {"schema": SCHEMA, "epoch": record["epoch"], "source_round": round_number,
             "policy_steps": steps, "policy_identity": policy_identity(model), "optimizer": optimizer.state_dict()}
    with (directory / "optimizer.pt").open("xb") as stream:
        torch.save(state, stream)
    restored, _, _ = load_start(directory / "policy.pt", data.spec, data.anchor_sha256, data.split_seed)
    restored_state = torch.load(io.BytesIO(snapshot(directory / "optimizer.pt")), map_location="cpu", weights_only=True)
    require(policy_identity(restored) == state["policy_identity"] and not differences(restored_state, state),
            "Diagnostic policy or optimizer readback differs")
    record["policy_identity"] = state["policy_identity"]
    record["files"] = {name: receipt(directory / name) for name in ("policy.pt", "optimizer.pt", "root-metrics.jsonl")}
    write_json(directory / "metrics.json", record)


def run(source, output, workers=8, extra_epochs=4, device=None):
    source, output = Path(source).absolute(), Path(output).absolute()
    integer(workers, 1, 8, "data-reading workers")
    integer(extra_epochs, 1, 10, "extra fixed-data epochs")
    a, b = source.resolve(), output.resolve()
    require(a != b and a not in b.parents and b not in a.parents, "Use an output directory outside the campaign")
    relative_file(source, "protocol.json")
    relative_file(output, "protocol.json")
    require(not output.exists() and output.parent.is_dir(), "Choose an unused output directory")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing campaign lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(location).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for location in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute the diagnostic as a file to use the campaign's frozen packages")
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "The source campaign must be complete")
        require(device is None or device == settings.device, "Reproduction requires the original training device")
        parent, parent_meta = snapshot_path(source, settings.rounds - 1)
        final, final_meta = snapshot_path(source, settings.rounds)
        training = read_json(final / "training.json", final_meta["files"]["training.json"])
        source_pin = receipt(source / "protocol.json")
        require(training["complete"] is True and training["round"] == settings.rounds
                and training["protocol_sha256"] == source_pin["sha256"] and training["settings"] == plan["settings"]
                and training["policy_checkpoint"] == final_meta["files"]["policy.pt"]
                and training["optimizer_checkpoint"] == final_meta["files"]["optimizer.pt"],
                "Final training report differs from the frozen protocol")
        original_epochs = len(training["epochs"])
        require(1 <= original_epochs <= settings.epochs
                and [row["epoch"] for row in training["epochs"]] == list(range(1, original_epochs + 1)),
                "Invalid original epoch schedule")
        output.mkdir()
        runner = output / "runner/training"
        runner.mkdir(parents=True)
        sources = {name: freeze(Path(__file__).with_name(name), runner / name)
                   for name in ("distillation_check.py", "transfer_audit.py")}
        spec = importlib.util.spec_from_file_location("fixed_data_metrics", runner / "transfer_audit.py")
        require(spec is not None and spec.loader is not None, "Cannot load the frozen metric helper")
        helper = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(helper)
        data, opened, pins = read_replay(source, plan, settings, training, workers)
        pins[(final / "snapshot.json").relative_to(source).as_posix()] = receipt(final / "snapshot.json")
        runtime_settings = policy_settings(settings, settings.rounds)
        runtime = self_play_train.configure(runtime_settings)
        require(runtime == training["runtime"], "Reproduction requires the original numerical runtime and device")
        policy, specification, initial = load_start(parent / "policy.pt", data.spec, data.anchor_sha256, settings.seed)
        require(policy_identity(policy) == parent_meta["inference_identities"]["policy"], "Parent policy identity differs")
        policy.to(settings.device)
        optimizer = torch.optim.Adam(policy.parameters(), lr=settings.learning_rate)
        resumed = (parent / "optimizer.pt").is_file()
        steps = 0
        if resumed:
            state = read_optimizer(parent, parent_meta, source_pin["sha256"], settings.rounds - 1)
            optimizer.load_state_dict(state["policy"])
            steps = state["steps"]["policy"]
        require(resumed == training["optimizer_resumed"] and (resumed or settings.rounds == 1),
                "Parent optimizer restoration differs from the original update")
        initial_steps, original_consumed = steps, 0
        cap = settings.max_train_generation_ratio * data.generated["policy"]
        protocol = {
            "schema": SCHEMA, "source_run": str(source), "source_protocol": source_pin,
            "parent_round": settings.rounds - 1, "source_round": settings.rounds,
            "source_training": receipt(final / "training.json"), "source_inputs": pins, "runner": sources,
            "data_read_workers": workers, "training_processes": 1, "runtime": runtime,
            "source_settings": plan["settings"], "datasets": data.receipts(),
            "cohort": {split: {"games": len(data.games[split]), "positions": len(data.positions[split]),
                               "policy_roots": len(data.policies[split])} for split in ("TRAIN", "VALIDATION")},
            "original_epochs": original_epochs, "extra_epochs": extra_epochs,
            "original_policy_example_cap": cap, "extra_policy_examples": extra_epochs * len(data.policies["TRAIN"]),
            "extra_epoch_budget": "FULL_REPLAY_PASSES_OUTSIDE_THE_CAMPAIGN_GENERATION_CAP",
            "optimizer_resumed": resumed, "initial_policy_steps": initial_steps,
            "conditioning": "RECORDED_TRAINING_TYPES", "loss": "ROOT_MEAN_FULL_ACTION_CROSS_ENTROPY",
            "training_performed": True, "value_updates": 0, "new_games": 0, "seeds_reserved": 0,
            "evaluation_match_payloads_opened": False,
            "older_validation_payloads_opened": False, "promotion_performed": False,
            "checkpoint_selection_performed": False, "stopping_rule": "FIXED_EPOCH_BUDGET",
        }
        write_json(output / "protocol.json", protocol)
        records, reproduction = [], None
        for epoch in range(original_epochs + extra_epochs + 1):
            directory = output / "epochs" / f"{epoch:04d}"
            directory.mkdir(parents=True)
            update = None
            if epoch:
                remaining = cap - original_consumed if epoch <= original_epochs else None
                steps, update = fit_epoch(policy, optimizer, data, settings, runtime_settings, epoch, steps, remaining)
                if epoch <= original_epochs:
                    original_consumed += update["examples"]
            with (directory / "root-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
                measured = {split: measure(policy, data, split, runtime_settings, helper, stream, epoch)
                            for split in ("TRAIN", "VALIDATION")}
            record = {
                "epoch": epoch, "stage": "PARENT" if epoch == 0 else
                         "ORIGINAL_UPDATE" if epoch <= original_epochs else "EXTRA_FIXED_DATA",
                "policy_steps": steps, "update": update, "measurements": measured,
            }
            save_epoch(directory, policy, optimizer, data, specification, initial, settings.rounds, steps, record)
            records.append(record)
            if epoch == 0:
                check = saved_loss(measured["VALIDATION"], training["initial_validation"]["policy_cross_entropy"], helper)
                write_json(output / "parent-validation.json", check)
                require(check["passed"], "Parent validation loss did not reproduce; see parent-validation.json")
            if epoch == original_epochs:
                expected_policy, _, _ = load_start(final / "policy.pt", data.spec, data.anchor_sha256, settings.seed)
                expected_state = read_optimizer(final, final_meta, source_pin["sha256"], settings.rounds)
                model_errors = differences(policy.state_dict(), expected_policy.state_dict(), "policy")
                optimizer_errors = differences(optimizer.state_dict(), expected_state["policy"], "optimizer")
                check = saved_loss(measured["VALIDATION"], training["validation"]["policy_cross_entropy"], helper)
                counts_match = (steps == training["optimizer_steps"]["policy"] == expected_state["steps"]["policy"]
                                and steps - initial_steps == training["round_optimizer_steps"]["policy"]
                                and original_consumed == training["consumed_training_examples"]["policy"])
                online_match = all(
                    (record["update"]["online_ce"] is None and "policy" not in saved["online_losses"])
                    or (record["update"]["online_ce"] is not None and "policy" in saved["online_losses"]
                        and math.isclose(record["update"]["online_ce"], saved["online_losses"]["policy"],
                                         **helper.LOSS_TOLERANCE))
                    for record, saved in zip(records[1:], training["epochs"]))
                reproduction = {
                    "passed": not model_errors and not optimizer_errors and check["passed"] and counts_match and online_match,
                    "policy_tensors_identical": not model_errors, "optimizer_state_identical": not optimizer_errors,
                    "policy_differences": model_errors, "optimizer_differences": optimizer_errors,
                    "validation": check, "counts_match": counts_match, "online_losses_match": online_match,
                    "policy_steps": steps, "original_examples_consumed": original_consumed,
                }
                write_json(output / "reproduction.json", reproduction)
                del expected_policy, expected_state
                require(reproduction["passed"],
                        "Original policy update did not reproduce; see reproduction.json. Extra fitting was not started.")
                print("[FIT CHECK] Original policy tensors and Adam state reproduced; starting extra fixed-data passes.",
                      flush=True)
        load(source)
        status(source, plan)
        require(receipt(source / "protocol.json") == source_pin
                and all(receipt(relative_file(source, name)) == pin for name, pin in pins.items()),
                "Source protocol or collection changed during the diagnostic")
        for game in opened:
            game.verify()
        require(all(receipt(Path(__file__).with_name(name)) == pin and receipt(runner / name) == pin
                    for name, pin in sources.items()), "Diagnostic sources changed during execution")
        require(reproduction is not None and reproduction["passed"], "Missing original-update reproduction")
        result = {
            **protocol, "state": "COMPLETED", "protocol_sha256": receipt(output / "protocol.json")["sha256"],
            "evidence": "DEVELOPMENT_ONLY" if settings.development else "FIXED_DATA_FITTING_DIAGNOSTIC",
            "reproduction": reproduction, "epochs": records,
            "interpretation_boundary": "The fixed budget tests fitting and generalization on existing targets. "
                                       "It supplies no playing-strength evidence and selects no checkpoint.",
        }
        write_json(output / "result.json", result)
    print(f"[FIT CHECK] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.output, args.workers, args.extra_epochs, args.device)