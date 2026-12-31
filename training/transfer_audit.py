"""Read-only policy distillation and conditioning audit on frozen validation targets."""

import argparse
from dataclasses import replace
import json
import math
import os
from pathlib import Path
import sys

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--device", choices=("cpu", "cuda"))
    args = parser.parse_args()
    if "training" in sys.modules or "neural" in sys.modules:
        parser.error("Execute training/transfer_audit.py as a file so it can load the source's frozen packages.")
    sys.dont_write_bytecode = True
    runtime = args.run.absolute() / "runtime"
    if not (runtime / "training/experiment.py").is_file():
        parser.error("The source campaign has no frozen training runtime.")
    sys.path.insert(0, str(runtime))

import torch

from neural.self_play_cache import POWERS, integer, require
from neural.self_play_data import candidate_chunks, type_features, type_specification
from neural.self_play_model import CandidateBatch, joint_log_probabilities, load_start
from neural import self_play_train
from training.artifacts import freeze, locked, read_json, receipt, relative_file, write_json
from training.data import GameTargets
from training.experiment import load, request_for, snapshot_path, status
from training.learner import policy_settings
from training.runtime import jdk, parallel, process


SCHEMA = "jreferee-policy-transfer-audit-v1"
MODES = ("RECORDED", "DEPLOYMENT")
METRICS = ("full_action_ce_nats", "teacher_entropy_nats", "negative_log_pool_mass_nats",
           "conditional_pool_kl_nats", "pool_mass", "conditional_pool_tv", "ce_per_unit_nats")
LOSS_TOLERANCE = {"rel_tol": 2e-5, "abs_tol": 2e-6}


def policy_metrics(logp, target, units):
    require(len(logp) == len(target) > 0 and units > 0
            and all(math.isfinite(value) and value <= 1e-6 for value in logp)
            and all(math.isfinite(q) and 0 <= q <= 1 for q in target)
            and math.isclose(math.fsum(target), 1, abs_tol=1e-9), "Invalid action probabilities")
    largest = max(logp)
    log_mass = largest + math.log(math.fsum(math.exp(value - largest) for value in logp))
    require(log_mass <= 1e-5, "Distinct candidate actions exceed total policy probability")
    conditional = [math.exp(value - log_mass) for value in logp]
    ce = -math.fsum(q * value for q, value in zip(target, logp))
    entropy = -math.fsum(q * math.log(q) for q in target if q > 0)
    kl = ce + log_mass - entropy
    require(kl >= -1e-6, "Negative conditional KL beyond floating-point tolerance")
    return {
        "full_action_ce_nats": ce, "teacher_entropy_nats": entropy,
        "negative_log_pool_mass_nats": -log_mass, "conditional_pool_kl_nats": kl,
        "pool_mass": math.exp(log_mass),
        "conditional_pool_tv": 0.5 * math.fsum(abs(p - q) for p, q in zip(conditional, target)),
        "ce_per_unit_nats": ce / units,
    }, conditional


@torch.inference_mode()
def score_candidates(model, roots, settings):
    # Include zero-target candidates when measuring the policy mass of the whole pool.
    scoring = [replace(root, probabilities=(1 / len(root.actions),) * len(root.actions)) for root in roots]
    result = [[None] * len(root.actions) for root in roots]
    for chunk in candidate_chunks(scoring, settings.candidate_batch_size, settings.max_options):
        batch = CandidateBatch.from_chunk(scoring, chunk, settings.device)
        joint = joint_log_probabilities(model, batch).cpu().tolist()
        for (root_index, candidate), value in zip(chunk.references, joint):
            require(result[root_index][candidate] is None, "Candidate scored twice")
            result[root_index][candidate] = value
    require(all(value is not None for values in result for value in values), "Incomplete candidate scoring")
    return result


def deployment_name(root):
    return "OPENING" if root.context[1:] == (1, 1901) else "STANDARD"


def conditioned(root, description):
    return replace(root, type_ids=tuple(description["type_ids"]), types=tuple(description["types"]))


def summary(rows, names=METRICS, *, quantiles=True):
    require(rows, "Cannot summarize empty validation roots")
    games = {}
    for row in rows:
        games.setdefault(row["game"], []).append(row)
    result = {
        "roots": len(rows), "games": len(games),
        "root_mean": {name: math.fsum(row[name] for row in rows) / len(rows) for name in names},
        "game_mean": {name: math.fsum(math.fsum(row[name] for row in group) / len(group)
                                     for group in games.values()) / len(games) for name in names},
    }
    if names == METRICS and quantiles:
        values = sorted(row["pool_mass"] for row in rows)
        result["pool_mass_quantiles"] = {str(q): values[round(q * (len(values) - 1))] for q in (0.1, 0.5, 0.9)}
    return result


