from contextlib import closing
import copy
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch
from urllib.request import urlopen

from neural.self_play_cache import SEED_POWERS
from training.ablation import ARMS, MATCHES, ablate, summarize
from training.artifacts import read_json, receipt, write_json
from training.experiment import execute, initialize, java_command
from training.runtime import jdk, parallel, process
from training.settings import Settings
from training.tests.fixtures import models


def native_reports(rotations):
    reports = {}
    for name, arms in MATCHES.items():
        rows = []
        for rotation, values in enumerate(rotations):
            for power in SEED_POWERS:
                index = len(rows)
                rows.append({"pair": index, "rotation": rotation, "power": power,
                             "game_seed": str(100 + index),
                             "reference_sos": values[list(ARMS).index(arms[0])],
                             "candidate_sos": values[list(ARMS).index(arms[1])]})
        reports[name] = {
            "complete": True, "evaluation_only": True, "comparison": "LEARNER_SNAPSHOTS",
            "rotations": len(rotations), "games": len(rows) * 2, "comparisons": rows,
            "score_semantics": "FINAL_SOS_UNDER_DIPLODOCUS_V1",
            "endings": {side: {"games": len(rows), "solo_games": 0, "stochastic_games": len(rows)}
                        for side in ("REFERENCE", "CANDIDATE")},
        }
    return reports


