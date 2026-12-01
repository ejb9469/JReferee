"""One frozen challenger, fresh paired games, and rotation-level uncertainty."""

import math
from pathlib import Path
import uuid

from neural.self_play_cache import require
from .artifacts import locked, read_json, receipt, relative_file, write_json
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


def rotation_summary(overall, rotations):
    values = overall["rotation_deltas"]
    require(type(values) is list and len(values) == rotations and 2 <= rotations <= 32
            and all(type(value) in (int, float) and math.isfinite(value) and -1 <= value <= 1 for value in values),
            "Expected complete seven-power rotation deltas")
    mean = math.fsum(values) / rotations
    error = math.sqrt(math.fsum((value - mean) ** 2 for value in values) / (rotations - 1) / rotations)
    require(math.isclose(mean, overall["mean_delta"], rel_tol=1e-10, abs_tol=1e-12)
            and math.isclose(error, overall["standard_error"], rel_tol=1e-10, abs_tol=1e-12),
            "Native rotation statistics differ")
    margin = T_975[rotations - 2] * error
    return {"mean_delta": mean, "standard_error": error,
            "rotation_t_interval_95": [mean - margin, mean + margin]}


def preserve(paths, directory):
    existing = [path for path in paths if path.exists()]
    if existing:
        directory.mkdir(parents=True)
        for path in existing:
            require(not path.is_symlink(), "Symlinked incomplete evaluation artifact")
            path.rename(directory / path.name)
        print(f"[EVALUATE] Preserved incomplete attempt: {directory}", flush=True)


