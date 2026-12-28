#!/usr/bin/env python3
"""Prepare, activate, inspect, and roll back a confirmed JReferee candidate.

Place beside promote_candidate.ps1 and PromotionRuntimeCheck.java in
helper-scripts/. Paths are relative to its parent unless --repo-root is supplied.
Prepare verifies the selected confirmation using its own frozen runner, replays
saved matches, tests the frozen Java ending rule, and uses the existing
package_candidate.py to stage models. It never refits or allocates new seeds.
File-only reference copies can omit two empty configuration directories.
Prepare validates every pinned file before restoring those directories in the
campaign's copied reference, records the layout repair, and runs the original
package verifier unchanged. No frozen file contents are modified.

Activate atomically selects the staged package in a helper-managed active JSON.
Existing applications do not read that file automatically. Launch consumes it
to invoke the frozen SelfPlayGameApp; other applications must adopt its pinned
configuration explicitly. Campaigns, fixed-reference packages, and optimizers
are never overwritten. A package stays immutable and marked STAGED; activation
is recorded separately. Rollback restores the previous helper-managed selection,
or the evaluated reference on first activation.

The supported input is a completed positive v1 confirmation and a v1 staged
reference with package_candidate.py. Future runs use explicit paths and result
hashes, without campaign numbers or model hashes embedded in these scripts.
"""

import argparse
from contextlib import closing, contextmanager
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import uuid
import zipfile


SCHEMA = "jreferee-promotion-v1"
ACTIVE = "jreferee-active-agent-v1"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def safe(path):
    path = Path(os.path.abspath(path))
    require(all(not p.is_symlink() and not getattr(p, "is_junction", lambda: False)()
                for p in (path, *path.parents)), f"Linked path is prohibited: {path}")
    return path


def member(root, name):
    require(type(name) is str and name and "\\" not in name, "Invalid artifact path")
    relative = Path(name)
    require(not relative.is_absolute() and ".." not in relative.parts, "Artifact escapes its container")
    return safe(root / relative)


def receipt(path):
    path = safe(path)
    require(path.is_file(), f"Missing regular file: {path}")
    with path.open("rb") as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
        after = os.fstat(stream.fileno())
    require((before.st_size, before.st_mtime_ns) == (after.st_size, after.st_mtime_ns),
            f"File changed while hashing: {path}")
    return {"bytes": after.st_size, "sha256": digest}


def read_json(path, pin=None):
    path = safe(path)
    require(path.stat().st_size <= 16 * 1024 * 1024, f"Oversized JSON: {path}")
    raw = path.read_bytes()
    require(pin is None or pin == {"bytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()},
            f"Receipt differs: {path}")
    result = json.loads(raw)
    require(type(result) is dict, f"Expected JSON object: {path}")
    return result


def write_json(path, value, replace=False):
    path = safe(path)
    pending = path.with_name(path.name + "." + uuid.uuid4().hex + ".pending")
    try:
        with pending.open("x", encoding="utf-8", newline="\n") as stream:
            json.dump(value, stream, indent=2, allow_nan=False)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
        if replace:
            os.replace(pending, path)
        else:
            os.link(pending, path)
    finally:
        if pending.exists():
            pending.unlink()


def publish(path, value):
    if path.exists():
        require(read_json(path) == value, f"Published report differs: {path}")
    else:
        write_json(path, value)


@contextmanager
def locked(path):
    path = safe(path)
    with path.open("a+b") as stream:
        if stream.tell() == 0:
            stream.write(b"\0")
            stream.flush()
        stream.seek(0)
        if os.name == "nt":
            import msvcrt
            msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            yield
        finally:
            stream.seek(0)
            if os.name == "nt":
                msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                fcntl.flock(stream.fileno(), fcntl.LOCK_UN)


def module(path, name, pin):
    require(receipt(path) == pin, f"Frozen helper changed: {path}")
    spec = importlib.util.spec_from_file_location(name, path)
    require(spec is not None and spec.loader is not None, f"Cannot import {path}")
    loaded = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loaded)
    return loaded


