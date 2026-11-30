"""Read-only, full-catalog diagnostics for webDiplomacy training candidates."""

import argparse
from collections import Counter, defaultdict
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
from contextlib import ExitStack, closing
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import subprocess
from tempfile import TemporaryDirectory
import uuid


EXPECTED_INDEX = "45107d9f1ebe78f4572deef3504f88f24057a362cfab94421542b429eb0454cc"
SPLIT_SEED = 7
SPLITS = ("TRAIN", "VALIDATION", "TEST")
SOURCES = ("DIPLOBN", "WEBDIPLOMACY")
MAX_PAYLOAD_BYTES = 16 * 1024 * 1024
MAX_REQUEST_LINE_BYTES = 16 * 1024 * 1024
JAVA_BATCH_SIZE = 1000

HEADER = {"schema": int, "gameID": int, "file": str, "version": str}
GAME = dict(HEADER, turn=int, phase=str, gameOver=str, pressType=str,
            playerTypes=str, isSandbox=bool)
UNIT = {"countryID": int, "type": str, "terrID": int, "retreating": bool}
CENTER = {"terrID": int, "countryID": int}
ORDER = {
    "countryID": int, "terrID": (int, type(None)), "unitType": (str, type(None)), "type": str,
    "toTerrID": (int, type(None)), "fromTerrID": (int, type(None)), "viaConvoy": bool,
    "success": bool, "dislodged": bool,
}
TERRITORY = {
    "id": int, "name": str, "type": str, "supply": bool, "homeCountryID": (int, type(None)),
    "coast": str, "coastParentID": int,
}
CANDIDATE_GATES = (
    "fixed_split",
    "baseline_integrity",
    "raw_payload_uniqueness",
    "payload_receipt",
    "embedded_document_integrity",
    "webdip_game_header",
    "source_selection",
    "source_projection",
    "engine_fingerprint",
    "train_semantic_clearance",
    "replay",
    "no_press_policy",
    "heldout_semantic_clearance",
    "human_only_provenance",
    "submitted_order_provenance",
    "terminal_value_provenance",
)


class AuditError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise AuditError(message)


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def compact_json(value):
    return json.dumps(value, separators=(",", ":"), ensure_ascii=True, allow_nan=False)


def split(source, key):
    digest = sha(f"{SPLIT_SEED}\n{source}\n{key}".encode("utf-8"))
    bucket = int(digest[:16], 16) % 100
    return "TRAIN" if bucket < 80 else "VALIDATION" if bucket < 90 else "TEST"


def valid_hash(value):
    if not isinstance(value, str) or len(value) != 64:
        return False
    return all(char in "0123456789abcdef" for char in value)


def object_json(raw, context):
    try:
        result = json.loads(raw)
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise AuditError(f"Invalid JSON for {context}: {error}") from error
    require(isinstance(result, dict), f"Expected a JSON object for {context}")
    return result


def fields(value, shape, context):
    require(isinstance(value, dict), f"Expected an object: {context}")
    result = {}
    for name, expected in shape.items():
        types = expected if isinstance(expected, tuple) else (expected,)
        require(name in value and type(value[name]) in types, f"Unexpected field type: {context}.{name}")
        result[name] = value[name]
    return result


def rows(value, shape, context):
    require(isinstance(value, list), f"Expected an array: {context}")
    return [fields(row, shape, f"{context}[{index}]") for index, row in enumerate(value)]


def query(connection, sql, parameters=()):
    with closing(connection.execute(sql, parameters)) as cursor:
        return cursor.fetchall()


def capture(connection, expected_source):
    captured = {}
    for source, key, fingerprint in query(connection, """
        SELECT source_type, external_key, source_payload_sha256
        FROM catalog_game ORDER BY source_type, external_key
    """):
        require(source == expected_source,
                f"Unexpected source in {expected_source} catalog: {source}")
        require(isinstance(key, str) and key.strip(),
                f"Invalid {source} game key")
        require(valid_hash(fingerprint),
                f"Invalid payload receipt for {source}/{key}")
        identity = (source, key)
        require(identity not in captured, f"Duplicate catalog identity: {source}/{key}")
        captured[identity] = fingerprint
    return captured


def read_index(path):
    raw = path.read_bytes()
    require(sha(raw) == EXPECTED_INDEX, "Frozen game index differs from its reviewed receipt")
    previous = {}
    for number, line in enumerate(raw.splitlines(), 1):
        row = object_json(line, f"frozen game index line {number}")
        source, key = row.get("source"), row.get("game_key")
        require(source in SOURCES and isinstance(key, str) and key.strip(),
                f"Invalid frozen game identity on line {number}")
        require(valid_hash(row.get("payload_sha256")),
                f"Invalid frozen payload receipt on line {number}")
        require(row.get("split") == split(source, key),
                f"Frozen split differs for {source}/{key}")
        identity = (source, key)
        require(identity not in previous, f"Duplicate frozen identity: {source}/{key}")
        previous[identity] = row["payload_sha256"]
    require(previous, "Frozen game index is empty")
    return raw, previous


