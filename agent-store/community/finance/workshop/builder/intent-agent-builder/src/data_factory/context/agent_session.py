"""AgentSessionContext, SessionStore, and SessionCleaner (L2 §4.1, §4.5).

Replaces 0.1.0 TaskContext. Uses session_id as the primary identifier; A2A
contextId = Builder session_id = Agent Core Session ID.
"""

from __future__ import annotations

import json
import logging
import time
from dataclasses import asdict, dataclass, field
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

logger = logging.getLogger(__name__)


# Session token validation: alphanumeric, dash, underscore, colon.


# Rejects path traversal (../, \), null bytes, and other dangerous chars.
def _is_valid_session_identifier(value: str) -> bool:
    return all(character.isascii() and (character.isalnum() or character in "_:-") for character in value)


def validate_session_token(value: str) -> str:
    """Validate session_id as a safe token (no path separators or traversal).

    Raises ValueError if the token contains path separators, '..', null bytes,
    or other characters that could escape the session workspace root.
    """
    token = str(value or "").strip()
    if not token:
        raise ValueError("session_id must be a non-empty token")
    contains_forbidden_token = any(forbidden in token for forbidden in ("\x00", "..", "/", "\\"))
    if contains_forbidden_token:
        raise ValueError("session_id must not contain path separators, '..', or null bytes")
    if not _is_valid_session_identifier(token):
        raise ValueError("session_id must contain only alphanumeric, dash, underscore, or colon")
    return token


_SESSION_FIELDS = {
    "session_id",
    "status",
    "result",
    "run_mode",
    "agent_message",
    "history",
    "config",
    "artifacts",
    "similarity_result",
    "clarifying_question",
    "result_payload",
    "created_at",
    "completed_at",
    "cancel_requested",
    "mode_defaulted",
}


@dataclass
class AgentSessionContext:
    """Session-scoped context replacing 0.1.0 TaskContext (L2 §4.1).

    Key differences from TaskContext:
    - task_id removed; session_id is the sole identifier.
    - task_status / task_result → status / result.
    - work_dir removed; workspace root from Workspace Context.
    - agent_message and history added for natural-language interaction.
    - clarifying_question added for clarification state.
    - API keys are never stored here (from DeploymentConfig).
    """

    session_id: str
    status: str = "running"  # running | waiting_input | completed | failed | cancelled
    result: str | None = None  # success | completed_with_issues
    run_mode: str = ""  # empty until inferred (L1 §4.3)
    agent_message: dict[str, Any] | None = None
    history: list[dict[str, Any]] = field(default_factory=list)
    config: dict[str, Any] = field(default_factory=dict)
    artifacts: dict[str, str] = field(default_factory=dict)
    similarity_result: dict[str, Any] | None = None
    clarifying_question: dict[str, Any] | None = None
    result_payload: dict[str, Any] | None = None
    created_at: str = field(default_factory=lambda: datetime.now(UTC).isoformat())
    completed_at: str | None = None
    cancel_requested: bool = False
    mode_defaulted: bool = False


@dataclass
class CleanupResult:
    """Result of a session cleanup operation."""

    session_id: str
    cleaned: bool
    reason: str | None = None


class SessionStore:
    """In-memory store for AgentSessionContext instances."""

    def __init__(self) -> None:
        self._sessions: dict[str, AgentSessionContext] = {}

    @property
    def sessions(self):
        return self._sessions

    def get(self, session_id: str) -> AgentSessionContext | None:
        return self._sessions.get(session_id)

    def put(self, ctx: AgentSessionContext) -> None:
        self._sessions[ctx.session_id] = ctx

    def remove(self, session_id: str) -> bool:
        if session_id in self._sessions:
            del self._sessions[session_id]
            return True
        return False

    def exists(self, session_id: str) -> bool:
        return session_id in self._sessions

    def count(self) -> int:
        return len(self._sessions)


