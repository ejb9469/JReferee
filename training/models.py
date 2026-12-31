"""Validated model snapshots, inference identities, and existing Java encodings."""

import hashlib
import io
import json
from pathlib import Path
import struct

import numpy as np
import torch

from neural.export import checked_file, i32, text
from neural import self_play_export as policy_export
from neural.self_play_model import load_typed_policy, snapshot
from neural.self_play_cache import VALUE_HASH, checked_hash, integer, require, sha
from neural.value_model import ValueNetwork, restore
from neural import value_export
from .artifacts import read_json, receipt, write_json
from .settings import TARGET, validate_ending, ending_year


VALUE_MODEL = "jreferee-bootstrap-value-network-v2"
VALUE_EXPORT = "jreferee-bootstrap-value-java-v2"


def inference_identity(model, semantics):
    proposal_profile = getattr(model, "proposal_profile", None)
    if proposal_profile is not None:
        require(proposal_profile in ("LOW", "HIGH"), "Unknown proposal training profile")
        semantics = {**semantics, "proposal_profile": proposal_profile}
    digest = hashlib.sha256(json.dumps(semantics, sort_keys=True, separators=(",", ":")).encode())
    for name, value in sorted(model.state_dict().items()):
        value = value.detach().cpu().contiguous()
        require(torch.isfinite(value).all().item(), f"Nonfinite model tensor: {name}")
        descriptor = json.dumps([name, str(value.dtype), list(value.shape)], separators=(",", ":"))
        digest.update(descriptor.encode() + b"\n")
        digest.update(value.numpy().tobytes())
    return digest.hexdigest()


def identities(policy, value, game_ender):
    return {
        "policy": inference_identity(policy, {"architecture": "typed-gru-v1", "hidden": policy.hidden}),
        "value": inference_identity(value, {"architecture": VALUE_MODEL, "hidden": value.hidden,
                                             "target": TARGET, "game_ender": validate_ending(game_ender)}),
    }


class _Binary:
    def __init__(self, raw):
        require(len(raw) >= 40 and sha(raw[:-32]) == raw[-32:].hex(), "Invalid Java value checksum")
        self.stream = io.BytesIO(raw[:-32])

    def read(self, count):
        raw = self.stream.read(count)
        require(len(raw) == count, "Truncated Java value model")
        return raw

    def number(self):
        return struct.unpack(">i", self.read(4))[0]

    def text(self):
        size = integer(self.number(), 0, 1024 * 1024, "value string length")
        return self.read(size).decode("utf-8")

    def identity(self):
        return self.read(32).hex()


