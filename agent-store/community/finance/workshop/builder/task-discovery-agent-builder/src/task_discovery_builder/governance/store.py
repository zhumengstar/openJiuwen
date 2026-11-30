"""Tenant-scoped immutable registry for governance facts."""

from __future__ import annotations

import sqlite3
from contextlib import contextmanager
from pathlib import Path
from typing import TypeVar

from pydantic import BaseModel

from .canonical import canonical_json, canonical_sha256

T = TypeVar("T", bound=BaseModel)


class ImmutableFactConflict(RuntimeError):
    pass


class OperationReplayConflict(RuntimeError):
    pass


class BindingRevisionConflict(RuntimeError):
    pass


class GovernanceStore:
    def __init__(self, database: str | Path) -> None:
        path = Path(database)
        path.parent.mkdir(parents=True, exist_ok=True)
        self.database = str(path)
        self._initialize()

    @contextmanager
    def _session(self):
        connection = sqlite3.connect(self.database, timeout=30)
        connection.row_factory = sqlite3.Row
        connection.execute("PRAGMA busy_timeout=30000")
        try:
            connection.execute("BEGIN IMMEDIATE")
            yield connection
            connection.commit()
        except Exception:
            connection.rollback()
            raise
        finally:
            connection.close()

    def _initialize(self) -> None:
        with self._session() as connection:
            connection.executescript("""
                CREATE TABLE IF NOT EXISTS governance_facts (
                    tenant_id TEXT NOT NULL,
                    fact_type TEXT NOT NULL,
                    fact_id TEXT NOT NULL,
                    payload_sha256 TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    PRIMARY KEY (tenant_id, fact_type, fact_id)
                );
                CREATE TABLE IF NOT EXISTS governance_operations (
                    tenant_id TEXT NOT NULL,
                    operation_type TEXT NOT NULL,
                    operation_key TEXT NOT NULL,
                    request_sha256 TEXT NOT NULL,
                    result_type TEXT NOT NULL,
                    result_id TEXT NOT NULL,
                    PRIMARY KEY (tenant_id, operation_type, operation_key)
                );
                CREATE INDEX IF NOT EXISTS idx_governance_facts_type
                    ON governance_facts(tenant_id, fact_type, fact_id);
                CREATE TABLE IF NOT EXISTS routing_policy_bindings (
                    tenant_id TEXT NOT NULL,
                    purpose TEXT NOT NULL,
                    environment TEXT NOT NULL,
                    revision INTEGER NOT NULL,
                    fencing_token INTEGER NOT NULL,
                    payload_json TEXT NOT NULL,
                    PRIMARY KEY (tenant_id, purpose, environment)
                );
                CREATE TABLE IF NOT EXISTS routing_policy_binding_events (
                    tenant_id TEXT NOT NULL,
                    binding_id TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    PRIMARY KEY (tenant_id, binding_id)
                );
                CREATE TABLE IF NOT EXISTS routing_policy_binding_operations (
                    tenant_id TEXT NOT NULL,
                    purpose TEXT NOT NULL,
                    environment TEXT NOT NULL,
                    operation_key TEXT NOT NULL,
                    request_sha256 TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    PRIMARY KEY (tenant_id, purpose, environment, operation_key)
                );
            """)

    def put(
        self, *, tenant_id: str, fact_type: str, fact_id: str, value: BaseModel
    ) -> None:
        payload = canonical_json(value)
        digest = canonical_sha256(value)
        with self._session() as connection:
            row = connection.execute(
                "SELECT payload_sha256 FROM governance_facts WHERE tenant_id=? AND fact_type=? AND fact_id=?",
                (tenant_id, fact_type, fact_id),
            ).fetchone()
            if row is not None:
                if row["payload_sha256"] != digest:
                    raise ImmutableFactConflict(f"{fact_type}:{fact_id}")
                return
            connection.execute(
                "INSERT INTO governance_facts VALUES (?, ?, ?, ?, ?)",
                (tenant_id, fact_type, fact_id, digest, payload),
            )

    def bind_operation(
        self,
        *,
        tenant_id: str,
        operation_type: str,
        operation_key: str,
        request: BaseModel | dict,
        result_type: str,
        result_id: str,
    ) -> str:
        digest = canonical_sha256(request)
        with self._session() as connection:
            row = connection.execute(
                "SELECT request_sha256, result_id FROM governance_operations "
                "WHERE tenant_id=? AND operation_type=? AND operation_key=?",
                (tenant_id, operation_type, operation_key),
            ).fetchone()
            if row is not None:
                if row["request_sha256"] != digest:
                    raise OperationReplayConflict(operation_key)
                return str(row["result_id"])
            connection.execute(
                "INSERT INTO governance_operations VALUES (?, ?, ?, ?, ?, ?)",
                (
                    tenant_id,
                    operation_type,
                    operation_key,
                    digest,
                    result_type,
                    result_id,
                ),
            )
        return result_id

    def get(self, *, tenant_id: str, fact_type: str, fact_id: str, model: type[T]) -> T:
        with self._session() as connection:
            row = connection.execute(
                "SELECT payload_json FROM governance_facts WHERE tenant_id=? AND fact_type=? AND fact_id=?",
                (tenant_id, fact_type, fact_id),
            ).fetchone()
        if row is None:
            raise KeyError(fact_id)
        return model.model_validate_json(row["payload_json"])

    def list(self, *, tenant_id: str, fact_type: str, model: type[T]) -> tuple[T, ...]:
        with self._session() as connection:
            rows = connection.execute(
                "SELECT payload_json FROM governance_facts WHERE tenant_id=? AND fact_type=? ORDER BY fact_id",
                (tenant_id, fact_type),
            ).fetchall()
        return tuple(model.model_validate_json(row["payload_json"]) for row in rows)

    def get_policy_binding(
        self,
        *,
        tenant_id: str,
        purpose: str,
        environment: str,
        model: type[T],
    ) -> T:
        with self._session() as connection:
            row = connection.execute(
                "SELECT payload_json FROM routing_policy_bindings "
                "WHERE tenant_id=? AND purpose=? AND environment=?",
                (tenant_id, purpose, environment),
            ).fetchone()
        if row is None:
            raise KeyError(f"{purpose}:{environment}")
        return model.model_validate_json(row["payload_json"])

    def cas_policy_binding(
        self,
        *,
        tenant_id: str,
        purpose: str,
        environment: str,
        expected_revision: int,
        operation_key: str,
        request: BaseModel | dict,
        value: T,
        model: type[T],
    ) -> T:
        """Atomically publish a monotonic binding and its append-only event."""

        request_digest = canonical_sha256(request)
        payload = canonical_json(value)
        revision = int(getattr(value, "revision"))
        fencing_token = int(getattr(value, "fencing_token"))
        binding_id = str(getattr(value, "binding_id"))
        with self._session() as connection:
            operation = connection.execute(
                "SELECT request_sha256, payload_json "
                "FROM routing_policy_binding_operations "
                "WHERE tenant_id=? AND purpose=? AND environment=? AND operation_key=?",
                (tenant_id, purpose, environment, operation_key),
            ).fetchone()
            if operation is not None:
                if operation["request_sha256"] != request_digest:
                    raise OperationReplayConflict(operation_key)
                return model.model_validate_json(operation["payload_json"])

            current = connection.execute(
                "SELECT revision, fencing_token FROM routing_policy_bindings "
                "WHERE tenant_id=? AND purpose=? AND environment=?",
                (tenant_id, purpose, environment),
            ).fetchone()
            current_revision = 0 if current is None else int(current["revision"])
            current_fence = 0 if current is None else int(current["fencing_token"])
            if current_revision != expected_revision:
                raise BindingRevisionConflict(
                    f"expected revision {expected_revision}, found {current_revision}"
                )
            if revision != current_revision + 1 or fencing_token <= current_fence:
                raise BindingRevisionConflict("binding revision/fence must advance")

            connection.execute(
                "INSERT INTO routing_policy_bindings "
                "(tenant_id,purpose,environment,revision,fencing_token,payload_json) "
                "VALUES (?,?,?,?,?,?) "
                "ON CONFLICT(tenant_id,purpose,environment) DO UPDATE SET "
                "revision=excluded.revision,fencing_token=excluded.fencing_token,"
                "payload_json=excluded.payload_json",
                (
                    tenant_id,
                    purpose,
                    environment,
                    revision,
                    fencing_token,
                    payload,
                ),
            )
            connection.execute(
                "INSERT INTO routing_policy_binding_events VALUES (?,?,?)",
                (tenant_id, binding_id, payload),
            )
            connection.execute(
                "INSERT INTO routing_policy_binding_operations VALUES (?,?,?,?,?,?)",
                (
                    tenant_id,
                    purpose,
                    environment,
                    operation_key,
                    request_digest,
                    payload,
                ),
            )
        return value

    def list_policy_binding_events(
        self, *, tenant_id: str, model: type[T]
    ) -> tuple[T, ...]:
        with self._session() as connection:
            rows = connection.execute(
                "SELECT payload_json FROM routing_policy_binding_events "
                "WHERE tenant_id=? ORDER BY rowid",
                (tenant_id,),
            ).fetchall()
        return tuple(model.model_validate_json(row["payload_json"]) for row in rows)