def grouped(rows):
    result = {"overall": summary(rows)}
    for field in ("power", "deployment_profile", "recorded_type", "unit_bucket"):
        groups = {}
        for row in rows:
            groups.setdefault(row[field], []).append(row)
        result["by_" + field] = {name: summary(group) for name, group in sorted(groups.items())}
    return result


def changes(before, after, names=METRICS):
    require(len(before) == len(after), "Unpaired checkpoint diagnostics")
    rows = []
    for left, right in zip(before, after):
        require(left["key"] == right["key"], "Diagnostic roots differ")
        rows.append({"game": left["game"], **{name: right[name] - left[name] for name in names}})
    return summary(rows, names, quantiles=False)


def java_types(source, output, plan, java_source):
    java, compiler = jdk(Path(plan["java"]).parent.parent)
    require(java == plan["java"], "Java executable differs from the source")
    classes, empty = output / "build/classes", output / "build/empty-sourcepath"
    classes.mkdir(parents=True)
    empty.mkdir()
    classpath = os.pathsep.join(str(relative_file(source, pin["file"])) for pin in plan["classpath"])
    process([compiler, "--release", "25", "-encoding", "UTF-8", "-classpath", classpath,
             "-sourcepath", empty, "-implicit:none", "-d", classes, java_source],
            output / "build/compile.log", output, "TYPE EXPORT BUILD")
    process([java, "-Xmx256m", "-cp", str(classes) + os.pathsep + classpath, "_app.LearningTransferTypesApp"],
            output / "types.json", output, "FROZEN TYPE EXPORT")
    types = read_json(output / "types.json")
    require(types["schema"] == "jreferee-transfer-types-v1"
            and types["type_specification"] == type_specification()
            and types["deployment_output"] == "AVERAGE"
            and types["deployment_selector"] == "OPENING_AT_1901_SPRING_MOVEMENT_ELSE_STANDARD"
            and set(types["deployment"]) == {"OPENING", "STANDARD"}, "Unsupported frozen type contract")
    return types


def validation_games(source, plan, settings, parent, workers):
    path = source / "rounds" / f"{settings.rounds:04d}" / "collection.json"
    pin = receipt(path)
    collection = read_json(path, pin)
    assigned = plan["rounds"][-1]["games"]
    require(collection["complete"] is True and collection["round"] == settings.rounds
            and collection["schema"] == plan["schema"]
            and collection["protocol_sha256"] == receipt(source / "protocol.json")["sha256"]
            and collection["parent_snapshot"] == receipt(parent / "snapshot.json")
            and collection["historical_payloads_opened"] is False
            and collection["evaluation_games_opened"] is False
            and [{"seed": row["seed"], "split": row["split"]} for row in collection["games"]] == assigned,
            "Collection differs from its frozen assignment")
    selected = [row for row in collection["games"] if row["split"] == "VALIDATION"]
    require(len(selected) == settings.validation_games, "Incomplete validation cohort")

    def read(row, stop):
        require(not stop.is_set(), "Validation read cancelled")
        manifest = relative_file(source, row["file"])
        require(receipt(manifest) == row["receipt"], "Validation manifest changed")
        expected = request_for(source, plan, settings, settings.rounds,
                               {"seed": row["seed"], "split": "VALIDATION"}, parent)
        return GameTargets(manifest.parent, expected)

    games = parallel(selected, workers, read, phase="AUDIT", unit="validation games")
    require(len({game.key for game in games}) == len(games), "Duplicate validation game")
    return games, {"file": str(path), **pin}, selected