def disjoint(*paths):
    for i, path in enumerate(paths):
        for other in paths[i + 1:]:
            require(path != other and path not in other.parents and other not in path.parents,
                    f"Paths must be separate: {path}, {other}")


def pin_map(rows):
    result = {row["file"]: {k: row[k] for k in ("bytes", "sha256")} for row in rows}
    require(len(result) == len(rows), "Duplicate input receipt")
    return result


def check_interval(result):
    values = result["overall"]["rotation_deltas"]
    require(result["rotations"] == len(values) == 32 and result["games"] == 448
            and result["paired_seeds"] == 224, "Expected the fixed 32-rotation confirmation")
    require(all(type(v) in (float, int) and math.isfinite(v) and -1 <= v <= 1 for v in values),
            "Invalid rotation deltas")
    mean = math.fsum(values) / 32
    error = math.sqrt(math.fsum((v - mean) ** 2 for v in values) / 31 / 32)
    interval = [mean - 2.039513446 * error, mean + 2.039513446 * error]
    expected = [mean, error, *interval]
    actual = [result["mean_delta"], result["standard_error"], *result["rotation_t_interval_95"]]
    require(len(actual) == 4 and all(math.isclose(a, b, rel_tol=1e-10, abs_tol=1e-12)
                                   for a, b in zip(actual, expected))
            and interval[0] > 0 and result["evidence"] == "POSITIVE_VS_FIXED_REFERENCE",
            "Confirmation did not pass its positive-result rule")


def audit_ledger(plan):
    seeds = plan["seeds"]
    ledger = safe(Path(seeds["ledger"]))
    require(ledger.is_file(), "Missing original seed ledger")
    with closing(sqlite3.connect(ledger.as_uri() + "?mode=ro", uri=True)) as connection:
        rows = connection.execute("SELECT run,first,last FROM reservations ORDER BY first").fetchall()
    previous = -1
    found = False
    for run, first, last in rows:
        require(type(first) is int and type(last) is int and 0 <= first <= last and first > previous,
                "Seed ledger contains invalid or overlapping reservations")
        previous = last
        if run == plan["run_id"]:
            found = (first, last) == (int(seeds["first"]), int(seeds["last"]))
    require(found, "Confirmation reservation is missing from the ledger")


def verify_package(root, pin):
    report = read_json(root / "package.json", pin)
    marker = read_json(root / "complete.json")
    require(marker == {"file": "package.json", "receipt": pin}
            and report["schema"] == "jreferee-staged-candidate-v1"
            and report["state"] == "STAGED" and report["complete"] is True
            and report["java_parity_verified"] is True, "Invalid staged package")
    for name, expected in report["files"].items():
        require(receipt(member(root, name)) == expected, f"Package file changed: {name}")
    paths = list(root.rglob("*"))
    require(all(safe(p) == p for p in paths)
            and {p.relative_to(root).as_posix() for p in paths if p.is_file()}
            == set(report["files"]) | {"package.json", "complete.json"}, "Unexpected package members")
    java = report["deployment"]["java"]
    require(receipt(Path(java["file"])) == {k: java[k] for k in ("bytes", "sha256")},
            "Frozen Java executable changed")
    return report


