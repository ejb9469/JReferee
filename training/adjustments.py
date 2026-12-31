"""Opt-in supervised adjustment imitation; never modifies the deployed agent.

Run ``python -m training.adjustments train --help`` for the standalone CLI.
NLL is the mean joint-action loss: sum non-forced slot losses, then average
actions. Validation is diagnostic only; the fixed final epoch is exported.
"""

import argparse
from contextlib import contextmanager
from dataclasses import dataclass
import hashlib
import json
import math
import os
from pathlib import Path, PurePosixPath
import random
import re
import stat
import sys
import uuid

import torch
from torch import nn
from torch.nn import functional as F


DATASET_SCHEMA = "jreferee-adjustment-dataset-v1"
EXAMPLE_SCHEMA = "jreferee-adjustment-example-v1"
MODEL_SCHEMA = "jreferee-adjustment-policy-v1"
REPORT_SCHEMA = "jreferee-adjustment-training-v1"
PARITY_SCHEMA = "jreferee-adjustment-parity-v1"
COMPLETE_SCHEMA = "jreferee-adjustment-complete-v1"
POWERS = ("AUSTRIA", "ENGLAND", "FRANCE", "GERMANY", "ITALY", "RUSSIA", "TURKEY")
KINDS = ("BUILD", "REMOVE")
SPLITS = ("TRAIN", "VALIDATION")
MAX_MANIFEST_BYTES = 4 * 1024 * 1024
MAX_LINE_BYTES = 16 * 1024 * 1024
MAX_FILE_BYTES = 1024 * 1024 * 1024
MAX_TOTAL_BYTES = 4 * MAX_FILE_BYTES
MAX_ARTIFACT_BYTES = 64 * 1024 * 1024
MAX_EXAMPLES = 1_000_000
BATCH_SIZE = 32
GRADIENT_CLIP = 5.0


def _require(condition, message):
    if not condition:
        raise ValueError(message)


def _integer(value, low, high, name):
    _require(type(value) is int and low <= value <= high, f"Invalid {name}")
    return value


def _number(value, name):
    _require(type(value) in (float, int), f"Invalid numeric {name}")
    try:
        value = float(value)
    except OverflowError as error:
        raise ValueError(f"Nonfinite {name}") from error
    _require(math.isfinite(value), f"Nonfinite {name}")
    return value


def _pairs(pairs):
    result = {}
    for key, value in pairs:
        _require(key not in result, f"Duplicate JSON key: {key}")
        result[key] = value
    return result


def _constant(value):
    raise ValueError(f"Nonfinite JSON number: {value}")


def _json(raw):
    return json.loads(raw.decode("utf-8"), object_pairs_hook=_pairs,
                      parse_constant=_constant, parse_float=lambda value: _number(float(value), "JSON number"))