def new_webdiplomacy_population(current, previous):
    return [
        {
            "source": source,
            "game_key": key,
            "source_payload_sha256": fingerprint,
            "split": split(source, key),
        }
        for (source, key), fingerprint in sorted(current.items())
        if source == "WEBDIPLOMACY" and (source, key) not in previous
    ]


def train_reference_population(previous, current):
    references = {
        identity: {
            "source": identity[0],
            "game_key": identity[1],
            "source_payload_sha256": fingerprint,
            "split": "TRAIN",
        }
        for identity, fingerprint in previous.items()
        if split(*identity) == "TRAIN"
    }
    for identity, fingerprint in current.items():
        source, key = identity
        if source == "DIPLOBN" and identity not in previous and split(source, key) == "TRAIN":
            references[identity] = {
                "source": source,
                "game_key": key,
                "source_payload_sha256": fingerprint,
                "split": "TRAIN",
            }
    return [references[identity] for identity in sorted(references)]


def no_press_status(metadata):
    if not metadata or metadata.get("press_type_status") != "LITERAL":
        return "BLOCKED_PRESS_TYPE_UNAVAILABLE"
    if metadata.get("press_type") == "NoPress":
        return "PASS_EXACT_NOPRESS"
    return "OUTSIDE_NO_PRESS_POLICY"


def source_selection_failures(game):
    selection = game.get("variant")
    return [
        name for name, passed in (
            ("classic_variant", isinstance(selection, dict)
             and type(selection.get("id")) is int and selection.get("id") == 1
             and selection.get("name") == "Classic"),
            ("finished", game.get("phase") == "Finished"
             and game.get("gameOver") in ("Won", "Drawn")),
            ("members", game.get("playerTypes") == "Members"),
            ("not_sandbox", game.get("isSandbox") is False),
        ) if not passed
    ]


