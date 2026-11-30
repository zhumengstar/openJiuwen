"""Builder Session 与用户可见事件存储 + sessions HTTP API（L2 §4、§5）。

存储实现（SQLite，§5.2）：sessions 与 events 两表；状态目录内单文件库。
对外契约（§4）：列会话/建会话/取会话+历史/删会话记录/删工作区；
浏览器只携带后端生成的不透明 ``session_id``，任何请求体字段一律忽略
（FEAT-002 VER-001：自定义工作区绝对路径不可注入）。

安全约束（L1 §3.3、VER-003）：响应只含相对路径（``workspace_rel``），
不含服务端绝对路径；会话标识是 ``session_id``，不是 A2A ``taskId``。
"""

from __future__ import annotations

import asyncio
import json
import re
import sqlite3
import threading
import uuid
from collections.abc import Callable
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.responses import JSONResponse, Response
from finance_builder_base.contracts import ContractModel, ErrorDetail

from webui.backend.config import ConfigError
from webui.backend.workspaces import WorkspaceManager

#: lifecycle_state 枚举（L2 §5.2）。
LIFECYCLE_PENDING = "pending"
LIFECYCLE_RUNNING = "running"
LIFECYCLE_WAITING_INPUT = "waiting_input"
LIFECYCLE_PASSED = "passed"
LIFECYCLE_UNMET = "unmet"
LIFECYCLE_CANCELLED = "cancelled"
LIFECYCLE_TECHNICAL_ERROR = "technical_error"

#: role / kind 枚举（L2 §5.2 events 表）。
EVENT_ROLES = ("user", "system", "orchestrator")
EVENT_KINDS = ("message", "progress", "ask", "status", "file", "error", "control")

#: session_id 形状：后端生成的 uuid4 hex，不透明且可安全作目录名。
_SESSION_ID_PATTERN = re.compile(r"^[0-9a-f]{32}$")

_SCHEMA = """
CREATE TABLE IF NOT EXISTS sessions (
    session_id     TEXT PRIMARY KEY,
    title          TEXT NOT NULL DEFAULT '',
    created_at     TEXT NOT NULL,
    updated_at     TEXT NOT NULL,
    lifecycle_state TEXT NOT NULL,
    workspace_rel  TEXT NOT NULL,
    deleted_at     TEXT NULL
);
CREATE TABLE IF NOT EXISTS events (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id       TEXT NOT NULL REFERENCES sessions(session_id),
    seq              INTEGER NOT NULL,
    role             TEXT NOT NULL,
    kind             TEXT NOT NULL,
    client_submit_id TEXT NULL,
    payload_json     TEXT NOT NULL,
    created_at       TEXT NOT NULL,
    UNIQUE (session_id, seq)
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_events_submit
    ON events (session_id, client_submit_id)
    WHERE client_submit_id IS NOT NULL;
"""


def _utc_now_iso() -> str:
    return datetime.now(UTC).isoformat(timespec="seconds")


class SessionSummary(ContractModel):
    """会话元信息（下发浏览器的形状；无绝对路径）。"""

    session_id: str
    title: str
    lifecycle_state: str
    created_at: str
    updated_at: str
    workspace_rel: str


class StoredEvent(ContractModel):
    """用户可见事件（下发浏览器的形状）。"""

    seq: int
    role: str
    kind: str
    payload: dict[str, Any]
    created_at: str


