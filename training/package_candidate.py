"""Stage a reviewed learner with its evaluated reference preserved for rollback."""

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
    parser.add_argument("--comparison-sha256")
    parser.add_argument("--reference-package-sha256")
    parser.add_argument("--training-sha256")
    args = parser.parse_args()
    pins = (args.protocol_sha256, args.snapshot_sha256, args.manifest_sha256)
    fixed_pins = (args.comparison_sha256, args.reference_package_sha256, args.training_sha256)
    if args.run and (args.output is None or not all(pins)):
        parser.error("--run requires --output and all three reviewed SHA-256 pins.")
    if any(fixed_pins) and not all(fixed_pins):
        parser.error("Fixed-reference packaging requires comparison, reference-package and training SHA-256 pins.")
    if args.verify and (args.output is not None or any(pins + fixed_pins)):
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
from training.evaluation import match_statistics, rotation_summary
from training.experiment import completed, load, snapshot_path
from training.runtime import process
from training.settings import SCHEMA as LEARNING_SCHEMA, Settings, TARGET


SCHEMA = "jreferee-staged-candidate-v1"
DOCUMENTS = ("identity", "protocol", "snapshot", "training", "evaluation", "match-plan", "match-manifest")
FIXED_DOCUMENTS = tuple(name for name in DOCUMENTS if name != "evaluation") + (
    "comparison", "initial-snapshot", "reference", "reference-package", "reference-plan", "seed-reservation",
)
EXPORT_FILES = ("export.json", "model.bin", "parity.bin")
RULES = ("game_ender", "scoring", "movement_policy", "adjudication_trials", "adjudication_seed", "ruleset_id")
CHECKS = (
    ("candidate-policy", "testing.selfcheck.GruPolicySelfCheck", "candidate/policy-java", "anchor.bin"),
    ("candidate-value", "testing.selfcheck.NeuralValueParitySelfCheck", "candidate/value-java"),
    ("rollback-policy", "testing.selfcheck.GruPolicySelfCheck", "rollback/policy-java", "anchor.bin"),
)
FIXED_CHECKS = CHECKS + (
    ("rollback-value", "testing.selfcheck.NeuralValueParitySelfCheck", "rollback/value-java"),
)
BOUNDARY = {
    "state": "STAGED", "training_performed": False, "games_played": 0,
    "optimizer_states_loaded": False, "seed_ledger_modified": False,
    "incumbent_updated": False, "promotion_performed": False,
}


