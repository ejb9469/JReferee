#!/usr/bin/env python3
"""Prepare and resume unchanged-budget historical-replay continuations.

Place both launchers in the JReferee root's helper-scripts/ directory.
Examples from the project root, using the existing CUDA Python environment:
    python -B helper-scripts/learning_campaign.py prepare \
        --from-run data/learning-stochastic-010 --run data/learning-stochastic-011
    python -B helper-scripts/learning_campaign.py run \
        --from-run data/learning-stochastic-010 --run data/learning-stochastic-011

The project root defaults to the parent of helper-scripts/, independently of
the working directory. --repo-root overrides it. Campaign paths are relative
to the selected project root; absolute campaign paths are also accepted.

The source must have finished learning and its fixed-reference comparison.
Settings, both Adam states, the replay budget, the seed ledger, and the fixed
reference package are inherited. Historical games come from fresh source TRAIN
collections. The source's older historical pool is never rolled forward.

For a new campaign, --workers 12 prepares a recorded execution limit of up to
12 concurrent collection games or fixed-reference comparison pairs. The
inherited protocol's settings.workers stays unchanged. This launcher adapts the
frozen parallel executor in memory; no frozen runtime files are edited.
worker-execution.json records both worker counts and pins preserved launchers.
Run reuses that limit if --workers is omitted and rejects a different value.
Fitting, PyTorch threads, batch sizes, seeds and all game budgets are unchanged.
Prepare the limit before any collection; existing prepared campaigns retain
their original execution contract. Use the same launcher version to resume.

Prepare reserves the new campaign's seeds and runs parity/configuration checks;
it starts no self-play or fitting. Review continuation-preparation.json before
Run. Run uses the historical-replay helper, then compares with the inherited
fixed reference and writes continuation-feedback.json. Repeat the same stage
after interruption. Preserve incomplete directories and all seed reservations.

--remote-config selects remote collection during Prepare. The same historical
replay, fitting, fixed-reference comparison and feedback run on the coordinator.
The source must already have frozen remote support and satisfy the same local
continuation prerequisites. Remote endpoints and this driver are preserved under
remote-continuation; Run inherits them and rejects configuration changes.
--workers is unavailable in remote mode; comparison keeps settings.workers.

This supports the reviewed helper versions below and their existing 2-12 round,
one-epoch contract. It provides no hyperparameter, reference, or deployment
override. Keep existing campaign-specific launchers for already prepared runs.
No repository, source campaign, or deployment files are replaced.
"""

import argparse
from collections import Counter
from contextlib import contextmanager
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
from types import SimpleNamespace


