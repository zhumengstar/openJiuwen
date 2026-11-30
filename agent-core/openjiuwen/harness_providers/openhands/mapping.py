# coding: utf-8
# Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.

"""Translate OpenHands SDK conversation events into OpenJiuwen protocol v1 events."""

from __future__ import annotations

import time
from dataclasses import dataclass
from typing import Any

from openjiuwen.harness_protocol import (
    ContentBlock,
    ItemEventKind,
    ItemLifecycleEvent,
    JsonObject,
    JsonValue,
    MessageRole,
    OutputChannel,
    OutputEvent,
    OutputKind,
    OutputOperation,
    ProviderEvent,
    TurnError,
    TurnEventKind,
    TurnMessage,
    TurnResult,
    TurnStatus,
    TurnTermination,
    TurnTerminationKind,
    TurnUsage,
    UsageUpdatedEvent,
    freeze_json_object,
)

_PROVIDER = "openhands"
_SCHEMA_VERSION = "1"


@dataclass(frozen=True, slots=True)
class MappedOpenHandsEvent:
    """Normalized protocol payload plus optional item correlation id."""

    payload: Any
    item_id: str | None = None


class OpenHandsTurnAccumulator:
    """Accumulates streamed OpenHands ``Event`` instances across one turn."""

    def __init__(self, *, turn_id: str, root_session_id: str) -> None:
        self.turn_id = turn_id
        self.root_session_id = root_session_id
        self.messages: list[TurnMessage] = []
        self.last_text_output = ""
        self.last_error_message: str | None = None
        self.total_usage: TurnUsage | None = None
        self._tool_names: dict[str, str] = {}
        self._chunk_seq = 0

    def consume(self, event: object) -> list[MappedOpenHandsEvent]:
        """Translate one OpenHands SDK ``Event`` object into protocol payloads."""
        kind_name = type(event).__name__
        if kind_name == "MessageEvent":
            return self._map_message_event(event)
        if kind_name == "ActionEvent":
            return self._map_action_event(event)
        if kind_name == "ObservationEvent":
            return self._map_observation_event(event)
        if kind_name == "AgentErrorEvent":
            return self._map_error_event(event)
        if kind_name == "LLMCompletionLogEvent":
            return self._map_usage_event(event)
        event_type = "pause" if kind_name == "PauseEvent" else kind_name
        return [
            MappedOpenHandsEvent(
                payload=ProviderEvent(
                    provider=_PROVIDER,
                    event_type=event_type,
                    schema_version=_SCHEMA_VERSION,
                    payload=freeze_json_object({"event_id": str(getattr(event, "id", ""))}),
                )
            )
        ]

    def _map_message_event(self, event: object) -> list[MappedOpenHandsEvent]:
        llm_message = getattr(event, "llm_message", None)
        role_raw = str(getattr(llm_message, "role", getattr(event, "source", "assistant")) or "assistant").lower()
        if role_raw == "user":
            return []
        text = _extract_message_text(llm_message)
        reasoning = _extract_reasoning_text(llm_message)
        mapped: list[MappedOpenHandsEvent] = []
        event_id = str(getattr(event, "id", f"oh-msg-{self._chunk_seq}"))
        if reasoning:
            self._chunk_seq += 1
            mapped.append(
                MappedOpenHandsEvent(
                    payload=OutputEvent(
                        output_id=f"{event_id}:reasoning",
                        channel=OutputChannel.REASONING,
                        operation=OutputOperation.SNAPSHOT,
                        kind=OutputKind.TEXT,
                        content=reasoning,
                    ),
                    item_id=event_id,
                )
            )
        if text:
            self._chunk_seq += 1
            self.last_text_output = text
            mapped.append(
                MappedOpenHandsEvent(
                    payload=OutputEvent(
                        output_id=f"{event_id}:answer",
                        channel=OutputChannel.ANSWER,
                        operation=OutputOperation.SNAPSHOT,
                        kind=OutputKind.TEXT,
                        content=text,
                    ),
                    item_id=event_id,
                )
            )
            self.messages.append(
                TurnMessage(
                    message_id=event_id,
                    role=MessageRole.ASSISTANT,
                    content=(ContentBlock(block_id=f"{event_id}:text", kind="text", content=text),),
                )
            )
        return mapped

    def _map_action_event(self, event: object) -> list[MappedOpenHandsEvent]:
        call_id = str(getattr(event, "tool_call_id", "") or getattr(event, "id", "tool-call"))
        tool_name = str(getattr(event, "tool_name", "") or "unknown")
        self._tool_names[call_id] = tool_name
        action = getattr(event, "action", None)
        return [
            MappedOpenHandsEvent(
                payload=ItemLifecycleEvent(
                    kind=ItemEventKind.STARTED,
                    item_type="tool_call",
                    data=freeze_json_object(
                        {
                            "tool_name": tool_name,
                            "action_kind": type(action).__name__ if action is not None else "action",
                        }
                    ),
                ),
                item_id=call_id,
            )
        ]

    def _map_observation_event(self, event: object) -> list[MappedOpenHandsEvent]:
        call_id = str(
            getattr(event, "tool_call_id", "") or getattr(event, "action_id", "") or getattr(event, "id", "tool-obs")
        )
        tool_name = str(getattr(event, "tool_name", "") or self._tool_names.get(call_id, "unknown"))
        return [
            MappedOpenHandsEvent(
                payload=ItemLifecycleEvent(
                    kind=ItemEventKind.COMPLETED,
                    item_type="tool_call",
                    data=freeze_json_object({"tool_name": tool_name}),
                ),
                item_id=call_id,
            )
        ]

    def _map_error_event(self, event: object) -> list[MappedOpenHandsEvent]:
        call_id = str(getattr(event, "tool_call_id", "") or getattr(event, "id", "error"))
        err_text = str(getattr(event, "error", "") or "OpenHands agent error")
        self.last_error_message = err_text
        return [
            MappedOpenHandsEvent(
                payload=ProviderEvent(
                    provider=_PROVIDER,
                    event_type="agent_error",
                    schema_version=_SCHEMA_VERSION,
                    payload=freeze_json_object(
                        {
                            "tool_name": str(getattr(event, "tool_name", "") or ""),
                            "error": err_text,
                        }
                    ),
                ),
                item_id=call_id,
            )
        ]

    def _map_usage_event(self, event: object) -> list[MappedOpenHandsEvent]:
        usage_obj = getattr(event, "usage", None)
        if usage_obj is None:
            usage_obj = event
        in_tok = _first_non_neg_int(usage_obj, "prompt_tokens", "input_tokens")
        out_tok = _first_non_neg_int(usage_obj, "completion_tokens", "output_tokens")
        cached_tok = _first_non_neg_int(usage_obj, "cached_tokens", "cache_read_tokens")
        total_tok = _first_non_neg_int(usage_obj, "total_tokens")
        if total_tok is None and (in_tok is not None or out_tok is not None):
            total_tok = (in_tok or 0) + (out_tok or 0)
        if in_tok is None and out_tok is None and total_tok is None:
            return []
        prev = self.total_usage
        self.total_usage = TurnUsage(
            input_tokens=_add_opt_int(prev.input_tokens if prev else None, in_tok),
            output_tokens=_add_opt_int(prev.output_tokens if prev else None, out_tok),
            cached_input_tokens=_add_opt_int(prev.cached_input_tokens if prev else None, cached_tok),
            total_tokens=_add_opt_int(prev.total_tokens if prev else None, total_tok),
        )
        return [MappedOpenHandsEvent(payload=UsageUpdatedEvent(usage=self.total_usage))]

    def build_terminal_result(
        self,
        execution_status: str | None,
        *,
        started_at: float,
        started_monotonic: float,
        provider_data: JsonObject | None = None,
    ) -> tuple[TurnEventKind, TurnResult]:
        completed_at = time.time()
        duration_ms = max(0, int((time.monotonic() - started_monotonic) * 1000))
        norm = str(execution_status or "finished").lower()
        if "." in norm:
            norm = norm.rsplit(".", 1)[-1]

        extra_data: dict[str, JsonValue] = {"execution_status": norm}
        if provider_data:
            extra_data.update(provider_data)

        if norm in {"finished", "idle", "completed"}:
            return TurnEventKind.FINISHED, TurnResult(
                status=TurnStatus.COMPLETED,
                messages=tuple(self.messages),
                final_output=self.last_text_output,
                stop_reason=norm,
                usage=self.total_usage,
                started_at=started_at,
                completed_at=completed_at,
                duration_ms=duration_ms,
                provider_data=freeze_json_object(extra_data),
            )
        if norm in {"paused", "stuck"}:
            return TurnEventKind.ABORTED, TurnResult(
                status=TurnStatus.INTERRUPTED,
                messages=tuple(self.messages),
                final_output=self.last_text_output,
                stop_reason=norm,
                termination=TurnTermination(
                    kind=TurnTerminationKind.USER_ABORT if norm == "paused" else TurnTerminationKind.PROVIDER,
                    message=f"OpenHands conversation entered '{norm}' state",
                ),
                usage=self.total_usage,
                started_at=started_at,
                completed_at=completed_at,
                duration_ms=duration_ms,
                provider_data=freeze_json_object(extra_data),
            )
        return TurnEventKind.FAILED, TurnResult(
            status=TurnStatus.FAILED,
            messages=tuple(self.messages),
            final_output=self.last_text_output,
            stop_reason=norm,
            error=TurnError(
                message=self.last_error_message or f"OpenHands conversation terminated with status '{norm}'",
                code=f"OPENHANDS_{norm.upper()}",
                category="provider",
            ),
            usage=self.total_usage,
            started_at=started_at,
            completed_at=completed_at,
            duration_ms=duration_ms,
            provider_data=freeze_json_object(extra_data),
        )

    def build_failed_result(
        self,
        exc: BaseException,
        *,
        started_at: float,
        started_monotonic: float,
    ) -> TurnResult:
        completed_at = time.time()
        return TurnResult(
            status=TurnStatus.FAILED,
            messages=tuple(self.messages),
            final_output=self.last_text_output,
            error=TurnError(
                message="OpenHands SDK turn failed",
                code=type(exc).__name__,
                category="provider_sdk",
            ),
            usage=self.total_usage,
            started_at=started_at,
            completed_at=completed_at,
            duration_ms=max(0, int((time.monotonic() - started_monotonic) * 1000)),
            provider_data={"exception_type": type(exc).__name__},
        )

    def build_stopped_result(
        self,
        *,
        started_at: float,
        started_monotonic: float,
    ) -> TurnResult:
        completed_at = time.time()
        return TurnResult(
            status=TurnStatus.INTERRUPTED,
            messages=tuple(self.messages),
            final_output=self.last_text_output,
            termination=TurnTermination(
                kind=TurnTerminationKind.HARNESS_STOP,
                message="OpenHands harness stopped before the turn completed",
            ),
            usage=self.total_usage,
            started_at=started_at,
            completed_at=completed_at,
            duration_ms=max(0, int((time.monotonic() - started_monotonic) * 1000)),
            provider_data=freeze_json_object({"stopped": True}),
        )


