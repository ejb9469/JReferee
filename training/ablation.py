"""Frozen two-by-two policy/value diagnostics using native paired matches."""

import math
from pathlib import Path
import sys
import uuid

from neural.self_play_cache import SEED_POWERS, integer, require
from .artifacts import (
    freeze, freeze_classpath, locked, read_json, receipt, relative_file, reserve_seeds, write_json,
)
from .evaluation import preserve, rotation_interval
from .experiment import attempt, completed, java_command, publish, python_environment, snapshot_path
from .runtime import jdk, parallel, process
from .settings import SCHEMA as LEARNING_SCHEMA, Settings, ending_specification


SCHEMA = "jreferee-policy-value-ablation-v1"
ARMS = {
    "INITIAL": ("initial", "initial"),
    "POLICY_ONLY": ("trained", "initial"),
    "VALUE_ONLY": ("initial", "trained"),
    "JOINT": ("trained", "trained"),
}
MATCHES = {
    "initial-value": ("INITIAL", "POLICY_ONLY"),
    "trained-value": ("VALUE_ONLY", "JOINT"),
}
CONTRASTS = {
    "joint": (-1, 0, 0, 1),
    "policy_only": (-1, 1, 0, 0),
    "value_only": (-1, 0, 1, 0),
    "policy_with_trained_value": (0, 0, -1, 1),
    "value_with_trained_policy": (0, -1, 0, 1),
    "policy_main_effect": (-0.5, 0.5, -0.5, 0.5),
    "value_main_effect": (-0.5, -0.5, 0.5, 0.5),
    "interaction": (1, -1, -1, 1),
}


def effects(scores, powers_per_rotation):
    result = {}
    for name, weights in CONTRASTS.items():
        pairs = [math.fsum(weight * scores[arm][index] for arm, weight in zip(ARMS, weights))
                 for index in range(len(scores["INITIAL"]))]
        rotations = [math.fsum(pairs[start:start + powers_per_rotation]) / powers_per_rotation
                     for start in range(0, len(pairs), powers_per_rotation)]
        result[name] = {"rotation_deltas": rotations,
                        **rotation_interval(rotations, maximum=2 if name == "interaction" else 1)}
    return result


def summarize(reports, rotations, first_seed):
    require(set(reports) == set(MATCHES), "Missing a fixed-value match")
    scores, endings = {}, {}
    semantics = set()
    for name, arms in MATCHES.items():
        report = reports[name]
        require(report["complete"] is True and report["evaluation_only"] is True
                and report["comparison"] == "LEARNER_SNAPSHOTS"
                and report["rotations"] == rotations and report["games"] == rotations * 14
                and len(report["comparisons"]) == rotations * 7, "Incomplete native ablation match")
        semantics.add(report["score_semantics"])
        for arm, side in zip(arms, ("REFERENCE", "CANDIDATE")):
            scores[arm] = []
            endings[arm] = report["endings"][side]
        for index, row in enumerate(report["comparisons"]):
            require(row["pair"] == index and row["rotation"] == index // 7
                    and row["power"] == SEED_POWERS[index % 7]
                    and row["game_seed"] == str(first_seed + index),
                    "Ablation matches do not share the same focal powers and seeds")
            for arm, field in zip(arms, ("reference_sos", "candidate_sos")):
                value = row[field]
                require(type(value) in (int, float) and math.isfinite(value) and 0 <= value <= 1,
                        "Invalid ablation SoS score")
                scores[arm].append(value)
    require(len(semantics) == 1, "Ablation score contracts differ")
    return {
        "score_semantics": semantics.pop(),
        "arms": {arm: {"policy": policy.upper(), "value": value.upper(),
                       "mean_sos": math.fsum(scores[arm]) / len(scores[arm]), "endings": endings[arm]}
                 for arm, (policy, value) in ARMS.items()},
        "effects": effects(scores, 7),
        "by_power": {
            power: {
                "mean_sos": {arm: math.fsum(scores[arm][index::7]) / rotations for arm in ARMS},
                "effects": effects({arm: scores[arm][index::7] for arm in ARMS}, 1),
            } for index, power in enumerate(SEED_POWERS)
        },
        "uncertainty_unit": "COMPLETE_SEVEN_POWER_ROTATION",
        "intervals": "EXPLORATORY_UNADJUSTED_FOR_MULTIPLE_CONTRASTS_AND_POWERS",
        "contrast_weights": {name: dict(zip(ARMS, weights)) for name, weights in CONTRASTS.items()},
    }


