"""SQLite registry connection lifecycle and missing-key behavior."""

import sqlite3

import pytest

from task_discovery_builder.source.registry import ConnectorRegistry


def test_registry_closes_connections(tmp_path, monkeypatch) -> None:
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
    registry = ConnectorRegistry(tmp_path / "registry.sqlite3")
    assert registry.list() == ()
    with pytest.raises(KeyError):
        registry.get("missing")
    assert len(opened) == 3
    assert all(db.closed for db in opened)
