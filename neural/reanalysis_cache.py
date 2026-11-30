"""Verified source-grouped search targets; historical held-out boards are excluded."""

import hashlib
from pathlib import Path
import re
from types import MappingProxyType
from uuid import UUID

from . import self_play_cache as base
from .self_play_cache import checked_hash, fields, freeze, integer, parse, require, sha


SCHEMA = "jreferee-position-reanalysis-cache-v1"
ADMISSION_SCHEMA = "jreferee-webdiplomacy-reanalysis-admission-v1"
FROZEN_INDEX = "45107d9f1ebe78f4572deef3504f88f24057a362cfab94421542b429eb0454cc"
SPLIT_RULE = "SOURCE_GAME:SHA256(7+LF+source+LF+key):first16hex_unsigned_mod100"


def source_split(key):
    require(type(key) is str and re.fullmatch("[1-9][0-9]*", key), "Invalid source game key")
    bucket = int(sha(f"7\nWEBDIPLOMACY\n{key}".encode())[:16], 16) % 100
    return "TRAIN" if bucket < 80 else "VALIDATION" if bucket < 90 else "TEST"


def logical_key(key):
    return sha(f"jreferee-reanalysis-source-v1\nWEBDIPLOMACY\n{key}".encode())


def check_admission(admission):
    require(type(admission) is dict and admission.get("schema") == ADMISSION_SCHEMA
            and admission.get("complete") is True and admission.get("ready") is True,
            "Incomplete or blocked reanalysis admission")
    require(admission.get("frozen_index_sha256") == FROZEN_INDEX
            and admission.get("reference_fingerprints_complete") is True
            and admission.get("split_seed") == 7 and admission.get("press_policy") == "ALL"
            and admission.get("held_out_positions_exported") == 0
            and admission.get("target_source") == "FROZEN_ENGINE_SEARCH"
            and admission.get("archived_order_targets") is False
            and admission.get("terminal_value_targets") is False,
            "Reanalysis admission boundary differs")
    checked_hash(admission.get("semantic_index_sha256"))
    checked_hash(admission.get("catalog_metadata_sha256"))
    require(type(admission.get("games")) is list and admission["games"], "Empty admission cohort")
    games = {}
    for game in admission["games"]:
        key = game.get("game_key")
        require(source_split(key) == "TRAIN" and game.get("split") == "TRAIN"
                and game.get("source") == "WEBDIPLOMACY", "Held-out source in reanalysis admission")
        require(key not in games, "Duplicate admitted source game")
        for name in ("source_payload_sha256", "trajectory_sha256", "prefix_sha256"):
            checked_hash(game.get(name))
        require(type(game.get("press_type")) is str and 0 < len(game["press_type"]) <= 128,
                "Missing literal press metadata")
        turns = game.get("turns")
        require(type(turns) is list and 1 <= len(turns) <= 4
                and all(type(turn) is int and 0 <= turn <= 59 for turn in turns)
                and turns == sorted(set(turns)), "Invalid selected source turns")
        require(game.get("mechanics") in ("PASS_REPLAY", "PASS_VERIFIED_NONTERMINAL_ROOTS"),
                "Source mechanics have not cleared")
        fixture = fields(game.get("fixture"), "file bytes sha256", "source fixture")
        require(fixture["file"] == f"games/{key}.json", "Unsafe source fixture path")
        integer(fixture["bytes"], 1, 16 * 1024 * 1024, "fixture bytes")
        checked_hash(fixture["sha256"])
        games[key] = game
    return games


