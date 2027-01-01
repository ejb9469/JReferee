"""IP-configured remote collection with coordinator-side policy/value fitting."""

import argparse
from dataclasses import asdict, dataclass
import ipaddress
import os
from pathlib import Path
import queue
import re
import signal
import sys
import uuid

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from neural.self_play_cache import fields, integer, require
from training.artifacts import read_json, receipt, relative_file, write_json
from training.runtime import jdk, parallel, process
from training.settings import SCHEMA, TARGET


CONFIG_SCHEMA = "jreferee-remote-workers-v1"
EXECUTION_SCHEMA = "jreferee-remote-execution-v1"
RESULT_SCHEMA = "jreferee-remote-learning-result-v1"
TLS_VARIABLES = (
    "JREFEREE_TLS_KEYSTORE", "JREFEREE_TLS_KEYSTORE_PASSWORD",
    "JREFEREE_TLS_TRUSTSTORE", "JREFEREE_TLS_TRUSTSTORE_PASSWORD",
)


@dataclass(frozen=True)
class Node:
    id: str
    ip: str
    port: int
    slots: int
    heap_mib: int

    @classmethod
    def read(cls, value):
        fields(value, "id ip port slots heap_mib", "worker")
        require(type(value["id"]) is str and re.fullmatch("[a-z][a-z0-9-]{0,63}", value["id"]),
                "Worker IDs must use lowercase letters, digits and hyphens")
        require(type(value["ip"]) is str and "%" not in value["ip"], "Use an unscoped literal IP")
        address = ipaddress.ip_address(value["ip"])
        require(not address.is_unspecified and not address.is_multicast, "Use a specific unicast worker IP")
        return cls(value["id"], str(address),
                   integer(value["port"], 1, 65535, "worker port"),
                   integer(value["slots"], 1, 32, "worker slots"),
                   integer(value["heap_mib"], 64, 65536, "worker heap_mib"))


@dataclass(frozen=True)
class Configuration:
    workers: tuple[Node, ...]
    job_timeout_seconds: int

    @classmethod
    def read(cls, path):
        value = fields(read_json(path), "schema job_timeout_seconds workers", "remote configuration")
        require(value["schema"] == CONFIG_SCHEMA, "Unsupported remote configuration schema")
        require(type(value["workers"]) is list and 1 <= len(value["workers"]) <= 64,
                "Supply 1..64 remote workers")
        workers = tuple(Node.read(worker) for worker in value["workers"])
        require(len({worker.id for worker in workers}) == len(workers), "Duplicate worker ID")
        require(len({(worker.ip, worker.port) for worker in workers}) == len(workers),
                "Duplicate worker endpoint")
        require(sum(worker.slots for worker in workers) <= 256, "Remote concurrency exceeds 256 slots")
        return cls(workers, integer(value["job_timeout_seconds"], 1, 604800, "job timeout"))

    def document(self):
        return {"schema": CONFIG_SCHEMA, "job_timeout_seconds": self.job_timeout_seconds,
                "workers": [asdict(worker) for worker in self.workers]}


def tls_environment():
    for name in TLS_VARIABLES:
        require(os.environ.get(name, "").strip(), f"Set {name}")
    for name in ("JREFEREE_TLS_KEYSTORE", "JREFEREE_TLS_TRUSTSTORE"):
        require(Path(os.environ[name]).is_absolute() and Path(os.environ[name]).is_file(),
                f"{name} must identify an absolute PKCS12 file")


def frozen_plan(run):
    identity = read_json(run / "identity.json")
    plan = read_json(run / "protocol.json", identity["protocol"])
    require(identity["schema"] == plan["schema"] == SCHEMA
            and identity["run_id"] == plan["run_id"] and plan["target_contract"] == TARGET,
            "Unsupported learning campaign")
    require(plan["classpath"], "Campaign has no frozen Java runtime")
    for pin in plan["classpath"]:
        path = relative_file(run, pin["file"])
        require(path.suffix.lower() == ".jar" and receipt(path) == {
            name: pin[name] for name in ("bytes", "sha256")}, "Frozen classpath changed")
    own = [pin for pin in plan["inputs"] if pin["file"] == "runtime/training/remote.py"]
    require(len(own) == 1 and receipt(Path(__file__)) == {
        name: own[0][name] for name in ("bytes", "sha256")},
        "Initialize a new campaign with remote support and use its frozen training/remote.py")
    return plan