def project_webdiplomacy(payload, key, source_hash):
    metadata = {
        "press_type": None,
        "press_type_status": "NOT_EVALUATED",
        "game_phase": None,
        "game_over": None,
        "variant_id": None,
        "variant_name": None,
        "player_types": None,
        "is_sandbox": None,
        "history_phase_count": None,
        "source_order_rows": None,
        "archived_orders_by_phase": None,
        "human_only_verified": False,
        "order_submission_status": "UNKNOWN",
    }
    gates = {
        "embedded_document_integrity": "NOT_EVALUATED",
        "webdip_game_header": "NOT_EVALUATED",
        "source_selection": "NOT_EVALUATED",
        "source_projection": "NOT_EVALUATED",
    }
    try:
        envelope = object_json(payload, f"WEBDIPLOMACY/{key}")
        require(envelope.get("schema") == "jreferee-webdiplomacy-raw-v1"
                and type(envelope.get("gameID")) is int
                and str(envelope["gameID"]) == key,
                f"Unexpected webDiplomacy envelope for {key}")
        documents = {}
        document_hashes = {}
        for name in ("game", "history", "variant"):
            part = envelope.get(name)
            require(isinstance(part, dict) and isinstance(part.get("json"), str)
                    and valid_hash(part.get("sha256")),
                    f"Missing or malformed embedded {name} document for {key}")
            require(sha(part["json"].encode("utf-8")) == part["sha256"],
                    f"Embedded {name} checksum differs for {key}")
            documents[name] = object_json(part["json"], f"{key}/{name}")
            document_hashes[name] = part["sha256"]
        gates["embedded_document_integrity"] = "PASS"
    except AuditError as error:
        gates["embedded_document_integrity"] = "BLOCKED_INVALID_ENVELOPE"
        return None, metadata, gates, str(error)

    game = documents["game"]
    press = game.get("pressType")
    if isinstance(press, str) and press.strip():
        metadata["press_type_status"] = "LITERAL"
        metadata["press_type"] = press if len(press) <= 128 else None
        if len(press) > 128:
            metadata["press_type_status"] = "OVERSIZED"
    elif press is None:
        metadata["press_type_status"] = "MISSING"
    else:
        metadata["press_type_status"] = "MALFORMED"

    metadata["game_phase"] = game.get("phase") if isinstance(game.get("phase"), str) else None
    metadata["game_over"] = game.get("gameOver") if isinstance(game.get("gameOver"), str) else None
    metadata["player_types"] = game.get("playerTypes") if isinstance(game.get("playerTypes"), str) else None
    metadata["is_sandbox"] = game.get("isSandbox") if type(game.get("isSandbox")) is bool else None
    game_variant = game.get("variant")
    if isinstance(game_variant, dict):
        metadata["variant_id"] = game_variant.get("id") if type(game_variant.get("id")) is int else None
        metadata["variant_name"] = game_variant.get("name") if isinstance(game_variant.get("name"), str) else None
    phases = documents["history"].get("phases")
    if isinstance(phases, list):
        metadata["history_phase_count"] = len(phases)
        if all(isinstance(phase, dict) and isinstance(phase.get("orders"), list) for phase in phases):
            metadata["source_order_rows"] = sum(len(phase["orders"]) for phase in phases)
            metadata["archived_orders_by_phase"] = [
                {
                    "turn": phase.get("turn") if type(phase.get("turn")) is int else None,
                    "phase": phase.get("phase") if isinstance(phase.get("phase"), str) else None,
                    "order_rows": len(phase["orders"]),
                    "hold_rows": sum(
                        1 for order in phase["orders"]
                        if isinstance(order, dict) and order.get("type") == "Hold"
                    ),
                    "non_hold_rows": sum(
                        1 for order in phase["orders"]
                        if isinstance(order, dict) and order.get("type") != "Hold"
                    ),
                    "submission_status": "UNKNOWN",
                }
                for phase in phases
            ]

    try:
        game_header = fields(game, GAME, f"{key}/game")
        require(game_header["schema"] == 1 and game_header["gameID"] == int(key)
                and game_header["file"] == "game",
                f"Unexpected game header for {key}")
        gates["webdip_game_header"] = "PASS"
    except (AuditError, ValueError) as error:
        gates["webdip_game_header"] = "BLOCKED_GAME_HEADER"
        gates["source_selection"] = "NOT_EVALUATED"
        return None, metadata, gates, str(error)

    failures = source_selection_failures(game)
    if failures:
        gates["source_selection"] = "BLOCKED_SOURCE_SELECTION"
        return None, metadata, gates, "Source selection checks failed: " + ", ".join(failures)
    gates["source_selection"] = "PASS"

    try:
        game_header["variant"] = fields(game.get("variant"),
                                         {"id": int, "name": str, "version": str},
                                         f"{key}/game.variant")
        history = fields(documents["history"], HEADER, f"{key}/history")
        require(history["schema"] == 1 and history["gameID"] == int(key)
                and history["file"] == "history",
                f"Unexpected history header for {key}")
        raw_phases = documents["history"].get("phases")
        require(isinstance(raw_phases, list) and len(raw_phases) >= 2,
                f"Missing history phases for {key}")
        history["phases"] = []
        for index, phase in enumerate(raw_phases):
            context = f"{key}/history.phases[{index}]"
            kept = fields(phase, {"turn": int, "phase": str}, context)
            for name, shape in (("units", UNIT), ("centers", CENTER), ("orders", ORDER)):
                kept[name] = rows(phase.get(name), shape, context + "." + name)
            history["phases"].append(kept)

        original_variant = documents["variant"]
        variant = fields(original_variant, {
            "schema": int, "variantID": int, "mapID": int, "name": str,
            "supplyCenterCount": int, "supplyCenterTarget": int,
        }, f"{key}/variant")
        require((variant["schema"], variant["variantID"], variant["mapID"], variant["name"],
                 variant["supplyCenterCount"], variant["supplyCenterTarget"])
                == (1, 1, 1, "Classic", 34, 18),
                f"Unexpected variant header for {key}")
        variant["countries"] = rows(original_variant.get("countries"),
                                    {"countryID": int, "name": str}, f"{key}/variant.countries")
        require(len(variant["countries"]) == 7, f"Expected seven Classic countries for {key}")
        raw_territories = original_variant.get("territories")
        require(isinstance(raw_territories, list) and raw_territories,
                f"Missing variant territories for {key}")
        variant["territories"] = []
        for index, territory in enumerate(raw_territories):
            context = f"{key}/variant.territories[{index}]"
            kept = fields(territory, TERRITORY, context)
            for name in ("borders", "coastalBorders"):
                kept[name] = rows(territory.get(name), {"id": int, "army": bool, "fleet": bool},
                                  context + "." + name)
            variant["territories"].append(kept)
        if "rules" in original_variant:
            variant["rules"] = fields(original_variant["rules"], {"buildAnywhere": bool},
                                      f"{key}/variant.rules")
        gates["source_projection"] = "PASS"
    except AuditError as error:
        gates["source_projection"] = "BLOCKED_PROJECTION_SCHEMA"
        return None, metadata, gates, str(error)

    projection = {
        "schema": "jreferee-webdiplomacy-mechanics-fixture-v1",
        "source": "WEBDIPLOMACY",
        "game_key": key,
        "split": "TRAIN",
        "source_payload_sha256": source_hash,
        "source_document_sha256": document_hashes,
        "game": game_header,
        "history": history,
        "variant": variant,
    }
    return projection, metadata, gates, None


def project_diplobn(payload, key):
    game = object_json(payload, f"DIPLOBN/{key}")
    phases = game.get("GamePhases")
    require(isinstance(phases, list) and phases, f"Missing DiploBN GamePhases for {key}")
    kept = []
    for index, phase in enumerate(phases):
        kept.append(fields(phase, {
            "Phase": int, "Status": str, "Units": dict, "SupplyCenters": dict,
        }, f"DIPLOBN/{key}/GamePhases[{index}]"))
    return {"GamePhases": kept}


