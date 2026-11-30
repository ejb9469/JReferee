from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from training.artifacts import (
    freeze_classpath, locked, read_json, receipt, relative_file, reserve_seeds, write_json,
)
from training.evaluation import rotation_summary
from training.experiment import attempt, completed, publish
from training.settings import Settings


class ArtifactTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def test_atomic_exclusive_publication_and_failure(self):
        path = self.root / "receipt.json"
        write_json(path, {"round": 1})
        original = receipt(path)
        with self.assertRaises(FileExistsError):
            write_json(path, {"round": 2})
        self.assertEqual(receipt(path), original)
        with patch("training.artifacts.json.dump", side_effect=RuntimeError("interrupted write")):
            with self.assertRaisesRegex(RuntimeError, "interrupted"):
                write_json(path, {"round": 2}, replace=True)
        self.assertEqual(receipt(path), original)
        self.assertEqual(list(self.root.glob("*.pending")), [])
        write_json(path, {"round": 2}, replace=True)
        self.assertEqual(read_json(path), {"round": 2})

    def test_seed_reservations_are_serial_and_never_reused(self):
        ledger = self.root / "seeds.sqlite3"
        with self.assertRaisesRegex(ValueError, "first-seed"):
            reserve_seeds(ledger, "missing", 10)
        self.assertEqual(reserve_seeds(ledger, "initial", 10, 2575)["last"], "2584")
        with ThreadPoolExecutor(2) as pool:
            results = list(pool.map(lambda name: reserve_seeds(ledger, name, 10), ("a", "b")))
        self.assertEqual(sorted(result["first"] for result in results), ["2585", "2595"])
        with self.assertRaisesRegex(ValueError, "overlaps"):
            reserve_seeds(ledger, "overlap", 1, 2580)
        with self.assertRaisesRegex(ValueError, "already"):
            reserve_seeds(ledger, "initial", 10)

    def test_owned_run_releases_lock_on_failure(self):
        path = self.root / ".lock"
        with self.assertRaisesRegex(ValueError, "failure"):
            with locked(path):
                with self.assertRaisesRegex(RuntimeError, "owns"):
                    with locked(path):
                        self.fail("Concurrent owner")
                raise ValueError("failure")
        with locked(path):
            pass

    def test_attempts_preserve_partial_and_reject_changed_publications(self):
        first = attempt(self.root / "round")
        write_json(first / "partial.json", {"complete": False})
        second = attempt(self.root / "round")
        self.assertIsNone(completed(self.root / "round"))
        write_json(second / "result.json", {"complete": True})
        publish(self.root / "round", second / "result.json")
        self.assertEqual(completed(self.root / "round"), second / "result.json")
        self.assertTrue((first / "partial.json").is_file())
        write_json(second / "result.json", {"complete": False}, replace=True)
        with self.assertRaisesRegex(ValueError, "changed"):
            completed(self.root / "round")
        with self.assertRaisesRegex(ValueError, "escapes"):
            relative_file(self.root, "../outside")

    def test_classpath_is_deterministic_and_has_no_implicit_dependencies(self):
        source = self.root / "classes"
        source.mkdir()
        (source / "Synthetic.class").write_bytes(b"fixture")
        outputs = [self.root / name for name in ("a", "b")]
        for output in outputs:
            output.mkdir()
            freeze_classpath([source], output)
        self.assertEqual(receipt(outputs[0] / "classpath-000.jar"), receipt(outputs[1] / "classpath-000.jar"))
        jar = self.root / "implicit.jar"
        with zipfile.ZipFile(jar, "x") as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nClass-Path: outside.jar\n")
        target = self.root / "c"
        target.mkdir()
        with self.assertRaisesRegex(ValueError, "Implicit"):
            freeze_classpath([jar], target)

    def test_split_and_evaluation_seeds_are_assigned_before_outcomes(self):
        settings = Settings()
        rounds, evaluation = settings.schedule(2575)
        training = {game["seed"] for row in rounds for game in row["games"] if game["split"] == "TRAIN"}
        validation = {game["seed"] for row in rounds for game in row["games"] if game["split"] == "VALIDATION"}
        self.assertTrue(training.isdisjoint(validation))
        self.assertEqual(len(training), settings.rounds * settings.train_games)
        self.assertEqual(len(validation), settings.rounds * settings.validation_games)
        self.assertGreater(int(evaluation["first_seed"]), max(map(int, training | validation)))
        self.assertEqual(settings.seed_count, len(training | validation) + settings.rotations * 7)
        with self.assertRaisesRegex(ValueError, "independent"):
            replace(settings, validation_games=2)
        with self.assertRaisesRegex(ValueError, "1024"):
            replace(settings, train_games=512)

    def test_rotation_interval_and_malformed_native_summary(self):
        overall = {"rotation_deltas": [0.0] * 8, "mean_delta": 0.0, "standard_error": 0.0}
        self.assertEqual(rotation_summary(overall, 8)["rotation_t_interval_95"], [0.0, 0.0])
        overall = {"rotation_deltas": [0.0, 0.2], "mean_delta": 0.1, "standard_error": 0.1}
        result = rotation_summary(overall, 2)
        self.assertAlmostEqual(result["rotation_t_interval_95"][0], -1.1706204736)
        with self.assertRaisesRegex(ValueError, "statistics"):
            rotation_summary({**overall, "mean_delta": 0.2}, 2)
        with self.assertRaisesRegex(ValueError, "complete"):
            rotation_summary(overall, 8)


if __name__ == "__main__":
    unittest.main()