@torch.inference_mode()
def evaluate(model, references, types, settings, stream, checkpoint):
    require(getattr(model, "proposal_profile", None) is None,
            "This legacy conditioning audit does not score population-mixture proposals; "
            "use the native snapshot comparison for mixture checkpoints.")
    rows, shifts, max_error = {mode: [] for mode in MODES}, [], 0.0
    model.eval()
    allowed = [description for values in types["training"].values() for description in values]
    for start in range(0, len(references), settings.batch_size):
        selected = references[start:start + settings.batch_size]
        roots = [game.get(index).policies[power] for game, index, power in selected]
        for root in roots:
            require(any(root.type_ids == tuple(item["type_ids"]) and root.types == tuple(item["types"])
                        for item in allowed), "Recorded type differs from the frozen Java training profile")
            for description in (next(item for item in allowed if root.type_ids == tuple(item["type_ids"])
                                     and root.types == tuple(item["types"])),
                                types["deployment"][deployment_name(root)]):
                require(tuple(description["features"]) == type_features(conditioned(root, description)),
                        "Java and Python conditioning features differ")
        deployed = [conditioned(root, types["deployment"][deployment_name(root)]) for root in roots]
        scores = {mode: score_candidates(model, inputs, settings)
                  for mode, inputs in (("RECORDED", roots), ("DEPLOYMENT", deployed))}
        original = self_play_train._cross_entropies(model, roots, settings)
        for index, (root, (game, position, _)) in enumerate(zip(roots, selected)):
            units = len(root.locations)
            metadata = {
                "key": f"{game.seed}:{position}:{root.context[0]}", "game": game.key,
                "seed": str(game.seed), "position": position, "power": POWERS[root.context[0]],
                "units": units, "candidates": len(root.actions),
                "unit_bucket": "1-3" if units <= 3 else "4-6" if units <= 6 else "7+",
                "recorded_type": f"{game.request['profile']}/lambda={root.types[0]}",
                "deployment_profile": deployment_name(root),
            }
            conditionals = {}
            for mode in MODES:
                metrics, conditionals[mode] = policy_metrics(scores[mode][index], root.probabilities, units)
                row = {**metadata, **metrics}
                rows[mode].append(row)
                stream.write(json.dumps({"checkpoint_round": checkpoint, "conditioning": mode, **row},
                                        allow_nan=False) + "\n")
            error = abs(rows["RECORDED"][-1]["full_action_ce_nats"] - original[index])
            max_error = max(max_error, error)
            require(math.isclose(rows["RECORDED"][-1]["full_action_ce_nats"], original[index],
                                 **LOSS_TOLERANCE), "Audit differs from the frozen policy loss")
            shifts.append({
                **metadata, "conditional_policy_tv": 0.5 * math.fsum(abs(a - b) for a, b in
                    zip(conditionals["RECORDED"], conditionals["DEPLOYMENT"])),
                "type_feature_l2": math.dist(type_features(root), type_features(deployed[index])),
            })
        if start == 0 or start + settings.batch_size >= len(references) or start % (100 * settings.batch_size) == 0:
            print(f"[AUDIT] Snapshot {checkpoint}: {min(start + settings.batch_size, len(references))}"
                  f"/{len(references)} roots, both conditioning modes", flush=True)
    return rows, shifts, max_error