def candidate_record(entry, raw_owners, previous, baseline_ok):
    identity = (entry["source"], entry["game_key"])
    matches = sorted(raw_owners[entry["source_payload_sha256"]] - {identity})
    raw_collisions = [
        {
            "source": source,
            "game_key": key,
            "split": split(source, key),
            "in_frozen_index": (source, key) in previous,
        }
        for source, key in matches
    ]
    return {
        **entry,
        "raw_collisions": raw_collisions,
        "source_metadata": None,
        "fingerprint": None,
        "replay_report": None,
        "payload_read": False,
        "errors": [],
        "admitted": False,
        "gates": {
            "fixed_split": "PASS",
            "baseline_integrity": "PASS" if baseline_ok else "BLOCKED_CATALOG_DIFFERS",
            "raw_payload_uniqueness": "PASS" if not raw_collisions else "BLOCKED_EXACT_RAW_DUPLICATE",
            "payload_receipt": "NOT_EVALUATED",
            "embedded_document_integrity": "NOT_EVALUATED",
            "webdip_game_header": "NOT_EVALUATED",
            "source_selection": "NOT_EVALUATED",
            "source_projection": "NOT_EVALUATED",
            "engine_fingerprint": "NOT_EVALUATED",
            "train_semantic_clearance": "NOT_EVALUATED",
            "replay": "NOT_EVALUATED",
            "no_press_policy": "NOT_EVALUATED",
            "heldout_semantic_clearance": "BLOCKED_MISSING_FINGERPRINTS",
            "human_only_provenance": "UNVERIFIED",
            "submitted_order_provenance": "UNKNOWN",
            "terminal_value_provenance": "UNVERIFIED",
        },
    }


def reference_record(entry, baseline_ok):
    return {
        **entry,
        "source_metadata": None,
        "fingerprint": None,
        "payload_read": False,
        "errors": [],
        "gates": {
            "fixed_split": "PASS",
            "baseline_integrity": "PASS" if baseline_ok else "BLOCKED_CATALOG_DIFFERS",
            "payload_receipt": "NOT_EVALUATED",
            "embedded_document_integrity": "NOT_EVALUATED",
            "webdip_game_header": "NOT_EVALUATED",
            "source_selection": "NOT_EVALUATED",
            "source_projection": "NOT_EVALUATED",
            "engine_fingerprint": "NOT_EVALUATED",
        },
    }


def prepare_request(row, connection, is_candidate):
    source, key = row["source"], row["game_key"]
    require(split(source, key) == "TRAIN", f"Held-out payload read prohibited: {source}/{key}")
    if is_candidate and row["gates"]["raw_payload_uniqueness"] != "PASS":
        return None

    found = query(connection, """
        SELECT source_payload, source_payload_sha256 FROM catalog_game
        WHERE source_type=? AND external_key=?
    """, (source, key))
    if len(found) != 1 or found[0][1] != row["source_payload_sha256"]:
        row["gates"]["payload_receipt"] = "BLOCKED_CATALOG_ENTRY_CHANGED"
        row["errors"].append("Catalog entry changed after the read-only metadata capture")
        return None

    payload = found[0][0]
    if not isinstance(payload, str):
        row["gates"]["payload_receipt"] = "BLOCKED_PAYLOAD_TYPE"
        row["errors"].append("Catalog source payload is not UTF-8 text")
        return None
    raw = payload.encode("utf-8")
    row["payload_read"] = True
    if len(raw) > MAX_PAYLOAD_BYTES:
        row["gates"]["payload_receipt"] = "BLOCKED_PAYLOAD_SIZE"
        row["errors"].append(f"TRAIN payload exceeds {MAX_PAYLOAD_BYTES} bytes")
        return None
    if sha(raw) != row["source_payload_sha256"]:
        row["gates"]["payload_receipt"] = "BLOCKED_PAYLOAD_HASH_MISMATCH"
        row["errors"].append("Raw source payload checksum differs from the catalog receipt")
        return None
    row["gates"]["payload_receipt"] = "PASS"

    if source == "WEBDIPLOMACY":
        projection, metadata, gates, error = project_webdiplomacy(
            payload, key, row["source_payload_sha256"])
        row["source_metadata"] = metadata
        row["gates"].update(gates)
        row["gates"]["no_press_policy"] = no_press_status(metadata)
        if error is not None:
            row["errors"].append(error)
        if projection is None:
            return None
    else:
        try:
            projection = project_diplobn(payload, key)
            row["gates"]["source_projection"] = "PASS"
        except AuditError as error:
            row["gates"]["source_projection"] = "BLOCKED_PROJECTION_SCHEMA"
            row["errors"].append(str(error))
            return None

    content = compact_json(projection)
    request = {
        "source": source,
        "game_key": key,
        "source_payload_sha256": row["source_payload_sha256"],
        "content_sha256": sha(content.encode("utf-8")),
        "content": content,
    }
    if len(compact_json(request).encode("utf-8")) > MAX_REQUEST_LINE_BYTES:
        row["gates"]["source_projection"] = "BLOCKED_REQUEST_SIZE"
        row["errors"].append(f"Projection request exceeds {MAX_REQUEST_LINE_BYTES} bytes")
        return None
    return request


