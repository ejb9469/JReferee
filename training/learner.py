"""Scheduled policy/value updates with persistent optimizers and diagnostic validation."""

from dataclasses import asdict
import io
import math
from pathlib import Path
import platform
import random
import time

import numpy as np
import torch

from neural.progress import Progress
from neural import self_play_train as policy_train
from neural.self_play_model import load_start, save_typed_policy, snapshot
from neural.self_play_cache import require
from .artifacts import receipt, write_json
from .models import identities, load_value, save_value
from .settings import TARGET


def policy_settings(settings, round_number):
    return policy_train.Settings(
        epochs=settings.epochs, batch_size=settings.batch_size,
        candidate_batch_size=settings.candidate_batch_size, max_options=settings.max_options,
        learning_rate=settings.learning_rate, weight_decay=0, gradient_clip=settings.gradient_clip,
        seed=settings.seed + round_number, threads=settings.threads, device=settings.device,
        fill_uninitialized_memory=True)


def chunks(references, size):
    for start in range(0, len(references), size):
        yield references[start:start + size]


def value_batch(data, references, device):
    positions = [data.value(reference) for reference in references]
    return (
        torch.tensor(np.asarray([row.board for row in positions]), dtype=torch.long, device=device),
        torch.tensor(np.asarray([row.context for row in positions]), dtype=torch.long, device=device),
        torch.tensor(np.asarray([row.target for row in positions]), dtype=torch.float32, device=device),
    )


def metric(values):
    require(values, "Cannot report empty independent-game validation")
    return {"examples": sum(len(rows) for rows in values.values()), "games": len(values),
            "mean": math.fsum(math.fsum(rows) for rows in values.values()) / sum(map(len, values.values())),
            "game_mean": math.fsum(math.fsum(rows) / len(rows) for rows in values.values()) / len(values)}


@torch.no_grad()
def evaluate(policy, value, data, settings, runtime_settings, progress):
    policy.eval()
    value.eval()
    policy_games, value_games = {}, {}
    seen = 0
    progress.start("VALIDATE", "Policy diagnostic", len(data.policies["VALIDATION"]), unit="roots")
    for references in chunks(data.policies["VALIDATION"], settings.batch_size):
        roots = [data.policy(reference) for reference in references]
        losses = policy_train._cross_entropies(policy, roots, runtime_settings)
        for reference, loss in zip(references, losses):
            policy_games.setdefault(reference[0].key, []).append(loss)
        seen += len(references)
        progress.update(seen)
    progress.finish()
    seen = 0
    progress.start("VALIDATE", "Value diagnostic", len(data.positions["VALIDATION"]), unit="positions")
    for references in chunks(data.positions["VALIDATION"], settings.value_batch_size):
        board, context, target = value_batch(data, references, settings.device)
        errors = (value(board, context) - target).square().mean(1).cpu().tolist()
        require(all(math.isfinite(error) for error in errors), "Nonfinite validation value error")
        for reference, error in zip(references, errors):
            value_games.setdefault(reference[0].key, []).append(error)
        seen += len(references)
        progress.update(seen)
    progress.finish()
    return {"policy_cross_entropy": metric(policy_games), "value_mse": metric(value_games)}


def update_rate(optimizer, rate, completed, warmup):
    scale = 1 if warmup == 0 else min(1, (completed + 1) / warmup)
    for group in optimizer.param_groups:
        group["lr"] = rate * scale