def _digest(raw):
    return {"bytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()}


def _pin(value):
    _require(type(value) is dict and set(value) == {"bytes", "sha256"}, "Invalid file receipt")
    _integer(value["bytes"], 0, MAX_FILE_BYTES, "receipt bytes")
    _require(type(value["sha256"]) is str
             and re.fullmatch("[0-9a-f]{64}", value["sha256"]), "Invalid receipt sha256")
    return dict(value)


def _safe_path(path):
    path = Path(path)
    _require(".." not in path.parts, f"Parent traversal is prohibited: {path}")
    path = path.absolute()
    _require(all(not item.is_symlink() for item in (path, *path.parents)),
             f"Symlinked path: {path}")
    return path


def _member(root, name):
    _require(type(name) is str and 0 < len(name) <= 512 and "\\" not in name,
             "Invalid dataset file name")
    relative = PurePosixPath(name)
    _require(not relative.is_absolute() and relative.as_posix() == name
             and all(part not in ("", ".", "..") for part in relative.parts),
             "Invalid dataset file path")
    return _safe_path(root / name)


def _identity(info):
    return info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns


@contextmanager
def _regular(path, limit, identity=None):
    path = _safe_path(path)
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    descriptor = os.open(path, flags)
    with os.fdopen(descriptor, "rb") as stream:
        before = os.fstat(stream.fileno())
        _require(stat.S_ISREG(before.st_mode), f"Not a regular file: {path}")
        _require(before.st_size <= limit, f"File exceeds byte bound: {path}")
        state = _identity(before)
        _require(identity is None or state == identity, f"File changed: {path}")
        yield stream, state
        _safe_path(path)
        _require(state == _identity(os.fstat(stream.fileno()))
                 == _identity(path.stat(follow_symlinks=False)), f"File changed while reading: {path}")


def _read_bytes(path, limit, expected=None, identity=None):
    with _regular(path, limit, identity) as (stream, state):
        raw = stream.read(limit + 1)
        _require(len(raw) <= limit, f"File exceeds byte bound: {path}")
    pin = _digest(raw)
    _require(expected is None or pin == expected, f"File receipt differs: {path}")
    return raw, pin, state


def _scan(path, expected, visitor=None, identity=None):
    digest, size = hashlib.sha256(), 0
    with _regular(path, MAX_FILE_BYTES, identity) as (stream, state):
        while True:
            raw = stream.readline(MAX_LINE_BYTES + 1) if visitor else stream.read(1024 * 1024)
            if not raw:
                break
            _require(size + len(raw) <= expected["bytes"], f"File receipt differs: {path}")
            if visitor:
                _require(len(raw) <= MAX_LINE_BYTES, f"Example line exceeds byte bound: {path}")
                visitor(size, raw)
            digest.update(raw)
            size += len(raw)
    _require({"bytes": size, "sha256": digest.hexdigest()} == expected,
             f"File receipt differs: {path}")
    return state


def game_split(source, key):
    _require(source == "WEBDIPLOMACY", "Unsupported adjustment source")
    _require(type(key) is str and len(key) <= 64 and re.fullmatch("[1-9][0-9]*", key),
             "Invalid game_key")
    bucket = int.from_bytes(hashlib.sha256(f"7\n{source}\n{key}".encode("ascii")).digest()[:8], "big") % 100
    return "TRAIN" if bucket < 80 else "VALIDATION" if bucket < 90 else "TEST"


def _features(names):
    _require(type(names) is list and 1 <= len(names) <= 4096, "Invalid feature_names")
    _require(all(type(name) is str and 0 < len(name) <= 256 for name in names)
             and len(set(names)) == len(names), "Invalid or duplicate feature_names")


def _rows(rows, width, maximum=512):
    _require(type(rows) is list and 1 <= len(rows) <= maximum, "Invalid or zero-choice features")
    for row in rows:
        _require(type(row) is list and len(row) == width, "Feature shape differs from feature_names")
        for index, value in enumerate(row):
            row[index] = _number(value, "feature")


def _example(value, width):
    _require(type(value) is dict and value.get("schema") == EXAMPLE_SCHEMA, "Invalid example schema")
    derived = game_split(value.get("source"), value.get("game_key"))
    _require(derived != "TEST" and value.get("split") in SPLITS, "TEST examples are prohibited")
    _require(value["split"] == derived, "Example split differs from game-derived split")
    _require(type(value.get("payload_sha256")) is str
             and re.fullmatch("[0-9a-f]{64}", value["payload_sha256"]), "Invalid payload_sha256")
    _integer(value.get("year"), 1, (1 << 31) - 1, "year")
    _require(value.get("power") in POWERS, "Invalid power")
    _require(value.get("kind") in KINDS, "Invalid adjustment kind")
    decisions = value.get("decisions")
    _require(type(decisions) is list and 1 <= len(decisions) <= 128, "Invalid or empty decisions")
    for decision in decisions:
        _require(type(decision) is dict, "Invalid decision")
        _rows(decision.get("features"), width)
        _integer(decision.get("selected"), 0, len(decision["features"]) - 1, "selected option")
    return value


@dataclass(frozen=True)
class ExampleRef:
    offset: int
    length: int
    sha256: str
    game_key: str
    kind: str
    options: tuple


@dataclass
class Dataset:
    root: Path
    manifest: dict
    receipt: dict
    states: dict
    references: dict

    @property
    def feature_names(self):
        return self.manifest["feature_names"]

    @contextmanager
    def reader(self):
        with _regular(self.root / "examples.jsonl", MAX_FILE_BYTES,
                      self.states["examples.jsonl"]) as (stream, _):
            yield stream

    def read(self, stream, reference):
        stream.seek(reference.offset)
        raw = stream.read(reference.length)
        _require(len(raw) == reference.length and hashlib.sha256(raw).hexdigest() == reference.sha256,
                 "Example changed after dataset validation")
        return _json(raw)

    def verify(self):
        _read_bytes(self.root / "manifest.json", MAX_MANIFEST_BYTES, self.receipt,
                    self.states["manifest.json"])
        for name, pin in self.manifest["files"].items():
            _scan(_member(self.root, name), pin, identity=self.states[name])

    def counts(self):
        result = {}
        for split, references in self.references.items():
            def count(rows):
                return {"games": len({row.game_key for row in rows}), "actions": len(rows),
                        "decisions": sum(len(row.options) for row in rows),
                        "nontrivial_decisions": sum(n > 1 for row in rows for n in row.options),
                        "forced_decisions": sum(n == 1 for row in rows for n in row.options)}
            result[split] = {"overall": count(references),
                             "by_kind": {kind: count([row for row in references if row.kind == kind])
                                         for kind in KINDS}}
        return result


def load_dataset(directory):
    root = _safe_path(directory)
    _require(root.is_dir(), "Dataset directory does not exist")
    raw, receipt, state = _read_bytes(root / "manifest.json", MAX_MANIFEST_BYTES)
    manifest = _json(raw)
    _require(type(manifest) is dict and manifest.get("schema") == DATASET_SCHEMA, "Invalid dataset schema")
    _require(manifest.get("complete") is True, "Dataset is incomplete")
    _require(type(manifest.get("split_seed")) is int and manifest["split_seed"] == 7, "Invalid split_seed")
    _features(manifest.get("feature_names"))
    files = manifest.get("files")
    _require(type(files) is dict and 2 <= len(files) <= 256
             and {"examples.jsonl", "rejections.jsonl"} <= set(files)
             and "manifest.json" not in files, "Invalid dataset file receipts")
    for name, pin in files.items():
        _member(root, name)
        _pin(pin)
    _require(sum(pin["bytes"] for pin in files.values()) <= MAX_TOTAL_BYTES, "Dataset exceeds byte bound")
    references = {split: [] for split in SPLITS}
    states, identifiers, games, payloads = {"manifest.json": state}, set(), {}, {}

    def visit(offset, line):
        _require(len(identifiers) < MAX_EXAMPLES, "Too many examples")
        value = _example(_json(line), len(manifest["feature_names"]))
        game = value["source"], value["game_key"]
        identity = (*game, value["year"], value["power"])
        provenance = value["payload_sha256"], value["split"]
        _require(value["payload_sha256"] not in payloads or payloads[value["payload_sha256"]] == game,
                 "Duplicate payload assigned to different games")
        _require(game not in games or games[game] == provenance, "Conflicting game payload or split")
        _require(identity not in identifiers, "Duplicate example identity")
        games[game] = provenance
        payloads[value["payload_sha256"]] = game
        identifiers.add(identity)
        references[value["split"]].append(ExampleRef(
            offset, len(line), hashlib.sha256(line).hexdigest(), value["game_key"], value["kind"],
            tuple(len(decision["features"]) for decision in value["decisions"])))

    for name, pin in files.items():
        states[name] = _scan(_member(root, name), pin, visit if name == "examples.jsonl" else None)
    _require(all(references.values()), "At least one independent game in TRAIN and VALIDATION is required")
    result = Dataset(root, manifest, receipt, states, references)
    result.verify()
    return result


class AdjustmentPolicy(nn.Module):
    def __init__(self, features, hidden):
        super().__init__()
        self.input = nn.Linear(features, hidden, dtype=torch.float64)
        self.output = nn.Linear(hidden, 1, dtype=torch.float64)

    def forward(self, features):
        return self.output(torch.tanh(self.input(features))).squeeze(-1)


def _logits(model, decision, device):
    logits = model(torch.tensor(decision["features"], dtype=torch.float64, device=device))
    _require(torch.isfinite(logits).all().item(), "Nonfinite policy logits")
    return logits


def action_loss(model, example, device="cpu"):
    losses = []
    for decision in example["decisions"]:
        if len(decision["features"]) > 1:
            logits = _logits(model, decision, device)
            target = torch.tensor([decision["selected"]], dtype=torch.long, device=device)
            losses.append(F.cross_entropy(logits.unsqueeze(0), target))
    loss = torch.stack(losses).sum() if losses else None
    _require(loss is None or torch.isfinite(loss).item(), "Nonfinite action loss")
    return loss


@torch.no_grad()
def evaluate(model, data, stream, split, device="cpu"):
    model.eval()
    buckets = {kind: [] for kind in KINDS}
    for reference in data.references[split]:
        example = data.read(stream, reference)
        losses, correct, uniform, uniform_top1 = [], 0, [], []
        joint_correct = True
        for decision in example["decisions"]:
            count = len(decision["features"])
            if count == 1:
                continue
            logits = _logits(model, decision, device)
            target = torch.tensor([decision["selected"]], dtype=torch.long, device=device)
            losses.append(F.cross_entropy(logits.unsqueeze(0), target).item())
            hit = logits.argmax().item() == decision["selected"]
            correct += hit
            joint_correct = joint_correct and hit
            uniform.append(math.log(count))
            uniform_top1.append(1 / count)
        nll = math.fsum(losses)
        _require(math.isfinite(nll), "Nonfinite diagnostic loss")
        buckets[reference.kind].append({
            "nll": nll, "correct": correct, "decisions": len(losses), "joint": int(joint_correct),
            "uniform_nll": math.fsum(uniform), "uniform_top1": math.fsum(uniform_top1),
            "uniform_joint": math.prod(uniform_top1)})

    def summarize(rows):
        actions = len(rows)
        decisions = sum(row["decisions"] for row in rows)
        def mean(key, denominator):
            return math.fsum(row[key] for row in rows) / denominator if denominator else None
        return {"actions": actions, "nontrivial_decisions": decisions,
                "nll": mean("nll", actions), "decision_nll": mean("nll", decisions),
                "top1": mean("correct", decisions), "action_top1": mean("joint", actions),
                "uniform": {"nll": mean("uniform_nll", actions),
                            "top1": mean("uniform_top1", decisions),
                            "action_top1": mean("uniform_joint", actions)}}
    return {"overall": summarize([row for rows in buckets.values() for row in rows]),
            "by_kind": {kind: summarize(rows) for kind, rows in buckets.items()}}


def _model_json(model, data, hidden):
    return {"schema": MODEL_SCHEMA, "feature_names": data.feature_names, "hidden": hidden,
            "input_weight": model.input.weight.detach().cpu().tolist(),
            "input_bias": model.input.bias.detach().cpu().tolist(),
            "output_weight": model.output.weight.detach().cpu().tolist()[0],
            "output_bias": model.output.bias.detach().cpu().item(),
            "dataset_sha256": data.receipt["sha256"], "split_seed": 7}


def _validate_model(model):
    _require(type(model) is dict and model.get("schema") == MODEL_SCHEMA, "Invalid model schema")
    _features(model.get("feature_names"))
    hidden = _integer(model.get("hidden"), 16, 128, "hidden width")
    _rows(model.get("input_weight"), len(model["feature_names"]), 128)
    _require(len(model["input_weight"]) == hidden, "Invalid input_weight shape")
    for name in ("input_bias", "output_weight"):
        _require(type(model.get(name)) is list and len(model[name]) == hidden, f"Invalid {name} shape")
        for value in model[name]:
            _number(value, name)
    _number(model.get("output_bias"), "output_bias")
    _require(type(model.get("dataset_sha256")) is str
             and re.fullmatch("[0-9a-f]{64}", model["dataset_sha256"]), "Invalid model dataset_sha256")
    _require(type(model.get("split_seed")) is int and model["split_seed"] == 7, "Invalid model split_seed")


def manual_logits(model, features):
    result = []
    for row in features:
        hidden = [math.tanh(math.fsum(weight * value for weight, value in zip(weights, row)) + bias)
                  for weights, bias in zip(model["input_weight"], model["input_bias"])]
        logit = math.fsum(weight * value for weight, value in zip(model["output_weight"], hidden))
        result.append(logit + model["output_bias"])
    _require(all(math.isfinite(value) for value in result), "Nonfinite exported logits")
    return result


def _write_json(path, value):
    path = _safe_path(path)
    raw = (json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False) + "\n").encode("utf-8")
    _require(len(raw) <= MAX_ARTIFACT_BYTES, f"Artifact exceeds byte bound: {path}")
    pin = _digest(raw)
    pending = path.with_name("." + path.name + "." + uuid.uuid4().hex + ".pending")
    try:
        with pending.open("xb") as stream:
            stream.write(raw)
            stream.flush()
            os.fsync(stream.fileno())
        _read_bytes(pending, MAX_ARTIFACT_BYTES, pin)
        _safe_path(path)
        os.link(pending, path)
    finally:
        if pending.exists():
            pending.unlink()
    return pin


