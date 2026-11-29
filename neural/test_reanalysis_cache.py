"""Source-grouping, provenance and mixed-corpus fitting checks."""

from contextlib import ExitStack, redirect_stdout
from copy import deepcopy
import hashlib
import io
import json
from uuid import UUID
from unittest.mock import patch
import unittest

from . import reanalysis_cache as reanalysis
from . import self_play_cache as reader
from . import self_play_data
from . import test_self_play_cache as files
from . import test_self_play_train as fixtures


def reseal(path):
    manifest = json.loads((path / "manifest.json").read_bytes())
    for reports in manifest["policy_splits"].values():
        for report in reports:
            report["files"] = {file.name: files.receipt(file) for file in (path / report["directory"]).iterdir()}
    for name, file in (("admission", "admission.json"), ("game_index", "games.jsonl"),
                       ("movement_specification", "movement-specification.json"),
                       ("policy_specification", "policy-specification.json")):
        manifest[name] = files.receipt(path / file)
    manifest["dataset_fingerprint"] = reader.sha(
        f'{reanalysis.SCHEMA}\n7\n{manifest["game_index"]["sha256"]}\n{manifest["admission"]["sha256"]}'.encode())
    files.write_json(path / "manifest.json", manifest)


def fixture(case, name="source"):
    path = case.make_cache(name, only_train=True)
    old = json.loads((path / "manifest.json").read_bytes())
    original = json.loads((path / "games.jsonl").read_text().splitlines()[0])
    key = next(str(number) for number in range(1, 100) if reanalysis.source_split(str(number)) == "TRAIN")
    logical = reanalysis.logical_key(key)
    configuration = original["configuration"]
    configuration["seats"] = {power: deepcopy(configuration["seats"]["FRANCE"]) for power in reader.POWERS[1:]}
    board_path = path / "policy/train-00000/board.u8"
    board = bytearray(board_path.read_bytes())
    for offset in range(0, len(board), 4):
        if board[offset + 1] == 6:
            board[offset:offset + 3] = b"\0\0\0"
    board_path.write_bytes(board)
    source_hash, projection_hash = reader.sha(b"source-payload"), reader.sha(b"source-fixture")
    source = {
        "source": "WEBDIPLOMACY", "game_key": key, "split": "TRAIN", "press_type": "Regular",
        "source_payload_sha256": source_hash, "trajectory_sha256": reader.sha(b"trajectory"),
        "prefix_sha256": reader.sha(b"prefix"), "turns": [0, 1], "mechanics": "PASS_REPLAY",
        "fixture": {"file": f"games/{key}.json", "bytes": 12, "sha256": projection_hash},
    }
    admission = {
        "schema": reanalysis.ADMISSION_SCHEMA, "complete": True, "ready": True,
        "frozen_index_sha256": reanalysis.FROZEN_INDEX, "reference_fingerprints_complete": True,
        "split_seed": 7, "press_policy": "ALL", "held_out_positions_exported": 0,
        "target_source": "FROZEN_ENGINE_SEARCH", "archived_order_targets": False,
        "terminal_value_targets": False, "semantic_index_sha256": reader.sha(b"semantic-index"),
        "catalog_metadata_sha256": reader.sha(b"catalog-metadata"), "games": [source],
    }
    game = {
        "game_index": 0, "game_id": str(UUID(bytes=hashlib.md5(logical.encode()).digest(), version=3)),
        "logical_key": logical, "archive_sha256": source_hash, "source": "WEBDIPLOMACY",
        "game_key": key, "split": "TRAIN", "press_type": "Regular", "projection_sha256": projection_hash,
        "turns": [0, 1], "configuration": configuration, "policy_examples": 2, "value_positions": 0,
    }
    files.write_json(path / "admission.json", admission)
    files.write_lines(path / "games.jsonl", [game])
    (path / "movement-specification.json").write_bytes(fixtures.MOVEMENT_RAW)
    manifest = {
        "schema": reanalysis.SCHEMA, "complete": True, "byte_order": "LITTLE_ENDIAN",
        "split_seed": "7", "split_rule": reanalysis.SPLIT_RULE, "test_opened": False,
        "held_out_boards_opened": False, "target_source": "FROZEN_ENGINE_SEARCH",
        "archived_order_targets": False, "terminal_value_targets": False,
        "games": 1, "policy_examples": 2, "value_positions": 0, "policy_splits": old["policy_splits"],
    }
    files.write_json(path / "manifest.json", manifest)
    reseal(path)
    return path


