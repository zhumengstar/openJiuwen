"""Strict, dependency-free Markdown content snapshot adapter."""

from __future__ import annotations

import hashlib
import os
import re
import stat
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from ..models import EvidenceLocator, QueryConnectionLevel, canonical_json, stable_id
from .models import ContentRecordStatus, ContentSourceRecord, ContentSourceSnapshot


_HEADING = re.compile(r"^(#{1,6})\s+(.+?)\s*$")
_ALLOWED_FIELDS = {
    "document_id",
    "title",
    "source_version",
    "observed_at",
    "allowed_principals",
    "allowed_purposes",
    "required_scopes",
    "canonical_uri",
    "category",
    "status",
    "leafwiki_id",
    "leafwiki_pinned",
    "tags",
}
_LIST_FIELDS = {"allowed_principals", "allowed_purposes", "required_scopes", "tags"}


def _unquote(value: str) -> str:
    value = value.strip()
    if len(value) >= 2 and value[0] == value[-1] and value[0] in {'"', "'"}:
        return value[1:-1]
    return value


def _parse_front_matter(lines: list[str]) -> tuple[dict[str, Any], int]:
    if not lines or lines[0].strip() != "---":
        raise ValueError("markdown-front-matter-required")
    try:
        closing = next(index for index in range(1, len(lines)) if lines[index].strip() == "---")
    except StopIteration as exc:
        raise ValueError("markdown-front-matter-not-closed") from exc

    values: dict[str, Any] = {}
    active_list: str | None = None
    for raw in lines[1:closing]:
        if not raw.strip():
            continue
        stripped = raw.strip()
        if stripped.startswith("-"):
            if active_list is None:
                raise ValueError("front-matter-list-without-field")
            item = _unquote(stripped[1:].strip())
            if not item:
                raise ValueError("front-matter-empty-list-item")
            values[active_list].append(item)
            continue
        if raw[:1].isspace() or ":" not in raw:
            raise ValueError("front-matter-invalid-line")
        key, raw_value = raw.split(":", 1)
        key = key.strip()
        if key not in _ALLOWED_FIELDS:
            raise ValueError(f"front-matter-unknown-field:{key}")
        if key in values:
            raise ValueError(f"front-matter-duplicate-field:{key}")
        raw_value = raw_value.strip()
        if key in _LIST_FIELDS:
            if raw_value:
                raise ValueError(f"front-matter-list-required:{key}")
            values[key] = []
            active_list = key
        else:
            if not raw_value:
                raise ValueError(f"front-matter-value-required:{key}")
            values[key] = _unquote(raw_value)
            active_list = None
    required = {
        "document_id",
        "title",
        "source_version",
        "observed_at",
        "allowed_principals",
        "status",
    }
    missing = required - values.keys()
    if missing:
        raise ValueError(f"front-matter-required-fields-missing:{','.join(sorted(missing))}")
    if not values["allowed_principals"]:
        raise ValueError("front-matter-explicit-acl-required")
    return values, closing