def fixed_reference(documents, files, settings):
    plan, initial, reference, package, preflight, seeds, comparison, match, native = (
        documents[name] for name in ("protocol", "initial-snapshot", "reference", "reference-package",
                                    "reference-plan", "seed-reservation", "comparison", "match-plan", "match-manifest"))
    protocol = files["evidence/protocol.json"]["sha256"]
    require(package["schema"] == SCHEMA and package["complete"] is True and package["java_parity_verified"] is True
            and all(package[key] == value for key, value in BOUNDARY.items()), "Invalid rollback package")
    require(reference["schema"] == "jreferee-fixed-reference-v1" and reference["protocol_sha256"] == protocol
            and comparison["reference_declaration"] == files["evidence/reference.json"]
            and reference["package"] == comparison["reference_package"] == files["evidence/reference-package.json"]
            and reference["initial_snapshot"] == comparison["initial_snapshot"] == files["evidence/initial-snapshot.json"]
            and reference["runner"] == files["evidence/reference-runner.py"]
            and reference["checks"] == {"preflight.log": files["evidence/reference-preflight.log"],
                                        "preflight/plan.json": files["evidence/reference-plan.json"]}
            and reference["preparation_games_played"] == 0
            and reference["preparation_seed_ledger_modified"] is False, "Fixed-reference declaration differs")
    require(initial["schema"] == LEARNING_SCHEMA and initial["round"] == 0
            and initial["protocol_sha256"] == protocol and initial["java_parity_verified"] is True
            and comparison["reference_role"] == "PINNED_PACKAGE_CANDIDATE"
            and comparison["candidate_role"] == "FINAL_SNAPSHOT"
            and comparison["opponents"] == "SIX_FROZEN_INCUMBENT_AGENTS"
            and comparison["comparison"] == "LEARNER_SNAPSHOTS"
            and comparison["game_ender"] == settings.game_ender
            and comparison["reference_snapshot"] == package["files"]["evidence/snapshot.json"]
            and comparison["reference_protocol_sha256"] == package["reviewed"]["protocol_sha256"]
            and comparison["reference_inference_identities"] == package["inference_identities"],
            "Fixed comparison endpoints differ")
    require(seeds["source_run_id"] == plan["run_id"] and seeds["reservation_run_id"] != plan["run_id"]
            and seeds["ledger"] == plan["seeds"]["ledger"] and seeds["count"] == settings.rotations * 7
            and int(seeds["first"]) > int(plan["seeds"]["last"])
            and int(seeds["last"]) == int(seeds["first"]) + settings.rotations * 7 - 1
            and comparison["seed_reservation"] == files["evidence/seed-reservation.json"]
            and match["first_pair_seed"] == seeds["first"], "Fixed comparison seed reservation differs")
    expected = match_statistics(native, settings, True)
    require(expected["evidence"] == "POSITIVE_TRAINING_EFFECT", "The reviewed promotion gate did not pass")
    expected["evidence"] = "POSITIVE_VS_FIXED_REFERENCE"
    require(all(comparison[key] == value for key, value in expected.items()), "Fixed comparison statistics differ")
    deployment = package["deployment"]
    opponent = deployment.get("opponents", deployment["rollback"])
    require(match["design"] == "PAIRED_INITIAL_VS_TRAINED_WITH_SIX_FROZEN_OPPONENTS"
            and match["reference_seat"] == deployment["candidate"]["seat"]
            and match["opponent_seat"] == opponent["seat"]
            and all(match[key] == deployment[key] for key in RULES)
            and deployment["java"] == {"file": plan["java"], **plan["java_receipt"]}
            and [{"file": name, **package["files"][name]} for name in deployment["classpath"]] == plan["classpath"],
            "Fixed reference runtime, rules or seats differ")
    for role, name in (("policy", "opponents/policy-java/model.bin"), ("value", "opponents/value.bin"),
                       ("anchor", "anchor.bin")):
        require(files[name] == package["files"][opponent[role]], "Original opponent or anchor differs")
    for role in ("policy", "value"):
        for name in EXPORT_FILES:
            relative = f"{role}-java/{name}"
            require(files["rollback/" + relative] == package["files"]["candidate/" + relative],
                    "Rollback export differs: " + relative)
    require(preflight["comparison"] == match["comparison"] and preflight["design"] == match["design"]
            and preflight["evaluation_only"] is True and preflight["rotations"] == settings.rotations
            and preflight["first_pair_seed"] == plan["evaluation"]["first_seed"]
            and all(preflight[key] == match[key] for key in (*RULES, "reference_seat", "opponent_seat"))
            and {key: value for key, value in preflight["candidate_seat"].items()
                 if key not in ("movement_models", "value_model")}
            == {key: value for key, value in match["candidate_seat"].items()
                if key not in ("movement_models", "value_model")}
            and preflight["candidate_seat"]["movement_models"]["gru"]
            == initial["files"]["policy-java/model.bin"]["sha256"]
            and preflight["candidate_seat"]["value_model"]["model_sha256"]
            == initial["files"]["value-java/model.bin"]["sha256"], "Reference preparation differs")