def _execute_java_batch(request_path, output_path, expected, java, classpath):
    subprocess.run(
        [java, "-Xmx1g", "-cp", classpath, "_app.TrainingSourcePilotApp",
         str(request_path), str(output_path)],
        check=True,
        timeout=1800,
    )
    require(output_path.is_file(), f"Java pilot did not create its result file: {output_path.name}")
    results = {}
    for number, line in enumerate(output_path.read_bytes().splitlines(), 1):
        result = object_json(line, f"Java result {number}")
        identity = (result.get("source"), result.get("game_key"))
        require(identity in expected, f"Unexpected Java result identity: {identity}")
        receipt = expected[identity]
        require(result.get("source_payload_sha256") == receipt["source_payload_sha256"]
                and result.get("content_sha256") == receipt["content_sha256"],
                f"Java result receipt differs for {identity[0]}/{identity[1]}")
        require(result.get("status") in ("FINGERPRINTED", "INVALID_SOURCE"),
                f"Unexpected Java result status for {identity[0]}/{identity[1]}")
        require(identity not in results, f"Duplicate Java result: {identity[0]}/{identity[1]}")
        results[identity] = result
    require(set(results) == set(expected), "Java result set is incomplete")
    return results


def run_java_batches(requests, directory, java, classpath, workers):
    results = {}
    pending = {}
    seen_requests = set()
    batch_number = 0
    batch_count = 0
    stream = None
    request_path = None
    output_path = None
    expected = {}
    executor = ThreadPoolExecutor(max_workers=workers)

    def drain_one():
        nonlocal pending
        done, _ = wait(pending, return_when=FIRST_COMPLETED)
        for future in done:
            batch_results = future.result()
            for identity, result in batch_results.items():
                require(identity not in results, f"Duplicate Java result across batches: {identity}")
                results[identity] = result
            del pending[future]

    def submit_batch():
        nonlocal batch_number, batch_count, stream, request_path, output_path, expected
        if stream is None:
            return
        stream.close()
        future = executor.submit(
            _execute_java_batch, request_path, output_path, expected, java, classpath)
        pending[future] = (request_path, output_path)
        batch_number += 1
        batch_count += 1
        stream = None
        request_path = None
        output_path = None
        expected = {}
        while len(pending) >= workers:
            drain_one()

    try:
        for request in requests:
            identity = (request["source"], request["game_key"])
            require(identity not in seen_requests,
                    f"Duplicate Java request: {identity[0]}/{identity[1]}")
            seen_requests.add(identity)
            line = compact_json(request)
            require(len(line.encode("utf-8")) <= MAX_REQUEST_LINE_BYTES,
                    f"Projection exceeds {MAX_REQUEST_LINE_BYTES} bytes for {identity[0]}/{identity[1]}")
            if stream is None:
                request_path = directory / f"batch-{batch_number:05d}.requests.jsonl"
                output_path = directory / f"batch-{batch_number:05d}.results.jsonl"
                stream = request_path.open("x", encoding="utf-8", newline="\n")
            stream.write(line + "\n")
            expected[identity] = {
                "source_payload_sha256": request["source_payload_sha256"],
                "content_sha256": request["content_sha256"],
            }
            if len(expected) >= JAVA_BATCH_SIZE:
                submit_batch()
        submit_batch()
        while pending:
            drain_one()
    finally:
        if stream is not None:
            stream.close()
        executor.shutdown(wait=True)
    return results, batch_count, min(workers, batch_count) if batch_count else 0


def attach_engine_results(rows, results):
    for row in rows:
        identity = (row["source"], row["game_key"])
        result = results.get(identity)
        if result is None:
            continue
        row["fingerprint"] = {
            "status": result["status"],
            "movement_frames": result.get("movement_frames"),
            "trajectory_sha256": result.get("trajectory_sha256"),
            "prefix_sha256": result.get("prefix_sha256"),
            "detail": result.get("detail"),
        }
        if row["source"] == "WEBDIPLOMACY":
            row["replay_report"] = result.get("replay")
        row["gates"]["engine_fingerprint"] = (
            "PASS" if result["status"] == "FINGERPRINTED" else "BLOCKED_INVALID_SOURCE"
        )
        if row["source"] == "WEBDIPLOMACY" and result["status"] == "FINGERPRINTED":
            row["gates"]["replay"] = replay_status(result.get("replay"))


def replay_status(replay):
    if not isinstance(replay, dict):
        return "BLOCKED_REPLAY_UNAVAILABLE"
    findings = replay.get("findings")
    counts = replay.get("counts")
    if not isinstance(findings, list) or not isinstance(counts, dict):
        return "BLOCKED_REPLAY_REPORT_MALFORMED"
    roots = counts.get("movement_roots")
    resolved = counts.get("movements_resolved")
    if not isinstance(roots, int) or not isinstance(resolved, int) or roots < 1:
        return "BLOCKED_REPLAY_INCOMPLETE"
    if findings:
        return "REVIEW_REPLAY_FINDINGS"
    if resolved != roots:
        return "BLOCKED_REPLAY_INCOMPLETE"
    return "PASS_EVALUATED_REPLAY"


