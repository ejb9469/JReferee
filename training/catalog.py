"""Freeze replay-cleared webDiplomacy TRAIN positions with held-out collision protection."""

import argparse
from collections import Counter, defaultdict
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
from contextlib import ExitStack, closing
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile

from . import catalog_audit as audit
from neural.reanalysis_cache import ADMISSION_SCHEMA, FROZEN_INDEX, check_admission
from neural.self_play_cache import parse


INDEX_SCHEMA = "jreferee-catalog-semantic-index-v1"
TERMINAL_FINDINGS = {"FINAL_UNIT_OVERLAP", "FINAL_SNAPSHOT_EXCLUDED"}
POSITIONS_PER_GAME = 4
LAST_YEAR = 1930


def write_json(path, value):
    raw = (audit.compact_json(value) + "\n").encode()
    with Path(path).open("xb") as stream:
        stream.write(raw)
    return {"bytes": len(raw), "sha256": audit.sha(raw)}


def metadata_hash(captured):
    return audit.sha(audit.compact_json(
        [[source, key, digest] for (source, key), digest in sorted(captured.items())]).encode())


def read_projection(connection, source, key, digest):
    found = audit.query(connection, """
        SELECT source_payload, source_payload_sha256 FROM catalog_game
        WHERE source_type=? AND external_key=?
    """, (source, key))
    audit.require(len(found) == 1 and found[0][1] == digest and type(found[0][0]) is str,
                  f"Missing or changed source receipt: {source}/{key}")
    payload = found[0][0]
    raw = payload.encode()
    audit.require(len(raw) <= audit.MAX_PAYLOAD_BYTES and audit.sha(raw) == digest,
                  f"Raw payload receipt differs: {source}/{key}")
    if source == "DIPLOBN":
        return audit.project_diplobn(payload, key)
    projection, _, _, error = audit.project_webdiplomacy(payload, key, digest)
    audit.require(projection is not None, error or f"Projection failed: {source}/{key}")
    return projection


def valid_fingerprint(row):
    frames, prefixes = row.get("movement_frames"), row.get("prefixes_sha256")
    return (row.get("status") == "FINGERPRINTED"
            and type(frames) is int and frames > 0
            and audit.valid_hash(row.get("trajectory_sha256"))
            and type(prefixes) is list and len(prefixes) == min(frames, 4)
            and all(audit.valid_hash(digest) for digest in prefixes)
            and row.get("prefix_sha256") == (prefixes[3] if frames >= 4 else None))


def execute_batch(request_path, result_path, expected, java, classpath):
    subprocess.run([java, "-Xmx1g", "-cp", classpath, "_app.CatalogFingerprintApp",
                    str(request_path), str(result_path)], check=True, timeout=1800)
    results = {}
    for line in result_path.read_bytes().splitlines():
        row = parse(line)
        identity = (row.get("source"), row.get("game_key"))
        audit.require(identity in expected and identity not in results, "Unexpected fingerprint result identity")
        request = expected[identity]
        for field in ("source_payload_sha256", "content_sha256", "split"):
            audit.require(row.get(field) == request[field], f"Fingerprint result {field} differs")
        audit.require(row.get("status") in ("FINGERPRINTED", "INVALID_SOURCE"), "Invalid fingerprint status")
        if row["status"] == "FINGERPRINTED":
            audit.require(valid_fingerprint(row), "Malformed semantic fingerprint")
        if row["split"] != "TRAIN":
            audit.require(set(row) <= {
                "source", "game_key", "split", "source_payload_sha256", "content_sha256",
                "status", "movement_frames", "trajectory_sha256", "prefix_sha256", "prefixes_sha256", "detail",
            }, "Held-out scanner returned content beyond its hash-only contract")
        results[identity] = row
    audit.require(results.keys() == expected.keys(), "Incomplete fingerprint batch")
    return results


