"""Compare movement-root candidate breadth with frozen models and auxiliary budgets."""

import argparse
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import re
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--iteration-match", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=12)
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/candidate_match.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

from neural.self_play_cache import SEED_POWERS, integer, require
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.experiment import attempt, completed, java_command, load, publish, snapshot_path, status
from training.runtime import jdk, parallel, process


SCHEMA = "jreferee-search-candidate-playing-strength-v1"
PRIOR_SCHEMA = "jreferee-search-iteration-playing-strength-v1"
APP = "_app.LearningCandidateMatchApp"
JAVA = "src/_app/LearningCandidateMatchApp.java"
ARMS = ("BASE", "MORE")
HELPERS = ("iteration_match.py", "teacher_rescore.py", "learning_rate_validate.py", "evaluation.py")
ARCHIVE = ("manifest.json", "run.json", "phases.jsonl", "outcome.json")
PAYLOADS = ("transitions.jsonl", "history.json")
SELECTION = "OPENING_FIRST_LAST_MOVEMENTS_AND_FIRST_RETREAT_ADJUSTMENT"
DISPATCH = "MORE_ONLY_FOR_FOCAL_MOVEMENT_ROOTS"
MODELS = {"anchor": "anchor.bin", "policy": "policy/model.bin", "value": "value/model.bin",
          "opponent_policy": "opponent_policy.bin", "opponent_value": "opponent_value.bin"}


