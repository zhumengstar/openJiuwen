#!/usr/bin/env python3
"""Run one guarded, idempotent CCE maintenance action for one data root."""
from __future__ import annotations

import argparse
import fcntl
import importlib.util
import json
import os
import sqlite3
import stat
import sys
import tempfile
from contextlib import contextmanager
from pathlib import Path
from typing import Iterator

ACTIONS = {"inspect", "initialize", "migrate", "verify"}
COMPONENTS = {"runtime", "auth"}


class MaintenanceError(RuntimeError):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def _safe_id(value: str) -> str:
    allowed = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-"
    if not value or len(value) > 128 or any(ch not in allowed for ch in value):
        raise MaintenanceError(
            "INVALID_OPERATION_ID",
            "operation-id must contain only letters, digits, dot, underscore or hyphen",
        )
    return value


@contextmanager
def _lock(root: Path) -> Iterator[None]:
    lock_path = root / ".cce-maintenance.lock"
    if lock_path.is_symlink():
        raise MaintenanceError("UNSAFE_PATH", "maintenance lock cannot be a symbolic link")
    descriptor = os.open(lock_path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "a+", encoding="utf-8") as stream:
        try:
            fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise MaintenanceError("LOCK_CONFLICT", "the component maintenance lock is held") from exc
        try:
            yield
        finally:
            fcntl.flock(stream.fileno(), fcntl.LOCK_UN)


def _state_path(root: Path, operation_id: str, action: str, component: str) -> Path:
    return root / ".cce-maintenance" / f"{component}-{action}-{operation_id}.json"


def _read_state(path: Path) -> dict | None:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return None
    except (OSError, json.JSONDecodeError) as exc:
        raise MaintenanceError("INVALID_STATE", "persistent maintenance state is invalid") from exc
    if not isinstance(value, dict):
        raise MaintenanceError("INVALID_STATE", "persistent maintenance state is invalid")
    return value


def _write_state(path: Path, payload: dict) -> None:
    if path.parent.is_symlink() or path.is_symlink():
        raise MaintenanceError("UNSAFE_PATH", "maintenance state cannot be a symbolic link")
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    temporary = path.with_name(f".{path.name}.{os.getpid()}.tmp")
    with temporary.open("x", encoding="utf-8") as stream:
        os.chmod(temporary, 0o600)
        stream.write(json.dumps(payload, ensure_ascii=False, sort_keys=True) + "\n")
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(temporary, path)
    descriptor = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def _result(args: argparse.Namespace, status: str, **extra: object) -> dict:
    output = {
        "schemaVersion": "cce-maintenance/v1",
        "operationId": args.operation_id,
        "action": args.action,
        "component": args.component,
        "status": status,
    }
    output.update(extra)
    return output


def _validate_tree(root: Path) -> int:
    count = 0
    for current, dirs, files in os.walk(root, followlinks=False):
        if Path(current) == root:
            dirs[:] = [name for name in dirs if name != ".cce-maintenance"]
            files[:] = [name for name in files if name != ".cce-maintenance.lock"]
        for name in dirs + files:
            mode = (Path(current) / name).lstat().st_mode
            if not (stat.S_ISDIR(mode) or stat.S_ISREG(mode)):
                raise MaintenanceError("UNSAFE_DATA_ENTRY", "data contains a symbolic link or unsupported file type")
            count += 1
    return count


