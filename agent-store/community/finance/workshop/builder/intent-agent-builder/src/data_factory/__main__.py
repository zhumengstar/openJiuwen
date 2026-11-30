"""Independent-process entry for Data Factory Agent (L1 §6.3, §6.4).

FEAT-009: AgentApp (openjiuwen-runtime-service) + A2A server side-by-side in the
same process, sharing one DataFactoryAgent business instance.

AgentApp endpoints (L2 §9.3):
  - GET  /health             → 200 {"status":"ready"} / 503 {"status":"not_ready"}
  - POST /query              → SSE streaming via runtime-service @app.query
  - POST /reset_conversation → reset session, session_id via X-Session-Id header

Startup:
  - ``python -m data_factory`` → AgentApp + A2A HTTP server (default)

Production requires openjiuwen-core (PyPI: ``openjiuwen==0.1.16``) and
openjiuwen-runtime-service (PyPI: ``openjiuwen-runtime-service==0.1.0``)
on Python >=3.11,<3.14.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
import sys
from typing import Any

from data_factory.context.agent_session import validate_session_token
from data_factory.deployment_config import load_deployment_config
from transport_policy import loopback_service_url, require_loopback_host

_STDERR_LOGGER = logging.getLogger(f"{__name__}.stderr")


def _configure_logging() -> None:
    """Route all library logs to stderr; stdout is reserved for the HTTP server."""
    root = logging.getLogger()
    for handler in list(root.handlers):
        root.removeHandler(handler)
    stderr_handler = logging.StreamHandler(sys.stderr)
    stderr_handler.setFormatter(logging.Formatter("%(asctime)s | %(name)s | %(levelname)s | %(message)s"))
    root.addHandler(stderr_handler)
    if root.level == logging.NOTSET:
        root.setLevel(logging.INFO)


def _parse_args(argv: list[str] | None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(prog="python -m data_factory")
    parser.add_argument(
        "--serve-a2a",
        action="store_true",
        default=True,
        help="Serve A2A JSON-RPC HTTP (default; requires openjiuwen[all-a2a])",
    )
    parser.add_argument(
        "--config",
        default=os.environ.get("DF_DEPLOYMENT_CONFIG", ""),
        help="Path to deployment config YAML (env DF_DEPLOYMENT_CONFIG)",
    )
    parser.add_argument(
        "--interface-url",
        default=os.environ.get(
            "DF_A2A_INTERFACE_URL",
            loopback_service_url("127.0.0.1", 8765, "/a2a/jsonrpc/"),
        ),
        help="A2A JSON-RPC base URL (host/port + path); env DF_A2A_INTERFACE_URL",
    )
    parser.add_argument(
        "--host",
        default=None,
        help="Override listen host (rewrites --interface-url host)",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=None,
        help="Override listen port (rewrites --interface-url port)",
    )
    parser.add_argument(
        "--agentapp-port",
        type=int,
        default=None,
        help="AgentApp HTTP port (default: A2A port + 1, e.g. 8766)",
    )
    return parser.parse_args(argv)


def _rewrite_interface_url(url: str, host: str | None, port: int | None) -> str:
    from urllib.parse import urlparse

    parsed = urlparse(url)
    hostname = host or parsed.hostname or "127.0.0.1"
    listen_port = port if port is not None else (parsed.port or 8765)
    require_loopback_host(hostname)
    path = parsed.path or "/a2a/jsonrpc/"
    if "jsonrpc" in path.lower() and not path.endswith("/"):
        path = path + "/"
    if parsed.scheme not in {"", "http"}:
        raise ValueError("this local listener requires a loopback HTTP interface URL")
    return loopback_service_url(hostname, listen_port, path)


def _build_agentapp(
    agent: Any,
    config: Any,
    agentapp_port: int,
) -> Any:
    """Build runtime-service AgentApp with /health, /query SSE, /reset_conversation (L2 §9.3)."""
    try:
        from openjiuwen_runtime.service import AgentApp
    except ImportError:
        _STDERR_LOGGER.error(
            "openjiuwen-runtime-service is required for AgentApp. pip install openjiuwen-runtime-service==0.1.0"
        )
        return None

    app = AgentApp(
        app_name="DataFactoryAgent",
        app_description="Multi-stage data pipeline orchestration agent (FEAT-009~013)",
        version="0.1.1",
    )
    app.agent = agent

    # ── /query — SSE streaming via runtime-service @app.query (L2 §9.3) ──
    @app.query
    async def query(messages, request, cancel_event=None):
        from data_factory.a2a.adapter import AgentMessageReceiver

        receiver = AgentMessageReceiver(agent)
        message, data, attachments = _runtime_request(messages, request)
        # Extract workspace_paths from data payload (top-level for build_agent_message)
        workspace_paths = data.pop("workspace_paths", []) or []
        # Absolute workspace paths are not Data Part; only trusted inject may use them.
        builder_context = data.pop("builder_context", None)
        trusted_payload = {
            "session_id": None,
            "workspace_root": data.pop("workspace_root", None)
            or data.pop("workspaceRoot", None)
            or data.pop("workspace_context_root", None),
            "source": data.pop("source", None)
            or data.pop("builder_context_source", None)
            or data.pop("context_source", None),
        }
        if isinstance(builder_context, dict):
            trusted_payload["builder_context"] = builder_context
        file_parts = list(data.pop("file_parts", []) or [])
        file_parts.extend(_normalize_query_attachments(attachments))
        body = {
            "natural_language": message,
            "workspace_paths": workspace_paths,
            "data_part": data,
            "file_parts": file_parts,
        }
        conversation_id = getattr(request, "conversation_id", None)
        if conversation_id is None and isinstance(request, dict):
            conversation_id = request.get("conversation_id")
        if not conversation_id:
            yield (
                {
                    "type": "error",
                    "code": "MISSING_SESSION_ID",
                    "message": "conversation_id is required (equals Builder session_id; Agent does not mint ids)",
                },
                True,
            )
            return

        msg = receiver.build_agent_message(body)
        validation = receiver.validate(msg)
        if not validation.ok:
            yield (
                {
                    "type": "error",
                    "code": validation.code,
                    "message": validation.message,
                },
                True,
            )
            return

        conversation_id = str(conversation_id)
        trusted_payload["session_id"] = conversation_id
        from data_factory.context.runtime_workspace import bind_request_workspace

        bind_request_workspace(agent, trusted_payload, conversation_id, prefer_runtime_cwd=True)
        watcher = None
        if cancel_event is not None:
            watcher = asyncio.create_task(_watch_cancel_event(cancel_event, agent, conversation_id))
        try:
            async for event in agent.handle_agent_message(msg, conversation_id):
                if _cancel_event_is_set(cancel_event):
                    agent.on_cancel(conversation_id)
                    yield (
                        {
                            "type": "status",
                            "content": {
                                "type": "status",
                                "status": "cancelled",
                                "session_id": conversation_id,
                            },
                        },
                        True,
                    )
                    return
                if isinstance(event, dict):
                    content = event
                elif hasattr(event, "to_dict"):
                    content = event.to_dict()
                else:
                    content = str(event)
                yield {"type": "data", "content": content}, False
        finally:
            if watcher is not None:
                watcher.cancel()
                try:
                    await watcher
                except asyncio.CancelledError:
                    pass

    # ── Override built-in /health with L1 §6.3 ready check ──
    # Remove the runtime-service default /health route, then register ours.
    app.app.router.routes[:] = [route for route in app.app.router.routes if getattr(route, "path", None) != "/health"]

    from fastapi.responses import JSONResponse

    @app.app.get("/health")
    async def health():
        try:
            # Check 1: openjiuwen-core availability
            status = agent.core_status
            if not status.get("available", False):
                return JSONResponse(
                    status_code=503,
                    content={"status": "not_ready", "reason": "openjiuwen-core unavailable"},
                )

            # Check 2: workspace root exists and is writable
            try:
                ws_root = agent.workspace.workspace_root()
                if not ws_root.is_dir():
                    return JSONResponse(
                        status_code=503,
                        content={"status": "not_ready", "reason": "workspace root not found"},
                    )
                test_file = ws_root / ".health_check"
                test_file.write_text("ok", encoding="utf-8")
                test_file.unlink()
            except Exception as exc:
                return JSONResponse(
                    status_code=503,
                    content={"status": "not_ready", "reason": f"workspace not writable: {exc}"},
                )

            # Check 3: Checkpointer — in_memory is not ready (L2 §1 / FEAT-009 VER-004)
            kind = (
                str(getattr(agent, "_checkpointer_kind", None) or agent.config.checkpointer.type or "").strip().lower()
            )
            if kind == "in_memory":
                return JSONResponse(
                    status_code=503,
                    content={
                        "status": "not_ready",
                        "reason": "in_memory checkpointer is not allowed",
                    },
                )

            import asyncio as _asyncio

            ck = getattr(agent, "_state_store", None) or getattr(agent, "_checkpointer", None)
            if ck is not None and hasattr(ck, "session_exists"):
                try:
                    result = ck.session_exists("__health_check__")
                    if _asyncio.iscoroutine(result):
                        await result
                except Exception as exc:
                    return JSONResponse(
                        status_code=503,
                        content={"status": "not_ready", "reason": f"checkpointer not ready: {exc}"},
                    )

            return JSONResponse(status_code=200, content={"status": "ready"})
        except Exception:
            return JSONResponse(
                status_code=503,
                content={"status": "not_ready", "reason": "health check failed"},
            )

    # ── Override built-in /reset_conversation: X-Session-Id header (L2 §9.3) ──
    app.app.router.routes[:] = [
        route for route in app.app.router.routes if getattr(route, "path", None) != "/reset_conversation"
    ]

    from fastapi import Header

    @app.app.post("/reset_conversation")
    async def reset_conversation(
        x_session_id: str = Header(None, alias="X-Session-Id"),
    ):
        try:
            session_id = x_session_id or ""
            if not session_id:
                return JSONResponse(
                    status_code=400,
                    content={"ok": False, "code": "MISSING_SESSION_ID", "message": "X-Session-Id header is required"},
                )
            try:
                session_id = validate_session_token(session_id)
            except ValueError as exc:
                return JSONResponse(
                    status_code=400,
                    content={"ok": False, "code": "INVALID_SESSION_TOKEN", "message": str(exc)},
                )
            result = agent.session_cleaner.reset_conversation(session_id)
            return JSONResponse(
                status_code=200,
                content={"ok": True, "cleaned": result.cleaned, "session_id": session_id},
            )
        except Exception as exc:
            return JSONResponse(
                status_code=500,
                content={"ok": False, "code": "INTERNAL_ERROR", "message": str(exc)},
            )

    return app


def _cancel_event_is_set(cancel_event: Any) -> bool:
    if cancel_event is None:
        return False
    is_set = getattr(cancel_event, "is_set", None)
    if callable(is_set):
        return bool(is_set())
    return bool(cancel_event)


async def _watch_cancel_event(cancel_event: Any, agent: Any, session_id: str) -> None:
    """Propagate AgentApp cancel_event to DataFactoryAgent.on_cancel (L2 §9.5)."""
    if cancel_event is None or not session_id:
        return
    wait = getattr(cancel_event, "wait", None)
    try:
        if callable(wait):
            result = wait()
            if asyncio.iscoroutine(result):
                await result
        else:
            while not _cancel_event_is_set(cancel_event):
                await asyncio.sleep(0.05)
    except asyncio.CancelledError:
        return
    ctx = agent.session_store.get(session_id)
    if ctx is not None and ctx.status in ("running", "waiting_input"):
        agent.on_cancel(session_id)


def _runtime_request(messages, request) -> tuple[str, dict[str, Any], list[Any]]:
    """Extract user message + data payload from runtime-service query request."""
    message = ""
    payload: dict[str, Any] = {}
    attachments: list[Any] = []
    for item in reversed(list(messages or ())):
        if isinstance(item, dict) and item.get("role") == "user":
            message = str(item.get("content", ""))
            if isinstance(item.get("data"), dict):
                payload.update(item["data"])
            attachments.extend(list(item.get("attachments", ()) or ()))
            break
    if hasattr(request, "model_dump"):
        raw = request.model_dump()
        if isinstance(raw, dict) and isinstance(raw.get("data"), dict):
            payload.update(dict(raw.get("data") or {}))
    elif isinstance(request, dict):
        payload.update(dict(request.get("data") or {}))
    return message, payload, attachments


def _normalize_query_attachments(attachments: list[Any]) -> list[dict[str, Any]]:
    """Map AgentApp /query attachments onto AgentMessage file_parts dicts."""
    from data_factory.a2a.adapter import _extract_file_parts

    normalized: list[dict[str, Any]] = []
    for item in attachments or []:
        if isinstance(item, dict):
            normalized.append(dict(item))
            continue
        filename = getattr(item, "filename", None) or getattr(item, "name", None)
        content = getattr(item, "content", None) or getattr(item, "bytes", None)
        if filename is None and content is None:
            continue
        payload: dict[str, Any] = {}
        if filename is not None:
            payload["filename"] = str(filename)
        if content is not None:
            payload["content"] = content
        if payload:
            normalized.append(payload)
    return [
        {"filename": part.filename, "content": part.content} for part in _extract_file_parts({"file_parts": normalized})
    ]


def _run_agentapp(
    agent: Any,
    config: Any,
    agentapp_port: int,
    agentapp_host: str,
) -> Any:
    """Start AgentApp FastAPI in a daemon thread; return (thread, app)."""
    import threading

    agent_app = _build_agentapp(agent, config, agentapp_port)
    if agent_app is None:
        return None

    import uvicorn

    def _serve():
        uvicorn.run(agent_app.app, host=agentapp_host, port=agentapp_port, log_level="warning")

    thread = threading.Thread(target=_serve, name="agentapp-server", daemon=True)
    thread.start()
    _STDERR_LOGGER.info(
        "AgentApp started on %s:%s (health, reset_conversation, query)",
        agentapp_host,
        agentapp_port,
    )
    return thread


def _run_a2a_serve(
    config_path: str,
    interface_url: str,
    agentapp_port: int | None,
) -> int:
    from urllib.parse import urlparse

    from data_factory.a2a.runtime_serve import a2a_serve_available, serve_a2a
    from data_factory.agent import create_agent

    # Load deployment config
    config = load_deployment_config(config_path or None)
    issues = config.validate()
    if issues:
        for issue in issues:
            _STDERR_LOGGER.error("Deployment config issue: %s", issue)
        return 2

    # Create agent with config
    try:
        agent = create_agent(config=config, require_core=True)
    except RuntimeError as exc:
        _STDERR_LOGGER.error(
            "%s",
            json.dumps(
                {"ok": False, "code": "CORE_UNAVAILABLE", "message": str(exc)},
                ensure_ascii=False,
            ),
        )
        return 2

    from data_factory.context.runtime_workspace import read_openjiuwen_workspace

    runtime_root = read_openjiuwen_workspace()
    if runtime_root:
        agent.apply_workspace_context(runtime_root)

    # Check A2A deps
    ok, hint = a2a_serve_available()
    if not ok:
        _STDERR_LOGGER.error(
            "%s",
            json.dumps(
                {"ok": False, "code": "A2A_DEPS_MISSING", "message": hint},
                ensure_ascii=False,
            ),
        )
        return 3

    # ── Start AgentApp side-by-side with A2A (L2 §9.1) ─────────────────────
    parsed = urlparse(interface_url)
    agentapp_host = parsed.hostname or "127.0.0.1"
    app_port = agentapp_port if agentapp_port is not None else (parsed.port or 8765) + 1
    _run_agentapp(agent, config, app_port, agentapp_host)

    _STDERR_LOGGER.info(
        "%s",
        json.dumps(
            {
                "ok": True,
                "event": "agent_started",
                "mode": "a2a_http",
                "interface_url": interface_url,
                "agentapp_url": loopback_service_url(agentapp_host, app_port),
                "registration": agent.runtime_registration(),
            },
            ensure_ascii=False,
        ),
    )

    serve_a2a(agent=agent, interface_url=interface_url)
    return 0


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)
    _configure_logging()

    url = _rewrite_interface_url(args.interface_url, args.host, args.port)
    return _run_a2a_serve(config_path=args.config, interface_url=url, agentapp_port=args.agentapp_port)


if __name__ == "__main__":
    raise SystemExit(main())
