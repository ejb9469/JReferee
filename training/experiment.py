"""Frozen protocols and resumable collection, fitting, and snapshot publication."""

from dataclasses import asdict
import os
from pathlib import Path
import sys
import uuid

from neural.self_play_cache import require
from .artifacts import (
    freeze, freeze_classpath, locked, read_json, receipt, relative_file, reserve_seeds, write_json,
)
from .runtime import build, parallel, process
from .settings import REQUEST_SCHEMA, SCHEMA, Settings, TARGET


def python_environment():
    import numpy
    import torch
    return {"python": sys.version, "executable": receipt(Path(sys.executable).resolve()),
            "numpy": str(numpy.__version__), "torch": str(torch.__version__),
            "torch_cuda": torch.version.cuda, "cudnn": torch.backends.cudnn.version()}


def completed(container):
    marker = Path(container) / "complete.json"
    if not marker.exists():
        return None
    pin = read_json(marker)
    path = relative_file(container, pin["file"])
    require(receipt(path) == pin["receipt"], f"Published stage changed: {path}")
    return path


def publish(container, path):
    write_json(Path(container) / "complete.json",
               {"file": Path(path).relative_to(container).as_posix(), "receipt": receipt(path)})


def attempt(container):
    container = Path(container)
    container.mkdir(parents=True, exist_ok=True)
    require(not container.is_symlink(), "Symlinked stage directory")
    index = 1
    while (container / f"attempt-{index:04d}").exists():
        index += 1
    path = container / f"attempt-{index:04d}"
    path.mkdir()
    return path


def reference_export(checkpoint, anchor, supplied):
    checkpoint_hash, anchor_hash = receipt(checkpoint)["sha256"], receipt(anchor)["sha256"]
    choices = [Path(supplied) / "export.json"] if supplied else sorted(Path(checkpoint).parent.parent.rglob("export.json"))
    matches = []
    for path in choices:
        report = read_json(path)
        if (report.get("schema") in ("jreferee-type-conditioned-gru-java-v1", "jreferee-type-conditioned-gru-java-v2")
                and report.get("complete") is True and report.get("checkpoint_sha256") == checkpoint_hash
                and report.get("anchor_sha256") == anchor_hash):
            for name in ("model.bin", "parity.bin"):
                require(receipt(path.parent / name) == report["files"][name], f"Reference export changed: {path}")
            matches.append(path.parent)
    require(matches, "Supply --reference-export for a completed Java export of the exact incumbent policy")
    require(len({receipt(path / "model.bin")["sha256"] for path in matches}) == 1,
            "Ambiguous reference exports; supply --reference-export explicitly")
    return matches[0]