def bridge(run, plan, java_home=None):
    if java_home is None:
        java = plan["java"]
        require(receipt(java) == plan["java_receipt"], "Coordinator Java executable changed")
    else:
        java, _ = jdk(java_home)
    for variable in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
        require(not os.environ.get(variable, "").strip(), f"Unset {variable}; JVM options must be explicit")
    classpath = os.pathsep.join(str(relative_file(run, pin["file"])) for pin in plan["classpath"])
    return [java, "--disable-@files", "-Xmx256m", "-Dfile.encoding=UTF-8",
            "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", classpath, "_app.RemoteLearningApp"]


class RemoteCollector:
    def __init__(self, configuration):
        self.configuration = configuration
        self.parallelism = sum(worker.slots for worker in configuration.workers)
        self.slots = queue.Queue()
        for worker in configuration.workers:
            for _ in range(worker.slots):
                self.slots.put(worker)
        self.run = None

    def check(self, run, plan):
        tls_environment()
        self.run = Path(run).absolute()
        self.protocol = receipt(self.run / "protocol.json")
        self.command = bridge(self.run, plan)
        probes = relative_file(self.run, "remote-probes")
        probes.mkdir(exist_ok=True)

        def probe(node, stop):
            directory = probes / uuid.uuid4().hex
            directory.mkdir()
            challenge = {"schema": "jreferee-remote-probe-v1", "worker": node.id,
                         "protocol_sha256": self.protocol["sha256"], "nonce": directory.name,
                         "slots": node.slots, "heap_mib": node.heap_mib,
                         "job_timeout_seconds": self.configuration.job_timeout_seconds}
            request = directory / "request.json"
            write_json(request, challenge)
            process(self.command + ["probe", node.ip, node.port,
                    min(30, self.configuration.job_timeout_seconds), request, receipt(request)["sha256"]],
                    directory / "client.log", self.run, f"PROBE {node.id}", stop)
            require(read_json(directory / "verified.json") == {**challenge, "complete": True},
                    f"Worker {node.id} did not confirm the same writable shared campaign")

        parallel(self.configuration.workers, min(16, len(self.configuration.workers)),
                 probe, phase="REMOTE CHECK", unit="workers")

    def prepare(self, run, plan):
        record = {"schema": EXECUTION_SCHEMA, "protocol": receipt(Path(run) / "protocol.json"),
                  "configuration": self.configuration.document(), "fitting": "COORDINATOR",
                  "frozen_local_workers": plan["settings"]["workers"], "remote_slots": self.parallelism}
        path = Path(run) / "remote-execution.json"
        if path.exists():
            require(read_json(path) == record, "Remote execution config differs from this campaign's recorded config")
        self.check(run, plan)
        if not path.exists():
            write_json(path, record)

    def _terminal(self, work, submission, complete):
        file = work / ("remote-complete.json" if complete else "remote-failure.json")
        record = read_json(file)
        require(record["schema"] == RESULT_SCHEMA and record["complete"] is complete
                and record["cleanup_complete"] is True and record["worker"] == submission["worker"]["id"]
                and record["protocol_sha256"] == self.protocol["sha256"]
                and record["request_file"] == str(work / "request.json")
                and record["request_sha256"] == submission["request"]["sha256"],
                f"Remote completion identity differs: {file}")
        uuid.UUID(record["job"])
        require(receipt(work / "request.json") == submission["request"], "Submitted game request changed")
        if complete:
            manifest = record["manifest"]
            require(manifest["file"] == str(work / "cache/manifest.json") and receipt(
                work / "cache/manifest.json") == {name: manifest[name] for name in ("bytes", "sha256")},
                f"Remote manifest receipt differs: {work}")
        return work

    def _recover(self, container, expected):
        successful = []
        for work in sorted(container.glob("attempt-*")):
            submitted = work / "remote-submission.json"
            if not submitted.exists():
                continue
            submission = read_json(submitted)
            require(submission["schema"] == EXECUTION_SCHEMA
                    and submission["protocol"] == self.protocol
                    and submission["worker"] in self.configuration.document()["workers"]
                    and read_json(work / "request.json", submission["request"]) == expected,
                    f"Previous remote attempt belongs to a different request: {work}")
            done, failed = work / "remote-complete.json", work / "remote-failure.json"
            require(not (done.exists() and failed.exists()), f"Conflicting remote terminal receipts: {work}")
            if done.exists():
                successful.append(self._terminal(work, submission, True))
            elif failed.exists():
                self._terminal(work, submission, False)
                print(f"[REMOTE] Preserving failed, cleaned-up attempt: {work}", flush=True)
            else:
                raise RuntimeError(
                    f"Unknown remote outcome at {work}; no resubmission. Inspect the named worker and its logs, "
                    "and wait for remote-complete.json or remote-failure.json before resuming.")
        require(len(successful) <= 1, f"Multiple completed remote attempts for one assigned game: {container}")
        return successful[0] if successful else None

    def collect_game(self, container, expected, label, stop):
        from training.experiment import attempt

        require(self.run is not None, "Prepare remote collection before submitting games")
        recovered = self._recover(container, expected)
        if recovered is not None:
            print(f"[REMOTE] Recovered completed game: {recovered}", flush=True)
            return recovered
        while True:
            require(not stop.is_set(), f"{label} cancelled before remote admission")
            try:
                node = self.slots.get(timeout=0.25)
                break
            except queue.Empty:
                continue
        try:
            require(not stop.is_set(), f"{label} cancelled before remote submission")
            work = attempt(container)
            request = work / "request.json"
            write_json(request, expected)
            submission = {"schema": EXECUTION_SCHEMA, "worker": asdict(node),
                          "protocol": self.protocol, "request": receipt(request),
                          "job_timeout_seconds": self.configuration.job_timeout_seconds}
            write_json(work / "remote-submission.json", submission)
            process(self.command + ["submit", node.ip, node.port, self.configuration.job_timeout_seconds,
                    self.protocol["sha256"], request, submission["request"]["sha256"]],
                    work / "remote-client.log", self.run, f"{label} @ {node.id}", stop)
            require(not (work / "remote-failure.json").exists(), f"Remote job also reported failure: {work}")
            return self._terminal(work, submission, True)
        finally:
            self.slots.put(node)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("worker", "check", "collect", "run"))
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--worker-id")
    parser.add_argument("--java-home", type=Path)
    args = parser.parse_args(argv)
    configuration = Configuration.read(args.config)
    run = args.run.absolute()
    require(run.is_dir(), "Learning run does not exist")
    if args.command == "worker":
        require(args.worker_id is not None and args.java_home is not None,
                "Worker mode requires --worker-id and --java-home")
        selected = [worker for worker in configuration.workers if worker.id == args.worker_id]
        require(len(selected) == 1, "Worker ID is absent from the config")
        tls_environment()
        plan = frozen_plan(run)
        node = selected[0]
        logs = relative_file(run, f"remote-workers/{node.id}")
        logs.mkdir(parents=True, exist_ok=True)
        log = logs / (uuid.uuid4().hex + ".log")
        process(bridge(run, plan, args.java_home) + ["serve", node.ip, node.port, node.slots,
                configuration.job_timeout_seconds, run, node.id, node.heap_mib],
                log, run, f"WORKER {node.id}")
    else:
        require(args.worker_id is None and args.java_home is None,
                "--worker-id and --java-home apply only to worker mode")
        collector = RemoteCollector(configuration)
        if args.command == "check":
            collector.check(run, frozen_plan(run))
        else:
            require(not (run / "remote-continuation.json").exists()
                    and not (run / "historical-replay").exists(),
                    "Historical continuation requires its preserved remote-continuation/learning_campaign.py Run")
            from training.experiment import execute
            execute(run, args.command, collector=collector)


def _terminate(signum, frame):
    raise SystemExit(128 + signum)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, _terminate)
    main()