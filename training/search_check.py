"""Compare a frozen learner's raw policy with its target-generating search."""

import argparse
import json
import math
import os
from pathlib import Path
import sys
import uuid

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from neural.self_play_cache import SEED_POWERS, integer, require
from training.artifacts import (
    freeze, freeze_classpath, locked, read_json, receipt, relative_file, reserve_seeds, write_json,
)
from training.evaluation import rotation_interval
from training.experiment import attempt, completed, java_command, publish, python_environment, snapshot_path
from training.runtime import jdk, parallel, process
from training.settings import SCHEMA as LEARNING_SCHEMA, Settings


SCHEMA = "jreferee-training-search-check-v1"
APP = "_app.LearningSearchCheckApp"
ARMS = ("RAW_POLICY", "TRAINING_SEARCH")
ASSETS = {
    "anchor": "assets/anchor.bin", "policy": "assets/learner/policy.bin",
    "value": "assets/learner/value.bin", "opponent_policy": "assets/opponents/policy.bin",
    "opponent_value": "assets/opponents/value.bin",
}


def initialize(source, output, workers, rotations):
    (output / "source").mkdir()
    pins = []

    def copy(path, name, expected=None):
        target = output / name
        target.parent.mkdir(parents=True, exist_ok=True)
        pin = freeze(path, target)
        require(expected is None or pin == expected, f"Source changed while freezing: {path}")
        pins.append({"file": name, **pin})

    with locked(source / ".run.lock"):
        process([sys.executable, "-B", source / "runtime/training", "status", "--run", source],
                output / "source/status.json", output, "SOURCE READBACK")
        status = read_json(output / "source/status.json")
        source_plan = read_json(source / "protocol.json")
        settings = Settings(**source_plan["settings"])
        source_pin = receipt(source / "protocol.json")
        require(source_plan["schema"] == LEARNING_SCHEMA and status["learning_complete"] is True
                and status["completed_rounds"] == settings.rounds
                and status["protocol_sha256"] == source_pin["sha256"],
                "Search check requires a completed, verified learning campaign")
        snapshot, metadata = snapshot_path(source, settings.rounds)
        pins.append({"file": "source/status.json", **receipt(output / "source/status.json")})
        copy(source / "protocol.json", "source/protocol.json", source_pin)
        copy(snapshot / "snapshot.json", "source/snapshot.json")
        for kind in ("policy", "value"):
            name = f"{kind}-java/model.bin"
            copy(snapshot / name, ASSETS[kind], metadata["files"][name])
        source_inputs = {pin["file"]: {key: pin[key] for key in ("bytes", "sha256")}
                         for pin in source_plan["inputs"]}
        for original, role in (
            ("assets/anchor.bin", "anchor"),
            ("assets/incumbent/policy-java/model.bin", "opponent_policy"),
            ("assets/incumbent/value.bin", "opponent_value"),
        ):
            copy(source / original, ASSETS[role], source_inputs[original])
        root = Path(__file__).resolve().parent.parent
        for package in ("training", "neural"):
            for path in sorted((root / package).glob("*.py")):
                if not path.name.startswith("test_"):
                    copy(path, f"runtime/{package}/{path.name}")
        java_source = "src/_app/LearningSearchCheckApp.java"
        copy(root / java_source, "runtime/" + java_source)
        java, compiler = jdk(Path(source_plan["java"]).parent.parent)
        require(java == source_plan["java"] and receipt(java) == source_plan["java_receipt"],
                "Source Java executable changed")
        entries = []
        for pin in source_plan["classpath"]:
            path = relative_file(source, pin["file"])
            require(receipt(path) == {key: pin[key] for key in ("bytes", "sha256")},
                    "Source Java classpath changed")
            entries.append(path)
        (output / "runtime/base").mkdir()
        base = freeze_classpath(entries, output / "runtime/base")
        require(all(all(left[key] == right[key] for key in ("bytes", "sha256"))
                    for left, right in zip(source_plan["classpath"], base)),
                "Source classpath changed while copying")
        classes, empty = output / "build/classes", output / "build/empty-sourcepath"
        classes.mkdir(parents=True)
        empty.mkdir()
        process([compiler, "--release", "25", "-encoding", "UTF-8", "-classpath",
                 os.pathsep.join(pin["file"] for pin in base), "-sourcepath", empty, "-implicit:none",
                 "-d", classes, output / "runtime" / java_source],
                output / "build/compile.log", output, "SEARCH CHECK BUILD")
        jars = freeze_classpath([classes], output / "runtime") + base
        for pin in jars:
            pin["file"] = Path(pin["file"]).relative_to(output).as_posix()
            pins.append(dict(pin))
        ledger = Path(source_plan["seeds"]["ledger"])
        require(ledger.is_file(), "Preserve the source campaign's seed ledger")
        run_id = str(uuid.uuid4())
        seeds = reserve_seeds(ledger, run_id, rotations * 7)
        plan = {
            "schema": SCHEMA, "run_id": run_id, "run": str(output), "source_run": str(source),
            "source_protocol": source_pin, "snapshot_round": settings.rounds,
            "design": "RAW_LEARNER_POLICY_VS_ITS_TRAINING_SEARCH",
            "workers": workers, "rotations": rotations, "seeds": seeds,
            "game_ender": settings.game_ender, "development": settings.development,
            "search": {name: getattr(settings, name) for name in
                       ("candidates", "iterations", "value_samples", "auxiliary_candidates", "profile")},
            "exploration": 0, "collection_exploration": settings.exploration,
            "opponent_iterations": settings.evaluation_iterations,
            "java": java, "java_receipt": receipt(java), "compiler_receipt": receipt(compiler),
            "python_environment": python_environment(), "classpath": jars, "inputs": pins,
            "training_performed": False, "promotion_performed": False,
            "evaluation_archives_used_for_training": False,
        }
        write_json(output / "protocol.json", plan)
        write_json(output / "identity.json", {"schema": SCHEMA, "run_id": run_id,
                                             "protocol": receipt(output / "protocol.json")})
    print(f"[SEARCH CHECK] Frozen {rotations * 14} games; {workers} workers; "
          f"seeds {seeds['first']}..{seeds['last']}. No training or promotion.", flush=True)