def _first_non_neg_int(obj: object, *names: str) -> int | None:
    for name in names:
        val = getattr(obj, name, None)
        if isinstance(val, int) and not isinstance(val, bool) and val >= 0:
            return val
    return None


def _add_opt_int(base: int | None, delta: int | None) -> int | None:
    if base is None:
        return delta
    if delta is None:
        return base
    return base + delta


def _extract_message_text(llm_message: object) -> str:
    if llm_message is None:
        return ""
    content = getattr(llm_message, "content", None)
    if isinstance(content, str):
        return content
    if isinstance(content, (list, tuple)):
        parts = []
        for block in content:
            if type(block).__name__ == "ThinkingBlock":
                continue
            text = getattr(block, "text", None)
            if isinstance(text, str) and text:
                parts.append(text)
        return "".join(parts)
    return ""


def _extract_reasoning_text(llm_message: object) -> str:
    if llm_message is None:
        return ""
    content = getattr(llm_message, "content", None)
    if not isinstance(content, (list, tuple)):
        return ""
    parts = [
        str(getattr(block, "thinking", ""))
        for block in content
        if type(block).__name__ == "ThinkingBlock" and getattr(block, "thinking", None)
    ]
    return "".join(parts)


__all__ = ["MappedOpenHandsEvent", "OpenHandsTurnAccumulator"]
