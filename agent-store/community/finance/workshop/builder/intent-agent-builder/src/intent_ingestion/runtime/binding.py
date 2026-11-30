"""Bind the transport-neutral online Agent to openJiuwen AgentApp."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

from .online_agent import IntentIngestionAgent


@dataclass(frozen=True, slots=True)
class RuntimeBindingError(Exception):
    """Safe diagnostic for missing or incompatible Runtime components."""

    stage: str
    reason: str
    action: str

    def __post_init__(self) -> None:
        Exception.__init__(self, self.reason)


def create_runtime_app(
    online_agent: IntentIngestionAgent,
    *,
    agent_app_cls: type | None = None,
) -> Any:
    """Register the same online Agent instance with Runtime's AgentApp."""

    if isinstance(online_agent, IntentIngestionAgent) and not online_agent.material_boundary_configured:
        raise RuntimeBindingError(
            "material_boundary",
            "Runtime material roots are not configured",
            "construct the Agent with one or more allowed material roots",
        )
    if agent_app_cls is None:
        try:
            from openjiuwen_runtime.service import AgentApp
        except ImportError as exc:
            raise RuntimeBindingError(
                "runtime_import",
                "openJiuwen Runtime service is unavailable",
                "install the approved Runtime package and retry registration",
            ) from exc
        agent_app_cls = AgentApp
    try:
        app = agent_app_cls(
            app_name="IntentIngestionService",
            app_description="Validate layered Intent lists and semantic conflicts",
            version="0.1.0",
        )
        app.agent = online_agent

        @app.query
        async def query(messages, request, cancel_event=None):
            del cancel_event
            message, data, attachments = _runtime_request(messages, request)
            conversation_id = getattr(request, "conversation_id", None)
            if conversation_id is None and isinstance(request, dict):
                conversation_id = request.get("conversation_id")
            response = await online_agent.handle(
                message,
                attachments,
                data,
                conversation_id=conversation_id,
            )
            yield (
                {
                    "type": "data",
                    "content": response.to_dict(),
                },
                True,
            )

        return app
    except Exception as exc:
        raise RuntimeBindingError(
            "runtime_registration",
            type(exc).__name__,
            "check the Runtime version and AgentApp configuration",
        ) from exc


def _runtime_request(messages, request) -> tuple[str, dict[str, Any], list[Any]]:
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
    attachments.extend(list(payload.pop("attachments", ()) or ()))
    return message, payload, attachments