def import_value(path):
    raw = snapshot(path)
    binary = _Binary(raw)
    magic = binary.read(8)
    schemas = {
        b"JREFVAL1": ("jreferee-value-java-v1", "jreferee-value-network-v1", "jreferee-eventual-sos-v3"),
        b"JREFSVL1": ("jreferee-self-play-value-java-v1", "jreferee-self-play-value-network-v1",
                      "jreferee-eventual-sos-v3"),
        b"JREFBVL1": ("jreferee-bootstrap-value-java-v1", "jreferee-bootstrap-value-network-v1",
                      "jreferee-movement-bootstrap-sos-v1"),
        b"JREFBVL2": (VALUE_EXPORT, VALUE_MODEL, TARGET),
    }
    require(magic in schemas, "Unsupported initial value export")
    require(tuple(binary.text() for _ in range(3)) == schemas[magic], "Initial value architecture differs")
    spec_text = binary.text()
    require(sha(spec_text.encode()) == binary.identity() == VALUE_HASH, "Initial value specification differs")
    checkpoint, dataset = binary.identity(), binary.identity()
    if magic == b"JREFVAL1":
        binary.identity()
    elif magic == b"JREFSVL1":
        binary.identity()
        binary.identity()
        split_seed = struct.unpack(">q", binary.read(8))[0]
        count = integer(binary.number(), 1, 1024, "value dataset count")
        receipts = binary.read(count * 64)
        fingerprints = [receipts[offset:offset + 32].hex() for offset in range(0, len(receipts), 64)]
        require(fingerprints == sorted(set(fingerprints)), "Invalid initial value cohort")
        require(sha(f"jreferee-self-play-value-cohort-v1\n{split_seed}\n".encode() + receipts) == dataset,
                "Initial value cohort checksum differs")
    else:
        for _ in range(3):
            binary.identity()
        if magic == b"JREFBVL2":
            ending_year(json.loads(binary.text()))
        else:
            integer(binary.number(), 1902, 2000, "initial bootstrap horizon")
    epoch = integer(binary.number(), 1 if magic == b"JREFVAL1" else 0, 10000, "initial value epoch")
    model = ValueNetwork(json.loads(spec_text), integer(binary.number(), 16, 512, "value hidden size"))
    parameters = dict(model.named_parameters())
    require(binary.number() == len(parameters), "Initial value tensor count differs")
    state = model.state_dict()
    for name, parameter in parameters.items():
        require(binary.text() == name and binary.number() == parameter.ndim, "Initial value tensor differs")
        require(tuple(binary.number() for _ in parameter.shape) == tuple(parameter.shape), "Value tensor shape differs")
        values = np.frombuffer(binary.read(parameter.numel() * 4), dtype=">f4").astype(np.float32)
        state[name] = torch.from_numpy(values.copy()).reshape(parameter.shape)
    require(not binary.stream.read(1), "Trailing Java value data")
    restore(model, state)
    return model, spec_text, {"sha256": sha(raw), "checkpoint_sha256": checkpoint,
                              "schema": schemas[magic][0], "epoch": epoch}


def save_value(path, model, spec_text, initial, protocol, game_ender, round_number, datasets, validation):
    payload = {
        "schema": VALUE_MODEL, "target_contract": TARGET, "specification": spec_text,
        "specification_sha256": VALUE_HASH, "hidden": model.hidden,
        "initial_value": initial, "protocol_sha256": protocol, "game_ender": validate_ending(game_ender),
        "epoch": round_number, "datasets": datasets, "validation_mse": validation,
        "state_dict": {name: value.detach().cpu().clone() for name, value in model.state_dict().items()},
    }
    with Path(path).open("xb") as stream:
        torch.save(payload, stream)


def load_value(path, protocol, game_ender):
    raw = snapshot(path)
    payload = torch.load(io.BytesIO(raw), map_location="cpu", weights_only=True)
    require(type(payload) is dict and payload["schema"] == VALUE_MODEL
            and payload["target_contract"] == TARGET
            and payload["specification_sha256"] == sha(payload["specification"].encode()) == VALUE_HASH
            and payload["protocol_sha256"] == protocol and payload["game_ender"] == validate_ending(game_ender),
            "Value checkpoint contract or protocol differs")
    integer(payload["epoch"], 0, 1000, "value snapshot round")
    model = ValueNetwork(json.loads(payload["specification"]), payload["hidden"])
    restore(model, payload["state_dict"])
    return model, payload, sha(raw)


def cohort(receipts):
    raw = b"".join(bytes.fromhex(row[key]) for row in receipts
                   for key in ("dataset_fingerprint", "cache_manifest_sha256"))
    return sha(policy_export.COHORT_PREFIX + raw)


