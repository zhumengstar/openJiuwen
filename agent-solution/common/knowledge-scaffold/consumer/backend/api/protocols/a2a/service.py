# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Native-async A2A projection over canonical Runs and durable Turns."""

from __future__ import annotations

import asyncio
import hashlib
import json
import uuid
from typing import Any

from agent.core.shared.modes import resolve_agent_mode
from agent.runtime.contracts import (
    RunScope,
    RunSnapshot,
    RunStatus,
    RuntimeInvocationContext,
    TERMINAL_RUN_STATUSES,
    USER_WORKSPACE_RUN_CONCURRENCY_LIMIT,
)
from agent.runtime.errors import (
    IdempotencyConflictError,
    RunConflictError,
    RunNotFoundError,
)
from api.protocols.a2a.models import (
    A2ATaskCreateRequest,
    A2ATaskSnapshot,
    A2ATaskState,
)
from api.protocols.preflight import build_protocol_preflight_snapshot
from llm.llm_request_mode import normalize_llm_request_mode
from persistence.execution_store import (
    IdempotencyConflictError as StoredIdempotencyConflictError,
)
from utils.identifiers import validate_session_id


_PROTOCOL = "a2a"


def _message_idempotency_key(
    message_id: str | None,
    *,
    username: str,
    workspace_id: str,
) -> str | None:
    if not message_id:
        return None
    identity = "{}\x00{}\x00{}\x00{}".format(
        _PROTOCOL,
        username,
        workspace_id,
        message_id,
    )
    return hashlib.sha256(identity.encode("utf-8")).hexdigest()


