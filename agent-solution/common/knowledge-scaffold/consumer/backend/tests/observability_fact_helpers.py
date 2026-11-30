# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic v3 run facts for observability read-path tests."""

from __future__ import annotations

from pathlib import Path
from typing import Any, Iterable, Optional

from integration.observability.facts.schema import FailureCategory, sanitize_record
from integration.observability.facts.store import RUNS_LAYOUT
from integration.observability.local_storage import IndexedPartitionStore

DAY_MS = 24 * 3_600_000
# 2025-10-10 00:00:00 UTC
DAY0 = 1760054400000


def summary(
    run_id: str,
    *,
    workspace_id: str = "ws-alpha",
    start_ms: int = DAY0 + 3_600_000,
    duration_ms: int = 1000,
    status: str = "success",
    user_id: Optional[str] = "user-a",
    model: Optional[str] = "gpt-4o",
    session_id: str = "session-a",
    turn_id: int = 1,
    tokens: tuple[int, int, int] = (100, 20, 10),
    tools: Optional[dict[str, tuple[int, int, int]]] = None,
    breakdown: Optional[dict[str, int]] = None,
    complete: bool = True,
    entry: str = "chat",
) -> dict[str, Any]:
    """A whitelist-valid run summary; ``tools`` maps name -> (calls, failures, sum_ms)."""
    by_name = {
        name: {"calls": calls, "failures": failures, "sum_ms": sum_ms}
        for name, (calls, failures, sum_ms) in (tools or {}).items()
    }
    record = {
        "schema_version": 3,
        "record": "run",
        "run_id": run_id,
        "session_id": session_id,
        "turn_id": turn_id,
        "workspace_id": workspace_id,
        "user_id": user_id,
        "trace_id": "4bf92f3577b34da6a3ce929d0e0e4736",
        "start_ms": start_ms,
        "end_ms": start_ms + duration_ms,
        "duration_ms": duration_ms,
        "status": status,
        "model": model,
        "model_provider": "openai",
        "agent_mode": "thinking",
        "entry": entry,
        "iterations": 1,
        "llm": {
            "calls": 1,
            "failures": 0,
            "tokens_input": tokens[0],
            "tokens_output": tokens[1],
            "tokens_cache_hit": tokens[2],
        },
        "tools": {
            "calls": sum(item["calls"] for item in by_name.values()),
            "failures": sum(item["failures"] for item in by_name.values()),
            "by_name": by_name,
        },
        "breakdown": breakdown or {"llm_ms": duration_ms, "tool_ms": 0, "context_ms": 0, "other_ms": 0},
        "event_count": 3,
        "complete": complete,
    }
    if status == "error":
        record["failure_category"] = FailureCategory.INTERNAL
    elif status == "cancelled":
        record["failure_category"] = FailureCategory.USER_CANCEL
    result = sanitize_record(record)
    if result.error is not None:
        raise ValueError(result.error)
    return result.record


def write_summaries(log_dir: Path, summaries: Iterable[dict[str, Any]]) -> None:
    log_dir.mkdir(parents=True, exist_ok=True)
    IndexedPartitionStore(log_dir, layout=RUNS_LAYOUT).append_many(list(summaries))
