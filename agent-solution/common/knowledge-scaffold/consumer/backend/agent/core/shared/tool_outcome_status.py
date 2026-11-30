# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Single failure rule for tool result text, shared by the executor and evidence code.

Leaf module: it must not import ``agent.tools`` so Runtime Fact projection and
event projection can use the same rule as the executor without import cycles.
"""

from __future__ import annotations

import json
from typing import Any, Dict, Mapping, Optional


def content_indicates_failure(content: Optional[str]) -> bool:
    """Return whether a tool result body reports a failed call."""
    if content is None:
        return False
    return parsed_indicates_failure(_try_parse_json(content), content)


def parsed_indicates_failure(parsed: Optional[Mapping[str, Any]], content: str) -> bool:
    """Same rule as :func:`content_indicates_failure` for a body its caller already parsed.

    ``parsed`` is the JSON object decoded from ``content``, or None (or an empty
    mapping) when the body is not a JSON object.
    """
    if parsed:
        if parsed.get("ok") is False or parsed.get("_success") is False or parsed.get("success") is False:
            return True
        if str(parsed.get("status") or "").strip().lower() in {"error", "failed"}:
            return True
        if parsed.get("error") or parsed.get("_error"):
            return True

    text = content.strip().lower()
    return text.startswith("error:") or text.startswith("工具执行失败")


def _try_parse_json(text: str) -> Optional[Dict[str, Any]]:
    if not text:
        return None
    try:
        parsed = json.loads(text)
    except json.JSONDecodeError:
        return None
    return parsed if isinstance(parsed, dict) else None
