"""Small, randomly initialized models for the optional real-engine integration test."""

import io
from pathlib import Path

import torch

from neural.export import checked_file, i32, text
from neural.self_play_model import TypeConditionedGRU, save_typed_policy, load_typed_policy, MODEL_SCHEMA
from neural import self_play_export, value_export
from neural.self_play_cache import VALUE_HASH, sha
from neural.value_model import ValueNetwork
from training.artifacts import read_json, receipt, write_json


def models(directory):
    directory = Path(directory)
    torch.set_num_threads(1)
    torch.manual_seed(17)
    spec = read_json(directory / "movement-specification.json")
    spec_text = (directory / "movement-specification.json").read_text(encoding="utf-8")
    anchor_hash = receipt(directory / "anchor.bin")["sha256"]

    class Cohort:
        anchor_sha256 = anchor_hash
        split_seed = 7

        def receipts(self):
            return [{"dataset_fingerprint": sha(b"synthetic-integration-game"),
                     "cache_manifest_sha256": sha(b"synthetic-integration-manifest")}]

    cohort = Cohort()
    policy = TypeConditionedGRU(spec, 16)
    save_typed_policy(directory / "policy.pt", policy, cohort, spec_text,
                      {"sha256": sha(b"synthetic-integration-initial"), "schema": MODEL_SCHEMA, "epoch": 0}, 0, 0.0)
    policy, payload, checkpoint_hash = load_typed_policy(directory / "policy.pt", spec)
    export = directory / "policy-java"
    export.mkdir()
    self_play_export.write_model(export / "model.bin", policy, payload, checkpoint_hash,
                                 sha(b"synthetic-integration-training"), cohort.receipts())
    cases = self_play_export.synthetic_cases(spec)
    self_play_export.write_parity(export / "parity.bin", policy, receipt(export / "model.bin")["sha256"], cases)
    write_json(export / "export.json", {
        "schema": self_play_export.EXPORT_SCHEMA, "complete": True, "synthetic_integration_only": True,
        "checkpoint_sha256": checkpoint_hash, "anchor_sha256": anchor_hash,
        "files": {name: receipt(export / name) for name in ("model.bin", "parity.bin")},
    })
    spec_text = (directory / "value-specification.json").read_text(encoding="utf-8")
    value = ValueNetwork(read_json(directory / "value-specification.json"), 16)
    stream = io.BytesIO()
    stream.write(b"JREFVAL1")
    for string in ("jreferee-value-java-v1", "jreferee-value-network-v1", "jreferee-eventual-sos-v3", spec_text):
        text(stream, string)
    for identity in (VALUE_HASH, sha(b"synthetic-value-checkpoint"),
                     sha(b"synthetic-value-dataset"), sha(b"synthetic-value-training")):
        stream.write(bytes.fromhex(identity))
    i32(stream, 1)
    i32(stream, value.hidden)
    value_export.write_parameters(stream, value)
    checked_file(directory / "value.bin", stream.getvalue())
    return policy, value
