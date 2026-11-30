"""Fail-closed coordinator for complete content-source snapshot publication."""

from __future__ import annotations

import hashlib
import time
from collections import defaultdict
from datetime import UTC, datetime
from threading import Lock

from ..hybrid.ingestion import build_chunks
from ..hybrid.ports import EmbeddingProvider, SearchProjectionStore, index_has_version
from ..models import QueryConnectionLevel, canonical_json
from .models import (
    ContentRecordStatus,
    ContentSourceRecord,
    LedgerEntry,
    LedgerPhase,
    LedgerState,
    SourceSyncReceipt,
)
from .ports import ContentSnapshotProvider, ContentSyncLedger


_LEVEL_ORDER = {
    QueryConnectionLevel.REFERENCE: 0,
    QueryConnectionLevel.SANDBOX: 1,
    QueryConnectionLevel.PRODUCTION: 2,
}
_SOURCE_LOCKS_GUARD = Lock()
_SOURCE_LOCKS: dict[tuple[str, str], Lock] = {}
_NEWS_PROJECTION_SCHEMA_REVISION = "news-filters-v1"
_CONTENT_PROJECTION_REVISION = "content-v2-splitter-v1"


def _source_lock(tenant_id: str, source_id: str) -> Lock:
    key = (tenant_id, source_id)
    with _SOURCE_LOCKS_GUARD:
        lock = _SOURCE_LOCKS.get(key)
        if lock is None:
            lock = Lock()
            _SOURCE_LOCKS[key] = lock
        return lock


def _level(value: QueryConnectionLevel | str) -> QueryConnectionLevel:
    return value if isinstance(value, QueryConnectionLevel) else QueryConnectionLevel(value)


def _minimum_level(*values: QueryConnectionLevel | str) -> QueryConnectionLevel:
    levels = tuple(_level(value) for value in values)
    return min(levels, key=_LEVEL_ORDER.__getitem__)


