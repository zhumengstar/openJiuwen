"""Serve Data Factory Agent over openjiuwen A2A (JSON-RPC HTTP) (L2 §3.3).

FEAT-009: Replaces the old RPC-operation-based A2A server with an Agent Message
based server. Uses openjiuwen ``A2AServer`` (from ``openjiuwen.extensions.a2a``)
and ``AgentCard``. AgentCard describes Agent capabilities. Invoke handler
forwards Agent Messages to DataFactoryAgent and returns ``AgentResult``.

Requires: ``pip install 'openjiuwen[all-a2a]'`` (pulls ``a2a-sdk``).
"""

from __future__ import annotations

import asyncio
import importlib.util
import logging
from collections.abc import AsyncIterator
from typing import Any

from data_factory.a2a.adapter import AgentMessageReceiver
from data_factory.agent import DataFactoryAgent
from data_factory.context.agent_session import validate_session_token
from data_factory.context.runtime_workspace import bind_request_workspace

logger = logging.getLogger(__name__)

# Core TaskStatus values used by AgentResult.status (not Agent Session status).
_A2A_TASK_STATUS = {
    "running": "working",
    "working": "working",
    "submitted": "submitted",
    "waiting_input": "input-required",
    "input-required": "input-required",
    "completed": "completed",
    "success": "completed",
    "completed_with_issues": "completed",
    "failed": "failed",
    "cancelled": "canceled",
    "canceled": "canceled",
}


def to_a2a_task_status(internal: Any) -> str:
    """Map Agent Session / stream status onto core TaskStatus strings."""
    if isinstance(internal, bool):
        return "completed" if internal else "failed"
    if internal is None:
        return "working"
    if hasattr(internal, "value"):
        internal = getattr(internal, "value")
    mapped = _A2A_TASK_STATUS.get(str(internal).strip().lower())
    return mapped or "working"


def session_id_from_request(request: dict[str, Any]) -> str:
    """A2A contextId = Builder session_id; never mint a new id (L1 §5.1).

    Validates the token to prevent path traversal (e.g. ``../escaped``).
    Returns empty string if no session_id found or validation fails.
    """
    raw: str = ""
    for key in (
        "session_id",
        "sessionId",
        "contextId",
        "context_id",
        "conversation_id",
        "conversationId",
    ):
        value = request.get(key)
        if value:
            raw = str(value)
            break
    else:
        metadata = request.get("metadata") or {}
        if isinstance(metadata, dict):
            for key in ("session_id", "sessionId", "contextId", "conversation_id"):
                value = metadata.get(key)
                if value:
                    raw = str(value)
                    break
    if not raw:
        return ""
    try:
        return validate_session_token(raw)
    except ValueError:
        logger.warning("Rejected invalid session_id token from A2A request")
        return ""


def a2a_serve_available() -> tuple[bool, str | None]:
    """Return (ok, error_hint). Checks for a2a-sdk, fastapi, uvicorn availability."""
    missing: list[str] = []
    for mod in ("a2a", "fastapi", "uvicorn"):
        if importlib.util.find_spec(mod) is None:
            missing.append(mod)
    if missing:
        return False, (
            f"A2A server deps missing ({', '.join(missing)}). "
            "Install: pip install 'openjiuwen[all-a2a]>=0.1.16' "
            "a2a-sdk[http-server]==1.0.0 fastapi uvicorn"
        )
    return True, None


def build_agent_card(
    *,
    interface_url: str,
    agent: DataFactoryAgent | None = None,
) -> Any:
    """Build openjiuwen AgentCard for Data Factory Agent.

    FEAT-009: AgentCard describes the Agent's natural-language interface,
    not RPC operations.
    """
    try:
        from openjiuwen.core.single_agent.schema.agent_card import AgentCard
    except ImportError as exc:
        raise RuntimeError(
            "openjiuwen-core is required for AgentCard. Install: pip install openjiuwen>=0.1.16"
        ) from exc

    agent = agent or DataFactoryAgent(require_core=True)
    reg = agent.runtime_registration()

    return AgentCard(
        id=reg.get("agent_name") or "data-factory-agent",
        name=reg.get("agent_name") or "data-factory-agent",
        description=(
            "Data Factory Agent — intent sample synthesis, inspection, "
            "deduplication, and dataset splitting. "
            "Send natural language instructions via A2A Agent Message."
        ),
        interface_url=interface_url,
        input_params={
            "type": "object",
            "properties": {
                "natural_language": {
                    "type": "string",
                    "description": "Natural language instruction describing the data preparation task",
                },
                "workspace_paths": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "Workspace-relative paths to referenced files",
                },
                "file_parts": {
                    "type": "array",
                    "description": "A2A File Parts (filename + content)",
                },
                "data_part": {
                    "type": "object",
                    "description": "Non-secret configuration parameters",
                },
            },
        },
        output_params={
            "type": "object",
            "properties": {
                "conclusion": {"type": "string"},
                "file_parts": {"type": "array"},
                "status": {"type": "string"},
            },
        },
    )


