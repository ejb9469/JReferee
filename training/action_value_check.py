"""Final bounded action-value diagnostic; no fitting, promotion or automatic follow-up."""

import argparse
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import sys
import uuid

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--candidate-match", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=12)
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/action_value_check.py by file path.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

from neural.self_play_cache import SEED_POWERS, integer, require
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.experiment import attempt, completed, java_command, load, publish, snapshot_path, status
from training.runtime import jdk, parallel, process


SCHEMA = "jreferee-action-value-diagnostic-v1"
PRIOR = "jreferee-search-candidate-playing-strength-v1"
APP = "_app.LearningActionValueApp"
JAVA = "src/_app/LearningActionValueApp.java"
HELPERS = ("candidate_match.py", "iteration_match.py", "teacher_rescore.py", "learning_rate_validate.py", "evaluation.py")
ARMS = ("BASE", "MORE")
MODELS = {"anchor": "anchor.bin", "policy": "policy/model.bin", "value": "value/model.bin",
          "opponent_policy": "opponent_policy.bin", "opponent_value": "opponent_value.bin"}
TARGET = "UNIFORM_AUXILIARY_THEN_FROZEN_BASE_CONDITIONAL_CONTINUATION"


def module_file(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    require(spec is not None and spec.loader is not None, f"Cannot import archived helper: {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def selection(prior):
    require(len(prior["probes"]) == 14, "Expected the existing two-rotation probe cohort")
    positions = []
    for pair, wrapper in enumerate(prior["probes"]):
        probe = wrapper["result"]
        require(probe["pair"] == pair and probe["power"] == SEED_POWERS[pair % 7], "Probe assignment differs")
        for pos in probe["positions"]:
            if not pos["movement"]:
                continue
            ids = {arm: pos[arm.lower() + "_trace"]["selected_action"] for arm in ARMS}
            positions.append({"pair": pair, "power": probe["power"], "phase_index": pos["phase_index"],
                              "moment": pos["state"]["moment"], "action_ids": ids, "changed": ids["BASE"] != ids["MORE"]})
    require(28 <= len(positions) <= 42 and len({(p["pair"], p["phase_index"]) for p in positions}) == len(positions),
            "Movement cohort differs")
    return positions


def schedule(source_hash, identities, prior_hash, positions, repeats, excluded, reservations):
    integer(repeats, 2, 8, "paired repetitions")
    prefix = "\n".join((SCHEMA, source_hash, identities["policy"], identities["value"], prior_hash))
    jobs = []
    for pos in positions:
        if not pos["changed"]:
            continue
        for repeat in range(repeats):
            key = f"{prefix}\n{pos['pair']}\n{pos['phase_index']}\n{repeat}"
            seed = str((1 << 62) | (int.from_bytes(hashlib.sha256(key.encode("ascii")).digest()[:8], "big") & ((1 << 62) - 1)))
            jobs.append({**{k: pos[k] for k in ("pair", "power", "phase_index")},
                         "repeat": repeat, "job": len(jobs), "game_seed": seed})
    seeds = [row["game_seed"] for row in jobs]
    require(len(set(seeds)) == len(seeds) and not set(seeds).intersection(excluded), "Duplicate or previously used seed")
    require(all(not int(row["first"]) <= int(seed) <= int(row["last"]) for seed in seeds for row in reservations),
            "Diagnostic seed overlaps a ledger reservation")
    return jobs


def score(centers, power):
    require(set(centers) == set(SEED_POWERS) and all(type(x) is int and 0 <= x <= 34 for x in centers.values())
            and 1 <= sum(centers.values()) <= 34, "Invalid seven-power center counts")
    winners = [name for name, count in centers.items() if count >= 18]
    require(len(winners) <= 1, "Multiple solo winners")
    return float(power in winners) if winners else centers[power] ** 2 / sum(x*x for x in centers.values())


def state_score(state, power):
    owners = list(state["board"]["centers"].values())
    return score({name: owners.count(name) for name in SEED_POWERS}, power)


def probability(value):
    require(type(value) in (float, int) and math.isfinite(value) and 0 <= value <= 1, "Invalid probability or SoS")
    return value


def near(actual, expected, message):
    require(type(actual) in (float, int) and math.isfinite(actual)
            and math.isclose(actual, expected, rel_tol=0, abs_tol=1e-12), message)


def check_sample(row, expected, pos, seats):
    require(row["schema"] == "jreferee-action-value-sample-v1" and row["complete"] is True
            and row["evaluation_only"] is True and row["replay_verified"] is True
            and row["target_contract"] == TARGET and row["base_seats"] == seats
            and row["action_ids"] == pos["action_ids"] and row["root"]["moment"] == pos["moment"]
            and all(row[name] == expected[name] for name in ("protocol_sha256", "pair", "power", "phase_index", "repeat", "job", "game_seed"))
            and row["arm_order"] == list(ARMS if expected["job"] % 2 == 0 else ARMS[::-1])
            and set(row["arms"]) == set(ARMS), "Native sample contract differs")
    living = set(row["root"]["alive_powers"]) - {expected["power"]}
    require(set(row["root_opponents"]) == living, "Root opponent coverage differs")
    for power, opponent in row["root_opponents"].items():
        trace = opponent["trace"]
        require(trace["candidate_limit"] == expected["candidates"] and trace["iterations"] == expected["iterations"]
                and trace["auxiliary_candidates"] == expected["candidates"]
                and trace["samples_per_candidate"] == expected["iterations"]
                and type(opponent["in_base_pool"]) is bool and type(opponent["in_more_pool"]) is bool,
                "Root opponent budget or support record differs")
    for arm, measured in row["arms"].items():
        require(measured["action_id"] == pos["action_ids"][arm], "Forced action changed")
        observation, outcome = measured["observation"], measured["conditional_outcome"]
        probability(measured["predicted_value"])
        probability(measured["target"])
        weight = probability(observation["stopping_weight"])
        require(set(observation["values"]) == set(SEED_POWERS), "Missing bootstrap value components")
        near(math.fsum(probability(x) for x in observation["values"].values()), 1, "Unnormalized bootstrap values")
        near(measured["predicted_value"], observation["values"][expected["power"]], "Prediction differs")
        near(outcome["focal_sos"], score(outcome["center_counts"], expected["power"]), "Continuation score differs")
        near(measured["stop_sos"], state_score(observation["state"], expected["power"]), "Stop-now score differs")
        near(measured["target"], weight * measured["stop_sos"] + (1 - weight) * outcome["focal_sos"], "Conditional target differs")
        winners = [name for name, count in outcome["center_counts"].items() if count >= 18]
        require(outcome["winner"] == (winners[0] if winners else None)
                and (outcome["termination"] == "SOLO") == bool(winners)
                and type(outcome["phases"]) is int and outcome["phases"] >= 0
                and outcome["initial_draw_conditioned_away"] is (weight != 1), "Conditional ending differs")
        terminal = observation["termination"] in ("SOLO", "HORIZON")
        require(terminal or observation["termination"] == "CONTINUATION", "Unknown bootstrap observation")
        if terminal:
            require(weight == 1 and not observation["continuation"], "Terminal bootstrap contract differs")
            near(measured["predicted_value"], measured["stop_sos"], "Terminal prediction differs")
        else:
            moment, ending = observation["state"]["moment"], expected["game_ender"]
            weights = {"1909": 0.2, "1913": 0.4} if ending["rule"] == "DIPLODOCUS_V1" else ending.get("stopping_weights", {})
            years = [int(year) for year in weights if int(year) <= moment["year"]]
            wanted = weights[str(max(years))] if years and moment["phase"] == "SPRING_MOVEMENT" else 0
            near(weight, wanted, "First movement stopping weight differs")
            require(set(observation["continuation"]) == set(SEED_POWERS), "Missing conditional leaf values")
            near(math.fsum(probability(x) for x in observation["continuation"].values()), 1, "Unnormalized leaf values")
            near(measured["predicted_value"], weight * measured["stop_sos"] +
                 (1-weight) * observation["continuation"][expected["power"]], "Leaf expectation differs")
        if weight == 1:
            require(outcome["phases"] == 0, "Exact bootstrap stop launched a continuation")
            near(measured["target"], measured["predicted_value"], "Exact target differs")
        else:
            require(outcome["phases"] > 0, "Conditional continuation stopped at its first movement draw")


def summarize(samples, protocol, interval):
    require(len(samples) == len(protocol["jobs"]), "Missing paired samples")
    indexed = {}
    for row, job in zip(samples, protocol["jobs"]):
        require(all(row[key] == job[key] for key in ("pair", "phase_index", "repeat", "job", "game_seed")), "Sample schedule differs")
        key = (row["pair"], row["phase_index"], row["repeat"])
        require(key not in indexed, "Duplicate paired sample")
        indexed[key] = row
    positions, archives = [], {pair: [] for pair in range(14)}
    for pos in protocol["positions"]:
        predicted, targets = [], []
        for repeat in range(protocol["repeats"]):
            if pos["changed"]:
                arms = indexed[(pos["pair"], pos["phase_index"], repeat)]["arms"]
                predicted.append(arms["MORE"]["predicted_value"] - arms["BASE"]["predicted_value"])
                targets.append(arms["MORE"]["target"] - arms["BASE"]["target"])
            else:
                predicted.append(0.0)
                targets.append(0.0)
        means = {"predicted_advantage": math.fsum(predicted) / len(predicted),
                 "continued_advantage": math.fsum(targets) / len(targets),
                 "prediction_minus_continuation": math.fsum(a-b for a, b in zip(predicted, targets)) / len(targets)}
        positions.append({**pos, **means, "repetitions": len(targets), "exact_zero_contrast": not pos["changed"]})
        archives[pos["pair"]].append(means)
    require(all(archives.values()), "Missing source-archive group")
    metrics = {}
    for name in ("predicted_advantage", "continued_advantage", "prediction_minus_continuation"):
        groups = [math.fsum(pos[name] for pos in group) / len(group) for group in archives.values()]
        raw = interval(groups, maximum=2)
        metrics[name] = {"mean": raw["mean_delta"], "standard_error": raw["standard_error"],
                         "archive_cluster_t_interval_95": raw["rotation_t_interval_95"], "archive_means": groups}
    low, high = metrics["continued_advantage"]["archive_cluster_t_interval_95"]
    bias_low, bias_high = metrics["prediction_minus_continuation"]["archive_cluster_t_interval_95"]
    opponents = [opponent for row in samples for opponent in row["root_opponents"].values()]
    return {"metrics": metrics, "positions": positions,
            "action_contrast": "POSITIVE" if low > 0 else "NEGATIVE" if high < 0 else "INCONCLUSIVE",
            "prediction_contrast_mismatch": "OVERSTATED_MORE_ADVANTAGE" if bias_low > 0 else
                "UNDERSTATED_MORE_ADVANTAGE" if bias_high < 0 else "INCONCLUSIVE",
            "root_opponent_support": {"observations": len(opponents),
                "inside_base_pool": sum(row["in_base_pool"] for row in opponents),
                "inside_more_pool": sum(row["in_more_pool"] for row in opponents)},
            "conditional_first_draws_skipped": sum(arm["conditional_outcome"]["initial_draw_would_stop"]
                and arm["conditional_outcome"]["initial_draw_conditioned_away"] for row in samples for arm in row["arms"].values())}


def verify_files(root, files):
    require(all(receipt(relative_file(root, name)) == pin for name, pin in files.items()), f"Published artifact changed: {root}")


def write_report(path, value):
    encoded = json.dumps(value, ensure_ascii=True, allow_nan=False, separators=(",", ":")) + "\n"
    require(len(encoded) <= 16 * 1024 * 1024, "Report exceeds the frozen JSON reader's 16 MiB limit")
    pending = path.with_name(path.name + "." + uuid.uuid4().hex + ".pending")
    try:
        with pending.open("x", encoding="utf-8", newline="\n") as stream:
            stream.write(encoded)
            stream.flush()
            os.fsync(stream.fileno())
        os.link(pending, path)
    finally:
        if pending.exists():
            pending.unlink()


def check_setup(output, protocol):
    marker = completed(output / "setup")
    require(marker is not None, "Missing published setup")
    row = read_json(marker)
    require(row["schema"] == SCHEMA and row["protocol"] == receipt(output / "protocol.json") and row["java_parity_verified"] is True,
            "Setup protocol differs")
    require({p.relative_to(marker.parent).as_posix() for p in marker.parent.rglob("*") if p.is_file() or p.is_symlink()}
            == {*row["files"], "setup.json"}, "Setup file set changed")
    verify_files(marker.parent, row["files"])
    verify_files(marker.parent, {name: {k: pin[k] for k in ("bytes", "sha256")} for name, pin in protocol["copies"].items()})
    return marker.parent, row


def prepare_setup(output, protocol, command):
    if completed(output / "setup") is None:
        require(completed(output) is None, "Published diagnostic has no setup")
        work = attempt(output / "setup")
        for name, pin in protocol["copies"].items():
            path = relative_file(work, name)
            path.parent.mkdir(parents=True, exist_ok=True)
            require(freeze(pin["file"], path) == {k: pin[k] for k in ("bytes", "sha256")}, "Frozen model changed")
        classes, empty = work / "classes", work / "empty-sourcepath"
        classes.mkdir()
        empty.mkdir()
        process([protocol["compiler"]["file"], "--release", "25", "-encoding", "UTF-8", "-classpath", command[-1],
                 "-sourcepath", empty, "-implicit:none", "-d", classes, output / "runner" / JAVA],
                work / "compile.log", output, "ACTION VALUE BUILD")
        for kind, app, extra in (("policy", "testing.selfcheck.GruPolicySelfCheck", [work / "anchor.bin"]),
                                  ("value", "testing.selfcheck.NeuralValueParitySelfCheck", [])):
            process(command + [app, work / kind, *extra], work / f"{kind}-parity.log", output, kind.upper() + " PARITY")
        files = {p.relative_to(work).as_posix(): receipt(p) for p in sorted(work.rglob("*")) if p.is_file()}
        write_json(work / "setup.json", {"schema": SCHEMA, "protocol": receipt(output / "protocol.json"),
                                       "java_parity_verified": True, "files": files})
        publish(output / "setup", work / "setup.json")
    return check_setup(output, protocol)


def run(source, candidate_match, output, workers=12, resume=False):
    source, candidate_match, output = (Path(p).absolute() for p in (source, candidate_match, output))
    integer(workers, 1, 12, "workers")
    require(receipt(source / ".run.lock")["bytes"] == 1, "Missing existing source lock")
    frozen = (source / "runtime").resolve()
    require(all(Path(path).resolve().is_relative_to(frozen)
                for name, module in tuple(sys.modules.items()) if name in ("training", "neural") or name.startswith(("training.", "neural."))
                for path in ([module.__file__] if module.__file__ else module.__path__)),
            "Execute action_value_check.py by file path to use the frozen packages")
    preliminary = read_json(relative_file(candidate_match, "result.json"))
    require(preliminary["schema"] == PRIOR and completed(candidate_match) == candidate_match / "result.json",
            "Expected a published candidate comparison")
    for root in {source, candidate_match, *(Path(p).parent for p in preliminary["input_receipts"] if Path(p).name == "result.json")}:
        a, b = root.resolve(), output.resolve()
        require(a != b and a not in b.parents and b not in a.parents, "Use an output outside all inputs")
    relative_file(output, "protocol.json")
    require(output.parent.is_dir() and (output.is_dir() if resume else not output.exists()), "Use a new output directory, or --resume")
    if resume:
        require((output / "protocol.json").is_file() and receipt(output / ".run.lock")["bytes"] == 1,
                "No sealed protocol; preserve this output and use a new directory")
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "Source learning is incomplete")
        java, compiler = jdk(Path(plan["java"]).parent.parent)
        require(java == plan["java"], "Java identity changed")
        if not resume:
            output.mkdir()
        with locked(output / ".run.lock"):
            origins = {"training/action_value_check.py": Path(__file__), JAVA: Path(__file__).parents[1] / JAVA}
            origins.update({f"training/{name}": relative_file(candidate_match, f"runner/training/{name}") for name in HELPERS})
            runner, runner_pins = output / "runner", {}
            for name, origin in origins.items():
                pin = receipt(origin)
                require(Path(name).name not in HELPERS or pin == preliminary["runner"][name], "Archived helper changed")
                if not resume:
                    (runner / name).parent.mkdir(parents=True, exist_ok=True)
                    freeze(origin, runner / name)
                require(receipt(runner / name) == pin, "Runner changed")
                runner_pins[name] = pin
            previous, iterations, helper, ledger_helper, statistics = [
                module_file(runner / "training" / name, "training.action_value_" + name[:-3]) for name in HELPERS]
            pins = {}
            source_pin = helper.remember(source / "protocol.json", pins)
            helper.remember(candidate_match / "complete.json", pins)
            prior = helper.completed(candidate_match, PRIOR, source_pin, pins)
            require(prior == preliminary and prior["source_run"] == str(source) and prior["source_settings"] == plan["settings"]
                    and prior["source_round"] == settings.rounds and prior["parent_round"] == settings.rounds - 1
                    and prior["iterations"] == settings.evaluation_iterations
                    and prior["candidates"] == {"BASE": settings.candidates, "MORE": settings.candidates * 4}
                    and prior["auxiliary_candidates"] == settings.auxiliary_candidates == settings.candidates
                    and prior["game_ender"] == settings.game_ender and prior["phase_dispatch"] == previous.DISPATCH
                    and all(prior[key] is True for key in ("probe_gate_verified", "replay_verified", "java_parity_verified"))
                    and all(prior[key] is False for key in ("training_performed", "promotion_performed", "incumbent_updated")),
                    "Previous experiment boundary differs")
            require(previous.probe_summary([row["result"] for row in prior["probes"]], prior) == prior["probe_summary"],
                    "Previous probe summaries differ")
            for path, pin in prior["input_receipts"].items():
                helper.remember(Path(path), pins, pin)
            verify_files(candidate_match / "runner", prior["runner"])
            verify_files(candidate_match, prior["artifacts"])
            parent, metadata = snapshot_path(source, settings.rounds - 1)
            helper.remember(parent / "snapshot.json", pins)
            require(prior["common_models"] == metadata["inference_identities"], "Parent model identities differ")
            assets = {"anchor.bin": source / "assets/anchor.bin",
                      "opponent_policy.bin": source / "assets/incumbent/policy-java/model.bin",
                      "opponent_value.bin": source / "assets/incumbent/value.bin"}
            require(set(prior["copies"]) == {*assets, *(f"{kind}/{name}" for kind in ("policy", "value")
                            for name in ("model.bin", "export.json", "parity.bin"))}, "Unexpected model copy set")
            for name, pin in prior["copies"].items():
                path = assets[name] if name in assets else parent / (name.split("/")[0] + "-java") / name.split("/")[1]
                require(str(path) == pin["file"], "Frozen model source path differs")
                helper.remember(path, pins, {k: pin[k] for k in ("bytes", "sha256")})
            for wrapper in prior["probes"]:
                file = relative_file(candidate_match, wrapper["directory"] + "/result.json")
                require(helper.document(file, pins, wrapper["receipt"]) == wrapper["result"], "Saved probe differs")
                request = helper.document(file.parent.parent / "request.json", pins, wrapper["result"]["request"])
                previous.check_native(file, request, True)
            ledger = Path(plan["seeds"]["ledger"]).absolute()
            ledger_pin, reservations = ledger_helper.ledger_ranges(ledger)
            helper.remember(ledger, pins, ledger_pin)
            require({"run": plan["run_id"], "first": plan["seeds"]["first"], "last": plan["seeds"]["last"]} in reservations,
                    "Source ledger reservation is absent")
            positions, repeats = selection(prior), 2 if settings.development else 8
            excluded = [*prior["seeds"], *prior["excluded_diagnostic_seeds"]]
            jobs = schedule(source_pin["sha256"], prior["common_models"], prior["protocol_sha256"],
                            positions, repeats, excluded, reservations)
            protocol = {"schema": SCHEMA, "source_run": str(source), "candidate_match": str(candidate_match),
                "source_protocol": source_pin, "source_settings": plan["settings"], "parent_round": settings.rounds - 1,
                "common_models": prior["common_models"], "copies": prior["copies"], "runner": runner_pins, "input_receipts": pins,
                "compiler": {"file": compiler, **receipt(compiler)}, "workers": workers, "development": settings.development,
                "positions": positions, "repeats": repeats, "jobs": jobs, "paired_samples": len(jobs),
                "continuations": 2 * len(jobs), "maximum_continuations": 672,
                "candidates": settings.candidates, "more_candidates": settings.candidates * 4,
                "iterations": settings.evaluation_iterations, "auxiliary_candidates": settings.candidates,
                "game_ender": settings.game_ender, "target_contract": TARGET,
                "selection_uses_scores": False, "selection": "EXISTING_MOVEMENT_PROBES_WITH_IDENTICAL_ACTION_ZERO_CONTRASTS",
                "uncertainty_unit": "SOURCE_EVALUATION_ARCHIVE", "archive_groups": 14,
                "primary_metric": "MORE_MINUS_BASE_CONDITIONAL_CONTINUATION_SOS",
                "value_metric": "PREDICTED_ADVANTAGE_MINUS_CONDITIONAL_CONTINUATION_ADVANTAGE",
                "excluded_diagnostic_seeds": excluded, "seed_ledger": {"file": str(ledger), **ledger_pin},
                "screened_reservations": reservations, "game_seeds_reserved": 0, "seed_ledger_modified": False,
                "training_performed": False, "optimizer_states_loaded": False, "source_game_archives_opened": False,
                "prior_evaluation_archives_opened": 14, "evaluation_archives_used_for_training": False,
                "promotion_performed": False, "incumbent_updated": False, "checkpoint_selection_performed": False,
                "automatic_follow_up_experiments": 0, "adaptive_sample_expansion": False,
                "stopping_rule": "CLOSE_DIAGNOSTIC_SEQUENCE_AFTER_THIS_COHORT; IMPLEMENT_A_SUPPORTED_FIX_OR_KEEP_BASELINE"}
            if resume:
                require(read_json(output / "protocol.json") == protocol, "Sealed diagnostic inputs or settings changed")
            else:
                write_json(output / "protocol.json", protocol)
            protocol_hash = receipt(output / "protocol.json")["sha256"]
            command = java_command(source, plan)
            work, setup = prepare_setup(output, protocol, command)
            command[-1] = str(work / "classes") + os.pathsep + command[-1]

            def verify_inputs():
                require(receipt(output / "protocol.json")["sha256"] == protocol_hash, "Protocol changed")
                load(source)
                require(snapshot_path(source, settings.rounds - 1) == (parent, metadata), "Parent snapshot changed")
                require(ledger_helper.ledger_ranges(ledger) == (ledger_pin, reservations), "Seed ledger changed")
                require(all(receipt(path) == pin for path, pin in pins.items()), "Input artifact changed")
                verify_files(candidate_match, prior["artifacts"])
                verify_files(candidate_match / "runner", prior["runner"])
                require(all(receipt(origins[name]) == pin == receipt(runner / name) for name, pin in runner_pins.items()),
                        "Runner or helper changed")
                require(receipt(compiler) == {k: protocol["compiler"][k] for k in ("bytes", "sha256")}
                        and check_setup(output, protocol) == (work, setup), "Compiler or setup changed")

            saved = helper.completed(output, SCHEMA, source_pin, {}) if completed(output) is not None else None
            if saved is not None:
                require(completed(output) == output / "result.json", "Unexpected publication marker")
                verify_files(output, saved["artifacts"])
            else:
                require(not (output / "result.json").exists(), "Unpublished final report; preserve it and use a new output")
            common = {"evaluation_only": True, "protocol_sha256": protocol_hash, "source_protocol_sha256": source_pin["sha256"],
                      "candidates": protocol["candidates"], "more_candidates": protocol["more_candidates"],
                      "iterations": protocol["iterations"], "game_ender": protocol["game_ender"],
                      **{role: {"file": str(work / name), **receipt(work / name)} for role, name in MODELS.items()}}
            prepared_requests = [{"schema": "jreferee-action-value-prepare-request-v1", **common,
                **{k: probe["result"][k] for k in ("pair", "power", "game_seed", "archive")},
                "probe": {"file": str(relative_file(candidate_match, probe["directory"] + "/result.json")), **probe["receipt"]},
                "candidate_protocol_sha256": prior["protocol_sha256"]} for probe in prior["probes"]]
            verify_inputs()

            def collect(expected, stop, preparing):
                stage, ordinal = ("roots", expected["pair"]) if preparing else ("samples", expected["job"])
                container = output / stage / f"{ordinal:05d}"
                marker = completed(container)
                reused = marker is not None
                if marker is None:
                    require(saved is None, "Published diagnostic has a missing native result")
                    trial = attempt(container)
                    write_json(trial / "request.json", expected)
                    process(command + [APP, "--prepare" if preparing else "--sample", trial / "request.json", trial / "native"],
                            trial / "process.log", output, f"{stage.upper()} {ordinal}", stop)
                    marker = trial / "native/result.json"
                row = read_json(marker)
                require(read_json(marker.parent.parent / "request.json") == expected and row["request"] == receipt(marker.parent.parent / "request.json")
                        and all(row[k] == expected[k] for k in ("protocol_sha256", "pair", "power", "game_seed"))
                        and row["complete"] is True and row["evaluation_only"] is True, "Native request or assignment differs")
                seats = prior["probes"][expected["pair"]]["result"]["seat_contract"]["BASE"]
                if preparing:
                    require(row["schema"] == "jreferee-action-value-roots-v1" and row["source_replay_verified"] is True
                            and row["selections_reproduced"] is True and 0 <= row["maximum_reproduction_error"] <= 1e-12
                            and row["base_seats"] == seats, "Movement reproduction gate failed")
                    wanted = [p for p in positions if p["pair"] == expected["pair"]]
                    require([p["phase_index"] for p in row["roots"]] == [p["phase_index"] for p in wanted], "Prepared cohort differs")
                    for root, pos in zip(row["roots"], wanted):
                        original = next(p for p in prior["probes"][pos["pair"]]["result"]["positions"] if p["phase_index"] == pos["phase_index"])
                        require(root["action_ids"] == pos["action_ids"] and root["changed"] is pos["changed"]
                                and root["state"] == original["state"] and root["modeled_pools"] == original["pools"], "Prepared root differs")
                else:
                    pos = next(p for p in positions if (p["pair"], p["phase_index"]) == (expected["pair"], expected["phase_index"]))
                    check_sample(row, expected, pos, seats)
                    require(set(row["files"]) == {f"{arm}/{name}" for arm in ARMS for name in ("transitions.jsonl", "history.json")},
                            "Sample payload set differs")
                    verify_files(marker.parent, row["files"])
                    if reused and saved is None:
                        verification = attempt(container / "verification")
                        process(command + [APP, "--verify", marker.parent.parent / "request.json", marker.parent],
                                verification / "replay.log", output, f"REPLAY {ordinal}", stop)
                if not reused:
                    publish(container, marker)
                return {"directory": marker.parent.relative_to(output).as_posix(), "receipt": receipt(marker), "result": row}, reused

            def collect_all(requests, preparing):
                if saved is not None:
                    return [collect(request, None, preparing) for request in requests]
                return parallel(requests, workers, lambda request, stop: collect(request, stop, preparing),
                                phase="ROOT REPRODUCTION" if preparing else "PAIRED CONTINUATIONS", unit="archives" if preparing else "samples")

            prepared = collect_all(prepared_requests, True)
            roots = [row for row, _ in prepared]
            verify_inputs()
            requests = [{"schema": "jreferee-action-value-sample-request-v1", **common, **job,
                         "roots": {"file": str(relative_file(output, roots[job["pair"]]["directory"] + "/result.json")),
                                   **roots[job["pair"]]["receipt"]}} for job in jobs]
            if saved is None:
                print(f"[ACTION VALUE] Gate passed; fixed {len(jobs)} pairs / {2*len(jobs)} continuations, "
                      f"{workers} workers. No sample expansion or automatic follow-up.", flush=True)
            collected = collect_all(requests, False)
            samples = [row for row, _ in collected]
            summary = summarize([row["result"] for row in samples], protocol, statistics.rotation_interval)
            paths = [output / "setup/complete.json", work / "setup.json", *(relative_file(work, name) for name in setup["files"])]
            for stage, group in (("roots", roots), ("samples", samples)):
                for row in group:
                    directory = relative_file(output, row["directory"])
                    ordinal = row["result"]["pair" if stage == "roots" else "job"]
                    paths.extend([directory / "result.json", directory.parent / "request.json", output / stage / f"{ordinal:05d}/complete.json"])
                    paths.extend(relative_file(directory, name) for name in row["result"].get("files", {}))
            artifacts = {path.relative_to(output).as_posix(): receipt(path) for path in paths}
            verify_files(output, artifacts)
            verify_inputs()
            if saved is not None:
                require(saved["roots"] == roots and saved["samples"] == samples and saved["summary"] == summary
                        and saved["artifacts"] == artifacts and saved["replay_verified"] is True and saved["root_gate_verified"] is True,
                        "Saved roots, samples or statistics differ")
                print(f"[ACTION VALUE] Already complete; send {output / 'result.json'}", flush=True)
                return saved
            result = {**protocol, "protocol_sha256": protocol_hash, "state": "COMPLETED", "summary": summary,
                      "roots": roots, "samples": samples, "artifacts": artifacts, "root_gate_verified": True,
                      "java_parity_verified": True, "replay_verified": True,
                      "reused_root_archives": sum(reused for _, reused in prepared), "reused_samples": sum(reused for _, reused in collected),
                      "generated_continuations_this_attempt": 2 * sum(not reused for _, reused in collected),
                      "interpretation": "Diagnostic action contrasts on the preselected probe cohort, with equal archive weighting. "
                        "Fresh actual-opponent orders are shared within each pair. The frozen uniform auxiliary bridge is retained; "
                        "the first movement stopping probability is integrated exactly, and continuation is conditional on survival. "
                        "Historical search Q means are used only for reproduction. Differences can reflect value error or "
                        "continuation-policy mismatch. Pool coverage is descriptive. These intervals do not establish playing strength "
                        "or a pure network defect. End this diagnostic sequence; implement a supported concrete fix or retain baseline."}
            write_report(output / "result.json", result)
            require(read_json(output / "result.json") == result, "Result readback differs")
            publish(output, output / "result.json")
    print(f"[ACTION VALUE] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    run(args.run, args.candidate_match, args.output, args.workers, args.resume)