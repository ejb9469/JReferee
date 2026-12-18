"""Freeze a reviewed package reference before learning, then compare the final learner."""

import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import sys
import uuid

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("prepare", "run", "compare"):
        command = commands.add_parser(name)
        command.add_argument("--run", type=Path, required=True)
        if name == "prepare":
            command.add_argument("--package", type=Path, required=True)
            command.add_argument("--package-sha256", required=True)
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute reference_compare.py by file path.")
    sys.dont_write_bytecode = True
    sys.path.insert(0, str(args.run.absolute() / "runtime"))

from neural.self_play_cache import checked_hash, require
from training.artifacts import freeze, locked, read_json, receipt, relative_file, reserve_seeds, write_json
from training.evaluation import comparison_seeds, match_statistics, preserve
from training.experiment import attempt, completed, execute, java_command, load, publish, snapshot_path, status
from training.runtime import parallel, process


REFERENCE = "jreferee-fixed-reference-v1"
RESULT = "jreferee-fixed-reference-comparison-v1"
RULES = ("game_ender", "scoring", "movement_policy", "adjudication_trials", "adjudication_seed", "ruleset_id")


def package_report(root, expected_hash):
    checked_hash(expected_hash)
    marker = read_json(relative_file(root, "complete.json"))
    require(marker["file"] == "package.json" and marker["receipt"]["sha256"] == expected_hash,
            "Expected the explicitly pinned package")
    report = read_json(root / "package.json", marker["receipt"])
    require(report["schema"] == "jreferee-staged-candidate-v1" and report["complete"] is True
            and report["state"] == "STAGED" and report["java_parity_verified"] is True,
            "Expected a reviewed staged package")
    for name, pin in report["files"].items():
        require(receipt(relative_file(root, name)) == pin, "Package file changed: " + name)
    members = list(root.rglob("*"))
    require(not any(path.is_symlink() for path in members)
            and {path.relative_to(root).as_posix() for path in members if path.is_file()}
            == set(report["files"]) | {"package.json", "complete.json"}, "Unexpected package files")
    return report


def compatible(run, plan, settings, report):
    deployment = report["deployment"]
    require(deployment["java"] == {"file": plan["java"], **plan["java_receipt"]}
            and [{"file": name, **report["files"][name]} for name in deployment["classpath"]] == plan["classpath"],
            "Reference and learner require the same frozen Java runtime")
    require(deployment["game_ender"] == settings.game_ender
            and deployment["candidate"]["seat"]["candidate_limit"] == settings.candidates
            and deployment["candidate"]["seat"]["iterations"] == settings.evaluation_iterations,
            "Reference rules or deployment budgets differ")
    opponent = deployment.get("opponents", deployment["rollback"])
    for source, target in ((opponent["anchor"], "assets/anchor.bin"),
                           (opponent["value"], "assets/incumbent/value.bin"),
                           (opponent["policy"], "assets/incumbent/policy-java/model.bin")):
        require(report["files"][source] == receipt(run / target), "Frozen anchor or opponents differ")


def arguments(run, settings, candidate, package, first, match):
    return [
        run / "assets/incumbent/value.bin", candidate / "value-java/model.bin",
        run / "assets/anchor.bin", run / "assets/incumbent/policy-java/model.bin",
        candidate / "policy-java/model.bin", settings.ending_argument, settings.candidates,
        settings.evaluation_iterations, first, settings.rotations, match,
        package / "candidate/value-java/model.bin", package / "candidate/policy-java/model.bin",
    ]


def checked_plan(path, settings, report, candidate, first):
    native = read_json(path)
    deployment = report["deployment"]
    require(native["comparison"] == "LEARNER_SNAPSHOTS" and native["evaluation_only"] is True
            and native["design"] == "PAIRED_INITIAL_VS_TRAINED_WITH_SIX_FROZEN_OPPONENTS"
            and native["first_pair_seed"] == first and native["rotations"] == settings.rotations
            and all(native[key] == deployment[key] for key in RULES),
            "Native comparison schedule or rules differ")
    reference = deployment["candidate"]["seat"]
    opponent = deployment.get("opponents", deployment["rollback"])
    require(native["reference_seat"] == reference
            and native["opponent_seat"] == opponent["seat"],
            "Native fixed reference or opponents differ")
    seat = native["candidate_seat"]
    require({key: value for key, value in seat.items() if key not in ("movement_models", "value_model")}
            == {key: value for key, value in reference.items() if key not in ("movement_models", "value_model")}
            and seat["movement_models"]["anchor"] == report["files"]["anchor.bin"]["sha256"]
            and seat["movement_models"]["gru"] == receipt(candidate / "policy-java/model.bin")["sha256"]
            and seat["value_model"]["model_sha256"] == receipt(candidate / "value-java/model.bin")["sha256"],
            "Native candidate models or settings differ")
    return native