def restore_reference_layout(api, packager, source, discovery, pin, expected, work):
    require(receipt(source / ".run.lock")["bytes"] == 1, "Invalid campaign lock")
    with locked(source / ".run.lock"):
        container = source / "fixed-reference"
        declaration = api.experiment.completed(container)
        require(declaration is not None and declaration.name == "reference.json",
                "Missing fixed-reference declaration")
        declaration = safe(declaration)
        require(container in declaration.parents, "Reference declaration escapes its container")
        saved = read_json(declaration, discovery["reference_declaration"])
        require(saved["package"] == pin, "Copied reference package differs from confirmation")
        root = safe(declaration.parent / "package")
        report = verify_package(root, pin)
        require(report == expected, "Copied reference report differs from confirmation")
        directories = []
        if report.get("comparison") == "LEARNER_SNAPSHOTS":
            files = report["files"]
            require(report["native_configuration_verified"] is True
                    and files["checks/configuration/plan.json"] == files["evidence/match-plan.json"]
                    and "checks/configuration.log" in files, "Missing pinned reference configuration")
            for name in ("checks/configuration/archives", "checks/configuration/workers"):
                path = member(root, name)
                require(not any(file == name or file.startswith(name + "/") for file in files),
                        f"Reference configuration lists game artifacts: {name}")
                require(path.parent.is_dir()
                        and (not path.exists() or (path.is_dir() and not any(path.iterdir()))),
                        f"Reference configuration directory must be empty: {path}")
                if not path.exists():
                    directories.append(path)
        audit = {
            "schema": "jreferee-reference-layout-repair-v1", "state": "PLANNED",
            "package": str(root), "package_receipt": pin,
            "empty_directories_to_restore": [p.relative_to(root).as_posix() for p in directories],
            "frozen_files_modified": False,
        }
        log = work / "reference-layout.json"
        write_json(log, audit)
        for path in directories:
            path.mkdir()
            print(f"Restored empty reference directory: {path}", flush=True)
        require(verify_package(root, pin) == report and packager.verify(root) == report,
                "Reference verification failed after layout repair")
        write_json(log, {**audit, "state": "VERIFIED"}, replace=True)


def descriptor(output, package, report, role):
    return {
        "schema": ACTIVE, "promotion": str(output), "package": str(package),
        "package_receipt": receipt(package / "package.json"), "role": role,
        "inference_identities": report["inference_identities"] if role == "candidate"
        else report["rollback_inference_identities"],
    }


def check_active(value):
    require(value["schema"] == ACTIVE and value["role"] in ("candidate", "rollback"),
            "Unsupported active selection")
    root = safe(Path(value["package"]))
    report = verify_package(root, value["package_receipt"])
    identities = report["inference_identities"] if value["role"] == "candidate" else report["rollback_inference_identities"]
    require(value["inference_identities"] == identities, "Active model identities differ")
    return root, report


def current(path):
    safe(path)
    return read_json(path) if path.exists() else None


def check_environment():
    for key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
        require(not os.environ.get(key, "").strip(), f"Unset {key}; JVM options must be explicit")


def runtime_gate(api, confirmation, plan, work):
    check_environment()
    java = api.experiment.java_command(confirmation, plan)
    compiler = Path(plan["java"]).with_name("javac.exe" if os.name == "nt" else "javac")
    require(compiler.is_file(), f"Missing frozen JDK compiler: {compiler}")
    probe = Path(__file__).with_name("PromotionRuntimeCheck.java")
    target = work / probe.name
    api.artifacts.freeze(probe, target)
    for row in plan["classpath"]:
        with zipfile.ZipFile(member(confirmation, row["file"])) as archive:
            require("PromotionRuntimeCheck.class" not in archive.namelist(), "Probe class collides with runtime")
    classes = work / "probe-classes"
    classes.mkdir()
    api.runtime.process(
        [compiler, "--release", "25", "-encoding", "UTF-8", "-classpath", java[-1],
         "-sourcepath", str(classes), "-d", classes, target],
        work / "probe-compile.log", work, "ENDING PROBE COMPILE")
    api.runtime.process(
        [java[0], "-Xmx1g", "-cp", str(classes) + os.pathsep + java[-1], "PromotionRuntimeCheck"],
        work / "ending-probe.log", work, "FROZEN TERMINAL RULE")
    require("PromotionRuntimeCheck passed" in (work / "ending-probe.log").read_text(),
            "Missing ending probe success marker")
    api.runtime.process(java + ["testing.selfcheck.GameEnderSelfCheck"],
                        work / "ending-selfcheck.log", work, "FROZEN ENDING SELF-CHECK")
    require("GameEnderSelfCheck passed" in (work / "ending-selfcheck.log").read_text(),
            "Missing ending self-check success marker")