class ReanalysisTests(fixtures.FixtureCase):
    def test_source_games_remain_train_and_press_is_metadata(self):
        path = fixture(self)
        cache = reader.open_policy_cache(path)
        self.assertIsInstance(cache, reanalysis.ReanalysisCache)
        self.assertEqual(dict(cache.policy_counts), {"TRAIN": 2, "VALIDATION": 0})
        self.assertEqual(cache.games[0]["press_type"], "Regular")
        self.assertEqual(list(cache.values("TRAIN")), [])
        self.assertEqual(list(cache.values("VALIDATION")), [])
        data = self_play_data.PolicyData([reader.SelfPlayCache(self.path), cache], self.anchor_hash)
        self.assertEqual({split: len(rows) for split, rows in data.records.items()},
                         {"TRAIN": 4, "VALIDATION": 2})
        with self.assertRaisesRegex(ValueError, "Duplicate game"):
            self_play_data.PolicyData([cache, reanalysis.ReanalysisCache(path)], self.anchor_hash)
        with patch.object(type(path), "open", side_effect=AssertionError("Reopened a source file")):
            self.assertEqual(cache.get_policy("TRAIN", 0).probabilities, (0.75, 0.25, 0.0))

    def test_original_held_out_membership_cannot_be_relabeled(self):
        path = fixture(self)
        admission = json.loads((path / "admission.json").read_bytes())
        key = next(str(number) for number in range(1, 100) if reanalysis.source_split(str(number)) == "TEST")
        admission["games"][0]["game_key"] = key
        admission["games"][0]["fixture"]["file"] = f"games/{key}.json"
        files.write_json(path / "admission.json", admission)
        reseal(path)
        with self.assertRaisesRegex(ValueError, "Held-out"):
            reader.open_policy_cache(path)

    def test_archived_targets_and_changed_provenance_are_rejected(self):
        for field in ("archived_order_targets", "terminal_value_targets"):
            path = fixture(self, field)
            manifest = json.loads((path / "manifest.json").read_bytes())
            manifest[field] = True
            files.write_json(path / "manifest.json", manifest)
            with self.assertRaisesRegex(ValueError, "contract"):
                reader.open_policy_cache(path)
        path = fixture(self, "changed-source")
        game = json.loads((path / "games.jsonl").read_text().splitlines()[0])
        game["press_type"] = "NoPress"
        files.write_lines(path / "games.jsonl", [game])
        reseal(path)
        with self.assertRaisesRegex(ValueError, "provenance"):
            reader.open_policy_cache(path)

    def test_unadmitted_turn_and_validation_reassignment_are_rejected(self):
        path = fixture(self, "wrong-turn")
        game = json.loads((path / "games.jsonl").read_text().splitlines()[0])
        game["turns"] = [0, 2]
        admission = json.loads((path / "admission.json").read_bytes())
        admission["games"][0]["turns"] = [0, 2]
        files.write_json(path / "admission.json", admission)
        files.write_lines(path / "games.jsonl", [game])
        reseal(path)
        with self.assertRaisesRegex(ValueError, "unadmitted source turn"):
            reader.open_policy_cache(path)
        path = fixture(self, "wrong-split")
        manifest = json.loads((path / "manifest.json").read_bytes())
        manifest["policy_splits"]["VALIDATION"] = manifest["policy_splits"]["TRAIN"]
        files.write_json(path / "manifest.json", manifest)
        with self.assertRaisesRegex(ValueError, "cannot become validation"):
            reader.open_policy_cache(path)

    def test_mixed_corpus_fits_and_exports_with_both_receipts(self):
        import torch
        from . import self_play_model as model_api
        from . import self_play_train as trainer
        from . import self_play_export as exporter
        torch.set_num_threads(1)
        torch.manual_seed(7)
        source_path = fixture(self)
        data = self_play_data.PolicyData(
            [reader.SelfPlayCache(self.path), reader.open_policy_cache(source_path)], self.anchor_hash)
        initial = self.directory / "typed.pt"
        output = self.directory / "fit"
        with ExitStack() as stack:
            for module in (model_api, trainer, exporter):
                stack.enter_context(patch.object(module, "SPEC_HASH", reader.MOVEMENT_HASH))
            model_api.save_typed_policy(
                initial, model_api.TypeConditionedGRU(self.spec, 16), self.data, fixtures.MOVEMENT_RAW.decode(),
                {"sha256": reader.sha(b"ancestor"), "schema": model_api.BASE_SCHEMA, "epoch": 1}, 0, 1.0)
            with redirect_stdout(io.StringIO()):
                _, report = trainer.fit(data, initial, output, trainer.Settings(
                    epochs=1, batch_size=2, candidate_batch_size=2, max_options=8, threads=1))
            self.assertEqual(len(report["datasets"]), 2)
            self.assertEqual(report["policy_roots"], {"TRAIN": 4, "VALIDATION": 2})
            self.assertFalse(report["value_trained"])
            self.assertFalse(report["anchor_updated"])
            stack.enter_context(patch.object(exporter, "synthetic_cases", return_value=[]))
            exported = exporter.export(output / "policy.pt", output / "training.json",
                                       [self.path, source_path], self.anchor_path, self.directory / "java", 2)
            self.assertEqual(exported["datasets"], data.receipts())
            self.assertEqual(exported["validation_cases"], 2)


if __name__ == "__main__":
    unittest.main()