def _migrate(args: argparse.Namespace, root: Path) -> dict:
    # auth-server uses its current JSON format directly; cross-store legacy user
    # reconciliation requires both datasets and must be performed during import.
    if args.component == "auth":
        return {"migrations": [], "changed": False}
    if (root / "users.json").exists():
        raise MaintenanceError(
            "LEGACY_AUTH_RECONCILIATION_REQUIRED",
            "legacy consumer users require coordinated import with the auth dataset",
        )
    script = Path(__file__).resolve().parent / "migrate_system_config.py"
    if not script.exists():
        script = Path(__file__).resolve().parents[1] / "migrate_system_config.py"
    spec = importlib.util.spec_from_file_location("cce_system_migration", script)
    if spec is None or spec.loader is None:
        raise MaintenanceError("MIGRATION_TOOL_MISSING", "system configuration migration tool is missing")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    # This migration addresses runtime/config/system_config.json. The temporary
    # adapter deliberately has no backend/.env: CCE configuration is supplied by
    # the Chart, not modified as if it were a Compose release.
    with tempfile.TemporaryDirectory(prefix="cce-config-migration-") as temporary:
        adapter = Path(temporary)
        (adapter / ".onto-runtime").symlink_to(root, target_is_directory=True)
        report = module.migrate(adapter, dry_run=False)
    return {"migrations": ["system-config"], "changed": bool(report.get("changed"))}


def _filesystem_probe(root: Path) -> dict:
    """Exercise the mounted filesystem using only disposable synthetic files.

    The coordinator must ensure exclusive mount and stopped writers. This checks
    local syscall semantics, not resilience to infrastructure or power loss.
    """
    try:
        with tempfile.TemporaryDirectory(prefix=".cce-filesystem-check-", dir=root) as temporary:
            directory = Path(temporary)
            source, target = directory / "source", directory / "target"
            with source.open("xb") as stream:
                stream.write(b"synthetic filesystem verification\n")
                stream.flush()
                os.fsync(stream.fileno())
            os.replace(source, target)
            fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
            if target.read_bytes() != b"synthetic filesystem verification\n" or source.exists():
                raise OSError("rename verification failed")
            database = directory / "synthetic.sqlite"
            first = sqlite3.connect(database, timeout=0)
            second = None
            try:
                if first.execute("PRAGMA journal_mode=WAL").fetchone()[0].lower() != "wal":
                    raise OSError("WAL unavailable")
                first.execute("PRAGMA synchronous=FULL")
                first.execute("CREATE TABLE synthetic_probe (value INTEGER)")
                first.execute("INSERT INTO synthetic_probe VALUES (1)")
                first.commit()
                second = sqlite3.connect(database, timeout=0)
                first.execute("BEGIN IMMEDIATE")
                first.execute("UPDATE synthetic_probe SET value=2")
                if second.execute("SELECT value FROM synthetic_probe").fetchone() != (1,):
                    raise OSError("WAL read isolation failed")
                try:
                    second.execute("BEGIN IMMEDIATE")
                except sqlite3.OperationalError as exc:
                    if "locked" not in str(exc).lower():
                        raise
                else:
                    second.rollback()
                    raise OSError("SQLite writer exclusion failed")
                first.commit()
                if second.execute("SELECT value FROM synthetic_probe").fetchone() != (2,):
                    raise OSError("WAL commit visibility failed")
                if first.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()[0] != 0:
                    raise OSError("WAL checkpoint failed")
                if first.execute("PRAGMA integrity_check").fetchone() != ("ok",):
                    raise OSError("SQLite integrity check failed")
            finally:
                if second is not None:
                    second.close()
                first.close()
            with sqlite3.connect(database) as reopened:
                if reopened.execute("SELECT value FROM synthetic_probe").fetchone() != (2,):
                    raise OSError("SQLite reopen verification failed")
        return {"rename": True, "fileFsync": True, "directoryFsync": True,
                "sqliteWal": True, "sqliteWriteExclusion": True, "sqliteReopen": True}
    except (OSError, sqlite3.Error) as exc:
        raise MaintenanceError(
            "FILESYSTEM_CHECK_FAILED",
            "filesystem durability and SQLite/WAL verification failed",
        ) from exc