def _section_records(
    *,
    metadata: dict[str, Any],
    body_lines: list[str],
    first_body_line: int,
    logical_path: str,
    tenant_id: str,
    source_id: str,
    source_kind: str,
) -> tuple[ContentSourceRecord, ...]:
    status = ContentRecordStatus(metadata["status"])
    record_metadata = {
        "canonical_uri": metadata.get("canonical_uri"),
        "category": metadata.get("category"),
        "leafwiki_id": metadata.get("leafwiki_id"),
        "tags": metadata.get("tags"),
        "logical_path": logical_path,
    }
    present_metadata = {key: value for key, value in record_metadata.items() if value is not None}
    common = {
        "tenant_id": tenant_id,
        "source_id": source_id,
        "source_kind": source_kind,
        "group_id": metadata["document_id"],
        "source_version": metadata["source_version"],
        "observed_at": metadata["observed_at"],
        "allowed_principals": tuple(metadata["allowed_principals"]),
        "allowed_purposes": tuple(metadata.get("allowed_purposes", ("task-discovery",))),
        "required_scopes": tuple(metadata.get("required_scopes", ("workcase:read",))),
        "metadata": present_metadata,
        "status": status,
    }
    if status is ContentRecordStatus.WITHDRAWN:
        record_id = stable_id("md-record", metadata["document_id"], "withdrawn")
        return (
            ContentSourceRecord(
                **common,
                record_id=record_id,
                title=metadata["title"],
                content="",
                locator=EvidenceLocator(
                    source_system=source_id,
                    record_id=record_id,
                    location=f"{logical_path}:L1-L{max(1, first_body_line - 1)}",
                    source_version=metadata["source_version"],
                ),
            ),
        )

    if not any(line.strip() for line in body_lines):
        raise ValueError("markdown-active-body-required")
    starts = [index for index, line in enumerate(body_lines) if _HEADING.match(line)]
    if not starts or any(line.strip() for line in body_lines[: starts[0]]):
        starts.insert(0, 0)
    starts = sorted(set(starts))
    records: list[ContentSourceRecord] = []
    heading_stack: list[str] = []
    heading_path_counts: dict[tuple[str, ...], int] = {}
    for ordinal, start in enumerate(starts):
        end = starts[ordinal + 1] if ordinal + 1 < len(starts) else len(body_lines)
        section_lines = body_lines[start:end]
        text = "\n".join(section_lines).strip()
        if not text:
            continue
        heading = _HEADING.match(body_lines[start]) if start < len(body_lines) else None
        if heading:
            level = len(heading.group(1))
            heading_stack = heading_stack[: level - 1]
            heading_stack.append(heading.group(2).strip())
            heading_path = tuple(heading_stack)
            title = heading_path[-1]
        else:
            heading_path = (metadata["title"],)
            title = metadata["title"]
        start_line = first_body_line + start
        end_line = first_body_line + end - 1
        path_ordinal = heading_path_counts.get(heading_path, 0)
        heading_path_counts[heading_path] = path_ordinal + 1
        record_id = stable_id(
            "md-record",
            metadata["document_id"],
            "/".join(heading_path),
            path_ordinal,
        )
        records.append(
            ContentSourceRecord(
                **common,
                record_id=record_id,
                title=title,
                content=text,
                locator=EvidenceLocator(
                    source_system=source_id,
                    record_id=record_id,
                    location=(
                        f"{logical_path}#{'/'.join(heading_path)}:L{start_line}-L{end_line}"
                    ),
                    source_version=metadata["source_version"],
                ),
            )
        )
    if not records:
        raise ValueError("markdown-produced-no-records")
    return tuple(records)