def load(output):
    identity = read_json(output / "identity.json")
    plan = read_json(output / "protocol.json", identity["protocol"])
    require(identity["schema"] == plan["schema"] == SCHEMA and identity["run_id"] == plan["run_id"]
            and plan["run"] == str(output) and plan["design"] == "RAW_LEARNER_POLICY_VS_ITS_TRAINING_SEARCH"
            and all(plan[key] is False for key in (
                "training_performed", "promotion_performed", "evaluation_archives_used_for_training")),
            "Incompatible search-check protocol")
    integer(plan["workers"], 1, 8, "workers")
    integer(plan["rotations"], 2, 32, "rotations")
    root = Path(__file__).resolve().parent.parent
    for pin in plan["inputs"]:
        expected = {key: pin[key] for key in ("bytes", "sha256")}
        require(receipt(relative_file(output, pin["file"])) == expected,
                "Frozen search-check input changed: " + pin["file"])
        if pin["file"].startswith("runtime/") and pin["file"].endswith(".py"):
            require(receipt(root / Path(pin["file"]).relative_to("runtime")) == expected,
                    f"Runner source differs; use {output / 'runtime/training/search_check.py'}")
    require(receipt(plan["java"]) == plan["java_receipt"], "Java executable changed")
    jdk(Path(plan["java"]).parent.parent)
    require(plan["python_environment"] == python_environment(), "Python or numerical-library environment changed")
    source = read_json(output / "source/protocol.json", plan["source_protocol"])
    settings = Settings(**source["settings"])
    require(plan["game_ender"] == settings.game_ender and plan["snapshot_round"] == settings.rounds
            and plan["search"] == {name: getattr(settings, name) for name in
                                   ("candidates", "iterations", "value_samples", "auxiliary_candidates", "profile")}
            and plan["exploration"] == 0 and plan["collection_exploration"] == settings.exploration
            and plan["opponent_iterations"] == settings.evaluation_iterations
            and plan["development"] == settings.development, "Source decision contract differs")
    seeds = plan["seeds"]
    require(seeds["ledger"] == source["seeds"]["ledger"] and seeds["count"] == plan["rotations"] * 7
            and int(seeds["first"]) > int(source["seeds"]["last"])
            and int(seeds["last"]) == int(seeds["first"]) + seeds["count"] - 1,
            "Search-check seed reservation differs")
    return plan


