"""Bind the Developer Agent to openJiuwen AgentApp."""

from __future__ import annotations

from collections.abc import AsyncIterator, Mapping, Sequence
from dataclasses import asdict, dataclass, is_dataclass
from typing import Any


@dataclass(frozen=True, slots=True)
class RuntimeBindingError(Exception):
    """Safe diagnostic for missing or incompatible Runtime components."""

    stage: str
    reason: str
    action: str

    def __post_init__(self) -> None:
        Exception.__init__(self, self.reason)


def create_runtime_app(
    developer_agent: Any,
    *,
    agent_app_cls: type | None = None,
) -> Any:
    """Register one configured Developer Agent with openJiuwen Runtime."""

    if not callable(getattr(developer_agent, "invoke", None)):
        raise TypeError("developer_agent must provide an async invoke method")
    if agent_app_cls is None:
        try:
            from openjiuwen_runtime.service import AgentApp  # type: ignore[import-untyped]
        except ImportError as exc:
            raise RuntimeBindingError(
                "runtime_import",
                "openJiuwen Runtime service is unavailable",
                "install the approved Runtime package and retry registration",
            ) from exc
        agent_app_cls = AgentApp
    try:
        app = agent_app_cls(
            app_name="IntentAgentDeveloperService",
            app_description="Generate and optimize deployable IntentAgent artifacts",
            version="0.1.0",
        )
        app.agent = developer_agent

        @app.query
        async def query(
            messages: Sequence[Any] | None,
            request: Any,
            cancel_event: Any = None,
        ) -> AsyncIterator[tuple[dict[str, Any], bool]]:
            del cancel_event
            inputs, conversation_id = _runtime_request(messages, request)
            result = await developer_agent.invoke(
                inputs,
                session=conversation_id,
            )
            yield (
                {
                    "type": "data",
                    "content": _result_data(result),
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


def _runtime_request(
    messages: Sequence[Any] | None,
    request: Any,
) -> tuple[dict[str, Any], str | None]:
    query = ""
    inputs: dict[str, Any] = {}
    for item in reversed(tuple(messages or ())):
        if isinstance(item, Mapping) and item.get("role") == "user":
            query = str(item.get("content", ""))
            data = item.get("data")
            if isinstance(data, Mapping):
                inputs.update(data)
            break
    if hasattr(request, "model_dump"):
        raw = request.model_dump()
    elif isinstance(request, Mapping):
        raw = request
    else:
        raw = {}
    if isinstance(raw, Mapping):
        data = raw.get("data")
        if isinstance(data, Mapping):
            inputs.update(data)
        conversation_id = raw.get("conversation_id")
    else:
        conversation_id = None
    inputs["query"] = query
    return inputs, str(conversation_id) if conversation_id else None


def _result_data(result: Any) -> Any:
    if isinstance(result, Mapping):
        return dict(result)
    if hasattr(result, "model_dump"):
        return result.model_dump()
    if hasattr(result, "to_dict"):
        return result.to_dict()
    if is_dataclass(result) and not isinstance(result, type):
        return asdict(result)
    return {"result": str(result)}
