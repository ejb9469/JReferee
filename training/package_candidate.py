"""Stage an evaluated learner and its rollback assets without activating either."""

import argparse
import os
from pathlib import Path
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--run", type=Path)
    mode.add_argument("--verify", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--protocol-sha256")
    parser.add_argument("--snapshot-sha256")
    parser.add_argument("--manifest-sha256")
    args = parser.parse_args()
    pins = (args.protocol_sha256, args.snapshot_sha256, args.manifest_sha256)
    if args.run and (args.output is None or not all(pins)):
        parser.error("--run requires --output and all three reviewed SHA-256 pins.")
    if args.verify and (args.output is not None or any(pins)):
        parser.error("--verify takes only the completed package directory.")
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute package_candidate.py by file path.")
    sys.dont_write_bytecode = True
    runtime = (args.run or args.verify).absolute() / "runtime"
    if not (runtime / "training/artifacts.py").is_file():
        parser.error("The input has no frozen artifact helpers.")
    sys.path.insert(0, str(runtime))

from neural.self_play_cache import checked_hash, require
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.evaluation import rotation_summary
from training.experiment import completed, load, snapshot_path
from training.runtime import process
from training.settings import SCHEMA as LEARNING_SCHEMA, Settings, TARGET


SCHEMA = "jreferee-staged-candidate-v1"
DOCUMENTS = ("identity", "protocol", "snapshot", "training", "evaluation", "match-plan", "match-manifest")
EXPORT_FILES = ("export.json", "model.bin", "parity.bin")
CHECKS = (
    ("candidate-policy", "testing.selfcheck.GruPolicySelfCheck", "candidate/policy-java", "anchor.bin"),
    ("candidate-value", "testing.selfcheck.NeuralValueParitySelfCheck", "candidate/value-java"),
    ("rollback-policy", "testing.selfcheck.GruPolicySelfCheck", "rollback/policy-java", "anchor.bin"),
)
BOUNDARY = {
    "state": "STAGED", "training_performed": False, "games_played": 0,
    "optimizer_states_loaded": False, "seed_ledger_modified": False,
    "incumbent_updated": False, "promotion_performed": False,
}


def deployment(documents, files):
    identity, plan, snapshot, training, evaluation, match, native = (
        documents[name] for name in DOCUMENTS)
    settings = Settings(**plan["settings"])
    protocol = files["evidence/protocol.json"]
    require(identity["schema"] == plan["schema"] == snapshot["schema"] == evaluation["schema"]
            == LEARNING_SCHEMA and identity["run_id"] == plan["run_id"]
            and identity["protocol"] == protocol, "Campaign identity differs")
    require(not settings.development and plan["automatic_promotion"] is False
            and plan["target_contract"] == TARGET
            and plan["selection"] == "LAST_SCHEDULED_LEARNER_SNAPSHOT",
            "Expected a production campaign with scheduled final selection")
    require(snapshot["round"] == evaluation["checkpoint_round"] == settings.rounds
            and snapshot["protocol_sha256"] == evaluation["protocol_sha256"] == protocol["sha256"]
            and snapshot["java_parity_verified"] is True
            and evaluation["candidate_snapshot"] == files["evidence/snapshot.json"],
            "Evaluation used a different published final snapshot")
    require(all(record[key] is False for record in (snapshot, evaluation)
                for key in ("incumbent_updated", "promotion_performed"))
            and evaluation["evaluation_archives_used_for_training"] is False,
            "Evaluation preservation boundary differs")
    require(training["schema"] == "jreferee-policy-value-update-v1"
            and training["complete"] is True and training["round"] == settings.rounds
            and training["protocol_sha256"] == protocol["sha256"]
            and training["settings"] == plan["settings"]
            and training["after"] == snapshot["inference_identities"]
            and snapshot["files"]["training.json"] == files["evidence/training.json"],
            "Published final training report differs")
    require(evaluation["state"] == "COMPLETED" and evaluation["evidence"] == "POSITIVE_VS_INCUMBENT"
            and evaluation["manifest"] == files["evidence/match-manifest.json"]
            and native["complete"] is True and native["evaluation_only"] is True
            and native["comparison"] == match["comparison"] == "POLICY_VALUE"
            and native["rotations"] == match["rotations"] == settings.rotations
            and native["games"] == evaluation["games"] == settings.rotations * 14
            and native["pairs"] == settings.rotations * 7
            and native["uncertainty_unit"] == "COMPLETE_SEVEN_POWER_ROTATION",
            "Expected the completed incumbent comparison")
    statistics = rotation_summary(native["overall"], settings.rotations)
    require(all(evaluation[key] == value for key, value in statistics.items())
            and statistics["rotation_t_interval_95"][0] > 0, "The reviewed promotion gate did not pass")
    require(native["files"] == {
        "plan.json": files["evidence/match-plan.json"], "games.jsonl": files["evidence/games.jsonl"],
    }, "Evaluated match payload receipts differ")
    require(match["evaluation_only"] is True and match["design"] == "PAIRED_ONE_CANDIDATE_VS_SIX_REFERENCE"
            and match["first_pair_seed"] == plan["evaluation"]["first_seed"]
            and match["game_ender"] == plan["game_ender"] == settings.game_ender
            and match["scoring"] == "SUM_OF_SQUARES" and match["movement_policy"] == "JUDGE",
            "Evaluated rules or opponent design differ")
    inputs = {pin["file"]: {key: pin[key] for key in ("bytes", "sha256")} for pin in plan["inputs"]}
    require(len(inputs) == len(plan["inputs"]), "Duplicate frozen input")
    for name, pin in inputs.items():
        if name.startswith("runtime/"):
            require(files[name] == pin, "Frozen runtime changed: " + name)
    for destination, source in (
        ("anchor.bin", "assets/anchor.bin"), ("rollback/value.bin", "assets/incumbent/value.bin"),
        *((f"rollback/policy-java/{name}", f"assets/incumbent/policy-java/{name}") for name in EXPORT_FILES),
    ):
        require(files[destination] == inputs[source], "Rollback or anchor asset differs: " + destination)
    require(evaluation["incumbent_policy"] == files["rollback/policy-java/model.bin"]
            and evaluation["incumbent_value"] == files["rollback/value.bin"], "Evaluated incumbent differs")
    for role in ("policy", "value"):
        require(training[role + "_checkpoint"] == snapshot["files"][role + ".pt"],
                "Final checkpoint receipt differs")
        for name in EXPORT_FILES:
            path = f"{role}-java/{name}"
            require(files["candidate/" + path] == snapshot["files"][path], "Candidate export differs: " + path)
    require(training["optimizer_checkpoint"] == snapshot["files"]["optimizer.pt"],
            "Final optimizer receipt differs")
    classpath = []
    for pin in plan["classpath"]:
        require(pin["file"].startswith("runtime/") and pin["file"].endswith(".jar")
                and files[pin["file"]] == {key: pin[key] for key in ("bytes", "sha256")},
                "Frozen classpath differs")
        classpath.append(pin["file"])
    require(classpath and len(set(classpath)) == len(classpath), "Missing or duplicate classpath")
    result = {key: match[key] for key in (
        "game_ender", "scoring", "movement_policy", "adjudication_trials", "adjudication_seed", "ruleset_id")}
    for role, seat_name, value_path, evaluator in (
        ("candidate", "candidate_seat", "candidate/value-java/model.bin", "BOOTSTRAP_NEXT_MOVEMENT_UNIFORM_AUXILIARY"),
        ("rollback", "reference_seat", "rollback/value.bin", "NEURAL_YEAR_END_WITH_EXACT_SOLO_CUTOFF"),
    ):
        seat = match[seat_name]
        policy_path = f"{role}/policy-java/model.bin"
        require(seat["candidate_limit"] == settings.candidates
                and seat["iterations"] == settings.evaluation_iterations
                and seat["rollout_count"] == 1 and seat["rollout_limit"] == settings.candidates
                and seat["method"] == "DIL_PIKL" and seat["configured_output"] == "AVERAGE"
                and seat["root_generator"] == "COHERENT_GRU_HYBRID" and seat["rollout_generator"] == "UNIFORM"
                and seat["evaluator"] == evaluator
                and seat["movement_models"]["anchor"] == files["anchor.bin"]["sha256"]
                and seat["movement_models"]["gru"] == files[policy_path]["sha256"]
                and seat["value_model"]["model_sha256"] == files[value_path]["sha256"],
                "Evaluated seat models or behavior differ: " + role)
        result[role] = {"anchor": "anchor.bin", "policy": policy_path, "value": value_path, "seat": seat}
    return {**result, "classpath": classpath, "java": {"file": plan["java"], **plan["java_receipt"]}}


def verify_contents(root, report):
    require(report["schema"] == SCHEMA and report["complete"] is True
            and all(report[key] == value for key, value in BOUNDARY.items()),
            "Expected a staged, inactive candidate package")
    files = report["files"]
    for name, pin in files.items():
        require(receipt(relative_file(root, name)) == pin, "Package file changed: " + name)
    documents = {name: read_json(root / f"evidence/{name}.json") for name in DOCUMENTS}
    require(report["deployment"] == deployment(documents, files), "Packaged deployment contract changed")
    for name, key in (("protocol", "protocol_sha256"), ("snapshot", "snapshot_sha256"),
                      ("match-manifest", "manifest_sha256")):
        require(files[f"evidence/{name}.json"]["sha256"] == report["reviewed"][key],
                "Package differs from reviewed " + name)
    require(report["inference_identities"] == documents["snapshot"]["inference_identities"]
            and report["round"] == documents["snapshot"]["round"]
            and report["java_parity_verified"] is True
            and all(f"checks/{name}.log" in files for name, *_ in CHECKS), "Package validation boundary differs")


def verify(root):
    root = Path(root).absolute()
    marker = read_json(relative_file(root, "complete.json"))
    require(marker["file"] == "package.json", "Unexpected package publication")
    report = read_json(root / "package.json", marker["receipt"])
    verify_contents(root, report)
    members = list(root.rglob("*"))
    require(not any(path.is_symlink() for path in members)
            and {path.relative_to(root).as_posix() for path in members if path.is_file()}
            == set(report["files"]) | {"package.json", "complete.json"}, "Unexpected package files")
    return report


def create(source, output, protocol_hash, snapshot_hash, manifest_hash):
    source, output = (Path(path).absolute() for path in (source, output))
    for value in (protocol_hash, snapshot_hash, manifest_hash):
        checked_hash(value)
    relative_file(source, "protocol.json")
    relative_file(output, "package.json")
    a, b = source.resolve(), output.resolve()
    require(a != b and a not in b.parents and b not in a.parents,
            "Use an output outside the source campaign")
    require(output.parent.is_dir() and not output.exists(), "Use a new package directory under an existing parent")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing campaign lock")
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(receipt(source / "protocol.json")["sha256"] == protocol_hash, "Reviewed protocol differs")
        final, snapshot = snapshot_path(source, settings.rounds)
        require(receipt(final / "snapshot.json")["sha256"] == snapshot_hash, "Reviewed snapshot differs")
        evaluation = read_json(source / "evaluation.json")
        match = relative_file(source, evaluation["match"])
        require(completed(source / "evaluation") == match / "plan.json", "Evaluation publication differs")
        native = read_json(match / "manifest.json", evaluation["manifest"])
        require(evaluation["manifest"]["sha256"] == manifest_hash, "Reviewed match manifest differs")
        origins, files = {}, {}

        def remember(path, name, expected=None):
            pin = receipt(path)
            require(expected is None or pin == expected, "Source file changed: " + str(path))
            require(name not in origins, "Duplicate package file: " + name)
            origins[name], files[name] = path, pin

        for name, path in (
            ("identity", source / "identity.json"), ("protocol", source / "protocol.json"),
            ("snapshot", final / "snapshot.json"), ("training", final / "training.json"),
            ("evaluation", source / "evaluation.json"), ("match-plan", match / "plan.json"),
            ("match-manifest", match / "manifest.json"),
        ):
            remember(path, f"evidence/{name}.json")
        remember(match / "games.jsonl", "evidence/games.jsonl", native["files"]["games.jsonl"])
        for pin in plan["inputs"]:
            name = pin["file"]
            if name.startswith("runtime/"):
                remember(relative_file(source, name), name, {key: pin[key] for key in ("bytes", "sha256")})
        remember(source / "assets/anchor.bin", "anchor.bin")
        remember(source / "assets/incumbent/value.bin", "rollback/value.bin")
        for name in EXPORT_FILES:
            remember(source / "assets/incumbent/policy-java" / name, "rollback/policy-java/" + name)
            for role in ("policy", "value"):
                remember(final / f"{role}-java" / name, f"candidate/{role}-java/{name}")
        remember(Path(__file__).resolve(), "package_candidate.py")
        documents = {name: read_json(origins[f"evidence/{name}.json"], files[f"evidence/{name}.json"])
                     for name in DOCUMENTS}
        configuration = deployment(documents, files)
        output.mkdir()
        for name, origin in origins.items():
            target = relative_file(output, name)
            target.parent.mkdir(parents=True, exist_ok=True)
            require(freeze(origin, target) == files[name], "Copied file differs: " + name)
        (output / "checks").mkdir()
        java = configuration["java"]
        require(receipt(java["file"]) == {key: java[key] for key in ("bytes", "sha256")}, "Java executable changed")
        command = [java["file"], "-Xmx1g", "-cp",
                   os.pathsep.join(str(output / name) for name in configuration["classpath"])]
        for name, app, *paths in CHECKS:
            log = output / "checks" / (name + ".log")
            process([*command, app, *(output / path for path in paths)], log, output, "PACKAGE " + name.upper())
            files[log.relative_to(output).as_posix()] = receipt(log)
        require(all(receipt(path) == files[name] for name, path in origins.items()),
                "A source file changed during packaging")
        report = {
            "schema": SCHEMA, "complete": True, **BOUNDARY,
            "source_run": str(source), "round": settings.rounds,
            "source_snapshot": (final / "snapshot.json").relative_to(source).as_posix(),
            "reviewed": {"protocol_sha256": protocol_hash, "snapshot_sha256": snapshot_hash,
                         "manifest_sha256": manifest_hash},
            "inference_identities": snapshot["inference_identities"], "deployment": configuration,
            "java_parity_verified": True, "native_game_archives_replayed": False,
            "training_state_location": "PRESERVED_IN_SOURCE_CAMPAIGN", "files": files,
        }
        verify_contents(output, report)
        write_json(output / "package.json", report)
        write_json(output / "complete.json", {"file": "package.json", "receipt": receipt(output / "package.json")})
        require(verify(output) == report, "Published package readback differs")
        return report


if __name__ == "__main__":
    if args.verify:
        result = verify(args.verify)
        destination = args.verify
    else:
        result = create(args.run, args.output, *pins)
        destination = args.output
    print(f"Verified staged round {result['round']}: {destination.absolute()}")
    print(f"Package SHA-256: {receipt(destination / 'package.json')['sha256']}")
    print("Candidate and rollback assets preserved. No games, fitting, seed allocation or activation.")