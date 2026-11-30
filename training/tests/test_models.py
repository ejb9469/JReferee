import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import torch

from training.evaluation import evaluate
from training.models import inference_identity
from training.settings import Settings


class ModelIdentityTest(unittest.TestCase):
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
            with (patch("training.evaluation.load", return_value=({}, Settings())),
                  patch("training.evaluation.snapshot_path", return_value=(run / "snapshot", meta)),
                  patch("training.evaluation.status", return_value={"state": "EVALUATION_SKIPPED"}),
                  patch("training.evaluation.process") as native):
                report = evaluate(run)
            self.assertEqual(report["state"], "SKIPPED_NO_TRAINED_CHANGE")
            self.assertEqual(report["games"], 0)
            self.assertFalse(report["promotion_performed"])
            native.assert_not_called()


if __name__ == "__main__":
    unittest.main()