class SessionStateStore:
    """Persist AgentSessionContext as JSON next to the Checkpointer db (L1 §5.2).

    Core Checkpointer stores workflow graph state. Agent Session structured
    state is stored here so restart can restore the same session_id.
    """

    def __init__(self, db_path: str) -> None:
        parent = Path(db_path).expanduser().resolve().parent
        self._dir = parent / "agent_sessions"
        self._dir.mkdir(parents=True, exist_ok=True)
        self.retention_hours = 168

    @property
    def path(self):
        return self._path

    def _path(self, session_id: str) -> Path:
        validated = validate_session_token(session_id)
        return self._dir / f"{validated}.json"

    def exists(self, session_id: str) -> bool:
        return self._path(session_id).is_file()

    async def session_exists(self, session_id: str) -> bool:
        return self.exists(session_id)

    def load(self, session_id: str) -> AgentSessionContext | None:
        path = self._path(session_id)
        if not path.is_file():
            return None
        raw = json.loads(path.read_text(encoding="utf-8"))
        if not isinstance(raw, dict) or not raw.get("session_id"):
            raise ValueError(f"corrupt session state for {session_id}")
        payload = {k: v for k, v in raw.items() if k in _SESSION_FIELDS}
        return AgentSessionContext(**payload)

    def save(self, ctx: AgentSessionContext) -> None:
        path = self._path(ctx.session_id)
        data = {k: v for k, v in asdict(ctx).items() if k in _SESSION_FIELDS}
        path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")

    def delete(self, session_id: str) -> bool:
        path = self._path(session_id)
        if not path.is_file():
            return False
        path.unlink()
        return True

    def gc(self, retention_hours: int | None = None) -> int:
        """Delete session files older than retention (L2 §4.5)."""
        hours = retention_hours if retention_hours is not None else self.retention_hours
        cutoff = time.time() - hours * 3600
        removed = 0
        for path in self._dir.glob("*.json"):
            try:
                if path.stat().st_mtime < cutoff:
                    path.unlink()
                    removed += 1
            except OSError:
                continue
        return removed


class SessionCleaner:
    """Idempotent Agent Session cleanup (L2 §4.5).

    Cleans internal context and persistent Checkpointer state, does NOT delete
    workspace files. Idempotent: returns cleaned=False for non-existent session_ids.
    """

    def __init__(
        self,
        session_store: SessionStore,
        state_store: SessionStateStore | None = None,
        core_checkpointer: Any | None = None,
    ) -> None:
        self._store = session_store
        self._state_store = state_store
        self._core_checkpointer = core_checkpointer

    @property
    def store(self):
        return self._store

    @property
    def state_store(self):
        return self._state_store

    def cleanup(self, session_id: str) -> CleanupResult:
        """Clean up an Agent Session.

        - Removes internal context from SessionStore.
        - Removes persisted Session State.
        - Does NOT delete workspace files (testsets/, inputs/).
        - Idempotent: returns cleaned=False for non-existent session_id.
        """
        session_id = validate_session_token(session_id)
        removed_mem = self._store.remove(session_id)
        removed_disk = False
        if self._state_store is not None:
            removed_disk = self._state_store.delete(session_id)
        if self._core_checkpointer is not None:
            try:
                release = getattr(self._core_checkpointer, "release", None)
                if callable(release):
                    import asyncio

                    result = release(session_id)
                    if asyncio.iscoroutine(result):
                        try:
                            asyncio.get_running_loop()
                        except RuntimeError:
                            asyncio.run(result)
            except Exception as exc:
                logger.warning("Checkpointer release failed for %s: %s", session_id, exc)
        if not removed_mem and not removed_disk:
            return CleanupResult(
                session_id=session_id,
                cleaned=False,
                reason="session_id not found",
            )
        logger.info("Session cleaned: session_id=%s", session_id)
        return CleanupResult(session_id=session_id, cleaned=True)

    def reset_conversation(self, session_id: str) -> CleanupResult:
        """Reset conversation state for a session (for /reset_conversation).

        Only clears internal context (message history, run state). Does NOT
        delete workspace files or affect other Agent Sessions.
        """
        session_id = validate_session_token(session_id)
        ctx = self._store.get(session_id)
        if ctx is None and self._state_store is not None:
            try:
                ctx = self._state_store.load(session_id)
            except Exception:
                ctx = None
            if ctx is not None:
                self._store.put(ctx)
        if ctx is None:
            return CleanupResult(
                session_id=session_id,
                cleaned=False,
                reason="session_id not found",
            )
        ctx.status = "running"
        ctx.result = None
        ctx.history.clear()
        ctx.clarifying_question = None
        ctx.agent_message = None
        ctx.cancel_requested = False
        if self._state_store is not None:
            self._state_store.save(ctx)
        logger.info("Conversation reset: session_id=%s", session_id)
        return CleanupResult(session_id=session_id, cleaned=True)
