# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Observer facade for individual tool calls.

The agent-loop facade reports iterations and tool batches. The calls inside a
batch are reported by the tool executor, and providers that run their own
internal tools (graph search) report those as well. Both go through this
facade, which owns the tool event types and the span-key convention the fact
projector reads: a call ``tool:{scope}:{iteration}:{name}:{call_id}`` hangs
under its batch ``tools:{scope}:{iteration}[:{batch}]``, which belongs to the
iteration ``iteration:{scope}:{iteration}``.
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
from typing import Any, Optional

from integration.observability.events import RuntimeEvent, RuntimeEventType
from integration.observability.observer import NOOP_OBSERVER

_TOOL_EVENT_TYPES = frozenset(
    {RuntimeEventType.TOOL_STARTED, RuntimeEventType.TOOL_PROGRESS, RuntimeEventType.TOOL_FINISHED}
)


def caller_scope(caller: Optional[str], lineage: Any = None) -> str:
    """Span-key scope of a caller; every subagent gets its own scope."""
    if caller != "subagent":
        return str(caller or "main")
    subagent_id = str((lineage if isinstance(lineage, Mapping) else {}).get("subagent_id") or "").strip()
    return "subagent:{}".format(subagent_id) if subagent_id else "subagent"


@dataclass(frozen=True)
class ToolSpanKeys:
    """Span keys of the tool calls made in one agent iteration (and batch)."""

    scope: str
    iteration: Any
    batch_index: Optional[int] = None

    @classmethod
    def of(
        cls,
        *,
        caller: Optional[str],
        iteration: Any,
        lineage: Any = None,
        batch_index: Optional[int] = None,
    ) -> "ToolSpanKeys":
        return cls(caller_scope(caller, lineage), iteration, batch_index)

    @property
    def iteration_key(self) -> str:
        return "iteration:{}:{}".format(self.scope, self.iteration)

    @property
    def batch_key(self) -> str:
        base_key = "tools:{}:{}".format(self.scope, self.iteration)
        if self.batch_index is None:
            return base_key
        return "{}:{}".format(base_key, int(self.batch_index))

    def tool_key(self, tool_name: Any, tool_call_id: Any) -> str:
        name = str(tool_name or "unknown_tool").strip() or "unknown_tool"
        call_id = str(tool_call_id or "").strip() or "no_id"
        return "tool:{}:{}:{}:{}".format(self.scope, self.iteration, name, call_id)


class ToolRuntimeTrace:
    """Reports the tool spans of one run to its observer.

    Observer exceptions propagate unchanged, as with the other facades: the
    fact recorder swallows its own, and the stream bridge decides for itself.
    """

    def __init__(
        self,
        *,
        observer: Any = None,
        run_id: Optional[str],
        session_id: Optional[str] = None,
        turn_id: Optional[int] = None,
    ) -> None:
        self.observer = observer or NOOP_OBSERVER
        self.run_id = str(run_id or "")
        self.session_id = session_id
        self.turn_id = turn_id

    @property
    def enabled(self) -> bool:
        return bool(self.run_id) and bool(getattr(self.observer, "enabled", True))

    def started(self, *, span_key: str, parent_key: Optional[str], payload: Mapping[str, Any]) -> None:
        self.report(RuntimeEventType.TOOL_STARTED, span_key=span_key, parent_key=parent_key, payload=payload)

    def finished(self, *, span_key: str, parent_key: Optional[str], payload: Mapping[str, Any]) -> None:
        self.report(RuntimeEventType.TOOL_FINISHED, span_key=span_key, parent_key=parent_key, payload=payload)

    def report(
        self,
        event_type: str,
        *,
        span_key: str,
        parent_key: Optional[str],
        payload: Optional[Mapping[str, Any]],
    ) -> None:
        """Report ``tool.started`` / ``tool.progress`` / ``tool.finished``; other types are ignored."""
        if event_type not in _TOOL_EVENT_TYPES or not self.enabled:
            return
        self.observer.emit(
            RuntimeEvent(
                type=event_type,
                run_id=self.run_id,
                session_id=self.session_id,
                turn_id=self.turn_id,
                span_key=span_key,
                parent_key=parent_key,
                payload=dict(payload or {}),
            )
        )
