"""Protocol, frozen artifact and rotation-level result checks."""

import math
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

import v6_run as run


class RunTests(unittest.TestCase):
    def test_seed_ranges_are_disjoint_and_bounded(self):
        plan = run.seed_plan(9000, 1391)
        ranges = [range(int(row["first"]), int(row["last"]) + 1) for row in plan.values()]
        self.assertEqual([len(values) for values in ranges], [64, 1391, 56, 56])
        for index, first in enumerate(ranges):
            for second in ranges[index + 1:]:
                self.assertFalse(set(first).intersection(second))
        with self.assertRaisesRegex(ValueError, "overflows"):
            run.seed_plan((1 << 63) - 100, 1000)

    def test_runtime_jars_are_frozen_and_reject_implicit_classpaths(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "classes"
            source.mkdir()
            (source / "Fixture.class").write_bytes(b"fixture class bytes")
            first, second = root / "first", root / "second"
            first.mkdir()
            second.mkdir()
            a = run.freeze_classpath([source], first)[0]
            b = run.freeze_classpath([source], second)[0]
            self.assertEqual(a["sha256"], b["sha256"])
            (source / "Fixture.class").write_bytes(b"later source change")
            self.assertEqual(run.receipt(a["file"])["sha256"], a["sha256"])
            bad = root / "bad.jar"
            with zipfile.ZipFile(bad, "x") as archive:
                archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nClass-Path: unpinned.jar\n")
            destination = root / "bad-runtime"
            destination.mkdir()
            with self.assertRaisesRegex(ValueError, "Class-Path"):
                run.freeze_classpath([bad], destination)

    def test_positive_mean_alone_does_not_establish_improvement(self):
        values = [-0.2, 0.2, -0.1, 0.1, -0.2, 0.2, 0.0, 0.1]
        mean = math.fsum(values) / 8
        se = math.sqrt(math.fsum((value - mean) ** 2 for value in values) / 7 / 8)
        report = run.match_summary({"rotation_deltas": values, "mean_delta": mean, "standard_error": se})
        self.assertGreater(report["mean_delta"], 0)
        self.assertLess(report["rotation_t_interval_95"][0], 0)
        with self.assertRaisesRegex(ValueError, "statistics"):
            run.match_summary({"rotation_deltas": values, "mean_delta": mean, "standard_error": se / 7})
        with self.assertRaisesRegex(ValueError, "rotation"):
            run.match_summary({"rotation_deltas": values[:-1], "mean_delta": mean, "standard_error": se})

    def test_input_copy_is_exclusive_and_preserves_original(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source, target = root / "v5.pt", root / "frozen.pt"
            source.write_bytes(b"frozen model fixture")
            pin = run.freeze(source, target)
            self.assertEqual(run.receipt(source), pin)
            self.assertEqual(run.receipt(target), pin)
            with self.assertRaises(FileExistsError):
                run.freeze(source, target)
            self.assertEqual(source.read_bytes(), b"frozen model fixture")

    def test_planning_freezes_inputs_without_starting_collection(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for name in ("classes", "reference"):
                (root / name).mkdir()
            for name in ("v5.pt", "anchor.bin", "fixture.json", "fingerprints.json",
                         "reference/export.json", "reference/model.bin", "reference/parity.bin",
                         "classes/Fixture.class"):
                (root / name).write_bytes(b"synthetic planning fixture")
            run.write_json(root / "admission.json", {
                "last_year": run.LAST_YEAR, "positions_per_game": 4,
                "semantic_index_sha256": run.receipt(root / "fingerprints.json")["sha256"],
            })
            games = {"1": {"fixture": {"file": "fixture.json", **run.receipt(root / "fixture.json")}}}
            args = SimpleNamespace(
                admission=root / "admission.json", output=root / "run", first_seed=9000,
                initial_policy=root / "v5.pt", anchor=root / "anchor.bin", reference_export=None,
                value="baseline", java="java", workers=2, classpath=str(root / "classes"))
            with (
                patch("torch.cuda.is_available", return_value=True),
                patch.object(run, "check_admission", return_value=games),
                patch.object(run, "reference_export", return_value=root / "reference"),
                patch.object(run.os, "execv", side_effect=AssertionError("Must return to the launcher")),
            ):
                run.plan_run(args)
            plan = run.read_json(root / "run/protocol.json")
            run.checked_inputs(root / "run", plan)
            self.assertFalse((root / "run/execution.json").exists())
            self.assertFalse((root / "run/model").exists())
            self.assertEqual(list((root / "run/collection").iterdir()), [])
            plan["workers"] += 1
            with self.assertRaisesRegex(ValueError, "Frozen protocol changed"):
                run.checked_inputs(root / "run", plan)


if __name__ == "__main__":
    unittest.main()