@torch.no_grad()
def export_value(checkpoint, training_path, output, cases, synthetic_count, protocol, game_ender):
    model, payload, checkpoint_hash = load_value(checkpoint, protocol, game_ender)
    torch.set_num_threads(1)
    model.eval()
    output = Path(output)
    output.mkdir()
    training_hash = receipt(training_path)["sha256"]
    dataset = cohort(payload["datasets"])
    stream = io.BytesIO()
    stream.write(b"JREFBVL2")
    for value in (VALUE_EXPORT, VALUE_MODEL, TARGET, payload["specification"]):
        text(stream, value)
    for value in (VALUE_HASH, checkpoint_hash, dataset, training_hash,
                  payload["initial_value"]["sha256"], protocol):
        stream.write(bytes.fromhex(checked_hash(value)))
    text(stream, json.dumps(payload["game_ender"], sort_keys=True, separators=(",", ":")))
    i32(stream, payload["epoch"])
    i32(stream, model.hidden)
    value_export.write_parameters(stream, model)
    checked_file(output / "model.bin", stream.getvalue())
    value_export.write_parity(output / "parity.bin", cases, model, receipt(output / "model.bin")["sha256"])
    report = {
        "schema": VALUE_EXPORT, "model_schema": VALUE_MODEL, "complete": True, "test_opened": False,
        "reward_contract": TARGET, "specification_sha256": VALUE_HASH,
        "checkpoint_sha256": checkpoint_hash, "dataset_cohort_sha256": dataset,
        "training_report_sha256": training_hash, "initial_value_sha256": payload["initial_value"]["sha256"],
        "protocol_sha256": protocol, "game_ender": payload["game_ender"],
        "epoch": payload["epoch"], "hidden": model.hidden,
        "synthetic_cases": synthetic_count, "validation_cases": len(cases) - synthetic_count,
        "java_parity_verified": False,
        "files": {name: receipt(output / name) for name in ("model.bin", "parity.bin")},
    }
    write_json(output / "export.json", report)
    return report


@torch.no_grad()
def export_policy(checkpoint, training_path, output, data, examples=16):
    model, payload, checkpoint_hash = load_typed_policy(checkpoint, data.spec)
    require(payload["datasets"] == data.receipts() and payload["anchor_sha256"] == data.anchor_sha256,
            "Policy checkpoint differs from replay")
    report = read_json(training_path)
    require(report["complete"] is True and report["policy_checkpoint"] == receipt(checkpoint),
            "Policy training receipt differs")
    require(model.proposal_profile == report["settings"]["profile"]
            and all(game.request["profile"] == model.proposal_profile
                    for games in data.games.values() for game in games),
            "Proposal profile differs from the training population")
    output = Path(output)
    output.mkdir()
    model.eval()
    torch.set_num_threads(1)
    cases = policy_export.synthetic_cases(data.spec)
    synthetic_count = len(cases)
    refs = data.policies["VALIDATION"]
    for index in np.linspace(0, len(refs) - 1, min(examples, len(refs)), dtype=np.int64):
        cases.append(policy_export.validation_case(data.policy(refs[index])))
    dataset = policy_export.write_model(
        output / "model.bin", model, payload, checkpoint_hash, receipt(training_path)["sha256"], data.receipts())
    paths, conditionals = policy_export.write_parity(
        output / "parity.bin", model, receipt(output / "model.bin")["sha256"], cases)
    exported = {
        "schema": policy_export.export_schema(model), "complete": True,
        "proposal_profile": model.proposal_profile,
        "checkpoint_sha256": checkpoint_hash, "anchor_sha256": data.anchor_sha256,
        "self_play_split_seed": str(data.split_seed), "dataset_cohort_sha256": dataset,
        "training_report_sha256": receipt(training_path)["sha256"],
        "epoch": payload["epoch"], "hidden": model.hidden, "source_target_contract": TARGET,
        "synthetic_cases": synthetic_count, "validation_cases": len(cases) - synthetic_count,
        "paths": paths, "conditionals": conditionals, "java_parity_verified": False,
        "files": {name: receipt(output / name) for name in ("model.bin", "parity.bin")},
    }
    write_json(output / "export.json", exported)
    return exported


def value_cases(data=None, specification=None, examples=16):
    spec = data.value_spec if data is not None else specification
    cases = value_export.synthetic(spec)
    count = len(cases)
    if data is not None:
        refs = data.positions["VALIDATION"]
        for index in np.linspace(0, len(refs) - 1, min(examples, len(refs)), dtype=np.int64):
            position = data.value(refs[index])
            cases.append((np.asarray(position.board, dtype=np.uint8),
                          np.asarray(position.context, dtype=np.int32)))
    return cases, count