def fingerprint_catalog(captured, connections, directory, java, classpath, workers):
    results, pending = {}, set()
    batch, batch_id = [], 0

    def collect(done):
        for future in done:
            for identity, row in future.result().items():
                audit.require(identity not in results, "Duplicate fingerprint identity")
                results[identity] = row

    with ThreadPoolExecutor(max_workers=workers) as pool:
        def submit():
            nonlocal batch, batch_id, pending
            if not batch:
                return
            path = directory / f"requests-{batch_id}.jsonl"
            with path.open("x", encoding="utf-8", newline="\n") as stream:
                for row in batch:
                    stream.write(audit.compact_json(row) + "\n")
            expected = {(row["source"], row["game_key"]): {
                name: row[name] for name in ("source_payload_sha256", "content_sha256", "split")
            } for row in batch}
            pending.add(pool.submit(execute_batch, path, directory / f"results-{batch_id}.jsonl",
                                    expected, java, classpath))
            batch, batch_id = [], batch_id + 1
            if len(pending) >= workers:
                done, pending = wait(pending, return_when=FIRST_COMPLETED)
                collect(done)

        for (source, key), digest in sorted(captured.items()):
            split = audit.split(source, key)
            row = {"source": source, "game_key": key, "split": split, "source_payload_sha256": digest}
            try:
                projection = read_projection(connections[source], source, key, digest)
                if source == "WEBDIPLOMACY":
                    projection["schema"] = "jreferee-webdiplomacy-catalog-projection-v1"
                    projection["split"] = split
                content = audit.compact_json(projection)
                request = dict(row, content=content, content_sha256=audit.sha(content.encode()))
                audit.require(len(audit.compact_json(request).encode()) <= audit.MAX_REQUEST_LINE_BYTES,
                              "Fingerprint request exceeds its size bound")
            except audit.AuditError as error:
                results[(source, key)] = dict(
                    row, status="INVALID_SOURCE",
                    detail=str(error) if split == "TRAIN" else "SOURCE_NOT_FINGERPRINTABLE")
                continue
            batch.append(request)
            if len(batch) == audit.JAVA_BATCH_SIZE:
                submit()
        submit()
        collect(pending)
    audit.require(results.keys() == captured.keys(), "Incomplete catalog fingerprint population")
    return results