def initialize(output, settings, java_home, classpath, initial_policy, anchor, value,
               reference=None, ledger=None, first_seed=None, learner=None, adjustment_policy=None):
    import torch
    from .models import import_value
    from neural.self_play_model import load_start

    output = Path(output).absolute()
    require((adjustment_policy is None) == (settings.adjustment_policy_sha256 is None),
            "Supply the frozen adjustment model matching the settings")
    if adjustment_policy is not None:
        require(receipt(adjustment_policy)["sha256"] == settings.adjustment_policy_sha256,
                "Adjustment model differs from its configured identity")
    require(not output.exists() and output.parent.is_dir(), "Use a new run directory under an existing parent")
    require(settings.device != "cuda" or torch.cuda.is_available(), "CUDA was requested but is unavailable")
    reference = reference_export(initial_policy, anchor, reference)
    _, value_spec, _ = import_value(value)
    import json
    load_start(initial_policy, json.loads(value_spec)["board_specification"], receipt(anchor)["sha256"], settings.seed)
    output.mkdir()
    entries = classpath.split(os.pathsep)
    if learner is None:
        java, overlay = build(java_home, classpath, output / "build")
        entries.insert(0, overlay)
    else:
        source, source_plan, _ = learner
        java = source_plan["java"]
        (output / "build").mkdir()
        write_json(output / "build/build.json", {
            "complete": True, "mode": "INHERITED_FROZEN_CLASSES",
            "parent_build": receipt(source / "build/build.json"),
            "parent_protocol": receipt(source / "protocol.json"), "java": receipt(java),
        })
    for directory in ("runtime/training", "runtime/neural", "assets/incumbent/policy-java", "rounds", "snapshots"):
        (output / directory).mkdir(parents=True, exist_ok=True)
    pins = []

    def copy(source, name):
        pins.append({"file": name, **freeze(source, output / name)})

    root = Path(__file__).resolve().parent.parent
    for package in ("training", "neural"):
        for source in sorted((root / package).glob("*.py")):
            if not source.name.startswith("test_"):
                copy(source, f"runtime/{package}/{source.name}")
    copy(initial_policy, "assets/incumbent/policy.pt")
    copy(anchor, "assets/anchor.bin")
    if adjustment_policy is not None:
        copy(adjustment_policy, "assets/adjustment-policy.json")
    copy(value, "assets/incumbent/value.bin")
    for name in ("export.json", "model.bin", "parity.bin"):
        copy(reference / name, "assets/incumbent/policy-java/" + name)
    parent = None
    if learner is not None:
        source, source_plan, source_snapshot = learner
        (output / "assets/learner/policy-java").mkdir(parents=True)
        for name in ("policy.pt", "value.pt", "optimizer.pt", "snapshot.json", "training.json",
                     "policy-java/model.bin", "policy-java/parity.bin", "policy-java/export.json"):
            copy(source_snapshot / name, "assets/learner/" + name)
        copy(source / "protocol.json", "assets/learner/parent-protocol.json")
        parent = {"protocol_sha256": receipt(source / "protocol.json")["sha256"],
                  "round": source_plan["settings"]["rounds"], "snapshot": receipt(source_snapshot / "snapshot.json")}
    jars = freeze_classpath(entries, output / "runtime")
    for pin in jars:
        pin["file"] = Path(pin["file"]).relative_to(output).as_posix()
        pins.append(dict(pin))
    if adjustment_policy is not None:
        process([java, "-Xmx1g", "-cp", os.pathsep.join(str(output / pin["file"]) for pin in jars),
                 "testing.selfcheck.AdjustmentPolicySelfCheck", "--model", output / "assets/adjustment-policy.json"],
                output / "build/adjustment-policy.log", output, "ADJUSTMENT MODEL")
    run_id = str(uuid.uuid4())
    ledger = Path(ledger).absolute() if ledger else output.parent / "learning-seeds.sqlite3"
    seeds = reserve_seeds(ledger, run_id, settings.seed_count, first_seed)
    rounds, evaluation = settings.schedule(int(seeds["first"]))
    plan = {
        "schema": SCHEMA, "run_id": run_id, "settings": asdict(settings), "seeds": seeds,
        "rounds": rounds, "evaluation": evaluation, "java": java, "java_receipt": receipt(java),
        "python_environment": python_environment(),
        "classpath": jars, "inputs": pins, "target_contract": TARGET, "game_ender": settings.game_ender,
        "policy_initialization": "PARENT_LEARNER" if parent else "FROZEN_INCUMBENT",
        "value_initialization": "PARENT_LEARNER" if parent else "FROZEN_INCUMBENT_WEIGHTS",
        "anchor_updated": False, "automatic_promotion": False,
        "validation": "PREASSIGNED_FRESH_GAMES_DIAGNOSTIC_ONLY",
        "value_target": "FRESH_PRODUCT_POPULATION_BACKUP_GAMMA_1",
        "auxiliary_policy": ("UNIFORM_CANDIDATE_SAMPLING" if adjustment_policy is None else {
            "schema": "jreferee-adjustment-policy-v1", "sha256": settings.adjustment_policy_sha256,
            "sampling": "CANONICAL_MASKED_ADJUSTMENTS_V1", "retreats": "UNIFORM_CANDIDATE_SAMPLING"}),
        "selection": "LAST_SCHEDULED_LEARNER_SNAPSHOT",
        "evaluation_mode": "JOINT_POLICY_VALUE_AND_BOOTSTRAP_EVALUATOR_VS_INCUMBENT",
        "historical_payloads_opened": False,
        "parent": parent,
    }
    write_json(output / "protocol.json", plan)
    write_json(output / "identity.json", {"schema": SCHEMA, "run_id": run_id,
                                         "protocol": receipt(output / "protocol.json")})
    with locked(output / ".run.lock"):
        plan, settings = load(output)
        initial_snapshot(output, plan, settings)
        write_json(output / "status.json", status(output, plan))
    print(f"[INIT] Frozen protocol: {output / 'protocol.json'}", flush=True)
    print(f"[INIT] Seeds {seeds['first']}..{seeds['last']}; ledger: {ledger}", flush=True)
    print("[INIT] Incumbent preserved. Collection and fitting have not started.", flush=True)
    return plan