def request(output, plan, index):
    return {
        "schema": "jreferee-search-check-request-v1", "evaluation_only": True,
        "protocol_sha256": receipt(output / "protocol.json")["sha256"],
        "source_protocol_sha256": plan["source_protocol"]["sha256"],
        "pair": index, "power": SEED_POWERS[index % 7], "game_seed": str(int(plan["seeds"]["first"]) + index),
        "game_ender": plan["game_ender"], **plan["search"], "opponent_iterations": plan["opponent_iterations"],
        **{role: {"file": str(output / name), **receipt(output / name)} for role, name in ASSETS.items()},
    }


def check_pair(report, expected, request_path):
    require(report["schema"] == "jreferee-search-check-pair-v1" and report["complete"] is True
            and report["evaluation_only"] is True and report["replay_verified"] is True
            and all(report[key] == expected[key] for key in ("protocol_sha256", "pair", "power", "game_seed"))
            and report["request"] == receipt(request_path)
            and [row["arm"] for row in report["games"]] == list(ARMS), "Native pair differs from its request")
    for row in report["games"]:
        value = row["focal_sos"]
        require(type(value) in (float, int) and math.isfinite(value) and 0 <= value <= 1,
                "Invalid focal SoS")
        require(row["termination"] in ("SOLO", "STOCHASTIC_END", "YEAR_LIMIT")
                and (row["winner"] in SEED_POWERS if row["termination"] == "SOLO" else row["winner"] is None),
                "Inconsistent game ending")
        integer(row["focal_movement_decisions"], 0, 10000, "focal movement decisions")


def summarize(reports, rotations, first_seed):
    require(len(reports) == rotations * 7, "Incomplete matched seed schedule")
    scores = {arm: [] for arm in ARMS}
    endings = {arm: {"games": 0, "focal_solo_wins": 0, "opponent_solo_wins": 0,
                     "stochastic_games": 0, "cutoff_games": 0, "focal_movement_decisions": 0} for arm in ARMS}
    for index, report in enumerate(reports):
        require(report["pair"] == index and report["power"] == SEED_POWERS[index % 7]
                and report["game_seed"] == str(first_seed + index)
                and [row["arm"] for row in report["games"]] == list(ARMS), "Unmatched search-check games")
        for row in report["games"]:
            value, counts = row["focal_sos"], endings[row["arm"]]
            require(type(value) in (float, int) and math.isfinite(value) and 0 <= value <= 1, "Invalid SoS")
            scores[row["arm"]].append(value)
            counts["games"] += 1
            counts["focal_movement_decisions"] += row["focal_movement_decisions"]
            if row["termination"] == "SOLO":
                counts["focal_solo_wins" if row["winner"] == report["power"] else "opponent_solo_wins"] += 1
            elif row["termination"] == "STOCHASTIC_END":
                counts["stochastic_games"] += 1
            else:
                require(row["termination"] == "YEAR_LIMIT", "Unknown ending")
                counts["cutoff_games"] += 1
    deltas = [teacher - raw for raw, teacher in zip(scores["RAW_POLICY"], scores["TRAINING_SEARCH"])]
    rotations_ = [math.fsum(deltas[start:start + 7]) / 7 for start in range(0, len(deltas), 7)]
    effect = {"rotation_deltas": rotations_, **rotation_interval(rotations_)}
    low, high = effect["rotation_t_interval_95"]
    return {
        "arms": {arm: {"mean_sos": math.fsum(values) / len(values), "endings": endings[arm]}
                 for arm, values in scores.items()},
        "search_minus_raw_policy": effect,
        "evidence": "POSITIVE_SEARCH_EFFECT" if low > 0 else "NEGATIVE_SEARCH_EFFECT" if high < 0 else "INCONCLUSIVE",
        "by_power": {
            power: {"mean_sos": {arm: math.fsum(values[index::7]) / rotations for arm, values in scores.items()},
                    "search_minus_raw_policy": {"rotation_deltas": deltas[index::7],
                                               **rotation_interval(deltas[index::7])}}
            for index, power in enumerate(SEED_POWERS)
        },
        "uncertainty_unit": "COMPLETE_SEVEN_POWER_ROTATION",
        "primary_endpoint": "MEAN_FINAL_SOS_TRAINING_SEARCH_MINUS_RAW_POLICY",
        "country_intervals": "EXPLORATORY_UNADJUSTED_FOR_MULTIPLE_POWERS",
    }