def initialize(source, output, workers, rotations):
    require(source.is_dir(), "Missing source campaign")
    (output / "source").mkdir()
    with locked(source / ".run.lock"):
        process([sys.executable, "-B", source / "runtime/training", "status", "--run", source],
                output / "source/status.json", output, "SOURCE READBACK")
        source_status = read_json(output / "source/status.json")
        source_plan = read_json(source / "protocol.json")
        settings = Settings(**source_plan["settings"])
        source_pin = receipt(source / "protocol.json")
        require(source_plan["schema"] == LEARNING_SCHEMA and source_status["learning_complete"] is True
                and source_status["completed_rounds"] == settings.rounds
                and source_status["protocol_sha256"] == source_pin["sha256"],
                "Ablation requires a completed, verified learning campaign")
        snapshots = {"initial": snapshot_path(source, 0),
                     "trained": snapshot_path(source, settings.rounds)}
        pins = [{"file": "source/status.json", **receipt(output / "source/status.json")}]

        def copy(path, name, expected=None):
            target = output / name
            target.parent.mkdir(parents=True, exist_ok=True)
            pin = freeze(path, target)
            require(expected is None or pin == expected, f"Source changed while freezing: {path}")
            pins.append({"file": name, **pin})

        copy(source / "protocol.json", "source/protocol.json", source_pin)
        for role, (directory, metadata) in snapshots.items():
            copy(directory / "snapshot.json", f"source/{role}-snapshot.json")
            for kind in ("policy", "value"):
                name = f"{kind}-java/model.bin"
                copy(directory / name, f"assets/{role}/{kind}.bin", metadata["files"][name])
        source_inputs = {pin["file"]: {key: pin[key] for key in ("bytes", "sha256")}
                         for pin in source_plan["inputs"]}
        for original, target in (
            ("assets/anchor.bin", "assets/anchor.bin"),
            ("assets/incumbent/policy-java/model.bin", "assets/opponents/policy.bin"),
            ("assets/incumbent/value.bin", "assets/opponents/value.bin"),
        ):
            copy(source / original, target, source_inputs[original])
        root = Path(__file__).resolve().parent.parent
        for package in ("training", "neural"):
            for path in sorted((root / package).glob("*.py")):
                if not path.name.startswith("test_"):
                    copy(path, f"runtime/{package}/{path.name}")
        entries = []
        for pin in source_plan["classpath"]:
            path = relative_file(source, pin["file"])
            require(receipt(path) == {key: pin[key] for key in ("bytes", "sha256")},
                    "Source Java classpath changed")
            entries.append(path)
        jars = freeze_classpath(entries, output / "runtime")
        for original, pin in zip(source_plan["classpath"], jars):
            require(all(pin[key] == original[key] for key in ("bytes", "sha256")),
                    "Source Java classpath changed while freezing")
            pin["file"] = Path(pin["file"]).relative_to(output).as_posix()
            pins.append(dict(pin))
        ledger = Path(source_plan["seeds"]["ledger"])
        require(ledger.is_file(), "Preserve the source campaign's existing seed ledger")
        run_id = str(uuid.uuid4())
        seeds = reserve_seeds(ledger, run_id, rotations * 7)
        plan = {
            "schema": SCHEMA, "run_id": run_id, "run": str(output), "source_run": str(source),
            "source_protocol": source_pin,
            "design": "TWO_BY_TWO_POLICY_VALUE_WITH_SIX_FROZEN_OPPONENTS",
            "workers": workers, "rotations": rotations, "seeds": seeds,
            "game_ender": settings.game_ender, "candidates": settings.candidates,
            "iterations": settings.evaluation_iterations, "development": settings.development,
            "java": source_plan["java"], "java_receipt": source_plan["java_receipt"],
            "python_environment": python_environment(), "classpath": jars, "inputs": pins,
            "training_performed": False, "promotion_performed": False,
            "evaluation_archives_used_for_training": False,
        }
        write_json(output / "protocol.json", plan)
        write_json(output / "identity.json", {"schema": SCHEMA, "run_id": run_id,
                                             "protocol": receipt(output / "protocol.json")})
    print(f"[ABLATE] Frozen {rotations * 28} games; {workers} workers; "
          f"seeds {seeds['first']}..{seeds['last']}. No training or promotion.", flush=True)