def fit(data, parent, output, settings, protocol, round_number, progress=None):
    parent, output = Path(parent), Path(output)
    progress = Progress(True) if progress is None else progress
    runtime_settings = policy_settings(settings, round_number)
    runtime = policy_train.configure(runtime_settings, progress)
    policy, specification, source = load_start(
        parent / "policy.pt", data.spec, data.anchor_sha256, settings.seed)
    value, value_payload, _ = load_value(parent / "value.pt", protocol, settings.game_ender)
    require(value_payload["epoch"] == round_number - 1, "Value parent is outside the round sequence")
    before = identities(policy, value, settings.game_ender)
    policy.to(settings.device)
    value.to(settings.device)
    optimizers = {
        "policy": torch.optim.Adam(policy.parameters(), lr=settings.learning_rate),
        "value": torch.optim.Adam(value.parameters(), lr=settings.value_learning_rate),
    }
    steps = {"policy": 0, "value": 0}
    resumed = (parent / "optimizer.pt").is_file()
    require(round_number == 1 or resumed, "Missing parent optimizer state")
    if resumed:
        state = torch.load(io.BytesIO(snapshot(parent / "optimizer.pt")), map_location="cpu", weights_only=True)
        require(state["schema"] == "jreferee-policy-value-optimizer-v1"
                and state["protocol_sha256"] == protocol and state["round"] == round_number - 1
                and state["model_identities"] == before, "Optimizer does not belong to the parent models")
        for name, optimizer in optimizers.items():
            optimizer.load_state_dict(state[name])
        steps = dict(state["steps"])
    initial_steps = dict(steps)
    output.mkdir()
    print(f"[FIT] Round {round_number}: TRAIN games={len(data.games['TRAIN'])}, "
          f"VALIDATION games={len(data.games['VALIDATION'])}; validating parent", flush=True)
    initial = evaluate(policy, value, data, settings, runtime_settings, progress)
    consumed = {"policy": 0, "value": 0}
    limits = {name: settings.max_train_generation_ratio * count for name, count in data.generated.items()}
    epochs = []
    for epoch in range(1, settings.epochs + 1):
        started = time.perf_counter()
        losses = {}
        for name, model, batch_size in (("policy", policy, settings.batch_size),
                                       ("value", value, settings.value_batch_size)):
            references = list(data.policies["TRAIN"] if name == "policy" else data.positions["TRAIN"])
            random.Random(settings.seed + round_number * 10001 + epoch).shuffle(references)
            references = references[:max(0, limits[name] - consumed[name])]
            if not references:
                continue
            model.train()
            progress.start("TRAIN", f"Round {round_number} epoch {epoch}: {name}", len(references), unit="examples")
            seen, total = 0, 0.0
            optimizer = optimizers[name]
            rate = settings.learning_rate if name == "policy" else settings.value_learning_rate
            for selected in chunks(references, batch_size):
                update_rate(optimizer, rate, steps[name], settings.warmup_steps)
                if name == "policy":
                    roots = [data.policy(reference) for reference in selected]
                    errors = policy_train.train_batch(model, optimizer, roots, runtime_settings)
                    total += math.fsum(errors)
                else:
                    board, context, target = value_batch(data, selected, settings.device)
                    optimizer.zero_grad(set_to_none=True)
                    mse = (model(board, context) - target).square().mean()
                    require(torch.isfinite(mse).item(), "Nonfinite bootstrap value loss")
                    (mse * 0.5).backward()
                    torch.nn.utils.clip_grad_norm_(model.parameters(), settings.gradient_clip, error_if_nonfinite=True)
                    optimizer.step()
                    require(all(torch.isfinite(parameter).all().item() for parameter in model.parameters()),
                            "Nonfinite bootstrap value parameters")
                    total += mse.item() * len(selected)
                steps[name] += 1
                consumed[name] += len(selected)
                seen += len(selected)
                progress.update(seen, f"online loss {total / seen:.6f}")
            progress.finish()
            losses[name] = total / seen
        epochs.append({"epoch": epoch, "online_losses": losses, "elapsed_seconds": time.perf_counter() - started})
        if all(consumed[name] == limits[name] for name in consumed):
            break
    require(all(steps[name] > initial_steps[name] for name in steps), "Both networks require a scheduled update")
    validation = evaluate(policy, value, data, settings, runtime_settings, progress)
    policy.cpu().eval()
    value.cpu().eval()
    policy.proposal_profile = settings.profile
    after = identities(policy, value, settings.game_ender)
    data.verify()
    save_typed_policy(output / "policy.pt", policy, data, specification, source, round_number,
                      validation["policy_cross_entropy"]["mean"])
    save_value(output / "value.pt", value, data.value_spec_text, value_payload["initial_value"],
               protocol, settings.game_ender, round_number, data.receipts(), validation["value_mse"]["mean"])
    optimizer_state = {
        "schema": "jreferee-policy-value-optimizer-v1", "protocol_sha256": protocol, "round": round_number,
        "model_identities": after, "steps": steps,
        **{name: optimizer.state_dict() for name, optimizer in optimizers.items()},
    }
    with (output / "optimizer.pt").open("xb") as stream:
        torch.save(optimizer_state, stream)
    report = {
        "schema": "jreferee-policy-value-update-v1", "complete": True, "round": round_number,
        "target_contract": TARGET, "protocol_sha256": protocol, "settings": asdict(settings), "runtime": runtime,
        "initial_policy": source, "initial_value": value_payload["initial_value"],
        "datasets": data.receipts(), "initial_validation": initial, "validation": validation,
        "validation_selection": "DIAGNOSTIC_ONLY", "checkpoint_selection": "LAST_SCHEDULED_UPDATE",
        "checkpoint_epoch_semantics": "LEARNING_ROUND",
        "anchor_updated": False, "incumbent_updated": False, "promotion_performed": False, "test_opened": False,
        "optimizer_resumed": resumed, "optimizer_steps": steps,
        "round_optimizer_steps": {name: steps[name] - initial_steps[name] for name in steps},
        "new_training_examples": data.generated, "consumed_training_examples": consumed,
        "train_generation_ratio": {name: consumed[name] / data.generated[name] for name in consumed},
        "epochs": epochs, "before": before, "after": after,
        "parameters_changed": {name: before[name] != after[name] for name in before},
        "policy_checkpoint": receipt(output / "policy.pt"), "value_checkpoint": receipt(output / "value.pt"),
        "optimizer_checkpoint": receipt(output / "optimizer.pt"),
        "versions": {"python": platform.python_version(), "torch": str(torch.__version__),
                     "numpy": str(np.__version__)},
    }
    write_json(output / "training.json", report)
    restored_policy, _, _ = load_start(output / "policy.pt", data.spec, data.anchor_sha256, settings.seed)
    restored_value, _, _ = load_value(output / "value.pt", protocol, settings.game_ender)
    require(identities(restored_policy, restored_value, settings.game_ender) == after, "Model readback differs")
    print(f"[FIT] Round {round_number} saved; policy CE={validation['policy_cross_entropy']['mean']:.6f}, "
          f"value MSE={validation['value_mse']['mean']:.6f}; changed={report['parameters_changed']}", flush=True)
    return report