def _agent_result_cls() -> Any:
    try:
        from openjiuwen.core.single_agent.schema.agent_result import AgentResult
    except ImportError as exc:
        raise RuntimeError(
            "openjiuwen-core is required for AgentResult. Install: pip install openjiuwen>=0.1.16"
        ) from exc
    return AgentResult


def _make_agent_result(
    *,
    session_id: str | None,
    status: Any,
    metadata: dict[str, Any] | None = None,
) -> Any:
    from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

    agent_result_type = _agent_result_cls()
    event = metadata or {}
    parts: list[Any] = []
    event_type = event.get("type")
    if event_type == "message" and event.get("content"):
        parts.append(Part(text=str(event["content"])))
    elif event_type == "file" and event.get("path"):
        parts.append(Part(url=str(event["path"])))
    elif event_type == "status":
        pipeline_result = (event.get("metadata") or {}).get("pipeline_result")
        if isinstance(pipeline_result, dict):
            parts.append(Part(data={"pipeline_result": pipeline_result}))
            for path in (pipeline_result.get("artifacts") or {}).get("testsets", []):
                locator = str(path).replace("\\", "/")
                if locator.startswith("testsets/"):
                    parts.append(Part(url=locator))
    payload: dict[str, Any] = {
        "status": to_a2a_task_status(status),
        "metadata": event,
    }
    if parts:
        payload["artifacts"] = [Artifact(artifactId="result", name="result", parts=parts)]
    if session_id:
        payload["sessionId"] = session_id
    return agent_result_type(**payload)


async def handle_a2a_invoke(
    receiver: AgentMessageReceiver,
    request: dict[str, Any],
) -> Any:
    """A2A invoke path used by A2AServer and by tests without a2a-sdk HTTP."""
    msg_type = request.get("type")
    if msg_type in ("session_cleanup",):
        control = receiver.handle_control_message(request)
        return _make_agent_result(
            session_id=control.get("session_id"),
            status="completed" if control.get("ok") else "failed",
            metadata={"control_message": control},
        )

    agent_message = receiver.build_agent_message(request)
    validation = receiver.validate(agent_message)
    if not validation.ok:
        return _make_agent_result(
            session_id=session_id_from_request(request) or None,
            status="failed",
            metadata={
                "ok": False,
                "code": validation.code,
                "message": validation.message,
            },
        )

    session_id = session_id_from_request(request)
    if not session_id:
        return _make_agent_result(
            session_id=None,
            status="failed",
            metadata={
                "ok": False,
                "code": "MISSING_SESSION_ID",
                "message": "session_id is required (A2A contextId = Builder session_id)",
            },
        )

    bind_request_workspace(receiver.agent, request, session_id)
    result = await receiver.agent.invoke(agent_message, session_id)
    return _make_agent_result(
        session_id=session_id,
        status=result.get("status", "completed"),
        metadata={"ok": True, **result},
    )


async def handle_a2a_stream(
    receiver: AgentMessageReceiver,
    request: dict[str, Any],
) -> AsyncIterator[Any]:
    """A2A streaming path: each yield is an AgentResult with TaskStatus."""
    msg_type = request.get("type")
    if msg_type in ("session_cleanup",):
        control = receiver.handle_control_message(request)
        yield _make_agent_result(
            session_id=control.get("session_id"),
            status="completed" if control.get("ok") else "failed",
            metadata={"control_message": control},
        )
        return

    agent_message = receiver.build_agent_message(request)
    validation = receiver.validate(agent_message)
    if not validation.ok:
        yield _make_agent_result(
            session_id=session_id_from_request(request) or None,
            status="failed",
            metadata={
                "ok": False,
                "code": validation.code,
                "message": validation.message,
            },
        )
        return

    session_id = session_id_from_request(request)
    if not session_id:
        yield _make_agent_result(
            session_id=None,
            status="failed",
            metadata={
                "ok": False,
                "code": "MISSING_SESSION_ID",
                "message": "session_id is required",
            },
        )
        return

    bind_request_workspace(receiver.agent, request, session_id)
    async for event in receiver.agent.handle_agent_message(agent_message, session_id):
        event_status = "working"
        if isinstance(event, dict):
            if event.get("type") == "status":
                event_status = event.get("status") or "working"
            elif event.get("type") == "clarifying_question":
                event_status = "waiting_input"
            elif event.get("type") == "error":
                event_status = "failed"
        yield _make_agent_result(
            session_id=session_id,
            status=event_status,
            metadata=event if isinstance(event, dict) else {"event": event},
        )