class AblationTest(unittest.TestCase):
    def test_factorial_contrasts_preserve_matched_rotation_covariance(self):
        result = summarize(native_reports([(0.2, 0.4, 0.3, 0.7), (0.2, 0.3, 0.4, 0.4)]), 2, 100)
        expected = {"joint": (0.35, 0.15), "policy_only": (0.15, 0.05),
                    "value_only": (0.15, 0.05), "policy_main_effect": (0.175, 0.125),
                    "value_main_effect": (0.175, 0.025), "interaction": (0.05, 0.15)}
        for name, (mean, error) in expected.items():
            self.assertAlmostEqual(result["effects"][name]["mean_delta"], mean)
            self.assertAlmostEqual(result["effects"][name]["standard_error"], error)
        self.assertAlmostEqual(result["arms"]["JOINT"]["mean_sos"], 0.55)
        for name, summary in result["effects"].items():
            for field in ("mean_delta", "standard_error"):
                self.assertAlmostEqual(result["by_power"]["FRANCE"]["effects"][name][field], summary[field])
        self.assertEqual(result["contrast_weights"]["interaction"],
                         {"INITIAL": 1, "POLICY_ONLY": -1, "VALUE_ONLY": -1, "JOINT": 1})

    def test_interaction_can_span_two_score_points(self):
        result = summarize(native_reports([(1, 0, 0, 1), (1, 0, 0, 1)]), 2, 100)
        self.assertEqual(result["effects"]["interaction"]["rotation_t_interval_95"], [2.0, 2.0])
        self.assertEqual(result["effects"]["joint"]["standard_error"], 0)

    def test_unmatched_missing_nonfinite_and_mixed_scoring_fail(self):
        original = native_reports([(0.2, 0.3, 0.4, 0.5)] * 2)
        for key, value in (("game_seed", "999"), ("power", "TURKEY"), ("pair", 1),
                           ("reference_sos", float("nan")), ("candidate_sos", 1.1)):
            reports = copy.deepcopy(original)
            reports["trained-value"]["comparisons"][0][key] = value
            with self.assertRaises(ValueError):
                summarize(reports, 2, 100)
        reports = copy.deepcopy(original)
        reports["trained-value"]["score_semantics"] = "DIFFERENT"
        with self.assertRaisesRegex(ValueError, "contracts"):
            summarize(reports, 2, 100)
        with self.assertRaisesRegex(ValueError, "Missing"):
            summarize({"initial-value": original["initial-value"]}, 2, 100)

    def test_worker_and_directory_guards_precede_initialization(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for workers in (0, 9):
                with self.assertRaises(ValueError):
                    ablate(root / "source", root / "output", workers=workers)
            self.assertFalse((root / "output").exists())
            with self.assertRaisesRegex(ValueError, "separate"):
                ablate(root, root / "nested")


@unittest.skipUnless(os.environ.get("JAVA_HOME") and os.environ.get("JREFEREE_TEST_CLASSPATH"),
                     "Set JAVA_HOME and JREFEREE_TEST_CLASSPATH for the real-engine integration")
class AblationIntegrationTest(unittest.TestCase):
    def test_eight_workers_all_arms_recovery_frozen_readback_and_viewers(self):
        with tempfile.TemporaryDirectory(prefix="jreferee-ablation-test-") as temporary:
            root = Path(temporary)
            fixtures = root / "fixtures"
            java, _ = jdk(os.environ["JAVA_HOME"])
            classpath = os.environ["JREFEREE_TEST_CLASSPATH"]
            process([java, "-Xmx1g", "-cp", classpath, "testing.selfcheck.BootstrapLearningSelfCheck",
                     "--fixtures", fixtures], root / "fixtures.log", root, "FIXTURES")
            models(fixtures)
            settings = Settings(
                stopping_schedule=((1903, 1.0),), development=True, device="cpu", rounds=1,
                train_games=2, validation_games=2, candidates=2, auxiliary_candidates=2,
                iterations=2, value_samples=2, evaluation_iterations=2, rotations=2, workers=2,
                threads=1, batch_size=8, value_batch_size=8, warmup_steps=0)
            source, output = root / "source", root / "ablation"
            initialize(source, settings, os.environ["JAVA_HOME"], classpath, fixtures / "policy.pt",
                       fixtures / "anchor.bin", fixtures / "value.bin", fixtures / "policy-java",
                       root / "seeds.sqlite3", 92000)
            execute(source)
            source_files = {path.relative_to(source): receipt(path) for path in source.rglob("*") if path.is_file()}
            workers_seen = []

            def recording_parallel(jobs, workers, operation, **options):
                workers_seen.append(workers)
                return parallel(jobs, workers, operation, **options)

            def fail_pair(command, log, cwd, label, stop=None):
                if "--pair-comparison" in command and command[command.index("--pair-comparison") + 1] == 2:
                    archive = Path(command[-3]) / "archives/pair-00002-reference"
                    archive.mkdir()
                    (archive / "partial").write_bytes(b"interrupted")
                    raise RuntimeError("injected ablation pair failure")
                return process(command, log, cwd, label, stop)

            with patch("training.ablation.parallel", side_effect=recording_parallel):
                with patch("training.ablation.process", side_effect=fail_pair):
                    with self.assertRaisesRegex(RuntimeError, "injected ablation pair"):
                        ablate(source, output, rotations=2)
                self.assertEqual(read_json(output / "protocol.json")["workers"], 8)

                def fail_finish(command, log, cwd, label, stop=None):
                    if "--finish" in command:
                        match = Path(command[-1])
                        (match / "games.jsonl").write_bytes(b"interrupted")
                        (match / "manifest.pending").write_bytes(b"incomplete")
                        raise RuntimeError("injected ablation finish failure")
                    return process(command, log, cwd, label, stop)

                with patch("training.ablation.process", side_effect=fail_finish):
                    with self.assertRaisesRegex(RuntimeError, "injected ablation finish"):
                        ablate(source, output, rotations=2)
                result = ablate(source, output, rotations=2)
            self.assertEqual(workers_seen, [8, 8, 8])
            self.assertEqual(result["games"], 56)
            self.assertEqual(result["matched_seeds"], 14)
            self.assertEqual(result["evidence"], "DEVELOPMENT_ONLY")
            self.assertEqual(set(result["arms"]), set(ARMS))
            self.assertTrue(list(output.glob("matches/*/attempt-*/*/abandoned/pair-00002-*")))
            self.assertTrue(list(output.glob("matches/*/attempt-*/*/abandoned/finish-*")))
            plan = read_json(output / "protocol.json")
            source_plan = read_json(source / "protocol.json")
            self.assertGreater(int(plan["seeds"]["first"]), int(source_plan["seeds"]["last"]))
            self.assertEqual([pin["sha256"] for pin in plan["classpath"]],
                             [pin["sha256"] for pin in source_plan["classpath"]])
            for name, match_info in result["matches"].items():
                match = output / match_info["directory"]
                native = read_json(match / "plan.json")
                for side, arm in zip(("REFERENCE", "CANDIDATE"), MATCHES[name]):
                    policy, value = ARMS[arm]
                    seat = native[side.lower() + "_seat"]
                    self.assertEqual(seat["movement_models"]["gru"],
                                     receipt(output / f"assets/{policy}/policy.bin")["sha256"])
                    self.assertEqual(seat["value_model"]["model_sha256"],
                                     receipt(output / f"assets/{value}/value.bin")["sha256"])
                rows = [json.loads(line) for line in (match / "games.jsonl").read_text().splitlines()]
                self.assertEqual(len(rows), 28)
                for row in rows:
                    archive = read_json(match / row["directory"] / "run.json")
                    for power, seat in archive["seats"].items():
                        expected = row["side"].lower() if power == row["power"] else "opponent"
                        self.assertEqual(seat, native[expected + "_seat"])
                    self.assertEqual(row["game_seed"], str(int(plan["seeds"]["first"]) + row["pair"]))
                self.viewer(output, plan, match, native, root / f"viewer-{name}.log")
            original_result = receipt(output / "result.json")
            process([sys.executable, "-B", output / "runtime/training", "ablate", "--from-run", source,
                     "--output", output, "--rotations", "2"],
                    root / "frozen-readback.log", root, "FROZEN ABLATION")
            self.assertEqual(receipt(output / "result.json"), original_result)
            with closing(sqlite3.connect(root / "seeds.sqlite3")) as connection:
                self.assertEqual(connection.execute("SELECT COUNT(*) FROM reservations").fetchone()[0], 2)
            self.assertEqual(source_files,
                             {path.relative_to(source): receipt(path) for path in source.rglob("*") if path.is_file()})
            with self.assertRaisesRegex(ValueError, "arguments"):
                ablate(source, output, workers=4, rotations=2)
            changed = copy.deepcopy(result)
            changed["effects"]["interaction"]["mean_delta"] += 0.1
            write_json(output / "result.json", changed, replace=True)
            with self.assertRaisesRegex(ValueError, "statistics"):
                ablate(source, output, rotations=2)
            (output / "assets/trained/value.bin").write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "input changed"):
                ablate(source, output, rotations=2)

    def viewer(self, output, plan, match, native, log_path):
        assets = Path(__file__).resolve().parents[2] / "src/resources/ui"
        with log_path.open("wb") as log:
            child = subprocess.Popen(
                [*java_command(output, plan), "_app.ArchiveReplayApp", str(match), "0", str(assets)],
                cwd=output, stdout=log, stderr=subprocess.STDOUT)
            try:
                deadline, address = time.monotonic() + 60, None
                while time.monotonic() < deadline and child.poll() is None:
                    found = re.search(r"Read-only replay: (http://127\.0\.0\.1:\d+/)",
                                      log_path.read_text(encoding="utf-8"))
                    if found:
                        address = found.group(1)
                        break
                    time.sleep(0.1)
                self.assertIsNotNone(address, log_path.read_text(encoding="utf-8"))
                with urlopen(address + "api/catalog", timeout=60) as response:
                    catalog = json.load(response)
                self.assertEqual(catalog["title"], match.name)
                self.assertEqual(catalog["overview"]["referenceSettings"], native["reference_seat"])
                self.assertEqual(catalog["overview"]["candidateSettings"], native["candidate_seat"])
                with urlopen(address + "api/replay?id=0", timeout=60) as response:
                    games = json.load(response)["games"]
                self.assertEqual([game["label"] for game in games], ["INITIAL", "TRAINED"])
                self.assertTrue(all(game["frames"][-1]["orders"] == [] for game in games))
            finally:
                if child.poll() is None:
                    child.terminate()
                    try:
                        child.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        child.kill()
                        child.wait()


if __name__ == "__main__":
    unittest.main()