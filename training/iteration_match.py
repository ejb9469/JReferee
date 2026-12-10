"""Verify fixed deployment pools, then compare the original and fourfold search budgets."""

import argparse
import hashlib
import importlib.util
import math
import os
from pathlib import Path
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--value-match", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=12)
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/iteration_match.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

from neural.self_play_cache import SEED_POWERS, integer, require
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.experiment import attempt, completed, java_command, load, publish, snapshot_path, status
from training.runtime import jdk, parallel, process


SCHEMA = "jreferee-search-iteration-playing-strength-v1"
PRIOR_SCHEMA = "jreferee-learning-value-playing-strength-v1"
APP = "_app.LearningIterationMatchApp"
JAVA = "src/_app/LearningIterationMatchApp.java"
ARMS = ("BASE", "MORE")
HELPERS = ("teacher_rescore.py", "learning_rate_validate.py", "evaluation.py")
PAYLOADS = ("manifest.json", "run.json", "phases.jsonl", "outcome.json")
SELECTION = "OPENING_AND_FIRST_LAST_ALIVE_NONOPENING_MOVEMENTS"
MODEL_FILES = {"anchor": "anchor.bin", "policy": "policy/model.bin", "value": "value/model.bin",
               "opponent_policy": "opponent_policy.bin", "opponent_value": "opponent_value.bin"}


