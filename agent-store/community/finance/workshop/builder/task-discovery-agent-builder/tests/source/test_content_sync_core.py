from __future__ import annotations

from dataclasses import dataclass
from threading import Event, Thread
import time

import pytest
from pydantic import ValidationError

from task_discovery_builder.source.content import (
    ContentRecordStatus,
    ContentSourceRecord,
    ContentSourceSnapshot,
    ContentSyncCoordinator,
    InMemoryContentSyncLedger,
    SQLiteContentSyncLedger,
)
from task_discovery_builder.source.content.models import LedgerPhase
from task_discovery_builder.source.hybrid.models import ProjectionPublication
from task_discovery_builder.source.hybrid.ports import (
    DeterministicEmbeddingProvider,
    InMemorySearchProjection,
)
from task_discovery_builder.source.models import EvidenceLocator, QueryConnectionLevel


@dataclass
class SnapshotProvider:
    snapshot: ContentSourceSnapshot
    connection_level = QueryConnectionLevel.REFERENCE

    @property
    def tenant_id(self) -> str:
        return self.snapshot.tenant_id

    @property
    def source_id(self) -> str:
        return self.snapshot.source_id

    def load_snapshot(self) -> ContentSourceSnapshot:
        return self.snapshot


class RejectingProjection(InMemorySearchProjection):
    def publish(self, index_version, chunks):  # type: ignore[no-untyped-def]
        return ProjectionPublication(
            index_name="rejected",
            index_version=index_version,
            status="blocked",
            received=len(chunks),
            written=0,
            active_index=self.active_index,
            reason_code="synthetic-rejection",
        )


def record(
    *,
    group_id: str = "policy-1",
    record_id: str = "policy-1-section-1",
    version: str = "1",
    content: str = "示例流程由项目经理发起。",
    status: ContentRecordStatus = ContentRecordStatus.ACTIVE,
) -> ContentSourceRecord:
    return ContentSourceRecord(
        tenant_id="tenant-a",
        source_id="markdown-policy",
        source_kind="document",
        group_id=group_id,
        record_id=record_id,
        source_version=version,
        title="示例流程",
        content=content,
        locator=EvidenceLocator(
            source_system="markdown-policy",
            record_id=record_id,
            location="policies/process.md#示例流程:L10-L12",
            source_version=version,
        ),
        observed_at="2026-09-20T10:00:00+08:00",
        allowed_principals=("employee-1",),
    )


def snapshot(*records: ContentSourceRecord, snapshot_id: str = "snapshot-1") -> ContentSourceSnapshot:
    return ContentSourceSnapshot(
        tenant_id="tenant-a",
        source_id="markdown-policy",
        source_kind="document",
        snapshot_id=snapshot_id,
        observed_at="2026-09-20T10:01:00+08:00",
        records=records,
    )


def coordinator(provider, ledger, projection=None):  # type: ignore[no-untyped-def]
    return ContentSyncCoordinator(
        provider=provider,
        ledger=ledger,
        projection=projection or InMemorySearchProjection(),
        embedding_provider=DeterministicEmbeddingProvider(),
    )


def test_requires_explicit_acl_time_locator_and_active_content() -> None:
    payload = record().model_dump()
    payload["allowed_principals"] = ()
    with pytest.raises(ValidationError):
        ContentSourceRecord.model_validate(payload)

    payload = record().model_dump()
    payload["observed_at"] = "2026-09-20T10:00:00"
    with pytest.raises(ValidationError):
        ContentSourceRecord.model_validate(payload)

    payload = record().model_dump()
    payload["content"] = ""
    with pytest.raises(ValidationError):
        ContentSourceRecord.model_validate(payload)


def test_publishes_then_treats_same_snapshot_as_idempotent() -> None:
    ledger = InMemoryContentSyncLedger()
    provider = SnapshotProvider(snapshot(record()))
    sync = coordinator(provider, ledger)

    first = sync.synchronize()
    second = sync.synchronize()

    assert first.status == "published"
    assert first.published_count == 1
    assert second.status == "unchanged"
    assert second.unchanged_count == 1
    assert ledger.load("tenant-a", "markdown-policy") is not None


@pytest.mark.parametrize("version", ["0", "01", "v2", ""])
def test_rejects_non_numeric_versions(version: str) -> None:
    payload = record().model_dump()
    payload["source_version"] = version
    payload["locator"]["source_version"] = version
    with pytest.raises(ValidationError):
        ContentSourceRecord.model_validate(payload)