def inspect_confirmation(confirmation, expected_hash, work):
    result_pin = receipt(confirmation / "result.json")
    require(result_pin["sha256"] == expected_hash, "Confirmation differs from the approved result SHA-256")
    result = read_json(confirmation / "result.json", result_pin)
    identity = read_json(confirmation / "identity.json")
    plan = read_json(confirmation / "protocol.json", identity["protocol"])
    inputs = pin_map(plan["inputs"])
    helper = module(confirmation / "runner/confirm_candidate.py", "promotion_confirmation",
                    inputs["runner/confirm_candidate.py"])
    api = helper.bootstrap(confirmation, source_runtime=False)
    plan, settings, reference, package = helper.load(api, confirmation)
    preparation = helper.preparation(api, confirmation, plan, settings, reference, package)
    require(read_json(confirmation / "confirmation-preparation.json", result["preparation"]) == preparation,
            "Confirmation preparation differs")
    require(result["schema"] == "jreferee-fixed-candidate-confirmation-v1"
            and result["state"] == "COMPLETED"
            and result["protocol_sha256"] == identity["protocol"]["sha256"]
            and result["analysis"] == helper.ANALYSIS, "Confirmation protocol or analysis differs")
    for key in ("source_run", "source_protocol", "candidate_snapshot", "candidate_identities",
                "reference_package", "reference_protocol_sha256", "reference_snapshot",
                "reference_identities", "seeds", "rotations", "paired_seeds", "games"):
        require(result[key] == plan[key], f"Confirmation endpoint differs: {key}")
    require(result["game_ender"] == settings.game_ender == {"rule": "DIPLODOCUS_V1"}
            and result["opponents"] == "SIX_FROZEN_INCUMBENT_AGENTS"
            and all(result[k] is False for k in ("training_performed", "incumbent_updated",
                    "promotion_performed", "evaluation_archives_used_for_training")),
            "Confirmation preservation boundary differs")
    check_interval(result)
    audit_ledger(plan)
    match, _ = helper.prepared_match(api, confirmation, plan, settings, reference, package)
    require(result["match"] == match.relative_to(confirmation).as_posix(), "Match path differs")
    native = read_json(match / "manifest.json", result["manifest"])
    helper.check_native(native, plan)
    require(all(result[k] == v for k, v in reference.statistics(native, settings).items()),
            "Native confirmation statistics differ")
    api.runtime.process(api.experiment.java_command(confirmation, plan)
                        + ["_app.PolicyMatchApp", "--verify", match],
                        work / "confirmation-readback.log", work, "CONFIRMATION ARCHIVE READBACK")
    source = safe(Path(plan["source_run"]))
    source_plan, _ = api.experiment.load(source)
    final, snapshot = api.experiment.snapshot_path(source, settings.rounds)
    require(receipt(source / "protocol.json") == result["source_protocol"]
            and receipt(final / "snapshot.json") == result["candidate_snapshot"]
            and snapshot["inference_identities"] == result["candidate_identities"], "Source candidate differs")
    discovery_pin = receipt(confirmation / "source/comparison.json")
    discovery = read_json(source / "comparison.json", discovery_pin)
    require(discovery == read_json(confirmation / "source/comparison.json")
            and discovery["reference_package"] == result["reference_package"], "Source discovery changed")
    discovery_match = member(source, discovery["match"])
    api.runtime.process(api.experiment.java_command(source, source_plan)
                        + ["_app.PolicyMatchApp", "--verify", discovery_match],
                        work / "discovery-readback.log", work, "DISCOVERY ARCHIVE READBACK")
    runtime_gate(api, confirmation, plan, work)
    return api, helper, plan, result, package, source, final