PREPARATION = "continuation-preparation.json"
FEEDBACK = "continuation-feedback.json"
WORKER_EXECUTION = "worker-execution.json"
REMOTE_CONTINUATION = "remote-continuation.json"
EXECUTION_SCHEMA = "jreferee-campaign-worker-execution-v1"
HELPERS = {
    "reference": ("fixed-reference/reference_compare.py", {
        "bytes": 19756,
        "sha256": "5a41930f6788945e75873cb962e114a6851fce3ea3ec8d878533d8e5de72e3b4",
    }),
    "history": ("historical-replay/historical_replay.py", {
        "bytes": 25793,
        "sha256": "c578535b2dcaa576f60d4858dd36da0cb795aa243a9c3c8b1a3e80f90b1c4523",
    }),
}
HISTORY_CONTRACT = {
    "selection": "ROUND_STRATIFIED_SHA256_V1", "source": "IMMEDIATE_PARENT_FRESH_TRAIN",
    "targets": "ORIGINAL_FROZEN_LABELS", "uses_per_game": 2,
    "historical_validation_payloads_opened": 0, "evaluation_payloads_opened": 0,
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def receipt(path):
    require(path.is_file() and not path.is_symlink(), f"Missing regular file: {path}")
    with path.open("rb") as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
        after = os.fstat(stream.fileno())
    require((before.st_size, before.st_mtime_ns) == (after.st_size, after.st_mtime_ns),
            f"File changed while hashing: {path}")
    return {"bytes": after.st_size, "sha256": digest}


def read_pinned(path, expected=None):
    require(path.is_file() and not path.is_symlink(), f"Missing regular file: {path}")
    with path.open("rb") as stream:
        raw = stream.read(16 * 1024 * 1024 + 1)
    require(len(raw) <= 16 * 1024 * 1024, f"JSON exceeds its size bound: {path}")
    require(expected is None or expected == {
        "bytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest(),
    }, f"Receipt mismatch: {path}")
    result = json.loads(raw)
    require(type(result) is dict, f"Expected a JSON object: {path}")
    return result


def relative_file(root, name):
    require(type(name) is str and name and "\\" not in name, "Invalid artifact path")
    relative = Path(name)
    require(not relative.is_absolute() and ".." not in relative.parts, "Artifact escapes the campaign")
    path = root / relative
    require(path.resolve() == path, f"Linked artifact path: {path}")
    return path


def helper(run, role):
    name, expected = HELPERS[role]
    path = relative_file(run, name)
    require(receipt(path) == expected,
            f"Unsupported helper version: {path}. Preserve it; review any helper upgrade separately")
    spec = importlib.util.spec_from_file_location(f"continuation_{role}", path)
    require(spec is not None and spec.loader is not None, f"Cannot load helper: {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def bootstrap(source, runtime_run):
    require("training" not in sys.modules and "neural" not in sys.modules,
            "Execute this script in a fresh Python process")
    identity = read_pinned(source / "identity.json")
    plan = read_pinned(source / "protocol.json", identity["protocol"])
    require(identity["run_id"] == plan["run_id"], "Source identity differs")
    pins = {}
    for row in plan["inputs"]:
        if row["file"].endswith(".py"):
            path = Path(row["file"])
            require(path.parts[0] == "runtime", "Python input is outside the frozen runtime")
            require(row["file"] not in pins, "Duplicate frozen Python input")
            pins[row["file"]] = {key: row[key] for key in ("bytes", "sha256")}
            require(receipt(relative_file(runtime_run, row["file"])) == pins[row["file"]],
                    f"Frozen Python runtime differs from the source: {row['file']}")
    actual = {
        path.relative_to(runtime_run).as_posix()
        for package in ("training", "neural")
        for path in (runtime_run / "runtime" / package).glob("*.py")
    }
    require(actual == set(pins) and "runtime/training/experiment.py" in pins,
            "Unexpected or missing frozen Python modules")
    sys.dont_write_bytecode = True
    sys.path.insert(0, str(runtime_run / "runtime"))
    from training import artifacts, experiment, runtime
    return SimpleNamespace(artifacts=artifacts, experiment=experiment, runtime=runtime)


def worker_execution(api, run, plan, workers, create=False):
    path = relative_file(run, WORKER_EXECUTION)
    saved = read_pinned(path) if path.exists() else None
    if saved is None and workers is None:
        return None
    effective = saved["effective_workers"] if workers is None else workers
    require(type(effective) is int and 1 <= effective <= 12, "Execution workers must be between 1 and 12")
    origins = {name: Path(__file__).resolve().with_name(name)
               for name in ("learning_campaign.py", "learning_campaign.ps1")}
    expected = {
        "schema": EXECUTION_SCHEMA, "run": str(run), "protocol": receipt(run / "protocol.json"),
        "protocol_workers": plan["settings"]["workers"], "effective_workers": effective,
        "phases": ["COLLECT", "FIXED COMPARE"],
        "runner_files": {name: receipt(origin) for name, origin in origins.items()},
    }
    if saved is None:
        require(create and not (run / PREPARATION).exists() and not any((run / "rounds").iterdir()),
                "Choose execution workers during Prepare for a new campaign; preserve existing campaigns")
        api.artifacts.write_json(path, expected)
    else:
        require(saved == expected,
                "Worker execution or launcher changed; use the prepared worker count and preserved launcher "
                "under worker-execution with --repo-root (Python) or -ProjectRoot (PowerShell)")
    directory = relative_file(run, "worker-execution")
    if create:
        directory.mkdir(exist_ok=True)
    require(directory.is_dir(), "Missing preserved worker-execution launcher")
    require({p.name for p in directory.iterdir()} <= set(origins), "Unexpected worker-execution files")
    for name, origin in origins.items():
        target = relative_file(run, "worker-execution/" + name)
        if create and not target.exists():
            api.artifacts.freeze(origin, target)
        require(receipt(target) == expected["runner_files"][name], "Preserved worker launcher differs")
    return {
        "file": WORKER_EXECUTION, "receipt": receipt(path),
        "protocol_workers": expected["protocol_workers"], "effective_workers": effective,
        "phases": expected["phases"],
    }


@contextmanager
def execution_pool(api, execution):
    if execution is None:
        yield
        return
    original = api.runtime.parallel
    require(api.experiment.parallel is original, "Unsupported frozen collection executor")

    def scheduled(jobs, workers, operation, phase="COLLECT", unit="games"):
        require((phase, unit) in (("COLLECT", "games"), ("FIXED COMPARE", "pairs"))
                and workers == execution["protocol_workers"], "Unexpected worker dispatch")
        effective = execution["effective_workers"]
        print(f"[WORKERS] {phase}: up to {effective} workers "
              f"(inherited protocol: {workers})", flush=True)
        return original(jobs, effective, operation, phase=phase, unit=unit)

    # Collection holds an imported alias; comparison imports the runtime inside run_learning.
    api.runtime.parallel = api.experiment.parallel = scheduled
    try:
        yield
    finally:
        api.runtime.parallel = api.experiment.parallel = original


def execution_report(report, execution):
    return report if execution is None else {**report, "worker_execution": execution}


def remote_configuration(runtime_run, path, saved):
    require((runtime_run / "runtime/training/remote.py").is_file(),
            "The source needs frozen remote support; preserve existing runtimes")
    from training.remote import Configuration, frozen_plan

    frozen_plan(runtime_run)
    configuration = Configuration.read(path)
    if saved is not None:
        require(configuration.document() == saved["configuration"],
                "Remote configuration differs from the prepared continuation")
    return configuration


def remote_execution(api, run, configuration, create=False):
    path = relative_file(run, REMOTE_CONTINUATION)
    saved = read_pinned(path) if path.exists() else None
    origin = Path(__file__).resolve()
    expected = {
        "schema": "jreferee-remote-continuation-v1", "protocol": receipt(run / "protocol.json"),
        "configuration": configuration.document(), "runner": receipt(origin),
        "fitting": "COORDINATOR", "comparison": "COORDINATOR",
    }
    require(not (run / WORKER_EXECUTION).exists(), "Local worker override conflicts with remote continuation")
    if saved is None:
        require(create and not (run / PREPARATION).exists() and not any((run / "rounds").iterdir())
                and not (run / "remote-execution.json").exists(),
                "Choose remote continuation during Prepare before any collection")
    else:
        require(saved == expected,
                "Remote continuation or launcher changed; use the preserved remote-continuation/learning_campaign.py")
    directory = relative_file(run, "remote-continuation")
    if create:
        directory.mkdir(exist_ok=True)
    runner, config = directory / "learning_campaign.py", directory / "workers.json"
    if create and not runner.exists():
        api.artifacts.freeze(origin, runner)
    require(receipt(runner) == expected["runner"], "Preserved remote continuation runner changed")
    if create and not config.exists():
        api.artifacts.write_json(config, expected["configuration"])
    require(read_pinned(config) == expected["configuration"], "Preserved remote configuration changed")
    if saved is None:
        api.artifacts.write_json(path, expected)
    return {"file": REMOTE_CONTINUATION, "receipt": receipt(path)}


@contextmanager
def remote_collection(api, history, run, configuration):
    if configuration is None:
        yield
        return
    from training.remote import RemoteCollector

    original = history.collect
    require(original is api.experiment.collect, "Unsupported frozen historical collection hook")
    collector = RemoteCollector(configuration)
    prepared = False

    def collect(destination, plan, settings, number):
        nonlocal prepared
        require(Path(destination) == run, "Remote collector was invoked for a different campaign")
        if not prepared:
            # The historical runner holds the campaign lock while invoking this hook.
            collector.prepare(run, plan)
            prepared = True
        return original(destination, plan, settings, number, collector=collector)

    history.collect = collect
    try:
        yield
    finally:
        history.collect = original


def continuation_report(report, execution, remote):
    report = execution_report(report, execution)
    return report if remote is None else {**report, "remote_continuation": remote}


def check_comparison(result, protocol, snapshot, settings, fixed):
    expected = {
        "schema": "jreferee-fixed-reference-comparison-v1", "protocol_sha256": protocol,
        "checkpoint_round": settings.rounds, "candidate_snapshot": snapshot,
        "reference_role": "PINNED_PACKAGE_CANDIDATE", "candidate_role": "FINAL_SNAPSHOT",
        "opponents": "SIX_FROZEN_INCUMBENT_AGENTS",
        "reference_package": fixed["package"], "reference_protocol_sha256": fixed["protocol_sha256"],
        "reference_snapshot": fixed["snapshot"], "reference_inference_identities": fixed["identities"],
        "incumbent_updated": False, "promotion_performed": False,
        "evaluation_archives_used_for_training": False,
    }
    require(all(result.get(key) == value for key, value in expected.items()),
            "Comparison has a different learner, fixed reference, or deployment contract")
    if result["state"] == "COMPLETED":
        evidence = ({"DEVELOPMENT_ONLY"} if settings.development else {
            "POSITIVE_VS_FIXED_REFERENCE", "NEGATIVE_VS_FIXED_REFERENCE", "INCONCLUSIVE",
        })
        require(result["games"] == settings.rotations * 14
                and len(result["rotation_t_interval_95"]) == 2 and result["evidence"] in evidence,
                "Unexpected completed comparison cohort")
    else:
        require(result["state"] == "SKIPPED_REFERENCE_IDENTICAL" and result["games"] == 0
                and result["evidence"] == "IDENTICAL_REFERENCE_PARAMETERS",
                "Finish the source's fixed-reference comparison before continuing")


def inspect_source(api, path):
    require(receipt(path / ".run.lock")["bytes"] == 1, "Missing existing source campaign lock")
    with api.artifacts.locked(path / ".run.lock"):
        plan, settings = api.experiment.load(path)
        final, metadata = api.experiment.snapshot_path(path, settings.rounds)
        require(api.experiment.status(path, plan)["learning_complete"] is True,
                "Finish all source learning rounds before continuing")
        report = api.artifacts.read_json(final / "training.json", metadata["files"]["training.json"])
        require(report["complete"] is True and report["optimizer_resumed"] is True
                and report["after"] == metadata["inference_identities"]
                and report["settings"] == plan["settings"]
                and report["optimizer_checkpoint"] == metadata["files"]["optimizer.pt"],
                "Source final report or optimizer differs")
        steps = report["optimizer_steps"]
        require(set(steps) == {"policy", "value"}
                and all(type(value) is int and value > 0 for value in steps.values()),
                "Invalid source optimizer counters")
        reference, history = helper(path, "reference"), helper(path, "history")
        declaration, saved, package, package_report = reference.read_reference(path, plan, settings)
        fixed = {
            "package": saved["package"],
            "protocol_sha256": package_report["reviewed"]["protocol_sha256"],
            "snapshot": package_report["files"]["evidence/snapshot.json"],
            "identities": package_report["inference_identities"],
        }
        historical_path, historical, _ = history.read_history(path, plan, settings)
        count = historical["games_per_source_round"]
        history.check_settings(settings, count)
        require(historical["contract"] == HISTORY_CONTRACT, "Unsupported historical replay contract")
        history.replay_snapshot(path, settings.rounds, historical_path, historical)
        comparison = api.artifacts.read_json(path / "comparison.json")
        protocol, snapshot = receipt(path / "protocol.json"), receipt(final / "snapshot.json")
        check_comparison(comparison, protocol["sha256"], snapshot, settings, fixed)
        if comparison["state"] == "SKIPPED_REFERENCE_IDENTICAL":
            require(metadata["inference_identities"] == fixed["identities"],
                    "Source identical-reference skip has different parameters")
        else:
            require(receipt(api.artifacts.relative_file(path, comparison["match"]) / "manifest.json")
                    == comparison["manifest"], "Source comparison manifest changed")
        reference.checked_ledger(plan)
        require(comparison["reference_declaration"] == receipt(declaration),
                "Source comparison reference changed")
        return SimpleNamespace(
            path=path, plan=plan, settings=settings, final=final, metadata=metadata,
            protocol=protocol, snapshot=snapshot, steps=steps, count=count, fixed=fixed,
            package=package, reference=reference, history=history,
            evidence={"comparison": receipt(path / "comparison.json"),
                      "reference": receipt(declaration), "history": receipt(historical_path)},
        )


def parent_identity(source):
    return {"protocol_sha256": source.protocol["sha256"],
            "round": source.settings.rounds, "snapshot": source.snapshot}


def check_child(api, source, run):
    plan, settings = api.experiment.load(run)
    require(plan["parent"] == parent_identity(source), "Destination has a different parent learner")
    require(plan["settings"] == source.plan["settings"], "Continuation settings must exactly match the source")
    require(plan["policy_initialization"] == plan["value_initialization"] == "PARENT_LEARNER"
            and plan["anchor_updated"] is False and plan["automatic_promotion"] is False,
            "Initialization or deployment contract changed")
    require(all(plan[name] == source.plan[name] for name in
                ("java", "java_receipt", "classpath", "python_environment")),
            "Continuation must inherit the source's frozen runtime")
    require(plan["seeds"]["ledger"] == source.plan["seeds"]["ledger"]
            and int(plan["seeds"]["first"]) > int(source.plan["seeds"]["last"]),
            "Continuation must allocate fresh seeds in the existing ledger")
    return plan, settings


def equal_state(left, right, torch, location="optimizer"):
    if torch.is_tensor(left):
        require(torch.is_tensor(right) and left.dtype == right.dtype and left.shape == right.shape
                and torch.equal(left, right), f"Adam tensor changed: {location}")
        return
    require(type(left) is type(right), f"Adam state type changed: {location}")
    if isinstance(left, dict):
        require(left.keys() == right.keys(), f"Adam state keys changed: {location}")
        for key in left:
            equal_state(left[key], right[key], torch, f"{location}.{key}")
    elif isinstance(left, (list, tuple)):
        require(len(left) == len(right), f"Adam state length changed: {location}")
        for index, (a, b) in enumerate(zip(left, right)):
            equal_state(a, b, torch, f"{location}[{index}]")
    else:
        require(left == right, f"Adam state changed: {location}")


def check_continuity(api, source, run, plan):
    import torch

    initial, metadata = api.experiment.snapshot_path(run, 0)
    require(metadata["inference_identities"] == source.metadata["inference_identities"]
            and metadata["files"]["policy.pt"] == source.metadata["files"]["policy.pt"],
            "Initial networks differ from the final source learner")
    for name in ("policy.pt", "value.pt", "optimizer.pt"):
        require(receipt(run / "assets/learner" / name) == source.metadata["files"][name],
                f"Copied parent checkpoint changed: {name}")
    report = api.artifacts.read_json(initial / "training.json", metadata["files"]["training.json"])
    require(report["optimizer_carried_forward"] is True and report["training_performed"] is False
            and report["weights_changed"] is False and report["parent"] == plan["parent"],
            "Expected the carried-Adam initialization")
    optimizer_pin = source.metadata["files"]["optimizer.pt"]
    parent = torch.load(io.BytesIO(api.artifacts.read_bytes(source.final / "optimizer.pt", optimizer_pin)),
                        map_location="cpu", weights_only=True)
    child = torch.load(io.BytesIO(api.artifacts.read_bytes(
        initial / "optimizer.pt", metadata["files"]["optimizer.pt"])), map_location="cpu", weights_only=True)
    require(parent["steps"] == source.steps and parent["round"] == source.settings.rounds
            and parent["protocol_sha256"] == source.protocol["sha256"]
            and parent["model_identities"] == source.metadata["inference_identities"],
            "Source optimizer does not belong to its final learner")
    expected = {
        **parent, "protocol_sha256": receipt(run / "protocol.json")["sha256"], "round": 0,
        "parent_optimizer": optimizer_pin, "parent": plan["parent"],
    }
    equal_state(expected, child, torch)
    return initial, metadata


def check_history(saved, source):
    rounds, count = source.settings.rounds, source.count
    require(saved["source"] == {
        "directory": str(source.path), "protocol": source.protocol, "final_snapshot": source.snapshot,
    } and saved["games_per_source_round"] == count and saved["contract"] == HISTORY_CONTRACT
            and saved["reference_package"] == source.fixed["package"],
            "Historical source, reference, or replay budget differs")
    rows = saved["games"]
    seeds = [row["origin"]["seed"] for row in rows]
    require(len(seeds) == len(set(seeds)) == rounds * count
            and Counter(row["origin"]["source_round"] for row in rows)
            == Counter({number: count for number in range(1, rounds + 1)}),
            "Historical TRAIN strata differ")
    require(all(row["origin"]["split"] == row["request"]["split"] == "TRAIN"
                and row["request"]["protocol_sha256"] == source.protocol["sha256"] for row in rows),
            "Historical pool includes games outside the immediate parent's fresh TRAIN")
    schedule = saved["schedule"]
    require([row["round"] for row in schedule] == list(range(1, rounds + 1))
            and all(len(row["seeds"]) == len(set(row["seeds"])) == 2 * count for row in schedule)
            and Counter(seed for row in schedule for seed in row["seeds"])
            == Counter({seed: 2 for seed in seeds}), "Historical two-use schedule differs")
    return hashlib.sha256(("\n".join(seeds) + "\n").encode("ascii")).hexdigest()


def preparation(api, source, run, plan, settings):
    initial, initial_meta = check_continuity(api, source, run, plan)
    reference, history = helper(run, "reference"), helper(run, "history")
    reference_path, fixed, _, _ = reference.read_reference(run, plan, settings)
    replay_path, replay, _ = history.read_history(run, plan, settings)
    reference.checked_ledger(plan)
    require(fixed["package"] == source.fixed["package"], "Inherited fixed reference differs")
    pool_hash = check_history(replay, source)
    return {
        "schema": "jreferee-continuation-preparation-v1",
        "run": str(run), "source": str(source.path), "source_protocol": source.protocol,
        "source_snapshot": source.snapshot, "source_evidence": source.evidence,
        "protocol": receipt(run / "protocol.json"), "initial_snapshot": receipt(initial / "snapshot.json"),
        "initial_inference_identities": initial_meta["inference_identities"],
        "settings": plan["settings"], "seeds": plan["seeds"],
        "optimizer_steps": source.steps, "adam_state_exactly_carried": True,
        "fixed_reference": source.fixed, "reference_declaration": receipt(reference_path),
        "historical_declaration": receipt(replay_path), "historical_contract": HISTORY_CONTRACT,
        "games_per_source_round": source.count, "historical_pool_games": settings.rounds * source.count,
        "historical_games_per_round": 2 * source.count, "historical_pool_seed_sha256": pool_hash,
        "historical_schedule": replay["schedule"],
        "fresh_train_games": settings.rounds * settings.train_games,
        "fresh_validation_games": settings.rounds * settings.validation_games,
        "comparison_games_if_parameters_differ": settings.rotations * 14,
        "preparation_training_performed": False, "preparation_games_played": 0,
        "incumbent_updated": False, "promotion_performed": False,
    }, history, replay_path, replay


def publish_report(api, path, report):
    if path.exists():
        require(api.artifacts.read_json(path) == report, f"Existing report differs; preserve it: {path}")
    else:
        api.artifacts.write_json(path, report)


def feedback(api, source, run, plan, settings, history, replay_path, replay):
    steps = dict(source.steps)
    identities = source.metadata["inference_identities"]
    rounds = []
    for number in range(1, settings.rounds + 1):
        path, meta = history.replay_snapshot(run, number, replay_path, replay)
        report = api.artifacts.read_json(path / "training.json", meta["files"]["training.json"])
        historical = report["historical_replay"]
        require(report["before"] == identities and report["settings"] == plan["settings"]
                and historical["historical_games"] == 2 * source.count,
                f"Round {number} lineage or budget differs")
        for role in ("policy", "value"):
            increment, consumed = report["round_optimizer_steps"][role], report["consumed_training_examples"][role]
            require(increment > 0 and report["optimizer_steps"][role] == steps[role] + increment,
                    f"Round {number} reset or skipped {role} Adam steps")
            require(consumed == historical["recent_training_examples"][role]
                    + historical["historical_training_examples"][role]
                    and consumed <= settings.max_train_generation_ratio * report["new_training_examples"][role],
                    f"Round {number} changed the {role} replay budget")
        steps, identities = report["optimizer_steps"], report["after"]
        rounds.append({
            "round": number, "training_report": str(path / "training.json"),
            **{name: report[name] for name in (
                "optimizer_resumed", "optimizer_steps", "round_optimizer_steps",
                "new_training_examples", "consumed_training_examples", "train_generation_ratio",
                "initial_validation", "validation", "historical_replay",
            )},
        })
    final, _ = api.experiment.snapshot_path(run, settings.rounds)
    comparison = api.artifacts.read_json(run / "comparison.json")
    check_comparison(comparison, receipt(run / "protocol.json")["sha256"],
                     receipt(final / "snapshot.json"), settings, source.fixed)
    if comparison["state"] == "SKIPPED_REFERENCE_IDENTICAL":
        require(identities == source.fixed["identities"], "Identical-reference result has changed parameters")
    status = api.experiment.status(run, plan)
    require(status["learning_complete"] is True
            and api.artifacts.read_json(run / "status.json") == status, "Final campaign status differs")
    return {
        "schema": "jreferee-continuation-feedback-v1", "preparation": receipt(run / PREPARATION),
        "status": status, "comparison": comparison, "rounds": rounds,
        "initial_optimizer_steps": source.steps, "final_optimizer_steps": steps,
        "incumbent_updated": False, "promotion_performed": False,
    }


def paths(root, source_name, run_name):
    root = root.resolve(strict=True)
    source, run = (Path(os.path.abspath(root / name)) for name in (source_name, run_name))
    require(source != run and source not in run.parents and run not in source.parents,
            "Keep source and destination campaigns in separate, nonoverlapping directories")
    for path in (source, run):
        require(path.resolve() == path, f"Campaign path must not be linked: {path}")
    require(source.is_dir() and run.parent.is_dir(), "Source and destination parent directories must exist")
    require(not run.exists() or run.is_dir(), "Destination exists and is not a directory")
    if run.exists():
        require(all((run / name).is_file() for name in ("protocol.json", "identity.json", ".run.lock")),
                "Initialization is incomplete. Preserve it and return the error; never delete or reinitialize it")
    return source, run


def execute(command, root, source_name, run_name, workers=None, remote_config=None):
    require(workers is None or (type(workers) is int and 1 <= workers <= 12),
            "Execution workers must be between 1 and 12")
    source_path, run = paths(root, source_name, run_name)
    require(command == "prepare" or (run / PREPARATION).is_file(),
            "Run Prepare with this launcher first; retain the original launcher for an existing campaign")
    remote_path = run / REMOTE_CONTINUATION
    remote_saved = read_pinned(remote_path) if remote_path.exists() else None
    remote_mode = remote_config is not None or remote_saved is not None
    require(not remote_mode or (workers is None and not (run / WORKER_EXECUTION).exists()),
            "--workers applies to local continuation; remote comparison uses the inherited settings.workers")
    require(remote_mode or not (run / "remote-execution.json").exists(),
            "Use the original remote launcher for this campaign")
    previous = read_pinned(run / PREPARATION) if (run / PREPARATION).exists() else None
    if previous is not None:
        require(("remote_continuation" in previous) == remote_mode,
                "Cannot switch a prepared campaign between local and remote collection")
    runtime_run = source_path if command == "prepare" else run
    api = bootstrap(source_path, runtime_run)
    configuration = None
    if remote_mode:
        candidate = root / remote_config if remote_config is not None else run / "remote-continuation/workers.json"
        configuration = remote_configuration(runtime_run, candidate, remote_saved)
    require(all((source_path / name).is_file() for name in
                ("historical-replay/complete.json", "fixed-reference/complete.json", "comparison.json")),
            "Continuation requires a completed historical-replay source with its fixed-reference comparison, "
            "as learning_campaign.ps1 does. A basic remote campaign is not eligible")
    source = inspect_source(api, source_path)
    if previous is not None:
        require(previous["source"] == str(source.path) and previous["source_protocol"] == source.protocol
                and previous["source_snapshot"] == source.snapshot
                and previous["source_evidence"] == source.evidence
                and previous["fixed_reference"] == source.fixed,
                "Prepared campaign's source or reference changed")
    if command == "prepare":
        if not run.exists():
            api.experiment.continue_learning(source.path, run)
        plan, settings = check_child(api, source, run)
        with api.artifacts.locked(run / ".run.lock"):
            if not (run / PREPARATION).exists():
                require(not any((run / "rounds").iterdir()) and not (run / "comparison.json").exists()
                        and all(path.name == "0000" for path in (run / "snapshots").iterdir())
                        and not any(run.glob("round*-preparation.json")),
                        "Keep this existing campaign's original launcher; no new preparation was written")
            api.experiment.initial_snapshot(run, plan, settings)
            execution = None if remote_mode else worker_execution(api, run, plan, workers, create=True)
            remote = remote_execution(api, run, configuration, create=True) if remote_mode else None
        check_continuity(api, source, run, plan)
        source.reference.prepare(run, source.package, source.fixed["package"]["sha256"])
        source.history.prepare(run, source.path, source.count)
        report, _, _, _ = preparation(api, source, run, plan, settings)
        report = continuation_report(report, execution, remote)
        publish_report(api, run / PREPARATION, report)
        print(f"Prepared {run.name}. Return {run / PREPARATION} for review.")
        print("No self-play or fitting started. Campaign seeds are reserved in the existing ledger.")
        if execution is not None:
            print(f"Execution workers: {execution['effective_workers']}; "
                  f"inherited protocol workers: {execution['protocol_workers']}.")
        if remote_mode:
            print("Remote collection prepared. Start workers, then Run with the preserved driver; "
                  "fitting and fixed-reference comparison remain on the coordinator.")
        return
    plan, settings = check_child(api, source, run)
    execution = None if remote_mode else worker_execution(api, run, plan, workers)
    remote = remote_execution(api, run, configuration) if remote_mode else None
    report, history, replay_path, replay = preparation(api, source, run, plan, settings)
    report = continuation_report(report, execution, remote)
    require(api.artifacts.read_json(run / PREPARATION) == report,
            "Preparation report differs; preserve the campaign and return the error")
    with execution_pool(api, execution), remote_collection(api, history, run, configuration):
        history.run_learning(run)
    result = feedback(api, source, run, plan, settings, history, replay_path, replay)
    if remote_mode:
        require(remote_execution(api, run, configuration) == remote, "Remote continuation changed during learning")
    else:
        require(worker_execution(api, run, plan, workers) == execution, "Worker execution changed during learning")
    result = continuation_report(result, execution, remote)
    publish_report(api, run / FEEDBACK, result)
    print(f"Completed {run.name}: {result['comparison']['evidence']}. Deployment is unchanged.")
    print(f"Return {run / FEEDBACK}; retain all campaign artifacts and logs.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("prepare", "run"))
    parser.add_argument("--from-run", type=Path, required=True)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--workers", type=int, choices=range(1, 13),
                        help="Execution workers for a new campaign; Run defaults to its prepared limit")
    parser.add_argument("--remote-config", type=Path,
                        help="Select remote collection during Prepare; Run inherits the prepared configuration")
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parent.parent,
                        help="Project root (default: parent of the script's directory)")
    args = parser.parse_args()
    execute(args.command, args.repo_root, args.from_run, args.run,
            workers=args.workers, remote_config=args.remote_config)


if __name__ == "__main__":
    main()