def deployment(documents, files):
    fixed = "comparison" in documents
    identity, plan, snapshot, training, match, native = (
        documents[name] for name in ("identity", "protocol", "snapshot", "training", "match-plan", "match-manifest"))
    evaluation = documents["comparison" if fixed else "evaluation"]
    settings = Settings(**plan["settings"])
    protocol = files["evidence/protocol.json"]
    require(identity["schema"] == plan["schema"] == snapshot["schema"] == LEARNING_SCHEMA
            and evaluation["schema"] == ("jreferee-fixed-reference-comparison-v1" if fixed else LEARNING_SCHEMA)
            and identity["run_id"] == plan["run_id"]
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
    require(evaluation["state"] == "COMPLETED"
            and evaluation["evidence"] == ("POSITIVE_VS_FIXED_REFERENCE" if fixed else "POSITIVE_VS_INCUMBENT")
            and evaluation["manifest"] == files["evidence/match-manifest.json"]
            and native["complete"] is True and native["evaluation_only"] is True
            and native["comparison"] == match["comparison"] == ("LEARNER_SNAPSHOTS" if fixed else "POLICY_VALUE")
            and native["rotations"] == match["rotations"] == settings.rotations
            and native["games"] == evaluation["games"] == settings.rotations * 14
            and native["pairs"] == settings.rotations * 7
            and native["uncertainty_unit"] == "COMPLETE_SEVEN_POWER_ROTATION",
            "Expected the completed positive comparison")
    statistics = rotation_summary(native["overall"], settings.rotations)
    require(all(evaluation[key] == value for key, value in statistics.items())
            and statistics["rotation_t_interval_95"][0] > 0, "The reviewed promotion gate did not pass")
    require(native["files"] == {
        "plan.json": files["evidence/match-plan.json"], "games.jsonl": files["evidence/games.jsonl"],
    }, "Evaluated match payload receipts differ")
    require(match["evaluation_only"] is True
            and match["game_ender"] == plan["game_ender"] == settings.game_ender
            and match["scoring"] == "SUM_OF_SQUARES" and match["movement_policy"] == "JUDGE",
            "Evaluated rules or opponent design differ")
    if fixed:
        fixed_reference(documents, files, settings)
    else:
        require(match["design"] == "PAIRED_ONE_CANDIDATE_VS_SIX_REFERENCE"
                and match["first_pair_seed"] == plan["evaluation"]["first_seed"], "Incumbent comparison design differs")
    inputs = {pin["file"]: {key: pin[key] for key in ("bytes", "sha256")} for pin in plan["inputs"]}
    require(len(inputs) == len(plan["inputs"]), "Duplicate frozen input")
    for name, pin in inputs.items():
        if name.startswith("runtime/"):
            require(files[name] == pin, "Frozen runtime changed: " + name)
    opponents = "opponents" if fixed else "rollback"
    for destination, source in (
        ("anchor.bin", "assets/anchor.bin"), (f"{opponents}/value.bin", "assets/incumbent/value.bin"),
        *((f"{opponents}/policy-java/{name}", f"assets/incumbent/policy-java/{name}") for name in EXPORT_FILES),
    ):
        require(files[destination] == inputs[source], "Original opponent or anchor asset differs: " + destination)
    require(evaluation["incumbent_policy"] == files[f"{opponents}/policy-java/model.bin"]
            and evaluation["incumbent_value"] == files[f"{opponents}/value.bin"], "Evaluated opponents differ")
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
    result = {key: match[key] for key in RULES}
    seats = [
        ("candidate", "candidate_seat", "candidate/value-java/model.bin", "BOOTSTRAP_NEXT_MOVEMENT_UNIFORM_AUXILIARY"),
        ("rollback", "reference_seat", "rollback/value-java/model.bin" if fixed else "rollback/value.bin",
         "BOOTSTRAP_NEXT_MOVEMENT_UNIFORM_AUXILIARY" if fixed else "NEURAL_YEAR_END_WITH_EXACT_SOLO_CUTOFF"),
    ]
    if fixed:
        seats.append(("opponents", "opponent_seat", "opponents/value.bin", "NEURAL_YEAR_END_WITH_EXACT_SOLO_CUTOFF"))
    for role, seat_name, value_path, evaluator in seats:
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
    require(report.get("comparison", "POLICY_VALUE") in ("POLICY_VALUE", "LEARNER_SNAPSHOTS"),
            "Unknown package comparison")
    fixed = report.get("comparison") == "LEARNER_SNAPSHOTS"
    documents = {name: read_json(root / f"evidence/{name}.json")
                 for name in (FIXED_DOCUMENTS if fixed else DOCUMENTS)}
    require(report["deployment"] == deployment(documents, files), "Packaged deployment contract changed")
    for name, key in (("protocol", "protocol_sha256"), ("snapshot", "snapshot_sha256"),
                      ("match-manifest", "manifest_sha256")):
        require(files[f"evidence/{name}.json"]["sha256"] == report["reviewed"][key],
                "Package differs from reviewed " + name)
    if fixed:
        for name, key in (("comparison", "comparison_sha256"), ("reference-package", "reference_package_sha256"),
                          ("training", "training_sha256")):
            require(files[f"evidence/{name}.json"]["sha256"] == report["reviewed"][key],
                    "Package differs from reviewed " + name)
        require(report["rollback_package"] == files["evidence/reference-package.json"]
                and report["rollback_inference_identities"] == documents["reference-package"]["inference_identities"]
                and report["native_configuration_verified"] is True
                and files["checks/configuration/plan.json"] == files["evidence/match-plan.json"]
                and "checks/configuration.log" in files
                and not any((root / "checks/configuration/archives").iterdir())
                and not any((root / "checks/configuration/workers").iterdir()),
                "Fixed-reference package validation differs")
    require(report["inference_identities"] == documents["snapshot"]["inference_identities"]
            and report["round"] == documents["snapshot"]["round"]
            and report["java_parity_verified"] is True
            and all(f"checks/{name}.log" in files for name, *_ in (FIXED_CHECKS if fixed else CHECKS)),
            "Package validation boundary differs")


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


def create(source, output, protocol_hash, snapshot_hash, manifest_hash, *,
           comparison_hash=None, reference_hash=None, training_hash=None):
    source, output = (Path(path).absolute() for path in (source, output))
    fixed_pins = (comparison_hash, reference_hash, training_hash)
    require(not any(fixed_pins) or all(fixed_pins), "Supply all three fixed-reference review pins")
    fixed = all(fixed_pins)
    for value in (protocol_hash, snapshot_hash, manifest_hash):
        checked_hash(value)
    if fixed:
        for value in fixed_pins:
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
        result_path = source / ("comparison.json" if fixed else "evaluation.json")
        evaluation = read_json(result_path)
        if fixed:
            require(receipt(result_path)["sha256"] == comparison_hash
                    and receipt(final / "training.json")["sha256"] == training_hash, "Reviewed comparison or training differs")
            require(not any((source / name).exists() for name in ("comparison", "evaluation", "evaluation.json")),
                    "Unexpected legacy evaluation artifacts")
        match = relative_file(source, evaluation["match"])
        require(completed(source / ("reference-comparison" if fixed else "evaluation")) == match / "plan.json",
                "Evaluation publication differs")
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
            ("comparison" if fixed else "evaluation", result_path), ("match-plan", match / "plan.json"),
            ("match-manifest", match / "manifest.json"),
        ):
            remember(path, f"evidence/{name}.json")
        remember(match / "games.jsonl", "evidence/games.jsonl", native["files"]["games.jsonl"])
        for pin in plan["inputs"]:
            name = pin["file"]
            if name.startswith("runtime/"):
                remember(relative_file(source, name), name, {key: pin[key] for key in ("bytes", "sha256")})
        remember(source / "assets/anchor.bin", "anchor.bin")
        opponents = "opponents" if fixed else "rollback"
        remember(source / "assets/incumbent/value.bin", f"{opponents}/value.bin")
        for name in EXPORT_FILES:
            remember(source / "assets/incumbent/policy-java" / name, f"{opponents}/policy-java/" + name)
            for role in ("policy", "value"):
                remember(final / f"{role}-java" / name, f"candidate/{role}-java/{name}")
        if fixed:
            initial, _ = snapshot_path(source, 0)
            declaration = completed(source / "fixed-reference")
            require(declaration is not None and declaration.name == "reference.json", "Missing fixed reference")
            reference = read_json(declaration, evaluation["reference_declaration"])
            package = declaration.parent / "package"
            prior = verify(package)
            require(receipt(package / "package.json") == reference["package"]
                    and reference["package"]["sha256"] == reference_hash, "Reviewed rollback package differs")
            for name, path in (
                ("initial-snapshot", initial / "snapshot.json"), ("reference", declaration),
                ("reference-package", package / "package.json"),
                ("reference-plan", declaration.parent / "preflight/plan.json"),
                ("seed-reservation", match.parent / "seed-reservation.json"),
            ):
                remember(path, f"evidence/{name}.json")
            remember(declaration.parent / "preflight.log", "evidence/reference-preflight.log")
            remember(source / "fixed-reference/reference_compare.py", "evidence/reference-runner.py")
            require(not any((declaration.parent / "preflight/archives").iterdir())
                    and not any((declaration.parent / "preflight/workers").iterdir()),
                    "Reference preparation contains game artifacts")
            for role in ("policy", "value"):
                for name in EXPORT_FILES:
                    relative = f"{role}-java/{name}"
                    remember(package / ("candidate/" + relative), "rollback/" + relative, prior["files"]["candidate/" + relative])
        remember(Path(__file__).resolve(), "package_candidate.py")
        documents = {name: read_json(origins[f"evidence/{name}.json"], files[f"evidence/{name}.json"])
                     for name in (FIXED_DOCUMENTS if fixed else DOCUMENTS)}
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
        for name, app, *paths in (FIXED_CHECKS if fixed else CHECKS):
            log = output / "checks" / (name + ".log")
            process([*command, app, *(output / path for path in paths)], log, output, "PACKAGE " + name.upper())
            files[log.relative_to(output).as_posix()] = receipt(log)
        if fixed:
            process([*command, "_app.LearningMatchApp", "--prepare-comparison",
                     output / "opponents/value.bin", output / "candidate/value-java/model.bin", output / "anchor.bin",
                     output / "opponents/policy-java/model.bin", output / "candidate/policy-java/model.bin",
                     settings.ending_argument, settings.candidates, settings.evaluation_iterations,
                     documents["match-plan"]["first_pair_seed"], settings.rotations, output / "checks/configuration",
                     output / "rollback/value-java/model.bin", output / "rollback/policy-java/model.bin"],
                    output / "checks/configuration.log", output, "PACKAGE CONFIGURATION")
            for name in ("checks/configuration.log", "checks/configuration/plan.json"):
                files[name] = receipt(output / name)
            require(verify(package) == prior, "Rollback source changed during packaging")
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
        if fixed:
            report.update({
                "comparison": "LEARNER_SNAPSHOTS", "rollback_package": reference["package"],
                "rollback_inference_identities": prior["inference_identities"], "native_configuration_verified": True,
            })
            report["reviewed"].update({
                "comparison_sha256": comparison_hash, "reference_package_sha256": reference_hash,
                "training_sha256": training_hash,
            })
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
        result = create(args.run, args.output, *pins, comparison_hash=args.comparison_sha256,
                        reference_hash=args.reference_package_sha256, training_hash=args.training_sha256)
        destination = args.output
    print(f"Verified staged round {result['round']}: {destination.absolute()}")
    print(f"Package SHA-256: {receipt(destination / 'package.json')['sha256']}")
    print("Candidate and rollback assets preserved. No games, fitting, seed allocation or activation.")