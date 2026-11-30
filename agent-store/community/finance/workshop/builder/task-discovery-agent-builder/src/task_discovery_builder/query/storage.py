"""SQLite persistence for idempotent, resumable query runs."""

from __future__ import annotations

import hashlib
import json
import sqlite3
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path

from task_discovery_builder.source import AccessContext

from .decomposition import normalize_question
from .models import (
    AnswerEnvelope,
    BudgetReceipt,
    ConflictDecision,
    EvidenceLink,
    ExecutionNode,
    ExecutionNodeStatus,
    ModelInvocationReceipt,
    QueryProgressEvent,
    QueryRequest,
    QueryStatus,
    SearchCandidate,
    StageTiming,
    utc_now,
)


TERMINAL_EVENT_STATUSES = {
    "complete",
    "degraded",
    "insufficient",
    "needs-input",
    "failed",
    "cancelled",
}


def _is_terminal_event(event: QueryProgressEvent) -> bool:
    return event.stage == "answer" and event.status in TERMINAL_EVENT_STATUSES


def access_fingerprint(request: QueryRequest) -> str:
    payload = "|".join(
        (
            request.tenant_id,
            request.principal_id,
            request.purpose,
            ",".join(sorted(request.scopes)),
            request.policy_version,
            normalize_question(request.question),
            request.profile_id,
            request.profile_version,
            request.locale,
            request.timezone,
            json.dumps(request.time_range, ensure_ascii=False),
            json.dumps(request.included_source_kinds, ensure_ascii=False),
            request.personal_scope,
            (
                request.personal_choice.model_dump_json()
                if request.personal_choice is not None else ""
            ),
            request.idempotency_key,
        )
    )
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


