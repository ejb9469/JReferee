"""One frozen challenger, fresh paired games, and rotation-level uncertainty."""

import math
from pathlib import Path
import uuid

from neural.self_play_cache import require
from .artifacts import locked, read_json, receipt, relative_file, reserve_seeds, write_json
from .experiment import (
    attempt, completed, java_command, load, publish, snapshot_path, status,
)
from .runtime import parallel, process
from .settings import SCHEMA, ending_specification


T_975 = (
    12.706204736, 4.302652730, 3.182446305, 2.776445105, 2.570581836, 2.446911851,
    2.364624251, 2.306004135, 2.262157163, 2.228138852, 2.200985160, 2.178812830,
    2.160368656, 2.144786688, 2.131449546, 2.119905299, 2.109815578, 2.100922040,
    2.093024054, 2.085963447, 2.079613845, 2.073873068, 2.068657610, 2.063898562,
    2.059538553, 2.055529439, 2.051830516, 2.048407142, 2.045229642, 2.042272456,
    2.039513446,
)


def rotation_interval(values, *, maximum=1):
    require(type(values) is list and 2 <= len(values) <= 32
            and all(type(value) in (int, float) and math.isfinite(value)
                    and -maximum <= value <= maximum for value in values),
            "Expected complete seven-power rotation deltas")
    rotations = len(values)
    mean = math.fsum(values) / rotations
    error = math.sqrt(math.fsum((value - mean) ** 2 for value in values) / (rotations - 1) / rotations)
    margin = T_975[rotations - 2] * error
    return {"mean_delta": mean, "standard_error": error,
            "rotation_t_interval_95": [mean - margin, mean + margin]}


def rotation_summary(overall, rotations):
    values = overall["rotation_deltas"]
    require(type(values) is list and len(values) == rotations,
            "Expected complete seven-power rotation deltas")
    result = rotation_interval(values)
    require(all(math.isclose(result[key], overall[key], rel_tol=1e-10, abs_tol=1e-12)
                for key in ("mean_delta", "standard_error")), "Native rotation statistics differ")
    return result


def preserve(paths, directory, phase="EVALUATE"):
    existing = [path for path in paths if path.exists()]
    if existing:
        directory.mkdir(parents=True)
        for path in existing:
            require(not path.is_symlink(), "Symlinked incomplete evaluation artifact")
            path.rename(directory / path.name)
        print(f"[{phase}] Preserved incomplete attempt: {directory}", flush=True)


def match_statistics(native, settings, controlled):
    statistics = rotation_summary(native["overall"], settings.rotations)
    low, high = statistics["rotation_t_interval_95"]
    evidence = ("POSITIVE_TRAINING_EFFECT" if low > 0 else
                "NEGATIVE_TRAINING_EFFECT" if high < 0 else "INCONCLUSIVE") if controlled else (
                "POSITIVE_VS_INCUMBENT" if low > 0 else "INCONCLUSIVE_OR_NEGATIVE")
    result = {**statistics, "evidence": "DEVELOPMENT_ONLY" if settings.development else evidence}
    if controlled:
        result.update({
            "overall": native["overall"],
            "by_power": {power: {**summary, **rotation_summary(summary, settings.rotations)}
                         for power, summary in native["by_power"].items()},
            "by_power_intervals": "EXPLORATORY_UNADJUSTED_FOR_MULTIPLE_COMPARISONS",
            "endings": native["endings"], "score_semantics": native["score_semantics"],
        })
    return result


def comparison_seeds(match, plan, settings):
    path = match.parent / "seed-reservation.json"
    saved = read_json(path)
    require(saved["source_run_id"] == plan["run_id"]
            and saved["ledger"] == plan["seeds"]["ledger"]
            and saved["count"] == settings.rotations * 7
            and int(saved["first"]) > int(plan["seeds"]["last"])
            and int(saved["last"]) == int(saved["first"]) + saved["count"] - 1,
            "Comparison seed reservation differs")
    return saved, receipt(path)


