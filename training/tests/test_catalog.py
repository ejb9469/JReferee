"""Source admission and hash-only held-out boundary regression checks."""

from contextlib import closing
import io
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch
from contextlib import redirect_stdout

from training import catalog as prepare
from neural.reanalysis_cache import check_admission


def keys(source, split, count=1):
    return [str(key) for key in range(1, 1000) if prepare.audit.split(source, str(key)) == split][:count]


def replay(count=8, terminal=False):
    return {
        "counts": {"movement_roots": count, "movements_resolved": count},
        "verified_movement_turns": list(range(count - int(terminal))),
        "policy_movement_turns": list(range(count - int(terminal))),
        "findings": ([{"phase": "Finished", "code": "FINAL_UNIT_OVERLAP"},
                      {"phase": "Finished", "code": "FINAL_SNAPSHOT_EXCLUDED"}] if terminal else []),
    }


def fingerprint(identity, frames=4):
    prefixes = [prepare.audit.sha(("prefix" + str(turn) + (str(identity) if turn > 1 else "")).encode())
                for turn in range(1, min(frames, 4) + 1)]
    return {
        "status": "FINGERPRINTED", "movement_frames": frames,
        "trajectory_sha256": prepare.audit.sha(("trajectory" + str(identity)).encode()),
        "prefix_sha256": prefixes[3] if frames >= 4 else None, "prefixes_sha256": prefixes,
    }