class QueryRunStore:
    def __init__(self, path: str | Path) -> None:
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self._migrate()

    @contextmanager
    def _session(self):
        connection = sqlite3.connect(self.path, timeout=30)
        connection.row_factory = sqlite3.Row
        try:
            yield connection
            connection.commit()
        except Exception:
            connection.rollback()
            raise
        finally:
            connection.close()

    def _migrate(self) -> None:
        with self._session() as connection:
            connection.executescript(
                """
                CREATE TABLE IF NOT EXISTS query_runs (
                    run_id TEXT PRIMARY KEY,
                    query_id TEXT NOT NULL,
                    access_fingerprint TEXT NOT NULL UNIQUE,
                    tenant_id TEXT NOT NULL,
                    principal_id TEXT NOT NULL,
                    purpose TEXT NOT NULL,
                    request_json TEXT NOT NULL,
                    answer_json TEXT NOT NULL,
                    status TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    cancel_requested INTEGER NOT NULL DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS query_events (
                    run_id TEXT NOT NULL,
                    sequence INTEGER NOT NULL,
                    event_json TEXT NOT NULL,
                    PRIMARY KEY (run_id, sequence),
                    FOREIGN KEY (run_id) REFERENCES query_runs(run_id)
                );
                CREATE TABLE IF NOT EXISTS query_conflict_decisions (
                    decision_id TEXT PRIMARY KEY,
                    tenant_id TEXT NOT NULL,
                    principal_id TEXT NOT NULL,
                    purpose TEXT NOT NULL,
                    run_id TEXT NOT NULL,
                    conflict_id TEXT NOT NULL,
                    decision_key TEXT NOT NULL,
                    decision_json TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    UNIQUE (
                        tenant_id, principal_id, purpose,
                        run_id, conflict_id, decision_key
                    ),
                    FOREIGN KEY (run_id) REFERENCES query_runs(run_id)
                );
                CREATE TABLE IF NOT EXISTS query_execution_nodes (
                    tenant_id TEXT NOT NULL,
                    principal_id TEXT NOT NULL,
                    purpose TEXT NOT NULL,
                    run_id TEXT NOT NULL,
                    node_id TEXT NOT NULL,
                    status TEXT NOT NULL,
                    lease_owner TEXT,
                    lease_expires_at TEXT,
                    attempt INTEGER NOT NULL DEFAULT 0,
                    node_json TEXT NOT NULL,
                    checkpoint_json TEXT,
                    updated_at TEXT NOT NULL,
                    PRIMARY KEY (tenant_id, principal_id, purpose, run_id, node_id),
                    FOREIGN KEY (run_id) REFERENCES query_runs(run_id)
                );
                CREATE INDEX IF NOT EXISTS idx_query_execution_nodes_run
                    ON query_execution_nodes (run_id, status);
                CREATE TABLE IF NOT EXISTS query_model_invocations (
                    receipt_id TEXT PRIMARY KEY,
                    tenant_id TEXT NOT NULL,
                    principal_id TEXT NOT NULL,
                    purpose TEXT NOT NULL,
                    run_id TEXT NOT NULL,
                    node_id TEXT NOT NULL,
                    receipt_json TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (run_id) REFERENCES query_runs(run_id)
                );
                CREATE INDEX IF NOT EXISTS idx_query_model_invocations_run
                    ON query_model_invocations (run_id, node_id);
                """
            )
            columns = {
                row["name"]
                for row in connection.execute("PRAGMA table_info(query_runs)").fetchall()
            }
            if "cancel_requested" not in columns:
                connection.execute(
                    "ALTER TABLE query_runs ADD COLUMN cancel_requested "
                    "INTEGER NOT NULL DEFAULT 0"
                )
            node_info = connection.execute("PRAGMA table_info(query_execution_nodes)").fetchall()
            node_columns = {row["name"] for row in node_info}
            if "checkpoint_json" not in node_columns:
                connection.execute(
                    "ALTER TABLE query_execution_nodes ADD COLUMN checkpoint_json TEXT"
                )

    def find(self, request: QueryRequest) -> AnswerEnvelope | None:
        fingerprint = access_fingerprint(request)
        with self._session() as connection:
            row = connection.execute(
                "SELECT answer_json FROM query_runs WHERE access_fingerprint=?",
                (fingerprint,),
            ).fetchone()
        if row is None:
            return None
        return AnswerEnvelope.model_validate_json(row["answer_json"]).model_copy(update={"replayed": True})

    def reserve(self, request: QueryRequest, answer: AnswerEnvelope) -> tuple[AnswerEnvelope, bool]:
        """Atomically reserve one run for an idempotency fingerprint."""
        with self._session() as connection:
            cursor = connection.execute(
                """
                INSERT OR IGNORE INTO query_runs (
                    run_id, query_id, access_fingerprint, tenant_id, principal_id,
                    purpose, request_json, answer_json, status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    answer.run_id,
                    answer.query_id,
                    access_fingerprint(request),
                    request.tenant_id,
                    request.principal_id,
                    request.purpose,
                    request.model_dump_json(),
                    answer.model_dump_json(),
                    answer.status,
                    answer.created_at,
                ),
            )
            if cursor.rowcount:
                connection.executemany(
                    "INSERT INTO query_events (run_id, sequence, event_json) VALUES (?, ?, ?)",
                    [(answer.run_id, event.sequence, event.model_dump_json()) for event in answer.events],
                )
                return answer, True
            row = connection.execute(
                "SELECT answer_json FROM query_runs WHERE access_fingerprint=?",
                (access_fingerprint(request),),
            ).fetchone()
        if row is None:
            raise RuntimeError("idempotent query reservation disappeared")
        existing = AnswerEnvelope.model_validate_json(row["answer_json"])
        return existing.model_copy(update={"replayed": True}), False

    def append_event(self, run_id: str, event: QueryProgressEvent) -> None:
        with self._session() as connection:
            connection.execute(
                """
                INSERT OR IGNORE INTO query_events (run_id, sequence, event_json)
                SELECT ?, ?, ? WHERE EXISTS (
                    SELECT 1 FROM query_runs WHERE run_id=? AND status='running'
                )
                """,
                (run_id, event.sequence, event.model_dump_json(), run_id),
            )

    def update_answer(self, answer: AnswerEnvelope) -> bool:
        with self._session() as connection:
            cursor = connection.execute(
                """
                UPDATE query_runs SET answer_json=?, status=?
                WHERE run_id=? AND cancel_requested=0
                  AND (status='running' OR (status='needs-input' AND ?='complete'))
                """,
                (
                    answer.model_dump_json(),
                    answer.status,
                    answer.run_id,
                    answer.status,
                ),
            )
        return bool(cursor.rowcount)

    def expire(
        self,
        run_id: str,
        context: AccessContext,
        *,
        elapsed_ms: int,
        gap: str,
    ) -> tuple[AnswerEnvelope, bool]:
        """Atomically publish one deadline terminal and fence late workers."""

        with self._session() as connection:
            connection.execute("BEGIN IMMEDIATE")
            row = connection.execute(
                """SELECT answer_json, request_json, status FROM query_runs
                   WHERE run_id=? AND tenant_id=? AND principal_id=? AND purpose=?""",
                (run_id, context.tenant_id, context.principal_id, context.purpose),
            ).fetchone()
            if row is None:
                raise KeyError(run_id)
            request = QueryRequest.model_validate_json(row["request_json"])
            if request.policy_version != context.policy_version or not set(
                request.scopes
            ) <= set(context.scopes):
                raise KeyError(run_id)
            answer = AnswerEnvelope.model_validate_json(row["answer_json"])
            if row["status"] != QueryStatus.RUNNING.value:
                return answer, False
            event_rows = connection.execute(
                "SELECT event_json FROM query_events WHERE run_id=? ORDER BY sequence",
                (run_id,),
            ).fetchall()
            recorded_events = [
                QueryProgressEvent.model_validate_json(item["event_json"])
                for item in event_rows
            ]
            events = [item for item in recorded_events if not _is_terminal_event(item)]
            connection.executemany(
                "DELETE FROM query_events WHERE run_id=? AND sequence=?",
                (
                    (run_id, item.sequence)
                    for item in recorded_events
                    if _is_terminal_event(item)
                ),
            )
            sequence = max((item.sequence for item in events), default=0) + 1
            completed_at = utc_now()
            node_rows = connection.execute(
                """SELECT node_id, node_json, checkpoint_json FROM query_execution_nodes
                   WHERE tenant_id=? AND principal_id=? AND purpose=? AND run_id=?
                   ORDER BY rowid""",
                (context.tenant_id, context.principal_id, context.purpose, run_id),
            ).fetchall()
            evidence_by_id = {item.evidence_id: item for item in answer.evidence}
            terminal_nodes: list[ExecutionNode] = []
            for node_row in node_rows:
                node = ExecutionNode.model_validate_json(node_row["node_json"])
                if (
                    node.node_kind == "deep-search-objective"
                    and node.status == ExecutionNodeStatus.COMPLETE
                    and node_row["checkpoint_json"]
                ):
                    try:
                        checkpoint = json.loads(node_row["checkpoint_json"])
                    except (TypeError, ValueError):
                        checkpoint = None
                    if isinstance(checkpoint, list):
                        for item in checkpoint:
                            try:
                                candidate = SearchCandidate.model_validate(item)
                            except (TypeError, ValueError):
                                continue
                            evidence_by_id.setdefault(
                                candidate.doc_id,
                                EvidenceLink(
                                    evidence_id=candidate.doc_id,
                                    source_kind=candidate.source_kind,
                                    connector_id=candidate.provider,
                                    title=candidate.title,
                                    locator=candidate.locator,
                                    snippet=candidate.summary,
                                    observed_at=candidate.observed_at,
                                    source_version=candidate.source_version or None,
                                ),
                            )
                if node.status not in {
                    ExecutionNodeStatus.COMPLETE,
                    ExecutionNodeStatus.FAILED,
                    ExecutionNodeStatus.SKIPPED,
                    ExecutionNodeStatus.CANCELLED,
                }:
                    node = node.model_copy(update={
                        "status": ExecutionNodeStatus.SKIPPED,
                        "lease_owner": None,
                        "lease_expires_at": None,
                        "completed_at": completed_at,
                    })
                    connection.execute(
                        """UPDATE query_execution_nodes
                           SET status='skipped', lease_owner=NULL, lease_expires_at=NULL,
                               node_json=?, updated_at=?
                           WHERE run_id=? AND node_id=?""",
                        (node.model_dump_json(), completed_at, run_id, node.node_id),
                    )
                terminal_nodes.append(node)
            status = QueryStatus.DEGRADED if evidence_by_id else QueryStatus.INSUFFICIENT
            event = QueryProgressEvent(
                query_id=answer.query_id,
                sequence=sequence,
                event_id=f"{answer.query_id}:{sequence}",
                stage="answer",
                status=status.value,
                summary=gap,
            )
            completed_rounds = [
                item for item in events if item.stage == "round-assessed"
            ]
            budget = answer.budget or BudgetReceipt(
                provider_calls=sum(
                    item.counts.get("attempts", 0) for item in completed_rounds
                ),
                recalled_candidates=sum(
                    item.counts.get("retained", 0) for item in completed_rounds
                ),
                elapsed_ms=elapsed_ms,
                limit_provider_calls=answer.plan.provider_budget if answer.plan else 0,
                limit_candidates=answer.plan.max_candidates if answer.plan else 0,
                counts_finalized=False,
                rounds_used=max(
                    (item.counts.get("round", 0) for item in completed_rounds),
                    default=0,
                ),
                limit_rounds=answer.plan.max_rounds if answer.plan else 0,
            )
            terminal = answer.model_copy(
                update={
                    "status": status,
                    "summary": gap,
                    "gaps": tuple(dict.fromkeys((*answer.gaps, gap))),
                    "evidence": tuple(evidence_by_id.values()),
                    "events": tuple(events + [event]),
                    "execution_nodes": tuple(terminal_nodes),
                    "budget": budget.model_copy(
                        update={
                            "elapsed_ms": elapsed_ms,
                            "counts_finalized": False,
                            "stop_reason": "total-deadline-exceeded",
                        }
                    ),
                    "stage_timings": tuple(answer.stage_timings)
                    + (StageTiming(stage="deep-search-total", total_ms=elapsed_ms),),
                    "completed_at": completed_at,
                }
            )
            connection.execute(
                """UPDATE query_runs SET cancel_requested=1, answer_json=?, status=?
                   WHERE run_id=? AND status='running'""",
                (terminal.model_dump_json(), status.value, run_id),
            )
            connection.execute(
                "INSERT INTO query_events (run_id, sequence, event_json) VALUES (?, ?, ?)",
                (run_id, sequence, event.model_dump_json()),
            )
            return terminal, True

    def save_execution_nodes(
        self,
        request: QueryRequest,
        run_id: str,
        nodes: tuple[ExecutionNode, ...],
    ) -> None:
        """Idempotently seed access-bound durable nodes for one reserved run."""

        if any(node.run_id != run_id for node in nodes):
            raise ValueError("execution node run binding mismatch")
        with self._session() as connection:
            row = connection.execute(
                "SELECT access_fingerprint, status FROM query_runs WHERE run_id=?",
                (run_id,),
            ).fetchone()
            if row is None or row["access_fingerprint"] != access_fingerprint(request):
                raise KeyError(run_id)
            if row["status"] != QueryStatus.RUNNING.value:
                return
            connection.executemany(
                """
                INSERT OR IGNORE INTO query_execution_nodes (
                    tenant_id, principal_id, purpose, run_id, node_id, status,
                    lease_owner, lease_expires_at, attempt, node_json, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    (
                        request.tenant_id,
                        request.principal_id,
                        request.purpose,
                        run_id,
                        node.node_id,
                        node.status,
                        node.lease_owner,
                        node.lease_expires_at,
                        node.attempt,
                        node.model_dump_json(),
                        utc_now(),
                    )
                    for node in nodes
                ),
            )

    def record_model_receipts(
        self,
        request: QueryRequest,
        run_id: str,
        receipts: tuple[ModelInvocationReceipt, ...],
    ) -> None:
        """Persist safe receipts without prompt bodies, model output or secrets."""

        if any(receipt.run_id != run_id for receipt in receipts):
            raise ValueError("model receipt run binding mismatch")
        with self._session() as connection:
            row = connection.execute(
                "SELECT access_fingerprint FROM query_runs WHERE run_id=?",
                (run_id,),
            ).fetchone()
            if row is None or row["access_fingerprint"] != access_fingerprint(request):
                raise KeyError(run_id)
            connection.executemany(
                """
                INSERT OR IGNORE INTO query_model_invocations (
                    receipt_id, tenant_id, principal_id, purpose, run_id,
                    node_id, receipt_json, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    (
                        receipt.receipt_id,
                        request.tenant_id,
                        request.principal_id,
                        request.purpose,
                        run_id,
                        receipt.node_id,
                        receipt.model_dump_json(),
                        utc_now(),
                    )
                    for receipt in receipts
                ),
            )

    def list_execution_nodes(
        self,
        run_id: str,
        context: AccessContext,
    ) -> tuple[ExecutionNode, ...]:
        if self.get(run_id, context) is None:
            return ()
        with self._session() as connection:
            rows = connection.execute(
                """
                SELECT node_json FROM query_execution_nodes
                WHERE tenant_id=? AND principal_id=? AND purpose=? AND run_id=?
                ORDER BY rowid
                """,
                (context.tenant_id, context.principal_id, context.purpose, run_id),
            ).fetchall()
        return tuple(ExecutionNode.model_validate_json(row["node_json"]) for row in rows)

    def list_model_receipts(
        self,
        run_id: str,
        context: AccessContext,
    ) -> tuple[ModelInvocationReceipt, ...]:
        if self.get(run_id, context) is None:
            return ()
        with self._session() as connection:
            rows = connection.execute(
                """
                SELECT receipt_json FROM query_model_invocations
                WHERE tenant_id=? AND principal_id=? AND purpose=? AND run_id=?
                ORDER BY rowid
                """,
                (context.tenant_id, context.principal_id, context.purpose, run_id),
            ).fetchall()
        return tuple(
            ModelInvocationReceipt.model_validate_json(row["receipt_json"])
            for row in rows
        )

    def claim_execution_node(
        self,
        run_id: str,
        node_id: str,
        *,
        worker_id: str,
        lease_seconds: int,
        context: AccessContext,
    ) -> ExecutionNode | None:
        """Claim one ready node with compare-and-swap lease semantics."""

        if lease_seconds < 1:
            raise ValueError("lease_seconds must be positive")
        if self.get(run_id, context) is None:
            return None
        now = datetime.now(timezone.utc)
        now_text = now.isoformat()
        lease_expires_at = (now + timedelta(seconds=lease_seconds)).isoformat()
        with self._session() as connection:
            connection.execute("BEGIN IMMEDIATE")
            run = connection.execute(
                """
                SELECT status, cancel_requested FROM query_runs
                WHERE run_id=? AND tenant_id=? AND principal_id=? AND purpose=?
                """,
                (run_id, context.tenant_id, context.principal_id, context.purpose),
            ).fetchone()
            if run is None or run["status"] != "running" or run["cancel_requested"]:
                return None
            row = connection.execute(
                """
                SELECT node_json, status, lease_expires_at FROM query_execution_nodes
                WHERE tenant_id=? AND principal_id=? AND purpose=?
                  AND run_id=? AND node_id=?
                """,
                (context.tenant_id, context.principal_id, context.purpose, run_id, node_id),
            ).fetchone()
            if row is None:
                return None
            node = ExecutionNode.model_validate_json(row["node_json"])
            if node.status in {
                ExecutionNodeStatus.COMPLETE,
                ExecutionNodeStatus.SKIPPED,
                ExecutionNodeStatus.FAILED,
                ExecutionNodeStatus.CANCELLED,
            }:
                return None
            lease_expired = not row["lease_expires_at"] or row["lease_expires_at"] <= now_text
            if node.status == ExecutionNodeStatus.RUNNING and not lease_expired:
                return None
            dependency_rows = connection.execute(
                """
                SELECT node_id, status FROM query_execution_nodes
                WHERE tenant_id=? AND principal_id=? AND purpose=? AND run_id=?
                """,
                (context.tenant_id, context.principal_id, context.purpose, run_id),
            ).fetchall()
            accepted_dependency_states = (
                {"complete", "skipped", "failed"}
                if node.node_kind == "answer-synthesis"
                else {"complete"}
            )
            completed = {
                item["node_id"]
                for item in dependency_rows
                if item["status"] in accepted_dependency_states
            }
            if not set(node.depends_on) <= completed:
                return None
            claimed = node.model_copy(
                update={
                    "status": ExecutionNodeStatus.RUNNING,
                    "lease_owner": worker_id,
                    "lease_expires_at": lease_expires_at,
                    "attempt": node.attempt + 1,
                    "started_at": node.started_at or now_text,
                }
            )
            connection.execute(
                """
                UPDATE query_execution_nodes
                SET status='running', lease_owner=?, lease_expires_at=?,
                    attempt=?, node_json=?, updated_at=?
                WHERE tenant_id=? AND principal_id=? AND purpose=?
                  AND run_id=? AND node_id=?
                """,
                (
                    worker_id,
                    lease_expires_at,
                    claimed.attempt,
                    claimed.model_dump_json(),
                    now_text,
                    context.tenant_id,
                    context.principal_id,
                    context.purpose,
                    run_id,
                    node_id,
                ),
            )
            return claimed

    def finish_execution_node(
        self,
        run_id: str,
        node_id: str,
        *,
        worker_id: str,
        context: AccessContext,
        status: ExecutionNodeStatus = ExecutionNodeStatus.COMPLETE,
        checkpoint_digest: str | None = None,
        output_refs: tuple[str, ...] = (),
        checkpoint_payload: object | None = None,
    ) -> ExecutionNode | None:
        if status not in {
            ExecutionNodeStatus.CHECKPOINTED,
            ExecutionNodeStatus.COMPLETE,
            ExecutionNodeStatus.SKIPPED,
            ExecutionNodeStatus.FAILED,
            ExecutionNodeStatus.CANCELLED,
        }:
            raise ValueError("invalid execution node terminal/checkpoint status")
        if self.get(run_id, context) is None:
            return None
        with self._session() as connection:
            row = connection.execute(
                """
                SELECT node_json FROM query_execution_nodes
                WHERE tenant_id=? AND principal_id=? AND purpose=?
                  AND run_id=? AND node_id=? AND status='running' AND lease_owner=?
                """,
                (
                    context.tenant_id,
                    context.principal_id,
                    context.purpose,
                    run_id,
                    node_id,
                    worker_id,
                ),
            ).fetchone()
            if row is None:
                return None
            node = ExecutionNode.model_validate_json(row["node_json"])
            completed_at = utc_now() if status != ExecutionNodeStatus.CHECKPOINTED else None
            serialized_checkpoint = (
                json.dumps(checkpoint_payload, ensure_ascii=False, sort_keys=True)
                if checkpoint_payload is not None
                else None
            )
            digest = checkpoint_digest
            if digest is None and serialized_checkpoint is not None:
                digest = "sha256:" + hashlib.sha256(
                    serialized_checkpoint.encode("utf-8")
                ).hexdigest()
            updated = node.model_copy(
                update={
                    "status": status,
                    "lease_owner": None,
                    "lease_expires_at": None,
                    "checkpoint_digest": digest or node.checkpoint_digest,
                    "output_refs": output_refs or node.output_refs,
                    "completed_at": completed_at,
                }
            )
            connection.execute(
                """
                UPDATE query_execution_nodes
                SET status=?, lease_owner=NULL, lease_expires_at=NULL,
                    node_json=?, checkpoint_json=COALESCE(?, checkpoint_json), updated_at=?
                WHERE tenant_id=? AND principal_id=? AND purpose=?
                  AND run_id=? AND node_id=? AND status='running' AND lease_owner=?
                """,
                (
                    status,
                    updated.model_dump_json(),
                    serialized_checkpoint,
                    utc_now(),
                    context.tenant_id,
                    context.principal_id,
                    context.purpose,
                    run_id,
                    node_id,
                    worker_id,
                ),
            )
            return updated

    def terminalize_unfinished_nodes(
        self,
        run_id: str,
        context: AccessContext,
        *,
        status: ExecutionNodeStatus,
        reason: str,
        exclude_node_ids: frozenset[str] = frozenset(),
    ) -> tuple[ExecutionNode, ...]:
        """Move all unfinished nodes to one explicit terminal state."""

        if status not in {
            ExecutionNodeStatus.SKIPPED,
            ExecutionNodeStatus.FAILED,
            ExecutionNodeStatus.CANCELLED,
        }:
            raise ValueError("unfinished nodes require skipped, failed or cancelled")
        if self.get(run_id, context) is None:
            return ()
        completed_at = utc_now()
        updated_nodes: list[ExecutionNode] = []
        with self._session() as connection:
            rows = connection.execute(
                """
                SELECT node_id, node_json FROM query_execution_nodes
                WHERE tenant_id=? AND principal_id=? AND purpose=? AND run_id=?
                  AND status IN ('pending', 'running', 'checkpointed')
                ORDER BY rowid
                """,
                (context.tenant_id, context.principal_id, context.purpose, run_id),
            ).fetchall()
            for row in rows:
                if row["node_id"] in exclude_node_ids:
                    continue
                node = ExecutionNode.model_validate_json(row["node_json"])
                updated = node.model_copy(
                    update={
                        "status": status,
                        "lease_owner": None,
                        "lease_expires_at": None,
                        "completed_at": completed_at,
                        "output_refs": (*node.output_refs, f"terminal-reason:{reason}"),
                    }
                )
                connection.execute(
                    """
                    UPDATE query_execution_nodes
                    SET status=?, lease_owner=NULL, lease_expires_at=NULL,
                        node_json=?, updated_at=?
                    WHERE tenant_id=? AND principal_id=? AND purpose=?
                      AND run_id=? AND node_id=?
                    """,
                    (
                        status,
                        updated.model_dump_json(),
                        completed_at,
                        context.tenant_id,
                        context.principal_id,
                        context.purpose,
                        run_id,
                        row["node_id"],
                    ),
                )
                updated_nodes.append(updated)
        return tuple(updated_nodes)

    def load_execution_checkpoint(
        self,
        run_id: str,
        node_id: str,
        context: AccessContext,
    ) -> object | None:
        if self.get(run_id, context) is None:
            return None
        with self._session() as connection:
            row = connection.execute(
                """
                SELECT checkpoint_json FROM query_execution_nodes
                WHERE tenant_id=? AND principal_id=? AND purpose=?
                  AND run_id=? AND node_id=?
                  AND status IN ('checkpointed', 'complete')
                """,
                (
                    context.tenant_id,
                    context.principal_id,
                    context.purpose,
                    run_id,
                    node_id,
                ),
            ).fetchone()
        if row is None or row["checkpoint_json"] is None:
            return None
        return json.loads(row["checkpoint_json"])

    def cancellation_requested(self, run_id: str) -> bool:
        """Return the durable cooperative-cancellation signal for a worker."""

        with self._session() as connection:
            row = connection.execute(
                "SELECT cancel_requested FROM query_runs WHERE run_id=?",
                (run_id,),
            ).fetchone()
        return bool(row and row["cancel_requested"])

    def cancel(
        self,
        run_id: str,
        context: AccessContext,
    ) -> tuple[AnswerEnvelope, bool]:
        """Atomically cancel one visible running query; repeated calls replay it."""

        with self._session() as connection:
            row = connection.execute(
                """
                SELECT answer_json, request_json, status FROM query_runs
                WHERE run_id=? AND tenant_id=? AND principal_id=? AND purpose=?
                """,
                (run_id, context.tenant_id, context.principal_id, context.purpose),
            ).fetchone()
            if row is None:
                raise KeyError(run_id)
            stored_request = QueryRequest.model_validate_json(row["request_json"])
            if (
                stored_request.policy_version != context.policy_version
                or not set(stored_request.scopes) <= set(context.scopes)
            ):
                raise KeyError(run_id)
            answer = AnswerEnvelope.model_validate_json(row["answer_json"])
            if row["status"] != "running":
                return answer, False
            event_rows = connection.execute(
                "SELECT event_json FROM query_events WHERE run_id=? ORDER BY sequence",
                (run_id,),
            ).fetchall()
            recorded_events = [
                QueryProgressEvent.model_validate_json(item["event_json"])
                for item in event_rows
            ]
            events = [
                item
                for item in recorded_events
                if not _is_terminal_event(item)
            ]
            discarded_sequences = [
                item.sequence
                for item in recorded_events
                if _is_terminal_event(item)
            ]
            if discarded_sequences:
                connection.executemany(
                    "DELETE FROM query_events WHERE run_id=? AND sequence=?",
                    ((run_id, sequence) for sequence in discarded_sequences),
                )
            sequence = max((item.sequence for item in events), default=0) + 1
            event = QueryProgressEvent(
                query_id=answer.query_id,
                sequence=sequence,
                event_id=f"{answer.query_id}:{sequence}",
                stage="answer",
                status="cancelled",
                summary="查询已取消；不会再启动后续来源、查询组或轮次。",
            )
            node_rows = connection.execute(
                """
                SELECT node_id, node_json FROM query_execution_nodes
                WHERE tenant_id=? AND principal_id=? AND purpose=? AND run_id=?
                ORDER BY rowid
                """,
                (context.tenant_id, context.principal_id, context.purpose, run_id),
            ).fetchall()
            cancelled_nodes: list[ExecutionNode] = []
            completed_at = utc_now()
            for node_row in node_rows:
                node = ExecutionNode.model_validate_json(node_row["node_json"])
                if node.status not in {ExecutionNodeStatus.COMPLETE, ExecutionNodeStatus.FAILED}:
                    node = node.model_copy(
                        update={
                            "status": ExecutionNodeStatus.CANCELLED,
                            "lease_owner": None,
                            "lease_expires_at": None,
                            "completed_at": completed_at,
                        }
                    )
                    connection.execute(
                        """
                        UPDATE query_execution_nodes
                        SET status='cancelled', lease_owner=NULL, lease_expires_at=NULL,
                            node_json=?, updated_at=?
                        WHERE tenant_id=? AND principal_id=? AND purpose=?
                          AND run_id=? AND node_id=?
                        """,
                        (
                            node.model_dump_json(),
                            completed_at,
                            context.tenant_id,
                            context.principal_id,
                            context.purpose,
                            run_id,
                            node_row["node_id"],
                        ),
                    )
                cancelled_nodes.append(node)
            cancelled = answer.model_copy(
                update={
                    "status": QueryStatus.CANCELLED,
                    "summary": event.summary,
                    "events": tuple(events + [event]),
                    "execution_nodes": tuple(cancelled_nodes),
                    "completed_at": completed_at,
                }
            )
            cursor = connection.execute(
                """
                UPDATE query_runs
                SET cancel_requested=1, answer_json=?, status='cancelled'
                WHERE run_id=? AND status='running'
                """,
                (cancelled.model_dump_json(), run_id),
            )
            if not cursor.rowcount:
                fresh = connection.execute(
                    "SELECT answer_json FROM query_runs WHERE run_id=?",
                    (run_id,),
                ).fetchone()
                if fresh is None:
                    raise KeyError(run_id)
                return AnswerEnvelope.model_validate_json(fresh["answer_json"]), False
            connection.execute(
                """
                INSERT OR IGNORE INTO query_events (run_id, sequence, event_json)
                VALUES (?, ?, ?)
                """,
                (run_id, event.sequence, event.model_dump_json()),
            )
            return cancelled, True

    def get(self, run_id: str, context: AccessContext) -> AnswerEnvelope | None:
        with self._session() as connection:
            row = connection.execute(
                """
                SELECT answer_json, request_json FROM query_runs
                WHERE run_id=? AND tenant_id=? AND principal_id=? AND purpose=?
                """,
                (run_id, context.tenant_id, context.principal_id, context.purpose),
            ).fetchone()
        if row is None:
            return None
        stored_request = QueryRequest.model_validate_json(row["request_json"])
        if stored_request.policy_version != context.policy_version:
            return None
        if not set(stored_request.scopes) <= set(context.scopes):
            return None
        return AnswerEnvelope.model_validate_json(row["answer_json"])

    def events_after(
        self, run_id: str, context: AccessContext, sequence: int = 0
    ) -> tuple[QueryProgressEvent, ...]:
        if self.get(run_id, context) is None:
            return ()
        with self._session() as connection:
            rows = connection.execute(
                "SELECT event_json FROM query_events WHERE run_id=? AND sequence>? ORDER BY sequence",
                (run_id, sequence),
            ).fetchall()
        return tuple(QueryProgressEvent.model_validate_json(row["event_json"]) for row in rows)

    def save_conflict_decision(
        self,
        run_id: str,
        conflict_id: str,
        decision_key: str,
        choice: str,
        selected_claim_id: str | None,
        context: AccessContext,
    ) -> tuple[ConflictDecision, bool]:
        """Commit the decision and its answer projection in one transaction."""

        material = "|".join(
            (
                context.tenant_id,
                context.principal_id,
                context.purpose,
                run_id,
                conflict_id,
                decision_key,
            )
        )
        with self._session() as connection:
            connection.execute("BEGIN IMMEDIATE")
            run_row = connection.execute(
                """SELECT answer_json, request_json, status, cancel_requested
                   FROM query_runs
                   WHERE run_id=? AND tenant_id=? AND principal_id=? AND purpose=?""",
                (run_id, context.tenant_id, context.principal_id, context.purpose),
            ).fetchone()
            if run_row is None:
                raise KeyError(run_id)
            stored_request = QueryRequest.model_validate_json(run_row["request_json"])
            if (
                stored_request.policy_version != context.policy_version
                or not set(stored_request.scopes) <= set(context.scopes)
            ):
                raise KeyError(run_id)
            answer = AnswerEnvelope.model_validate_json(run_row["answer_json"])
            prior = connection.execute(
                """SELECT decision_json FROM query_conflict_decisions
                   WHERE tenant_id=? AND principal_id=? AND purpose=?
                     AND run_id=? AND conflict_id=? AND decision_key=?""",
                (
                    context.tenant_id,
                    context.principal_id,
                    context.purpose,
                    run_id,
                    conflict_id,
                    decision_key,
                ),
            ).fetchone()
            if prior is not None:
                decision = ConflictDecision.model_validate_json(prior["decision_json"])
                if any(
                    item.decision_id == decision.decision_id
                    for item in answer.conflict_decisions
                ):
                    return decision, False
                # Repair decisions written by older versions before answer update failed.
                if run_row["status"] != QueryStatus.NEEDS_INPUT.value:
                    raise RuntimeError("conflict decision has no matching answer state")
            else:
                decision = ConflictDecision(
                    decision_id="decision-" + hashlib.sha256(
                        material.encode("utf-8")
                    ).hexdigest()[:20],
                    run_id=run_id,
                    conflict_id=conflict_id,
                    decision_key=decision_key,
                    choice=choice,
                    selected_claim_id=selected_claim_id,
                    decided_by=context.principal_id,
                    decided_at=utc_now(),
                )
            if (
                run_row["status"] != QueryStatus.NEEDS_INPUT.value
                or run_row["cancel_requested"]
            ):
                raise ValueError("query is not awaiting a conflict decision")
            conflict = next(
                (item for item in answer.conflicts if item.conflict_id == conflict_id),
                None,
            )
            if conflict is None or conflict.needs_input is None:
                raise KeyError(conflict_id)
            if decision.choice == "adopt" and decision.selected_claim_id not in conflict.claim_ids:
                raise ValueError("selected claim must belong to the conflict")
            resolution = (
                f"人工采用主张 {decision.selected_claim_id}"
                if decision.choice == "adopt"
                else "人工保留争议"
                if decision.choice == "preserve"
                else "人工终止查询"
            )
            updated_conflicts = tuple(
                item.model_copy(update={"resolution": resolution, "needs_input": None})
                if item.conflict_id == conflict_id else item
                for item in answer.conflicts
            )
            remaining = any(item.needs_input for item in updated_conflicts)
            status = (
                QueryStatus.CANCELLED
                if decision.choice == "terminate"
                else QueryStatus.NEEDS_INPUT
                if remaining
                else QueryStatus.DEGRADED
                if answer.unavailable_capabilities
                else QueryStatus.COMPLETE
            )
            updated_answer = answer.model_copy(update={
                "status": status,
                "conflicts": updated_conflicts,
                "conflict_decisions": answer.conflict_decisions + (decision,),
            })
            cursor = connection.execute(
                """UPDATE query_runs SET answer_json=?, status=?
                   WHERE run_id=? AND status='needs-input' AND cancel_requested=0""",
                (updated_answer.model_dump_json(), status.value, run_id),
            )
            if cursor.rowcount != 1:
                raise RuntimeError("conflict answer update was not committed")
            if prior is not None:
                return decision, False
            connection.execute(
                """
                INSERT INTO query_conflict_decisions (
                    decision_id, tenant_id, principal_id, purpose, run_id,
                    conflict_id, decision_key, decision_json, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    decision.decision_id,
                    context.tenant_id,
                    context.principal_id,
                    context.purpose,
                    run_id,
                    conflict_id,
                    decision_key,
                    decision.model_dump_json(),
                    decision.decided_at,
                ),
            )
            return decision, True

    def get_conflict_decision(
        self,
        run_id: str,
        conflict_id: str,
        decision_key: str,
        context: AccessContext,
    ) -> ConflictDecision | None:
        """Return one prior decision only inside the current access boundary."""

        if self.get(run_id, context) is None:
            return None
        with self._session() as connection:
            row = connection.execute(
                """
                SELECT decision_json FROM query_conflict_decisions
                WHERE tenant_id=? AND principal_id=? AND purpose=?
                  AND run_id=? AND conflict_id=? AND decision_key=?
                """,
                (
                    context.tenant_id,
                    context.principal_id,
                    context.purpose,
                    run_id,
                    conflict_id,
                    decision_key,
                ),
            ).fetchone()
        if row is None:
            return None
        return ConflictDecision.model_validate_json(row["decision_json"])
