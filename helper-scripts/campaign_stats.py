#!/usr/bin/env python3
"""Print read-only statistics for one or more JReferee learning campaigns.

Examples from the project root (Python 3.10+, standard library only):
  python -B helper-scripts/campaign_stats.py data/learning-stochastic-012
  python -B helper-scripts/campaign_stats.py --rounds data/learning-stochastic-01?

Paths are relative to the current working directory. Quoted wildcard patterns
also work, including in PowerShell. Each campaign is reported separately,
followed by mean changes across all successfully read directories.

Colors: green = favorable evidence or lower diagnostic loss; red = unfavorable
evidence, higher loss, or error; yellow = inconclusive, incomplete, or caution;
cyan = informational. Loss colors describe direction, without significance
testing. Colors default to terminal output only; --color always/never overrides
auto detection. Auto honors NO_COLOR and TERM=dumb. Redirected output is plain.

Prefers protocol.json, identity.json and published snapshots/*/complete.json,
following receipts to snapshot.json and training.json. Reads comparison.json
(or evaluation.json), its native manifest, and historical replay metadata.
For a directory containing only continuation-feedback.json, computes the
available statistics and explicitly labels this lower-evidence summary mode.

Recomputes two-sided 95% t intervals from independent seven-power rotation
deltas. Validation changes compare each round's before/after diagnostics on
that round's held-out games; positive CE/MSE changes mean worsening. The mean
change weights rounds equally. Per-power intervals remain exploratory.

The final summary gives equal weight to each directory's mean change, and also
shows validation changes averaged over all published rounds. Incomplete runs
contribute their available updates. Skipped/missing comparisons and failed
directories are excluded with counts; duplicate paths are counted once.
Cross-campaign SoS means are descriptive, with no pooled interval or promotion
verdict. Different campaigns may have different references and opponents.

Reports published rounds of unfinished campaigns; missing data and corrupt
receipts are errors. It reads no model tensors, game archives, or seed ledger,
imports no campaign code, and performs no writes, training, or promotion.
Reported optimizer counters cannot establish equality of Adam tensors.
Exit code 1 means at least one directory failed; other directories still run.
"""

import argparse
from collections import Counter
import glob
import hashlib
import json
import math
import os
from pathlib import Path
import sys


POWERS = ("ENGLAND", "FRANCE", "GERMANY", "ITALY", "AUSTRIA", "RUSSIA", "TURKEY")
ROLES = ("policy", "value")
METRICS = ("policy_cross_entropy", "value_mse")
T975 = (
    12.706204736, 4.302652730, 3.182446305, 2.776445105, 2.570581836, 2.446911851,
    2.364624251, 2.306004135, 2.262157163, 2.228138852, 2.200985160, 2.178812830,
    2.160368656, 2.144786688, 2.131449546, 2.119905299, 2.109815578, 2.100922040,
    2.093024054, 2.085963447, 2.079613845, 2.073873068, 2.068657610, 2.063898562,
    2.059538553, 2.055529439, 2.051830516, 2.048407142, 2.045229642, 2.042272456,
    2.039513446,
)


def windows_color(stream):
    import ctypes
    from ctypes import wintypes
    import msvcrt

    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.GetConsoleMode.argtypes = (wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD))
    kernel.GetConsoleMode.restype = wintypes.BOOL
    kernel.SetConsoleMode.argtypes = (wintypes.HANDLE, wintypes.DWORD)
    kernel.SetConsoleMode.restype = wintypes.BOOL
    handle = msvcrt.get_osfhandle(stream.fileno())
    mode = wintypes.DWORD()
    enable_virtual_terminal_processing = 0x0004
    return bool(kernel.GetConsoleMode(handle, ctypes.byref(mode))
                and kernel.SetConsoleMode(handle, mode.value | enable_virtual_terminal_processing))


def color_enabled(stream, mode):
    if mode == "never":
        return False
    if mode == "auto" and (os.environ.get("NO_COLOR") or os.environ.get("TERM") == "dumb" or not stream.isatty()):
        return False
    if os.name == "nt" and stream.isatty():
        supported = windows_color(stream)
        return supported or mode == "always"
    return mode == "always" or stream.isatty()


class Colors:
    def __init__(self, enabled=False):
        self.enabled = enabled

    def __call__(self, text, tone="neutral"):
        codes = {"good": "32", "bad": "31", "caution": "33", "info": "36", "heading": "1;36"}
        if self.enabled and tone in codes:
            return f"\033[{codes[tone]}m{text}\033[0m"
        return str(text)

    def loss(self, text, change):
        return self(text, "good" if change < 0 else "bad" if change > 0 else "neutral")