class ContentSyncCoordinator:
    def __init__(
        self,
        *,
        provider: ContentSnapshotProvider,
        ledger: ContentSyncLedger,
        projection: SearchProjectionStore,
        embedding_provider: EmbeddingProvider,
        max_chunk_chars: int = 800,
        embedding_revision: str = "1",
    ) -> None:
        self._provider = provider
        self._ledger = ledger
        self._projection = projection
        self._embedding_provider = embedding_provider
        self._max_chunk_chars = max_chunk_chars
        if not isinstance(embedding_revision, str) or not embedding_revision:
            raise ValueError("embedding_revision must be nonempty")
        self._embedding_revision = embedding_revision
        self._prepare_failed = False
        self._sync_lock = _source_lock(provider.tenant_id, provider.source_id)
        self._projection.bind_read_guard(
            (provider.tenant_id, provider.source_id), self._publication_readable
        )

    def _publication_readable(self) -> bool:
        if self._prepare_failed:
            return False
        state = self._ledger.load(self._provider.tenant_id, self._provider.source_id)
        active = self._projection.active_index
        return active is None if state is None else index_has_version(active, state.projection_version)

    def synchronize(self) -> SourceSyncReceipt:
        with self._sync_lock:
            return self._synchronize()

    def _synchronize(self) -> SourceSyncReceipt:
        started = time.perf_counter()
        connection_level = _minimum_level(
            self._provider.connection_level,
            self._projection.connection_level,
            self._embedding_provider.connection_level,
        )
        try:
            snapshot = self._provider.load_snapshot()
        except Exception:
            return self._receipt(
                self._provider.source_id,
                "unavailable",
                "blocked",
                connection_level,
                started,
                reason_code="invalid-snapshot",
            )
        if (
            snapshot.tenant_id != self._provider.tenant_id
            or snapshot.source_id != self._provider.source_id
        ):
            return self._receipt(
                self._provider.source_id,
                "unavailable",
                "blocked",
                connection_level,
                started,
                reason_code="invalid-snapshot",
            )
        try:
            previous = self._ledger.load(snapshot.tenant_id, snapshot.source_id)
        except Exception:
            return self._receipt(
                snapshot.source_id,
                snapshot.snapshot_id,
                "blocked",
                connection_level,
                started,
                reason_code="ledger-read-failed",
            )
        try:
            current_entries = self._summarize(snapshot.records)
            self._validate_versions(previous, current_entries)
            merged_entries = self._with_deleted_tombstones(previous, current_entries)
            active_records = tuple(
                record for record in snapshot.records if record.status is ContentRecordStatus.ACTIVE
            )
            snapshot_digest = self._snapshot_digest(merged_entries)
        except ValueError as exc:
            reason = str(exc)
            if reason not in {"version-regression", "same-version-content-change"}:
                reason = "invalid-snapshot"
            return self._receipt(
                snapshot.source_id,
                snapshot.snapshot_id,
                "blocked",
                connection_level,
                started,
                reason_code=reason,
                read_count=len(snapshot.records),
                projection_version=previous.projection_version if previous else None,
            )
        active_index = self._projection.active_index
        schema_suffix = (
            f"-{_NEWS_PROJECTION_SCHEMA_REVISION}"
            if snapshot.source_kind == "news"
            else ""
        )
        projection_digest = hashlib.sha256(canonical_json({
            "snapshot": snapshot_digest,
            "builder": _CONTENT_PROJECTION_REVISION,
            "provider": self._embedding_provider.provider,
            "model": self._embedding_provider.model,
            "dimension": self._embedding_provider.dimension,
            "embedding_revision": self._embedding_revision,
            "max_chunk_chars": self._max_chunk_chars,
        }).encode("utf-8")).hexdigest()[:32]
        projection_version = f"content-{snapshot.source_id}{schema_suffix}-{projection_digest}"
        matches_previous = (
            previous is not None
            and previous.snapshot_digest == snapshot_digest
            and previous.projection_version == projection_version
        )
        index_active = index_has_version(active_index, projection_version)
        if matches_previous and index_active:
            if previous.phase is LedgerPhase.PENDING:
                finalized = previous.model_copy(
                    update={
                        "phase": LedgerPhase.FINALIZED,
                        "committed_at": datetime.now(UTC).isoformat(),
                    }
                )
                try:
                    self._ledger.commit(finalized)
                except Exception:
                    return self._receipt(
                        snapshot.source_id,
                        snapshot.snapshot_id,
                        "degraded",
                        connection_level,
                        started,
                        reason_code="ledger-commit-failed",
                        read_count=len(snapshot.records),
                        published_count=len(active_records),
                        projection_version=previous.projection_version,
                    )
                return self._receipt(
                    snapshot.source_id,
                    snapshot.snapshot_id,
                    "published",
                    connection_level,
                    started,
                    read_count=len(snapshot.records),
                    published_count=len(active_records),
                    projection_version=previous.projection_version,
                )
            return self._receipt(
                snapshot.source_id,
                snapshot.snapshot_id,
                "unchanged",
                connection_level,
                started,
                read_count=len(snapshot.records),
                unchanged_count=len(current_entries),
                projection_version=previous.projection_version,
            )

        pending = LedgerState(
            tenant_id=snapshot.tenant_id,
            source_id=snapshot.source_id,
            snapshot_id=snapshot.snapshot_id,
            snapshot_digest=snapshot_digest,
            projection_version=projection_version,
            committed_at=datetime.now(UTC).isoformat(),
            phase=LedgerPhase.PENDING,
            entries=tuple(sorted(merged_entries.values(), key=lambda item: item.group_id)),
        )
        self._prepare_failed = True
        try:
            self._ledger.commit(pending)
            self._prepare_failed = False
        except Exception:
            return self._receipt(
                snapshot.source_id,
                snapshot.snapshot_id,
                "blocked",
                connection_level,
                started,
                reason_code="ledger-prepare-failed",
                read_count=len(snapshot.records),
                projection_version=previous.projection_version if previous else None,
            )
        try:
            chunks = build_chunks(
                tuple(record.to_raw_document() for record in active_records),
                self._embedding_provider,
                max_chars=self._max_chunk_chars,
            )
        except Exception:
            return self._receipt(
                snapshot.source_id, snapshot.snapshot_id, "blocked", connection_level, started,
                reason_code="invalid-snapshot", read_count=len(snapshot.records),
                projection_version=previous.projection_version if previous else None,
            )
        try:
            publication = self._projection.publish(projection_version, chunks)
        except Exception:
            publication = None
        if publication is None or publication.status != "published":
            return self._receipt(
                snapshot.source_id,
                snapshot.snapshot_id,
                "blocked",
                connection_level,
                started,
                reason_code="projection-publication-failed",
                read_count=len(snapshot.records),
                projection_version=previous.projection_version if previous else None,
            )

        finalized = pending.model_copy(
            update={
                "phase": LedgerPhase.FINALIZED,
                "committed_at": datetime.now(UTC).isoformat(),
            }
        )
        try:
            self._ledger.commit(finalized)
        except Exception:
            return self._receipt(
                snapshot.source_id,
                snapshot.snapshot_id,
                "degraded",
                connection_level,
                started,
                reason_code="ledger-commit-failed",
                read_count=len(snapshot.records),
                published_count=len(active_records),
                projection_version=projection_version,
            )
        previous_by_group = {} if previous is None else {item.group_id: item for item in previous.entries}
        unchanged = sum(
            1
            for group_id, entry in current_entries.items()
            if previous_by_group.get(group_id) == entry
        )
        withdrawn = 0
        for group_id, entry in merged_entries.items():
            if entry.status is not ContentRecordStatus.WITHDRAWN:
                continue
            prior = previous_by_group.get(group_id)
            if prior is None or prior.status is ContentRecordStatus.ACTIVE:
                withdrawn += 1
        return self._receipt(
            snapshot.source_id,
            snapshot.snapshot_id,
            "published",
            connection_level,
            started,
            read_count=len(snapshot.records),
            published_count=len(active_records),
            withdrawn_count=withdrawn,
            unchanged_count=unchanged,
            projection_version=projection_version,
        )

    @staticmethod
    def _summarize(records: tuple[ContentSourceRecord, ...]) -> dict[str, LedgerEntry]:
        grouped: dict[str, list[ContentSourceRecord]] = defaultdict(list)
        for record in records:
            grouped[record.group_id].append(record)
        entries: dict[str, LedgerEntry] = {}
        for group_id, items in grouped.items():
            versions = {item.source_version for item in items}
            statuses = {item.status for item in items}
            if len(versions) != 1 or len(statuses) != 1:
                raise ValueError("all records in one content group must share version and status")
            digest = hashlib.sha256(
                canonical_json(
                    [(item.record_id, item.content_digest) for item in sorted(items, key=lambda x: x.record_id)]
                ).encode("utf-8")
            ).hexdigest()
            entries[group_id] = LedgerEntry(
                group_id=group_id,
                source_version=next(iter(versions)),
                content_digest=digest,
                status=next(iter(statuses)),
                record_ids=tuple(sorted(item.record_id for item in items)),
            )
        return entries

    @staticmethod
    def _validate_versions(
        previous: LedgerState | None,
        current: dict[str, LedgerEntry],
    ) -> None:
        if previous is None:
            return
        previous_by_group = {item.group_id: item for item in previous.entries}
        for group_id, entry in current.items():
            old = previous_by_group.get(group_id)
            if old is None:
                continue
            if int(entry.source_version) < int(old.source_version):
                raise ValueError("version-regression")
            if (
                old.status is ContentRecordStatus.WITHDRAWN
                and entry.status is ContentRecordStatus.ACTIVE
                and int(entry.source_version) <= int(old.source_version)
            ):
                raise ValueError("version-regression")
            if entry.source_version == old.source_version and entry.content_digest != old.content_digest:
                raise ValueError("same-version-content-change")

    @staticmethod
    def _with_deleted_tombstones(
        previous: LedgerState | None,
        current: dict[str, LedgerEntry],
    ) -> dict[str, LedgerEntry]:
        merged = dict(current)
        if previous is None:
            return merged
        for old in previous.entries:
            if old.group_id not in merged:
                merged[old.group_id] = old.model_copy(
                    update={"status": ContentRecordStatus.WITHDRAWN, "record_ids": ()}
                )
        return merged

    @staticmethod
    def _snapshot_digest(entries: dict[str, LedgerEntry]) -> str:
        payload = [
            item.model_dump(mode="json")
            for item in sorted(entries.values(), key=lambda entry: entry.group_id)
        ]
        return hashlib.sha256(canonical_json(payload).encode("utf-8")).hexdigest()

    @staticmethod
    def _receipt(
        source_id: str,
        snapshot_id: str,
        status: str,
        connection_level: QueryConnectionLevel,
        started: float,
        *,
        reason_code: str = "ok",
        read_count: int = 0,
        published_count: int = 0,
        withdrawn_count: int = 0,
        unchanged_count: int = 0,
        projection_version: str | None = None,
    ) -> SourceSyncReceipt:
        return SourceSyncReceipt(
            source_id=source_id,
            snapshot_id=snapshot_id,
            status=status,
            reason_code=reason_code,
            read_count=read_count,
            published_count=published_count,
            withdrawn_count=withdrawn_count,
            unchanged_count=unchanged_count,
            projection_version=projection_version,
            connection_level=connection_level,
            elapsed_ms=max(0, int((time.perf_counter() - started) * 1000)),
        )