def load(output):
    identity = read_json(output / "identity.json")
    plan = read_json(output / "protocol.json", identity["protocol"])
    require(identity["schema"] == plan["schema"] == SCHEMA and identity["run_id"] == plan["run_id"]
            and plan["run"] == str(output)
            and plan["design"] == "TWO_BY_TWO_POLICY_VALUE_WITH_SIX_FROZEN_OPPONENTS"
            and all(plan[key] is False for key in (
                "training_performed", "promotion_performed", "evaluation_archives_used_for_training")),
            "Incompatible ablation protocol")
    integer(plan["workers"], 1, 8, "workers")
    integer(plan["rotations"], 2, 32, "rotations")
    root = Path(__file__).resolve().parent.parent
    for pin in plan["inputs"]:
        expected = {key: pin[key] for key in ("bytes", "sha256")}
        require(receipt(relative_file(output, pin["file"])) == expected,
                "Frozen ablation input changed: " + pin["file"])
        if pin["file"].startswith("runtime/") and pin["file"].endswith(".py"):
            require(receipt(root / Path(pin["file"]).relative_to("runtime")) == expected,
                    f"Runner source differs; use the frozen package: {output / 'runtime/training'}")
    require(receipt(plan["java"]) == plan["java_receipt"], "Java executable changed")
    jdk(Path(plan["java"]).parent.parent)
    require(plan["python_environment"] == python_environment(), "Python or numerical-library environment changed")
    source = read_json(output / "source/protocol.json", plan["source_protocol"])
    settings = Settings(**source["settings"])
    require(plan["game_ender"] == settings.game_ender and plan["candidates"] == settings.candidates
            and plan["iterations"] == settings.evaluation_iterations
            and plan["development"] == settings.development, "Ablation changed the source playing contract")
    seeds = plan["seeds"]
    require(seeds["ledger"] == source["seeds"]["ledger"] and seeds["count"] == plan["rotations"] * 7
            and int(seeds["first"]) > int(source["seeds"]["last"])
            and int(seeds["last"]) == int(seeds["first"]) + seeds["count"] - 1,
            "Ablation seed reservation differs")
    return plan, settings


def arguments(output, plan, settings, name, match):
    value = output / "assets" / name.removesuffix("-value") / "value.bin"
    return [
        output / "assets/opponents/value.bin", value, output / "assets/anchor.bin",
        output / "assets/opponents/policy.bin", output / "assets/trained/policy.bin",
        settings.ending_argument, plan["candidates"], plan["iterations"], plan["seeds"]["first"],
        plan["rotations"], match, value, output / "assets/initial/policy.bin",
    ]


def check_match(output, plan, settings, name, match):
    native = read_json(match / "plan.json")
    require(("game_ender" in native) != ("last_year" in native), "Ambiguous native ending contract")
    ending = native["game_ender"] if "game_ender" in native else ending_specification(native["last_year"])
    require(native["comparison"] == "LEARNER_SNAPSHOTS" and native["evaluation_only"] is True
            and native["first_pair_seed"] == plan["seeds"]["first"] and native["rotations"] == plan["rotations"]
            and ending == settings.game_ender, "Native ablation schedule differs")
    roles = [("opponent", "opponents", "opponents")]
    roles.extend((side, *ARMS[arm]) for side, arm in zip(("reference", "candidate"), MATCHES[name]))
    for side, policy, value in roles:
        seat = native[side + "_seat"]
        require(seat["candidate_limit"] == plan["candidates"] and seat["iterations"] == plan["iterations"]
                and seat["movement_models"]["anchor"] == receipt(output / "assets/anchor.bin")["sha256"]
                and seat["movement_models"]["gru"] == receipt(output / f"assets/{policy}/policy.bin")["sha256"]
                and seat["value_model"]["model_sha256"] == receipt(output / f"assets/{value}/value.bin")["sha256"],
                "Native ablation models or budgets differ")
    require(native["reference_seat"]["value_model"] == native["candidate_seat"]["value_model"]
            and native["reference_seat"]["evaluator"] == native["candidate_seat"]["evaluator"]
            == "BOOTSTRAP_NEXT_MOVEMENT_UNIFORM_AUXILIARY", "Ablation must hold the value model and evaluator fixed")


