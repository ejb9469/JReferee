"""Optional real-engine check; requires JAVA_HOME and JREFEREE_TEST_CLASSPATH."""

from contextlib import closing
from dataclasses import asdict, replace
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch
from urllib.request import urlopen

import torch

from training.artifacts import read_json, receipt, write_json
from training.data import GameTargets, ReplayData
from training.evaluation import evaluate
from training.experiment import execute, initialize, java_command, load, read_collection, snapshot_path
from training.models import identities, load_value, import_value
from training.runtime import jdk, process
from training.settings import Settings, stopping_draw, stopping_weight
from training.tests.fixtures import models


@unittest.skipUnless(os.environ.get("JAVA_HOME") and os.environ.get("JREFEREE_TEST_CLASSPATH"),
                     "Set JAVA_HOME and JREFEREE_TEST_CLASSPATH for the real-engine integration")
class IntegrationTest(unittest.TestCase):
    def test_stochastic_learning_weights_model_contract_and_paired_endings(self):
        self.ending_campaign(None, controlled=False)

    def test_custom_schedule_controlled_comparison_and_native_viewer(self):
        self.ending_campaign(((1903, 0.25), (1905, 1.0)), controlled=True)

    def ending_campaign(self, schedule, controlled):
        with tempfile.TemporaryDirectory(prefix="jreferee-stochastic-test-") as temporary:
            root = Path(temporary)
            fixtures = root / "fixtures"
            java, _ = jdk(os.environ["JAVA_HOME"])
            classpath = os.environ["JREFEREE_TEST_CLASSPATH"]
            process([java, "-Xmx1g", "-cp", classpath, "testing.selfcheck.BootstrapLearningSelfCheck",
                     "--fixtures", fixtures], root / "fixtures.log", root, "FIXTURES")
            models(fixtures)
            settings = Settings(stopping_schedule=schedule,
                                development=True, device="cpu", rounds=1, train_games=2, validation_games=2,
                                candidates=2, auxiliary_candidates=2, iterations=2, value_samples=2,
                                evaluation_iterations=2, rotations=2, workers=2, threads=1,
                                batch_size=8, value_batch_size=8, warmup_steps=0, epochs=1)
            run = root / "run"
            plan = initialize(run, settings, os.environ["JAVA_HOME"], classpath, fixtures / "policy.pt",
                              fixtures / "anchor.bin", fixtures / "value.bin", fixtures / "policy-java",
                              root / "seeds.sqlite3", 80000)
            execute(run)
            games = read_collection(run, plan, settings, 1)
            weighted = [(game, index) for game in games
                        for index, line in enumerate((game.path / "positions.jsonl").read_text(
                            encoding="utf-8").splitlines())
                        if any(sample["termination"] == "CONTINUATION" and sample["stopping_weight"] > 0
                               for sample in json.loads(line)["samples"])]
            self.assertTrue(weighted, "Real collection did not exercise an annual stopping expectation")
            final, _ = snapshot_path(run, 1)
            protocol = receipt(run / "protocol.json")["sha256"]
            with self.assertRaisesRegex(ValueError, "contract"):
                load_value(final / "value.pt", protocol, {"rule": "FIXED_YEAR", "last_year": 1902})
            restored, _, _ = import_value(final / "value-java/model.bin")
            trained, _, _ = load_value(final / "value.pt", protocol, settings.game_ender)
            self.assertTrue(all(torch.equal(a, b) for a, b in zip(restored.parameters(), trained.parameters())))
            if controlled:
                process([sys.executable, run / "runtime/training", "compare", "--run", run],
                        root / "comparison.log", root, "FROZEN COMPARISON")
                evaluation = read_json(run / "comparison.json")
                self.assertEqual(read_json(run / "status.json")["state"], "COMPARED")
            else:
                evaluation = evaluate(run)
            match = run / evaluation["match"]
            manifest = read_json(match / "manifest.json")
            match_plan = read_json(match / "plan.json")
            self.assertEqual(match_plan["game_ender"], settings.game_ender)
            self.assertEqual(manifest["schema"], "jreferee-policy-match-v2")
            self.assertEqual(manifest["comparison"], "LEARNER_SNAPSHOTS" if controlled else "POLICY_VALUE")
            if controlled:
                initial, _ = snapshot_path(run, 0)
                for role, policy_path, value_path in (
                    ("reference", initial / "policy-java/model.bin", initial / "value-java/model.bin"),
                    ("candidate", final / "policy-java/model.bin", final / "value-java/model.bin"),
                    ("opponent", run / "assets/incumbent/policy-java/model.bin", run / "assets/incumbent/value.bin"),
                ):
                    seat = match_plan[role + "_seat"]
                    self.assertEqual(seat["movement_models"]["gru"], receipt(policy_path)["sha256"])
                    self.assertEqual(seat["value_model"]["model_sha256"], receipt(value_path)["sha256"])
                self.assertEqual(match_plan["reference_seat"]["evaluator"], match_plan["candidate_seat"]["evaluator"])
                self.assertGreater(int(match_plan["first_pair_seed"]), int(plan["seeds"]["last"]))
            for counts in manifest["endings"].values():
                self.assertEqual(counts["cutoff_games"], 0)
                self.assertEqual(counts["games"], counts["solo_games"] + counts["stochastic_games"])
            rows = [json.loads(line) for line in (match / "games.jsonl").read_text(encoding="utf-8").splitlines()]
            self.assertTrue(any(row["termination"] == "RULE_LIMIT" for row in rows))
            for row in rows:
                seed = int(row["game_seed"])
                stop = next(year for year in range(1901, 2001)
                            if stopping_draw(seed, year) < stopping_weight(year, settings.game_ender))
                if row["termination"] == "RULE_LIMIT":
                    self.assertEqual((row["final_year"], row["final_phase"]), (stop, "SPRING_MOVEMENT"))
                else:
                    self.assertLess(row["final_year"], stop)
                if controlled:
                    archive = read_json(match / row["directory"] / "run.json")
                    for power, seat in archive["seats"].items():
                        expected = (row["side"].lower() if power == row["power"] else "opponent") + "_seat"
                        self.assertEqual(seat, match_plan[expected])
            self.assertEqual(evaluate(run, controlled=controlled), evaluation)
            if controlled:
                with closing(sqlite3.connect(root / "seeds.sqlite3")) as connection:
                    self.assertEqual(connection.execute("SELECT COUNT(*) FROM reservations").fetchone()[0], 2)
                self.native_viewer(run, plan, match, settings)
            victim, index = weighted[0]
            bad = root / "bad-targets"
            shutil.copytree(victim.path, bad)
            lines = (bad / "positions.jsonl").read_text(encoding="utf-8").splitlines()
            row = json.loads(lines[index])
            sample = next(sample for sample in row["samples"]
                          if sample["termination"] == "CONTINUATION" and sample["stopping_weight"] > 0)
            sample["stopping_weight"] = 0.0
            lines[index] = json.dumps(row)
            (bad / "positions.jsonl").write_text("\n".join(lines) + "\n", encoding="utf-8")
            altered = read_json(bad / "manifest.json")
            altered["files"]["positions.jsonl"] = receipt(bad / "positions.jsonl")
            write_json(bad / "manifest.json", altered, replace=True)
            with self.assertRaisesRegex(ValueError, "ending weights"):
                GameTargets(bad)

    def native_viewer(self, run, plan, match, settings):
        assets = Path(__file__).resolve().parents[2] / "src/resources/ui"
        log_path = run.parent / "viewer.log"
        with log_path.open("wb") as log:
            child = subprocess.Popen(
                [*java_command(run, plan), "_app.ArchiveReplayApp", str(match), "0", str(assets)],
                cwd=run, stdout=log, stderr=subprocess.STDOUT)
            try:
                deadline = time.monotonic() + 60
                address = None
                while time.monotonic() < deadline and child.poll() is None:
                    output = log_path.read_text(encoding="utf-8")
                    found = re.search(r"Read-only replay: (http://127\.0\.0\.1:\d+/)", output)
                    if found:
                        address = found.group(1)
                        break
                    time.sleep(0.1)
                self.assertIsNotNone(address, log_path.read_text(encoding="utf-8"))
                with urlopen(address + "api/catalog", timeout=60) as response:
                    catalog = json.load(response)
                self.assertEqual(catalog["overview"]["gameEnder"], settings.game_ender)
                self.assertEqual(len(catalog["entries"]), settings.rotations * 7)
                with urlopen(address + "api/replay?id=0", timeout=60) as response:
                    games = json.load(response)["games"]
                self.assertEqual([game["label"] for game in games], ["INITIAL", "TRAINED"])
                for game in games:
                    self.assertEqual(game["gameEnder"], settings.game_ender)
                    self.assertTrue(game["frames"][-1]["final"])
                    self.assertEqual(game["frames"][-1]["orders"], [])
            finally:
                if child.poll() is None:
                    child.terminate()
                    try:
                        child.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        child.kill()
                        child.wait()

    def test_two_rounds_resume_independent_validation_joint_match_and_tampering(self):
        with tempfile.TemporaryDirectory(prefix="jreferee-learning-test-") as temporary:
            root = Path(temporary)
            fixtures = root / "fixtures"
            java, _ = jdk(os.environ["JAVA_HOME"])
            classpath = os.environ["JREFEREE_TEST_CLASSPATH"]
            process([java, "-Xmx1g", "-cp", classpath, "testing.selfcheck.BootstrapLearningSelfCheck",
                     "--fixtures", fixtures], root / "fixtures.log", root, "FIXTURES")
            policy, value = models(fixtures)
            settings = Settings(development=True, device="cpu", rounds=2, train_games=2, validation_games=2,
                                last_year=1902, candidates=2, auxiliary_candidates=2, iterations=2,
                                value_samples=2, evaluation_iterations=2, rotations=2, workers=2,
                                threads=1, batch_size=8, value_batch_size=8, warmup_steps=0,
                                buffer_positions=100, epochs=10)
            run = root / "run"
            plan = initialize(run, settings, os.environ["JAVA_HOME"], classpath, fixtures / "policy.pt",
                              fixtures / "anchor.bin", fixtures / "value.bin", fixtures / "policy-java",
                              root / "seeds.sqlite3", 70000)
            initial, meta = snapshot_path(run, 0)
            self.assertEqual(meta["inference_identities"], identities(policy, value, settings.game_ender))
            restored, _, _ = load_value(initial / "value.pt", receipt(run / "protocol.json")["sha256"],
                                        settings.game_ender)
            self.assertTrue(all(torch.equal(a, b) for a, b in zip(value.parameters(), restored.parameters())))
            execute(run, "collect")
            collection = receipt(run / "rounds/0001/collection.json")
            execute(run, "collect")
            self.assertEqual(receipt(run / "rounds/0001/collection.json"), collection)
            execute(run, "run")
            first, first_meta = snapshot_path(run, 1)
            final, final_meta = snapshot_path(run, 2)
            reports = [read_json(path / "training.json") for path in (first, final)]
            for report in reports:
                self.assertTrue(all(report["parameters_changed"].values()))
                self.assertEqual(report["checkpoint_selection"], "LAST_SCHEDULED_UPDATE")
                self.assertEqual(set(report["train_generation_ratio"].values()), {6.0})
                self.assertEqual(report["validation"]["policy_cross_entropy"]["games"], 2)
                self.assertEqual(report["validation"]["value_mse"]["games"], 2)
            self.assertTrue(reports[1]["optimizer_resumed"])
            for name in ("policy", "value"):
                self.assertGreater(reports[1]["optimizer_steps"][name], reports[0]["optimizer_steps"][name])
                self.assertEqual(reports[1]["before"][name], reports[0]["after"][name])
            games = read_collection(run, plan, settings, 2)
            self.assertTrue(all(game.request["policy"]["sha256"] == receipt(first / "policy-java/model.bin")["sha256"]
                                and game.request["value"]["sha256"] == receipt(first / "value-java/model.bin")["sha256"]
                                for game in games))
            replay = ReplayData(games, 2, settings, receipt(fixtures / "anchor.bin")["sha256"])
            self.assertTrue({game.seed for game in replay.games["TRAIN"]}.isdisjoint(
                game.seed for game in replay.games["VALIDATION"]))
            with self.assertRaisesRegex(ValueError, "Duplicate"):
                ReplayData(games + games[:1], 2, settings, replay.anchor_sha256)
            before = [receipt(path / "snapshot.json") for path in (first, final)]
            execute(run)
            self.assertEqual([receipt(path / "snapshot.json") for path in (first, final)], before)
            process([sys.executable, run / "runtime/training", "status", "--run", run],
                    root / "frozen-status.log", root, "FROZEN CLI")
            self.assertEqual(read_json(root / "frozen-status.log")["state"], "READY_FOR_EVALUATION")
            with closing(sqlite3.connect(root / "seeds.sqlite3")) as connection:
                self.assertEqual(connection.execute("SELECT COUNT(*) FROM reservations").fetchone()[0], 1)
            native = process

            def fail_pair(command, log, cwd, label, stop=None):
                if "--pair" in command and command[command.index("--pair") + 1] == 2:
                    archive = Path(command[-1]) / "archives/pair-00002-reference"
                    archive.mkdir()
                    (archive / "partial").write_bytes(b"interrupted game")
                    raise RuntimeError("injected pair failure")
                return native(command, log, cwd, label, stop)

            with patch("training.evaluation.process", side_effect=fail_pair):
                with self.assertRaisesRegex(RuntimeError, "injected pair failure"):
                    evaluate(run)

            def fail_finish(command, log, cwd, label, stop=None):
                if "--finish" in command:
                    match = Path(command[-1])
                    (match / "games.jsonl").write_bytes(b"interrupted journal")
                    (match / "manifest.pending").write_bytes(b"incomplete")
                    raise RuntimeError("injected finish failure")
                return native(command, log, cwd, label, stop)

            with patch("training.evaluation.process", side_effect=fail_finish):
                with self.assertRaisesRegex(RuntimeError, "injected finish failure"):
                    evaluate(run)
            result = evaluate(run)
            self.assertEqual(result["state"], "COMPLETED")
            self.assertEqual(result["games"], 28)
            self.assertEqual(result["evidence"], "DEVELOPMENT_ONLY")
            self.assertEqual(evaluate(run), result)
            self.assertTrue(list((run / result["match"] / "abandoned").glob("pair-00002-*")))
            self.assertTrue(list((run / result["match"] / "abandoned").glob("finish-*")))
            self.assertEqual(receipt(fixtures / "policy.pt"), receipt(run / "assets/incumbent/policy.pt"))
            self.assertEqual(receipt(fixtures / "value.bin"), receipt(run / "assets/incumbent/value.bin"))
            following = root / "following"
            write_json(root / "next-config.json", asdict(replace(settings, rounds=1, epochs=1)))
            process([sys.executable, run / "runtime/training", "continue", "--from-run", run,
                     "--output", following, "--config", root / "next-config.json"],
                    root / "continue.log", root, "FROZEN CONTINUATION")
            next_plan = read_json(following / "protocol.json")
            self.assertEqual(read_json(following / "build/build.json")["mode"], "INHERITED_FROZEN_CLASSES")
            self.assertEqual(len(next_plan["classpath"]), len(plan["classpath"]))
            next_initial, next_meta = snapshot_path(following, 0)
            self.assertEqual(next_meta["inference_identities"], final_meta["inference_identities"])
            self.assertEqual(receipt(following / "assets/incumbent/policy.pt"),
                             receipt(run / "assets/incumbent/policy.pt"))
            self.assertGreater(int(next_plan["seeds"]["first"]), int(plan["seeds"]["last"]))
            execute(following)
            next_final, _ = snapshot_path(following, 1)
            next_report = read_json(next_final / "training.json")
            self.assertTrue(next_report["optimizer_resumed"])
            for name in ("policy", "value"):
                self.assertGreater(next_report["optimizer_steps"][name], reports[1]["optimizer_steps"][name])
            victim = games[0]
            bad = root / "bad-targets"
            shutil.copytree(victim.path, bad)
            lines = (bad / "positions.jsonl").read_text(encoding="utf-8").splitlines()
            row = json.loads(lines[0])
            row["value_target"] = [1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]
            lines[0] = json.dumps(row)
            (bad / "positions.jsonl").write_text("\n".join(lines) + "\n", encoding="utf-8")
            manifest = read_json(bad / "manifest.json")
            manifest["files"]["positions.jsonl"] = receipt(bad / "positions.jsonl")
            write_json(bad / "manifest.json", manifest, replace=True)
            with self.assertRaisesRegex(ValueError, "fresh samples"):
                GameTargets(bad)
            request = read_json(bad / "request.json")
            request["profile"] = "UNKNOWN"
            write_json(bad / "request.json", request, replace=True)
            manifest["files"]["request.json"] = receipt(bad / "request.json")
            write_json(bad / "manifest.json", manifest, replace=True)
            with self.assertRaisesRegex(ValueError, "Unknown training lambda"):
                GameTargets(bad)
            (run / "assets/anchor.bin").write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "Frozen input changed"):
                load(run)


if __name__ == "__main__":
    unittest.main()