class MarkdownContentSource:
    """Build one complete snapshot from a server-configured Markdown root."""

    def __init__(
        self,
        *,
        tenant_id: str,
        source_id: str,
        root: str | Path,
        source_kind: str = "document",
        connection_level: QueryConnectionLevel = QueryConnectionLevel.REFERENCE,
        max_files: int = 1_000,
        max_file_bytes: int = 2_000_000,
        max_total_bytes: int = 50_000_000,
    ) -> None:
        self.tenant_id = tenant_id
        self.source_id = source_id
        self.source_kind = source_kind
        self.root = Path(root)
        self.connection_level = connection_level
        self.max_files = max_files
        self.max_file_bytes = max_file_bytes
        self.max_total_bytes = max_total_bytes

    def load_snapshot(self) -> ContentSourceSnapshot:
        if self.root.is_symlink():
            raise ValueError("markdown-root-symlink-rejected")
        root = self.root.resolve(strict=True)
        if not root.is_dir():
            raise ValueError("markdown-root-must-be-directory")
        paths = self._enumerate(root)
        if len(paths) > self.max_files:
            raise ValueError("markdown-file-count-limit-exceeded")

        records: list[ContentSourceRecord] = []
        materials: list[tuple[str, str]] = []
        document_paths: dict[str, str] = {}
        total_bytes = 0
        observed: list[datetime] = []
        for path in paths:
            raw, before = self._read_stable_file(
                path,
                max_file_bytes=self.max_file_bytes,
                max_total_bytes=self.max_total_bytes - total_bytes,
            )
            total_bytes += before.st_size
            try:
                text = raw.decode("utf-8")
            except UnicodeDecodeError as exc:
                raise ValueError("markdown-must-be-utf8") from exc
            lines = text.replace("\r\n", "\n").split("\n")
            metadata, closing = _parse_front_matter(lines)
            logical_path = path.relative_to(root).as_posix()
            prior_path = document_paths.get(metadata["document_id"])
            if prior_path is not None and prior_path != logical_path:
                raise ValueError("markdown-duplicate-document-id")
            document_paths[metadata["document_id"]] = logical_path
            file_records = _section_records(
                metadata=metadata,
                body_lines=lines[closing + 1:],
                first_body_line=closing + 2,
                logical_path=logical_path,
                tenant_id=self.tenant_id,
                source_id=self.source_id,
                source_kind=self.source_kind,
            )
            records.extend(file_records)
            digest = hashlib.sha256(raw).hexdigest()
            materials.append((logical_path, digest))
            observed.append(datetime.fromisoformat(metadata["observed_at"].replace("Z", "+00:00")))

        snapshot_digest = hashlib.sha256(canonical_json(materials).encode("utf-8")).hexdigest()
        observed_at = max(observed).isoformat() if observed else datetime.fromtimestamp(
            root.stat().st_mtime, tz=timezone.utc
        ).isoformat()
        return ContentSourceSnapshot(
            tenant_id=self.tenant_id,
            source_id=self.source_id,
            source_kind=self.source_kind,
            snapshot_id=f"markdown-{snapshot_digest[:24]}",
            observed_at=observed_at,
            records=tuple(sorted(records, key=lambda item: item.record_id)),
        )

    @staticmethod
    def _read_stable_file(
        path: Path,
        *,
        max_file_bytes: int,
        max_total_bytes: int,
    ) -> tuple[bytes, os.stat_result]:
        initial = path.lstat()
        if stat.S_ISLNK(initial.st_mode) or not stat.S_ISREG(initial.st_mode):
            raise ValueError("markdown-regular-file-required")
        flags = os.O_RDONLY | getattr(os, "O_BINARY", 0) | getattr(os, "O_NOFOLLOW", 0)
        descriptor = os.open(path, flags, 0o600)
        try:
            before = os.fstat(descriptor)
            if before.st_size > max_file_bytes:
                raise ValueError("markdown-file-size-limit-exceeded")
            if before.st_size > max_total_bytes:
                raise ValueError("markdown-total-size-limit-exceeded")
            read_limit = min(max_file_bytes, max_total_bytes)
            with os.fdopen(descriptor, "rb", closefd=False) as stream:
                raw = stream.read(read_limit + 1)
            after = os.fstat(descriptor)
        finally:
            os.close(descriptor)
        if len(raw) > max_file_bytes:
            raise ValueError("markdown-file-size-limit-exceeded")
        if len(raw) > max_total_bytes:
            raise ValueError("markdown-total-size-limit-exceeded")
        if (
            before.st_size,
            before.st_mtime_ns,
            getattr(before, "st_ino", 0),
        ) != (
            after.st_size,
            after.st_mtime_ns,
            getattr(after, "st_ino", 0),
        ):
            raise ValueError("markdown-changed-during-read")
        return raw, before

    @staticmethod
    def _enumerate(root: Path) -> list[Path]:
        paths: list[Path] = []
        for current, directories, files in os.walk(root, followlinks=False):
            current_path = Path(current)
            for directory in tuple(directories):
                candidate = current_path / directory
                if candidate.is_symlink():
                    raise ValueError("markdown-directory-symlink-rejected")
                if directory.startswith("."):
                    directories.remove(directory)
            for filename in files:
                candidate = current_path / filename
                if candidate.is_symlink():
                    raise ValueError("markdown-file-symlink-rejected")
                if candidate.suffix.lower() == ".md" and not filename.startswith("."):
                    resolved = candidate.resolve(strict=True)
                    if not resolved.is_relative_to(root):
                        raise ValueError("markdown-path-escape-rejected")
                    paths.append(candidate)
        return sorted(paths, key=lambda item: item.relative_to(root).as_posix())