def semantic_clearance(identity, candidate_fingerprint, fingerprinted_rows, references_complete):
    if (
        not isinstance(candidate_fingerprint, dict)
        or candidate_fingerprint.get("status") != "FINGERPRINTED"
    ):
        return "BLOCKED_NO_CANDIDATE_FINGERPRINT", [], []
    trajectory = candidate_fingerprint.get("trajectory_sha256")
    prefix = candidate_fingerprint.get("prefix_sha256")
    trajectory_collisions = []
    prefix_collisions = []
    for row in fingerprinted_rows:
        if (row["source"], row["game_key"]) == identity:
            continue
        fingerprint = row.get("fingerprint")
        if not isinstance(fingerprint, dict) or fingerprint.get("status") != "FINGERPRINTED":
            continue
        other = {"source": row["source"], "game_key": row["game_key"]}
        if trajectory is not None and fingerprint.get("trajectory_sha256") == trajectory:
            trajectory_collisions.append(other)
        if prefix is not None and fingerprint.get("prefix_sha256") == prefix:
            prefix_collisions.append(other)
    if trajectory_collisions:
        status = "BLOCKED_TRAIN_TRAJECTORY_COLLISION"
    elif prefix_collisions:
        status = "BLOCKED_TRAIN_PREFIX_COLLISION"
    elif prefix is None:
        status = "BLOCKED_INSUFFICIENT_PREFIX_LENGTH"
    elif not references_complete:
        status = "BLOCKED_INCOMPLETE_TRAIN_REFERENCES"
    else:
        status = "PASS_TRAIN_SCOPE"
    return status, trajectory_collisions, prefix_collisions


def count_gate_statuses(rows, gates):
    return {
        gate: dict(sorted(Counter(row["gates"].get(gate, "NOT_EVALUATED") for row in rows).items()))
        for gate in gates
    }


def classify_candidates(candidates, references):
    references_complete = bool(references) and all(
        row.get("fingerprint", {}).get("status") == "FINGERPRINTED"
        and row.get("fingerprint", {}).get("prefix_sha256") is not None
        for row in references
    )
    fingerprinted_rows = [
        row for row in references + candidates
        if isinstance(row.get("fingerprint"), dict)
        and row["fingerprint"].get("status") == "FINGERPRINTED"
    ]
    for candidate in candidates:
        identity = (candidate["source"], candidate["game_key"])
        if candidate["gates"]["raw_payload_uniqueness"] != "PASS":
            candidate["gates"]["train_semantic_clearance"] = "NOT_EVALUATED_RAW_DUPLICATE"
            candidate["trajectory_collisions"] = []
            candidate["prefix_collisions"] = []
        else:
            status, trajectories, prefixes = semantic_clearance(
                identity, candidate.get("fingerprint"), fingerprinted_rows, references_complete)
            candidate["gates"]["train_semantic_clearance"] = status
            candidate["trajectory_collisions"] = trajectories
            candidate["prefix_collisions"] = prefixes
        candidate["admission_blockers"] = [
            f"{gate}:{status}"
            for gate, status in candidate["gates"].items()
            if status.startswith("BLOCKED")
            or status.startswith("REVIEW")
            or status in ("UNVERIFIED", "UNKNOWN", "OUTSIDE_NO_PRESS_POLICY")
        ]
    return references_complete


