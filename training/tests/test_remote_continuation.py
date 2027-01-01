"""Shared continuation routing and frozen remote-execution regression checks."""

import importlib.util
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from training import artifacts, remote


ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("campaign_driver", ROOT / "helper-scripts/learning_campaign.py")
driver = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(driver)


def configuration(root, port=7443):
    path = root / f"workers-{port}.json"
    artifacts.write_json(path, {
        "schema": remote.CONFIG_SCHEMA, "job_timeout_seconds": 120,
        "workers": [{"id": "worker", "ip": "127.0.0.1", "port": port, "slots": 2, "heap_mib": 256}],
    })
    return remote.Configuration.read(path)


class RemoteContinuationTest(unittest.TestCase):
    def test_prepare_pins_configuration_and_driver_without_contacting_workers(self):
        with tempfile.TemporaryDirectory() as folder:
            run = Path(folder)
            (run / "rounds").mkdir()
            artifacts.write_json(run / "protocol.json", {"test": "protocol"})
            api = SimpleNamespace(artifacts=artifacts)
            config = configuration(run)
            with patch.object(remote.RemoteCollector, "check", side_effect=AssertionError("network in Prepare")):
                record = driver.remote_execution(api, run, config, create=True)
                self.assertEqual(driver.remote_execution(api, run, config), record)
                self.assertEqual(driver.remote_execution(api, run, config, create=True), record)
            self.assertEqual(artifacts.read_json(run / "remote-continuation/workers.json"), config.document())
            self.assertFalse((run / "remote-execution.json").exists())
            with self.assertRaisesRegex(ValueError, "changed"):
                driver.remote_execution(api, run, configuration(run, port=7444))
            (run / "remote-continuation/learning_campaign.py").write_bytes(b"altered")
            with self.assertRaisesRegex(ValueError, "runner changed"):
                driver.remote_execution(api, run, config)

    def test_execution_mode_cannot_change_after_preparation_or_collection(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            source, run = root / "source", root / "run"
            source.mkdir()
            run.mkdir()
            (run / "rounds").mkdir()
            for name in ("protocol.json", "identity.json", ".run.lock"):
                (run / name).write_text("{}", encoding="utf-8")
            config = configuration(root)
            api = SimpleNamespace(artifacts=artifacts)
            for blocker in (driver.PREPARATION, "remote-execution.json", driver.WORKER_EXECUTION):
                artifacts.write_json(run / blocker, {})
                with self.subTest(blocker=blocker), self.assertRaises(ValueError):
                    driver.remote_execution(api, run, config, create=True)
                self.assertFalse((run / driver.REMOTE_CONTINUATION).exists())
                (run / blocker).unlink()
            artifacts.write_json(run / driver.PREPARATION, {})
            with patch.object(driver, "bootstrap", side_effect=AssertionError("must fail before bootstrap")):
                with self.assertRaisesRegex(ValueError, "switch"):
                    driver.execute("prepare", root, source, run, remote_config=root / "workers-7443.json")
                artifacts.write_json(run / driver.PREPARATION, {"remote_continuation": {}}, replace=True)
                with self.assertRaisesRegex(ValueError, "switch"):
                    driver.execute("run", root, source, run)
                with self.assertRaisesRegex(ValueError, "--workers"):
                    driver.execute("prepare", root, source, run, workers=2,
                                   remote_config=root / "workers-7443.json")

    def test_collection_hook_leaves_fitting_comparison_and_local_route_unchanged(self):
        run = Path("/campaign")
        collect = Mock(return_value="collection")
        history = SimpleNamespace(collect=collect, fit_round=Mock(), compare=Mock())
        api = SimpleNamespace(experiment=SimpleNamespace(collect=collect))
        with driver.remote_collection(api, history, run, None):
            self.assertIs(history.collect, collect)
        with patch.object(remote, "RemoteCollector") as factory:
            with driver.remote_collection(api, history, run, "configuration"):
                for number in (1, 2):
                    self.assertEqual(history.collect(run, "plan", "settings", number), "collection")
                    self.assertEqual(collect.call_args.kwargs, {"collector": factory.return_value})
                factory.return_value.prepare.assert_called_once_with(run, "plan")
                with self.assertRaisesRegex(ValueError, "different campaign"):
                    history.collect(Path("/other"), "plan", "settings", 3)
            self.assertIs(history.collect, collect)
            history.fit_round.assert_not_called()
            history.compare.assert_not_called()
            with self.assertRaisesRegex(RuntimeError, "interrupted"):
                with driver.remote_collection(api, history, run, "configuration"):
                    raise RuntimeError("interrupted")
            self.assertIs(history.collect, collect)
            factory.return_value.prepare.reset_mock()
            with driver.remote_collection(api, history, run, "configuration"):
                history.compare()
            factory.return_value.prepare.assert_not_called()

    def test_basic_source_is_rejected_before_initialization_or_seed_reservation(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            source, run = root / "basic", root / "new"
            source.mkdir()
            api = SimpleNamespace(experiment=SimpleNamespace(continue_learning=Mock()))
            with patch.object(driver, "bootstrap", return_value=api), \
                    patch.object(driver, "remote_configuration", return_value=configuration(root)):
                with self.assertRaisesRegex(ValueError, "basic remote campaign is not eligible"):
                    driver.execute("prepare", root, source, run, remote_config=root / "workers-7443.json")
            api.experiment.continue_learning.assert_not_called()
            self.assertFalse(run.exists())

    def test_unknown_outcome_blocks_retry_and_completed_receipt_recovers(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            collector = remote.RemoteCollector(configuration(root))
            collector.protocol = {"bytes": 1, "sha256": "a" * 64}
            container = root / "game"
            work = container / "attempt-0001"
            work.mkdir(parents=True)
            expected = {"game": "assigned"}
            artifacts.write_json(work / "request.json", expected)
            submission = {
                "schema": remote.EXECUTION_SCHEMA, "protocol": collector.protocol,
                "worker": collector.configuration.document()["workers"][0],
                "request": artifacts.receipt(work / "request.json"),
            }
            artifacts.write_json(work / "remote-submission.json", submission)
            with self.assertRaisesRegex(RuntimeError, "Unknown remote outcome"):
                collector._recover(container, expected)
            (work / "cache").mkdir()
            artifacts.write_json(work / "cache/manifest.json", {"complete": True})
            terminal = {
                "schema": remote.RESULT_SCHEMA, "complete": True, "cleanup_complete": True,
                "worker": "worker", "protocol_sha256": collector.protocol["sha256"],
                "request_file": str(work / "request.json"),
                "request_sha256": submission["request"]["sha256"],
                "job": "93db9413-d0df-47d0-aa48-c213b005c68d",
                "manifest": {"file": str(work / "cache/manifest.json"),
                             **artifacts.receipt(work / "cache/manifest.json")},
            }
            artifacts.write_json(work / "remote-complete.json", terminal)
            self.assertEqual(collector._recover(container, expected), work)
            self.assertEqual(len(list(container.iterdir())), 1)

    def test_basic_remote_entry_point_refuses_historical_campaigns(self):
        with tempfile.TemporaryDirectory() as folder:
            run = Path(folder)
            configuration(run)
            for marker in ("historical-replay", driver.REMOTE_CONTINUATION):
                path = run / marker
                path.touch()
                with self.subTest(marker=marker), self.assertRaisesRegex(ValueError, "preserved"):
                    remote.main(["run", "--run", str(run), "--config", str(run / "workers-7443.json")])
                path.unlink()


if __name__ == "__main__":
    unittest.main()