def prepare(confirmation, output, active, expected_hash):
    check_environment()
    require(len(expected_hash) == 64 and all(c in "0123456789abcdef" for c in expected_hash),
            "Supply the reviewed confirmation result SHA-256")
    source = safe(Path(read_json(confirmation / "result.json")["source_run"]))
    disjoint(confirmation, source, output, active)
    require(output.parent.is_dir(), "Promotion output parent must exist")
    require(not output.exists() or (output / "request.json").is_file() or not any(output.iterdir()),
            "Use an empty promotion output directory; existing contents are not owned by this helper")
    active.parent.mkdir(parents=True, exist_ok=True)
    output.mkdir(exist_ok=True)
    with locked(output / ".promotion.lock"), locked(active.with_name(active.name + ".lock")):
        before = current(active)
        prior = read_json(output / "request.json") if (output / "request.json").exists() else None
        require(prior is not None or {p.name for p in output.iterdir()} == {".promotion.lock"},
                "Promotion output acquired unexpected contents")
        request = {
            "schema": SCHEMA, "confirmation": str(confirmation), "result_sha256": expected_hash,
            "output": str(output), "active_file": str(active),
            "expected_active": prior["expected_active"] if prior is not None else before,
            "runner": receipt(Path(__file__)), "probe": receipt(Path(__file__).with_name("PromotionRuntimeCheck.java")),
        }
        publish(output / "request.json", request)
        if (output / "complete.json").exists():
            report = load_preparation(output)
            print_prepared(output, report)
            return
        require(before == request["expected_active"],
                "Active selection changed since preparation began; use a new promotion output directory")
        if before is not None:
            check_active(before)
        attempt = 1
        while (output / f"attempt-{attempt:04d}").exists():
            attempt += 1
        work = output / f"attempt-{attempt:04d}"
        work.mkdir()
        require((confirmation / ".run.lock").is_file(), "Missing confirmation lock")
        with locked(confirmation / ".run.lock"):
            api, helper, plan, result, reference, source, final = inspect_confirmation(
                confirmation, expected_hash, work)
            package_helper = module(confirmation / "reference-package/package_candidate.py",
                                    "promotion_packager", reference["files"]["package_candidate.py"])
            discovery_pin = receipt(confirmation / "source/comparison.json")
            discovery = read_json(source / "comparison.json", discovery_pin)
            restore_reference_layout(api, package_helper, source, discovery,
                                     result["reference_package"], reference, work)
            staged = work / "package"
            report = package_helper.create(
                source, staged, result["source_protocol"]["sha256"], result["candidate_snapshot"]["sha256"],
                discovery["manifest"]["sha256"], comparison_hash=discovery_pin["sha256"],
                reference_hash=result["reference_package"]["sha256"],
                training_hash=receipt(final / "training.json")["sha256"])
            require(package_helper.verify(staged) == report
                    and report["inference_identities"] == result["candidate_identities"]
                    and report["rollback_inference_identities"] == result["reference_identities"],
                    "Staged package differs from confirmed endpoints")
            helper.load(api, confirmation)
            require(receipt(confirmation / "result.json")["sha256"] == expected_hash,
                    "Confirmation result changed during preparation")
        target = descriptor(output, staged, report, "candidate")
        rollback = before if before is not None else descriptor(output, staged, report, "rollback")
        require(current(active) == before, "Active selection changed during preparation")
        pins = {}
        for path in work.iterdir():
            if path.is_file():
                pins[path.relative_to(output).as_posix()] = receipt(path)
        runner = output / "runner"
        runner.mkdir(exist_ok=True)
        for name in ("promote_candidate.py", "promote_candidate.ps1", "PromotionRuntimeCheck.java"):
            origin = Path(__file__).with_name(name)
            if (runner / name).exists():
                require(receipt(runner / name) == receipt(origin), "Preserved runner differs")
            else:
                api.artifacts.freeze(origin, runner / name)
            pins["runner/" + name] = receipt(runner / name)
        prepared = {
            "schema": SCHEMA, "state": "PREPARED", "request": receipt(output / "request.json"),
            "active_file": str(active), "expected_active": before, "target": target, "rollback": rollback,
            "confirmation_result": result, "confirmation_result_receipt": receipt(confirmation / "result.json"),
            "checks": pins, "runtime_gate": "PASSED", "new_evaluation_games": 0,
            "training_performed": False, "seed_ledger_modified": False, "deployment_changed": False,
        }
        publish(output / "preparation.json", prepared)
        publish(output / "complete.json", {"file": "preparation.json", "receipt": receipt(output / "preparation.json")})
        print_prepared(output, prepared)