class PreparationTests(unittest.TestCase):
    def test_terminal_only_preserves_verified_earlier_roots(self):
        self.assertEqual(prepare.verified_turns(replay()), ("PASS_REPLAY", [0, 2, 4, 7]))
        self.assertEqual(prepare.verified_turns(replay(4, True)),
                         ("PASS_VERIFIED_NONTERMINAL_ROOTS", [0, 1, 2]))
        mixed = replay(4, True)
        mixed["findings"].append({"phase": "Diplomacy", "code": "UNREPRESENTED_CONVOY_CHOICE"})
        self.assertEqual(prepare.verified_turns(mixed), ("BLOCKED_MECHANICS_FINDINGS", []))
        mislabeled = replay(4, True)
        mislabeled["findings"][0]["phase"] = "Diplomacy"
        self.assertEqual(prepare.verified_turns(mislabeled)[0], "BLOCKED_MECHANICS_FINDINGS")
        empty_or_terminal = replay(4)
        empty_or_terminal["policy_movement_turns"] = [0, 2]
        self.assertEqual(prepare.verified_turns(empty_or_terminal), ("PASS_REPLAY", [0, 2]))

    def test_incomplete_replay_cannot_supply_positions(self):
        for field, value in (("movements_resolved", 3), ("movement_roots", True)):
            report = replay(4)
            report["counts"][field] = value
            self.assertEqual(prepare.verified_turns(report)[0], "BLOCKED_INCOMPLETE_REPLAY")
        report = replay(4, True)
        report["verified_movement_turns"] = [0, 1, 3]
        self.assertEqual(prepare.verified_turns(report)[0], "BLOCKED_INCOMPLETE_REPLAY")

    def run_prepare(self, directory, reference_frames=4, missing_reference=False):
        dbs, captured = {}, {}
        press = dict(zip(keys("WEBDIPLOMACY", "TRAIN", 4),
                         ("Regular", "RulebookPress", "PublicPressOnly", "NoPress")))
        for source in prepare.audit.SOURCES:
            path = directory / (source.lower() + ".sqlite")
            with closing(sqlite3.connect(path)) as connection:
                with connection:
                    connection.execute("CREATE TABLE catalog_game "
                                       "(source_type TEXT, external_key TEXT, source_payload_sha256 TEXT, "
                                       "source_payload TEXT)")
                    selected = (list(press) if source == "WEBDIPLOMACY" else keys(source, "TRAIN"))
                    selected += keys(source, "VALIDATION") + keys(source, "TEST")
                    for key in selected:
                        payload = json.dumps({"source": source, "key": key})
                        digest = prepare.audit.sha(payload.encode())
                        connection.execute("INSERT INTO catalog_game VALUES (?, ?, ?, ?)",
                                           (source, key, digest, payload))
                        captured[source, key] = digest
            dbs[source] = path
        index = directory / "games.jsonl"
        index.write_bytes(b"frozen-index-fixture\n")
        previous = {identity: digest for identity, digest in captured.items() if identity[0] == "DIPLOBN"}
        seen = []

        def web_projection(payload, key, digest):
            return {"schema": "jreferee-webdiplomacy-mechanics-fixture-v1", "source": "WEBDIPLOMACY",
                    "split": "TRAIN", "game_key": key, "source_payload_sha256": digest}, {}, {}, None

        def engine(request_path, output_path, expected, java, classpath):
            result = {}
            for line in request_path.read_text().splitlines():
                request = json.loads(line)
                identity = request["source"], request["game_key"]
                seen.append(identity)
                if request["source"] == "WEBDIPLOMACY":
                    projection = json.loads(request["content"])
                    self.assertEqual(projection["schema"], "jreferee-webdiplomacy-catalog-projection-v1")
                    self.assertEqual(projection["split"], prepare.audit.split(*identity))
                row = {name: request[name] for name in (
                    "source", "game_key", "split", "source_payload_sha256", "content_sha256")}
                reference = ("WEBDIPLOMACY", keys("WEBDIPLOMACY", "TEST")[0])
                row.update(fingerprint(identity, reference_frames if identity == reference else 4))
                if missing_reference and identity == reference:
                    row["status"] = "INVALID_SOURCE"
                if reference_frames < 4 and identity == ("WEBDIPLOMACY", next(iter(press))):
                    row["prefixes_sha256"][reference_frames - 1] = (
                        fingerprint(reference, reference_frames)["prefixes_sha256"][-1])
                if identity[0] == "WEBDIPLOMACY" and request["split"] == "TRAIN":
                    row.update(press_type=press[identity[1]], replay=replay(4))
                result[identity] = row
            return result

        with patch.object(prepare.audit, "read_index", return_value=(index.read_bytes(), previous)):
            with patch.object(prepare.audit, "project_diplobn", return_value={"GamePhases": []}):
                with patch.object(prepare.audit, "project_webdiplomacy", side_effect=web_projection):
                    with patch.object(prepare, "execute_batch", side_effect=engine):
                        with redirect_stdout(io.StringIO()):
                            report = prepare.prepare(dbs["DIPLOBN"], dbs["WEBDIPLOMACY"], index,
                                                     directory / "prepared", "fixture-classpath", workers=2)
        self.assertEqual(set(seen), set(captured))
        return report, directory / "prepared"

    def test_all_press_types_are_admitted_and_held_out_exports_are_hash_only(self):
        with tempfile.TemporaryDirectory() as temporary:
            report, directory = self.run_prepare(Path(temporary))
            admitted = check_admission(report)
            self.assertEqual(len(admitted), 4)
            self.assertEqual(report["summary"]["by_press_type"],
                             {"NoPress": 1, "PublicPressOnly": 1, "Regular": 1, "RulebookPress": 1})
            self.assertEqual({path.stem for path in (directory / "games").iterdir()}, set(admitted))
            fingerprints = json.loads((directory / "fingerprints.json").read_bytes())
            for row in fingerprints["games"]:
                self.assertNotIn("content", row)
                self.assertNotIn("replay", row)
            self.assertEqual(report["held_out_positions_exported"], 0)
            self.assertEqual(list(directory.parent.glob("v6-fingerprints-*")), [])

    def test_missing_held_out_fingerprint_fails_closed(self):
        with tempfile.TemporaryDirectory() as temporary:
            report, directory = self.run_prepare(Path(temporary), missing_reference=True)
            self.assertFalse(report["ready"])
            self.assertEqual(report["games"], [])
            self.assertFalse((directory / "games").exists())
            self.assertEqual(report["summary"]["blockers"]["INCOMPLETE_REFERENCE_FINGERPRINTS"], 4)
            self.assertEqual(len(report["summary"]["unfingerprinted_references"]), 1)

    def test_short_held_out_references_exclude_matching_prefixes(self):
        for frames in (1, 2, 3):
            with self.subTest(frames=frames), tempfile.TemporaryDirectory() as temporary:
                report, directory = self.run_prepare(Path(temporary), reference_frames=frames)
                self.assertTrue(report["reference_fingerprints_complete"])
                self.assertEqual(report["summary"]["unfingerprinted_references"], [])
                self.assertEqual([row["movement_frames"] for row in report["summary"]["short_references"]],
                                 [frames])
                excluded = 4 if frames == 1 else 1
                self.assertEqual(report["summary"]["blockers"], {"SHORT_REFERENCE_PREFIX_COLLISION": excluded})
                self.assertEqual(len(report["games"]), 4 - excluded)
                self.assertEqual(report["ready"], frames > 1)
                if frames > 1:
                    self.assertEqual(set(check_admission(report)), set(keys("WEBDIPLOMACY", "TRAIN", 4)[1:]))
                    self.assertEqual(len(list((directory / "games").iterdir())), 3)
                else:
                    self.assertFalse((directory / "games").exists())

    def test_scanner_requires_complete_prefix_hashes_and_hash_only_held_out_rows(self):
        identity = "WEBDIPLOMACY", keys("WEBDIPLOMACY", "VALIDATION")[0]
        row = dict(source=identity[0], game_key=identity[1], split="VALIDATION",
                   source_payload_sha256=prepare.audit.sha(b"raw"), content_sha256=prepare.audit.sha(b"content"),
                   **fingerprint(identity))
        expected = {identity: {name: row[name] for name in
                              ("source_payload_sha256", "content_sha256", "split")}}
        with tempfile.TemporaryDirectory() as temporary, patch.object(prepare.subprocess, "run"):
            output = Path(temporary) / "result.jsonl"

            def scan(value):
                output.write_text(json.dumps(value) + "\n")
                return prepare.execute_batch(Path(temporary) / "request.jsonl", output,
                                             expected, "java", "classes")

            self.assertEqual(scan(row), {identity: row})
            for bad in (None, [], row["prefixes_sha256"][:3], ["invalid"] * 4,
                        row["prefixes_sha256"][:3] + [prepare.audit.sha(b"different")]):
                with self.subTest(prefixes=bad), self.assertRaisesRegex(
                        prepare.audit.AuditError, "Malformed semantic fingerprint"):
                    scan(dict(row, prefixes_sha256=bad))
            with self.assertRaisesRegex(prepare.audit.AuditError, "hash-only contract"):
                scan(dict(row, content="held-out board"))

    def test_semantic_and_raw_duplicates_stay_excluded(self):
        identities = [("WEBDIPLOMACY", key) for key in keys("WEBDIPLOMACY", "TRAIN", 2)]
        identities.append(("DIPLOBN", keys("DIPLOBN", "TRAIN")[0]))
        captured = {identity: prepare.audit.sha(str(identity).encode()) for identity in identities}
        rows = {identity: {
            "source": identity[0], "game_key": identity[1], "split": "TRAIN", **fingerprint(identity),
            "press_type": "Regular", "replay": replay(4),
        } for identity in identities}
        rows[identities[1]]["trajectory_sha256"] = rows[identities[0]]["trajectory_sha256"]
        complete, candidates = prepare.classify(captured, rows, {})
        self.assertTrue(complete)
        self.assertTrue(all("TRAJECTORY_COLLISION" in row["blockers"] for row in candidates))
        captured[identities[1]] = captured[identities[0]]
        _, candidates = prepare.classify(captured, rows, {})
        self.assertTrue(all("RAW_DUPLICATE" in row["blockers"] for row in candidates))
        rows[identities[1]]["prefix_sha256"] = rows[identities[0]]["prefix_sha256"]
        rows[identities[1]]["prefixes_sha256"][3] = rows[identities[0]]["prefix_sha256"]
        _, candidates = prepare.classify(captured, rows, {})
        self.assertTrue(all("PREFIX_COLLISION" in row["blockers"] for row in candidates))


if __name__ == "__main__":
    unittest.main()