def evaluate(run):
    run = Path(run).absolute()
    with locked(run / ".run.lock"):
        plan, settings = load(run)
        if (run / "evaluation.json").is_file():
            result = read_json(run / "evaluation.json")
            candidate, candidate_meta = snapshot_path(run, settings.rounds)
            require(result["schema"] == SCHEMA
                    and result["protocol_sha256"] == receipt(run / "protocol.json")["sha256"]
                    and result["candidate_snapshot"] == receipt(candidate / "snapshot.json")
                    and result["checkpoint_round"] == settings.rounds
                    and result["incumbent_policy"] == receipt(run / "assets/incumbent/policy-java/model.bin")
                    and result["incumbent_value"] == receipt(run / "assets/incumbent/value.bin")
                    and result["incumbent_updated"] is False and result["promotion_performed"] is False
                    and result["evaluation_archives_used_for_training"] is False
                    and result["game_ender"] == settings.game_ender,
                    "Evaluation differs from its frozen challenger or protocol")
            if result["state"] == "COMPLETED":
                match = relative_file(run, result["match"])
                require(completed(run / "evaluation") == match / "plan.json"
                        and receipt(match / "manifest.json") == result["manifest"], "Evaluation manifest changed")
                log = attempt(run / "evaluation-readback") / "process.log"
                process(java_command(run, plan) + ["_app.PolicyMatchApp", "--verify", match],
                        log, run, "EVALUATION READBACK")
                native = read_json(match / "manifest.json")
                statistics = rotation_summary(native["overall"], settings.rotations)
                evidence = ("DEVELOPMENT_ONLY" if settings.development else
                            "POSITIVE_VS_INCUMBENT" if statistics["rotation_t_interval_95"][0] > 0
                            else "INCONCLUSIVE_OR_NEGATIVE")
                require(result["games"] == native["games"] == settings.rotations * 14
                        and all(result[name] == value for name, value in statistics.items())
                        and result["evidence"] == evidence, "Published evaluation statistics changed")
            else:
                _, initial_meta = snapshot_path(run, 0)
                require(result["state"] == "SKIPPED_NO_TRAINED_CHANGE" and result["games"] == 0
                        and result["evidence"] == "NO_TRAINED_PARAMETER_CHANGE"
                        and initial_meta["inference_identities"] == candidate_meta["inference_identities"],
                        "Invalid unchanged-parameter skip")
            return result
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
        if candidate_meta["inference_identities"] == initial_meta["inference_identities"]:
            result = {**common, "state": "SKIPPED_NO_TRAINED_CHANGE", "games": 0,
                      "evidence": "NO_TRAINED_PARAMETER_CHANGE"}
            write_json(run / "evaluation.json", result)
            write_json(run / "status.json", status(run, plan), replace=True)
            print("[EVALUATE] Skipped: both networks retain their initial inference parameters.", flush=True)
            return result
        container = run / "evaluation"
        prepared = completed(container)
        if prepared is None:
            work = attempt(container)
            match = work / "match"
        else:
            match = prepared.parent
        arguments = [
            run / "assets/incumbent/value.bin", candidate / "value-java/model.bin",
            run / "assets/anchor.bin", run / "assets/incumbent/policy-java/model.bin",
            candidate / "policy-java/model.bin", settings.ending_argument, settings.candidates,
            settings.evaluation_iterations, plan["evaluation"]["first_seed"], settings.rotations, match,
        ]
        java = java_command(run, plan)
        if prepared is None:
            process(java + ["_app.LearningMatchApp", "--prepare", *arguments],
                    work / "prepare.log", run, "EVALUATION PLAN")
            publish(container, match / "plan.json")
        match_plan = read_json(match / "plan.json")
        require(("game_ender" in match_plan) != ("last_year" in match_plan),
                "Evaluation ending contract is missing or ambiguous")
        ending = (match_plan["game_ender"] if "game_ender" in match_plan
                  else ending_specification(match_plan["last_year"]))
        require(match_plan["comparison"] == "POLICY_VALUE" and match_plan["evaluation_only"] is True
                and match_plan["first_pair_seed"] == plan["evaluation"]["first_seed"]
                and ending == settings.game_ender and match_plan["rotations"] == settings.rotations,
                "Evaluation schedule differs")
        for role, policy_path, value_path in (
            ("reference", run / "assets/incumbent/policy-java/model.bin", run / "assets/incumbent/value.bin"),
            ("candidate", candidate / "policy-java/model.bin", candidate / "value-java/model.bin"),
        ):
            seat = match_plan[role + "_seat"]
            require(seat["candidate_limit"] == settings.candidates
                    and seat["iterations"] == settings.evaluation_iterations
                    and seat["movement_models"]["gru"] == receipt(policy_path)["sha256"]
                    and seat["movement_models"]["anchor"] == receipt(run / "assets/anchor.bin")["sha256"]
                    and seat["value_model"]["model_sha256"] == receipt(value_path)["sha256"],
                    "Evaluation models or budgets changed")
        plan_hash = receipt(match / "plan.json")["sha256"]

        def pair(index, stop):
            worker = match / "workers" / f"pair-{index:05d}"
            marker = completed(worker)
            if marker is None:
                preserve([worker, *(match / "archives" / f"pair-{index:05d}-{side}"
                                   for side in ("reference", "candidate"))],
                         match / "abandoned" / f"pair-{index:05d}-{uuid.uuid4().hex}")
                worker.mkdir()
                process(java + ["_app.LearningMatchApp", "--pair", index, plan_hash, *arguments],
                        worker / "process.log", run, f"PAIR {index + 1}/{settings.rotations * 7}", stop)
                report = read_json(worker / "pair.json")
                require(report["complete"] is True and report["pair"] == index
                        and report["plan_sha256"] == plan_hash and len(report["games"]) == 2,
                        "Incomplete paired result")
                publish(worker, worker / "pair.json")
            return index

        parallel(list(range(settings.rotations * 7)), settings.workers, pair, phase="EVALUATE", unit="pairs")
        load(run)
        if not (match / "manifest.json").exists():
            preserve([match / "games.jsonl", match / "manifest.pending"],
                     match / "abandoned" / f"finish-{uuid.uuid4().hex}")
        finish = attempt(run / "evaluation-finish")
        process(java + ["_app.LearningMatchApp", "--finish", match],
                finish / "process.log", run, "EVALUATION READBACK")
        report = read_json(match / "manifest.json")
        require(report["complete"] is True and report["comparison"] == "POLICY_VALUE"
                and report["games"] == settings.rotations * 14 and report["evaluation_only"] is True,
                "Missing completed evaluation")
        statistics = rotation_summary(report["overall"], settings.rotations)
        result = {**common, "state": "COMPLETED", "games": report["games"], **statistics,
                  "evidence": "POSITIVE_VS_INCUMBENT" if statistics["rotation_t_interval_95"][0] > 0
                  else "INCONCLUSIVE_OR_NEGATIVE",
                  "match": match.relative_to(run).as_posix(), "manifest": receipt(match / "manifest.json")}
        if settings.development:
            result["evidence"] = "DEVELOPMENT_ONLY"
        write_json(run / "evaluation.json", result)
        write_json(run / "status.json", status(run, plan), replace=True)
        print(f"[EVALUATE] {result['evidence']}; report: {run / 'evaluation.json'}", flush=True)
        return result