def module_file(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    require(spec is not None and spec.loader is not None, f"Cannot import helper: {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def match_seeds(source_hash, identities, candidates, iterations, rotations, reservations, excluded):
    integer(rotations, 2, 32, "rotations")
    prefix = "\n".join((SCHEMA, source_hash, identities["policy"], identities["value"],
                        str(candidates["BASE"]), str(candidates["MORE"]), str(iterations)))
    seeds = [str((1 << 62) | (int.from_bytes(hashlib.sha256(f"{prefix}\n{i}".encode("ascii")).digest()[:8], "big")
                             & ((1 << 62) - 1))) for i in range(rotations * 7)]
    require(len(set(seeds)) == len(seeds) and not set(seeds).intersection(excluded), "Duplicate or previously used seed")
    require(all(not int(row["first"]) <= int(seed) <= int(row["last"])
                for seed in seeds for row in reservations), "Candidate seed overlaps a ledger reservation")
    return seeds


def verify_files(root, files):
    require(all(receipt(relative_file(root, name)) == pin for name, pin in files.items()),
            f"Published artifact changed: {root}")


def check_native(path, expected, probe):
    row = read_json(path)
    require(row["schema"] == ("jreferee-candidate-probe-v1" if probe else "jreferee-candidate-match-pair-v1")
            and row["complete"] is True and row["evaluation_only"] is True and row["phase_dispatch"] == DISPATCH
            and all(row[name] == expected[name] for name in ("protocol_sha256", "pair", "power", "game_seed"))
            and row["rotation"] == expected["pair"] // 7
            and row["request"] == receipt(path.parent.parent / "request.json")
            and read_json(path.parent.parent / "request.json") == expected, "Native request or assignment differs")
    seats = row["seat_contract"]
    require(set(seats) == set(ARMS), "Missing native arm")
    for arm in ARMS:
        require(set(seats[arm]) == set(SEED_POWERS), "Missing native seat")
        for power, seat in seats[arm].items():
            focal = power == expected["power"]
            require(seat["movement_models"]["anchor"] == expected["anchor"]["sha256"]
                    and seat["movement_models"]["gru"] == expected["policy" if focal else "opponent_policy"]["sha256"]
                    and seat["value_model"]["model_sha256"] == expected["value" if focal else "opponent_value"]["sha256"]
                    and all(seat[name] == value for name, value in {
                        "method": "DIL_PIKL", "candidate_limit": expected["candidates"][arm if focal else "BASE"],
                        "iterations": expected["iterations"], "rollout_count": 1, "rollout_limit": expected["auxiliary_candidates"],
                        "configured_output": "AVERAGE", "root_generator": "COHERENT_GRU_HYBRID", "rollout_generator": "UNIFORM",
                    }.items()), "Native model, generator or budget differs")
            require({k: v for k, v in seat.items() if k != "candidate_limit"}
                    == {k: v for k, v in seats["BASE"][power].items() if k != "candidate_limit"},
                    "Arms differ beyond focal movement candidates")
            if focal:
                require(seat["evaluator"] == "BOOTSTRAP_NEXT_MOVEMENT_UNIFORM_AUXILIARY", "Focal evaluator differs")
    if probe:
        require(row["archive"] == expected["archive"], "Native probe archive differs")
    else:
        require(row["replay_verified"] is True and row["nonmovement_reproduced"] is True
                and row["arm_order"] == list(ARMS if expected["pair"] % 2 == 0 else ARMS[::-1])
                and set(row["files"]) == {f"{arm}/{name}" for arm in ARMS for name in PAYLOADS},
                "Native replay or payload boundary differs")
        verify_files(path.parent, row["files"])
        require([game["arm"] for game in row["games"]] == list(ARMS), "Missing paired outcome")
        for game in row["games"]:
            centers = game["center_counts"]
            require(set(centers) == set(SEED_POWERS) and all(type(x) is int and 0 <= x <= 34 for x in centers.values())
                    and 1 <= sum(centers.values()) <= 34, "Invalid center counts")
            winners = [power for power, count in centers.items() if count >= 18]
            winner = winners[0] if winners else None
            score = float(winner == expected["power"]) if winner else centers[expected["power"]] ** 2 / sum(x*x for x in centers.values())
            require(game["winner"] == winner and (game["termination"] == "SOLO") == bool(winners)
                    and math.isclose(game["focal_sos"], score, rel_tol=0, abs_tol=1e-12), "Outcome and centers disagree")
    return row


def probe_summary(probes, protocol):
    require(len(probes) == 14, "Expected two complete probe rotations")
    movements, auxiliary, pool_rows, openings = [], [], [], []
    for index, probe in enumerate(probes):
        require(probe["pair"] == index and probe["power"] == SEED_POWERS[index % 7]
                and probe["selection"] == SELECTION and probe["phase_dispatch"] == DISPATCH
                and probe["tolerance"] == 1e-12 and all(probe[name] is True for name in
                    ("source_replay_verified", "baseline_reproduced", "nonmovement_reproduced", "shared_priors_identical")),
                "Incomplete candidate probe")
        selected = [pos["phase_index"] for pos in probe["positions"]]
        require(2 <= len(selected) <= 5 and selected[0] == 0 and selected == sorted(set(selected)), "Invalid probe selection")
        require(2 <= sum(pos["movement"] is True for pos in probe["positions"]) <= 3, "Missing movement probes")
        for pos in probe["positions"]:
            movement = pos["movement"]
            require(type(movement) is bool and movement == (pos["state"]["moment"]["phase"] in ("SPRING_MOVEMENT", "FALL_MOVEMENT"))
                    and type(pos["source_max_error"]) in (int, float) and 0 <= pos["source_max_error"] <= 1e-12,
                    "Probe phase or baseline reproduction differs")
            coverage = set(pos["state"]["alive_powers"]) if movement else {probe["power"]}
            require(set(pos["pools"]) == coverage and probe["power"] in coverage, "Probe pool coverage differs")
            for power, pair in pos["pools"].items():
                require(set(pair) == {"base", "more"}, "Missing probe pool")
                for arm in ARMS:
                    pool = pair[arm.lower()]
                    ids, priors, sources = pool["action_ids"], pool["log_priors"], pool["sources"]
                    limit = protocol["candidates"][arm if movement else "BASE"]
                    require(1 <= len(ids) <= limit and len(set(ids)) == len(ids) and len(ids) == len(priors) == len(sources)
                            and all(re.fullmatch("[0-9a-f]{64}", value) for value in ids)
                            and all(value == "-Infinity" or type(value) in (int, float) and math.isfinite(value) and value <= 0 for value in priors)
                            and set(sources).issubset({"POLICY", "POLICY_SAMPLE", "BEAM_SEARCH", "HEURISTIC", "EXPLORATION"}),
                            "Invalid candidate identities, sources or priors")
                a, b = pair["base"], pair["more"]
                shared = set(a["action_ids"]).intersection(b["action_ids"])
                require(all(a["log_priors"][a["action_ids"].index(key)] == b["log_priors"][b["action_ids"].index(key)]
                            for key in shared), "Shared anchor prior changed")
                if movement:
                    pool_rows.append((len(a["action_ids"]), len(b["action_ids"]), len(shared)))
                else:
                    require(a == b, "Nonmovement candidates changed")
            focal = pos["pools"][probe["power"]]
            policies = {}
            for arm in ARMS:
                name = arm.lower()
                ids, policy, trace = focal[name]["action_ids"], pos[name + "_policy"], pos[name + "_trace"]
                require(len(ids) == len(policy) and all(type(x) in (int, float) and math.isfinite(x) and 0 <= x <= 1 for x in policy)
                        and math.isclose(math.fsum(policy), 1, rel_tol=0, abs_tol=1e-12), "Invalid probe probabilities")
                seat = probe["seat_contract"][arm if movement else "BASE"][probe["power"]]
                encoded = json.dumps(seat, sort_keys=True, separators=(",", ":")).encode("utf-8")
                require(trace["settings_sha256"] == hashlib.sha256(encoded).hexdigest()
                        and trace["candidate_limit"] == protocol["candidates"][arm if movement else "BASE"]
                        and trace["iterations"] == protocol["iterations"]
                        and trace["auxiliary_candidates"] == protocol["auxiliary_candidates"]
                        and trace["samples_per_candidate"] == (protocol["iterations"] if movement else None)
                        and trace["profile"] == (("OPENING" if pos["phase_index"] == 0 else "STANDARD") if movement else None)
                        and trace["pool_counts"] == {power: len(pair[name]["action_ids"]) for power, pair in pos["pools"].items()},
                        "Probe deployment budget or conditioning differs")
                integer(trace["selected_index"], 0, len(ids) - 1, "selected action")
                chosen = trace["selected_index"]
                require(trace["selected_action"] == ids[chosen] and trace["selected_probability"] == policy[chosen] > 0,
                        "Probe selection differs")
                policies[name] = dict(zip(ids, policy))
            a, b = policies["base"], policies["more"]
            tv = math.fsum(abs(a.get(key, 0) - b.get(key, 0)) for key in a.keys() | b.keys()) / 2
            new_mass = math.fsum(value for key, value in b.items() if key not in a)
            changed = pos["base_trace"]["selected_action"] != pos["more_trace"]["selected_action"]
            require(math.isclose(pos["policy_tv"], tv, rel_tol=0, abs_tol=1e-12)
                    and math.isclose(pos["new_action_probability"], new_mass, rel_tol=0, abs_tol=1e-12)
                    and pos["selected_action_changed"] is changed
                    and all(pos["base_trace"][key] == pos["more_trace"][key]
                            for key in ("search_seed", "rollout_seed", "selection_seed")), "Probe sensitivity statistics differ")
            if movement:
                movements.append(pos)
                if pos["phase_index"] == 0:
                    require(len(b) > len(a), "Opening candidate pool did not expand")
                    openings.append(pos)
            else:
                require(pos["base_trace"] == pos["more_trace"] and a == b, "Nonmovement action changed")
                auxiliary.append(pos)
    require(len(openings) == 14 and auxiliary, "Missing opening expansion or nonmovement evidence")
    return {"archives": 14, "movement_positions": len(movements), "nonmovement_positions": len(auxiliary),
            "pools_checked": len(pool_rows), "expanded_pools": sum(b > a for a, b, _ in pool_rows),
            "shrunk_pools": sum(b < a for a, b, _ in pool_rows),
            "base_candidates": sum(a for a, _, _ in pool_rows), "more_candidates": sum(b for _, b, _ in pool_rows),
            "retained_candidates": sum(shared for _, _, shared in pool_rows),
            "baseline_max_error": max(pos["source_max_error"] for pos in movements + auxiliary),
            "mean_policy_tv": math.fsum(pos["policy_tv"] for pos in movements) / len(movements),
            "mean_new_action_probability": math.fsum(pos["new_action_probability"] for pos in movements) / len(movements),
            "selected_action_changes": sum(pos["selected_action_changed"] for pos in movements),
            "new_selected_actions": sum(pos["more_trace"]["selected_action"] not in
                pos["pools"][probe["power"]]["base"]["action_ids"] for probe in probes for pos in probe["positions"] if pos["movement"]),
            "opening_expansion_verified": True, "nonmovement_reproduced": True, "shared_priors_identical": True}


def check_setup(output, protocol):
    marker = completed(output / "setup")
    require(marker is not None, "Missing published setup")
    row = read_json(marker)
    require(row["schema"] == SCHEMA and row["protocol"] == receipt(output / "protocol.json") and row["java_parity_verified"] is True,
            "Saved setup differs")
    require({p.relative_to(marker.parent).as_posix() for p in marker.parent.rglob("*") if p.is_file() or p.is_symlink()}
            == {*row["files"], "setup.json"}, "Saved setup file set changed")
    verify_files(marker.parent, row["files"])
    verify_files(marker.parent, {name: {k: pin[k] for k in ("bytes", "sha256")} for name, pin in protocol["copies"].items()})
    return marker.parent, row


def prepare(output, protocol, command):
    if completed(output / "setup") is None:
        require(completed(output) is None, "Published experiment has no setup")
        work = attempt(output / "setup")
        for name, pin in protocol["copies"].items():
            target = relative_file(work, name)
            target.parent.mkdir(parents=True, exist_ok=True)
            require(freeze(pin["file"], target) == {k: pin[k] for k in ("bytes", "sha256")}, "Model changed during copy")
        classes, empty = work / "classes", work / "empty-sourcepath"
        classes.mkdir()
        empty.mkdir()
        process([protocol["compiler"]["file"], "--release", "25", "-encoding", "UTF-8", "-classpath", command[-1],
                 "-sourcepath", empty, "-implicit:none", "-d", classes, output / "runner" / JAVA],
                work / "compile.log", output, "CANDIDATE BUILD")
        for name, app, extra in (("policy", "testing.selfcheck.GruPolicySelfCheck", [work / "anchor.bin"]),
                                 ("value", "testing.selfcheck.NeuralValueParitySelfCheck", [])):
            process(command + [app, work / name, *extra], work / f"{name}-parity.log", output, name.upper() + " PARITY")
        files = {p.relative_to(work).as_posix(): receipt(p) for p in sorted(work.rglob("*")) if p.is_file()}
        write_json(work / "setup.json", {"schema": SCHEMA, "protocol": receipt(output / "protocol.json"),
                                       "java_parity_verified": True, "files": files})
        publish(output / "setup", work / "setup.json")
    return check_setup(output, protocol)


def run(source, iteration_match, output, workers=12, resume=False):
    source, iteration_match, output = (Path(p).absolute() for p in (source, iteration_match, output))
    integer(workers, 1, 12, "workers")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(path).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for path in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute candidate_match.py by file path to use the frozen packages")
    preliminary = read_json(relative_file(iteration_match, "result.json"))
    require(preliminary["schema"] == PRIOR_SCHEMA, "Expected the completed iteration comparison")
    for root in {source, iteration_match, *(Path(p).parent for p in preliminary["input_receipts"] if Path(p).name == "result.json")}:
        a, b = root.resolve(), output.resolve()
        require(a != b and a not in b.parents and b not in a.parents, "Use an output outside all inputs")
    relative_file(output, "protocol.json")
    require(output.parent.is_dir() and (output.is_dir() if resume else not output.exists()), "Use a new output directory, or --resume")
    if resume:
        require((output / "protocol.json").is_file() and receipt(output / ".run.lock")["bytes"] == 1,
                "No sealed protocol; preserve this output and use a new directory")
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "Source campaign is incomplete")
        java, compiler = jdk(Path(plan["java"]).parent.parent)
        require(java == plan["java"], "Java identity changed")
        if not resume:
            output.mkdir()
        with locked(output / ".run.lock"):
            runner = output / "runner"
            origins = {"training/candidate_match.py": Path(__file__), JAVA: Path(__file__).parents[1] / JAVA}
            origins.update({f"training/{name}": relative_file(iteration_match, f"runner/training/{name}") for name in HELPERS})
            runner_pins = {}
            for name, origin in origins.items():
                pin = receipt(origin)
                require(Path(name).name not in HELPERS or pin == preliminary["runner"][name], "Archived helper changed")
                if not resume:
                    (runner / name).parent.mkdir(parents=True, exist_ok=True)
                    freeze(origin, runner / name)
                require(receipt(runner / name) == pin, "Experiment runner or helper changed")
                runner_pins[name] = pin
            previous, helper, ledger_helper, statistics = [
                module_file(runner / "training" / name, "training.candidate_" + name[:-3]) for name in HELPERS]
            pins = {}
            source_pin = helper.remember(source / "protocol.json", pins)
            require(completed(iteration_match) == iteration_match / "result.json", "Previous comparison is unpublished")
            helper.remember(iteration_match / "complete.json", pins)
            prior = helper.completed(iteration_match, PRIOR_SCHEMA, source_pin, pins)
            require(prior == preliminary and prior["source_run"] == str(source) and prior["source_settings"] == plan["settings"]
                    and prior["source_round"] == settings.rounds and prior["parent_round"] == settings.rounds - 1
                    and prior["iterations"] == {"BASE": settings.evaluation_iterations, "MORE": settings.evaluation_iterations * 4}
                    and prior["candidates"] == settings.candidates == settings.auxiliary_candidates
                    and prior["game_ender"] == settings.game_ender and prior["replay_verified"] is True
                    and prior["candidate_pools_verified"] is True and prior["java_parity_verified"] is True
                    and all(prior[name] is False for name in ("training_performed", "promotion_performed", "checkpoint_selection_performed")),
                    "Prior experiment boundary differs")
            reconciled = previous.summarize([row["result"] for row in prior["pairs"]], prior["seeds"], statistics.rotation_interval)
            require(all(prior[name] == reconciled[name] for name in ("arms", "comparison", "by_power"))
                    and previous.probe_summary([row["result"] for row in prior["probes"]], prior) == prior["probe_summary"],
                    "Prior report statistics differ")
            parent, metadata = snapshot_path(source, settings.rounds - 1)
            helper.remember(parent / "snapshot.json", pins)
            identities = metadata["inference_identities"]
            require(prior["common_models"] == identities, "Pre-update model identities differ")
            copies = prior["copies"]
            assets = {"anchor.bin": "assets/anchor.bin", "opponent_policy.bin": "assets/incumbent/policy-java/model.bin",
                      "opponent_value.bin": "assets/incumbent/value.bin"}
            require(set(copies) == {*assets, *(f"{kind}/{name}" for kind in ("policy", "value")
                                               for name in ("model.bin", "export.json", "parity.bin"))},
                    "Unexpected frozen model file set")
            for name, pin in copies.items():
                if name.startswith(("policy/", "value/")):
                    kind, file = name.split("/")
                    path = relative_file(parent, f"{kind}-java/{file}")
                    require(str(path) == pin["file"] and metadata["files"][f"{kind}-java/{file}"] ==
                            {k: pin[k] for k in ("bytes", "sha256")}, "Prior model copy differs")
                else:
                    require(str(relative_file(source, assets[name])) == pin["file"], "Prior opponent or anchor path differs")
                helper.remember(Path(pin["file"]), pins, {k: pin[k] for k in ("bytes", "sha256")})
            probes = []
            for index, wrapper in enumerate(prior["pairs"][:14]):
                pair = wrapper["result"]
                require(pair["pair"] == index and pair["power"] == SEED_POWERS[index % 7]
                        and pair["game_seed"] == prior["seeds"][index], "Probe assignment differs")
                game = next(game for game in pair["games"] if game["arm"] == "BASE")
                directory = relative_file(iteration_match, wrapper["directory"] + "/BASE")
                files = {name: helper.remember(directory / name, pins,
                    prior["artifacts"][directory.relative_to(iteration_match).as_posix() + "/" + name]) for name in ARCHIVE}
                header = read_json(directory / "run.json")
                probes.append({"pair": index, "power": pair["power"], "game_seed": pair["game_seed"],
                               "archive": {"directory": str(directory), "files": files, "game_id": header["game_id"],
                                           **{name: game[name] for name in ("archive_sha256", "logical_key")}}})
            require(len(probes) == 14, "Missing two complete baseline rotations")
            ledger = Path(plan["seeds"]["ledger"]).absolute()
            ledger_pin, reservations = ledger_helper.ledger_ranges(ledger)
            helper.remember(ledger, pins, ledger_pin)
            require({"run": plan["run_id"], "first": plan["seeds"]["first"], "last": plan["seeds"]["last"]} in reservations,
                    "Source seed reservation is absent")
            candidates = {"BASE": settings.candidates, "MORE": settings.candidates * 4}
            integer(candidates["MORE"], 2, 256, "expanded candidate budget")
            rotations, iterations = (2 if settings.development else 32), settings.evaluation_iterations
            excluded = [*prior["seeds"], *prior["excluded_diagnostic_seeds"]]
            seeds = match_seeds(source_pin["sha256"], identities, candidates, iterations, rotations, reservations, excluded)
            protocol = {
                "schema": SCHEMA, "source_run": str(source), "iteration_match": str(iteration_match), "source_protocol": source_pin,
                "source_settings": plan["settings"], "source_round": settings.rounds, "parent_round": settings.rounds - 1,
                "common_models": identities, "model_choice": "PREDECLARED_FINAL_UPDATE_PARENT", "copies": copies,
                "runner": runner_pins, "input_receipts": pins, "compiler": {"file": compiler, **receipt(compiler)},
                "workers": workers, "rotations": rotations, "matched_pairs": len(seeds), "games": len(seeds) * 2,
                "candidates": candidates, "iterations": iterations, "auxiliary_candidates": settings.candidates,
                "opponent_candidates": settings.candidates, "opponent_iterations": iterations, "nonmovement_candidates": settings.candidates,
                "phase_dispatch": DISPATCH, "modeled_pools": "ALL_LIVING_POWERS_WITHIN_THE_FOCAL_MOVEMENT_SEARCH",
                "pool_design": "UNCHANGED_HYBRID_GENERATOR_WITH_MEASURED_OVERLAP_NO_FORCED_NESTING",
                "game_ender": settings.game_ender, "conditioning": "PAPER_PROFILE_BY_ROOT_PHASE", "policy_output": "AVERAGE",
                "temperature_schedule": "UNCHANGED_ADAPTIVE", "opponents": "SIX_FROZEN_SOURCE_INCUMBENTS",
                "arm_order": "ALTERNATING_WITHIN_MATCHED_PAIRS", "probe_selection": SELECTION, "probe_archives": probes,
                "probe_selection_uses_scores": False, "seeds": seeds, "excluded_diagnostic_seeds": excluded,
                "seed_design": "SHA256_SOURCE_MODELS_CANDIDATE_BUDGETS_AND_ITERATIONS_UPPER_POSITIVE_63_BIT",
                "seed_scope": "EXPERIMENT_LOCAL", "seed_ledger": {"file": str(ledger), **ledger_pin},
                "screened_reservations": reservations, "seed_ledger_modified": False, "game_seeds_reserved": 0,
                "primary_comparison": "MORE_MINUS_BASE_FINAL_SOS", "uncertainty_unit": "COMPLETE_SEVEN_POWER_ROTATION",
                "interval": "PAIRED_ROTATION_T_95", "by_power_intervals": "EXPLORATORY_UNADJUSTED_FOR_MULTIPLE_COMPARISONS",
                "training_performed": False, "optimizer_states_loaded": False, "value_updates": 0, "source_game_archives_opened": False,
                "prior_evaluation_archives_opened": 14, "evaluation_archives_used_for_training": False,
                "checkpoint_selection_performed": False, "promotion_performed": False, "incumbent_updated": False, "early_stopping_performed": False,
            }
            if resume:
                require(read_json(output / "protocol.json") == protocol, "Sealed experiment inputs or settings changed")
            else:
                write_json(output / "protocol.json", protocol)
            protocol_hash = receipt(output / "protocol.json")["sha256"]
            command = java_command(source, plan)
            work, setup = prepare(output, protocol, command)
            command[-1] = str(work / "classes") + os.pathsep + command[-1]

            def verify_inputs():
                require(receipt(output / "protocol.json")["sha256"] == protocol_hash, "Sealed protocol changed")
                load(source)
                require(snapshot_path(source, settings.rounds - 1) == (parent, metadata), "Parent snapshot changed")
                require(ledger_helper.ledger_ranges(ledger) == (ledger_pin, reservations), "Seed ledger changed")
                require(all(receipt(path) == pin for path, pin in pins.items()), "Input artifact changed")
                require(all(receipt(origins[name]) == pin == receipt(runner / name) for name, pin in runner_pins.items()),
                        "Runner or helper changed")
                require(receipt(compiler) == {k: protocol["compiler"][k] for k in ("bytes", "sha256")}
                        and check_setup(output, protocol) == (work, setup), "Compiler or setup changed")

            common = {"evaluation_only": True, "protocol_sha256": protocol_hash, "source_protocol_sha256": source_pin["sha256"],
                      "rotations": rotations, "game_ender": settings.game_ender, "candidates": candidates, "iterations": iterations,
                      "auxiliary_candidates": settings.candidates,
                      **{role: {"file": str(work / name), **receipt(work / name)} for role, name in MODELS.items()}}
            probe_requests = [{"schema": "jreferee-candidate-probe-request-v1", **common, **probe} for probe in probes]
            pair_requests = [{"schema": "jreferee-candidate-match-request-v1", **common, "pair": i,
                              "power": SEED_POWERS[i % 7], "game_seed": seed} for i, seed in enumerate(seeds)]
            published = completed(output)
            saved = helper.completed(output, SCHEMA, source_pin, {}) if published is not None else None
            if saved is not None:
                require(published == output / "result.json", "Unexpected completion marker")
                verify_files(output, saved["artifacts"])
            else:
                require(not (output / "result.json").exists(), "Unpublished result exists; preserve it and use a new output")
            verify_inputs()

            def collect(expected, stop, probe):
                container = output / ("probes" if probe else "pairs") / f"{expected['pair']:05d}"
                marker = completed(container)
                reused = marker is not None
                if marker is None:
                    require(saved is None, "Published experiment has a missing native result")
                    trial = attempt(container)
                    write_json(trial / "request.json", expected)
                    process(command + [APP, "--probe" if probe else "--pair", trial / "request.json", trial / "native"],
                            trial / "process.log", output, f"{'PROBE' if probe else 'PAIR'} {expected['pair']}", stop)
                    marker = trial / "native/result.json"
                    native = check_native(marker, expected, probe)
                    publish(container, marker)
                else:
                    native = check_native(marker, expected, probe)
                    if not probe and saved is None:
                        verification = attempt(container / "verification")
                        process(command + [APP, "--verify", marker.parent.parent / "request.json", marker.parent],
                                verification / "replay.log", output, f"REPLAY {expected['pair']}", stop)
                return {"directory": marker.parent.relative_to(output).as_posix(), "receipt": receipt(marker), "result": native}, reused

            def collect_all(requests, probe):
                if saved is not None:
                    return [collect(request, None, probe) for request in requests]
                return parallel(requests, workers, lambda request, stop: collect(request, stop, probe),
                                phase="BREADTH PROBE" if probe else "CANDIDATE MATCH", unit="archives" if probe else "pairs")

            checked = collect_all(probe_requests, True)
            probe_rows = [row for row, _ in checked]
            gate = probe_summary([row["result"] for row in probe_rows], protocol)
            verify_inputs()
            if saved is None:
                print(f"[CANDIDATE MATCH] Probe gate passed; {len(seeds)*2} games, {workers} workers, "
                      f"{candidates['BASE']} vs {candidates['MORE']} movement candidates.", flush=True)
            collected = collect_all(pair_requests, False)
            rows = [row for row, _ in collected]
            summary = previous.summarize([row["result"] for row in rows], seeds, statistics.rotation_interval)
            summary["evidence"] = "DEVELOPMENT_ONLY" if settings.development else summary["evidence"].replace("ITERATION", "CANDIDATE")
            paths = [output / "setup/complete.json", work / "setup.json", *(relative_file(work, name) for name in setup["files"])]
            for stage, group in (("probes", probe_rows), ("pairs", rows)):
                for row in group:
                    directory = relative_file(output, row["directory"])
                    paths.extend([directory / "result.json", directory.parent / "request.json",
                                  output / stage / f"{row['result']['pair']:05d}" / "complete.json"])
                    if stage == "pairs":
                        paths.extend(directory / arm / name for arm in ARMS for name in PAYLOADS)
            artifacts = {path.relative_to(output).as_posix(): receipt(path) for path in paths}
            verify_files(output, artifacts)
            verify_inputs()
            if saved is not None:
                require(saved["probes"] == probe_rows and saved["probe_summary"] == gate and saved["pairs"] == rows
                        and saved["artifacts"] == artifacts and all(saved[name] == value for name, value in summary.items())
                        and all(saved[name] is True for name in ("java_parity_verified", "probe_gate_verified", "replay_verified")),
                        "Saved outcomes, probe gate, artifacts or statistics differ")
                print(f"[CANDIDATE MATCH] Already complete; send {published}", flush=True)
                return saved
            result = {**protocol, "protocol_sha256": protocol_hash, "state": "COMPLETED", **summary,
                      "java_parity_verified": True, "probe_gate_verified": True, "replay_verified": True,
                      "probe_summary": gate, "probes": probe_rows, "pairs": rows, "artifacts": artifacts,
                      "reused_probes": sum(reused for _, reused in checked), "reused_pairs": sum(reused for _, reused in collected),
                      "generated_games_this_attempt": 2 * sum(not reused for _, reused in collected),
                      "score_semantics": "FINAL_SOS_UNDER_THE_FROZEN_GAME_ENDER",
                      "interpretation": "MORE changes only the focal movement search's candidate limit for all modeled living powers. "
                        "Iterations, models, actual opponents, auxiliary and nonmovement budgets remain fixed. "
                        "The unchanged hybrid may replace earlier candidates; overlap and new-action mass are measured. "
                        "More candidates cost more evaluations per iteration. Probe changes do not establish strength. "
                        "A paired interval spanning zero does not establish equivalence. No training or promotion."}
            write_json(output / "result.json", result)
            require(read_json(output / "result.json") == result, "Result readback differs")
            publish(output, output / "result.json")
    print(f"[CANDIDATE MATCH] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.iteration_match, args.output, args.workers, args.resume)