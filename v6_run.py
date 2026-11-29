"""Freeze and run v6 collection/fitting; hand paired matches to the native Java coordinator."""

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import sys
import threading
import zipfile

from neural.reanalysis_cache import check_admission
from neural.self_play_cache import integer, open_policy_cache, parse, require


SCHEMA = "jreferee-v6-experiment-v1"
SELF_PLAY_GAMES = 64
ROTATIONS = 8
BUDGETS = ((4, 8), (8, 16))
LAST_YEAR = 1930
TRAINING = {
    "epochs": 3, "batch_size": 8, "candidate_batch_size": 32, "max_options": 16384,
    "learning_rate": 0.0001, "weight_decay": 0.0001, "gradient_clip": 1.0,
    "threads": 4, "seed": 7, "device": "cuda", "fill_uninitialized_memory": False,
}


def receipt(path):
    path = Path(path)
    require(path.is_file() and not path.is_symlink(), f"Missing regular file: {path}")
    digest, size = hashlib.sha256(), 0
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
            size += len(block)
    return {"bytes": size, "sha256": digest.hexdigest()}


def read_json(path):
    path = Path(path)
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 16 * 1024 * 1024,
            f"Invalid JSON input: {path}")
    with path.open("rb") as stream:
        raw = stream.read(16 * 1024 * 1024 + 1)
    require(len(raw) <= 16 * 1024 * 1024, "JSON input grew beyond its size bound")
    result = parse(raw)
    require(type(result) is dict, f"Expected JSON object: {path}")
    return result


def write_json(path, value):
    with Path(path).open("x", encoding="utf-8", newline="\n") as stream:
        json.dump(value, stream, ensure_ascii=True, allow_nan=False, indent=2)
        stream.write("\n")


def freeze(source, target):
    expected = receipt(source)
    with Path(source).open("rb") as input_stream, Path(target).open("xb") as output_stream:
        shutil.copyfileobj(input_stream, output_stream)
    require(receipt(target) == expected and receipt(source) == expected, f"Input changed while freezing: {source}")
    return expected


def freeze_classpath(entries, directory):
    result = []
    for index, source in enumerate(entries):
        source = Path(source).absolute()
        target = directory / f"classpath-{index:03d}.jar"
        require(not source.is_symlink(), "Symlinked classpath entry")
        if source.is_dir():
            files = sorted(source.rglob("*"))
            require(not any(path.is_symlink() for path in files), "Symlinked classpath member")
            before = {path.relative_to(source).as_posix(): receipt(path) for path in files if path.is_file()}
            with zipfile.ZipFile(target, "x", compression=zipfile.ZIP_DEFLATED) as jar:
                for path in files:
                    if path.is_file():
                        raw = path.read_bytes()
                        member = zipfile.ZipInfo(path.relative_to(source).as_posix())
                        member.compress_type = zipfile.ZIP_DEFLATED
                        jar.writestr(member, raw)
                        require(receipt(path)["sha256"] == hashlib.sha256(raw).hexdigest(),
                                "Classpath changed during freezing")
            after = {path.relative_to(source).as_posix(): receipt(path)
                     for path in sorted(source.rglob("*")) if path.is_file()}
            require(before == after, "Classpath changed during freezing")
        else:
            require(source.suffix.lower() == ".jar", "Classpath files must be JARs")
            freeze(source, target)
        with zipfile.ZipFile(target) as jar:
            if "META-INF/MANIFEST.MF" in jar.namelist():
                require(b"class-path:" not in jar.read("META-INF/MANIFEST.MF").lower(),
                        "Implicit JAR Class-Path is prohibited")
        result.append({"file": str(target), **receipt(target)})
    require(result, "Empty Java classpath")
    return result