def checked_ledger(plan, reservation=None):
    ledger = Path(plan["seeds"]["ledger"])
    require(ledger.is_absolute() and ledger.is_file() and not ledger.is_symlink(), "Missing original seed ledger")
    with closing(sqlite3.connect(ledger.as_uri() + "?mode=ro", uri=True)) as connection:
        rows = [(plan["run_id"], plan["seeds"])]
        if reservation is not None:
            rows.append((reservation["reservation_run_id"], reservation))
        for run_id, saved in rows:
            actual = connection.execute("SELECT first,last FROM reservations WHERE run=?", (run_id,)).fetchone()
            require(actual == tuple(int(saved[key]) for key in ("first", "last")),
                    "Seed ledger is missing a recorded reservation")


def no_legacy_matches(run):
    require(not any((run / name).exists() for name in ("comparison", "evaluation", "evaluation.json")),
            "Preserve the legacy match output; this campaign requires the fixed-reference runner")


def read_reference(run, plan, settings):
    no_legacy_matches(run)
    root = run / "fixed-reference"
    path = completed(root)
    require(path is not None and path.name == "reference.json", "Prepare the fixed reference before learning")
    saved = read_json(path)
    require(saved["schema"] == REFERENCE and saved["protocol_sha256"] == receipt(run / "protocol.json")["sha256"]
            and saved["runner"] == receipt(root / "reference_compare.py") == receipt(Path(__file__).resolve())
            and saved["preparation_games_played"] == 0 and saved["preparation_seed_ledger_modified"] is False,
            "Frozen reference declaration or runner changed")
    initial, _ = snapshot_path(run, 0)
    require(saved["initial_snapshot"] == receipt(initial / "snapshot.json"), "Initial learner changed")
    for name, pin in saved["checks"].items():
        require(receipt(relative_file(path.parent, name)) == pin, "Reference preparation changed: " + name)
    require(set(saved["checks"]) == {"preflight.log", "preflight/plan.json"}, "Missing reference preparation")
    require(not any((path.parent / "preflight/archives").iterdir())
            and not any((path.parent / "preflight/workers").iterdir()), "Reference preparation contains game artifacts")
    package = path.parent / "package"
    report = package_report(package, saved["package"]["sha256"])
    require(saved["package"] == receipt(package / "package.json"), "Reference package receipt differs")
    compatible(run, plan, settings, report)
    checked_plan(path.parent / "preflight/plan.json", settings, report, initial, plan["evaluation"]["first_seed"])
    return path, saved, package, report


