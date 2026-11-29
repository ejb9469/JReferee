"""Immutable inputs, atomic publication, and exclusive local run ownership."""

from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import uuid
import zipfile

from neural.self_play_cache import integer, parse, require


def receipt(path):
    path = Path(path)
    require(path.is_file() and not path.is_symlink(), f"Missing regular file: {path}")
    with path.open("rb") as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
        after = os.fstat(stream.fileno())
    require((before.st_size, before.st_mtime_ns) == (after.st_size, after.st_mtime_ns),
            f"File changed while hashing: {path}")
    return {"bytes": after.st_size, "sha256": digest}


def read_bytes(path, expected=None, limit=16 * 1024 * 1024):
    path = Path(path)
    require(path.is_file() and not path.is_symlink(), f"Missing regular file: {path}")
    with path.open("rb") as stream:
        raw = stream.read(limit + 1)
    require(len(raw) <= limit, f"File exceeds its bound: {path}")
    if expected is not None:
        require(expected == {"bytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()},
                f"Artifact receipt differs: {path}")
    return raw


def read_json(path, expected=None):
    result = parse(read_bytes(path, expected))
    require(type(result) is dict, f"Expected a JSON object: {path}")
    return result


def write_json(path, value, replace=False):
    path = Path(path)
    pending = path.with_name(path.name + "." + uuid.uuid4().hex + ".pending")
    try:
        with pending.open("x", encoding="utf-8", newline="\n") as stream:
            json.dump(value, stream, indent=2, ensure_ascii=True, allow_nan=False)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
        if replace:
            os.replace(pending, path)
        else:
            os.link(pending, path)
    finally:
        if pending.exists():
            pending.unlink()


def freeze(source, target):
    expected = receipt(source)
    with Path(source).open("rb") as src, Path(target).open("xb") as dst:
        shutil.copyfileobj(src, dst)
        dst.flush()
        os.fsync(dst.fileno())
    require(receipt(source) == receipt(target) == expected, f"Input changed while freezing: {source}")
    return expected


def relative_file(root, name):
    require(type(name) is str and name and "\\" not in name, "Invalid artifact path")
    relative = Path(name)
    require(not relative.is_absolute() and all(part not in (".", "..") for part in relative.parts),
            "Artifact path escapes the run")
    result = Path(root) / relative
    require(all(not parent.is_symlink() for parent in (result, *result.parents)),
            f"Symlinked artifact path: {result}")
    return result


def freeze_classpath(entries, directory):
    pins = []
    for index, entry in enumerate(entries):
        source = Path(entry).absolute()
        target = Path(directory) / f"classpath-{index:03d}.jar"
        require(not source.is_symlink(), "Symlinked classpath entry")
        if source.is_dir():
            files = sorted(path for path in source.rglob("*") if path.is_file() or path.is_symlink())
            require(not any(path.is_symlink() for path in files), "Symlinked classpath member")
            before = {path.relative_to(source).as_posix(): receipt(path) for path in files}
            with zipfile.ZipFile(target, "x", compression=zipfile.ZIP_DEFLATED) as archive:
                for name, pin in before.items():
                    raw = read_bytes(source / name, pin, limit=256 * 1024 * 1024)
                    member = zipfile.ZipInfo(name)
                    member.compress_type = zipfile.ZIP_DEFLATED
                    archive.writestr(member, raw)
            after = {path.relative_to(source).as_posix(): receipt(path)
                     for path in sorted(source.rglob("*")) if path.is_file()}
            require(before == after, "Classpath changed while freezing")
        else:
            require(source.suffix.lower() == ".jar", "Classpath files must be JARs")
            freeze(source, target)
        with zipfile.ZipFile(target) as archive:
            if "META-INF/MANIFEST.MF" in archive.namelist():
                require(b"class-path:" not in archive.read("META-INF/MANIFEST.MF").lower(),
                        "Implicit JAR Class-Path is prohibited")
        pins.append({"file": str(target), **receipt(target)})
    require(pins, "Empty Java classpath")
    return pins


@contextmanager
def locked(path):
    path = Path(path)
    require(not path.is_symlink(), "Symlinked lock file")
    with path.open("a+b") as stream:
        if stream.tell() == 0:
            stream.write(b"\0")
            stream.flush()
        stream.seek(0)
        try:
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as error:
            raise RuntimeError(f"Another process owns this run: {path}") from error
        try:
            yield
        finally:
            stream.seek(0)
            if os.name == "nt":
                msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                fcntl.flock(stream.fileno(), fcntl.LOCK_UN)


def reserve_seeds(ledger, run_id, count, first=None):
    integer(count, 1, 10_000_000, "reserved seed count")
    ledger = Path(ledger)
    require(ledger.parent.is_dir() and not ledger.is_symlink(), "Invalid seed ledger path")
    connection = sqlite3.connect(ledger, timeout=30)
    try:
        connection.execute("BEGIN IMMEDIATE")
        connection.execute("CREATE TABLE IF NOT EXISTS reservations "
                           "(run TEXT PRIMARY KEY, first INTEGER NOT NULL, last INTEGER NOT NULL)")
        prior = connection.execute("SELECT first,last FROM reservations WHERE run=?", (run_id,)).fetchone()
        require(prior is None, "This run already has a seed reservation")
        latest = connection.execute("SELECT MAX(last) FROM reservations").fetchone()[0]
        require(latest is not None or first is not None,
                "A new seed ledger requires --first-seed from your existing seed history")
        start = latest + 1 if first is None else integer(first, 0, (1 << 63) - 1, "first seed")
        require(latest is None or start > latest, "Seed range overlaps an earlier reservation")
        end = integer(start + count - 1, 0, (1 << 63) - 1, "last seed")
        connection.execute("INSERT INTO reservations VALUES (?,?,?)", (run_id, start, end))
        connection.commit()
        return {"first": str(start), "last": str(end), "count": count, "ledger": str(ledger.absolute())}
    finally:
        connection.close()
