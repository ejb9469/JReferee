import unittest
from pathlib import Path
from contextlib import closing
import json
import sqlite3
import tempfile
from unittest.mock import patch

from training import catalog_audit as audit


class WebDiplomacyCatalogAuditTest(unittest.TestCase):

    def test_split_is_deterministic_and_source_key_scoped(self):
        first = audit.split("WEBDIPLOMACY", "159837")
        self.assertIn(first, audit.SPLITS)
        self.assertEqual(first, audit.split("WEBDIPLOMACY", "159837"))
        different = next(
            str(key) for key in range(1, 1000)
            if audit.split("WEBDIPLOMACY", str(key)) != audit.split("DIPLOBN", str(key))
        )
        self.assertNotEqual(
            audit.split("WEBDIPLOMACY", different),
            audit.split("DIPLOBN", different),
        )

    def test_full_candidate_population_has_no_per_label_limit(self):
        current = {}
        key = 1
        while len(current) < 40:
            game_key = str(key)
            if audit.split("WEBDIPLOMACY", game_key) == "TRAIN":
                current["WEBDIPLOMACY", game_key] = f"{key:064x}"
            key += 1
        candidates = audit.new_webdiplomacy_population(current, {})
        train = [row for row in candidates if row["split"] == "TRAIN"]
        self.assertEqual(len(train), 40)
        self.assertEqual(len(candidates), 40)

    def test_no_press_gate_requires_exact_literal_value(self):
        self.assertEqual(
            audit.no_press_status({"press_type_status": "LITERAL", "press_type": "NoPress"}),
            "PASS_EXACT_NOPRESS",
        )
        self.assertEqual(
            audit.no_press_status({"press_type_status": "LITERAL", "press_type": "PublicPressOnly"}),
            "OUTSIDE_NO_PRESS_POLICY",
        )
        self.assertEqual(
            audit.no_press_status({"press_type_status": "MISSING", "press_type": None}),
            "BLOCKED_PRESS_TYPE_UNAVAILABLE",
        )

    def test_members_setting_does_not_assert_human_only_provenance(self):
        game = {
            "variant": {"id": 1, "name": "Classic"},
            "phase": "Finished",
            "gameOver": "Won",
            "playerTypes": "Members",
            "isSandbox": False,
        }
        self.assertEqual(audit.source_selection_failures(game), [])
        self.assertFalse(game.get("human_only_verified", False))

    def test_webdiplomacy_projection_preserves_literal_press_and_unknown_order_provenance(self):
        key = "12345"
        game = {
            "schema": 1, "gameID": int(key), "file": "game", "version": "test",
            "turn": 1, "phase": "Finished", "gameOver": "Won", "pressType": "NoPress",
            "playerTypes": "Members", "isSandbox": False,
            "variant": {"id": 1, "name": "Classic", "version": "test"},
        }
        history = {
            "schema": 1, "gameID": int(key), "file": "history", "version": "test",
            "phases": [
                {"turn": 0, "phase": "Diplomacy", "units": [], "centers": [], "orders": []},
                {"turn": 1, "phase": "Finished", "units": [], "centers": [], "orders": []},
            ],
        }
        variant = {
            "schema": 1, "variantID": 1, "mapID": 1, "name": "Classic",
            "supplyCenterCount": 34, "supplyCenterTarget": 18,
            "countries": [{"countryID": i, "name": str(i)} for i in range(1, 8)],
            "territories": [{
                "id": 1, "name": "Test", "type": "Land", "supply": False,
                "homeCountryID": None, "coast": "No", "coastParentID": 1,
                "borders": [], "coastalBorders": [],
            }],
            "rules": {"buildAnywhere": False},
        }
        documents = {}
        for name, value in (("game", game), ("history", history), ("variant", variant)):
            raw = audit.compact_json(value)
            documents[name] = {"json": raw, "sha256": audit.sha(raw.encode("utf-8"))}
        payload = audit.compact_json({
            "schema": "jreferee-webdiplomacy-raw-v1",
            "gameID": int(key),
            **documents,
        })
        projection, metadata, gates, error = audit.project_webdiplomacy(
            payload, key, audit.sha(payload.encode("utf-8")))
        self.assertIsNone(error)
        self.assertIsNotNone(projection)
        self.assertEqual(metadata["press_type"], "NoPress")
        self.assertFalse(metadata["human_only_verified"])
        self.assertEqual(metadata["order_submission_status"], "UNKNOWN")
        self.assertEqual(gates["source_selection"], "PASS")
        self.assertEqual(gates["source_projection"], "PASS")

    def test_semantic_gate_reports_trajectory_and_prefix_collisions(self):
        identity = ("WEBDIPLOMACY", "10")
        candidate = {
            "status": "FINGERPRINTED",
            "trajectory_sha256": "a" * 64,
            "prefix_sha256": "b" * 64,
        }
        reference = {
            "source": "DIPLOBN",
            "game_key": "20",
            "fingerprint": {
                "status": "FINGERPRINTED",
                "trajectory_sha256": "a" * 64,
                "prefix_sha256": "b" * 64,
            },
        }
        status, trajectories, prefixes = audit.semantic_clearance(
            identity, candidate, [reference], references_complete=True)
        self.assertEqual(status, "BLOCKED_TRAIN_TRAJECTORY_COLLISION")
        self.assertEqual(trajectories, [{"source": "DIPLOBN", "game_key": "20"}])
        self.assertEqual(prefixes, [{"source": "DIPLOBN", "game_key": "20"}])

    def test_semantic_clearance_fails_closed_when_reference_coverage_is_incomplete(self):
        identity = ("WEBDIPLOMACY", "10")
        candidate = {
            "status": "FINGERPRINTED",
            "trajectory_sha256": "a" * 64,
            "prefix_sha256": "b" * 64,
        }
        status, trajectories, prefixes = audit.semantic_clearance(
            identity, candidate, [], references_complete=False)
        self.assertEqual(status, "BLOCKED_INCOMPLETE_TRAIN_REFERENCES")
        self.assertEqual(trajectories, [])
        self.assertEqual(prefixes, [])

    def test_java_batches_are_bounded_and_parallelizable(self):
        requests = [
            {
                "source": "DIPLOBN",
                "game_key": str(key),
                "source_payload_sha256": f"{key:064x}",
                "content_sha256": f"{key + 1:064x}",
                "content": "{}",
            }
            for key in range(1, audit.JAVA_BATCH_SIZE * 2 + 2)
        ]

        def fake_batch(request_path, output_path, expected, java, classpath):
            return {
                identity: {
                    "source": identity[0],
                    "game_key": identity[1],
                    "source_payload_sha256": receipt["source_payload_sha256"],
                    "content_sha256": receipt["content_sha256"],
                    "status": "FINGERPRINTED",
                }
                for identity, receipt in expected.items()
            }

        with tempfile.TemporaryDirectory() as temporary:
            with patch.object(audit, "_execute_java_batch", fake_batch):
                results, batches, workers = audit.run_java_batches(
                    iter(requests), Path(temporary), "java", "classpath", workers=2)
        self.assertEqual(len(results), len(requests))
        self.assertEqual(batches, 3)
        self.assertEqual(workers, 2)

    def test_audit_counts_all_train_candidates_without_opening_held_out_payloads(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            dbn_path = root / "diplobn.sqlite"
            web_path = root / "webdiplomacy.sqlite"
            index_path = root / "games.jsonl"
            output_path = root / "audit.json"

            dbn_payload = json.dumps({
                "GamePhases": [{
                    "Phase": 0,
                    "Status": "Spring 1901",
                    "Units": {},
                    "SupplyCenters": {},
                }],
            }, separators=(",", ":"))
            dbn_hash = audit.sha(dbn_payload.encode("utf-8"))
            dbn_key = next(
                str(key) for key in range(1, 1000)
                if audit.split("DIPLOBN", str(key)) == "TRAIN"
            )
            train_web_key = next(
                str(key) for key in range(1000, 3000)
                if audit.split("WEBDIPLOMACY", str(key)) == "TRAIN"
            )
            heldout_web_key = next(
                str(key) for key in range(3000, 5000)
                if audit.split("WEBDIPLOMACY", str(key)) != "TRAIN"
            )
            train_payload = "{}"
            heldout_payload = "must-not-be-read"
            train_hash = audit.sha(train_payload.encode("utf-8"))
            heldout_hash = audit.sha(heldout_payload.encode("utf-8"))

            index_row = {
                "source": "DIPLOBN",
                "game_key": dbn_key,
                "payload_sha256": dbn_hash,
                "split": "TRAIN",
            }
            index_raw = (json.dumps(index_row, separators=(",", ":")) + "\n").encode("utf-8")
            index_path.write_bytes(index_raw)

            for path, source, records in (
                (dbn_path, "DIPLOBN", [(dbn_key, dbn_payload, dbn_hash)]),
                (web_path, "WEBDIPLOMACY", [
                    (train_web_key, train_payload, train_hash),
                    (heldout_web_key, heldout_payload, heldout_hash),
                ]),
            ):
                with closing(sqlite3.connect(path)) as connection:
                    with connection:
                        connection.execute("""
                            CREATE TABLE catalog_game (
                                source_type TEXT NOT NULL,
                                external_key TEXT NOT NULL,
                                source_payload_sha256 TEXT NOT NULL,
                                source_payload TEXT NOT NULL
                            )
                        """)
                        connection.executemany(
                            "INSERT INTO catalog_game VALUES (?, ?, ?, ?)",
                            [(source, key, fingerprint, payload)
                             for key, payload, fingerprint in records],
                        )

            def fake_java_batches(requests, directory, java, classpath, workers):
                results = {}
                for request in requests:
                    identity = (request["source"], request["game_key"])
                    results[identity] = {
                        "source": request["source"],
                        "game_key": request["game_key"],
                        "source_payload_sha256": request["source_payload_sha256"],
                        "content_sha256": request["content_sha256"],
                        "status": "FINGERPRINTED",
                        "movement_frames": 4,
                        "trajectory_sha256": "a" * 64,
                        "prefix_sha256": "b" * 64,
                    }
                return results, 1, 1

            with patch.object(audit, "EXPECTED_INDEX", audit.sha(index_raw)):
                with patch.object(audit, "run_java_batches", fake_java_batches):
                    report = audit.audit(
                        dbn_path, web_path, index_path, "fake-classpath", output_path, workers=1)

            self.assertEqual(report["candidate_games"], 1)
            self.assertEqual(report["new_webdiplomacy_games_by_split"]["TRAIN"], 1)
            self.assertEqual(report["new_webdiplomacy_games_by_split"]["VALIDATION"]
                             + report["new_webdiplomacy_games_by_split"]["TEST"], 1)
            self.assertEqual(report["held_out_payloads_opened"], 0)
            self.assertEqual(report["payload_reads_by_source"]["WEBDIPLOMACY"], 1)
            self.assertFalse(report["admission_performed"])
            self.assertTrue(output_path.is_file())


if __name__ == "__main__":
    unittest.main()
