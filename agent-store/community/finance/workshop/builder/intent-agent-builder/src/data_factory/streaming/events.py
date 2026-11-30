"""Streaming event types and emitter for Data Factory Agent (L2 §7.1, §7.2).

Six semantic event types:
  - message: text increments for user / upstream Agent
  - progress: current stage, completed count, total
  - clarifying_question: items needing user input
  - status: running / waiting_input / completed / failed / cancelled
  - file: workspace-relative path
  - error: technical error summary (no sensitive info)
"""

from __future__ import annotations

from collections.abc import AsyncIterator
from dataclasses import dataclass, field
from typing import Any


@dataclass
class StreamingEvent:
    """Base event. All event types inherit the ``type`` field."""

    type: str


@dataclass
class MessageEvent(StreamingEvent):
    """Text increment for user or upstream Agent."""

    type: str = "message"
    content: str = ""


@dataclass
class ProgressEvent(StreamingEvent):
    """Stage progress: completed count and total."""

    type: str = "progress"
    stage: str = ""  # synthesis | inspection | dedupe | split
    completed: int = 0
    total: int = 0
    detail: str = ""


@dataclass
class ClarifyingQuestionEvent(StreamingEvent):
    """Items needing user input."""

    type: str = "clarifying_question"
    scenario: str = ""  # missing_required_input | resource_unreachable | continue_or_new | attachment_conflict
    items: list[dict[str, str]] = field(default_factory=list)


@dataclass
class StatusEvent(StreamingEvent):
    """Run status: running / waiting_input / completed / failed / cancelled."""

    type: str = "status"
    status: str = ""  # running | waiting_input | completed | failed | cancelled
    result: str | None = None  # success | completed_with_issues | None
    session_id: str = ""
    metadata: dict[str, Any] = field(default_factory=dict)


@dataclass
class FileEvent(StreamingEvent):
    """Workspace-relative path to a produced file."""

    type: str = "file"
    path: str = ""


@dataclass
class ErrorEvent(StreamingEvent):
    """Technical error summary (no sensitive info, no full prompts, no credentials)."""

    type: str = "error"
    code: str = ""
    message: str = ""
    suggestion: str = ""


class StreamingEventEmitter:
    """Emits six semantic event types to the A2A streaming channel.

    FEAT-010: provides the event channel and type definitions. The
    clarifying_question event trigger timing is owned by FEAT-013.
    """

    def __init__(self) -> None:
        self._listeners: list[Any] = []

    def add_listener(self, listener: Any) -> None:
        """Register a listener that receives event dicts."""
        self._listeners.append(listener)

    async def emit(self, event: StreamingEvent) -> None:
        """Emit an event to all registered listeners."""
        for listener in self._listeners:
            if hasattr(listener, "send"):
                await listener.send(event)
            elif callable(listener):
                await listener(event)

    # ── convenience methods ─────────────────────────────────────────────────

    @staticmethod
    def message(content: str) -> StreamingEvent:
        return MessageEvent(content=content)

    @staticmethod
    def progress(self, stage: str, completed: int, total: int, detail: str = "") -> StreamingEvent:
        return ProgressEvent(stage=stage, completed=completed, total=total, detail=detail)

    @staticmethod
    def clarifying_question(self, scenario: str, items: list[dict[str, str]]) -> StreamingEvent:
        return ClarifyingQuestionEvent(scenario=scenario, items=items)

    @staticmethod
    def status(self, status: str, result: str | None = None, session_id: str = "") -> StreamingEvent:
        return StatusEvent(status=status, result=result, session_id=session_id)

    @staticmethod
    def file(path: str) -> StreamingEvent:
        return FileEvent(path=path)

    @staticmethod
    def error(self, code: str, message: str, suggestion: str = "") -> StreamingEvent:
        return ErrorEvent(code=code, message=message, suggestion=suggestion)


def event_to_dict(event: StreamingEvent) -> dict[str, Any]:
    """Convert a StreamingEvent to a JSON-serializable dict."""
    d = {"type": event.type}
    for field_name, field_value in vars(event).items():
        if field_name == "type":
            continue
        if field_value is not None:
            d[field_name] = field_value
    return d


async def stream_events(
    emitter: StreamingEventEmitter,
    events: AsyncIterator[StreamingEvent],
) -> None:
    """Forward events from an async iterator through the emitter."""
    async for event in events:
        await emitter.emit(event)