def execute(output, plan):
    java = java_command(output, plan)
    saved = read_json(output / "result.json") if (output / "result.json").exists() else None

    def pair(index, stop):
        container = output / "pairs" / f"pair-{index:05d}"
        marker = completed(container)
        expected = request(output, plan, index)
        if marker is None:
            require(saved is None, "Published experiment has an incomplete pair")
            work = attempt(container)
            write_json(work / "request.json", expected)
            directory = work / "match"
            process(java + [APP, work / "request.json", directory], work / "process.log", output,
                    f"SEARCH CHECK {index + 1}/{plan['rotations'] * 7}", stop)
            marker = directory / "result.json"
            report = read_json(marker)
            check_pair(report, expected, work / "request.json")
            publish(container, marker)
        else:
            directory, work = marker.parent, marker.parent.parent
            require(read_json(work / "request.json") == expected, "Saved pair request changed")
            report = read_json(marker)
            check_pair(report, expected, work / "request.json")
            readback = attempt(container / "readback")
            process(java + [APP, "--verify", work / "request.json", directory],
                    readback / "process.log", output, f"SEARCH CHECK REPLAY {index + 1}", stop)
        return report, {"directory": directory.relative_to(output).as_posix(), "result": receipt(marker)}

    rows = parallel(list(range(plan["rotations"] * 7)), plan["workers"], pair, phase="SEARCH CHECK", unit="pairs")
    load(output)
    statistics = summarize([row[0] for row in rows], plan["rotations"], int(plan["seeds"]["first"]))
    if plan["development"]:
        statistics["evidence"] = "DEVELOPMENT_ONLY"
    result = {
        "schema": SCHEMA, "state": "COMPLETED", "protocol_sha256": receipt(output / "protocol.json")["sha256"],
        "source_run": plan["source_run"], "source_protocol": plan["source_protocol"],
        "snapshot_round": plan["snapshot_round"], "workers": plan["workers"], "rotations": plan["rotations"],
        "matched_seeds": plan["rotations"] * 7, "games": plan["rotations"] * 14, "game_ender": plan["game_ender"],
        "search": plan["search"], "exploration": 0, "collection_exploration": plan["collection_exploration"],
        "opponent_iterations": plan["opponent_iterations"],
        "model_receipts": {role: receipt(output / name) for role, name in ASSETS.items()},
        "score_semantics": "FINAL_SOS_UNDER_" + plan["game_ender"]["rule"],
        **statistics, "pairs": [row[1] for row in rows],
        "training_performed": False, "incumbent_updated": False, "promotion_performed": False,
        "evaluation_archives_used_for_training": False,
    }
    if saved is None:
        write_json(output / "result.json", result)
    else:
        require(saved == result, "Published statistics or pair receipts changed")
    print(f"[SEARCH CHECK] {result['evidence']}; report: {output / 'result.json'}", flush=True)
    return result


def search_check(source, output, *, workers=8, rotations=32):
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
        require((output / "identity.json").is_file(),
                "Preserve the incomplete initialization and choose a new output directory")
    with locked(output / ".run.lock"):
        if fresh:
            initialize(source, output, workers, rotations)
        plan = load(output)
        require(plan["source_run"] == str(source) and plan["workers"] == workers and plan["rotations"] == rotations,
                "Arguments differ from the frozen experiment")
        return execute(output, plan)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--from-run", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--rotations", type=int, default=32)
    args = parser.parse_args()
    print(json.dumps(search_check(args.from_run, args.output, workers=args.workers, rotations=args.rotations), indent=2))


if __name__ == "__main__":
    main()