def seed_plan(first, web_games):
    integer(first, 0, (1 << 63) - 1, "first reserved seed")
    integer(web_games, 1, 100_000, "webDiplomacy game count")
    cursor = first
    result = {}
    for name, count in (("self_play", SELF_PLAY_GAMES), ("webdiplomacy", web_games),
                        ("match_0", ROTATIONS * 7), ("match_1", ROTATIONS * 7)):
        end = cursor + count - 1
        require(end < 1 << 63, "Reserved seed range overflows a Java long")
        result[name] = {"first": str(cursor), "last": str(end), "count": count}
        cursor = end + 1
    return result


def reference_export(initial, anchor, explicit=None):
    policy_hash, anchor_hash = receipt(initial)["sha256"], receipt(anchor)["sha256"]
    choices = [Path(explicit) / "export.json"] if explicit else sorted(Path(initial).parent.parent.rglob("export.json"))
    matches = []
    for path in choices:
        report = read_json(path)
        if (report.get("schema") == "jreferee-type-conditioned-gru-java-v1"
                and report.get("complete") is True and report.get("checkpoint_sha256") == policy_hash
                and report.get("anchor_sha256") == anchor_hash and report.get("self_play_split_seed") == "7"):
            for name in ("model.bin", "parity.bin"):
                require(receipt(path.parent / name) == report["files"][name], "Reference export receipt differs")
            matches.append(path.parent)
    require(matches, "No completed Java export matches the supplied v5 checkpoint, anchor and split seed")
    require(len({receipt(path / "model.bin")["sha256"] for path in matches}) == 1,
            "Ambiguous v5 Java exports; supply --reference-export")
    return matches[0]


def checked_inputs(run, plan):
    require(plan.get("schema") == SCHEMA, "Unsupported v6 protocol")
    require(read_json(run / "protocol.json") == plan, "Frozen protocol changed")
    require(plan["training"] == TRAINING and plan["budgets"] == [list(budget) for budget in BUDGETS]
            and plan["rotations"] == ROTATIONS and plan["last_year"] == LAST_YEAR,
            "The frozen v6 protocol differs from this runner")
    require(receipt(plan["java"]) == plan["java_receipt"], "Java executable changed")
    for pin in plan["inputs"]:
        path = run / pin["file"]
        require(receipt(path) == {"bytes": pin["bytes"], "sha256": pin["sha256"]},
                f"Frozen input changed: {path}")
    return os.pathsep.join(item["file"] for item in plan["classpath"])


