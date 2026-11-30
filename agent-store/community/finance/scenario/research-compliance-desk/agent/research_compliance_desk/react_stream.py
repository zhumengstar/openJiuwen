from __future__ import annotations

from collections.abc import AsyncGenerator

# 本场景独立副本，不依赖其他场景公共包
from typing import Any


async def iter_react_chunks(
    agent,
    *,
    query: str,
    conv_id: str,
    context: dict | None = None,
) -> AsyncGenerator[dict[str, Any], None]:
    from openjiuwen.core.session.agent import create_agent_session

    session = create_agent_session(session_id=conv_id, card=agent.card)
    await session.pre_run(inputs={"query": query, "context": context or {}})
    yield {"type": "conversation_start", "content": ""}
    parts: list[str] = []
    async for raw in agent.stream(inputs={"query": query, "conversation_id": conv_id}, session=session):
        etype = getattr(raw, "type", None) or ""
        content = getattr(raw, "content", None)
        payload = getattr(raw, "payload", None)
        result_type = ""
        if content is None and isinstance(payload, dict):
            content = payload.get("content") or payload.get("answer")
            result_type = str(payload.get("result_type") or "")
        if content is not None and not isinstance(content, str):
            content = str(content)
        answer_like = (
            etype
            in (
                "answer",
                "llm_output",
                "final_answer_chunk",
                "llm_reasoning",
            )
            or result_type == "answer"
        )
        if answer_like and content:
            parts.append(content)
            yield {"type": "final_answer_chunk", "content": content}
        elif etype == "tool_start":
            name = ""
            if isinstance(payload, dict):
                name = str(payload.get("plugin") or payload.get("name") or "")
            yield {"type": "tool_start", "content": name or "tool"}
        elif etype == "tool_end":
            yield {"type": "tool_end", "content": content or ""}
    yield {"type": "final_answer_end", "content": "".join(parts)}
    yield {"type": "conversation_end", "content": ""}