def audit(source, output, workers=8, device=None):
    source, output = Path(source).absolute(), Path(output).absolute()
    integer(workers, 1, 8, "validation read workers")
    resolved_source, resolved_output = source.resolve(), output.resolve()
    require(resolved_source != resolved_output and resolved_source not in resolved_output.parents
            and resolved_output not in resolved_source.parents,
            "Use a separate audit directory outside the source campaign")
    relative_file(source, "protocol.json")
    relative_file(output, "protocol.json")
    require(not output.exists() and output.parent.is_dir(), "Choose an unused output directory")
    root = Path(__file__).resolve().parent.parent
    exporter = root / "src/_app/LearningTransferTypesApp.java"
    receipt(exporter)
    require(receipt(source / ".run.lock")["bytes"] == 1, "The source must have its existing campaign lock")
    with locked(source / ".run.lock"):
        plan, settings = load(source)
        require(status(source, plan)["learning_complete"] is True, "The source campaign must be complete")
        source_pin = receipt(source / "protocol.json")
        roles = {"INITIAL": 0, "PARENT": settings.rounds - 1, "FINAL": settings.rounds}
        snapshots = {number: snapshot_path(source, number) for number in sorted(set(roles.values()))}
        parent = snapshots[roles["PARENT"]][0]
        final, metadata = snapshots[roles["FINAL"]]
        training = read_json(final / "training.json", metadata["files"]["training.json"])
        output.mkdir()
        (output / "runner/training").mkdir(parents=True)
        (output / "runner/src/_app").mkdir(parents=True)
        runner_pin = freeze(Path(__file__), output / "runner/training/transfer_audit.py")
        exporter_pin = freeze(exporter, output / "runner/src/_app/LearningTransferTypesApp.java")
        types = java_types(source, output, plan, output / "runner/src/_app/LearningTransferTypesApp.java")
        games, collection_pin, selected = validation_games(source, plan, settings, parent, workers)
        references = [(game, index, power) for game in games for index in range(len(game.offsets))
                      for power in range(game.policy_counts[index])]
        require(references, "The validation cohort has no policy roots")
        runtime_settings = replace(policy_settings(settings, settings.rounds), device=device or settings.device)
        runtime = self_play_train.configure(runtime_settings)
        anchor = receipt(source / "assets/anchor.bin")["sha256"]
        checkpoints = {str(number): {"policy": receipt(path / "policy.pt"),
                                     "snapshot": receipt(path / "snapshot.json")}
                       for number, (path, _) in snapshots.items()}
        protocol = {
            "schema": SCHEMA, "source_run": str(source), "source_protocol": source_pin,
            "validation_round": settings.rounds, "roles": roles, "checkpoints": checkpoints,
            "collection": collection_pin, "validation_games": selected,
            "validation_read_workers": workers, "inference_processes": 1, "runtime": runtime,
            "batching": {name: getattr(runtime_settings, name) for name in
                         ("batch_size", "candidate_batch_size", "max_options", "threads", "device")},
            "runner": runner_pin, "type_exporter": exporter_pin,
            "frozen_java_classpath": plan["classpath"], "types": receipt(output / "types.json"),
            "training_performed": False, "new_games": 0, "seeds_reserved": 0,
            "train_payloads_opened": False, "evaluation_match_payloads_opened": False,
            "promotion_performed": False, "checkpoint_selection_performed": False,
            "validation_loss_tolerance": LOSS_TOLERANCE,
        }
        write_json(output / "protocol.json", protocol)
        results, measured = {}, {}
        with (output / "root-metrics.jsonl").open("x", encoding="utf-8", newline="\n") as stream:
            for number, (path, _) in snapshots.items():
                model, _, _ = load_start(path / "policy.pt", games[0].spec, anchor, settings.seed)
                model.to(runtime_settings.device)
                rows, shifts, max_error = evaluate(model, references, types, runtime_settings, stream, number)
                measured[number] = rows
                results[str(number)] = {
                    **checkpoints[str(number)],
                    **{mode: grouped(rows[mode]) for mode in MODES},
                    "deployment_minus_recorded": changes(rows["RECORDED"], rows["DEPLOYMENT"]),
                    "conditioning_sensitivity": summary(shifts, ("conditional_policy_tv", "type_feature_l2")),
                    "maximum_frozen_loss_difference": max_error,
                }
                del model
        reproduction = {}
        for role, field in (("PARENT", "initial_validation"), ("FINAL", "validation")):
            wanted = training[field]["policy_cross_entropy"]
            actual = results[str(roles[role])]["RECORDED"]["overall"]
            root_mean, game_mean = (actual[key]["full_action_ce_nats"] for key in ("root_mean", "game_mean"))
            require(actual["roots"] == wanted["examples"] and actual["games"] == wanted["games"],
                    f"{role} validation cohort differs: {actual['roots']} roots/{actual['games']} games "
                    f"versus saved {wanted['examples']} roots/{wanted['games']} games")
            require(math.isclose(root_mean, wanted["mean"], **LOSS_TOLERANCE)
                    and math.isclose(game_mean, wanted["game_mean"], **LOSS_TOLERANCE),
                    f"Saved training validation loss did not reproduce for {role}: "
                    f"root mean {root_mean} versus {wanted['mean']}; game mean {game_mean} versus {wanted['game_mean']}")
            reproduction[role] = {"saved": wanted, "reproduced": True,
                                  "root_mean": actual["root_mean"]["full_action_ce_nats"],
                                  "game_mean": actual["game_mean"]["full_action_ce_nats"]}
        load(source)
        require(receipt(source / "protocol.json") == source_pin
                and receipt(Path(collection_pin["file"])) == {key: collection_pin[key] for key in ("bytes", "sha256")},
                "Source protocol or collection changed during the audit")
        for number, (path, _) in snapshots.items():
            require(snapshot_path(source, number)[0] == path
                    and receipt(path / "snapshot.json") == checkpoints[str(number)]["snapshot"],
                    "Source snapshot changed during the audit")
        for game in games:
            game.verify()
        require(receipt(Path(__file__)) == runner_pin and receipt(exporter) == exporter_pin,
                "Audit sources changed during execution")
        result = {
            **protocol, "state": "COMPLETED", "protocol_sha256": receipt(output / "protocol.json")["sha256"],
            "evidence": "DEVELOPMENT_ONLY" if settings.development else "EXISTING_VALIDATION_DIAGNOSTIC",
            "cohort": {"games": len(games), "positions": sum(len(game.offsets) for game in games),
                       "policy_roots": len(references), "split": "VALIDATION"},
            "loss_decomposition": "full_action_CE = teacher_entropy + conditional_pool_KL - log(pool_mass)",
            "conditioning_caveat": "Deployment inputs are scored against unchanged training-profile targets; "
                                  "these sensitivity measurements provide no deployment-search ground truth "
                                  "or playing-strength evidence.",
            "types": types, "checkpoints": results, "training_loss_reproduction": reproduction,
            "changes": {name: {mode: changes(measured[roles[left]][mode], measured[roles["FINAL"]][mode])
                               for mode in MODES}
                        for name, left in (("FINAL_MINUS_INITIAL", "INITIAL"), ("FINAL_MINUS_PARENT", "PARENT"))},
            "root_metrics": {"file": "root-metrics.jsonl", **receipt(output / "root-metrics.jsonl")},
        }
        write_json(output / "result.json", result)
    print(f"[AUDIT] Complete; send {output / 'result.json'}", flush=True)
    return result


if __name__ == "__main__":
    audit(args.run, args.output, args.workers, args.device)