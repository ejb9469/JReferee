"""Paired JDK discovery and bounded leaf processes with visible progress."""

from concurrent.futures import ThreadPoolExecutor, as_completed
import os
from pathlib import Path
import subprocess
import threading
import time

from neural.self_play_cache import require
from .artifacts import receipt, write_json


SOURCES = (
    "agents/encoding/AdjustmentEncoding.java", "agents/policy/AdjustmentPolicy.java",
    "agents/policy/AuxiliaryPolicy.java", "_app/AdjustmentDatasetApp.java",
    "testing/selfcheck/AdjustmentPolicySelfCheck.java",
    "_app/LearningGameApp.java", "_app/LearningMatchApp.java",
    "_app/CatalogFingerprintApp.java", "_app/WebDiplomacyReplayApp.java",
    "_app/TrainingSourcePilotApp.java", "parsing/webdiplomacy/WebDiplomacyAdapter.java",
    "io/training/MovementFingerprints.java", "io/training/BootstrapDataset.java",
    "io/training/SelfPlayDataset.java", "io/training/SelfPlayRecorder.java", "io/training/SelfPlayFiles.java",
    "io/training/NeuralSelfPlayCache.java", "agents/learning/PolicyValueSearch.java",
    "agents/search/TrainingSearchProfile.java", "agents/encoding/NeuralSearchType.java",
    "agents/evaluation/BootstrapEvaluator.java", "agents/evaluation/NeuralValueModel.java",
    "agents/execution/GameRunner.java", "agents/execution/AgentSettings.java",
    "agents/execution/AgentModels.java", "agents/policy/GruMovementPolicy.java",
    "agents/policy/MixtureMovementPolicy.java",
    "agents/execution/AgentDecision.java", "_app/PolicyMatchApp.java",
    "game/GameEnder.java", "agents/evaluation/NeuralRolloutEvaluator.java",
    "_app/SelfPlayGameApp.java", "_app/AgentPerformanceApp.java",
    "ui/ArchiveReplayServer.java", "ui/TrainingReplayArchive.java", "_app/ArchiveReplayApp.java",
    "testing/selfcheck/GruPolicySelfCheck.java", "testing/selfcheck/NeuralValueParitySelfCheck.java",
    "testing/selfcheck/BootstrapLearningSelfCheck.java", "testing/selfcheck/GameEnderSelfCheck.java",
)


def jdk(home):
    for variable in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
        require(not os.environ.get(variable, "").strip(), f"Unset {variable}; JVM options must be explicit")
    suffix = ".exe" if os.name == "nt" else ""
    paths = tuple(Path(home).absolute() / "bin" / (name + suffix) for name in ("java", "javac"))
    for path in paths:
        require(path.is_file(), f"Missing JDK executable: {path}")
    return tuple(str(path.resolve()) for path in paths)


def process(command, log, cwd, label, stop=None):
    log = Path(log)
    if stop is not None and stop.is_set():
        raise RuntimeError(f"{label} cancelled before launch")
    print(f"[{label}] Starting; log: {log}", flush=True)
    with log.open("xb") as stream:
        child = subprocess.Popen([str(part) for part in command], cwd=cwd,
                                 stdout=stream, stderr=subprocess.STDOUT)
        try:
            last, printed = time.monotonic(), ""
            while True:
                if stop is not None and stop.is_set():
                    raise RuntimeError(f"{label} cancelled")
                try:
                    code = child.wait(timeout=0.25)
                    break
                except subprocess.TimeoutExpired:
                    if time.monotonic() - last < 3:
                        continue
                    with log.open("rb") as reading:
                        reading.seek(max(0, os.fstat(reading.fileno()).st_size - 8192))
                        lines = reading.read().decode("utf-8", errors="replace").splitlines()
                    line = lines[-1] if lines else ""
                    if line and line != printed:
                        print(f"[{label}] {line}", flush=True)
                        printed = line
                    last = time.monotonic()
            if code != 0:
                with log.open("rb") as reading:
                    reading.seek(max(0, os.fstat(reading.fileno()).st_size - 8192))
                    tail = reading.read().decode("utf-8", errors="replace")
                raise RuntimeError(f"{label} exited {code}; diagnostic log: {log}\n{tail}")
        finally:
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait()


def parallel(jobs, workers, operation, phase="COLLECT", unit="games"):
    stop = threading.Event()
    pool = ThreadPoolExecutor(max_workers=workers)
    futures = {pool.submit(operation, job, stop): index for index, job in enumerate(jobs)}
    results = [None] * len(futures)
    try:
        for ordinal, future in enumerate(as_completed(futures), 1):
            results[futures[future]] = future.result()
            print(f"[{phase}] Completed {ordinal}/{len(jobs)} {unit}", flush=True)
    finally:
        stop.set()
        pool.shutdown(wait=True, cancel_futures=True)
    return results


def build(home, classpath, output):
    java, compiler = jdk(home)
    output = Path(output).absolute()
    root = Path(__file__).resolve().parent.parent
    sources = [root / "src" / name for name in SOURCES]
    pins = {name: receipt(path) for name, path in zip(SOURCES, sources)}
    output.mkdir()
    classes = output / "classes"
    classes.mkdir()
    process([compiler, "--release", "25", "-encoding", "UTF-8", "-classpath", classpath,
             "-sourcepath", str(root / "src"), "-d", classes, *sources],
            output / "compile.log", root, "BUILD")
    require(pins == {name: receipt(path) for name, path in zip(SOURCES, sources)},
            "Java sources changed during compilation")
    write_json(output / "build.json", {"complete": True, "sources": pins,
                                      "compiler": receipt(compiler), "java": receipt(java)})
    return java, classes