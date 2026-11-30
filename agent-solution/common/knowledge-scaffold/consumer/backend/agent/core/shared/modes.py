# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Shared agent mode normalization."""

from __future__ import annotations

from collections.abc import Mapping
from typing import Any

VALID_AGENT_MODES = {"quick", "thinking", "multi_agent"}

# What an absent or unrecognised mode resolves to. Callers that need to tell
# "the client asked for quick" apart from "the client asked for nothing" cannot
# do so after this substitution, so anything that treats the two differently
# must compare against this name rather than hardcoding "quick".
DEFAULT_AGENT_MODE = "quick"


def resolve_agent_mode(user_context: Any) -> str:
    ctx = dict(user_context or {}) if isinstance(user_context, Mapping) else {}
    raw_mode = str(ctx.get("agent_mode") or "").strip().lower()
    if raw_mode in VALID_AGENT_MODES:
        return raw_mode
    return DEFAULT_AGENT_MODE