def plan_run(args):
    for variable in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
        require(not os.environ.get(variable, "").strip(), f"Unset {variable}; Java options must be explicit")
    import torch
    require(torch.cuda.is_available(), "CUDA is unavailable; use the repository's .venv-cuda interpreter")
    require(os.environ.get("TORCH_ALLOW_TF32_CUBLAS_OVERRIDE") != "1", "TF32 override is prohibited")
    admission_path = args.admission.absolute()
    admission = read_json(admission_path)
    games = check_admission(admission)
    require(admission.get("last_year") == LAST_YEAR and admission.get("positions_per_game") == 4,
            "The admitted position selection differs from v6")
    seeds = seed_plan(args.first_seed, len(games))
    require(len(games) <= 8128, "This run exceeds the supported 1024-cache cohort; prepare a bounded protocol")
    reference = reference_export(args.initial_policy, args.anchor, args.reference_export)
    java = shutil.which(args.java)
    require(java is not None, "Java executable is missing")
    java = str(Path(java).resolve())
    if args.value != "baseline":
        receipt(args.value)
    require(receipt(admission_path.parent / "fingerprints.json")["sha256"]
            == admission["semantic_index_sha256"], "Semantic index receipt differs")
    run = args.output.absolute()
    require(run.parent.is_dir(), "Run output parent must exist")
    run.mkdir()
    for name in ("runtime", "assets", "inputs", "logs", "collection", "requests", "matches"):
        (run / name).mkdir()
    (run / "runtime/neural").mkdir()
    (run / "assets/reference").mkdir()
    (run / "inputs/games").mkdir()
    inputs = []

    def copy(source, relative):
        pin = freeze(source, run / relative)
        inputs.append({"file": relative, **pin})

    root = Path(__file__).resolve().parent
    for path in sorted((root / "neural").glob("*.py")):
        copy(path, "runtime/neural/" + path.name)
    copy(__file__, "runtime/v6_run.py")
    copy(args.initial_policy, "assets/initial-policy.pt")
    copy(args.anchor, "assets/anchor.bin")
    if args.value != "baseline":
        copy(args.value, "assets/value.bin")
    for name in ("export.json", "model.bin", "parity.bin"):
        copy(reference / name, "assets/reference/" + name)
    copy(admission_path, "inputs/admission.json")
    copy(admission_path.parent / "fingerprints.json", "inputs/fingerprints.json")
    for game in games.values():
        source = admission_path.parent / game["fixture"]["file"]
        require(receipt(source) == {key: game["fixture"][key] for key in ("bytes", "sha256")},
                "Admitted fixture changed")
        copy(source, "inputs/" + game["fixture"]["file"])
    classpath = freeze_classpath(args.classpath.split(os.pathsep), run / "runtime")
    inputs.extend({"file": Path(row["file"]).relative_to(run).as_posix(),
                   "bytes": row["bytes"], "sha256": row["sha256"]} for row in classpath)
    plan = {
        "schema": SCHEMA, "purpose": "MEASURE_V6_VS_FROZEN_V5_PLAYING_STRENGTH",
        "java": str(Path(java).resolve()), "java_receipt": receipt(java),
        "python": sys.executable, "classpath": classpath, "inputs": inputs,
        "workers": args.workers, "heap_mib": 1024, "last_year": LAST_YEAR,
        "self_play_games": SELF_PLAY_GAMES, "webdiplomacy_games": sorted(games),
        "seeds": seeds, "collection_budget": list(BUDGETS[0]),
        "budgets": [list(budget) for budget in BUDGETS], "rotations": ROTATIONS,
        "training": TRAINING, "value": "baseline" if args.value == "baseline" else "assets/value.bin",
        "anchor_updated": False, "value_updated": False, "automatic_promotion": False,
        "historical_validation_or_test_targets": False,
        "source_split_rule": "ORIGINAL_SOURCE_GAME_TRAIN_ONLY",
        "validation_selection": "FRESH_SELF_PLAY_VALIDATION_ONLY",
        "target_weighting": "MEAN_OVER_ROOT_DECISIONS; UP_TO_FOUR_SOURCE_POSITIONS_PER_GAME",
        "primary_metric": "PAIRED_FOCAL_SOS_DELTA",
        "uncertainty_unit": "COMPLETE_SEVEN_POWER_ROTATION",
        "evaluation_extension": "NONE",
    }
    write_json(run / "protocol.json", plan)
    print(f"[V6] Frozen protocol: {run / 'protocol.json'}", flush=True)
    print(f"[V6] Reserved seeds: {args.first_seed}..{seeds['match_1']['last']}", flush=True)
    print("[V6] Inputs frozen. Collection has not started.", flush=True)


