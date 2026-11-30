"""SQLite connector registry containing no credentials or endpoints."""

from __future__ import annotations

import json
import sqlite3
from contextlib import closing, contextmanager
from collections.abc import Iterator
from pathlib import Path

from .models import ConnectorDefinition


class ConnectorRegistry:
    """Persist versioned, credential-free connector definitions."""

    def __init__(self, database: str | Path):
        self.database = str(database)
        self._initialize()

    @contextmanager
    def _session(self) -> Iterator[sqlite3.Connection]:
        """Use SQLite transaction semantics and close after every operation."""
        with closing(sqlite3.connect(self.database)) as db:
            db.row_factory = sqlite3.Row
            with db:
                yield db

    def _initialize(self) -> None:
        with self._session() as connection:
            connection.execute(
                """
                CREATE TABLE IF NOT EXISTS source_connectors (
                    connector_id TEXT PRIMARY KEY,
                    definition_json TEXT NOT NULL,
                    mapping_version TEXT NOT NULL,
                    publish_status TEXT NOT NULL
                )
                """
            )

    def register(self, definition: ConnectorDefinition) -> ConnectorDefinition:
        serialized = definition.model_dump_json()
        lowered = serialized.lower()
        forbidden = ("password", "api_key", "apikey", "secret", "token", "://")
        if any(item in lowered for item in forbidden):
            raise ValueError("connector definitions cannot contain credentials or endpoints")
        with self._session() as connection:
            connection.execute(
                """
                INSERT INTO source_connectors(
                    connector_id, definition_json, mapping_version, publish_status
                ) VALUES (?, ?, ?, ?)
                ON CONFLICT(connector_id) DO UPDATE SET
                    definition_json=excluded.definition_json,
                    mapping_version=excluded.mapping_version,
                    publish_status=excluded.publish_status
                """,
                (
                    definition.connector_id,
                    serialized,
                    definition.mapping_version,
                    definition.publish_status,
                ),
            )
        return definition

    def get(self, connector_id: str) -> ConnectorDefinition:
        with self._session() as connection:
            row = connection.execute(
                "SELECT definition_json FROM source_connectors WHERE connector_id=?",
                (connector_id,),
            ).fetchone()
        if row is None:
            raise KeyError(connector_id)
        return ConnectorDefinition.model_validate_json(row["definition_json"])

    def list(self) -> tuple[ConnectorDefinition, ...]:
        with self._session() as connection:
            rows = connection.execute(
                "SELECT definition_json FROM source_connectors ORDER BY connector_id"
            ).fetchall()
        return tuple(
            ConnectorDefinition.model_validate(json.loads(row["definition_json"]))
            for row in rows
        )
