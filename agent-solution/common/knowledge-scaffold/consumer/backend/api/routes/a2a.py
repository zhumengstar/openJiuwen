# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""A2A HTTP projection over the canonical native-async run platform."""

from __future__ import annotations

import asyncio
import hashlib
import json
import time
from email.utils import formatdate
from typing import Any

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse

from agent.runtime.errors import (
    EventReplayUnavailableError,
    IdempotencyConflictError,
    RunConflictError,
    RunNotFoundError,
    SessionBusyError,
)
from agent.runtime.event_bus import (
    EventBusClosedError,
    EventSubscriberLimitExceeded,
)
from api.auth.auth import AuthUser, require_authenticated_user
from api.dependencies import require_workspace_id
from api.protocols.a2a.models import A2ATaskCreateRequest, A2ATaskState
from api.protocols.a2a.standard import (
    ContentTypeNotSupportedError,
    PushNotificationNotSupportedError,
    UnsupportedOperationError,
    build_task_list_response,
    error_response,
    parse_list_tasks_query,
    parse_message,
    project_task,
    standard_agent_card,
)
from api.protocols.a2a.service import (
    A2ATaskService,
    SEND_WAIT_STOP_STATES,
    TaskNotCancelableError,
)
from api.request_parsing import read_optional_json_object
from utils.identifiers import validate_session_id


a2a_router = APIRouter()

# §8.6 card caching: the card body is static per deployment, so
# Last-Modified is anchored to process start and the ETag is a strong hash
# of the serialized card content.
_CARD_EPOCH = time.time()
_CARD_CACHE_CONTROL = "public, max-age=3600"


def _card_caching_headers(card: dict[str, Any]) -> dict[str, str]:
    body = json.dumps(card, sort_keys=True).encode("utf-8")
    etag = '"{}"'.format(hashlib.sha256(body).hexdigest()[:16])
    return {
        "Cache-Control": _CARD_CACHE_CONTROL,
        "ETag": etag,
        "Last-Modified": formatdate(_CARD_EPOCH, usegmt=True),
    }


def _etag_matches(request: Request, etag: str) -> bool:
    """RFC 9110 If-None-Match comparison (weak-insensitive, `*` matches)."""
    header = request.headers.get("if-none-match")
    if not header:
        return False
    if header.strip() == "*":
        return True

    def _normalize(candidate: str) -> str:
        return candidate.strip().removeprefix("W/")
    return _normalize(etag) in {
        _normalize(candidate) for candidate in header.split(",")
    }


def _runtime(request: Request):
    container = getattr(request.app.state, "runtime_container", None)
    if container is not None:
        return container
    from api.routes import get_agent_execution_runtime

    return get_agent_execution_runtime()


async def _service(
    request: Request,
    user: AuthUser,
    workspace_id: str,
) -> A2ATaskService:
    from api.routes import get_user_stores

    runtime = _runtime(request)
    _chat_store, execution_store = await runtime.short_io.run(
        get_user_stores,
        user.username,
        workspace_id,
    )
    return A2ATaskService(
        runtime=runtime,
        execution_store=execution_store,
        username=user.username,
        workspace_id=workspace_id,
        traceparent=str(request.headers.get("traceparent") or "").strip(),
    )


def _standard_version_error(request: Request) -> JSONResponse | None:
    # §3.6.1: query fallback applies only when the header is absent. An
    # explicitly empty header still wins and is interpreted as 0.3 (§3.6.2).
    raw_version = request.headers.get("A2A-Version")
    if raw_version is None:
        raw_version = request.query_params.get("A2A-Version")
    version = str(raw_version or "").strip()
    if version != "1.0":
        return JSONResponse(
            error_response("UNSUPPORTED_VERSION", "A2A-Version 1.0 is required"),
            status_code=400,
        )
    return None


def _extract_message(payload: dict[str, Any]) -> str:
    message = str(payload.get("message") or "").strip()
    if message:
        return message
    input_payload = payload.get("input")
    if isinstance(input_payload, dict):
        parts = input_payload.get("parts")
        if isinstance(parts, list) and parts and isinstance(parts[0], dict):
            return str(parts[0].get("text") or "").strip()
    return ""


def _event_cursor(request: Request) -> int:
    raw = request.headers.get("Last-Event-ID") or request.query_params.get(
        "after_seq", 0
    )
    try:
        cursor = int(raw)
    except (TypeError, ValueError) as exc:
        raise ValueError("after_seq must be a non-negative integer") from exc
    if cursor < 0:
        raise ValueError("after_seq must be a non-negative integer")
    return cursor