def load_preparation(output):
    marker = read_json(output / "complete.json")
    require(marker["file"] == "preparation.json", "Unknown promotion publication")
    report = read_json(output / "preparation.json", marker["receipt"])
    request = read_json(output / "request.json", report["request"])
    require(report["schema"] == SCHEMA and report["state"] == "PREPARED"
            and report["runtime_gate"] == "PASSED" and request["output"] == str(output)
            and request["active_file"] == report["active_file"]
            and request["expected_active"] == report["expected_active"], "Promotion preparation differs")
    require(receipt(Path(__file__)) == request["runner"],
            "Helper changed; use the preserved runner with an explicit --repo-root")
    for name, pin in report["checks"].items():
        require(receipt(member(output, name)) == pin, f"Promotion evidence changed: {name}")
    require(report["confirmation_result_receipt"]["sha256"] == request["result_sha256"],
            "Approved confirmation hash differs")
    check_interval(report["confirmation_result"])
    root, package = check_active(report["target"])
    require(package["inference_identities"] == report["confirmation_result"]["candidate_identities"]
            and package["reviewed"]["protocol_sha256"]
            == report["confirmation_result"]["source_protocol"]["sha256"]
            and package["reviewed"]["snapshot_sha256"]
            == report["confirmation_result"]["candidate_snapshot"]["sha256"],
            "Prepared target differs from confirmation")
    check_active(report["rollback"])
    return report


def print_prepared(output, report):
    print(f"Prepared package SHA-256: {report['target']['package_receipt']['sha256']}")
    print(f"Review {output / 'preparation.json'}; active selection is unchanged.")


def transition(output, approved_hash, rollback=False):
    check_environment()
    with locked(output / ".promotion.lock"):
        report = load_preparation(output)
        require(approved_hash == report["target"]["package_receipt"]["sha256"],
                "Package SHA-256 differs from the reviewed preparation")
        active = safe(Path(report["active_file"]))
        name = "rollback.json" if rollback else "activation.json"
        destination = report["rollback"] if rollback else report["target"]
        expected = report["target"] if rollback else report["expected_active"]
        with locked(active.with_name(active.name + ".lock")):
            observed = current(active)
            if (output / name).exists():
                saved = read_json(output / name)
                require(observed == destination and saved["selection"] == destination
                        and saved["preparation"] == receipt(output / "preparation.json")
                        and saved["active_receipt"] == receipt(active),
                        "Completed decision was superseded; refusing to reapply it")
            if rollback:
                require((output / "activation.json").exists() or observed == report["target"],
                        "This promotion was never activated")
            else:
                require(not (output / "rollback.json").exists(), "Promotion was rolled back; prepare a new decision")
            if observed != destination:
                require(observed == expected, "Active selection changed; refusing to overwrite another deployment")
                check_active(destination)
                write_json(active, destination, replace=True)
            require(current(active) == destination, "Active selection readback differs")
            event = {
                "schema": SCHEMA, "state": "ROLLED_BACK" if rollback else "ACTIVATED",
                "preparation": receipt(output / "preparation.json"), "active_file": str(active),
                "active_receipt": receipt(active), "selection": destination,
                "training_performed": False, "seed_ledger_modified": False,
                "scope": "HELPER_MANAGED_ACTIVE_SELECTION_ONLY",
            }
            publish(output / name, event)
        print(f"{event['state']}: {active}")
        print(f"Return {output / name}. Existing custom launchers are unchanged.")