def continue_learning(source, output, settings=None):
    source = Path(source).absolute()
    with locked(source / ".run.lock"):
        plan, previous = load(source)
        settings = previous if settings is None else settings
        require(settings.game_ender == previous.game_ender and settings.seed == previous.seed,
                "Continuation requires the same ending rule and policy split-seed contract")
        require(settings.adjustment_policy_sha256 == previous.adjustment_policy_sha256,
                "Changing adjustment behavior requires an explicit new-runtime migration with fresh replay")
        parent, _ = snapshot_path(source, previous.rounds)
        classpath = os.pathsep.join(str(relative_file(source, pin["file"])) for pin in plan["classpath"])
        return initialize(output, settings, Path(plan["java"]).parent.parent, classpath,
                          source / "assets/incumbent/policy.pt", source / "assets/anchor.bin",
                          source / "assets/incumbent/value.bin", source / "assets/incumbent/policy-java",
                          plan["seeds"]["ledger"], learner=(source, plan, parent),
                          adjustment_policy=source / "assets/adjustment-policy.json"
                          if settings.adjustment_policy_sha256 is not None else None)


def load(run):
    run = Path(run).absolute()
    identity = read_json(run / "identity.json")
    plan = read_json(run / "protocol.json", identity["protocol"])
    require(identity["schema"] == plan["schema"] == SCHEMA and identity["run_id"] == plan["run_id"]
            and plan["target_contract"] == TARGET and plan["automatic_promotion"] is False,
            "Incompatible learning protocol")
    settings = Settings(**plan["settings"])
    if settings.adjustment_policy_sha256 is not None:
        require(plan["auxiliary_policy"] == {
            "schema": "jreferee-adjustment-policy-v1", "sha256": settings.adjustment_policy_sha256,
            "sampling": "CANONICAL_MASKED_ADJUSTMENTS_V1", "retreats": "UNIFORM_CANDIDATE_SAMPLING"},
            "Adjustment continuation contract differs")
        require(receipt(run / "assets/adjustment-policy.json")["sha256"] == settings.adjustment_policy_sha256,
                "Frozen adjustment model changed")
    else:
        require(plan["auxiliary_policy"] == "UNIFORM_CANDIDATE_SAMPLING", "Unknown auxiliary policy")
    require(plan["game_ender"] == settings.game_ender, "Frozen ending rule differs")
    rounds, evaluation = settings.schedule(int(plan["seeds"]["first"]))
    require(plan["rounds"] == rounds and plan["evaluation"] == evaluation
            and plan["seeds"]["count"] == settings.seed_count
            and int(plan["seeds"]["last"]) == int(plan["seeds"]["first"]) + settings.seed_count - 1,
            "Frozen seed schedule differs")
    require(receipt(plan["java"]) == plan["java_receipt"], "Java executable changed")
    require(plan["python_environment"] == python_environment(), "Python or numerical-library environment changed")
    root = Path(__file__).resolve().parent.parent
    for pin in plan["inputs"]:
        expected = {name: pin[name] for name in ("bytes", "sha256")}
        require(receipt(relative_file(run, pin["file"])) == expected, "Frozen input changed: " + pin["file"])
        if pin["file"].endswith(".py"):
            source = root / Path(pin["file"]).relative_to("runtime")
            require(receipt(source) == expected,
                    f"Runner source differs; execute the frozen package: {run / 'runtime/training'}")
    for variable in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
        require(not os.environ.get(variable, "").strip(), f"Unset {variable}; JVM options must be explicit")
    return plan, settings


def java_command(run, plan):
    classpath = os.pathsep.join(str(relative_file(run, pin["file"])) for pin in plan["classpath"])
    return [plan["java"], "-Xmx1g", "-cp", classpath]


def snapshot_path(run, round_number):
    marker = completed(Path(run) / "snapshots" / f"{round_number:04d}")
    require(marker is not None, f"Round {round_number} has no published learner snapshot")
    metadata = read_json(marker)
    require(metadata["schema"] == SCHEMA and metadata["round"] == round_number
            and metadata["java_parity_verified"] is True
            and metadata["incumbent_updated"] is False and metadata["promotion_performed"] is False
            and (round_number == 0 or "optimizer.pt" in metadata["files"])
            and metadata["protocol_sha256"] == receipt(Path(run) / "protocol.json")["sha256"],
            "Snapshot belongs to another round or protocol")
    for name, pin in metadata["files"].items():
        require(receipt(relative_file(marker.parent, name)) == pin, f"Snapshot file changed: {name}")
    return marker.parent, metadata