def audit(diplobn_path, webdiplomacy_path, index_path, classpath, output,
          java="java", workers=2):
    require(isinstance(classpath, str) and classpath.strip(), "A Java classpath is required")
    require(1 <= workers <= 4, "Workers must be between 1 and 4")
    require(output.parent.is_dir(), f"Output parent does not exist: {output.parent}")
    require(not output.exists() and not output.is_symlink(), f"Output already exists: {output}")

    index_raw, previous = read_index(index_path)
    input_paths = {
        "DIPLOBN": Path(diplobn_path),
        "WEBDIPLOMACY": Path(webdiplomacy_path),
    }
    require(set(input_paths) == set(SOURCES), "Both source catalogs are required")
    resolved_paths = {source: path.resolve() for source, path in input_paths.items()}
    for source, path in resolved_paths.items():
        require(path.is_file(), f"Catalog database is missing: {path}")
    require(not resolved_paths["DIPLOBN"].samefile(resolved_paths["WEBDIPLOMACY"]),
            "Source catalog paths refer to the same database")

    connections = {}
    catalog_snapshots = {}
    captured_by_source = {}
    candidates = []
    references = []
    java_results = {}
    batch_count = 0
    java_worker_limit = 0

    with TemporaryDirectory(prefix="webdiplomacy-full-audit-", dir=output.parent) as temp_name:
        temporary = Path(temp_name)
        with ExitStack() as stack:
            for source in SOURCES:
                connection = stack.enter_context(closing(sqlite3.connect(
                    resolved_paths[source].as_uri() + "?mode=ro",
                    uri=True, isolation_level=None, timeout=5)))
                connection.execute("PRAGMA query_only=ON")
                connections[source] = connection
                print(f"[AUDIT] Capturing {source} catalog metadata", flush=True)
                captured_by_source[source] = capture(connection, source)
                captured_rows = [
                    [source_name, key, fingerprint]
                    for (source_name, key), fingerprint in sorted(captured_by_source[source].items())
                ]
                catalog_snapshots[source] = {
                    "database_name": resolved_paths[source].name,
                    "captured_games": len(captured_rows),
                    "captured_at_utc": datetime.now(timezone.utc).isoformat(),
                    "metadata_sha256": sha(compact_json(captured_rows).encode("utf-8")),
                }

            current = {}
            for source in SOURCES:
                overlap = set(current).intersection(captured_by_source[source])
                require(not overlap, f"Catalog identities overlap unexpectedly: {sorted(overlap)[:1]}")
                current.update(captured_by_source[source])

            missing = [
                {"source": source, "game_key": key}
                for source, key in sorted(previous)
                if (source, key) not in current
            ]
            changed = [
                {"source": source, "game_key": key}
                for (source, key), fingerprint in sorted(previous.items())
                if (source, key) in current and current[(source, key)] != fingerprint
            ]
            baseline_ok = not missing and not changed

            raw_owners = defaultdict(set)
            for identity, fingerprint in current.items():
                raw_owners[fingerprint].add(identity)

            all_webdip_new = new_webdiplomacy_population(current, previous)
            train_candidates = [row for row in all_webdip_new if row["split"] == "TRAIN"]
            candidates = [
                candidate_record(row, raw_owners, previous, baseline_ok)
                for row in train_candidates
            ]
            references = [
                reference_record(row, baseline_ok)
                for row in train_reference_population(previous, current)
            ]

            if baseline_ok:
                def requests():
                    for row in references:
                        request = prepare_request(row, connections[row["source"]], False)
                        if request is not None:
                            yield request
                    for row in candidates:
                        request = prepare_request(row, connections[row["source"]], True)
                        if request is not None:
                            yield request

                java_results, batch_count, java_worker_limit = run_java_batches(
                    requests(), temporary, java, classpath, workers)
                attach_engine_results(references + candidates, java_results)

            latest = {}
            for source in SOURCES:
                latest_source = capture(connections[source], source)
                original_source = captured_by_source[source]
                require(all(latest_source.get(identity) == fingerprint
                            for identity, fingerprint in original_source.items()),
                        f"Captured {source} entries changed or disappeared during the audit")
                latest.update(latest_source)
                catalog_snapshots[source]["later_imports_not_included"] = (
                    len(latest_source) - len(original_source)
                )

        require(index_path.read_bytes() == index_raw, "Frozen game index changed during the audit")

    references_complete = classify_candidates(candidates, references)
    later_imports = sum(
        snapshot.get("later_imports_not_included", 0)
        for snapshot in catalog_snapshots.values()
    )

    catalog_split_counts = {
        source: {
            split_name: sum(1 for (entry_source, key) in current
                            if entry_source == source and split(source, key) == split_name)
            for split_name in SPLITS
        }
        for source in SOURCES
    }
    new_split_counts = {
        source: {
            split_name: sum(1 for (entry_source, key) in current
                            if entry_source == source and (entry_source, key) not in previous
                            and split(source, key) == split_name)
            for split_name in SPLITS
        }
        for source in SOURCES
    }
    all_webdip_split_counts = {
        split_name: sum(1 for row in all_webdip_new if row["split"] == split_name)
        for split_name in SPLITS
    }
    blocker_counts = Counter(
        blocker for candidate in candidates for blocker in candidate.get("admission_blockers", [])
    )
    press_counts = Counter()
    for candidate in candidates:
        metadata = candidate.get("source_metadata")
        if isinstance(metadata, dict):
            status = metadata.get("press_type_status", "UNKNOWN")
            label = metadata.get("press_type") if metadata.get("press_type_status") == "LITERAL" else None
            press_counts[(status, label)] += 1
        else:
            press_counts[("NOT_EVALUATED", None)] += 1

    payload_reads = {
        source: sum(1 for row in references + candidates
                    if row["source"] == source and row.get("payload_read"))
        for source in SOURCES
    }
    replay_clear = sum(
        candidate["gates"]["replay"] == "PASS_EVALUATED_REPLAY"
        for candidate in candidates
    )
    report = {
        "schema": "jreferee-webdiplomacy-full-catalog-audit-v1",
        "complete": True,
        "full_train_audit_performed": baseline_ok,
        "review_required": True,
        "admission_performed": False,
        "training_export_performed": False,
        "model_changed": False,
        "split_seed": SPLIT_SEED,
        "split_rule": "SHA-256 of split_seed, source and game_key; fixed TRAIN/VALIDATION/TEST thresholds 80/10/10",
        "frozen_index_sha256": sha(index_raw),
        "frozen_index_games": len(previous),
        "frozen_index_games_by_split": {
            split_name: sum(1 for identity in previous if split(*identity) == split_name)
            for split_name in SPLITS
        },
        "baseline_unchanged": baseline_ok,
        "previous_games_missing": missing,
        "previous_payload_receipts_changed": changed,
        "catalogs": catalog_snapshots,
        "catalog_games_by_source_and_split": catalog_split_counts,
        "new_games_by_source_and_split": new_split_counts,
        "webdiplomacy_candidate_selection": (
            "Every WEBDIPLOMACY identity absent from the frozen index and assigned TRAIN "
            "by the existing source/key split; no per-label cap, no replacement, no outcome-based selection."
        ),
        "new_webdiplomacy_games_by_split": all_webdip_split_counts,
        "candidate_games": len(candidates),
        "train_reference_games": len(references),
        "train_reference_fingerprints_complete": references_complete,
        "held_out_semantic_clearance": "BLOCKED_MISSING_FINGERPRINTS",
        "held_out_payloads_opened": 0,
        "metadata_rechecked": True,
        "later_imports_not_included": later_imports,
        "rerun_recommended": later_imports > 0,
        "candidate_gate_counts": count_gate_statuses(candidates, CANDIDATE_GATES),
        "admission_blocker_counts": dict(sorted(blocker_counts.items())),
        "press_type_counts": [
            {"status": status, "label": label, "games": count}
            for (status, label), count in sorted(
                press_counts.items(), key=lambda item: (item[0][0], item[0][1] or ""))
        ],
        "replay_clear_candidates": replay_clear,
        "human_only_verified": False,
        "default_order_status": "UNKNOWN",
        "payload_reads_by_source": payload_reads,
        "java_batches": batch_count,
        "java_workers_requested": workers,
        "java_workers_limit": java_worker_limit,
        "gpu_used": False,
        "gpu_reason": "This audit performs deterministic parsing, fingerprinting and replay; no model fitting occurs.",
        "references": [
            {
                "source": row["source"],
                "game_key": row["game_key"],
                "source_payload_sha256": row["source_payload_sha256"],
                "fingerprint": row.get("fingerprint"),
                "gates": row["gates"],
                "errors": row["errors"],
            }
            for row in references
        ],
        "candidates": candidates,
        "limits": [
            "Only fixed-split TRAIN payloads are opened. VALIDATION and TEST payloads are never read.",
            "Exact raw-hash screening uses catalog metadata from all splits; no held-out semantic payloads are opened.",
            "No held-out semantic-fingerprint reference was supplied, so semantic held-out clearance remains blocked.",
            "playerTypes=Members does not prove human-only participation.",
            "Source order rows do not distinguish submitted orders from default Holds; order provenance remains unknown.",
            "A source Hold may be inserted for every unit and incomplete orders normalized to Hold at adjudication.",
            "Finished ownership is not an independently verified terminal value label.",
            "A no-press policy subset requires exact pressType=NoPress; other literal labels are reported separately.",
            "Replay-clear status applies only to evaluated mechanics and does not authorize training admission.",
            "Catalogs are opened read-only. No payload, index, cache, model or training export is modified.",
        ],
    }

    created = False
    try:
        with output.open("x", encoding="utf-8", newline="\n") as stream:
            created = True
            json.dump(report, stream, indent=2, allow_nan=False)
            stream.write("\n")
    except BaseException:
        if created and output.exists():
            output.unlink()
        raise

    summary = {
        "baseline_unchanged": baseline_ok,
        "catalog_games_by_source_and_split": catalog_split_counts,
        "new_games_by_source_and_split": new_split_counts,
        "new_webdiplomacy_games_by_split": all_webdip_split_counts,
        "later_imports_not_included": later_imports,
        "rerun_recommended": later_imports > 0,
        "candidate_games": len(candidates),
        "train_reference_games": len(references),
        "train_reference_fingerprints_complete": references_complete,
        "replay_clear_candidates": replay_clear,
        "held_out_semantic_clearance": report["held_out_semantic_clearance"],
        "candidate_gate_counts": report["candidate_gate_counts"],
    }
    print(json.dumps(summary, indent=2))
    print(f"Report: {output.resolve()}")
    print("Full-catalog diagnostic only. No games were admitted.")
    return report