def _wire_a2a_cancel(server: Any, agent: DataFactoryAgent) -> None:
    """Propagate A2A Task cancel to DataFactoryAgent.on_cancel (L2 §9.5)."""
    executor = (
        getattr(server, "executor", None)
        or getattr(server, "_executor", None)
        or getattr(server, "agent_executor", None)
    )
    if executor is None:
        logger.warning("A2AServer has no executor to wrap for cancel")
        return
    orig = getattr(executor, "cancel", None)
    if not callable(orig):
        logger.warning("A2A executor has no cancel() to wrap")
        return

    async def cancel(context: Any, *args: Any, **kwargs: Any) -> Any:
        ctx_id = None
        if isinstance(context, dict):
            ctx_id = context.get("contextId") or context.get("context_id") or context.get("session_id")
        else:
            ctx_id = (
                getattr(context, "context_id", None)
                or getattr(context, "contextId", None)
                or getattr(context, "session_id", None)
            )
            if callable(ctx_id):
                ctx_id = ctx_id()
            task = getattr(context, "task", None) or getattr(context, "current_task", None)
            if not ctx_id and task is not None:
                ctx_id = getattr(task, "context_id", None) or getattr(task, "contextId", None)
        if ctx_id:
            agent.on_cancel(str(ctx_id))
        result = orig(context, *args, **kwargs)
        if asyncio.iscoroutine(result):
            return await result
        return result

    executor.cancel = cancel


async def create_a2a_server(
    *,
    agent: DataFactoryAgent,
    interface_url: str,
) -> Any:
    """Create an openjiuwen A2AServer wired to DataFactoryAgent.

    Uses ``openjiuwen.extensions.a2a.a2a_server.A2AServer`` (L2 §9.1).
    Handler returns ``AgentResult`` (not plain dict).  Uses ``AgentMessageReceiver``
    to validate and forward Agent Messages.

    Raises ``RuntimeError`` when ``a2a-sdk`` is not installed.
    """
    try:
        from openjiuwen.extensions.a2a.a2a_server import A2AServer  # noqa: F811
    except ImportError as exc:
        raise RuntimeError(
            "openjiuwen.extensions.a2a.a2a_server requires a2a-sdk. "
            "Install: pip install 'openjiuwen[all-a2a]>=0.1.16' a2a-sdk[http-server]==1.0.0"
        ) from exc

    receiver = AgentMessageReceiver(agent)

    async def invoke_handler(request: dict[str, Any]) -> Any:
        return await handle_a2a_invoke(receiver, request)

    async def stream_handler(request: dict[str, Any]):
        async for item in handle_a2a_stream(receiver, request):
            yield item

    card = build_agent_card(interface_url=interface_url, agent=agent)
    server = A2AServer(
        agent_card=card,
        invoke_handler=invoke_handler,
        stream_handler=stream_handler,
        interface_url=interface_url,
        rpc_url="/a2a/jsonrpc/",
    )
    _wire_a2a_cancel(server, agent)
    return server


def serve_a2a(
    *,
    agent: DataFactoryAgent,
    interface_url: str,
) -> None:
    """Start the A2A HTTP server (blocking). Uses A2AServer.start() (L2 §9.2)."""
    from urllib.parse import urlparse

    parsed = urlparse(interface_url)
    host = parsed.hostname or "127.0.0.1"
    port = parsed.port or 8765

    async def _serve() -> None:
        server = await create_a2a_server(agent=agent, interface_url=interface_url)
        logger.info("A2A server starting on %s:%s", host, port)
        await server.start(host=host, port=port)

    try:
        asyncio.run(_serve())
    except KeyboardInterrupt:
        logger.info("A2A server stopped by user")