def parity(run, plan, directory):
    command = java_command(run, plan)
    process(command + ["testing.selfcheck.GruPolicySelfCheck", directory / "policy-java",
                       Path(run) / "assets/anchor.bin"],
            directory / "policy-parity.log", run, "POLICY PARITY")
    process(command + ["testing.selfcheck.NeuralValueParitySelfCheck", directory / "value-java"],
            directory / "value-parity.log", run, "VALUE PARITY")


def seal_snapshot(run, round_number, directory, identities_):
    names = ["policy.pt", "value.pt", "training.json", "policy-parity.log", "value-parity.log"]
    if (directory / "optimizer.pt").is_file():
        names.append("optimizer.pt")
    for role in ("policy-java", "value-java"):
        names.extend(f"{role}/{name}" for name in ("export.json", "model.bin", "parity.bin"))
    write_json(directory / "snapshot.json", {
        "schema": SCHEMA, "round": round_number, "protocol_sha256": receipt(Path(run) / "protocol.json")["sha256"],
        "inference_identities": identities_, "java_parity_verified": True,
        "files": {name: receipt(directory / name) for name in names},
        "incumbent_updated": False, "promotion_performed": False,
    })
    publish(Path(run) / "snapshots" / f"{round_number:04d}", directory / "snapshot.json")


def initial_snapshot(run, plan, settings):
    from neural.self_play_model import load_start
    from .models import identities, import_value, load_value, save_value, export_value, value_cases
    from neural.self_play_model import snapshot
    import io
    import json
    import torch

    run = Path(run)
    container = run / "snapshots/0000"
    if completed(container):
        return snapshot_path(run, 0)
    directory = attempt(container)
    producer = run / "assets" / ("learner" if plan["parent"] else "incumbent")
    policy_path = producer / "policy.pt"
    if plan["parent"]:
        value, value_payload, _ = load_value(
            producer / "value.pt", plan["parent"]["protocol_sha256"], settings.game_ender)
        require(value_payload["epoch"] == plan["parent"]["round"], "Continuation value is outside its final round")
        spec_text, source = value_payload["specification"], value_payload["initial_value"]
    else:
        value, spec_text, source = import_value(producer / "value.bin")
    specification = json.loads(spec_text)
    policy, _, _ = load_start(policy_path, specification["board_specification"],
                              receipt(run / "assets/anchor.bin")["sha256"], settings.seed)
    freeze(policy_path, directory / "policy.pt")
    (directory / "policy-java").mkdir()
    for name in ("export.json", "model.bin", "parity.bin"):
        freeze(producer / "policy-java" / name, directory / "policy-java" / name)
    protocol = receipt(run / "protocol.json")["sha256"]
    identity = identities(policy, value, settings.game_ender)
    if plan["parent"]:
        state = torch.load(io.BytesIO(snapshot(producer / "optimizer.pt")), map_location="cpu", weights_only=True)
        require(state["schema"] == "jreferee-policy-value-optimizer-v1"
                and state["protocol_sha256"] == plan["parent"]["protocol_sha256"]
                and state["round"] == plan["parent"]["round"] and state["model_identities"] == identity,
                "Continuation optimizer does not belong to its learner")
        state.update({"protocol_sha256": protocol, "round": 0,
                      "parent_optimizer": receipt(producer / "optimizer.pt"), "parent": plan["parent"]})
        with (directory / "optimizer.pt").open("xb") as stream:
            torch.save(state, stream)
    save_value(directory / "value.pt", value, spec_text, source, protocol, settings.game_ender, 0, [], None)
    write_json(directory / "training.json", {
        "schema": "jreferee-bootstrap-initialization-v1", "complete": True,
        "initial_value": source, "weights_changed": False, "training_performed": False,
        "target_contract": TARGET, "protocol_sha256": protocol, "game_ender": settings.game_ender,
        "parent": plan["parent"], "optimizer_carried_forward": plan["parent"] is not None,
    })
    cases, count = value_cases(specification=specification)
    export_value(directory / "value.pt", directory / "training.json", directory / "value-java",
                 cases, count, protocol, settings.game_ender)
    parity(run, plan, directory)
    process(java_command(run, plan) + ["testing.selfcheck.BootstrapLearningSelfCheck"],
            directory / "bootstrap-selfcheck.log", run, "BOOTSTRAP CONTRACT")
    process(java_command(run, plan) + ["testing.selfcheck.GameEnderSelfCheck"],
            directory / "ending-selfcheck.log", run, "ENDING CONTRACT")
    seal_snapshot(run, 0, directory, identity)
    return snapshot_path(run, 0)