def _encode_task_update(event: Any, *, external_task_id: str) -> str:
    update = {
        "task_id": external_task_id,
        "canonical_run_id": event.run_id,
        "session_id": event.session_id,
        "event_type": event.event_type,
        "timestamp": event.created_at,
        "source": event.source or {},
        "payload": event.payload,
        "seq": event.seq,
    }
    return "id: {}\nevent: task.update\ndata: {}\n\n".format(
        event.seq,
        json.dumps(update, ensure_ascii=False),
    )


def _subscriber_limit(exc: EventSubscriberLimitExceeded) -> JSONResponse:
    return JSONResponse(
        {
            "error": "A2A task event subscriber capacity is exhausted",
            "error_code": exc.error_code,
            "scope": exc.scope,
            "limit": exc.limit,
            "retriable": True,
        },
        status_code=429,
    )


async def _task_stream(
    request: Request,
    *,
    external_task_id: str,
    canonical_run_id: str,
    after_seq: int,
) -> StreamingResponse | JSONResponse:
    runtime = _runtime(request)
    manager = runtime.manager
    event_hub = runtime.event_hub
    reservation_id: str | None = None
    try:
        await manager.repository.list_after(canonical_run_id, after_seq)
        reservation_id = await event_hub.reserve_subscriber(canonical_run_id)
    except EventReplayUnavailableError:
        return JSONResponse(
            {"error": "Task event stream is no longer available"},
            status_code=410,
        )
    except EventSubscriberLimitExceeded as exc:
        return _subscriber_limit(exc)
    except (KeyError, RunNotFoundError):
        return JSONResponse({"error": "Task not found"}, status_code=404)
    except EventBusClosedError:
        return JSONResponse(
            {"error": "Runtime is draining", "error_code": "RUNTIME_DRAINING"},
            status_code=503,
        )

    subscription = event_hub.stream(
        canonical_run_id,
        after_seq=after_seq,
        reservation_id=reservation_id,
    )

    async def generate():
        iterator = subscription.__aiter__()
        pending: asyncio.Task | None = None
        try:
            yield "retry: 2000\n\n"
            while True:
                if pending is None:
                    pending = asyncio.create_task(anext(iterator))
                try:
                    event = await asyncio.wait_for(
                        asyncio.shield(pending),
                        timeout=15.0,
                    )
                except asyncio.TimeoutError:
                    yield ": heartbeat\n\n"
                    continue
                except StopAsyncIteration:
                    return
                pending = None
                yield _encode_task_update(
                    event,
                    external_task_id=external_task_id,
                )
        finally:
            if pending is not None and not pending.done():
                pending.cancel()
                await asyncio.gather(pending, return_exceptions=True)
            await iterator.aclose()
            if reservation_id is not None:
                await event_hub.release_subscriber_reservation(reservation_id)

    return StreamingResponse(
        generate(),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
    )


@a2a_router.get("/.well-known/agent-card.json")
def get_standard_agent_card(request: Request):
    card = standard_agent_card(base_url=str(request.base_url).rstrip("/"))
    # §8.6: serve the card with caching validators and answer conditional
    # requests (If-None-Match) with 304 carrying the same validators.
    headers = _card_caching_headers(card)
    if _etag_matches(request, headers["ETag"]):
        return Response(status_code=304, headers=headers)
    return JSONResponse(card, headers=headers)