def positive_workers(value):
    try:
        workers = int(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError("workers must be an integer") from error
    if not 1 <= workers <= 4:
        raise argparse.ArgumentTypeError("workers must be between 1 and 4")
    return workers


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--diplobn", type=Path, default=Path("data/diplobn-catalog.sqlite"))
    parser.add_argument("--webdiplomacy", type=Path, default=Path("data/webdiplomacy-catalog.sqlite"))
    parser.add_argument("--index", type=Path, default=Path("data/training-movement-v4/games.jsonl"))
    parser.add_argument("--classpath", required=True,
                        help="Fresh audit classes followed by out/production/JReferee")
    parser.add_argument("--java", default="java")
    parser.add_argument("--workers", type=positive_workers,
                        default=min(2, os.cpu_count() or 1),
                        help="Concurrent local JVM batches (1-4; each JVM may use up to 1 GiB)")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args(argv)
    output = args.output or Path("data") / f"webdiplomacy-full-audit-{uuid.uuid4().hex}.json"
    report = audit(
        args.diplobn, args.webdiplomacy, args.index,
        args.classpath, output, java=args.java, workers=args.workers)
    if (
        report["baseline_unchanged"]
        and report["full_train_audit_performed"]
        and not report["rerun_recommended"]
    ):
        return 0
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