def request_for(run, plan, settings, round_number, game, parent):
    def pin(path):
        return {"file": str(path), **receipt(path)}

    request = {
        "schema": REQUEST_SCHEMA, "seed": game["seed"], "split": game["split"], "round": round_number,
        "protocol_sha256": receipt(Path(run) / "protocol.json")["sha256"], "game_ender": settings.game_ender,
        "candidates": settings.candidates, "iterations": settings.iterations,
        "value_samples": settings.value_samples, "auxiliary_candidates": settings.auxiliary_candidates,
        "exploration": settings.exploration, "profile": settings.profile,
        "anchor": pin(Path(run) / "assets/anchor.bin"), "policy": pin(parent / "policy-java/model.bin"),
        "value": pin(parent / "value-java/model.bin"),
    }
    if settings.adjustment_policy_sha256 is not None:
        from .settings import ADJUSTMENT_REQUEST_SCHEMA
        request["schema"] = ADJUSTMENT_REQUEST_SCHEMA
        request["adjustment_policy"] = pin(Path(run) / "assets/adjustment-policy.json")
        require(request["adjustment_policy"]["sha256"] == settings.adjustment_policy_sha256,
                "Adjustment producer changed")
    return request


def round_directory(run, round_number):
    directory = Path(run) / "rounds" / f"{round_number:04d}"
    directory.mkdir(exist_ok=True)
    return directory


def collect(run, plan, settings, round_number):
    from .data import GameTargets

    parent, parent_meta = snapshot_path(run, round_number - 1)
    directory = round_directory(run, round_number)
    jobs = plan["rounds"][round_number - 1]["games"]

    def job(game, stop):
        container = directory / "games" / game["seed"]
        expected = request_for(run, plan, settings, round_number, game, parent)
        marker = completed(container)
        if marker is not None:
            targets = GameTargets(marker.parent, expected)
        else:
            work = attempt(container)
            write_json(work / "request.json", expected)
            process(java_command(run, plan) + ["_app.LearningGameApp", work / "request.json", work / "cache"],
                    work / "process.log", run, f"ROUND {round_number} {game['split']} {game['seed']}", stop)
            targets = GameTargets(work / "cache", expected)
            publish(container, work / "cache/manifest.json")
        return {"seed": game["seed"], "split": game["split"],
                "file": (targets.path / "manifest.json").relative_to(run).as_posix(), "receipt": targets.pin}

    print(f"[COLLECT] Round {round_number}; {settings.train_games} TRAIN and "
          f"{settings.validation_games} preassigned VALIDATION games", flush=True)
    games = parallel(jobs, settings.workers, job)
    report = {
        "schema": SCHEMA, "complete": True, "round": round_number,
        "protocol_sha256": receipt(Path(run) / "protocol.json")["sha256"],
        "parent_snapshot": receipt(parent / "snapshot.json"), "producer": parent_meta["inference_identities"],
        "games": games, "historical_payloads_opened": False, "evaluation_games_opened": False,
    }
    path = directory / "collection.json"
    if path.exists():
        require(read_json(path) == report, "Published collection differs from its assigned games")
    else:
        write_json(path, report)
    return report


def read_collection(run, plan, settings, round_number):
    from .data import GameTargets

    directory = Path(run) / "rounds" / f"{round_number:04d}"
    report = read_json(directory / "collection.json")
    parent, _ = snapshot_path(run, round_number - 1)
    expected_games = plan["rounds"][round_number - 1]["games"]
    require(report["schema"] == SCHEMA and report["complete"] is True and report["round"] == round_number
            and report["historical_payloads_opened"] is False and report["evaluation_games_opened"] is False
            and report["protocol_sha256"] == receipt(Path(run) / "protocol.json")["sha256"]
            and report["parent_snapshot"] == receipt(parent / "snapshot.json")
            and [{"seed": row["seed"], "split": row["split"]} for row in report["games"]] == expected_games,
            "Collection has changed its schedule or producer")
    targets = []
    for game, pin in zip(expected_games, report["games"]):
        path = relative_file(run, pin["file"])
        require(receipt(path) == pin["receipt"], "Published learning game changed")
        targets.append(GameTargets(path.parent, request_for(run, plan, settings, round_number, game, parent)))
    return targets