def _verify_artifacts(directory, pins):
    _require(type(pins) is dict and set(pins) == {"model.json", "training.json", "parity.json"},
             "Invalid completed artifact receipts")
    artifacts = {}
    for name, pin in pins.items():
        raw, _, _ = _read_bytes(_member(directory, name), MAX_ARTIFACT_BYTES, _pin(pin))
        artifacts[name] = _json(raw)
    model, report, parity = (artifacts[name] for name in ("model.json", "training.json", "parity.json"))
    _validate_model(model)
    _require(type(report) is dict and report.get("schema") == REPORT_SCHEMA
             and report.get("model") == pins["model.json"], "Training report does not pin model")
    dataset = report.get("dataset")
    _require(type(dataset) is dict, "Invalid training dataset receipt")
    _require(_pin(dataset.get("manifest"))["sha256"] == model["dataset_sha256"],
             "Training report and model dataset differ")
    _require(report.get("held_out_test_used") is False, "Invalid held-out TEST use")
    _require(type(parity) is dict and parity.get("schema") == PARITY_SCHEMA
             and parity.get("model_sha256") == pins["model.json"]["sha256"], "Invalid parity model receipt")
    cases = parity.get("cases")
    _require(type(cases) is list and 1 <= len(cases) <= 9, "Invalid parity cases")
    for case in cases:
        _require(type(case) is dict, "Invalid parity case")
        _rows(case.get("features"), len(model["feature_names"]), 4)
        logits = case.get("logits")
        _require(type(logits) is list and len(logits) == len(case["features"]), "Invalid parity logits")
        expected = manual_logits(model, case["features"])
        _require(all(math.isclose(_number(actual, "parity logit"), wanted, rel_tol=1e-10, abs_tol=1e-10)
                     for actual, wanted in zip(logits, expected)), "Exported model parity differs")
    return artifacts


