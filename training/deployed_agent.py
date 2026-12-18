"""Explicit package activation, rollback and persistent-game launching."""

import argparse
from contextlib import closing
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path, PurePosixPath
import sqlite3
import sys
import uuid


def require(condition, message):
    if not condition:
        raise ValueError(message)


def bootstrap_json(path, expected=None):
    require(path.is_file() and all(not p.is_symlink() for p in (path, *path.parents)),
            f"Missing regular metadata: {path}")
    with path.open("rb") as stream:
        raw = stream.read(16 * 1024 * 1024 + 1)
    require(len(raw) <= 16 * 1024 * 1024, "Metadata exceeds 16 MiB")
    require(expected is None or expected == {"bytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()},
            f"Metadata receipt differs: {path}")

    def pairs(items):
        value = {}
        for key, item in items:
            require(key not in value, "Duplicate JSON key")
            value[key] = item
        return value

    def real(text):
        value = float(text)
        require(math.isfinite(value), "Nonfinite metadata")
        return value

    value = json.loads(raw, object_pairs_hook=pairs, parse_float=real, parse_constant=real)
    require(type(value) is dict, "Expected a metadata object")
    return value


def bootstrap_package(package, expected_hash):
    path = package / "package.json"
    marker = bootstrap_json(package / "complete.json")
    require(marker["file"] == "package.json" and marker["receipt"]["sha256"] == expected_hash,
            "Expected the explicitly pinned package")
    report = bootstrap_json(path, marker["receipt"])
    for name, pin in report["files"].items():
        relative = PurePosixPath(name)
        require(relative.as_posix() == name and not relative.is_absolute()
                and ".." not in relative.parts and "\\" not in name and ":" not in name,
                "Invalid package path")
        target = package / name
        require(target.is_file() and all(not p.is_symlink() for p in (target, *target.parents)),
                f"Missing regular package file: {target}")
        with target.open("rb") as stream:
            actual = {"bytes": os.fstat(stream.fileno()).st_size,
                      "sha256": hashlib.file_digest(stream, "sha256").hexdigest()}
        require(actual == pin, "Package file changed: " + name)
    members = list(package.rglob("*"))
    require(not any(path.is_symlink() for path in members)
            and {path.relative_to(package).as_posix() for path in members if path.is_file()}
            == set(report["files"]) | {"package.json", "complete.json"}, "Unexpected package files")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    activate_parser = commands.add_parser("activate")
    activate_parser.add_argument("--package", type=Path, required=True)
    activate_parser.add_argument("--package-sha256", required=True)
    activate_parser.add_argument("--output", type=Path, required=True)
    for name in ("status", "select", "play"):
        command = commands.add_parser(name)
        command.add_argument("--deployment", type=Path, required=True)
        if name == "select":
            command.add_argument("--role", choices=("candidate", "rollback"), required=True)
        if name == "play":
            command.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute deployed_agent.py by file path.")
    if args.command == "activate":
        package, expected_hash = args.package.absolute(), args.package_sha256
    else:
        root = args.deployment.absolute()
        marker = bootstrap_json(root / "complete.json")
        require(marker["file"] == "deployment.json", "Unexpected deployment publication")
        saved = bootstrap_json(root / "deployment.json", marker["receipt"])
        package = Path(saved["package"]["directory"])
        expected_hash = saved["package"]["receipt"]["sha256"]
    bootstrap_package(package, expected_hash)
    sys.dont_write_bytecode = True
    sys.path.insert(0, str(package / "runtime"))

from neural.self_play_cache import SEED_POWERS, checked_hash
from training.artifacts import freeze, locked, read_json, receipt, relative_file, reserve_seeds, write_json
from training.experiment import completed, publish
from training.runtime import process
from training.settings import Settings


SCHEMA = "jreferee-agent-deployment-v1"
SELECTION = "jreferee-agent-selection-v1"
APP = "_app.SelfPlayGameApp"


def package_report(package, expected_hash):
    checked_hash(expected_hash)
    bootstrap_package(package, expected_hash)
    spec = importlib.util.spec_from_file_location("deployed_package", package / "package_candidate.py")
    require(spec is not None and spec.loader is not None, "Missing packaged verifier")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.verify(package)


def java_command(package, report):
    deployment = report["deployment"]
    java = deployment["java"]
    require(receipt(java["file"]) == {key: java[key] for key in ("bytes", "sha256")},
            "The pinned Java executable changed")
    for variable in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
        require(not os.environ.get(variable, "").strip(), f"Unset {variable}; JVM options must be explicit")
    return [java["file"], "-Xmx1g", "-cp",
            os.pathsep.join(str(relative_file(package, name)) for name in deployment["classpath"])]


def new_output(output, protected):
    relative_file(output, "complete.json")
    require(output.parent.is_dir() and not output.exists(), "Use a new output under an existing parent")
    target = output.resolve()
    for source in protected:
        source = source.resolve()
        require(target != source and target not in source.parents and source not in target.parents,
                "Output must be outside the package, deployment and source campaign")


def select_record(root, role, previous):
    require(role in ("candidate", "rollback"), "Unknown deployment role")
    path = root / "selections" / (uuid.uuid4().hex + ".json")
    write_json(path, {"schema": SELECTION, "role": role,
                      "deployment": receipt(root / "deployment.json"), "previous": previous})
    marker = {"file": path.relative_to(root).as_posix(), "receipt": receipt(path)}
    write_json(root / "active.json", marker, replace=previous is not None)
    require(read_json(root / "active.json") == marker, "Active selection readback differs")


def active(root):
    require(completed(root) == root / "deployment.json", "Deployment is incomplete")
    saved = read_json(root / "deployment.json")
    require(saved["schema"] == SCHEMA and saved["application"] == APP
            and saved["scope"] == "ALL_SEVEN_SEATS_USE_SELECTED_ROLE", "Unsupported deployment")
    for name, pin in saved["files"].items():
        require(receipt(relative_file(root, name)) == pin, "Deployment artifact changed: " + name)
    require({"deployed_agent.py", "preflight.log", "preflight/plan.json"} == set(saved["files"]),
            "Deployment validation artifacts differ")
    package = Path(saved["package"]["directory"])
    report = package_report(package, saved["package"]["receipt"]["sha256"])
    require(receipt(package / "package.json") == saved["package"]["receipt"]
            and saved["files"]["preflight/plan.json"] == report["files"]["evidence/match-plan.json"],
            "Deployment differs from its evaluated package")
    marker = read_json(relative_file(root, "active.json"))
    require(marker["file"].startswith("selections/") and marker["file"].endswith(".json"),
            "Unexpected selection publication")
    selection = read_json(relative_file(root, marker["file"]), marker["receipt"])
    require(selection["schema"] == SELECTION and selection["role"] in ("candidate", "rollback")
            and selection["deployment"] == receipt(root / "deployment.json"), "Active selection differs")
    return saved, report, selection, marker


def summary(root):
    saved, report, selection, marker = active(root)
    seat = report["deployment"][selection["role"]]
    return {
        "state": "ACTIVE", "application": APP, "scope": saved["scope"],
        "active_role": selection["role"], "package": saved["package"],
        "selection": marker, "game_ender": report["deployment"]["game_ender"],
        "seat": seat["seat"], "assets": {name: seat[name] for name in ("anchor", "policy", "value")},
        "source_campaign_modified": False,
    }


def activate(package, output, expected_hash):
    package, output = (Path(path).absolute() for path in (package, output))
    report = package_report(package, expected_hash)
    new_output(output, (package, Path(report["source_run"])))
    command = java_command(package, report)
    plan = read_json(package / "evidence/match-plan.json")
    settings = Settings(**read_json(package / "evidence/protocol.json")["settings"])
    candidate, rollback = (report["deployment"][role] for role in ("candidate", "rollback"))
    fixed = plan["comparison"] == "LEARNER_SNAPSHOTS"
    opponent = report["deployment"]["opponents"] if fixed else rollback
    output.mkdir()
    with locked(output / ".deployment.lock"):
        freeze(Path(__file__).resolve(), output / "deployed_agent.py")
        (output / "selections").mkdir()
        arguments = [
            package / opponent["value"], package / candidate["value"], package / candidate["anchor"],
            package / opponent["policy"], package / candidate["policy"],
            settings.ending_argument, settings.candidates, settings.evaluation_iterations,
            plan["first_pair_seed"], plan["rotations"], output / "preflight",
        ]
        if fixed:
            arguments.extend((package / rollback["value"], package / rollback["policy"]))
        process([*command, "_app.LearningMatchApp", "--prepare-comparison" if fixed else "--prepare", *arguments],
                output / "preflight.log", output, "ACTIVATION CONFIGURATION")
        require(receipt(output / "preflight/plan.json") == report["files"]["evidence/match-plan.json"],
                "Loaded native configuration differs from the evaluated plan")
        require(not any((output / "preflight/archives").iterdir())
                and not any((output / "preflight/workers").iterdir()), "Activation unexpectedly produced game artifacts")
        require(package_report(package, expected_hash) == report, "Package changed during activation")
        write_json(output / "deployment.json", {
            "schema": SCHEMA, "application": APP, "scope": "ALL_SEVEN_SEATS_USE_SELECTED_ROLE",
            "package": {"directory": str(package), "receipt": receipt(package / "package.json")},
            "activation_games_played": 0, "activation_seed_ledger_modified": False,
            "files": {name: receipt(output / name) for name in
                      ("deployed_agent.py", "preflight.log", "preflight/plan.json")},
        })
        select_record(output, "candidate", None)
        publish(output, output / "deployment.json")
        return summary(output)


def select(root, role):
    root = Path(root).absolute()
    require(receipt(root / ".deployment.lock")["bytes"] == 1, "Missing deployment lock")
    with locked(root / ".deployment.lock"):
        saved, report, selection, marker = active(root)
        java_command(Path(saved["package"]["directory"]), report)
        if selection["role"] != role:
            select_record(root, role, marker)
        return summary(root)


def play(root, output):
    root, output = (Path(path).absolute() for path in (root, output))
    require(receipt(root / ".deployment.lock")["bytes"] == 1, "Missing deployment lock")
    with locked(root / ".deployment.lock"):
        saved, report, selection, marker = active(root)
    package = Path(saved["package"]["directory"])
    new_output(output, (root, package, Path(report["source_run"])))
    command = java_command(package, report)
    protocol = read_json(package / "evidence/protocol.json")
    ledger = Path(protocol["seeds"]["ledger"])
    require(ledger.is_absolute() and ledger.is_file() and not ledger.is_symlink(), "Missing original seed ledger")
    with closing(sqlite3.connect(ledger.as_uri() + "?mode=ro", uri=True)) as connection:
        prior = connection.execute("SELECT first,last FROM reservations WHERE run=?", (protocol["run_id"],)).fetchone()
    require(prior == tuple(int(protocol["seeds"][key]) for key in ("first", "last")),
            "Seed ledger does not contain the source campaign reservation")
    settings = Settings(**protocol["settings"])
    chosen = report["deployment"][selection["role"]]
    output.mkdir()
    seeds = reserve_seeds(ledger, str(uuid.uuid4()), 1)
    command += [APP, package / chosen["value"], package / chosen["anchor"], package / chosen["policy"],
                settings.ending_argument, settings.candidates, settings.evaluation_iterations,
                seeds["first"], output / "archive"]
    write_json(output / "request.json", {
        "purpose": "DEPLOYMENT_PLAY_ONLY", "package": saved["package"], "selection": marker,
        "role": selection["role"], "seat": chosen["seat"], "seed_reservation": seeds,
        "command": [str(value) for value in command], "training_performed": False,
    })
    process(command, output / "process.log", output, "DEPLOYED GAME")
    require(package_report(package, saved["package"]["receipt"]["sha256"]) == report,
            "Package changed during play")
    header = read_json(output / "archive/run.json")
    require(header["game_seed"] == seeds["first"] and set(header["seats"]) == set(SEED_POWERS)
            and all(seat == chosen["seat"] for seat in header["seats"].values())
            and all(header[key] == report["deployment"][key] for key in
                    ("scoring", "movement_policy", "adjudication_trials", "adjudication_seed", "ruleset_id"))
            and header.get("game_ender", {"rule": "FIXED_YEAR", "last_year": header.get("last_year")})
            == settings.game_ender, "Played game differs from the active application contract")
    write_json(output / "result.json", {
        "complete": True, "purpose": "DEPLOYMENT_PLAY_ONLY", "role": selection["role"],
        "request": receipt(output / "request.json"), "archive_manifest": receipt(output / "archive/manifest.json"),
        "game_seed": seeds["first"], "training_performed": False, "strength_evaluation_performed": False,
    })
    publish(output, output / "result.json")
    return read_json(output / "result.json")


if __name__ == "__main__":
    if args.command == "activate":
        result = activate(package, args.output, expected_hash)
    elif args.command == "select":
        result = select(args.deployment, args.role)
    elif args.command == "play":
        result = play(args.deployment, args.output)
    else:
        result = summary(args.deployment.absolute())
    print(json.dumps(result, indent=2, allow_nan=False))