def fit_round(run, plan, settings, round_number):
    from .data import ReplayData
    from .learner import fit
    from .models import export_policy, export_value, value_cases

    container = Path(run) / "snapshots" / f"{round_number:04d}"
    if completed(container):
        return snapshot_path(run, round_number)
    games = []
    for number in range(max(1, round_number - settings.replay_rounds + 1), round_number + 1):
        games.extend(read_collection(run, plan, settings, number))
    data = ReplayData(games, round_number, settings, receipt(Path(run) / "assets/anchor.bin")["sha256"])
    parent, _ = snapshot_path(run, round_number - 1)
    work = attempt(container)
    output = work / "model"
    protocol = receipt(Path(run) / "protocol.json")["sha256"]
    report = fit(data, parent, output, settings, protocol, round_number)
    export_policy(output / "policy.pt", output / "training.json", output / "policy-java", data)
    cases, count = value_cases(data)
    export_value(output / "value.pt", output / "training.json", output / "value-java",
                 cases, count, protocol, settings.game_ender)
    parity(run, plan, output)
    data.verify()
    load(run)
    seal_snapshot(run, round_number, output, report["after"])
    return snapshot_path(run, round_number)


def status(run, plan=None):
    run = Path(run).absolute()
    plan = read_json(run / "protocol.json") if plan is None else plan
    total = plan["settings"]["rounds"]
    snapshots = []
    for number in range(total + 1):
        if completed(run / "snapshots" / f"{number:04d}"):
            path, metadata = snapshot_path(run, number)
            snapshots.append({"round": number, "directory": str(path),
                              "inference_identities": metadata["inference_identities"]})
    trained = max((row["round"] for row in snapshots), default=0)
    require([row["round"] for row in snapshots] == list(range(len(snapshots))),
            "Published learner snapshots have a gap")
    rounds = []
    for assigned in plan["rounds"]:
        counts = {"TRAIN": 0, "VALIDATION": 0}
        directory = run / "rounds" / f"{assigned['round']:04d}"
        for game in assigned["games"]:
            if completed(directory / "games" / game["seed"]):
                counts[game["split"]] += 1
        rounds.append({"round": assigned["round"], "completed_games": counts,
                       "planned_games": len(assigned["games"]), "snapshot_published": assigned["round"] <= trained})
    evaluation = run / "evaluation.json"
    evaluation_state = read_json(evaluation)["state"] if evaluation.is_file() else None
    comparison = run / "comparison.json"
    comparison_state = read_json(comparison)["state"] if comparison.is_file() else None
    return {
        "schema": SCHEMA, "run": str(run), "protocol_sha256": receipt(run / "protocol.json")["sha256"],
        "state": ("EVALUATED" if evaluation_state == "COMPLETED" else "EVALUATION_SKIPPED")
        if evaluation_state else ("COMPARED" if comparison_state == "COMPLETED" else "COMPARISON_SKIPPED")
        if comparison_state else "READY_FOR_EVALUATION" if trained == total else "LEARNING",
        "completed_rounds": trained, "planned_rounds": total, "learning_complete": trained == total,
        "evaluation_complete": evaluation_state == "COMPLETED", "evaluation_state": evaluation_state,
        "comparison_complete": comparison_state == "COMPLETED", "comparison_state": comparison_state,
        "snapshots": snapshots, "rounds": rounds,
        "seeds": plan["seeds"], "incumbent_updated": False, "promotion_performed": False,
    }


def execute(run, stage="run"):
    run = Path(run).absolute()
    require(run.is_dir(), "Learning run does not exist")
    with locked(run / ".run.lock"):
        try:
            plan, settings = load(run)
            initial_snapshot(run, plan, settings)
            for number in range(1, settings.rounds + 1):
                if completed(run / "snapshots" / f"{number:04d}"):
                    snapshot_path(run, number)
                    continue
                if stage != "fit":
                    collect(run, plan, settings, number)
                if stage == "collect":
                    break
                fit_round(run, plan, settings, number)
                write_json(run / "status.json", status(run, plan), replace=True)
                if stage == "fit":
                    break
            load(run)
            result = status(run, plan)
            write_json(run / "status.json", result, replace=True)
            print(f"[LEARNING] {result['state']}; report: {run / 'status.json'}", flush=True)
            return result
        except Exception as error:
            write_json(run / "failure.json", {"complete": False, "stage": stage,
                       "error_type": type(error).__name__, "error": str(error)}, replace=True)
            raise