def verified_turns(replay):
    if type(replay) is not dict:
        return "BLOCKED_MISSING_REPLAY", []
    counts, findings, turns = replay.get("counts"), replay.get("findings"), replay.get("verified_movement_turns")
    if (type(counts) is not dict or type(findings) is not list or type(turns) is not list
            or type(counts.get("movement_roots")) is not int or counts["movement_roots"] < 1
            or type(counts.get("movements_resolved")) is not int
            or counts.get("movements_resolved") != counts["movement_roots"]
            or any(type(turn) is not int or turn < 0 for turn in turns)
            or turns != sorted(set(turns))):
        return "BLOCKED_INCOMPLETE_REPLAY", []
    if any(type(finding) is not dict or finding.get("phase") != "Finished"
           or finding.get("code") not in TERMINAL_FINDINGS for finding in findings):
        return "BLOCKED_MECHANICS_FINDINGS", []
    expected = counts["movement_roots"] - bool(findings)
    if len(turns) != expected or any(turn != index for index, turn in enumerate(turns)):
        return "BLOCKED_INCOMPLETE_REPLAY", []
    policy_turns = replay.get("policy_movement_turns")
    if (type(policy_turns) is not list or any(type(turn) is not int for turn in policy_turns)
            or policy_turns != sorted(set(policy_turns)) or not set(policy_turns).issubset(turns)):
        return "BLOCKED_INCOMPLETE_REPLAY", []
    turns = [turn for turn in policy_turns if 1901 + turn // 2 <= LAST_YEAR]
    if not turns:
        return "BLOCKED_NO_VERIFIED_ROOTS", []
    if len(turns) > POSITIONS_PER_GAME:
        turns = [turns[index * (len(turns) - 1) // (POSITIONS_PER_GAME - 1)]
                 for index in range(POSITIONS_PER_GAME)]
    return ("PASS_VERIFIED_NONTERMINAL_ROOTS" if findings else "PASS_REPLAY"), turns


def reference_rows(results, previous):
    return [row for identity, row in sorted(results.items())
            if row["split"] != "TRAIN" or identity[0] == "DIPLOBN" or identity in previous]


def classify(captured, results, previous):
    references = reference_rows(results, previous)
    reference_complete = bool(references) and all(valid_fingerprint(row) for row in references)
    short_prefixes = {
        (row["movement_frames"], row["prefixes_sha256"][-1]) for row in references
        if valid_fingerprint(row) and row["movement_frames"] < 4
    }
    raw_owners, trajectories, prefixes = defaultdict(set), defaultdict(set), defaultdict(set)
    for identity, digest in captured.items():
        raw_owners[digest].add(identity)
        row = results[identity]
        if valid_fingerprint(row):
            trajectories[row["trajectory_sha256"]].add(identity)
            if row["prefix_sha256"] is not None:
                prefixes[row["prefix_sha256"]].add(identity)
    candidates = []
    for identity, result in sorted(results.items()):
        if identity[0] != "WEBDIPLOMACY" or result["split"] != "TRAIN" or identity in previous:
            continue
        mechanics, turns = verified_turns(result.get("replay"))
        blockers = []
        fingerprinted = valid_fingerprint(result)
        if not fingerprinted:
            blockers.append("INVALID_SOURCE")
        elif result.get("prefix_sha256") is None:
            blockers.append("INSUFFICIENT_PREFIX_LENGTH")
        if raw_owners[captured[identity]] - {identity}:
            blockers.append("RAW_DUPLICATE")
        if fingerprinted:
            if trajectories.get(result["trajectory_sha256"], set()) - {identity}:
                blockers.append("TRAJECTORY_COLLISION")
            if prefixes.get(result["prefix_sha256"], set()) - {identity}:
                blockers.append("PREFIX_COLLISION")
            if any((frames, digest) in short_prefixes
                   for frames, digest in enumerate(result["prefixes_sha256"], 1)):
                blockers.append("SHORT_REFERENCE_PREFIX_COLLISION")
        if not mechanics.startswith("PASS_"):
            blockers.append(mechanics)
        if not reference_complete:
            blockers.append("INCOMPLETE_REFERENCE_FINGERPRINTS")
        candidates.append({
            "source": identity[0], "game_key": identity[1], "split": "TRAIN",
            "source_payload_sha256": captured[identity], "press_type": result.get("press_type"),
            "trajectory_sha256": result.get("trajectory_sha256"), "prefix_sha256": result.get("prefix_sha256"),
            "mechanics": mechanics, "turns": turns, "blockers": blockers,
        })
    return reference_complete, candidates


def prepare(diplobn, webdiplomacy, index, output, classpath, java="java", workers=2):
    audit.require(1 <= workers <= 4 and classpath.strip(), "Invalid worker count or classpath")
    audit.require(audit.EXPECTED_INDEX == FROZEN_INDEX, "Frozen index contracts disagree")
    index = Path(index)
    index_raw, previous = audit.read_index(index)
    paths = {"DIPLOBN": Path(diplobn).resolve(), "WEBDIPLOMACY": Path(webdiplomacy).resolve()}
    audit.require(all(path.is_file() for path in paths.values()), "Both catalog databases are required")
    audit.require(paths["DIPLOBN"] != paths["WEBDIPLOMACY"], "Catalog paths must differ")
    output = Path(output).absolute()
    audit.require(output.parent.is_dir(), "Output parent must exist")
    output.mkdir()
    with tempfile.TemporaryDirectory(prefix="v6-fingerprints-", dir=output.parent) as temporary:
        with ExitStack() as stack:
            connections, captured = {}, {}
            for source, path in paths.items():
                connection = stack.enter_context(closing(sqlite3.connect(
                    path.as_uri() + "?mode=ro", uri=True, isolation_level=None, timeout=5)))
                with closing(connection.execute("PRAGMA query_only=ON")):
                    pass
                connections[source] = connection
                captured.update(audit.capture(connection, source))
            audit.require(all(captured.get(identity) == digest for identity, digest in previous.items()),
                          "Frozen source records changed or disappeared")
            print("[V6] Fingerprinting catalog identities; held-out outputs are hashes only.", flush=True)
            results = fingerprint_catalog(captured, connections, Path(temporary), java, classpath, workers)
            complete, candidates = classify(captured, results, previous)
            semantic = {
                "schema": INDEX_SCHEMA, "complete": True, "split_seed": 7,
                "frozen_index_sha256": FROZEN_INDEX, "catalog_metadata_sha256": metadata_hash(captured),
                "held_out_payloads_opened": sum(row["split"] != "TRAIN" for row in results.values()),
                "held_out_boards_exported": 0,
                "games": [{key: value for key, value in row.items() if key not in ("replay", "press_type")}
                          for _, row in sorted(results.items())],
            }
            semantic_receipt = write_json(output / "fingerprints.json", semantic)
            admitted = []
            eligible = [row for row in candidates if not row["blockers"]]
            if eligible:
                (output / "games").mkdir()
            for row in eligible:
                key = row["game_key"]
                projection = read_projection(connections["WEBDIPLOMACY"], "WEBDIPLOMACY",
                                             key, row["source_payload_sha256"])
                audit.require(projection["split"] == audit.split("WEBDIPLOMACY", key) == "TRAIN",
                              "Held-out projection export prohibited")
                fixture = {"file": f"games/{key}.json",
                           **write_json(output / "games" / f"{key}.json", projection)}
                admitted.append({name: value for name, value in dict(row, fixture=fixture).items()
                                 if name != "blockers"})
            latest = {}
            for source, connection in connections.items():
                latest.update(audit.capture(connection, source))
            audit.require(latest == captured, "Catalog changed during preparation; use a new output for a rerun")
        audit.require(index.read_bytes() == index_raw, "Frozen game index changed during preparation")
    report = {
        "schema": ADMISSION_SCHEMA, "complete": True, "ready": bool(admitted) and complete,
        "frozen_index_sha256": FROZEN_INDEX, "catalog_metadata_sha256": metadata_hash(captured),
        "semantic_index_sha256": semantic_receipt["sha256"], "reference_fingerprints_complete": complete,
        "split_seed": 7, "press_policy": "ALL", "target_source": "FROZEN_ENGINE_SEARCH",
        "archived_order_targets": False, "terminal_value_targets": False,
        "held_out_positions_exported": 0, "positions_per_game": POSITIONS_PER_GAME,
        "selection": "UP_TO_FOUR_EVENLY_SPACED_VERIFIED_MOVEMENT_ROOTS_PER_GAME",
        "last_year": LAST_YEAR, "catalogs": {source: str(path) for source, path in paths.items()},
        "games": admitted,
        "summary": {
            "train_candidates": len(candidates), "admitted_source_games": len(admitted),
            "selected_movement_positions": sum(len(row["turns"]) for row in admitted),
            "by_press_type": dict(sorted(Counter(row["press_type"] for row in admitted).items())),
            "blockers": dict(sorted(Counter(reason for row in candidates for reason in row["blockers"]).items())),
            "unfingerprinted_references": [
                {"source": row["source"], "game_key": row["game_key"], "split": row["split"],
                 "status": row["status"], "movement_frames": row.get("movement_frames")}
                for row in reference_rows(results, previous) if not valid_fingerprint(row)
            ],
            "short_references": [
                {"source": row["source"], "game_key": row["game_key"], "split": row["split"],
                 "status": row["status"], "movement_frames": row["movement_frames"]}
                for row in reference_rows(results, previous)
                if valid_fingerprint(row) and row["movement_frames"] < 4
            ],
        },
    }
    if report["ready"]:
        check_admission(report)
    write_json(output / "candidates.json", {"schema": ADMISSION_SCHEMA, "games": candidates})
    write_json(output / "admission.json", report)
    print(json.dumps(report["summary"], indent=2))
    print(f"Admission: {output / 'admission.json'}")
    print("Preparation complete. No model fitting, archived-order labels, or value targets.")
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--diplobn", type=Path, default=Path("data/diplobn-catalog.sqlite"))
    parser.add_argument("--webdiplomacy", type=Path, default=Path("data/webdiplomacy-catalog.sqlite"))
    parser.add_argument("--index", type=Path, default=Path("data/training-movement-v4/games.jsonl"))
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--classpath", required=True)
    parser.add_argument("--java", default="java")
    parser.add_argument("--workers", type=audit.positive_workers, default=min(2, os.cpu_count() or 1))
    args = parser.parse_args(argv)
    result = prepare(args.diplobn, args.webdiplomacy, args.index, args.output, args.classpath,
                     args.java, args.workers)
    return 0 if result["ready"] else 2


if __name__ == "__main__":
    raise SystemExit(main())