def module_file(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    require(spec is not None and spec.loader is not None, f"Cannot import helper: {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def match_seeds(source_hash, identities, budgets, rotations, reservations, excluded):
    integer(rotations, 2, 32, "rotations")
    prefix = "\n".join((SCHEMA, source_hash, identities["policy"], identities["value"],
                        *(str(budgets[arm]) for arm in ARMS)))
    seeds = [str((1 << 62) | (int.from_bytes(
        hashlib.sha256(f"{prefix}\n{index}".encode("ascii")).digest()[:8], "big") & ((1 << 62) - 1)))
        for index in range(rotations * 7)]
    require(len(set(seeds)) == len(seeds) and not set(seeds).intersection(excluded),
            "Duplicate or previously used diagnostic seed")
    require(all(not int(row["first"]) <= int(seed) <= int(row["last"])
                for seed in seeds for row in reservations), "Match seed overlaps an existing reservation")
    return seeds


def summarize(blocks, seeds, interval):
    require(len(blocks) == len(seeds) and len(seeds) % 7 == 0, "Incomplete matched rotations")
    integer(len(seeds) // 7, 2, 32, "rotations")
    values, endings = {arm: [] for arm in ARMS}, {arm: {} for arm in ARMS}
    for index, block in enumerate(blocks):
        require(block["pair"] == index and block["rotation"] == index // 7
                and block["power"] == SEED_POWERS[index % 7] and block["game_seed"] == seeds[index]
                and [game["arm"] for game in block["games"]] == list(ARMS), "Unmatched block or iteration arms")
        for game in block["games"]:
            score, ending, winner = game["focal_sos"], game["termination"], game["winner"]
            require(type(score) in (int, float) and math.isfinite(score) and 0 <= score <= 1
                    and ending in ("SOLO", "RULE_LIMIT", "ARTIFICIAL_CUTOFF")
                    and winner in (None, *SEED_POWERS) and (winner is not None) == (ending == "SOLO"),
                    "Invalid match outcome")
            values[game["arm"]].append(score)
            counts = endings[game["arm"]]
            counts[ending] = counts.get(ending, 0) + 1
            for name, won in (("focal_solo_wins", winner == block["power"]),
                              ("opponent_solo_wins", winner is not None and winner != block["power"])):
                counts[name] = counts.get(name, 0) + won

    def contrast(indices, width):
        deltas = [values["MORE"][index] - values["BASE"][index] for index in indices]
        rotations = [math.fsum(deltas[start:start + width]) / width for start in range(0, len(deltas), width)]
        return {**interval(rotations), "rotation_deltas": rotations,
                "reference_mean": math.fsum(values["BASE"][i] for i in indices) / len(indices),
                "candidate_mean": math.fsum(values["MORE"][i] for i in indices) / len(indices)}

    overall = contrast(list(range(len(seeds))), 7)
    low, high = overall["rotation_t_interval_95"]
    return {"arms": {arm: {"games": len(seeds), "mean_sos": math.fsum(values[arm]) / len(seeds),
                           "endings": endings[arm]} for arm in ARMS},
            "comparison": overall,
            "by_power": {power: contrast(list(range(index, len(seeds), 7)), 1)
                         for index, power in enumerate(SEED_POWERS)},
            "evidence": "POSITIVE_ITERATION_EFFECT" if low > 0 else
                        "NEGATIVE_ITERATION_EFFECT" if high < 0 else "INCONCLUSIVE"}


def probe_summary(probes, protocol):
    require(len(probes) == 14, "Expected two complete rotations of probe archives")
    positions = []
    for index, probe in enumerate(probes):
        require(probe["pair"] == index and probe["power"] == SEED_POWERS[index % 7]
                and probe["selection"] == SELECTION and probe["tolerance"] == 1e-12
                and all(probe[name] is True for name in
                        ("source_replay_verified", "baseline_reproduced", "candidate_pools_identical")),
                "Incomplete fixed-pool probe")
        selected = [row["phase_index"] for row in probe["positions"]]
        require(2 <= len(selected) <= 3 and selected[0] == 0 and selected == sorted(set(selected)),
                "Probe position selection differs")
        for row in probe["positions"]:
            left, right = row["base_policy"], row["more_policy"]
            counts = row["candidate_counts"]
            require(set(counts).issubset(SEED_POWERS) and probe["power"] in counts
                    and all(type(count) is int and 1 <= count <= protocol["candidates"] for count in counts.values())
                    and len(left) == len(right) == counts[probe["power"]]
                    and all(type(value) in (int, float) and math.isfinite(value) and 0 <= value <= 1
                            for value in [*left, *right])
                    and all(math.isclose(math.fsum(policy), 1, rel_tol=0, abs_tol=1e-12) for policy in (left, right)),
                    "Invalid probe pools or probability distributions")
            for name, policy in (("base_selected", left), ("more_selected", right)):
                integer(row[name], 0, len(policy) - 1, name)
                require(policy[row[name]] > 0, "Selected probe action has zero probability")
            tv = math.fsum(abs(a - b) for a, b in zip(left, right)) / 2
            require(math.isclose(row["policy_tv"], tv, rel_tol=1e-12, abs_tol=1e-14)
                    and row["candidate_pools_identical"] is True
                    and type(row["source_max_error"]) in (int, float) and 0 <= row["source_max_error"] <= 1e-12
                    and row["samples_per_candidate"] == protocol["iterations"]
                    and row["type"]["profile"] == ("OPENING" if row["phase_index"] == 0 else "STANDARD"),
                    "Probe reproduction, pool equality or iteration budget differs")
            positions.append(row)
    return {"archives": len(probes), "positions": len(positions),
            "candidate_pools_checked": sum(len(row["candidate_counts"]) for row in positions),
            "baseline_max_error": max(row["source_max_error"] for row in positions),
            "candidate_pools_identical": True, "baseline_reproduced": True,
            "mean_policy_tv": math.fsum(row["policy_tv"] for row in positions) / len(positions),
            "selected_action_changes": sum(row["base_selected"] != row["more_selected"] for row in positions),
            "interpretation": "Policy changes are sensitivity diagnostics; the fresh-game SoS comparison tests strength."}


def verify_files(root, files):
    require(all(receipt(relative_file(root, name)) == pin for name, pin in files.items()),
            f"Published artifact changed: {root}")


def check_native(path, expected, probe):
    row = read_json(path)
    schema = "jreferee-iteration-probe-v1" if probe else "jreferee-iteration-match-pair-v1"
    require(row["schema"] == schema and row["complete"] is True and row["evaluation_only"] is True
            and all(row[name] == expected[name] for name in ("protocol_sha256", "pair", "power", "game_seed"))
            and row["rotation"] == expected["pair"] // 7
            and row["request"] == receipt(path.parent.parent / "request.json")
            and read_json(path.parent.parent / "request.json") == expected, "Native request or assignment differs")
    if probe:
        require(row["archive"] == expected["archive"], "Native probe archive differs")
        return row
    require(row["replay_verified"] is True and row["arm_order"] == (list(ARMS) if expected["pair"] % 2 == 0 else list(ARMS[::-1]))
            and set(row["files"]) == {f"{arm}/{name}" for arm in ARMS for name in PAYLOADS},
            "Native pair boundary or payloads differ")
    verify_files(path.parent, row["files"])
    contract = row["seat_contract"]
    require(set(contract) == set(ARMS), "Missing native iteration arm")
    for arm in ARMS:
        require(set(contract[arm]) == set(SEED_POWERS), "Missing native seat")
        for power, seat in contract[arm].items():
            focal = power == expected["power"]
            policy = expected["policy"] if focal else expected["opponent_policy"]
            value = expected["value"] if focal else expected["opponent_value"]
            require(seat["movement_models"]["anchor"] == expected["anchor"]["sha256"]
                    and seat["movement_models"]["gru"] == policy["sha256"]
                    and seat["value_model"]["model_sha256"] == value["sha256"]
                    and all(seat[name] == wanted for name, wanted in {
                        "method": "DIL_PIKL", "candidate_limit": expected["candidates"], "rollout_count": 1,
                        "iterations": expected["iterations"][arm if focal else "BASE"],
                        "rollout_limit": expected["candidates"], "configured_output": "AVERAGE",
                        "root_generator": "COHERENT_GRU_HYBRID", "rollout_generator": "UNIFORM",
                    }.items()), "Native model, generator or budget differs")
            require({name: value for name, value in seat.items() if name != "iterations"}
                    == {name: value for name, value in contract["BASE"][power].items() if name != "iterations"},
                    "Arms differ beyond focal iterations")
            if focal:
                require(seat["evaluator"] == "BOOTSTRAP_NEXT_MOVEMENT_UNIFORM_AUXILIARY", "Focal evaluator changed")
    return row


def check_setup(output, protocol):
    marker = completed(output / "setup")
    require(marker is not None, "Missing published setup")
    setup = read_json(marker)
    require(setup["schema"] == SCHEMA and setup["protocol"] == receipt(output / "protocol.json")
            and setup["java_parity_verified"] is True, "Saved setup differs")
    require({path.relative_to(marker.parent).as_posix() for path in marker.parent.rglob("*")
             if path.is_file() or path.is_symlink()} == {*setup["files"], "setup.json"}, "Saved setup file set changed")
    verify_files(marker.parent, setup["files"])
    verify_files(marker.parent, {name: {key: pin[key] for key in ("bytes", "sha256")}
                                for name, pin in protocol["copies"].items()})
    return marker.parent, setup


def prepare(output, protocol, command):
    container = output / "setup"
    marker = completed(container)
    if marker is None:
        require(completed(output) is None, "Published experiment has no setup")
        work = attempt(container)
        for name, pin in protocol["copies"].items():
            target = relative_file(work, name)
            target.parent.mkdir(parents=True, exist_ok=True)
            require(freeze(pin["file"], target) == {key: pin[key] for key in ("bytes", "sha256")},
                    "Model changed while copying")
        classes, empty = work / "classes", work / "empty-sourcepath"
        classes.mkdir()
        empty.mkdir()
        process([protocol["compiler"]["file"], "--release", "25", "-encoding", "UTF-8",
                 "-classpath", command[-1], "-sourcepath", empty, "-implicit:none", "-d", classes,
                 output / "runner" / JAVA], work / "compile.log", output, "ITERATION BUILD")
        for name, app, extra in (("policy", "testing.selfcheck.GruPolicySelfCheck", [work / "anchor.bin"]),
                                 ("value", "testing.selfcheck.NeuralValueParitySelfCheck", [])):
            process(command + [app, work / name, *extra], work / f"{name}-parity.log", output, name.upper() + " PARITY")
        files = {path.relative_to(work).as_posix(): receipt(path) for path in sorted(work.rglob("*")) if path.is_file()}
        write_json(work / "setup.json", {"schema": SCHEMA, "protocol": receipt(output / "protocol.json"),
                                       "java_parity_verified": True, "files": files})
        publish(container, work / "setup.json")
    return check_setup(output, protocol)


def run(source, value_match, output, workers=12, resume=False):
    source, value_match, output = (Path(path).absolute() for path in (source, value_match, output))
    integer(workers, 1, 12, "workers")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(location).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items())
                if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for location in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute iteration_match.py by file path to use the frozen packages")
    preliminary = read_json(relative_file(value_match, "result.json"))
    require(preliminary["schema"] == PRIOR_SCHEMA, "Expected the completed value-only match")
    roots = {source, value_match, *(Path(name).parent for name in preliminary["input_receipts"]
                                  if Path(name).name == "result.json")}
    for root in roots:
        a, b = root.resolve(), output.resolve()
        require(a != b and a not in b.parents and b not in a.parents, "Use an output directory outside all inputs")
    relative_file(output, "protocol.json")
    require(output.parent.is_dir() and (output.is_dir() if resume else not output.exists()),
            "Use a new output directory, or --resume for an existing sealed experiment")
    if resume:
        require((output / "protocol.json").is_file() and receipt(output / ".run.lock")["bytes"] == 1,
                "Interrupted setup has no sealed protocol; preserve it and use a new output directory")
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "Source campaign must be complete")
        java, compiler = jdk(Path(plan["java"]).parent.parent)
        require(java == plan["java"], "Java executable differs")
        if not resume:
            output.mkdir()
        with locked(output / ".run.lock"):
            runner = output / "runner"
            runner.mkdir(parents=True, exist_ok=True)
            origins = {"training/iteration_match.py": Path(__file__), JAVA: Path(__file__).parents[1] / JAVA}
            origins.update({f"training/{name}": relative_file(value_match, f"runner/training/{name}") for name in HELPERS})
            runner_pins = {}
            for name, origin in origins.items():
                pin = receipt(origin)
                require(Path(name).name not in HELPERS or pin == preliminary["runner"][name],
                        "Archived diagnostic helper changed")
                if not resume:
                    (runner / name).parent.mkdir(parents=True, exist_ok=True)
                    freeze(origin, runner / name)
                require(receipt(runner / name) == pin, "Experiment runner or helper changed")
                runner_pins[name] = pin
            helper, ledger_helper, statistics = [module_file(runner / "training" / name, "training.iteration_" + name[:-3])
                                                 for name in HELPERS]
            pins = {}
            source_pin = helper.remember(source / "protocol.json", pins)
            require(completed(value_match) == value_match / "result.json", "Value match is not published")
            helper.remember(value_match / "complete.json", pins)
            prior = helper.completed(value_match, PRIOR_SCHEMA, source_pin, pins)
            require(prior == preliminary and prior["source_run"] == str(source) and prior["source_settings"] == plan["settings"]
                    and prior["source_round"] == settings.rounds and prior["parent_round"] == settings.rounds - 1
                    and prior["iterations"] == settings.evaluation_iterations and prior["candidates"] == settings.candidates
                    and prior["game_ender"] == settings.game_ender
                    and prior["java_parity_verified"] is True and prior["replay_verified"] is True
                    and all(prior[name] is False for name in
                            ("training_performed", "promotion_performed", "checkpoint_selection_performed")),
                    "Prior experiment boundary or source differs")
            parent, metadata = snapshot_path(source, settings.rounds - 1)
            helper.remember(parent / "snapshot.json", pins)
            identities = metadata["inference_identities"]
            require(prior["common_policy_identity"] == identities["policy"]
                    and prior["value_identities"]["PARENT_VALUE"] == identities["value"], "Pre-update models differ")
            copies = {}
            for kind in ("policy", "value"):
                for name in ("model.bin", "export.json", "parity.bin"):
                    path = relative_file(parent, f"{kind}-java/{name}")
                    pin = helper.remember(path, pins, metadata["files"][f"{kind}-java/{name}"])
                    copies[f"{kind}/{name}"] = {"file": str(path), **pin}
                    previous = ("parent_value" if kind == "value" else "policy") + "/" + name
                    require(copies[f"{kind}/{name}"] == prior["copies"][previous], "Prior focal model changed")
            for name, relative in (("anchor", "assets/anchor.bin"),
                                   ("opponent_policy", "assets/incumbent/policy-java/model.bin"),
                                   ("opponent_value", "assets/incumbent/value.bin")):
                path = relative_file(source, relative)
                copies[name + ".bin"] = {"file": str(path), **helper.remember(path, pins)}
                require(copies[name + ".bin"] == prior["copies"][name + ".bin"], "Prior opponent or anchor changed")
            probes = []
            require(len(prior["pairs"]) == prior["matched_pairs"] == len(prior["seeds"]) >= 14, "Missing prior paired games")
            for index, pair in enumerate(prior["pairs"][:14]):
                games = [game for game in pair["games"] if game["side"] == "REFERENCE"]
                require(pair["complete"] is True and pair["pair"] == index and len(games) == 1, "Invalid probe pair")
                game = games[0]
                require(game["pair"] == index and game["power"] == SEED_POWERS[index % 7]
                        and game["game_seed"] == prior["seeds"][index], "Probe archive assignment differs")
                directory = relative_file(value_match, prior["native_match"] + "/" + game["directory"])
                files = {name: helper.remember(directory / name, pins, prior["artifacts"][
                    directory.relative_to(value_match).as_posix() + "/" + name]) for name in PAYLOADS}
                probes.append({"pair": index, "power": game["power"], "game_seed": game["game_seed"],
                               "archive": {"directory": str(directory), "files": files,
                                           **{name: game[name] for name in ("archive_sha256", "logical_key", "game_id")}}})
            ledger = Path(plan["seeds"]["ledger"]).absolute()
            ledger_pin, reservations = ledger_helper.ledger_ranges(ledger)
            helper.remember(ledger, pins, ledger_pin)
            require({"run": plan["run_id"], "first": plan["seeds"]["first"], "last": plan["seeds"]["last"]} in reservations,
                    "Source seed reservation is absent")
            budgets = {"BASE": settings.evaluation_iterations, "MORE": settings.evaluation_iterations * 4}
            integer(budgets["MORE"], 2, 10000, "fourfold iteration budget")
            rotations = 2 if settings.development else 32
            excluded = [*prior["seeds"], *prior["excluded_diagnostic_seeds"]]
            seeds = match_seeds(source_pin["sha256"], identities, budgets, rotations, reservations, excluded)
            protocol = {
                "schema": SCHEMA, "source_run": str(source), "value_match": str(value_match), "source_protocol": source_pin,
                "source_settings": plan["settings"], "source_round": settings.rounds, "parent_round": settings.rounds - 1,
                "common_models": identities, "model_choice": "PREDECLARED_FINAL_UPDATE_PARENT",
                "copies": copies, "input_receipts": pins, "runner": runner_pins,
                "compiler": {"file": compiler, **receipt(compiler)}, "workers": workers,
                "rotations": rotations, "matched_pairs": len(seeds), "games": len(seeds) * 2,
                "iterations": budgets, "opponent_iterations": budgets["BASE"], "candidates": settings.candidates,
                "game_ender": settings.game_ender, "conditioning": "PAPER_PROFILE_BY_ROOT_PHASE",
                "temperature_schedule": "UNCHANGED_ADAPTIVE", "policy_output": "AVERAGE",
                "opponents": "SIX_FROZEN_SOURCE_INCUMBENTS", "arm_order": "ALTERNATING_WITHIN_MATCHED_PAIRS",
                "probe_selection": SELECTION, "probe_archives": probes, "probe_selection_uses_scores": False,
                "probe_gate": "REPRODUCE_BASELINE_AND_REQUIRE_EXACT_ACTION_ORDER_SOURCE_AND_PRIOR_EQUALITY",
                "seeds": seeds, "seed_design": "SHA256_SOURCE_MODELS_AND_ITERATION_BUDGETS_UPPER_POSITIVE_63_BIT",
                "excluded_diagnostic_seeds": excluded, "seed_scope": "EXPERIMENT_LOCAL",
                "seed_ledger": {"file": str(ledger), **ledger_pin}, "screened_reservations": reservations,
                "seed_ledger_modified": False, "game_seeds_reserved": 0,
                "primary_comparison": "MORE_MINUS_BASE_FINAL_SOS",
                "uncertainty_unit": "COMPLETE_SEVEN_POWER_ROTATION", "interval": "PAIRED_ROTATION_T_95",
                "by_power_intervals": "EXPLORATORY_UNADJUSTED_FOR_MULTIPLE_COMPARISONS",
                "training_performed": False, "optimizer_states_loaded": False, "value_updates": 0,
                "source_game_archives_opened": False, "prior_evaluation_archives_opened": len(probes),
                "evaluation_archives_used_for_training": False, "checkpoint_selection_performed": False,
                "promotion_performed": False, "incumbent_updated": False, "early_stopping_performed": False,
            }
            if resume:
                require(read_json(output / "protocol.json") == protocol, "Sealed experiment inputs or settings changed")
            else:
                write_json(output / "protocol.json", protocol)
            protocol_hash = receipt(output / "protocol.json")["sha256"]

            def verify_inputs():
                require(receipt(output / "protocol.json")["sha256"] == protocol_hash, "Sealed protocol changed")
                load(source)
                require(snapshot_path(source, settings.rounds - 1) == (parent, metadata), "Parent snapshot changed")
                require(ledger_helper.ledger_ranges(ledger) == (ledger_pin, reservations), "Seed ledger changed")
                require(all(receipt(path) == pin for path, pin in pins.items()), "Input artifact changed")
                require(all(receipt(origins[name]) == pin == receipt(runner / name)
                            for name, pin in runner_pins.items()), "Runner or helper changed")
                require(receipt(compiler) == {key: protocol["compiler"][key] for key in ("bytes", "sha256")},
                        "Java compiler changed")
                require(check_setup(output, protocol) == (work, setup), "Compiled setup changed")

            command = java_command(source, plan)
            work, setup = prepare(output, protocol, command)
            command[-1] = str(work / "classes") + os.pathsep + command[-1]
            common = {"evaluation_only": True, "protocol_sha256": protocol_hash,
                      "source_protocol_sha256": source_pin["sha256"], "rotations": rotations,
                      "game_ender": settings.game_ender, "candidates": settings.candidates, "iterations": budgets,
                      **{role: {"file": str(work / name), **receipt(work / name)} for role, name in MODEL_FILES.items()}}
            probe_requests = [{"schema": "jreferee-iteration-probe-request-v1", **common, **probe} for probe in probes]
            pair_requests = [{"schema": "jreferee-iteration-match-request-v1", **common, "pair": index,
                              "power": SEED_POWERS[index % 7], "game_seed": seed} for index, seed in enumerate(seeds)]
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
                return {"directory": marker.parent.relative_to(output).as_posix(), "receipt": receipt(marker),
                        "result": native}, reused

            def collect_all(requests, probe):
                if saved is not None:
                    return [collect(request, None, probe) for request in requests]
                return parallel(requests, workers, lambda request, stop: collect(request, stop, probe),
                                phase="POOL PROBE" if probe else "ITERATION MATCH", unit="archives" if probe else "pairs")

            checked = collect_all(probe_requests, True)
            probe_rows = [row for row, _ in checked]
            gate = probe_summary([row["result"] for row in probe_rows], protocol)
            verify_inputs()
            if saved is None:
                print(f"[ITERATION MATCH] Fixed-pool gate passed. {len(seeds) * 2} games; {workers} workers; "
                      f"focal iterations {budgets['BASE']} vs {budgets['MORE']}.", flush=True)
            collected = collect_all(pair_requests, False)
            rows = [row for row, _ in collected]
            summary = summarize([row["result"] for row in rows], seeds, statistics.rotation_interval)
            if settings.development:
                summary["evidence"] = "DEVELOPMENT_ONLY"
            paths = [output / "setup/complete.json", work / "setup.json",
                     *(relative_file(work, name) for name in setup["files"])]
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
                        and all(saved[name] is True for name in ("java_parity_verified", "candidate_pools_verified", "replay_verified")),
                        "Saved outcomes, probe gate, artifacts or statistics differ")
                print(f"[ITERATION MATCH] Already complete; send {published}", flush=True)
                return saved
            result = {
                **protocol, "protocol_sha256": protocol_hash, "state": "COMPLETED", **summary,
                "java_parity_verified": True, "candidate_pools_verified": True, "replay_verified": True,
                "probe_summary": gate, "probes": probe_rows, "pairs": rows, "artifacts": artifacts,
                "reused_probes": sum(reused for _, reused in checked),
                "reused_pairs": sum(reused for _, reused in collected),
                "generated_games_this_attempt": 2 * sum(not reused for _, reused in collected),
                "score_semantics": "FINAL_SOS_UNDER_THE_FROZEN_GAME_ENDER",
                "interpretation": "Positive MORE-minus-BASE SoS favors fourfold focal search iterations. "
                                  "Candidate generation, models, opponents and auxiliary budgets remain fixed. "
                                  "The normal adaptive temperature schedule progresses with additional iterations. "
                                  "Fixed-position pools and baseline decisions must reproduce before fresh games. "
                                  "Game paths can diverge after different selections. Probe policy changes do not "
                                  "establish strength. An interval containing zero does not establish equivalence. "
                                  "Country intervals are exploratory. No training or promotion.",
            }
            write_json(output / "result.json", result)
            require(read_json(output / "result.json") == result, "Result readback differs")
            publish(output, output / "result.json")
    print(f"[ITERATION MATCH] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.value_match, args.output, args.workers, args.resume)