class ReanalysisCache(base.SelfPlayCache):
    """Retain source TRAIN grouping and reuse the complete-action numeric validator."""

    def __init__(self, root):
        self.root = Path(root).absolute()
        require(self.root.is_dir() and not self.root.is_symlink(), "Invalid reanalysis cache directory")
        self.remaining = base.MAX_BYTES
        raw = self._read("manifest.json", limit=1024 * 1024)
        self.manifest_hash = sha(raw)
        m = fields(parse(raw), "schema complete byte_order dataset_fingerprint split_seed split_rule "
                   "test_opened held_out_boards_opened target_source archived_order_targets "
                   "terminal_value_targets games policy_examples value_positions admission "
                   "movement_specification policy_specification game_index policy_splits", "reanalysis manifest")
        require(m["schema"] == SCHEMA and m["complete"] is True and m["byte_order"] == "LITTLE_ENDIAN"
                and m["split_seed"] == "7" and m["split_rule"] == SPLIT_RULE
                and m["test_opened"] is False and m["held_out_boards_opened"] is False
                and m["target_source"] == "FROZEN_ENGINE_SEARCH" and m["archived_order_targets"] is False
                and m["terminal_value_targets"] is False and m["value_positions"] == 0,
                "Unsupported reanalysis cache contract")
        self.seed = 7
        self.fingerprint = checked_hash(m["dataset_fingerprint"])
        admission_raw = self._read("admission.json", m["admission"])
        admitted = check_admission(parse(admission_raw))
        spec_raw = self._read("movement-specification.json", m["movement_specification"], 1024 * 1024)
        require(sha(spec_raw) == base.MOVEMENT_HASH, "Unknown frozen movement specification")
        self._spec = parse(spec_raw)
        spec = parse(self._read("policy-specification.json", m["policy_specification"], 1024 * 1024))
        require(spec == base.policy_specification(self._spec), "Unknown reanalysis policy specification")
        self.specification = freeze(spec)
        self._geometry()
        index_raw = self._read("games.jsonl", m["game_index"])
        require(self.fingerprint == sha(f"{SCHEMA}\n7\n{sha(index_raw)}\n{sha(admission_raw)}".encode()),
                "Reanalysis dataset fingerprint mismatch")
        games = self._lines(index_raw)
        require(len(games) == integer(m["games"], 1, 8, "source game count"), "Source game count mismatch")
        self._games = games
        previous, hashes = "", set()
        for index, game in enumerate(games):
            fields(game, "game_index game_id logical_key archive_sha256 source game_key split press_type "
                   "projection_sha256 turns configuration policy_examples value_positions", "reanalysis source")
            source = admitted.get(game["game_key"])
            require(source is not None and game["source"] == "WEBDIPLOMACY" and game["split"] == "TRAIN",
                    "Unadmitted or held-out source")
            key = logical_key(game["game_key"])
            expected_id = str(UUID(bytes=hashlib.md5(key.encode()).digest(), version=3))
            require(game["game_index"] == index and game["logical_key"] == key
                    and game["game_id"] == expected_id and key > previous, "Source grouping/order mismatch")
            require(game["archive_sha256"] == source["source_payload_sha256"]
                    and game["projection_sha256"] == source["fixture"]["sha256"]
                    and game["press_type"] == source["press_type"] and game["turns"] == source["turns"],
                    "Source provenance differs from admission")
            require(game["archive_sha256"] not in hashes, "Duplicate source payload")
            hashes.add(game["archive_sha256"])
            previous = key
            integer(game["policy_examples"], 1, 100_000, "policy examples")
            require(game["value_positions"] == 0, "Reanalysis cannot contain value labels")
            base.check_configuration(game["configuration"])
            require(all(seat["method"] == "DIL_PIKL" and seat["root"] == "COHERENT_GRU_HYBRID"
                        for seat in game["configuration"]["seats"].values()),
                    "Every reanalysis seat must use frozen hybrid DiL search")
        fields(m["policy_splits"], "TRAIN VALIDATION", "reanalysis splits")
        require(m["policy_splits"]["VALIDATION"] == [], "Source TRAIN positions cannot become validation")
        require(type(m["policy_splits"]["TRAIN"]) is list, "Invalid TRAIN shards")
        self._policy = {split: [] for split in base.SPLITS}
        self._phases, self._phase_indices = {}, {}
        actual = [0] * len(games)
        previous_game = -1
        for index, report in enumerate(m["policy_splits"]["TRAIN"]):
            require(type(report) is dict and report.get("directory") == f"policy/train-{index:05d}",
                    "Unsafe reanalysis shard path")
            game_index = integer(report.get("game_index"), 0, len(games) - 1, "shard game")
            require(game_index >= previous_game, "Reanalysis shard ordering")
            previous_game = game_index
            arrays, metadata = self._policy_shard(report)
            for row in range(report["examples"]):
                example = self._example(arrays, metadata[row], row)
                self._check_policy(example, game_index)
                phase_index = example.metadata["phase_index"]
                turns = games[game_index]["turns"]
                integer(phase_index, 0, len(turns) - 1, "selected phase")
                require(turns[phase_index] == 2 * (example.context[2] - 1901) + example.context[1] - 1,
                        "Policy target uses an unadmitted source turn")
                self._policy["TRAIN"].append((arrays, freeze(metadata[row]), row))
                actual[game_index] += 1
        self._check_phases()
        require(actual == [game["policy_examples"] for game in games]
                and sum(actual) == integer(m["policy_examples"], 1, 100_000_000, "policy examples"),
                "Reanalysis policy counts differ")
        for index, game in enumerate(games):
            require(sum(g == index for g, _ in self._phase_indices) == len(game["turns"]),
                    "Missing admitted source turn")
        self.manifest, self.games = freeze(m), freeze(games)
        self.policy_counts = MappingProxyType({"TRAIN": sum(actual), "VALIDATION": 0})
        self.value_counts = MappingProxyType({"TRAIN": 0, "VALIDATION": 0})
        self._phases.clear()
        self._phase_indices.clear()

    def values(self, split):
        require(split in base.SPLITS, "Only TRAIN and VALIDATION may be opened")
        return iter(())