class SessionStore:
    """SQLite 持久化 Builder Session 与用户可见事件（单进程、线程安全）。"""

    def __init__(self, db_path: str | Path) -> None:
        self._db_path = Path(db_path)
        # 状态目录由部署方创建（L2 §4 就绪检查语义）；缺失即启动失败，
        # 不静默重建——否则会掩盖 /health 的"非就绪"判定。
        if not self._db_path.parent.is_dir():
            raise ConfigError(
                ErrorDetail(
                    code="webui.state_root_unavailable",
                    message="state root directory is unavailable",
                    field="state_root",
                )
            )
        self._lock = threading.Lock()
        self._conn = sqlite3.connect(self._db_path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.execute("PRAGMA journal_mode=WAL")
            self._conn.execute("PRAGMA foreign_keys=ON")
            self._conn.executescript(_SCHEMA)
            self._conn.commit()

    @property
    def lock(self):
        return self._lock

    # ---- 内部工具 -------------------------------------------------------

    @staticmethod
    def _summary(row: sqlite3.Row) -> SessionSummary:
        return SessionSummary(
            session_id=row["session_id"],
            title=row["title"],
            lifecycle_state=row["lifecycle_state"],
            created_at=row["created_at"],
            updated_at=row["updated_at"],
            workspace_rel=row["workspace_rel"],
        )

    def _fetch_row(self, session_id: str, *, include_deleted: bool) -> sqlite3.Row | None:
        row = self._conn.execute("SELECT * FROM sessions WHERE session_id = ?", (session_id,)).fetchone()
        if row is None:
            return None
        if row["deleted_at"] is not None and not include_deleted:
            return None
        return row

    # ---- 会话 ------------------------------------------------------------

    def create_session(self, *, title: str = "") -> SessionSummary:
        """生成全局唯一 session_id 并持久化（工作区骨架由调用方创建）。"""
        now = _utc_now_iso()
        session_id = uuid.uuid4().hex
        record = SessionSummary(
            session_id=session_id,
            title=title,
            lifecycle_state=LIFECYCLE_PENDING,
            created_at=now,
            updated_at=now,
            workspace_rel=session_id,
        )
        with self._lock:
            self._conn.execute(
                "INSERT INTO sessions"
                " (session_id, title, created_at, updated_at, lifecycle_state,"
                "  workspace_rel) VALUES (?, ?, ?, ?, ?, ?)",
                (
                    record.session_id,
                    record.title,
                    record.created_at,
                    record.updated_at,
                    record.lifecycle_state,
                    record.workspace_rel,
                ),
            )
            self._conn.commit()
        return record

    def list_sessions(self) -> list[SessionSummary]:
        """列出未删除的会话（软删记录不出现，L2 §5.2）。"""
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM sessions WHERE deleted_at IS NULL ORDER BY created_at DESC, session_id"
            ).fetchall()
        return [self._summary(row) for row in rows]

    def get_session(self, session_id: str, *, include_deleted: bool = False) -> SessionSummary | None:
        with self._lock:
            row = self._fetch_row(session_id, include_deleted=include_deleted)
        return self._summary(row) if row is not None else None

    def soft_delete_session(self, session_id: str) -> bool:
        """软删用户可见会话记录；不删工作区（独立动作）。返回是否命中。"""
        with self._lock:
            row = self._fetch_row(session_id, include_deleted=False)
            if row is None:
                return False
            self._conn.execute(
                "UPDATE sessions SET deleted_at = ?, updated_at = ? WHERE session_id = ?",
                (_utc_now_iso(), _utc_now_iso(), session_id),
            )
            self._conn.commit()
        return True

    def update_lifecycle(self, session_id: str, lifecycle_state: str) -> None:
        """更新会话生命周期状态（编排消费映射，L2 §7.2）。"""
        with self._lock:
            row = self._fetch_row(session_id, include_deleted=False)
            if row is None:
                raise KeyError(session_id)
            self._conn.execute(
                "UPDATE sessions SET lifecycle_state = ?, updated_at = ? WHERE session_id = ?",
                (lifecycle_state, _utc_now_iso(), session_id),
            )
            self._conn.commit()

    # ---- 事件 ------------------------------------------------------------

    def append_event(
        self,
        session_id: str,
        *,
        role: str,
        kind: str,
        payload: dict[str, Any],
        client_submit_id: str | None = None,
    ) -> int:
        """追加用户可见事件，返回会话内 seq（§5.2：会话内递增）。

        ``client_submit_id`` 与 ``session_id`` 唯一（幂等键索引已建）；
        重复提交的去重语义由 FEAT-004 落地。
        """
        if role not in EVENT_ROLES:
            raise ValueError(f"invalid event role: {role}")
        if kind not in EVENT_KINDS:
            raise ValueError(f"invalid event kind: {kind}")
        now = _utc_now_iso()
        with self._lock:
            row = self._fetch_row(session_id, include_deleted=False)
            if row is None:
                raise KeyError(session_id)
            seq = self._conn.execute(
                "SELECT COALESCE(MAX(seq), 0) + 1 FROM events WHERE session_id = ?",
                (session_id,),
            ).fetchone()[0]
            self._conn.execute(
                "INSERT INTO events"
                " (session_id, seq, role, kind, client_submit_id, payload_json,"
                "  created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                (
                    session_id,
                    seq,
                    role,
                    kind,
                    client_submit_id,
                    json.dumps(payload, ensure_ascii=False),
                    now,
                ),
            )
            self._conn.execute(
                "UPDATE sessions SET updated_at = ? WHERE session_id = ?",
                (now, session_id),
            )
            self._conn.commit()
        return seq

    def list_events(self, session_id: str, *, after_seq: int = 0) -> list[StoredEvent]:
        """读取会话用户可见事件（seq 严格大于 after_seq，§4 断线补齐）。"""
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM events WHERE session_id = ? AND seq > ? ORDER BY seq ASC",
                (session_id, after_seq),
            ).fetchall()
        return [
            StoredEvent(
                seq=row["seq"],
                role=row["role"],
                kind=row["kind"],
                payload=json.loads(row["payload_json"]),
                created_at=row["created_at"],
            )
            for row in rows
        ]

    def get_event(self, session_id: str, seq: int) -> StoredEvent | None:
        """按会话内 seq 取单条事件（分发用）。"""
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM events WHERE session_id = ? AND seq = ?",
                (session_id, seq),
            ).fetchone()
        if row is None:
            return None
        return StoredEvent(
            seq=row["seq"],
            role=row["role"],
            kind=row["kind"],
            payload=json.loads(row["payload_json"]),
            created_at=row["created_at"],
        )

    def find_event_by_submit(self, session_id: str, client_submit_id: str) -> StoredEvent | None:
        """按幂等键取已提交的 user 事件（§10.1-3 去重）。"""
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM events WHERE session_id = ? AND client_submit_id = ? ORDER BY seq ASC LIMIT 1",
                (session_id, client_submit_id),
            ).fetchone()
        if row is None:
            return None
        return StoredEvent(
            seq=row["seq"],
            role=row["role"],
            kind=row["kind"],
            payload=json.loads(row["payload_json"]),
            created_at=row["created_at"],
        )


