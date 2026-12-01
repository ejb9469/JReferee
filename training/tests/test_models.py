import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import torch

from training.evaluation import evaluate
from training.models import inference_identity
from training.settings import Settings, ending_year, stopping_draw, stopping_weight, validate_ending


class ModelIdentityTest(unittest.TestCase):
    def test_custom_ending_schedule_is_frozen_and_round_trips(self):
        source = [[1903, 0.25], [1905, 1.0]]
        settings = Settings(stopping_schedule=source)
        source[0][1] = 0.9
        self.assertEqual(settings.stopping_schedule, ((1903, 0.25), (1905, 1.0)))
        self.assertIsNone(ending_year(settings.game_ender))
        self.assertEqual(validate_ending(settings.game_ender), settings.game_ender)
        self.assertEqual([stopping_weight(year, settings.game_ender) for year in range(1902, 1907)],
                         [0.0, 0.25, 0.25, 1.0, 1.0])
        self.assertEqual(settings.ending_argument, "YEAR_START_SCHEDULE_V1:1903=0.25,1905=1.0")
        self.assertEqual(Settings(stopping_schedule=((1909, 0.2), (1913, 0.4))).game_ender,
                         Settings().game_ender)
        self.assertEqual(stopping_draw(0, 1909), float.fromhex("0x1.e086c25110a3ep-2"))
        for schedule in ([], [[1903, float("nan")]], [[1903, 1.1]], [[1903, True]],
                         [[1903, 0.5], [1902, 0.5]], [[1903, 0.5], [1903, 0.1]]):
            with self.subTest(schedule=schedule), self.assertRaises(ValueError):
                Settings(stopping_schedule=schedule)
        with self.assertRaisesRegex(ValueError, "Choose"):
            Settings(last_year=1930, stopping_schedule=((1903, 0.5),))
        with self.assertRaisesRegex(ValueError, "canonical"):
            validate_ending({"rule": "FIXED_YEAR", "last_year": None})

    def test_provenance_changes_do_not_hide_unchanged_inference(self):
        model = torch.nn.Linear(2, 1)
        semantics = {"hidden": 2, "target": "fixture"}
        before = inference_identity(model, semantics)
        files = []
        for epoch in (0, 1):
            stream = io.BytesIO()
            torch.save({"epoch": epoch, "state_dict": model.state_dict()}, stream)
            files.append(stream.getvalue())
        self.assertNotEqual(files[0], files[1])
        restored = torch.nn.Linear(2, 1)
        restored.load_state_dict(torch.load(io.BytesIO(files[1]), weights_only=True)["state_dict"])
        self.assertEqual(inference_identity(restored, semantics), before)
        with torch.no_grad():
            restored.weight[0, 0] += 0.01
        self.assertNotEqual(inference_identity(restored, semantics), before)
        self.assertNotEqual(inference_identity(model, {**semantics, "target": "changed"}), before)

    def test_unchanged_networks_never_start_evaluation_games(self):
        with tempfile.TemporaryDirectory() as temporary:
            run = Path(temporary)
            for name in ("assets/incumbent/policy-java/model.bin", "assets/incumbent/value.bin",
                         "protocol.json", "snapshot/snapshot.json"):
                path = run / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"fixture")
            meta = {"inference_identities": {"policy": "same", "value": "same"}}
            for controlled in (False, True):
                with (self.subTest(controlled=controlled),
                      patch("training.evaluation.load", return_value=({}, Settings())),
                      patch("training.evaluation.snapshot_path", return_value=(run / "snapshot", meta)),
                      patch("training.evaluation.status", return_value={"state": "EVALUATION_SKIPPED"}),
                      patch("training.evaluation.process") as native,
                      patch("training.evaluation.reserve_seeds") as allocator):
                    report = evaluate(run, controlled=controlled)
                self.assertEqual(report["state"], "SKIPPED_NO_TRAINED_CHANGE")
                self.assertEqual(report["games"], 0)
                self.assertFalse(report["promotion_performed"])
                native.assert_not_called()
                allocator.assert_not_called()


if __name__ == "__main__":
    unittest.main()