def prepare(run, package, expected_hash):
    run, package = (Path(path).absolute() for path in (run, package))
    a, b = run.resolve(), package.resolve()
    require(a != b and a not in b.parents and b not in a.parents, "Keep the reference package outside the campaign")
    require(receipt(run / ".run.lock")["bytes"] == 1, "Missing existing campaign lock")
    with locked(run / ".run.lock"):
        plan, settings = load(run)
        no_legacy_matches(run)
        root = run / "fixed-reference"
        if completed(root) is not None:
            _, saved, _, _ = read_reference(run, plan, settings)
            require(saved["package"]["sha256"] == expected_hash, "A different reference is already frozen")
            return saved
        require(not (run / "comparison.json").exists()
                and not any((run / "rounds").iterdir())
                and all(path.name == "0000" for path in (run / "snapshots").iterdir()),
                "The reference must be declared before any training collection")
        initial, _ = snapshot_path(run, 0)
        report = package_report(package, expected_hash)
        compatible(run, plan, settings, report)
        checked_ledger(plan)
        work = attempt(root)
        runner = root / "reference_compare.py"
        if runner.exists():
            require(receipt(runner) == receipt(Path(__file__).resolve()), "Preserve the existing frozen runner")
        else:
            freeze(Path(__file__).resolve(), runner)
        copied = work / "package"
        origins = {**report["files"], **{name: receipt(package / name) for name in ("package.json", "complete.json")}}
        for name, pin in origins.items():
            target = relative_file(copied, name)
            target.parent.mkdir(parents=True, exist_ok=True)
            require(freeze(relative_file(package, name), target) == pin, "Reference copy differs: " + name)
        process([*java_command(run, plan), "_app.LearningMatchApp", "--prepare-comparison",
                 *arguments(run, settings, initial, copied, plan["evaluation"]["first_seed"], work / "preflight")],
                work / "preflight.log", run, "FIXED REFERENCE CONFIGURATION")
        checked_plan(work / "preflight/plan.json", settings, report, initial, plan["evaluation"]["first_seed"])
        require(not any((work / "preflight/archives").iterdir())
                and not any((work / "preflight/workers").iterdir()), "Reference preparation produced game artifacts")
        require(package_report(package, expected_hash) == report
                and package_report(copied, expected_hash) == report, "Reference changed during preparation")
        load(run)
        saved = {
            "schema": REFERENCE, "protocol_sha256": receipt(run / "protocol.json")["sha256"],
            "initial_snapshot": receipt(initial / "snapshot.json"), "package": receipt(copied / "package.json"),
            "runner": receipt(runner), "preparation_games_played": 0, "preparation_seed_ledger_modified": False,
            "checks": {name: receipt(work / name) for name in ("preflight.log", "preflight/plan.json")},
        }
        write_json(work / "reference.json", saved)
        publish(root, work / "reference.json")
        require(read_reference(run, plan, settings)[1] == saved, "Reference readback differs")
        return saved


def statistics(native, settings):
    result = match_statistics(native, settings, True)
    result["evidence"] = {
        "POSITIVE_TRAINING_EFFECT": "POSITIVE_VS_FIXED_REFERENCE",
        "NEGATIVE_TRAINING_EFFECT": "NEGATIVE_VS_FIXED_REFERENCE",
        "INCONCLUSIVE": "INCONCLUSIVE", "DEVELOPMENT_ONLY": "DEVELOPMENT_ONLY",
    }[result["evidence"]]
    return result