def _message_request_fingerprint(message: str, *, session_id: str) -> str:
    payload = json.dumps(
        {"message": message, "session_id": session_id},
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


def _protocol_task_id(turn: dict[str, Any]) -> str | None:
    metadata = turn.get("protocol_metadata")
    if not isinstance(metadata, dict):
        return None
    value = str(metadata.get("external_run_id") or "").strip()
    return value or None


_TERMINAL_TASK_STATES = frozenset(
    {
        A2ATaskState.COMPLETED,
        A2ATaskState.FAILED,
        A2ATaskState.CANCELED,
    }
)

# §3.2.2 blocking send: the wait stops at terminal states (COMPLETED, FAILED,
# CANCELED) or interrupted states. INPUT_REQUIRED is the interrupted state of
# the current enum; REJECTED/AUTH_REQUIRED do not exist in this projection
# yet and must join this set if ever introduced (audit Minor-3, 2bf132bf).
# NOT_FOUND cannot make progress and stops the wait as well.
SEND_WAIT_STOP_STATES = frozenset(
    {
        A2ATaskState.COMPLETED,
        A2ATaskState.FAILED,
        A2ATaskState.CANCELED,
        A2ATaskState.INPUT_REQUIRED,
        A2ATaskState.NOT_FOUND,
    }
)

# Server-side bounds for §3.2.2 blocking sends. The spec defines no timeout
# error for blocking mode, so on deadline expiry the current snapshot is
# returned (the client keeps polling via GET /tasks/{id}).
SEND_BLOCK_TIMEOUT_SECONDS = 600.0
SEND_BLOCK_POLL_INTERVAL_SECONDS = 0.2


class TaskNotCancelableError(Exception):
    """A2A §3.1.5: cancel attempted on a task already in a terminal state."""

    def __init__(self, task_id: str, state: A2ATaskState) -> None:
        super().__init__(
            "Task {} is not cancelable in state {}".format(task_id, state.value)
        )
        self.task_id = task_id
        self.state = state


class A2ATaskService:
    """Map A2A task identifiers to server-generated canonical Run IDs."""

    def __init__(
        self,
        *,
        runtime: Any,
        execution_store: Any,
        username: str,
        workspace_id: str,
        traceparent: str = "",
    ) -> None:
        manager = getattr(runtime, "manager", None)
        short_io = getattr(runtime, "short_io", None)
        if manager is None or short_io is None:
            raise ValueError("A2A requires the canonical runtime container")
        self.runtime = runtime
        self.execution_store = execution_store
        self.username = str(username)
        self.workspace_id = str(workspace_id)
        self.traceparent = str(traceparent or "").strip()
        self.manager = manager

    @property
    def scope(self) -> RunScope:
        return RunScope(
            username=self.username,
            workspace_id=self.workspace_id,
            scopes=("agent:run", "agent:read", "agent:cancel"),
        )

    async def create_task(
        self,
        request: A2ATaskCreateRequest,
    ) -> tuple[A2ATaskSnapshot, RunSnapshot | None]:
        external_task_id = str(request.task_id or "").strip() or (
            "task_{}".format(uuid.uuid4().hex)
        )
        message_id = str(request.message_id or "").strip() or None
        message_key = _message_idempotency_key(
            message_id,
            username=self.username,
            workspace_id=self.workspace_id,
        )
        session_id = validate_session_id(
            request.session_id
            or (
                "a2a_{}".format(message_key[:32])
                if message_id
                else "session_{}".format(uuid.uuid4().hex)
            )
        )
        request_fingerprint = _message_request_fingerprint(
            request.message,
            session_id=session_id,
        )
        context_values = dict(request.context or {})
        raw_arguments = context_values.get("arguments")
        if raw_arguments is not None and not isinstance(raw_arguments, dict):
            raise ValueError("arguments must be an object or null")

        if message_id:
            existing = await self._find_message_turn(message_id)
            if existing is not None:
                return await self._replay_message_task(
                    existing,
                    request_fingerprint=request_fingerprint,
                )
        if await self._find_turn(external_task_id) is not None:
            raise RunConflictError("task_id already exists")

        async with self.manager.session_guard(self.scope, session_id):
            reservation_id = await self.runtime.short_io.run(
                self.execution_store.reserve_protocol_run_id,
                _PROTOCOL,
                external_task_id,
            )
            if reservation_id is None:
                raise RunConflictError("task_id already exists")
            try:
                await self.manager.assert_session_available(self.scope, session_id)
                model_profile_id = (
                    str(context_values.get("model_profile_id") or "").strip()
                    or None
                )
                requested_operation_key = (
                    str(context_values.get("requested_operation_key") or "").strip()
                    or None
                )
                if requested_operation_key is None:
                    context_values.pop("requested_operation_key", None)
                else:
                    context_values["requested_operation_key"] = (
                        requested_operation_key
                    )
                preflight_snapshot = await build_protocol_preflight_snapshot(
                    self.runtime,
                    user_request=request.message,
                    user_context=context_values,
                    arguments=(
                        dict(raw_arguments)
                        if isinstance(raw_arguments, dict)
                        else None
                    ),
                    session_id=session_id,
                    model_profile_id=model_profile_id,
                    user_id=self.username,
                    workspace_id=self.workspace_id,
                )
                turn, created = await self.runtime.short_io.run(
                    self.execution_store.create_turn_for_reserved_protocol_run,
                    protocol=_PROTOCOL,
                    external_run_id=external_task_id,
                    reservation_id=reservation_id,
                    session_id=session_id,
                    user_request=request.message,
                    idempotency_key_hash=message_key,
                    request_fingerprint=request_fingerprint,
                    protocol_metadata={
                        "message_id": message_id,
                        "message_fingerprint": request_fingerprint,
                        "username": self.username,
                        "workspace_id": self.workspace_id,
                    },
                )
                reservation_id = None
            except StoredIdempotencyConflictError as exc:
                raise IdempotencyConflictError(str(exc)) from exc
            finally:
                if reservation_id is not None:
                    await self.runtime.short_io.run(
                        self.execution_store.release_protocol_run_id,
                        _PROTOCOL,
                        external_task_id,
                        reservation_id,
                    )
            if not created:
                existing_task_id = _protocol_task_id(turn)
                if not existing_task_id:
                    raise RunConflictError("message_id already exists")
                return await self._replay_message_task(
                    (session_id, turn),
                    request_fingerprint=request_fingerprint,
                )
            context = RuntimeInvocationContext(
                run_id=str(turn["run_id"]),
                session_id=session_id,
                turn_id=int(turn["turn_id"]),
                workspace_id=self.workspace_id,
                username=self.username,
                entry="a2a",
                query=request.message,
                agent_mode=resolve_agent_mode(context_values),
                llm_request_mode=normalize_llm_request_mode(
                    context_values.get("llm_request_mode")
                ),
                model_profile_id=model_profile_id,
                preflight_snapshot=preflight_snapshot,
                requested_operation_key=requested_operation_key,
                arguments=(dict(raw_arguments) if raw_arguments is not None else None),
                include_trace=False,
                supports_user_interaction=False,
                traceparent=self.traceparent,
                concurrency_limit=USER_WORKSPACE_RUN_CONCURRENCY_LIMIT,
            )
            try:
                snapshot, manager_created = await self.manager.create_run(
                    context,
                    self.scope,
                    session_guarded=True,
                )
            except Exception:
                await self.runtime.short_io.run(
                    self.execution_store.mark_turn_task_start_failed,
                    session_id,
                    int(turn["turn_id"]),
                )
                raise
            if not manager_created:
                await self.runtime.short_io.run(
                    self.execution_store.mark_turn_task_start_failed,
                    session_id,
                    int(turn["turn_id"]),
                )
                raise RunConflictError("canonical run already exists")
        return self.project(snapshot, external_task_id=external_task_id), snapshot

    async def _find_message_turn(self, message_id: str):
        session_id, turn = await self.runtime.short_io.run(
            self.execution_store.find_turn_by_protocol_message_id,
            protocol=_PROTOCOL,
            message_id=message_id,
            username=self.username,
            workspace_id=self.workspace_id,
        )
        if session_id is None or turn is None:
            return None
        metadata = turn.get("protocol_metadata")
        if not isinstance(metadata, dict):
            return None
        if (
            str(metadata.get("username") or "") != self.username
            or str(metadata.get("workspace_id") or "") != self.workspace_id
        ):
            return None
        return session_id, turn

    async def _replay_message_task(
        self,
        existing: tuple[str, dict[str, Any]],
        *,
        request_fingerprint: str,
    ) -> tuple[A2ATaskSnapshot, RunSnapshot | None]:
        session_id, turn = existing
        metadata = turn.get("protocol_metadata")
        stored_fingerprint = (
            str(metadata.get("message_fingerprint") or "")
            if isinstance(metadata, dict)
            else ""
        )
        if stored_fingerprint != request_fingerprint:
            raise IdempotencyConflictError(
                "messageId was already used for another request"
            )
        external_task_id = _protocol_task_id(turn)
        if not external_task_id:
            raise RunConflictError("messageId is not mapped to an A2A task")
        snapshot = await self.manager.get_run(str(turn["run_id"]), self.scope)
        if snapshot is not None:
            return self.project(snapshot, external_task_id=external_task_id), snapshot
        return (
            self.project_turn(turn, external_task_id=external_task_id),
            None,
        )

    async def list_tasks(self) -> list[A2ATaskSnapshot]:
        """List every A2A task visible to this principal/workspace scope.

        Durable protocol turns are the enumeration basis (the same store that
        backs get/cancel); for each turn the live canonical run snapshot is
        preferred so in-flight state is authoritative, exactly as in get_task.
        """
        turns = await self.runtime.short_io.run(
            self.execution_store.list_turns_by_protocol,
            protocol=_PROTOCOL,
        )
        views: list[A2ATaskSnapshot] = []
        for turn in turns:
            metadata = turn.get("protocol_metadata")
            if not isinstance(metadata, dict):
                continue
            external_id = str(
                metadata.get("external_run_id") or metadata.get("external_id") or ""
            ).strip()
            if not external_id:
                continue
            run_id = str(turn.get("run_id") or "")
            snapshot = (
                await self.manager.get_run(run_id, self.scope) if run_id else None
            )
            if snapshot is not None:
                views.append(self.project(snapshot, external_task_id=external_id))
            else:
                views.append(
                    self.project_turn(turn, external_task_id=external_id)
                )
        return views

    async def get_task(
        self,
        external_task_id: str,
        *,
        session_id: str | None = None,
    ) -> tuple[A2ATaskSnapshot, RunSnapshot | None]:
        mapping = await self._find_turn(external_task_id)
        if mapping is None:
            return self.not_found(external_task_id, session_id=session_id), None
        mapped_session_id, turn = mapping
        if session_id is not None and mapped_session_id != validate_session_id(session_id):
            return self.not_found(external_task_id, session_id=session_id), None
        snapshot = await self.manager.get_run(str(turn["run_id"]), self.scope)
        if snapshot is not None:
            return self.project(snapshot, external_task_id=external_task_id), snapshot
        return self.project_turn(turn, external_task_id=external_task_id), None

    async def wait_for_task_state(
        self,
        external_task_id: str,
        *,
        session_id: str | None = None,
        timeout: float | None = None,
        poll_interval: float | None = None,
    ) -> tuple[A2ATaskSnapshot, RunSnapshot | None]:
        """§3.2.2 blocking send: wait for a terminal or interrupted state.

        Polls the canonical run manager (live snapshot preferred, durable
        fallback) until the projected state enters ``SEND_WAIT_STOP_STATES``
        or the server-side deadline expires; on timeout the current snapshot
        is returned unchanged so the client can continue polling.
        """
        if timeout is None:
            timeout = SEND_BLOCK_TIMEOUT_SECONDS
        if poll_interval is None:
            poll_interval = SEND_BLOCK_POLL_INTERVAL_SECONDS
        loop = asyncio.get_running_loop()
        deadline = loop.time() + max(0.0, timeout)
        while True:
            view, snapshot = await self.get_task(external_task_id, session_id=session_id)
            if view.state in SEND_WAIT_STOP_STATES:
                return view, snapshot
            remaining = deadline - loop.time()
            if remaining <= 0:
                return view, snapshot
            await asyncio.sleep(min(poll_interval, remaining))

    async def cancel_task(
        self,
        external_task_id: str,
        *,
        reject_terminal: bool = False,
    ) -> A2ATaskSnapshot:
        view, snapshot = await self.get_task(external_task_id)
        if view.state is A2ATaskState.NOT_FOUND:
            raise RunNotFoundError(external_task_id)
        if reject_terminal and view.state in _TERMINAL_TASK_STATES:
            raise TaskNotCancelableError(external_task_id, view.state)
        if snapshot is None:
            return view
        cancelled = await self.manager.cancel_run(
            snapshot.run_id,
            self.scope,
            reason="a2a_cancel",
        )
        return self.project(cancelled, external_task_id=external_task_id)

    async def canonical_run_id(self, external_task_id: str) -> str | None:
        mapping = await self._find_turn(external_task_id)
        return str(mapping[1].get("run_id") or "") or None if mapping else None

    async def _find_turn(self, external_task_id: str):
        session_id, turn = await self.runtime.short_io.run(
            self.execution_store.find_turn_by_protocol_id,
            protocol=_PROTOCOL,
            external_run_id=str(external_task_id),
        )
        if session_id is None or turn is None:
            return None
        return session_id, turn

    @staticmethod
    def not_found(
        external_task_id: str,
        *,
        session_id: str | None = None,
    ) -> A2ATaskSnapshot:
        return A2ATaskSnapshot(
            id=str(external_task_id),
            session_id=session_id,
            state=A2ATaskState.NOT_FOUND,
            error="Task not found",
        )

    @staticmethod
    def project(
        snapshot: RunSnapshot,
        *,
        external_task_id: str,
    ) -> A2ATaskSnapshot:
        if snapshot.status is RunStatus.AWAITING_INPUT:
            state = A2ATaskState.FAILED
            result = None
            error = "User interaction is not supported by A2A"
            error_code = "INTERACTION_NOT_SUPPORTED"
        else:
            state = _map_status(snapshot.status)
            result = snapshot.result.to_dict() if snapshot.result is not None else None
            error = snapshot.error.message if snapshot.error is not None else None
            error_code = snapshot.error.error_code if snapshot.error is not None else None
        metadata = {
            "canonical_run_id": snapshot.run_id,
            "last_seq": snapshot.last_seq,
        }
        if error_code:
            metadata["error_code"] = error_code
        return A2ATaskSnapshot(
            id=external_task_id,
            session_id=snapshot.session_id,
            state=state,
            created_at=snapshot.created_at,
            updated_at=snapshot.updated_at,
            completed_at=(
                snapshot.updated_at
                if snapshot.status in TERMINAL_RUN_STATUSES
                else None
            ),
            error=error,
            result=result,
            metadata=metadata,
        )

    @staticmethod
    def project_turn(
        turn: dict[str, Any],
        *,
        external_task_id: str,
    ) -> A2ATaskSnapshot:
        status = str(turn.get("status") or "")
        if status == "awaiting_input":
            state = A2ATaskState.FAILED
            error = "User interaction is not supported by A2A"
            error_code = "INTERACTION_NOT_SUPPORTED"
        else:
            state = {
                "queued": A2ATaskState.PENDING,
                "running": A2ATaskState.IN_PROGRESS,
                "success": A2ATaskState.COMPLETED,
                "failed": A2ATaskState.FAILED,
                "cancelled": A2ATaskState.CANCELED,
            }.get(status, A2ATaskState.FAILED)
            error_code = str(turn.get("error_code") or "") or None
            output = turn.get("final_output")
            error = (
                str(output.get("error") or "Execution failed")
                if state is A2ATaskState.FAILED and isinstance(output, dict)
                else None
            )
        metadata = {
            "canonical_run_id": str(turn.get("run_id") or ""),
            "durable": True,
        }
        if error_code:
            metadata["error_code"] = error_code
        return A2ATaskSnapshot(
            id=external_task_id,
            session_id=str(turn.get("session_id") or ""),
            state=state,
            created_at=str(turn.get("start_time") or "") or None,
            updated_at=str(turn.get("end_time") or turn.get("start_time") or "") or None,
            completed_at=str(turn.get("end_time") or "") or None,
            error=error,
            result=(
                {"status": "completed", "structured_content": turn.get("final_output")}
                if status == "success" and isinstance(turn.get("final_output"), dict)
                else None
            ),
            metadata=metadata,
        )


def _map_status(status: RunStatus) -> A2ATaskState:
    return {
        RunStatus.QUEUED: A2ATaskState.PENDING,
        RunStatus.RUNNING: A2ATaskState.IN_PROGRESS,
        RunStatus.COMPLETED: A2ATaskState.COMPLETED,
        RunStatus.FAILED: A2ATaskState.FAILED,
        RunStatus.CANCELLED: A2ATaskState.CANCELED,
    }.get(status, A2ATaskState.FAILED)
