# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Append-only day partitions with rebuildable sidecar indexes.

Retention and capacity cleanup live in ``storage``; this module only appends,
rolls a day file over at ``max_bytes`` and keeps the ``.idx`` sidecar in sync.
It never creates directories: callers create a log directory while its owner
(a workspace) is known to exist, so a deleted workspace is not recreated.
"""

from __future__ import annotations

from contextlib import contextmanager
from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import threading
from typing import Any, Callable, Iterable, Iterator, Optional

try:
    import fcntl
except ImportError:  # pragma: no cover - Windows fallback
    fcntl = None

from utils.logging import DEFAULT_MAX_BYTES

# One thread lock per lock file: waiting on one file (e.g. another process's
# crash recovery) must not stall appends and index reads guarded by another.
_PATH_LOCKS: dict[str, threading.RLock] = {}
_PATH_LOCKS_GUARD = threading.Lock()
DATA_SUFFIX = ".jsonl"
LOCK_NAME = ".facts.lock"


@dataclass(frozen=True)
class PartitionLayout:
    """How one family of day-partitioned JSONL files is named and indexed."""

    stem: str
    day_of: Callable[[dict[str, Any]], str]
    index_entry: Callable[..., dict[str, Any]]

    def base_name(self, day: str) -> str:
        return "{}-{}{}".format(self.stem, day, DATA_SUFFIX)

    @property
    def pattern(self) -> re.Pattern[str]:
        return re.compile(
            r"^{}-(\d{{4}}-\d{{2}}-\d{{2}}){}(?:\.(\d+))?$".format(
                re.escape(self.stem), re.escape(DATA_SUFFIX)
            )
        )


class IndexedPartitionStore:
    def __init__(
        self,
        log_dir: str | os.PathLike[str],
        *,
        layout: PartitionLayout,
        max_bytes: int = DEFAULT_MAX_BYTES,
    ) -> None:
        self.log_dir = Path(log_dir)
        self.max_bytes = max(1024, int(max_bytes))
        self.layout = layout
        self.lock_path = self.log_dir / LOCK_NAME

    def append(self, record: dict[str, Any]) -> None:
        self.append_many((record,))

    def append_many(self, records: Iterable[dict[str, Any]]) -> None:
        prepared = [
            (
                record,
                (json.dumps(record, ensure_ascii=True, default=str) + "\n").encode(
                    "utf-8"
                ),
                self.layout.day_of(record),
            )
            for record in records
        ]
        if not prepared:
            return
        with local_file_lock(self.lock_path):
            for record, payload, day in prepared:
                self._append_unlocked(record, payload=payload, day=day)

    def _append_unlocked(
        self,
        record: dict[str, Any],
        *,
        payload: bytes,
        day: str,
    ) -> None:
        data_path = self._writable_partition(day, len(payload))
        _end_torn_line(data_path, self.layout)
        with data_path.open("ab") as stream:
            offset = stream.tell()
            stream.write(payload)
            data_size = stream.tell()
        _append_index_entry(
            data_path,
            self.layout.index_entry(
                record,
                offset=offset,
                length=len(payload),
                data_size=data_size,
            ),
        )

    def _writable_partition(self, day: str, payload_size: int) -> Path:
        base = self.log_dir / self.layout.base_name(day)
        partitions = [
            path
            for path in self.log_dir.glob("{}*".format(base.name))
            if _partition_number(path, base.name) is not None
        ]
        if not partitions:
            return base
        current = max(partitions, key=lambda path: _partition_number(path, base.name) or 0)
        _repair_trailing_index(current, self.layout)
        try:
            current_size = current.stat().st_size
        except OSError:
            current_size = 0
        if current_size == 0 or current_size + payload_size <= self.max_bytes:
            return current
        next_number = (_partition_number(current, base.name) or 0) + 1
        return Path("{}.{}".format(base, next_number))


def _end_torn_line(data_path: Path, layout: PartitionLayout) -> None:
    """Terminate a line left half-written by a crash before appending.

    Without this the next record would be glued to the fragment and both
    would become one unparseable line.
    """
    try:
        size = data_path.stat().st_size
    except OSError:
        return
    if size == 0:
        return
    with data_path.open("rb") as stream:
        stream.seek(size - 1)
        if stream.read(1) == b"\n":
            return
    with data_path.open("ab") as stream:
        stream.write(b"\n")
    _rebuild_index(data_path, source_size=size + 1, layout=layout)


def read_or_rebuild_index(data_path: Path, layout: PartitionLayout) -> list[dict[str, Any]]:
    lock_path = data_path.parent / LOCK_NAME
    with local_file_lock(lock_path):
        try:
            source_size = data_path.stat().st_size
        except OSError:
            return []
        entries = _load_index(data_path, source_size=source_size)
        if entries is not None:
            return entries
        return _rebuild_index(data_path, source_size=source_size, layout=layout)


def index_path(data_path: Path) -> Path:
    return Path("{}.idx".format(data_path))


def _thread_lock(lock_path: Path) -> threading.RLock:
    with _PATH_LOCKS_GUARD:
        return _PATH_LOCKS.setdefault(os.fspath(lock_path), threading.RLock())


@contextmanager
def local_file_lock(lock_path: Path) -> Iterator[None]:
    with _thread_lock(lock_path):
        with lock_path.open("a+", encoding="utf-8") as lock_file:
            if fcntl is not None:
                fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                if fcntl is not None:
                    fcntl.flock(lock_file.fileno(), fcntl.LOCK_UN)


def _partition_number(path: Path, base_name: str) -> Optional[int]:
    if path.name == base_name:
        return 0
    prefix = base_name + "."
    suffix = path.name[len(prefix):] if path.name.startswith(prefix) else ""
    return int(suffix) if suffix.isdigit() else None


def _append_index_entry(data_path: Path, entry: dict[str, Any]) -> None:
    payload = (json.dumps(entry, ensure_ascii=True, default=str) + "\n").encode("utf-8")
    with index_path(data_path).open("ab") as stream:
        stream.write(payload)


def _load_index(data_path: Path, *, source_size: int) -> Optional[list[dict[str, Any]]]:
    path = index_path(data_path)
    if not path.exists():
        return [] if source_size == 0 else None
    entries: list[dict[str, Any]] = []
    expected_offset = 0
    try:
        with path.open("r", encoding="utf-8") as lines:
            for line in lines:
                entry = json.loads(line)
                if not isinstance(entry, dict):
                    return None
                offset = int(entry.get("offset"))
                length = int(entry.get("length"))
                data_size = int(entry.get("data_size"))
                if (
                    offset != expected_offset
                    or length <= 0
                    or data_size != offset + length
                ):
                    return None
                entries.append(entry)
                expected_offset = data_size
    except (OSError, TypeError, ValueError):
        return None
    if source_size == 0:
        return [] if not entries else None
    if not entries or int(entries[-1].get("data_size") or -1) != source_size:
        return None
    return entries


def _repair_trailing_index(data_path: Path, layout: PartitionLayout) -> None:
    try:
        source_size = data_path.stat().st_size
    except OSError:
        return
    if _last_indexed_data_size(data_path) == source_size:
        return
    _rebuild_index(data_path, source_size=source_size, layout=layout)


def _last_indexed_data_size(data_path: Path) -> Optional[int]:
    path = index_path(data_path)
    if not path.exists():
        return 0 if not data_path.exists() or data_path.stat().st_size == 0 else None
    try:
        with path.open("rb") as stream:
            stream.seek(0, os.SEEK_END)
            position = stream.tell()
            if position == 0:
                return 0
            buffer = b""
            while position > 0:
                chunk_size = min(4096, position)
                position -= chunk_size
                stream.seek(position)
                buffer = stream.read(chunk_size) + buffer
                lines = [line for line in buffer.splitlines() if line.strip()]
                if lines and (position == 0 or len(lines) > 1):
                    entry = json.loads(lines[-1].decode("utf-8"))
                    if not isinstance(entry, dict):
                        return None
                    return int(entry.get("data_size"))
    except (OSError, TypeError, ValueError):
        return None
    return None


def _rebuild_index(data_path: Path, *, source_size: int, layout: PartitionLayout) -> list[dict[str, Any]]:
    entries: list[dict[str, Any]] = []
    try:
        with data_path.open("rb") as lines:
            while True:
                offset = lines.tell()
                raw = lines.readline()
                if not raw:
                    break
                try:
                    record = json.loads(raw.decode("utf-8").strip())
                except (UnicodeDecodeError, json.JSONDecodeError):
                    record = None
                entries.append(
                    layout.index_entry(
                        record,
                        offset=offset,
                        length=len(raw),
                        data_size=lines.tell(),
                    )
                )
    except OSError:
        return []

    target = index_path(data_path)
    temporary = Path("{}.tmp.{}.{}".format(target, os.getpid(), threading.get_ident()))
    try:
        with temporary.open("w", encoding="utf-8") as stream:
            for entry in entries:
                stream.write(json.dumps(entry, ensure_ascii=True, default=str) + "\n")
        os.replace(temporary, target)
    except OSError:
        _unlink(temporary)
    if entries and int(entries[-1].get("data_size") or -1) != source_size:
        return []
    return entries


def _unlink(path: Path) -> None:
    try:
        path.unlink()
    except FileNotFoundError:
        return
    except OSError:
        return