def test_rejects_version_regression_and_same_version_content_change() -> None:
    ledger = InMemoryContentSyncLedger()
    provider = SnapshotProvider(snapshot(record(version="2")))
    sync = coordinator(provider, ledger)
    sync.synchronize()

    provider.snapshot = snapshot(record(version="1"), snapshot_id="older")
    assert sync.synchronize().reason_code == "version-regression"

    provider.snapshot = snapshot(
        record(version="2", content="同版本被改写"), snapshot_id="rewritten"
    )
    assert sync.synchronize().reason_code == "same-version-content-change"


def test_deleted_group_is_tombstoned_and_remains_idempotent() -> None:
    ledger = InMemoryContentSyncLedger()
    provider = SnapshotProvider(snapshot(record()))
    sync = coordinator(provider, ledger)
    sync.synchronize()

    provider.snapshot = snapshot(snapshot_id="empty-snapshot")
    deleted = sync.synchronize()
    repeated = sync.synchronize()

    assert deleted.status == "published"
    assert deleted.withdrawn_count == 1
    assert repeated.status == "unchanged"
    state = ledger.load("tenant-a", "markdown-policy")
    assert state is not None
    assert state.entries[0].status is ContentRecordStatus.WITHDRAWN

    provider.snapshot = snapshot(record(version="1"), snapshot_id="revived-without-version")
    assert sync.synchronize().reason_code == "version-regression"
    provider.snapshot = snapshot(record(version="2"), snapshot_id="revived")
    assert sync.synchronize().status == "published"


def test_publisher_failure_keeps_pending_fence_and_can_recover() -> None:
    ledger = InMemoryContentSyncLedger()
    provider = SnapshotProvider(snapshot(record()))
    receipt = coordinator(provider, ledger, RejectingProjection()).synchronize()

    assert receipt.status == "blocked"
    assert receipt.reason_code == "projection-publication-failed"
    assert receipt.projection_version is None
    pending = ledger.load("tenant-a", "markdown-policy")
    assert pending is not None
    assert pending.phase is LedgerPhase.PENDING

    recovered = coordinator(provider, ledger, InMemorySearchProjection()).synchronize()
    finalized = ledger.load("tenant-a", "markdown-policy")
    assert recovered.status == "published"
    assert finalized is not None
    assert finalized.phase is LedgerPhase.FINALIZED


def test_rebuilds_projection_when_ledger_survives_but_active_index_is_missing() -> None:
    ledger = InMemoryContentSyncLedger()
    provider = SnapshotProvider(snapshot(record()))
    first = coordinator(provider, ledger).synchronize()
    replacement_projection = InMemorySearchProjection()

    rebuilt = coordinator(provider, ledger, replacement_projection).synchronize()

    assert first.status == "published"
    assert rebuilt.status == "published"
    assert replacement_projection.active_index is not None


def test_provider_failure_returns_public_safe_reason() -> None:
    class FailingProvider:
        tenant_id = "tenant-a"
        source_id = "markdown-policy"
        connection_level = QueryConnectionLevel.REFERENCE

        @staticmethod
        def load_snapshot():  # type: ignore[no-untyped-def]
            raise RuntimeError("secret endpoint and credentials")

    receipt = coordinator(FailingProvider(), InMemoryContentSyncLedger()).synchronize()
    assert receipt.status == "blocked"
    assert receipt.reason_code == "invalid-snapshot"
    assert "secret" not in receipt.model_dump_json()


def test_ledger_failure_returns_safe_degraded_receipt() -> None:
    class FailingLedger(InMemoryContentSyncLedger):
        def commit(self, state):  # type: ignore[no-untyped-def]
            if state.phase is LedgerPhase.FINALIZED:
                raise RuntimeError("private database path")
            super().commit(state)

    receipt = coordinator(SnapshotProvider(snapshot(record())), FailingLedger()).synchronize()
    assert receipt.status == "degraded"
    assert receipt.reason_code == "ledger-commit-failed"
    assert "private" not in receipt.model_dump_json()


def test_finalization_failure_preserves_high_water_mark_and_prevents_rollback() -> None:
    class FailV2FinalizationLedger(InMemoryContentSyncLedger):
        failed_once = False

        def commit(self, state):  # type: ignore[no-untyped-def]
            phase = getattr(state, "phase", "finalized")
            if (
                state.snapshot_id == "snapshot-v2"
                and phase == "finalized"
                and not self.failed_once
            ):
                self.failed_once = True
                raise RuntimeError("synthetic finalization failure")
            super().commit(state)

    ledger = FailV2FinalizationLedger()
    projection = InMemorySearchProjection()
    provider = SnapshotProvider(snapshot(record(version="1"), snapshot_id="snapshot-v1"))
    sync = coordinator(provider, ledger, projection)
    assert sync.synchronize().status == "published"

    provider.snapshot = snapshot(record(version="2"), snapshot_id="snapshot-v2")
    failed = sync.synchronize()
    v2_index = projection.active_index
    assert failed.status == "degraded"
    assert failed.reason_code == "ledger-commit-failed"
    assert v2_index is not None

    provider.snapshot = snapshot(record(version="1"), snapshot_id="rollback-v1")
    rollback = sync.synchronize()

    assert rollback.status == "blocked"
    assert rollback.reason_code == "version-regression"
    assert projection.active_index == v2_index

    provider.snapshot = snapshot(record(version="2"), snapshot_id="snapshot-v2")
    recovered = coordinator(provider, ledger, projection).synchronize()
    recovered_state = ledger.load("tenant-a", "markdown-policy")
    assert recovered.status == "published"
    assert projection.active_index == v2_index
    assert recovered_state is not None
    assert recovered_state.phase is LedgerPhase.FINALIZED


