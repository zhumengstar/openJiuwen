"""Rebuildable in-memory and SQLite content synchronization ledgers."""

from __future__ import annotations

import json
import sqlite3
from contextlib import closing, contextmanager
from collections.abc import Iterator
from pathlib import Path

from .models import LedgerState


class InMemoryContentSyncLedger:
    def __init__(self) -> None:
        self._states: dict[tuple[str, str], LedgerState] = {}

    def load(self, tenant_id: str, source_id: str) -> LedgerState | None:
        return self._states.get((tenant_id, source_id))

    def commit(self, state: LedgerState) -> None:
        self._states[(state.tenant_id, state.source_id)] = state


class SQLiteContentSyncLedger:
    """Small durable ledger; authoritative source bodies remain upstream."""

    def __init__(self, path: str | Path) -> None:
        self._path = Path(path)
        self._path.parent.mkdir(parents=True, exist_ok=True)
        with self._transaction() as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.execute(
                "CREATE TABLE IF NOT EXISTS content_sync_ledger ("
                "tenant_id TEXT NOT NULL, source_id TEXT NOT NULL, "
                "state_json TEXT NOT NULL, PRIMARY KEY (tenant_id, source_id))"
            )

    @contextmanager
    def _transaction(self) -> Iterator[sqlite3.Connection]:
        """Commit on success, roll back on failure, and always close the connection."""
        with closing(sqlite3.connect(self._path)) as db:
            with db:
                yield db

    def load(self, tenant_id: str, source_id: str) -> LedgerState | None:
        with self._transaction() as connection:
            row = connection.execute(
                "SELECT state_json FROM content_sync_ledger WHERE tenant_id=? AND source_id=?",
                (tenant_id, source_id),
            ).fetchone()
        return None if row is None else LedgerState.model_validate_json(row[0])

    def commit(self, state: LedgerState) -> None:
        payload = json.dumps(state.model_dump(mode="json"), ensure_ascii=False, sort_keys=True)
        with self._transaction() as connection:
            connection.execute(
                """
                INSERT INTO content_sync_ledger (tenant_id, source_id, state_json)
                VALUES (?, ?, ?)
                ON CONFLICT(tenant_id, source_id) DO UPDATE SET state_json=excluded.state_json
                """,
                (state.tenant_id, state.source_id, payload),
            )