def compare(run):
    run = Path(run).absolute()
    require(receipt(run / ".run.lock")["bytes"] == 1, "Missing existing campaign lock")
    with locked(run / ".run.lock"):
        plan, settings = load(run)
        declaration, saved, package, reference = read_reference(run, plan, settings)
        initial, _ = snapshot_path(run, 0)
        candidate, candidate_meta = snapshot_path(run, settings.rounds)
        container = run / "reference-comparison"
        result_path = run / "comparison.json"
        common = {
            "schema": RESULT, "protocol_sha256": receipt(run / "protocol.json")["sha256"],
            "checkpoint_round": settings.rounds, "candidate_snapshot": receipt(candidate / "snapshot.json"),
            "initial_snapshot": receipt(initial / "snapshot.json"), "reference_declaration": receipt(declaration),
            "reference_package": saved["package"], "reference_snapshot": reference["files"]["evidence/snapshot.json"],
            "reference_protocol_sha256": reference["reviewed"]["protocol_sha256"],
            "reference_inference_identities": reference["inference_identities"],
            "comparison": "LEARNER_SNAPSHOTS", "reference_role": "PINNED_PACKAGE_CANDIDATE",
            "candidate_role": "FINAL_SNAPSHOT", "opponents": "SIX_FROZEN_INCUMBENT_AGENTS",
            "incumbent_policy": receipt(run / "assets/incumbent/policy-java/model.bin"),
            "incumbent_value": receipt(run / "assets/incumbent/value.bin"), "game_ender": settings.game_ender,
            "incumbent_updated": False, "promotion_performed": False, "evaluation_archives_used_for_training": False,
        }
        identical = candidate_meta["inference_identities"] == reference["inference_identities"]
        prior = read_json(result_path) if result_path.exists() else None
        require(prior is None or all(prior.get(key) == value for key, value in common.items()),
                "Published comparison has a different reference or candidate")
        if identical:
            result = {**common, "state": "SKIPPED_REFERENCE_IDENTICAL", "games": 0,
                      "evidence": "IDENTICAL_REFERENCE_PARAMETERS"}
            require(prior is None or prior == result, "Invalid identical-reference result")
            if prior is None:
                write_json(result_path, result)
            write_json(run / "status.json", status(run, plan), replace=True)
            return result
        require(prior is None or prior["state"] == "COMPLETED", "Invalid completed comparison")
        checked_ledger(plan)
        prepared = completed(container)
        if prior is not None:
            require(prepared == relative_file(run, prior["match"]) / "plan.json", "Comparison publication differs")
        if prepared is None:
            work = attempt(container)
            match = work / "match"
            reservation_id = str(uuid.uuid4())
            seeds = reserve_seeds(plan["seeds"]["ledger"], reservation_id, settings.rotations * 7)
            write_json(work / "seed-reservation.json", {
                **seeds, "source_run_id": plan["run_id"], "reservation_run_id": reservation_id,
            })
        else:
            match, work = prepared.parent, prepared.parent.parent
        seeds, seed_pin = comparison_seeds(match, plan, settings)
        checked_ledger(plan, seeds)
        command = java_command(run, plan)
        native_args = arguments(run, settings, candidate, package, seeds["first"], match)
        if prepared is None:
            process([*command, "_app.LearningMatchApp", "--prepare-comparison", *native_args],
                    work / "prepare.log", run, "FIXED REFERENCE PLAN")
            checked_plan(match / "plan.json", settings, reference, candidate, seeds["first"])
            publish(container, match / "plan.json")
        checked_plan(match / "plan.json", settings, reference, candidate, seeds["first"])
        plan_hash = receipt(match / "plan.json")["sha256"]

        def pair(index, stop):
            worker = match / "workers" / f"pair-{index:05d}"
            if completed(worker) is None:
                preserve([worker, *(match / "archives" / f"pair-{index:05d}-{side}"
                                   for side in ("reference", "candidate"))],
                         match / "abandoned" / f"pair-{index:05d}-{uuid.uuid4().hex}", "FIXED COMPARE")
                worker.mkdir()
                process([*command, "_app.LearningMatchApp", "--pair-comparison", index, plan_hash, *native_args],
                        worker / "process.log", run, f"PAIR {index + 1}/{settings.rotations * 7}", stop)
                report = read_json(worker / "pair.json")
                require(report["complete"] is True and report["pair"] == index
                        and report["plan_sha256"] == plan_hash and len(report["games"]) == 2, "Incomplete pair")
                publish(worker, worker / "pair.json")

        if prior is None:
            parallel(list(range(settings.rotations * 7)), settings.workers, pair, phase="FIXED COMPARE", unit="pairs")
            if not (match / "manifest.json").exists():
                preserve([match / "games.jsonl", match / "manifest.pending"],
                         match / "abandoned" / f"finish-{uuid.uuid4().hex}", "FIXED COMPARE")
        finish = attempt(run / "reference-comparison-readback")
        process([*command, "_app.PolicyMatchApp" if prior else "_app.LearningMatchApp",
                 "--verify" if prior else "--finish", match], finish / "process.log", run, "FIXED COMPARE READBACK")
        load(run)
        require(read_reference(run, plan, settings)[1] == saved
                and receipt(declaration) == common["reference_declaration"]
                and receipt(candidate / "snapshot.json") == common["candidate_snapshot"]
                and comparison_seeds(match, plan, settings)[1] == seed_pin, "Comparison inputs changed")
        snapshot_path(run, settings.rounds)
        checked_ledger(plan, seeds)
        native = read_json(match / "manifest.json")
        require(native["complete"] is True and native["evaluation_only"] is True
                and native["comparison"] == "LEARNER_SNAPSHOTS"
                and native["games"] == settings.rotations * 14, "Incomplete native comparison")
        result = {**common, "state": "COMPLETED", "games": native["games"], **statistics(native, settings),
                  "match": match.relative_to(run).as_posix(), "manifest": receipt(match / "manifest.json"),
                  "seed_reservation": seed_pin}
        require(prior is None or result == prior, "Published comparison readback differs")
        if prior is None:
            write_json(result_path, result)
        write_json(run / "status.json", status(run, plan), replace=True)
        return result


def run_learning(run):
    run = Path(run).absolute()
    require(receipt(run / ".run.lock")["bytes"] == 1, "Missing existing campaign lock")
    with locked(run / ".run.lock"):
        plan, settings = load(run)
        read_reference(run, plan, settings)
        checked_ledger(plan)
    execute(run)
    return compare(run)


if __name__ == "__main__":
    if args.command == "prepare":
        result = prepare(args.run, args.package, args.package_sha256)
    elif args.command == "run":
        result = run_learning(args.run)
    else:
        result = compare(args.run)
    print(json.dumps(result, indent=2, allow_nan=False))