def test_two_coordinator_instances_share_source_single_flight() -> None:
    class SlowProjection(InMemorySearchProjection):
        def __init__(self) -> None:
            super().__init__()
            self.entered = Event()
            self.release = Event()

        def publish(self, index_version, chunks):  # type: ignore[no-untyped-def]
            self.entered.set()
            assert self.release.wait(timeout=2)
            return super().publish(index_version, chunks)

    ledger = InMemoryContentSyncLedger()
    projection = SlowProjection()
    provider = SnapshotProvider(snapshot(record()))
    first = coordinator(provider, ledger, projection)
    second = coordinator(provider, ledger, projection)
    receipts = []

    one = Thread(target=lambda: receipts.append(first.synchronize()))
    two = Thread(target=lambda: receipts.append(second.synchronize()))
    one.start()
    assert projection.entered.wait(timeout=2)
    two.start()
    time.sleep(0.05)
    projection.release.set()
    one.join(timeout=2)
    two.join(timeout=2)

    assert not one.is_alive() and not two.is_alive()
    assert sorted(receipt.status for receipt in receipts) == ["published", "unchanged"]


def test_ledger_read_failure_and_provider_identity_mismatch_fail_closed() -> None:
    class FailingReadLedger(InMemoryContentSyncLedger):
        def load(self, tenant_id, source_id):  # type: ignore[no-untyped-def]
            raise RuntimeError("private database path")

    provider = SnapshotProvider(snapshot(record()))
    receipt = coordinator(provider, FailingReadLedger()).synchronize()
    assert receipt.status == "blocked"
    assert receipt.reason_code == "ledger-read-failed"
    assert "private" not in receipt.model_dump_json()

    class WrongIdentityProvider(SnapshotProvider):
        @property
        def source_id(self) -> str:
            return "configured-source"

    receipt = coordinator(
        WrongIdentityProvider(snapshot(record())), InMemoryContentSyncLedger()
    ).synchronize()
    assert receipt.status == "blocked"
    assert receipt.reason_code == "invalid-snapshot"


def test_sqlite_ledger_round_trip(tmp_path) -> None:  # type: ignore[no-untyped-def]
    ledger = SQLiteContentSyncLedger(tmp_path / "state" / "sync.sqlite3")
    provider = SnapshotProvider(snapshot(record()))
    coordinator(provider, ledger).synchronize()

    restored = SQLiteContentSyncLedger(tmp_path / "state" / "sync.sqlite3").load(
        "tenant-a", "markdown-policy"
    )
    assert restored is not None
    assert restored.entries[0].group_id == "policy-1"



def test_sqlite_ledger_closes_each_connection(tmp_path, monkeypatch) -> None:
    import sqlite3

    opened = []
    connect = sqlite3.connect

    class TrackedConnection(sqlite3.Connection):
        closed = False

        def close(self) -> None:
            self.closed = True
            super().close()

    def tracked_connect(*args, **kwargs):
        db = connect(*args, factory=TrackedConnection, **kwargs)
        opened.append(db)
        return db

    monkeypatch.setattr(sqlite3, "connect", tracked_connect)
    ledger = SQLiteContentSyncLedger(tmp_path / "sync.sqlite3")
    assert ledger.load("missing", "source") is None
    assert len(opened) == 2
    assert all(db.closed for db in opened)


def test_receipt_uses_weakest_connection_level() -> None:
    class ProductionProjection(InMemorySearchProjection):
        connection_level = QueryConnectionLevel.PRODUCTION

    class ProductionEmbedding(DeterministicEmbeddingProvider):
        connection_level = QueryConnectionLevel.PRODUCTION

    provider = SnapshotProvider(snapshot(record()))
    receipt = ContentSyncCoordinator(
        provider=provider,
        ledger=InMemoryContentSyncLedger(),
        projection=ProductionProjection(),
        embedding_provider=ProductionEmbedding(),
    ).synchronize()

    assert receipt.connection_level is QueryConnectionLevel.REFERENCE