def verify(directory):
    directory = _safe_path(directory)
    raw, _, _ = _read_bytes(directory / "complete.json", MAX_MANIFEST_BYTES)
    complete = _json(raw)
    _require(type(complete) is dict and complete.get("schema") == COMPLETE_SCHEMA
             and complete.get("complete") is True, "Training output is incomplete")
    _verify_artifacts(directory, complete.get("files"))
    return complete


def train(dataset, output, *, epochs=20, learning_rate=0.001, hidden=32, seed=7, threads=4, device="cpu"):
    _integer(epochs, 1, 10_000, "epochs")
    _integer(hidden, 16, 128, "hidden width")
    _integer(seed, 0, (1 << 63) - 1, "seed")
    _integer(threads, 1, 256, "threads")
    learning_rate = _number(learning_rate, "learning rate")
    _require(learning_rate > 0, "Learning rate must be positive")
    _require(device in ("cpu", "cuda"), "Device must be cpu or cuda")
    output = _safe_path(output)
    _require(not output.exists(), "Output already exists; choose a NEW_DIR")
    _require(output.parent.is_dir(), "Output parent directory must exist")
    data = load_dataset(dataset)
    if device == "cuda":
        os.environ.setdefault("CUBLAS_WORKSPACE_CONFIG", ":4096:8")
        _require(os.environ["CUBLAS_WORKSPACE_CONFIG"] in (":4096:8", ":16:8"),
                 "CUDA determinism requires CUBLAS_WORKSPACE_CONFIG=:4096:8 or :16:8")
        _require(torch.cuda.is_available(), "CUDA was requested but is unavailable")
    torch.set_num_threads(threads)
    torch.use_deterministic_algorithms(True)
    torch.manual_seed(seed)
    model = AdjustmentPolicy(len(data.feature_names), hidden).to(device)
    optimizer = torch.optim.Adam(model.parameters(), lr=learning_rate)
    output.mkdir()
    counts = data.counts()
    print(f"[ADJUSTMENTS] TRAIN {counts['TRAIN']['overall']}; "
          f"VALIDATION {counts['VALIDATION']['overall']}", flush=True)
    randomizer = random.Random(seed)
    history = []
    with data.reader() as stream:
        before = {split: evaluate(model, data, stream, split, device) for split in SPLITS}
        for epoch in range(1, epochs + 1):
            model.train()
            references = list(data.references["TRAIN"])
            randomizer.shuffle(references)
            total_loss = 0.0
            for start in range(0, len(references), BATCH_SIZE):
                batch = references[start:start + BATCH_SIZE]
                optimizer.zero_grad(set_to_none=True)
                has_loss = False
                for reference in batch:
                    loss = action_loss(model, data.read(stream, reference), device)
                    if loss is not None:
                        total_loss += loss.detach().item()
                        (loss / len(batch)).backward()
                        has_loss = True
                if has_loss:
                    nn.utils.clip_grad_norm_(model.parameters(), GRADIENT_CLIP, error_if_nonfinite=True)
                    optimizer.step()
                    _require(all(torch.isfinite(parameter).all().item() for parameter in model.parameters()),
                             "Nonfinite trained model parameters")
            online_nll = total_loss / len(references)
            _require(math.isfinite(online_nll), "Nonfinite training loss")
            history.append({"epoch": epoch, "training_online_nll": online_nll})
            print(f"[ADJUSTMENTS] epoch {epoch}/{epochs}: joint-action TRAIN NLL {online_nll:.8f}",
                  flush=True)
        after = {split: evaluate(model, data, stream, split, device) for split in SPLITS}
        exported = _model_json(model, data, hidden)
        _validate_model(exported)
        cases = []
        for reference in data.references["VALIDATION"]:
            for decision in data.read(stream, reference)["decisions"]:
                rows = decision["features"][:4]
                with torch.no_grad():
                    logits = model(torch.tensor(rows, dtype=torch.float64, device=device)).cpu().tolist()
                cases.append({"features": rows, "logits": logits})
                if len(cases) == 8:
                    break
            if len(cases) == 8:
                break
        zeros = [[0.0] * len(data.feature_names)]
        with torch.no_grad():
            logits = model(torch.tensor(zeros, dtype=torch.float64, device=device)).cpu().tolist()
        cases.append({"features": zeros, "logits": logits})
    pins = {"model.json": _write_json(output / "model.json", exported)}
    configuration = {"epochs": epochs, "learning_rate": learning_rate, "hidden": hidden,
                     "seed": seed, "threads": threads, "device": device, "dtype": "float64",
                     "batch_size": BATCH_SIZE, "gradient_clip": GRADIENT_CLIP, "optimizer": "Adam",
                     "checkpoint_selection": "fixed_final_epoch"}
    report = {"schema": REPORT_SCHEMA,
              "purpose": "Supervised imitation diagnostics only; not a playing-strength evaluation.",
              "dataset": {"manifest": data.receipt, "files": data.manifest["files"]},
              "model": pins["model.json"], "configuration": configuration, "counts": counts,
              "held_out_test_used": False, "before": before, "after": after, "epochs": history,
              "metric_definitions": {
                  "nll": "Mean over actions of the sum of nontrivial decision cross-entropies.",
                  "top1": "Nontrivial teacher-prefix decision accuracy; ties choose the first option.",
                  "action_top1": "All teacher-prefix decisions correct, including forced-only actions.",
                  "uniform": "Independent uniform choices among the supplied legal options."}}
    pins["training.json"] = _write_json(output / "training.json", report)
    pins["parity.json"] = _write_json(output / "parity.json", {
        "schema": PARITY_SCHEMA, "model_sha256": pins["model.json"]["sha256"], "cases": cases})
    _verify_artifacts(output, pins)
    data.verify()
    _write_json(output / "complete.json", {"schema": COMPLETE_SCHEMA, "complete": True, "files": pins})
    validation = after["VALIDATION"]["overall"]
    print(f"[ADJUSTMENTS] VALIDATION joint-action NLL {validation['nll']:.8f}; "
          f"uniform {validation['uniform']['nll']:.8f}; top1 {validation['top1']}", flush=True)
    print(f"[ADJUSTMENTS] Published model.json, training.json, parity.json, complete.json in {output}. "
          "Imitation diagnostics do not establish playing strength.", flush=True)
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    fit = commands.add_parser("train", help="Fit only TRAIN actions and publish a new immutable model bundle")
    fit.add_argument("--dataset", required=True)
    fit.add_argument("--output", required=True, help="New, nonexistent directory; its parent must exist")
    fit.add_argument("--epochs", type=int, default=20)
    fit.add_argument("--learning-rate", type=float, default=0.001)
    fit.add_argument("--hidden", type=int, default=32)
    fit.add_argument("--seed", type=int, default=7)
    fit.add_argument("--threads", type=int, default=4)
    fit.add_argument("--device", choices=("cpu", "cuda"), default="cpu")
    check = commands.add_parser("verify", help="Verify completed bundle receipts and exported logit parity")
    check.add_argument("--model-dir", required=True)
    arguments = vars(parser.parse_args(argv))
    command = arguments.pop("command")
    try:
        if command == "train":
            train(**arguments)
        else:
            verify(arguments["model_dir"])
            print(f"[ADJUSTMENTS] Verified completed bundle: {arguments['model_dir']}", flush=True)
    except (ValueError, OSError, RuntimeError, OverflowError, RecursionError) as error:
        print(f"adjustments: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