def _session_response(summary: SessionSummary) -> dict[str, Any]:
    """下发浏览器的会话形状（仅白名单字段，无绝对路径）。"""
    return summary.model_dump()


def require_session(store: SessionStore, session_id: str, *, include_deleted: bool = False) -> SessionSummary:
    """校验 session_id 合法且为既有记录；否则 404（不触工作区文件系统）。

    供 sessions / query / workspace 三组路由共用（同一校验语义）。
    """
    if _SESSION_ID_PATTERN.match(session_id) is None:
        raise HTTPException(status_code=404, detail="session not found")
    summary = store.get_session(session_id, include_deleted=include_deleted)
    if summary is None:
        raise HTTPException(status_code=404, detail="session not found")
    return summary


def install_sessions_routes(
    app: FastAPI,
    store: SessionStore,
    workspaces: WorkspaceManager,
    *,
    is_turn_active: Callable[[str], bool] | None = None,
) -> None:
    """装配 sessions API（L2 §4）：建/列/取+历史/删记录/删工作区。

    ``is_turn_active``（由 SessionOrchestrator 提供）用于删除记录前的
    活跃轮冲突校验；未提供时（如单测直装）跳过该校验。
    """

    @app.get("/api/sessions")
    async def list_sessions() -> JSONResponse:
        summaries = await asyncio.to_thread(store.list_sessions)
        sessions = [_session_response(item) for item in summaries]
        return JSONResponse(content={"sessions": sessions})

    @app.post("/api/sessions", status_code=201)
    async def create_session(request: Request) -> JSONResponse:
        """建会话：后端生成 session_id 并创建工作区骨架（L2 §4）。

        请求体内容一律忽略（VER-001：客户端自定义工作区路径不可注入）；
        浏览器后续只携带不透明 session_id。
        """
        _ = await request.body()  # 读取并丢弃，防连接悬挂
        record = store.create_session()
        workspaces.create_skeleton(record.session_id)
        return JSONResponse(content=_session_response(record), status_code=201)

    @app.get("/api/sessions/{session_id}")
    async def get_session(
        session_id: str,
        after_seq: int = Query(default=0, ge=0),
    ) -> JSONResponse:
        """取会话元信息 + 用户可见历史；?after_seq= 仅返回水位之后事件。"""
        summary = require_session(store, session_id)
        events = await asyncio.to_thread(store.list_events, session_id, after_seq=after_seq)
        return JSONResponse(
            content={
                "session": _session_response(summary),
                "events": [event.model_dump() for event in events],
            }
        )

    @app.delete("/api/sessions/{session_id}", status_code=204)
    async def delete_session(session_id: str) -> Response:
        """删会话记录（软删）；不删工作区（独立动作，US-003）。

        活跃编排消费中拒绝删除（409）：软删会让消费任务后续写库全部
        ``KeyError``（worker 异常退出、无终态事件落库）；需先取消或
        等待轮次结束。消费侧对删除竞态另有容忍兜底（orchestration
        ``_consume``），此处 409 在正常时序下消除该竞态。
        """
        require_session(store, session_id)
        if is_turn_active is not None and is_turn_active(session_id):
            raise HTTPException(
                status_code=409,
                detail=(
                    "an orchestration turn is running for this session; "
                    "cancel the turn or wait for it to finish before deleting"
                ),
            )
        if not store.soft_delete_session(session_id):
            raise HTTPException(status_code=404, detail="session not found")
        return Response(status_code=204)

    @app.delete("/api/sessions/{session_id}/workspace", status_code=204)
    async def delete_workspace(session_id: str) -> Response:
        """删工作区文件；不自动删会话记录（独立动作）。

        会话记录已软删时仍允许删工作区（US-003：直到我明确删工作区）。
        """
        require_session(store, session_id, include_deleted=True)
        try:
            workspaces.remove(session_id)
        except ValueError as exc:
            raise HTTPException(status_code=404, detail="workspace not found") from exc
        return Response(status_code=204)