def execute(output, plan, settings):
    java = java_command(output, plan)
    saved = read_json(output / "result.json") if (output / "result.json").exists() else None
    matches = {}
    for name in MATCHES:
        container = output / "matches" / name
        marker = completed(container)
        if marker is None:
            require(saved is None, "Published ablation has no prepared match")
            work = attempt(container)
            match = work / name
            process(java + ["_app.LearningMatchApp", "--prepare-comparison",
                            *arguments(output, plan, settings, name, match)],
                    work / "prepare.log", output, f"ABLATE PLAN {name}")
            check_match(output, plan, settings, name, match)
            publish(container, match / "plan.json")
        else:
            match = marker.parent
            check_match(output, plan, settings, name, match)
        matches[name] = (match, receipt(match / "plan.json")["sha256"])

    def block(index, stop):
        names = list(MATCHES)
        if index % 2:
            names.reverse()
        for name in names:
            match, plan_hash = matches[name]
            worker = match / "workers" / f"pair-{index:05d}"
            marker = completed(worker)
            fresh = marker is None
            if fresh:
                preserve([worker, *(match / "archives" / f"pair-{index:05d}-{side}"
                                   for side in ("reference", "candidate"))],
                         match / "abandoned" / f"pair-{index:05d}-{uuid.uuid4().hex}", "ABLATE")
                worker.mkdir()
                process(java + ["_app.LearningMatchApp", "--pair-comparison", index, plan_hash,
                                *arguments(output, plan, settings, name, match)],
                        worker / "process.log", output,
                        f"ABLATE {name} {index + 1}/{plan['rotations'] * 7}", stop)
                marker = worker / "pair.json"
            require(marker == worker / "pair.json", "Unexpected ablation pair marker")
            report = read_json(marker)
            require(report["complete"] is True and report["pair"] == index
                    and report["plan_sha256"] == plan_hash and len(report["games"]) == 2,
                    "Incomplete native ablation pair")
            if fresh:
                publish(worker, marker)
        return index

    if saved is None:
        parallel(list(range(plan["rotations"] * 7)), plan["workers"], block, phase="ABLATE", unit="matched seeds")
    reports, receipts = {}, {}
    for name, (match, _) in matches.items():
        if saved is not None:
            require((match / "manifest.json").is_file(), "Published ablation has no completed match")
        if not (match / "manifest.json").exists():
            preserve([match / "games.jsonl", match / "manifest.pending"],
                     match / "abandoned" / f"finish-{uuid.uuid4().hex}", "ABLATE")
        work = attempt(output / "readback" / name)
        process(java + ["_app.LearningMatchApp", "--finish", match],
                work / "process.log", output, f"ABLATE READBACK {name}")
        reports[name] = read_json(match / "manifest.json")
        receipts[name] = {
            "directory": match.relative_to(output).as_posix(),
            "manifest": receipt(match / "manifest.json"),
            "reference_arm": MATCHES[name][0], "candidate_arm": MATCHES[name][1],
            "fixed_value": name.removesuffix("-value").upper(),
        }
    load(output)
    result = {
        "schema": SCHEMA, "protocol_sha256": receipt(output / "protocol.json")["sha256"],
        "state": "COMPLETED", "source_run": plan["source_run"], "source_protocol": plan["source_protocol"],
        "rotations": plan["rotations"], "matched_seeds": plan["rotations"] * 7,
        "games": plan["rotations"] * 28, "workers": plan["workers"], "game_ender": plan["game_ender"],
        "evidence": "DEVELOPMENT_ONLY" if plan["development"] else "EXPLORATORY_DIAGNOSTIC",
        **summarize(reports, plan["rotations"], int(plan["seeds"]["first"])), "matches": receipts,
        "training_performed": False, "incumbent_updated": False, "promotion_performed": False,
        "evaluation_archives_used_for_training": False,
    }
    if saved is None:
        write_json(output / "result.json", result)
    else:
        require(saved == result, "Published ablation statistics or receipts changed")
    print(f"[ABLATE] {result['evidence']}; report: {output / 'result.json'}", flush=True)
    return result


def ablate(source, output, *, workers=8, rotations=32):
    source, output = Path(source).absolute(), Path(output).absolute()
    integer(workers, 1, 8, "workers")
    integer(rotations, 2, 32, "rotations")
    require(source != output and source not in output.parents and output not in source.parents,
            "Use a separate diagnostic directory outside the source campaign")
    relative_file(source, "protocol.json")
    relative_file(output, "protocol.json")
    fresh = not output.exists()
    if fresh:
        require(output.parent.is_dir(), "Output parent must exist")
        output.mkdir()
    else:
        require((output / "protocol.json").is_file(),
                "Preserve the incomplete initialization and choose a new diagnostic directory")
    with locked(output / ".run.lock"):
        if fresh:
            initialize(source, output, workers, rotations)
        plan, settings = load(output)
        require(plan["source_run"] == str(source) and plan["workers"] == workers and plan["rotations"] == rotations,
                "Ablation arguments differ from its frozen protocol")
        return execute(output, plan, settings)