def direct_process(command, log, cwd, stop=None):
    """Use only for leaf processes; the match coordinator is launched natively."""
    with Path(log).open("xb") as stream:
        process = subprocess.Popen([str(item) for item in command], cwd=cwd, stdout=stream,
                                   stderr=subprocess.STDOUT)
        try:
            while True:
                try:
                    code = process.wait(timeout=0.25)
                    break
                except subprocess.TimeoutExpired:
                    require(stop is None or not stop.is_set(), "Collection cancelled")
            if code != 0:
                raise RuntimeError(f"Command exited {code}; diagnostic log: {log}")
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def execute(run):
    run = Path(run).absolute()
    plan = read_json(run / "protocol.json")
    classpath = checked_inputs(run, plan)
    java = [plan["java"], "-Xmx1g", "-cp", classpath]
    runtime = run / "runtime"
    anchor, reference = run / "assets/anchor.bin", run / "assets/reference/model.bin"
    value = "baseline" if plan["value"] == "baseline" else str(run / plan["value"])
    direct_process(java + ["testing.selfcheck.GruPolicySelfCheck", reference.parent, anchor],
                   run / "logs/reference-parity.log", runtime)
    jobs, cache_paths = [], []
    for offset in range(0, SELF_PLAY_GAMES, 8):
        name = f"selfplay-{offset // 8:04d}"
        output = run / "collection" / name
        command = java + ["_app.SelfPlayBatchApp", value, anchor, reference, LAST_YEAR, *BUDGETS[0],
                          int(plan["seeds"]["self_play"]["first"]) + offset, 8, 7, output]
        jobs.append((name, command))
        cache_paths.append(output / "cache")
    keys = plan["webdiplomacy_games"]
    for offset in range(0, len(keys), 8):
        name = f"webdip-{offset // 8:04d}"
        requests = run / "requests" / (name + ".jsonl")
        with requests.open("x", encoding="utf-8", newline="\n") as stream:
            for ordinal, key in enumerate(keys[offset:offset + 8], offset):
                stream.write(json.dumps({"game_key": key, "seed": str(
                    int(plan["seeds"]["webdiplomacy"]["first"]) + ordinal)}) + "\n")
        output = run / "collection" / name
        jobs.append((name, java + ["_app.WebDiplomacyReanalysisApp", run / "inputs/admission.json",
                                  requests, value, anchor, reference, LAST_YEAR, *BUDGETS[0], output]))
        cache_paths.append(output)
    stop = threading.Event()
    pool = ThreadPoolExecutor(max_workers=plan["workers"])
    futures = {pool.submit(direct_process, command, run / "logs" / (name + ".log"), runtime, stop): name
               for name, command in jobs}
    try:
        for ordinal, future in enumerate(as_completed(futures), 1):
            future.result()
            print(f"[V6] Collection {ordinal}/{len(jobs)}: {futures[future]}", flush=True)
    finally:
        stop.set()
        pool.shutdown(wait=True, cancel_futures=True)
    checked_inputs(run, plan)
    caches = [open_policy_cache(path) for path in cache_paths]
    reference_report = read_json(reference.parent / "export.json")
    reference_hash = receipt(reference)["sha256"]
    expected_value = None if value == "baseline" else receipt(value)["sha256"]
    source_keys = set()
    for cache in caches:
        for game in cache.games:
            if game.get("source") == "WEBDIPLOMACY":
                source_keys.add(game["game_key"])
            for seat in game["configuration"]["seats"].values():
                models = seat["movement_models"]
                require(models.get("checkpoint") == reference_report["checkpoint_sha256"]
                        and models.get("gru") == reference_hash,
                        "A collection producer differs from frozen v5")
                require((None if seat["value_model"] is None else seat["value_model"]["model"])
                        == expected_value, "A collection value model changed")
    require(source_keys == set(keys), "Collection omitted an admitted webDiplomacy game")
    from neural.self_play_data import PolicyData
    from neural import self_play_train, self_play_export
    from neural.progress import Progress
    data = PolicyData(caches, receipt(anchor)["sha256"])
    data.preflight(TRAINING["max_options"], training=True)
    write_json(run / "collection.json", {
        "schema": SCHEMA, "complete": True, "caches": [str(path) for path in cache_paths],
        "receipts": data.receipts(), "webdiplomacy_games": len(source_keys),
        "policy_roots": {split: len(rows) for split, rows in data.records.items()},
    })
    print("[V6] Fitting the policy on CUDA; human anchor and value weights stay frozen.", flush=True)
    self_play_train.fit(data, run / "assets/initial-policy.pt", run / "model",
                        self_play_train.Settings(**TRAINING), Progress(True))
    exported = self_play_export.export(run / "model/policy.pt", run / "model/training.json",
                                      cache_paths, anchor, run / "java")
    direct_process(java + ["testing.selfcheck.GruPolicySelfCheck", run / "java", anchor],
                   run / "logs/candidate-parity.log", runtime)
    checked_inputs(run, plan)
    matches = []
    for index, (candidates, iterations) in enumerate(BUDGETS):
        config = run / "matches" / f"budget-{index}.properties"
        output = run / "matches" / f"budget-{index}"
        properties = {
            "java": plan["java"], "heap_mib": plan["heap_mib"], "classpath.count": len(plan["classpath"]),
            "value.file": value, "anchor.file": anchor, "anchor.sha256": receipt(anchor)["sha256"],
            "reference.file": reference, "reference.sha256": receipt(reference)["sha256"],
            "candidate.file": run / "java/model.bin",
            "candidate.sha256": exported["files"]["model.bin"]["sha256"],
            "last_year": LAST_YEAR, "candidates": candidates, "iterations": iterations,
            "first_pair_seed": plan["seeds"][f"match_{index}"]["first"],
            "rotations": ROTATIONS, "parallelism": plan["workers"], "output": output,
        }
        if value != "baseline":
            properties["value.sha256"] = receipt(value)["sha256"]
        for ordinal, pin in enumerate(plan["classpath"]):
            properties[f"classpath.{ordinal}.file"] = pin["file"]
            properties[f"classpath.{ordinal}.sha256"] = pin["sha256"]
        with config.open("x", encoding="utf-8", newline="\n") as stream:
            for key, value_text in properties.items():
                text = str(value_text).replace("\\", "/")
                require("\n" not in text and "\r" not in text, "Newline in a Java property")
                stream.write(key + "=" + text + "\n")
        matches.append({"configuration": str(config), "output": str(output), **receipt(config)})
    write_json(run / "execution.json", {
        "schema": SCHEMA, "state": "READY_FOR_NATIVE_PAIRED_MATCHES", "complete": False,
        "protocol_sha256": receipt(run / "protocol.json")["sha256"],
        "java": plan["java"], "classpath": classpath, "matches": matches,
        "candidate_model": receipt(run / "java/model.bin"),
        "candidate_checkpoint": receipt(run / "model/policy.pt"),
        "candidate_export": receipt(run / "java/export.json"),
        "training_report": receipt(run / "model/training.json"),
        "java_parity_verified": True, "promotion_performed": False,
    })
    print(f"[V6] Native paired-match handoff: {run / 'execution.json'}", flush=True)