def _run(args: argparse.Namespace) -> dict:
    if args.data_root.is_symlink():
        raise MaintenanceError("UNSAFE_PATH", "data-root cannot be a symbolic link")
    root = args.data_root.resolve()
    if root.exists() and not root.is_dir():
        raise MaintenanceError("INVALID_DATA_ROOT", "data-root is not a directory")
    if args.action != "initialize" and not root.is_dir():
        raise MaintenanceError("DATA_ROOT_NOT_FOUND", "data-root does not exist")
    if args.action == "initialize":
        root.mkdir(parents=True, exist_ok=True, mode=0o700)
    state_action = args.action + ("-" + args.migration_stage if args.action == "migrate" else "")
    state_path = _state_path(root, args.operation_id, state_action, args.component)
    with _lock(root):
        state_dir = root / ".cce-maintenance"
        if state_dir.is_symlink() or state_path.is_symlink():
            raise MaintenanceError("UNSAFE_PATH", "maintenance state cannot be a symbolic link")
        if state_dir.exists() and not state_dir.is_dir():
            raise MaintenanceError("INVALID_STATE", "maintenance state path must be a directory")
        previous = _read_state(state_path)
        if args.action == "migrate":
            for marker in state_dir.glob(f"{args.component}-migrate-*.json"):
                record = _read_state(marker)
                if record is None or record.get("status") != "succeeded":
                    raise MaintenanceError(
                        "MIGRATION_REVIEW_REQUIRED",
                        "an incomplete migration requires explicit operator review before another attempt",
                    )
        if (
            previous and previous.get("status") == "succeeded"
            and args.action not in {"inspect", "verify", "initialize"}
        ):
            return previous
        if args.action == "initialize":
            # Prepare storage, not business data: reinstalling a removed Helm
            # release must preserve existing databases, configuration and other
            # files. Probe only in a temporary directory; never migrate, reset
            # permissions recursively or classify unrelated PVC contents here.
            # Recheck on retries too: an old success does not prove the current
            # mount is writable or still supports SQLite/WAL.
            payload = _result(args, "succeeded", changed=False, filesystemChecks=_filesystem_probe(root))
        elif args.action == "inspect":
            payload = _result(args, "succeeded", exists=True, entries=_validate_tree(root))
        elif args.action == "verify":
            payload = _result(args, "succeeded", exists=True, entries=_validate_tree(root))
        else:
            if not args.confirm_writes_stopped:
                raise MaintenanceError("WRITES_NOT_STOPPED", "migrate requires --confirm-writes-stopped")
            # The upgrade coordinator verifies both PVC snapshots before this Job.
            _validate_tree(root)
            filesystem_checks = _filesystem_probe(root)
            _write_state(state_path, _result(args, "running"))
            try:
                payload = _result(args, "succeeded", filesystemChecks=filesystem_checks, **_migrate(args, root))
            except Exception:
                _write_state(state_path, _result(args, "failed", errorCode="MIGRATION_FAILED"))
                raise
        _write_state(state_path, payload)
        return payload


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--action", choices=sorted(ACTIONS), required=True)
    parser.add_argument("--component", choices=sorted(COMPONENTS), required=True)
    parser.add_argument("--operation-id", required=True)
    parser.add_argument("--data-root", type=Path, required=True)
    parser.add_argument("--confirm-writes-stopped", action="store_true")
    parser.add_argument("--migration-stage", choices=("tools",), default="tools")
    args = parser.parse_args(argv)
    try:
        args.operation_id = _safe_id(args.operation_id)
        payload = _run(args)
    except MaintenanceError as exc:
        if exc.code == "INVALID_OPERATION_ID":
            args.operation_id = None
        payload = _result(args, "failed", errorCode=exc.code, message=str(exc))
        sys.stdout.write(json.dumps(payload, ensure_ascii=False, sort_keys=True) + "\n")
        return 2
    except Exception:
        payload = _result(args, "failed", errorCode="INTERNAL_ERROR", message="maintenance task failed")
        sys.stdout.write(json.dumps(payload, ensure_ascii=False, sort_keys=True) + "\n")
        return 1
    sys.stdout.write(json.dumps(payload, ensure_ascii=False, sort_keys=True) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
