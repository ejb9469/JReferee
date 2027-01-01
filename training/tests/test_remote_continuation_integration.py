"""Optional real-engine historical continuation over two mutual-TLS workers."""

import importlib.util
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time
import unittest

from training.artifacts import freeze, read_json, receipt, write_json
from training.experiment import continue_learning, execute, initialize, java_command, snapshot_path
from training.runtime import jdk, process
from training.settings import Settings
from training.tests.fixtures import models
from training.tests.test_remote_continuation import ROOT, driver


def pinned_helper(root, role):
    name, pin = driver.HELPERS[role]
    path = root / Path(name).name
    text = (ROOT / "training" / path.name).read_text(encoding="utf-8")
    # Production campaign helpers were frozen from a Windows checkout.
    path.write_bytes(text.replace("\n", "\r\n").encode("utf-8"))
    if receipt(path) != pin:
        raise AssertionError("Integration helper differs from the supported frozen version")
    spec = importlib.util.spec_from_file_location("integration_" + role, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def reference_fixture(root, run, plan, settings):
    """Build a development-only reference from real, parity-verified test models."""
    package = root / "reference"
    package.mkdir()
    final, metadata = snapshot_path(run, settings.rounds)
    origins = {
        "anchor.bin": run / "assets/anchor.bin",
        "opponents/policy.bin": run / "assets/incumbent/policy-java/model.bin",
        "opponents/value.bin": run / "assets/incumbent/value.bin",
        "evidence/snapshot.json": final / "snapshot.json",
        "candidate/policy-java/model.bin": final / "policy-java/model.bin",
        "candidate/value-java/model.bin": final / "value-java/model.bin",
    }
    origins.update({pin["file"]: run / pin["file"] for pin in plan["classpath"]})
    files = {}
    for name, source in origins.items():
        target = package / name
        target.parent.mkdir(parents=True, exist_ok=True)
        files[name] = freeze(source, target)
    reference = pinned_helper(root, "reference")
    preflight = root / "reference-plan"
    process([*java_command(run, plan), "_app.LearningMatchApp", "--prepare-comparison",
             *reference.arguments(run, settings, final, package, plan["evaluation"]["first_seed"], preflight)],
            root / "reference-plan.log", root, "REFERENCE FIXTURE")
    native = read_json(preflight / "plan.json")
    opponents = {
        "anchor": "anchor.bin", "policy": "opponents/policy.bin", "value": "opponents/value.bin",
        "seat": native["opponent_seat"],
    }
    write_json(package / "package.json", {
        "schema": "jreferee-staged-candidate-v1", "complete": True, "state": "STAGED",
        "java_parity_verified": True, "synthetic_integration_only": True, "files": files,
        "reviewed": {"protocol_sha256": receipt(run / "protocol.json")["sha256"]},
        "inference_identities": metadata["inference_identities"],
        "deployment": {
            **{name: native[name] for name in reference.RULES},
            "java": {"file": plan["java"], **plan["java_receipt"]},
            "classpath": [pin["file"] for pin in plan["classpath"]],
            "candidate": {"seat": native["reference_seat"]},
            "opponents": opponents, "rollback": opponents,
        },
    })
    write_json(package / "complete.json", {"file": "package.json", "receipt": receipt(package / "package.json")})
    return package, reference


def tls_environment(root):
    java_home = Path(os.environ["JAVA_HOME"])
    keytool = java_home / "bin" / ("keytool.exe" if os.name == "nt" else "keytool")
    env = dict(os.environ)
    env["JREFEREE_TLS_KEYSTORE_PASSWORD"] = secrets.token_hex(16)
    env["JREFEREE_TLS_TRUSTSTORE_PASSWORD"] = env["JREFEREE_TLS_KEYSTORE_PASSWORD"]
    env["JREFEREE_TLS_KEYSTORE"] = str(root / "identity.p12")
    env["JREFEREE_TLS_TRUSTSTORE"] = str(root / "peers.p12")
    commands = [
        ["-genkeypair", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048",
         "-validity", "1", "-dname", "CN=integration", "-ext", "SAN=ip:127.0.0.1",
         "-ext", "EKU=serverAuth,clientAuth", "-keystore", env["JREFEREE_TLS_KEYSTORE"],
         "-storetype", "PKCS12", "-storepass:env", "JREFEREE_TLS_KEYSTORE_PASSWORD"],
        ["-exportcert", "-alias", "test", "-keystore", env["JREFEREE_TLS_KEYSTORE"],
         "-storepass:env", "JREFEREE_TLS_KEYSTORE_PASSWORD", "-file", str(root / "public.cer")],
        ["-importcert", "-noprompt", "-alias", "test", "-file", str(root / "public.cer"),
         "-keystore", env["JREFEREE_TLS_TRUSTSTORE"], "-storetype", "PKCS12",
         "-storepass:env", "JREFEREE_TLS_TRUSTSTORE_PASSWORD"],
    ]
    for command in commands:
        result = subprocess.run([str(keytool), *command], env=env, capture_output=True, text=True)
        if result.returncode:
            raise AssertionError(result.stdout + result.stderr)
    return env


@unittest.skipUnless(os.environ.get("JAVA_HOME") and os.environ.get("JREFEREE_TEST_CLASSPATH"),
                     "Set JAVA_HOME and JREFEREE_TEST_CLASSPATH for real TLS/engine integration")
class RemoteContinuationIntegrationTest(unittest.TestCase):
    def test_shared_history_comparison_feedback_and_idempotent_resume(self):
        with tempfile.TemporaryDirectory(prefix="remote-continuation-") as folder:
            root = Path(folder)
            fixtures, base, source = root / "fixtures", root / "base", root / "source"
            java, _ = jdk(os.environ["JAVA_HOME"])
            classpath = os.environ["JREFEREE_TEST_CLASSPATH"]
            process([java, "-cp", classpath, "testing.selfcheck.BootstrapLearningSelfCheck",
                     "--fixtures", fixtures], root / "fixtures.log", root, "FIXTURES")
            models(fixtures)
            settings = Settings(
                development=True, device="cpu", rounds=2, train_games=2, validation_games=2,
                stopping_schedule=((1902, 1.0),), candidates=2, auxiliary_candidates=2, iterations=2, value_samples=2,
                evaluation_iterations=2, rotations=2, workers=2, threads=1, batch_size=8,
                value_batch_size=8, warmup_steps=0, epochs=1, buffer_positions=200)
            plan = initialize(base, settings, os.environ["JAVA_HOME"], classpath, fixtures / "policy.pt",
                              fixtures / "anchor.bin", fixtures / "value.bin", fixtures / "policy-java",
                              root / "seeds.sqlite3", 310000)
            execute(base)
            package, reference = reference_fixture(root, base, plan, settings)
            continue_learning(base, source)
            reference.prepare(source, package, receipt(package / "package.json")["sha256"])
            history = pinned_helper(root, "history")
            history.prepare(source, base, count=1)
            history.run_learning(source)
            source_pins = {p.relative_to(source): receipt(p) for p in source.rglob("*") if p.is_file()}
            script = ROOT / "helper-scripts/learning_campaign.py"

            def launch(stage, run, suffix, *extra, launcher=script, env=None, interrupt_comparison=False):
                command = [sys.executable, "-B", launcher, stage, "--repo-root", ROOT,
                           "--from-run", source, "--run", run, *extra]
                if interrupt_comparison:
                    injected = """
from contextlib import contextmanager
import importlib.util
from pathlib import Path
import sys
from unittest.mock import patch
spec = importlib.util.spec_from_file_location("driver", sys.argv[1])
driver = importlib.util.module_from_spec(spec)
spec.loader.exec_module(driver)
collection = driver.remote_collection
@contextmanager
def interrupted(api, history, run, configuration):
    reference_runner = history.reference_runner
    def reference(*args):
        module, path, saved = reference_runner(*args)
        process = module.process
        def fail_finish(command, *args, **kwargs):
            if "--finish" in command:
                raise RuntimeError("injected comparison finish interruption")
            return process(command, *args, **kwargs)
        module.process = fail_finish
        return module, path, saved
    with collection(api, history, run, configuration), patch.object(history, "reference_runner", reference):
        yield
driver.remote_collection = interrupted
driver.execute("run", Path(sys.argv[2]), Path(sys.argv[3]), Path(sys.argv[4]))
"""
                    command = [sys.executable, "-B", "-c", injected, launcher, ROOT, source, run]
                log = root / f"{run.name}-{stage}-{suffix}.log"
                with log.open("xb") as output:
                    result = subprocess.run([str(arg) for arg in command], env=env, stdout=output,
                                            stderr=subprocess.STDOUT, timeout=300)
                output = log.read_text(encoding="utf-8")
                if interrupt_comparison:
                    self.assertNotEqual(result.returncode, 0, output)
                    self.assertIn("injected comparison finish interruption", output)
                else:
                    self.assertEqual(result.returncode, 0, output)

            local, distributed = root / "local", root / "remote"
            launch("prepare", local, "first")
            launch("run", local, "first")
            with socket.socket() as a, socket.socket() as b:
                a.bind(("127.0.0.1", 0))
                b.bind(("127.0.0.1", 0))
                ports = (a.getsockname()[1], b.getsockname()[1])
            config = root / "workers.json"
            write_json(config, {
                "schema": "jreferee-remote-workers-v1", "job_timeout_seconds": 120,
                "workers": [{"id": f"worker-{i}", "ip": "127.0.0.1", "port": port,
                             "slots": 1, "heap_mib": 512} for i, port in enumerate(ports)],
            })
            launch("prepare", distributed, "first", "--remote-config", config)
            preserved = distributed / "remote-continuation/learning_campaign.py"
            preparation = receipt(distributed / "continuation-preparation.json")
            launch("prepare", distributed, "resume", launcher=preserved)
            self.assertEqual(receipt(distributed / "continuation-preparation.json"), preparation)
            self.assertFalse((distributed / "remote-execution.json").exists())
            self.assertFalse(any((distributed / "rounds").iterdir()))
            env = tls_environment(root)
            processes, streams = [], []
            try:
                for i in range(2):
                    stream = (root / f"worker-{i}.log").open("xb")
                    streams.append(stream)
                    processes.append(subprocess.Popen(
                        [sys.executable, "-B", str(distributed / "runtime/training/remote.py"), "worker",
                         "--config", str(config), "--run", str(distributed), "--worker-id", f"worker-{i}",
                         "--java-home", os.environ["JAVA_HOME"]], env=env, stdout=stream,
                        stderr=subprocess.STDOUT))
                deadline = time.monotonic() + 30
                while time.monotonic() < deadline:
                    self.assertTrue(all(p.poll() is None for p in processes), "Worker exited before readiness")
                    logs = list((distributed / "remote-workers").glob("*/*.log"))
                    if len(logs) == 2 and all("listening on" in p.read_text(encoding="utf-8") for p in logs):
                        break
                    time.sleep(0.1)
                else:
                    self.fail("TLS workers did not become ready")
                launch("run", distributed, "interrupted", launcher=preserved, env=env, interrupt_comparison=True)
            finally:
                for child in processes:
                    if child.poll() is None:
                        child.terminate()
                    child.wait(timeout=30)
                for stream in streams:
                    stream.close()
            self.assertFalse((distributed / "continuation-feedback.json").exists())
            final_pin = receipt(snapshot_path(distributed, settings.rounds)[0] / "snapshot.json")
            ledger_pin = receipt(root / "seeds.sqlite3")
            launch("run", distributed, "finish-without-workers", launcher=preserved)
            self.assertEqual(receipt(snapshot_path(distributed, settings.rounds)[0] / "snapshot.json"), final_pin)
            feedback_pin = receipt(distributed / "continuation-feedback.json")
            launch("run", distributed, "resume-without-workers", launcher=preserved)
            self.assertEqual(receipt(distributed / "continuation-feedback.json"), feedback_pin)
            self.assertEqual(receipt(root / "seeds.sqlite3"), ledger_pin)
            local_preparation = read_json(local / "continuation-preparation.json")
            remote_preparation = read_json(distributed / "continuation-preparation.json")
            for key in ("settings", "initial_inference_identities", "optimizer_steps", "fixed_reference",
                        "historical_contract", "historical_pool_seed_sha256", "historical_schedule"):
                self.assertEqual(remote_preparation[key], local_preparation[key], key)
            self.assertTrue(remote_preparation["adam_state_exactly_carried"])
            feedback = read_json(distributed / "continuation-feedback.json")
            self.assertEqual(feedback["comparison"]["reference_role"], "PINNED_PACKAGE_CANDIDATE")
            self.assertEqual(feedback["comparison"]["state"], "COMPLETED")
            self.assertEqual(feedback["status"]["completed_rounds"], 2)
            self.assertFalse(feedback["promotion_performed"])
            self.assertEqual(len(feedback["rounds"]), 2)
            for row in feedback["rounds"]:
                self.assertTrue(row["optimizer_resumed"])
                self.assertEqual(row["historical_replay"]["historical_games"], 2)
                for role in ("policy", "value"):
                    self.assertEqual(
                        row["consumed_training_examples"][role],
                        row["historical_replay"]["recent_training_examples"][role]
                        + row["historical_replay"]["historical_training_examples"][role])
            terminals = list(distributed.glob("rounds/*/games/*/attempt-*/remote-complete.json"))
            self.assertEqual(len(terminals), 8)
            self.assertEqual({read_json(p)["worker"] for p in terminals}, {"worker-0", "worker-1"})
            self.assertEqual({p.relative_to(source): receipt(p) for p in source.rglob("*") if p.is_file()},
                             source_pins)


if __name__ == "__main__":
    unittest.main()