def match_summary(overall):
    values = overall["rotation_deltas"]
    require(type(values) is list and len(values) == ROTATIONS
            and all(type(value) in (float, int) and math.isfinite(value) for value in values),
            "Missing complete power-rotation results")
    mean = math.fsum(values) / ROTATIONS
    se = math.sqrt(math.fsum((value - mean) ** 2 for value in values) / (ROTATIONS - 1) / ROTATIONS)
    require(math.isclose(mean, overall["mean_delta"], rel_tol=1e-10, abs_tol=1e-12)
            and math.isclose(se, overall["standard_error"], rel_tol=1e-10, abs_tol=1e-12),
            "Rotation-level statistics differ")
    margin = 2.364624251 * se
    return {"mean_delta": mean, "standard_error": se,
            "rotation_t_interval_95": [mean - margin, mean + margin]}


def summarize(run):
    run = Path(run).absolute()
    plan, execution = read_json(run / "protocol.json"), read_json(run / "execution.json")
    classpath = checked_inputs(run, plan)
    require(execution["protocol_sha256"] == receipt(run / "protocol.json")["sha256"]
            and execution["candidate_model"] == receipt(run / "java/model.bin")
            and execution["candidate_checkpoint"] == receipt(run / "model/policy.pt")
            and execution["candidate_export"] == receipt(run / "java/export.json")
            and execution["training_report"] == receipt(run / "model/training.json")
            and execution["java_parity_verified"] is True and len(execution["matches"]) == 2,
            "The fitted candidate or protocol changed")
    results = []
    for index, match in enumerate(execution["matches"]):
        require(receipt(match["configuration"]) == {key: match[key] for key in ("bytes", "sha256")},
                "Match configuration changed")
        path = Path(match["output"])
        match_plan = read_json(path / "plan.json")
        require(match_plan["evaluation_only"] is True and match_plan["rotations"] == ROTATIONS
                and match_plan["last_year"] == LAST_YEAR and match_plan["first_pair_seed"]
                == plan["seeds"][f"match_{index}"]["first"], "Match schedule differs from the frozen protocol")
        for role, model_path in (("reference", run / "assets/reference/model.bin"),
                                 ("candidate", run / "java/model.bin")):
            seat = match_plan[role + "_seat"]
            require(seat["candidate_limit"] == BUDGETS[index][0] and seat["iterations"] == BUDGETS[index][1]
                    and seat["movement_models"]["gru"] == receipt(model_path)["sha256"]
                    and seat["movement_models"]["anchor"] == receipt(run / "assets/anchor.bin")["sha256"],
                    "Match policy or search budget differs")
            expected_value = None if plan["value"] == "baseline" else receipt(run / plan["value"])["sha256"]
            require((None if seat["value_model"] is None else seat["value_model"]["model_sha256"])
                    == expected_value, "Match value model differs")
        direct_process([plan["java"], "-Xmx1g", "-cp", classpath, "_app.PolicyMatchApp", "--verify", path],
                       run / "logs" / f"match-{index}-readback.log", run / "runtime")
        report = read_json(path / "manifest.json")
        require(report["complete"] is True and report["evaluation_only"] is True
                and report["pairs"] == ROTATIONS * 7 and report["games"] == ROTATIONS * 14,
                "Incomplete paired experiment")
        results.append({"candidates": BUDGETS[index][0], "iterations": BUDGETS[index][1],
                        **match_summary(report["overall"]), "manifest": receipt(path / "manifest.json")})
    summary = {
        "schema": SCHEMA, "complete": True, "budgets": results,
        "evidence": ("POSITIVE_AT_BOTH_FIXED_BUDGETS" if all(
            result["rotation_t_interval_95"][0] > 0 for result in results) else "INCONCLUSIVE_OR_NEGATIVE"),
        "webdiplomacy_games": len(plan["webdiplomacy_games"]), "self_play_games": SELF_PLAY_GAMES,
        "anchor_updated": False, "value_updated": False, "promotion_performed": False,
        "protocol": receipt(run / "protocol.json"),
    }
    write_json(run / "summary.json", summary)
    print(json.dumps(summary, indent=2))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--execute", type=Path)
    mode.add_argument("--summarize", type=Path)
    parser.add_argument("--admission", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--classpath")
    parser.add_argument("--first-seed", type=int)
    parser.add_argument("--initial-policy", type=Path, default=Path("data/movement-self-play-v5/policy.pt"))
    parser.add_argument("--reference-export", type=Path)
    parser.add_argument("--anchor", type=Path, default=Path("data/movement-linear-v1/policy.bin"))
    parser.add_argument("--value", default="data/value-java-v1/model.bin")
    parser.add_argument("--java", default="java")
    parser.add_argument("--workers", type=int, default=2)
    args = parser.parse_args(argv)
    if args.execute:
        execute(args.execute)
    elif args.summarize:
        summarize(args.summarize)
    else:
        require(args.admission is not None and args.output is not None and args.classpath
                and args.first_seed is not None, "Supply --admission, --output, --classpath and --first-seed")
        integer(args.workers, 1, 8, "worker count")
        plan_run(args)


if __name__ == "__main__":
    main()