# Register :subscribe before the generic GET /tasks/{task_id} route, or
# Starlette will interpret the suffix as part of a task ID and access storage.
@a2a_router.post("/a2a/rest/message:stream")
@a2a_router.api_route("/a2a/rest/tasks/{task_id}:subscribe", methods=["GET", "POST"])
@a2a_router.get("/a2a/rest/extendedAgentCard")
async def standard_unsupported_operation(
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    version_error = _standard_version_error(request)
    if version_error is not None:
        return version_error
    return JSONResponse(
        error_response("UNSUPPORTED_OPERATION", "This capability is not supported"),
        status_code=400,
    )


@a2a_router.api_route(
    "/a2a/rest/tasks/{task_id}/pushNotificationConfigs", methods=["POST", "GET"],
)
@a2a_router.api_route(
    "/a2a/rest/tasks/{task_id}/pushNotificationConfigs/{config_id}",
    methods=["GET", "DELETE"],
)
async def standard_push_notification_unsupported(
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    version_error = _standard_version_error(request)
    if version_error is not None:
        return version_error
    return JSONResponse(
        error_response(
            "PUSH_NOTIFICATION_NOT_SUPPORTED", "Push notifications are not supported",
        ),
        status_code=400,
    )


@a2a_router.post("/a2a/rest/message:send")
async def standard_message_send(
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    version_error = _standard_version_error(request)
    if version_error is not None:
        return version_error
    payload = await read_optional_json_object(request)
    try:
        message = parse_message(payload)
        service = await _service(request, user, workspace_id)
        if message.task_id is not None:
            # §3.4.2: unknown client-provided taskId -> TaskNotFoundError;
            # a known taskId is a follow-up, which stays an excluded
            # capability (multi-turn continuation).
            existing, _ = await service.get_task(message.task_id)
            if existing.state is A2ATaskState.NOT_FOUND:
                return JSONResponse(
                    error_response("NOT_FOUND", "Task not found"), status_code=404,
                )
            raise UnsupportedOperationError(
                "message.taskId is not supported by this release"
            )
        view, _snapshot = await service.create_task(
            A2ATaskCreateRequest(
                message=message.text,
                message_id=message.message_id,
                session_id=message.context_id,
                task_id=message.task_id,
                context={},
            )
        )
    except (RunConflictError, SessionBusyError) as exc:
        conflict_code = (
            "IDEMPOTENCY_CONFLICT"
            if isinstance(exc, IdempotencyConflictError)
            else "CONFLICT"
        )
        return JSONResponse(
            error_response(conflict_code, str(exc)),
            status_code=409,
        )
    except UnsupportedOperationError as exc:
        return JSONResponse(
            error_response("UNSUPPORTED_OPERATION", str(exc)), status_code=400,
        )
    except ContentTypeNotSupportedError as exc:
        return JSONResponse(
            error_response("CONTENT_TYPE_NOT_SUPPORTED", str(exc)), status_code=400,
        )
    except PushNotificationNotSupportedError as exc:
        return JSONResponse(
            error_response("PUSH_NOTIFICATION_NOT_SUPPORTED", str(exc)),
            status_code=400,
        )
    except ValueError as exc:
        return JSONResponse(
            error_response("INVALID_ARGUMENT", str(exc)),
            status_code=400,
        )
    # §3.2.2 execution mode: blocking is the default. returnImmediately=true
    # returns the current snapshot right away; otherwise wait for a terminal
    # or interrupted state (SEND_WAIT_STOP_STATES) or the server deadline.
    if not message.return_immediately and view.state not in SEND_WAIT_STOP_STATES:
        view, _snapshot = await service.wait_for_task_state(
            view.id, session_id=message.context_id
        )
    return {"task": project_task(view, input_message_id=message.message_id)}


@a2a_router.get("/a2a/rest/tasks")
async def standard_tasks_list(
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    version_error = _standard_version_error(request)
    if version_error is not None:
        return version_error
    try:
        query = parse_list_tasks_query(request.query_params)
        service = await _service(request, user, workspace_id)
        views = await service.list_tasks()
    except ValueError as exc:
        return JSONResponse(
            error_response("INVALID_ARGUMENT", str(exc)),
            status_code=400,
        )
    return build_task_list_response(views, query)


@a2a_router.get("/a2a/rest/tasks/{task_id}")
async def standard_tasks_get(
    task_id: str,
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    version_error = _standard_version_error(request)
    if version_error is not None:
        return version_error
    context_id = str(request.query_params.get("contextId") or "").strip() or None
    try:
        service = await _service(request, user, workspace_id)
        view, _snapshot = await service.get_task(task_id, session_id=context_id)
    except ValueError as exc:
        return JSONResponse(
            error_response("INVALID_ARGUMENT", str(exc)),
            status_code=400,
        )
    if view.state is A2ATaskState.NOT_FOUND:
        return JSONResponse(error_response("NOT_FOUND", "Task not found"), status_code=404)
    return project_task(view)


@a2a_router.post("/a2a/rest/tasks/{task_id}:cancel")
async def standard_tasks_cancel(
    task_id: str,
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    version_error = _standard_version_error(request)
    if version_error is not None:
        return version_error
    try:
        service = await _service(request, user, workspace_id)
        view = await service.cancel_task(task_id, reject_terminal=True)
    except RunNotFoundError:
        return JSONResponse(error_response("NOT_FOUND", "Task not found"), status_code=404)
    except TaskNotCancelableError as exc:
        return JSONResponse(
            error_response("TASK_NOT_CANCELABLE", str(exc)),
            status_code=400,
        )
    return project_task(view)


@a2a_router.get("/.well-known/a2a/agent-card.json")
def get_agent_card(request: Request):
    base_url = str(request.base_url).rstrip("/")
    return {
        "name": "onto-agent",
        "description": "A2A adapter over canonical asynchronous Runs",
        "version": "0.1.0",
        "url": base_url,
        "capabilities": {
            "streaming": True,
            "cancellation": True,
            "supports_user_interaction": False,
        },
        "endpoints": {
            "create_task": "/a2a/tasks",
            "get_task": "/a2a/tasks/{task_id}",
            "cancel_task": "/a2a/tasks/{task_id}",
            "task_events": "/a2a/tasks/{task_id}/events",
            "stream_create": "/a2a/tasks/stream",
        },
        "authentication": {
            "type": "bearer",
            "notes": "Same authentication as the canonical agent endpoints",
        },
    }


def _task_request(payload: dict[str, Any], message: str) -> A2ATaskCreateRequest:
    context = payload.get("context")
    if context is not None and not isinstance(context, dict):
        raise ValueError("context must be an object or null")
    return A2ATaskCreateRequest(
        message=message,
        session_id=payload.get("session_id") or None,
        task_id=str(payload.get("task_id") or "").strip() or None,
        context=dict(context or {}),
    )


@a2a_router.post("/a2a/tasks")
async def create_task(
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    payload = await read_optional_json_object(request)
    message = _extract_message(payload)
    if not message:
        return JSONResponse({"error": "message is required"}, status_code=400)
    try:
        service = await _service(request, user, workspace_id)
        view, _snapshot = await service.create_task(
            _task_request(payload, message)
        )
    except (RunConflictError, SessionBusyError) as exc:
        return JSONResponse(
            {"error": str(exc), "error_code": exc.error_code},
            status_code=409,
        )
    except ValueError as exc:
        return JSONResponse({"error": str(exc)}, status_code=400)
    return JSONResponse({"task": view.to_dict()}, status_code=202)


@a2a_router.get("/a2a/tasks/{task_id}")
async def get_task(
    task_id: str,
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    session_id = str(request.query_params.get("session_id") or "").strip() or None
    try:
        if session_id:
            session_id = validate_session_id(session_id)
        service = await _service(request, user, workspace_id)
        view, _snapshot = await service.get_task(
            task_id,
            session_id=session_id,
        )
    except ValueError as exc:
        return JSONResponse({"error": str(exc)}, status_code=400)
    return JSONResponse(
        {"task": view.to_dict()},
        status_code=404 if view.state is A2ATaskState.NOT_FOUND else 200,
    )


@a2a_router.delete("/a2a/tasks/{task_id}")
async def cancel_task(
    task_id: str,
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    try:
        service = await _service(request, user, workspace_id)
        view = await service.cancel_task(task_id)
    except RunNotFoundError:
        return JSONResponse({"error": "Task not found"}, status_code=404)
    return {"success": True, "task": view.to_dict()}


@a2a_router.get("/a2a/tasks/{task_id}/events")
async def replay_task_events(
    task_id: str,
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    service = await _service(request, user, workspace_id)
    view, snapshot = await service.get_task(task_id)
    if view.state is A2ATaskState.NOT_FOUND:
        return JSONResponse({"error": "Task not found"}, status_code=404)
    canonical_run_id = (
        snapshot.run_id if snapshot is not None else await service.canonical_run_id(task_id)
    )
    if not canonical_run_id:
        return JSONResponse({"error": "Task not found"}, status_code=404)
    try:
        after_seq = _event_cursor(request)
    except ValueError as exc:
        return JSONResponse({"error": str(exc)}, status_code=400)
    return await _task_stream(
        request,
        external_task_id=task_id,
        canonical_run_id=canonical_run_id,
        after_seq=after_seq,
    )


@a2a_router.post("/a2a/tasks/stream")
async def create_task_and_stream(
    request: Request,
    user: AuthUser = Depends(require_authenticated_user),
    workspace_id: str = Depends(require_workspace_id),
):
    payload = await read_optional_json_object(request)
    message = _extract_message(payload)
    if not message:
        return JSONResponse({"error": "message is required"}, status_code=400)
    if not str(payload.get("session_id") or "").strip():
        return JSONResponse({"error": "session_id is required"}, status_code=400)
    try:
        after_seq = _event_cursor(request)
        service = await _service(request, user, workspace_id)
        view, snapshot = await service.create_task(
            _task_request(payload, message)
        )
    except (RunConflictError, SessionBusyError) as exc:
        return JSONResponse(
            {"error": str(exc), "error_code": exc.error_code},
            status_code=409,
        )
    except ValueError as exc:
        return JSONResponse({"error": str(exc)}, status_code=400)
    return await _task_stream(
        request,
        external_task_id=view.id,
        canonical_run_id=snapshot.run_id,
        after_seq=after_seq,
    )