def launch_command(active, game_output, seed):
    check_environment()
    require(0 <= seed < (1 << 63), "Game seed must be in [0, 2^63)")
    selection = current(active)
    require(selection is not None, "No active selection; activate a prepared package first")
    root, report = check_active(selection)
    deployment = report["deployment"]
    role = deployment[selection["role"]]
    seat = role["seat"]
    require(deployment["game_ender"] == {"rule": "DIPLODOCUS_V1"}
            and deployment["scoring"] == "SUM_OF_SQUARES" and deployment["movement_policy"] == "JUDGE"
            and deployment["adjudication_trials"] == 1
            and seat["method"] == "DIL_PIKL" and seat["configured_output"] == "AVERAGE"
            and seat["root_generator"] == "COHERENT_GRU_HYBRID"
            and seat["rollout_generator"] == "UNIFORM" and seat["rollout_count"] == 1
            and seat["rollout_limit"] == seat["candidate_limit"]
            and seat["evaluator"] == "BOOTSTRAP_NEXT_MOVEMENT_UNIFORM_AUXILIARY",
            "Active deployment is unsupported by SelfPlayGameApp")
    for boundary in (root, Path(selection["promotion"]), active):
        disjoint(game_output, boundary)
    require(not game_output.exists() and game_output.parent.is_dir(), "Use a new game directory")
    classpath = os.pathsep.join(str(member(root, name)) for name in deployment["classpath"])
    return [deployment["java"]["file"], "-Xmx1g", "-cp", classpath, "_app.SelfPlayGameApp",
            str(member(root, role["value"])), str(member(root, role["anchor"])),
            str(member(root, role["policy"])), "DIPLODOCUS_V1", str(seat["candidate_limit"]),
            str(seat["iterations"]), str(seed), str(game_output)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=("prepare", "activate", "rollback", "status", "launch"))
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parent.parent)
    parser.add_argument("--confirmation", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--active-file", type=Path, default=Path("data/deployment/active-agent.json"))
    parser.add_argument("--result-sha256")
    parser.add_argument("--package-sha256")
    parser.add_argument("--game-output", type=Path)
    parser.add_argument("--game-seed", type=int)
    args = parser.parse_args()
    root = safe(args.repo_root)
    require(root.is_dir(), "Project root is missing")
    active = safe(root / args.active_file)
    output = safe(root / args.output) if args.output is not None else None
    if args.stage == "prepare":
        require(args.confirmation is not None and output is not None and args.result_sha256 is not None,
                "Prepare requires --confirmation, --output, and --result-sha256")
        prepare(safe(root / args.confirmation), output, active, args.result_sha256)
    elif args.stage in ("activate", "rollback"):
        require(output is not None and args.package_sha256 is not None,
                "Activate/Rollback requires --output and --package-sha256")
        transition(output, args.package_sha256, rollback=args.stage == "rollback")
    elif args.stage == "status":
        value = current(active)
        require(value is not None, f"No active deployment: {active}")
        check_active(value)
        print(json.dumps(value, indent=2))
    else:
        require(args.game_output is not None and args.game_seed is not None,
                "Launch requires --game-output and an explicit unused --game-seed")
        command = launch_command(active, safe(root / args.game_output), args.game_seed)
        print("Launching frozen SelfPlayGameApp with seven copies of the selected agent.", flush=True)
        subprocess.run(command, cwd=root, check=True)


if __name__ == "__main__":
    sys.dont_write_bytecode = True
    main()