def evaluate(run, *, controlled=False):
    run = Path(run).absolute()
    stage = "comparison" if controlled else "evaluation"
    phase = "COMPARE" if controlled else "EVALUATE"
    kind = "LEARNER_SNAPSHOTS" if controlled else "POLICY_VALUE"
    result_path = run / f"{stage}.json"
    container = run / stage
    with locked(run / ".run.lock"):
        plan, settings = load(run)
        initial, initial_meta = snapshot_path(run, 0)
        candidate, candidate_meta = snapshot_path(run, settings.rounds)
        protocol = receipt(run / "protocol.json")["sha256"]
        common = {
            "schema": SCHEMA, "protocol_sha256": protocol, "checkpoint_round": settings.rounds,
            "candidate_snapshot": receipt(candidate / "snapshot.json"),
            "incumbent_policy": receipt(run / "assets/incumbent/policy-java/model.bin"),
            "incumbent_value": receipt(run / "assets/incumbent/value.bin"),
            "incumbent_updated": False, "promotion_performed": False, "evaluation_archives_used_for_training": False,
            "game_ender": settings.game_ender,
        }
        if controlled:
            common.update({
                "initial_snapshot": receipt(initial / "snapshot.json"),
                "comparison": kind, "reference_role": "INITIAL_SNAPSHOT",
                "candidate_role": "FINAL_SNAPSHOT", "opponents": "SIX_FROZEN_INCUMBENT_AGENTS",
            })
        if result_path.is_file():
            result = read_json(result_path)
            require(all(result[name] == value for name, value in common.items()),
                    "Evaluation differs from its frozen challenger or protocol")
            if result["state"] == "COMPLETED":
                match = relative_file(run, result["match"])
                require(completed(container) == match / "plan.json"
                        and receipt(match / "manifest.json") == result["manifest"], "Evaluation manifest changed")
                if controlled:
                    seeds, pin = comparison_seeds(match, plan, settings)
                    require(result["seed_reservation"] == pin
                            and read_json(match / "plan.json")["first_pair_seed"] == seeds["first"],
                            "Comparison seed receipt changed")
                log = attempt(run / f"{stage}-readback") / "process.log"
                process(java_command(run, plan) + ["_app.PolicyMatchApp", "--verify", match],
                        log, run, f"{phase} READBACK")
                native = read_json(match / "manifest.json")
                statistics = match_statistics(native, settings, controlled)
                require(native["comparison"] == kind
                        and result["games"] == native["games"] == settings.rotations * 14
                        and all(result[name] == value for name, value in statistics.items()),
                        "Published evaluation statistics changed")
            else:
                require(result["state"] == "SKIPPED_NO_TRAINED_CHANGE" and result["games"] == 0
                        and result["evidence"] == "NO_TRAINED_PARAMETER_CHANGE"
                        and (controlled or settings.adjustment_policy_sha256 is None)
                        and initial_meta["inference_identities"] == candidate_meta["inference_identities"],
                        "Invalid unchanged-parameter skip")
            return result
        if (candidate_meta["inference_identities"] == initial_meta["inference_identities"]
                and (controlled or settings.adjustment_policy_sha256 is None)):
            result = {**common, "state": "SKIPPED_NO_TRAINED_CHANGE", "games": 0,
                      "evidence": "NO_TRAINED_PARAMETER_CHANGE"}
            write_json(result_path, result)
            write_json(run / "status.json", status(run, plan), replace=True)
            print(f"[{phase}] Skipped: both networks retain their initial inference parameters.", flush=True)
            return result
        prepared = completed(container)
        if prepared is None:
            work = attempt(container)
            match = work / "match"
            if controlled:
                seeds = reserve_seeds(plan["seeds"]["ledger"], str(uuid.uuid4()), settings.rotations * 7)
                write_json(work / "seed-reservation.json", {**seeds, "source_run_id": plan["run_id"]})
        else:
            match = prepared.parent
        first_seed = plan["evaluation"]["first_seed"]
        if controlled:
            seeds, seed_pin = comparison_seeds(match, plan, settings)
            first_seed = seeds["first"]
        arguments = [
            run / "assets/incumbent/value.bin", candidate / "value-java/model.bin",
            run / "assets/anchor.bin", run / "assets/incumbent/policy-java/model.bin",
            candidate / "policy-java/model.bin", settings.ending_argument, settings.candidates,
            settings.evaluation_iterations, first_seed, settings.rotations, match,
        ]
        if controlled:
            arguments.extend([initial / "value-java/model.bin", initial / "policy-java/model.bin"])
        if settings.adjustment_policy_sha256 is not None:
            arguments.extend(["--adjustments", run / "assets/adjustment-policy.json",
                              run / "assets/adjustment-policy.json" if controlled else "uniform"])
        java = java_command(run, plan)
        if prepared is None:
            process(java + ["_app.LearningMatchApp", "--prepare-comparison" if controlled else "--prepare", *arguments],
                    work / "prepare.log", run, f"{phase} PLAN")
            publish(container, match / "plan.json")
        match_plan = read_json(match / "plan.json")
        require(("game_ender" in match_plan) != ("last_year" in match_plan),
                "Evaluation ending contract is missing or ambiguous")
        ending = (match_plan["game_ender"] if "game_ender" in match_plan
                  else ending_specification(match_plan["last_year"]))
        require(match_plan["comparison"] == kind and match_plan["evaluation_only"] is True
                and match_plan["first_pair_seed"] == first_seed
                and ending == settings.game_ender and match_plan["rotations"] == settings.rotations,
                "Evaluation schedule differs")
        seats = [
            ("opponent" if controlled else "reference",
             run / "assets/incumbent/policy-java/model.bin", run / "assets/incumbent/value.bin"),
            ("candidate", candidate / "policy-java/model.bin", candidate / "value-java/model.bin"),
        ]
        if controlled:
            seats.append(("reference", initial / "policy-java/model.bin", initial / "value-java/model.bin"))
        for role, policy_path, value_path in seats:
            seat = match_plan[role + "_seat"]
            require(seat["candidate_limit"] == settings.candidates
                    and seat["iterations"] == settings.evaluation_iterations
                    and seat["movement_models"]["gru"] == receipt(policy_path)["sha256"]
                    and seat["movement_models"]["anchor"] == receipt(run / "assets/anchor.bin")["sha256"]
                    and seat["value_model"]["model_sha256"] == receipt(value_path)["sha256"],
                    "Evaluation models or budgets changed")
            expected_adjustment = settings.adjustment_policy_sha256 if (
                role == "candidate" or controlled and role == "reference") else None
            require(seat.get("adjustment_policy", {}).get("sha256") == expected_adjustment,
                    "Evaluation adjustment policy or frozen opponent changed")
        plan_hash = receipt(match / "plan.json")["sha256"]

        def pair(index, stop):
            worker = match / "workers" / f"pair-{index:05d}"
            marker = completed(worker)
            if marker is None:
                preserve([worker, *(match / "archives" / f"pair-{index:05d}-{side}"
                                   for side in ("reference", "candidate"))],
                         match / "abandoned" / f"pair-{index:05d}-{uuid.uuid4().hex}", phase)
                worker.mkdir()
                process(java + ["_app.LearningMatchApp", "--pair-comparison" if controlled else "--pair",
                                index, plan_hash, *arguments],
                        worker / "process.log", run, f"PAIR {index + 1}/{settings.rotations * 7}", stop)
                report = read_json(worker / "pair.json")
                require(report["complete"] is True and report["pair"] == index
                        and report["plan_sha256"] == plan_hash and len(report["games"]) == 2,
                        "Incomplete paired result")
                publish(worker, worker / "pair.json")
            return index

        parallel(list(range(settings.rotations * 7)), settings.workers, pair, phase=phase, unit="pairs")
        load(run)
        if not (match / "manifest.json").exists():
            preserve([match / "games.jsonl", match / "manifest.pending"],
                     match / "abandoned" / f"finish-{uuid.uuid4().hex}", phase)
        finish = attempt(run / f"{stage}-finish")
        process(java + ["_app.LearningMatchApp", "--finish", match],
                finish / "process.log", run, f"{phase} READBACK")
        report = read_json(match / "manifest.json")
        require(report["complete"] is True and report["comparison"] == kind
                and report["games"] == settings.rotations * 14 and report["evaluation_only"] is True,
                "Missing completed evaluation")
        statistics = match_statistics(report, settings, controlled)
        result = {**common, "state": "COMPLETED", "games": report["games"], **statistics,
                  "match": match.relative_to(run).as_posix(), "manifest": receipt(match / "manifest.json")}
        if controlled:
            require(comparison_seeds(match, plan, settings)[1] == seed_pin, "Comparison seed receipt changed")
            result["seed_reservation"] = seed_pin
        write_json(result_path, result)
        write_json(run / "status.json", status(run, plan), replace=True)
        print(f"[{phase}] {result['evidence']}; report: {result_path}", flush=True)
        return result