def evidence_tone(comparison):
    if comparison["state"] != "COMPLETED" or comparison["report"]["evidence"] == "DEVELOPMENT_ONLY":
        return "caution"
    low, high = comparison["interval"]
    return "good" if low > 0 else "bad" if high < 0 else "caution"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def integer(value, name, minimum=0):
    require(type(value) is int and value >= minimum, f"Invalid {name}: {value!r}")
    return value


def number(value, name):
    require(type(value) in (int, float) and math.isfinite(value), f"Invalid {name}: {value!r}")
    return value


def same_number(actual, expected, name):
    require(math.isclose(number(actual, name), expected, rel_tol=1e-10, abs_tol=1e-12),
            f"{name} differs: recorded {actual}, calculated {expected}")


def digest(raw):
    return {"bytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()}


def member(root, name):
    require(type(name) is str and name and "\\" not in name and ":" not in name,
            f"Invalid relative artifact path: {name!r}")
    path = Path(name)
    require(not path.is_absolute() and ".." not in path.parts, f"Artifact escapes its directory: {name}")
    target = root / path
    require(target.resolve() == target, f"Linked artifact path: {target}")
    return target


class Reader:
    def __init__(self):
        self.receipts = {}

    @staticmethod
    def raw(path):
        require(path.is_file() and not path.is_symlink(), f"Missing regular file: {path}")
        with path.open("rb") as stream:
            raw = stream.read(16 * 1024 * 1024 + 1)
        require(len(raw) <= 16 * 1024 * 1024, f"JSON exceeds 16 MiB: {path}")
        return raw

    def read(self, path, expected=None):
        raw = self.raw(path)
        pin = digest(raw)
        require(expected is None or pin == expected, f"Receipt mismatch: {path}")
        require(path not in self.receipts or self.receipts[path] == pin, f"File changed while reading: {path}")
        self.receipts[path] = pin

        def pairs(items):
            result = {}
            for key, value in items:
                require(key not in result, f"Duplicate JSON key {key!r}: {path}")
                result[key] = value
            return result

        def invalid(value):
            raise ValueError(f"Nonfinite JSON number {value}: {path}")

        result = json.loads(raw.decode("utf-8-sig"), object_pairs_hook=pairs, parse_constant=invalid)
        require(type(result) is dict, f"Expected a JSON object: {path}")
        return result

    def published(self, directory):
        path = directory / "complete.json"
        if not path.exists():
            return None
        marker = self.read(path)
        target = member(directory, marker["file"])
        return target, self.read(target, marker["receipt"])

    def verify(self):
        for path, pin in self.receipts.items():
            require(digest(self.raw(path)) == pin, f"File changed during statistics collection: {path}")


def load_raw(root, reader):
    identity = reader.read(root / "identity.json")
    plan = reader.read(root / "protocol.json", identity["protocol"])
    require(identity["schema"] == plan["schema"] == "jreferee-policy-value-learning-v2"
            and identity["run_id"] == plan["run_id"], "Unsupported or inconsistent learning protocol")
    protocol = identity["protocol"]["sha256"]
    planned = integer(plan["settings"]["rounds"], "planned rounds", 1)
    require(planned <= 1000, "Planned round count exceeds the supported protocol")
    snapshots, rounds = [], []
    gap = False
    for index in range(planned + 1):
        published = reader.published(root / "snapshots" / f"{index:04d}")
        if published is None:
            gap = True
            continue
        require(not gap, f"Published snapshots have a gap before round {index}")
        path, meta = published
        require(path.name == "snapshot.json" and meta["round"] == index
                and meta["protocol_sha256"] == protocol, f"Snapshot {index} belongs to another round/protocol")
        report = reader.read(path.parent / "training.json", meta["files"]["training.json"])
        require(report["complete"] is True and report["protocol_sha256"] == protocol,
                f"Incomplete or different training report in round {index}")
        snapshots.append({"round": index, "inference_identities": meta["inference_identities"],
                          "receipt": reader.receipts[path]})
        if index:
            require(report["round"] == index and report["settings"] == plan["settings"]
                    and report["before"] == snapshots[-2]["inference_identities"]
                    and report["after"] == meta["inference_identities"], f"Round {index} lineage/settings differ")
            rounds.append(report)
    initial = ({role: rounds[0]["optimizer_steps"][role] - rounds[0]["round_optimizer_steps"][role]
                for role in ROLES} if rounds else None)
    if initial is not None and plan["parent"] is not None:
        pin = next(row for row in plan["inputs"] if row["file"] == "assets/learner/training.json")
        parent = reader.read(root / pin["file"], {key: pin[key] for key in ("bytes", "sha256")})
        require(initial == parent["optimizer_steps"], "Initial optimizer counters differ from the frozen parent")
    elif initial is not None:
        require(initial == dict.fromkeys(ROLES, 0), "New learner has nonzero initial optimizer counters")
    comparison = None
    for name in ("comparison.json", "evaluation.json"):
        if (root / name).exists():
            comparison = reader.read(root / name)
            break
    if comparison is not None:
        require(len(rounds) == planned, "A final comparison exists before all learning rounds are published")
        require(comparison["candidate_snapshot"] == snapshots[-1]["receipt"],
                "Comparison does not use the final published snapshot")
        if comparison["state"] == "COMPLETED":
            match = member(root, comparison["match"])
            native = reader.read(match / "manifest.json", comparison["manifest"])
            require(native["complete"] is True and native["evaluation_only"] is True
                    and native["games"] == comparison["games"], "Native comparison completion differs")
            for key in ("overall", "by_power", "endings", "score_semantics"):
                if key == "by_power" and key in comparison:
                    require(set(comparison[key]) == set(native[key]), "Native power breakdown differs")
                    for power, summary in native[key].items():
                        saved = comparison[key][power]
                        require(saved["rotation_deltas"] == summary["rotation_deltas"],
                                f"{power}: native rotation deltas differ")
                        for field in ("reference_mean", "candidate_mean", "mean_delta", "standard_error"):
                            same_number(saved[field], summary[field], power + " native " + field)
                elif key in comparison:
                    require(comparison[key] == native[key], f"Comparison and native {key} differ")
                elif key in native:
                    comparison[key] = native[key]
    return {
        "status": {"protocol_sha256": protocol, "planned_rounds": planned, "completed_rounds": len(rounds),
                   "learning_complete": len(rounds) == planned, "snapshots": snapshots},
        "comparison": comparison, "rounds": rounds, "initial_optimizer_steps": initial,
        "final_optimizer_steps": rounds[-1]["optimizer_steps"] if rounds else None,
    }, plan["settings"]


def load_campaign(root):
    reader = Reader()
    require(root.is_dir(), f"Campaign directory does not exist: {root}")
    raw = (root / "protocol.json").exists() or (root / "identity.json").exists()
    if raw:
        data, settings = load_raw(root, reader)
    else:
        data = reader.read(root / "continuation-feedback.json")
        require(data["schema"] == "jreferee-continuation-feedback-v1", "Unsupported feedback schema")
        settings = None
    summary = summarize(data, settings)
    if raw and summary["history"] is not None:
        published = reader.published(root / "historical-replay")
        require(published is not None, "Historical updates have no published replay declaration")
        path, declaration = published
        for report in data["rounds"]:
            selection = report["historical_replay"]["selection"]
            require(reader.receipts[path] == selection["declaration"], "Historical declaration receipt differs")
            require(selection["seeds"] == declaration["schedule"][report["round"] - 1]["seeds"],
                    f"Historical schedule differs in round {report['round']}")
        require(declaration["protocol_sha256"] == data["status"]["protocol_sha256"]
                and declaration["source"]["protocol"]["sha256"] == summary["history"]["source"],
                "Historical declaration belongs to a different campaign or source")
        games = declaration["games"]
        require(len({row["origin"]["seed"] for row in games}) == len(games), "Duplicate historical pool seed")
        require(all(row["origin"]["split"] == row["request"]["split"] == "TRAIN"
                    and row["request"]["protocol_sha256"] == summary["history"]["source"] for row in games),
                "Historical pool includes a different source or split")
        require(set(summary["history"]["uses"]) <= {row["origin"]["seed"] for row in games},
                "Historical selection is outside its declared pool")
        if summary["rounds"] == summary["planned"]:
            require(len(summary["history"]["uses"]) == len(games), "Completed replay omitted declared pool games")
        summary["history"]["planned_pool"] = len(games)
    reader.verify()
    summary["source_mode"] = "published metadata (receipts checked)" if raw else "feedback summary only"
    return summary


def rotation_statistics(summary, label):
    values = summary["rotation_deltas"]
    require(type(values) is list and 2 <= len(values) <= 32, f"{label}: expected 2-32 complete rotations")
    require(all(-1 <= number(value, label) <= 1 for value in values), f"{label}: score delta outside [-1,1]")
    n = len(values)
    mean = math.fsum(values) / n
    se = math.sqrt(math.fsum((value - mean) ** 2 for value in values) / (n - 1) / n)
    interval = [mean - T975[n - 2] * se, mean + T975[n - 2] * se]
    require(all(0 <= number(summary[key], label + " " + key) <= 1
                for key in ("reference_mean", "candidate_mean")), label + ": mean SoS outside [0,1]")
    same_number(summary["mean_delta"], mean, label + " mean")
    same_number(summary["standard_error"], se, label + " standard error")
    same_number(summary["candidate_mean"] - summary["reference_mean"], mean, label + " means")
    if "rotation_t_interval_95" in summary:
        require(len(summary["rotation_t_interval_95"]) == 2, label + ": invalid interval")
        for recorded, calculated in zip(summary["rotation_t_interval_95"], interval):
            same_number(recorded, calculated, label + " interval")
    return {"rotations": n, "mean": mean, "se": se, "interval": interval,
            "reference_mean": summary["reference_mean"], "candidate_mean": summary["candidate_mean"]}


def comparison_statistics(result, protocol, planned, settings):
    if result is None:
        return None
    require(result["protocol_sha256"] == protocol and result["checkpoint_round"] == planned,
            "Comparison belongs to another protocol/round")
    require(result["schema"] in ("jreferee-fixed-reference-comparison-v1", "jreferee-policy-value-learning-v2"),
            "Unsupported comparison schema")
    if result["state"] != "COMPLETED":
        skips = {"SKIPPED_REFERENCE_IDENTICAL": "IDENTICAL_REFERENCE_PARAMETERS",
                 "SKIPPED_NO_TRAINED_CHANGE": "NO_TRAINED_PARAMETER_CHANGE"}
        require(result["state"] in skips and result["games"] == 0
                and result["evidence"] == skips[result["state"]], "Invalid skipped comparison")
        return {"state": result["state"], "report": result}
    calculated = rotation_statistics(result["overall"], "Overall")
    require(result["games"] == 14 * calculated["rotations"], "Comparison game count differs from rotations")
    if settings is not None:
        require(calculated["rotations"] == settings["rotations"], "Comparison rotations differ from protocol")
    for key, value in (("mean_delta", calculated["mean"]), ("standard_error", calculated["se"])):
        same_number(result[key], value, key)
    require(len(result["rotation_t_interval_95"]) == 2, "Invalid overall interval")
    for recorded, value in zip(result["rotation_t_interval_95"], calculated["interval"]):
        same_number(recorded, value, "Overall interval")
    by_power = result.get("by_power")
    if by_power is not None:
        require(set(by_power) == set(POWERS), "Incomplete power breakdown")
        for power in POWERS:
            require(rotation_statistics(by_power[power], power)["rotations"] == calculated["rotations"],
                    f"{power}: rotation count differs")
        for i, value in enumerate(result["overall"]["rotation_deltas"]):
            same_number(math.fsum(by_power[power]["rotation_deltas"][i] for power in POWERS) / 7,
                        value, f"Power-to-overall rotation {i + 1}")
        for key in ("reference_mean", "candidate_mean"):
            same_number(math.fsum(by_power[power][key] for power in POWERS) / 7,
                        result["overall"][key], "Power-to-overall " + key)
    low, high = calculated["interval"]
    sign = 1 if low > 0 else -1 if high < 0 else 0
    fixed = result["schema"] == "jreferee-fixed-reference-comparison-v1"
    controlled = fixed or result.get("comparison") == "LEARNER_SNAPSHOTS"
    if fixed:
        evidence = {1: "POSITIVE_VS_FIXED_REFERENCE", -1: "NEGATIVE_VS_FIXED_REFERENCE", 0: "INCONCLUSIVE"}[sign]
    elif controlled:
        evidence = {1: "POSITIVE_TRAINING_EFFECT", -1: "NEGATIVE_TRAINING_EFFECT", 0: "INCONCLUSIVE"}[sign]
    else:
        evidence = "POSITIVE_VS_INCUMBENT" if sign > 0 else "INCONCLUSIVE_OR_NEGATIVE"
    if result["evidence"] == "DEVELOPMENT_ONLY":
        require(settings is None or settings["development"] is True, "Production result labeled development-only")
    else:
        require(settings is None or settings["development"] is False, "Development result lacks its label")
        require(result["evidence"] == evidence, "Reported evidence differs from the calculated interval")
    if "endings" in result:
        require(set(result["endings"]) == {"REFERENCE", "CANDIDATE"}, "Incomplete endings breakdown")
        for side, ending in result["endings"].items():
            require(all(integer(value, side + " ending count") >= 0 for value in ending.values()),
                    f"{side}: invalid ending counts")
            require(ending["games"] == result["games"] // 2
                    and ending["solo_games"] + ending["cutoff_games"] + ending.get("stochastic_games", 0)
                    == ending["games"], f"{side}: ending counts do not total games")
            require(ending["focal_solo_wins"] <= ending["solo_games"], f"{side}: focal solos exceed total solos")
            if "opponent_solo_wins" in ending:
                require(ending["focal_solo_wins"] + ending["opponent_solo_wins"] == ending["solo_games"],
                        f"{side}: solo win counts differ")
    return {"state": "COMPLETED", "report": result, **calculated}


def summarize(data, settings=None):
    status, rounds = data["status"], data["rounds"]
    planned = integer(status["planned_rounds"], "planned rounds", 1)
    require([row["round"] for row in rounds] == list(range(1, len(rounds) + 1))
            and len(rounds) == status["completed_rounds"] <= planned, "Missing, duplicated, or unordered rounds")
    require(status["learning_complete"] is (len(rounds) == planned), "Learning completion status differs")
    result = comparison_statistics(data["comparison"], status["protocol_sha256"], planned, settings)
    require(result is None or len(rounds) == planned, "Comparison exists before all learning rounds")
    statistics = {
        "planned": planned, "rounds": len(rounds), "comparison": result, "history": None,
        "optimizer": {}, "validation": {}, "details": [],
        "cap": None if settings is None else number(settings["max_train_generation_ratio"], "reuse cap"),
    }
    if not rounds:
        return statistics
    initial = data["initial_optimizer_steps"]
    steps = {role: integer(initial[role], f"initial {role} steps") for role in ROLES}
    ratios = {role: [] for role in ROLES}
    changes = {metric: {weight: [] for weight in ("mean", "game_mean")} for metric in METRICS}
    uses, contract, declaration, source = Counter(), None, None, None
    history_rounds = 0
    resumed = 0
    for report in rounds:
        index = report["round"]
        require(type(report["optimizer_resumed"]) is bool, f"Round {index}: invalid optimizer resume flag")
        resumed += report["optimizer_resumed"]
        require(report["optimizer_resumed"] or (index == 1 and not any(initial.values())),
                f"Round {index}: optimizer was reset")
        detail = {"round": index, "steps": report["round_optimizer_steps"], "ratios": {}, "validation": {}}
        for role in ROLES:
            increment = integer(report["round_optimizer_steps"][role], f"round {index} {role} step increment", 1)
            steps[role] += increment
            require(report["optimizer_steps"][role] == steps[role], f"Round {index}: {role} step discontinuity")
            new = integer(report["new_training_examples"][role], f"new {role} examples", 1)
            consumed = integer(report["consumed_training_examples"][role], f"consumed {role} examples", 1)
            ratio = consumed / new
            same_number(report["train_generation_ratio"][role], ratio, f"Round {index} {role} reuse")
            if settings is not None and settings["epochs"] == 1:
                batch = integer(settings["batch_size" if role == "policy" else "value_batch_size"], "batch size", 1)
                require(increment == (consumed + batch - 1) // batch, f"Round {index}: {role} batch/step mismatch")
            ratios[role].append(ratio)
            detail["ratios"][role] = ratio
        for metric in METRICS:
            before, after = report["initial_validation"][metric], report["validation"][metric]
            require(integer(before["games"], "validation games", 1) == after["games"]
                    and integer(before["examples"], "validation examples", 1) == after["examples"],
                    f"Round {index}: before/after validation cohorts differ")
            if settings is not None:
                require(before["games"] == settings["validation_games"], "Validation game budget differs")
            for weight in ("mean", "game_mean"):
                a, b = number(after[weight], metric), number(before[weight], metric)
                require(a >= 0 and b >= 0, f"Round {index}: negative {metric}")
                delta = a - b
                changes[metric][weight].append(delta)
            detail["validation"][metric] = changes[metric]["mean"][-1]
        history = report.get("historical_replay")
        if history is not None:
            history_rounds += 1
            selection = history["selection"]
            seeds = selection["seeds"]
            require(selection["round"] == index and len(seeds) == len(set(seeds)) == history["historical_games"],
                    f"Round {index}: historical game count differs")
            if contract is None:
                contract, declaration, source = (selection["contract"], selection["declaration"],
                                                 selection["source_protocol_sha256"])
            require((selection["contract"], selection["declaration"], selection["source_protocol_sha256"])
                    == (contract, declaration, source), "Historical source/declaration changes between rounds")
            if settings is not None:
                require(settings["epochs"] == 1, "Unsupported multi-epoch historical replay")
            for role in ROLES:
                recent = integer(history["recent_training_examples"][role], "recent examples")
                historical = integer(history["historical_training_examples"][role], "historical examples")
                require(report["consumed_training_examples"][role] == recent + historical,
                        f"Round {index}: {role} historical/recent counts differ")
                if settings is not None:
                    first = max(0, index - settings["replay_rounds"])
                    require(recent == sum(row["new_training_examples"][role] for row in rounds[first:index]),
                            f"Round {index}: {role} rolling replay count differs")
            uses.update(seeds)
        statistics["details"].append(detail)
    require(steps == data["final_optimizer_steps"], "Final optimizer counters differ")
    statistics["optimizer"] = {
        "initial": initial, "final": steps, "resumed": resumed,
        "max_reuse": {role: max(ratios[role]) for role in ROLES},
        "cap_exceeded": {role: None if statistics["cap"] is None
                         else sum(value > statistics["cap"] for value in ratios[role]) for role in ROLES},
    }
    for metric, weights in changes.items():
        statistics["validation"][metric] = {
            weight: {"worse": sum(value > 0 for value in values), "better": sum(value < 0 for value in values),
                     "unchanged": sum(value == 0 for value in values), "mean_delta": math.fsum(values) / len(values)}
            for weight, values in weights.items()
        }
    if history_rounds:
        require(history_rounds == len(rounds), "Historical replay metadata is missing from some rounds")
        integer(contract["uses_per_game"], "historical uses per game", 1)
        require(contract["source"] == "IMMEDIATE_PARENT_FRESH_TRAIN"
                and contract["historical_validation_payloads_opened"] == contract["evaluation_payloads_opened"] == 0,
                "Historical replay source/split contract differs")
        require(all(count <= contract["uses_per_game"] for count in uses.values()), "Historical use limit exceeded")
        if len(rounds) == planned:
            require(set(uses.values()) == {contract["uses_per_game"]}, "Completed historical replay has missing uses")
        statistics["history"] = {
            "uses": uses, "contract": contract, "source": source,
            "games_per_round": sorted({row["historical_replay"]["historical_games"] for row in rounds}),
        }
    return statistics


def format_summary(root, stats, detailed=False, colors=None):
    colors = Colors() if colors is None else colors
    lines = [colors(f"=== {root.name} ===", "heading"), f"Directory: {root}", f"Input: {stats['source_mode']}",
             colors(f"Learning rounds: {stats['rounds']}/{stats['planned']} published",
                    "good" if stats["rounds"] == stats["planned"] else "caution")]
    comparison = stats["comparison"]
    if comparison is None:
        lines.append(colors("Comparison: not published", "caution"))
    else:
        report = comparison["report"]
        reference = report.get("reference_role", "FROZEN_INCUMBENT")
        tone = evidence_tone(comparison)
        lines.append(colors(f"Comparison: {report['evidence']} ({reference})", tone))
        if "reference_package" in report:
            lines.append(f"  Reference package SHA-256: {report['reference_package']['sha256']}")
        if comparison["state"] == "COMPLETED":
            low, high = comparison["interval"]
            lines.extend([
                f"  {report['games']} games / {comparison['rotations']} rotations",
                colors(f"  Mean SoS delta: {comparison['mean']:+.8f}; SE: {comparison['se']:.8f}", tone),
                colors(f"  95% rotation t interval: [{low:+.8f}, {high:+.8f}]", tone),
                f"  Mean SoS: candidate {comparison['candidate_mean']:.8f}; reference {comparison['reference_mean']:.8f}",
            ])
            if "endings" in report:
                candidate, reference_end = (report["endings"][side] for side in ("CANDIDATE", "REFERENCE"))
                lines.append(f"  Focal solo wins: candidate {candidate['focal_solo_wins']}/{candidate['games']}; "
                             f"reference {reference_end['focal_solo_wins']}/{reference_end['games']}; "
                             f"artificial cutoffs {candidate['cutoff_games'] + reference_end['cutoff_games']}")
        else:
            lines.append(colors(f"  0 games; {comparison['state']}; no interval", "caution"))
        for key in ("incumbent_updated", "promotion_performed", "evaluation_archives_used_for_training"):
            require(type(report[key]) is bool, f"Invalid {key}")
            lines.append(colors(f"  Reported {key}: {str(report[key]).lower()}",
                                "caution" if report[key] else "neutral"))
    optimizer = stats["optimizer"]
    if optimizer:
        lines.append(f"Optimizer resumed: {optimizer['resumed']}/{stats['rounds']} updates (reported counters)")
        for role in ROLES:
            start, end = optimizer["initial"][role], optimizer["final"][role]
            lines.append(colors(f"  {role}: {start:,} -> {end:,} (+{end - start:,})", "info"))
        cap = "unavailable in feedback" if stats["cap"] is None else f"{stats['cap']:g}x"
        lines.append(f"Maximum training reuse: policy {optimizer['max_reuse']['policy']:.5f}x; "
                     f"value {optimizer['max_reuse']['value']:.5f}x; cap {cap}")
        if stats["cap"] is not None:
            exceeded = sum(optimizer["cap_exceeded"].values())
            lines.append(colors(f"  Policy/value round counts exceeding cap: {exceeded}"
                                + (" WARNING" if exceeded else ""), "bad" if exceeded else "good"))
    history = stats["history"]
    if history is not None:
        uses = history["uses"]
        histogram = ", ".join(f"{count}x: {games} games" for count, games in sorted(Counter(uses.values()).items()))
        lines.append(f"Historical replay: {len(uses)} unique games observed; {sum(uses.values())} selections; {histogram}")
        lines.append(f"  Games/update: {', '.join(map(str, history['games_per_round']))}; "
                     f"source protocol {history['source']}")
        if "planned_pool" in history:
            lines.append(f"  Declared historical pool: {history['planned_pool']} games")
    elif stats["rounds"]:
        lines.append("Historical replay: no external historical pool reported")
    if stats["validation"]:
        lines.append("Validation: within-round after - before; positive means worse; rounds weighted equally")
        for metric, label in zip(METRICS, ("Policy CE", "Value MSE")):
            for weight, weighting in (("mean", "example-weighted"), ("game_mean", "equal-game")):
                row = stats["validation"][metric][weight]
                worse = colors(f"worse {row['worse']}/{stats['rounds']}", "bad" if row["worse"] else "neutral")
                better = colors(f"better {row['better']}", "good" if row["better"] else "neutral")
                delta = colors.loss(f"{row['mean_delta']:+.9f}", row["mean_delta"])
                lines.append(f"  {label} ({weighting}): {worse}, {better}, "
                             f"unchanged {row['unchanged']}; mean change {delta}")
    if detailed and stats["details"]:
        lines.append("Round  Policy steps  Value steps  Policy reuse  Value reuse    CE change   MSE change")
        for row in stats["details"]:
            ce, mse = (row["validation"][metric] for metric in METRICS)
            lines.append(f"{row['round']:5d}  {row['steps']['policy']:12,d}  {row['steps']['value']:11,d}  "
                         f"{row['ratios']['policy']:12.5f}  {row['ratios']['value']:11.5f}  "
                         f"{colors.loss(f'{ce:+.7f}', ce)}  {colors.loss(f'{mse:+.9f}', mse)}")
        if comparison and comparison["state"] == "COMPLETED" and "by_power" in comparison["report"]:
            lines.append("Per-power intervals: exploratory, unadjusted for multiple comparisons")
            for power, row in comparison["report"]["by_power"].items():
                values = rotation_statistics(row, power)
                low, high = values["interval"]
                tone = evidence_tone({"state": "COMPLETED", "report": comparison["report"], "interval": [low, high]})
                lines.append(colors(f"  {power:8s} {values['mean']:+.8f} [{low:+.8f}, {high:+.8f}]", tone))
    return "\n".join(lines)


def aggregate_statistics(summaries):
    comparisons = [row["comparison"] for row in summaries
                   if row["comparison"] is not None and row["comparison"]["state"] == "COMPLETED"]
    trained = [row for row in summaries if row["rounds"]]
    aggregate = {
        "directories": len(summaries), "partial": sum(row["rounds"] < row["planned"] for row in summaries),
        "trained": len(trained), "rounds": sum(row["rounds"] for row in trained),
        "comparison_count": len(comparisons), "validation": {}, "optimizer": {},
        "comparison_mean": None, "mixed_comparisons": False,
    }
    if comparisons:
        aggregate["comparison_mean"] = math.fsum(row["mean"] for row in comparisons) / len(comparisons)
        contexts = set()
        for row in comparisons:
            report = row["report"]
            context = {key: report.get(key) for key in (
                "comparison", "reference_role", "reference_package", "reference_snapshot",
                "incumbent_policy", "incumbent_value", "opponents", "game_ender", "score_semantics",
            )}
            if report.get("reference_role") == "INITIAL_SNAPSHOT":
                context["initial_snapshot"] = report.get("initial_snapshot")
            context["development"] = report["evidence"] == "DEVELOPMENT_ONLY"
            contexts.add(json.dumps(context, sort_keys=True))
        aggregate["mixed_comparisons"] = len(contexts) > 1
    if trained:
        for metric in METRICS:
            aggregate["validation"][metric] = {}
            for weight in ("mean", "game_mean"):
                values = [row["validation"][metric][weight]["mean_delta"] for row in trained]
                aggregate["validation"][metric][weight] = {
                    "directory_mean": math.fsum(values) / len(values),
                    "round_mean": math.fsum(value * row["rounds"] for value, row in zip(values, trained))
                                  / aggregate["rounds"],
                }
        for role in ROLES:
            aggregate["optimizer"][role] = math.fsum(
                row["optimizer"]["final"][role] - row["optimizer"]["initial"][role] for row in trained) / len(trained)
    return aggregate


def format_aggregate(aggregate, failed=0, unmatched=0, colors=None):
    colors = Colors() if colors is None else colors
    count, trained = aggregate["directories"], aggregate["trained"]
    lines = [
        colors("=== ALL INPUT DIRECTORIES: MEAN CHANGES ===", "heading"),
        f"Included: {count} successfully read directories; duplicate paths counted once.",
        colors(f"Excluded: {failed} failed directories; {unmatched} unmatched input patterns.",
               "caution" if failed or unmatched else "neutral"),
    ]
    if not count:
        lines.append(colors("No valid directories; mean changes are unavailable.", "caution"))
        return "\n".join(lines)
    lines.extend([
        f"Incomplete learning campaigns: {aggregate['partial']}; their published updates are included.",
        "Directory mean = equal weight per contributing directory.",
        "All-round mean = equal weight per published update, across directories.",
        "Changes use each round's before/after cohort; cohorts and training targets can differ.",
    ])
    comparisons = aggregate["comparison_count"]
    lines.append(f"Comparison coverage: {comparisons}/{count} directories; "
                 f"{count - comparisons} skipped/unpublished comparisons excluded (no zero substitution).")
    if comparisons:
        lines.append(colors(f"  Mean SoS delta (directory mean): {aggregate['comparison_mean']:+.8f}", "info"))
        if aggregate["mixed_comparisons"]:
            lines.append(colors("  WARNING: Comparison reference/design metadata differ across directories.", "caution"))
        lines.append("  Descriptive average of different candidates; no pooled CI, significance, or promotion verdict.")
    lines.append(f"Validation/optimizer coverage: {trained}/{count} directories, {aggregate['rounds']} published rounds; "
                 f"{count - trained} directories without updates excluded.")
    for metric, label in zip(METRICS, ("Policy CE", "Value MSE")):
        for weight, weighting in (("mean", "example-weighted"), ("game_mean", "equal-game")):
            if metric in aggregate["validation"]:
                row = aggregate["validation"][metric][weight]
                directory_mean = colors.loss(f"{row['directory_mean']:+.9f}", row["directory_mean"])
                round_mean = colors.loss(f"{row['round_mean']:+.9f}", row["round_mean"])
                lines.append(f"  {label} ({weighting}): directory mean {directory_mean}; all-round mean {round_mean}")
    if trained:
        lines.append("  Positive CE/MSE changes mean worse diagnostic loss; these means have no significance test.")
        lines.append(colors("  Mean added Adam steps/directory: "
                            + "; ".join(f"{role} +{aggregate['optimizer'][role]:,.2f}" for role in ROLES), "info"))
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("directories", nargs="+", help="campaign directories or quoted wildcard patterns")
    parser.add_argument("--rounds", action="store_true", help="also print per-round and per-power details")
    parser.add_argument("--color", choices=("auto", "always", "never"), default="auto",
                        help="terminal colors (default: auto; redirected output stays plain)")
    args = parser.parse_args(argv)
    colors = Colors(color_enabled(sys.stdout, args.color))
    errors = Colors(color_enabled(sys.stderr, args.color))
    print("Read-only report. No archive replay, ledger audit, or optimizer-tensor verification.")
    print("Colors: " + colors("green=favorable/lower loss", "good") + "; "
          + colors("red=unfavorable/higher loss/error", "bad") + "; "
          + colors("yellow=inconclusive/incomplete/caution", "caution") + "; "
          + colors("cyan=informational", "info") + ".\n")
    seen, summaries, failed, unmatched = set(), [], 0, 0
    for argument in args.directories:
        matches = [argument] if Path(argument).exists() else sorted(glob.glob(argument))
        if not matches:
            print(errors(f"ERROR: No directories match {argument!r}", "bad"), file=sys.stderr)
            unmatched += 1
        for match in matches:
            root = Path(match).resolve()
            if root in seen:
                continue
            seen.add(root)
            try:
                stats = load_campaign(root)
                output = format_summary(root, stats, args.rounds, colors)
            except (OSError, ValueError, KeyError, TypeError, IndexError, StopIteration) as error:
                print(errors(f"ERROR: {root}: {type(error).__name__}: {error}", "bad"), file=sys.stderr)
                failed += 1
                continue
            print(output + "\n")
            summaries.append(stats)
    print(format_aggregate(aggregate_statistics(summaries), failed, unmatched, colors))
    return 1 if failed or unmatched else 0


if __name__ == "__main__":
    sys.exit(main())
