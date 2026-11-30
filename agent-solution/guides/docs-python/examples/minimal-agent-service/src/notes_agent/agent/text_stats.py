from __future__ import annotations

from typing import Any

from openjiuwen.core.foundation.tool import LocalFunction, ToolCard

TOOL_ID = "text_stats"


def execute(text: str = "") -> dict[str, Any]:
    """Return deterministic text statistics."""
    return {
        "chars": len(text),
        "words": len(text.split()) if text.strip() else 0,
        "lines": len(text.splitlines()) if text else 0,
    }


def create_tool() -> LocalFunction:
    card = ToolCard(
        id=TOOL_ID,
        name=TOOL_ID,
        description="统计文本的字符数、词数与行数",
        input_params={
            "type": "object",
            "properties": {"text": {"type": "string", "description": "待统计文本"}},
            "required": ["text"],
        },
    )
    return LocalFunction(card=card, func=execute)
