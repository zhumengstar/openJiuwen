"""Replaceable ports for source snapshots and their rebuildable ledger."""

from __future__ import annotations

from typing import Protocol

from ..models import QueryConnectionLevel
from .models import ContentSourceSnapshot, LedgerState


class ContentSnapshotProvider(Protocol):
    connection_level: QueryConnectionLevel | str
    tenant_id: str
    source_id: str

    def load_snapshot(self) -> ContentSourceSnapshot:
        ...


class ContentSyncLedger(Protocol):
    def load(self, tenant_id: str, source_id: str) -> LedgerState | None:
        ...

    def commit(self, state: LedgerState) -> None:
        ...
