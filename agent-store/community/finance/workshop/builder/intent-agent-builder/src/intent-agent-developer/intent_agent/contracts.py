"""Stable public contracts shared by the IntentAgent core and Router implementations."""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from enum import StrEnum
from typing import Any


class IntentMode(StrEnum):
    GATE = "GATE"
    LOOP = "LOOP"
    GATE_LOOP = "GATE_LOOP"


class ResponseStatus(StrEnum):
    SUCCESS = "SUCCESS"
    ERROR = "ERROR"


class IntentRoute(StrEnum):
    GATE = "GATE"
    LOOP = "LOOP"
    NO_MATCH = "NO_MATCH"


class IntentReason(StrEnum):
    LOOP_MODE_REQUESTED = "LOOP_MODE_REQUESTED"
    LOW_CONFIDENCE = "LOW_CONFIDENCE"
    LOW_MARGIN = "LOW_MARGIN"
    NO_VALID_CANDIDATE = "NO_VALID_CANDIDATE"
    BELOW_GATE_THRESHOLD = "BELOW_GATE_THRESHOLD"


class IntentErrorCode(StrEnum):
    INVALID_REQUEST = "INVALID_REQUEST"
    INVALID_CONFIG = "INVALID_CONFIG"
    ROUTER_TIMEOUT = "ROUTER_TIMEOUT"
    ROUTER_EXECUTION_FAILED = "ROUTER_EXECUTION_FAILED"
    INVALID_ROUTER_RESPONSE = "INVALID_ROUTER_RESPONSE"


_LOOP_REASONS = {
    IntentReason.LOOP_MODE_REQUESTED,
    IntentReason.LOW_CONFIDENCE,
    IntentReason.LOW_MARGIN,
}
_NO_MATCH_REASONS = {
    IntentReason.NO_VALID_CANDIDATE,
    IntentReason.BELOW_GATE_THRESHOLD,
}


def _non_blank(value: str, field_name: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"{field_name} must be a non-empty string")
    return value


def _string_sequence(value: object, field_name: str) -> tuple[str, ...]:
    if value is None:
        return ()
    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        raise TypeError(f"{field_name} must be a list of strings")
    items: list[str] = []
    for item in value:
        items.append(_non_blank(item, field_name))
    return tuple(items)


@dataclass(frozen=True, slots=True)
class Message:
    role: str
    content: str

    def __post_init__(self) -> None:
        _non_blank(self.role, "role")
        _non_blank(self.content, "content")

    @classmethod
    def from_mapping(cls, value: Mapping[str, Any]) -> Message:
        if set(value) != {"role", "content"}:
            raise ValueError("context message must contain exactly role and content")
        return cls(role=value["role"], content=value["content"])

    def to_dict(self) -> dict[str, str]:
        return {"role": self.role, "content": self.content}


@dataclass(frozen=True, slots=True)
class StandardIntent:
    intent_name: str
    intent_description: str

    def __post_init__(self) -> None:
        _non_blank(self.intent_name, "intent_name")
        _non_blank(self.intent_description, "intent_description")

    @property
    def name(self) -> str:
        return self.intent_name.rsplit(".", 1)[-1]

    def to_result_dict(self) -> dict[str, str]:
        return {
            "name": self.name,
            "description": self.intent_description,
            "intent_name": self.intent_name,
        }


@dataclass(frozen=True, slots=True)
class IntentRequest:
    query: str
    context: tuple[Message, ...] = ()
    candidate_intents: tuple[str, ...] = ()
    excluded_intents: tuple[str, ...] = ()

    def __post_init__(self) -> None:
        _non_blank(self.query, "query")
        if not all(isinstance(message, Message) for message in self.context):
            raise ValueError("context must contain Message values")
        _string_sequence(self.candidate_intents, "candidate_intents")
        _string_sequence(self.excluded_intents, "excluded_intents")

    @classmethod
    def from_mapping(cls, value: Mapping[str, Any]) -> IntentRequest:
        allowed = {"query", "context", "candidate_intents", "excluded_intents"}
        unknown = set(value) - allowed
        if unknown:
            raise ValueError(f"unknown request fields: {', '.join(sorted(unknown))}")
        raw_context = value.get("context") or ()
        if isinstance(raw_context, (str, bytes)) or not isinstance(raw_context, Sequence):
            raise TypeError("context must be a list of messages")
        context_items: list[Message] = []
        for item in raw_context:
            if not isinstance(item, Mapping):
                raise TypeError("context must contain objects")
            context_items.append(Message.from_mapping(item))
        return cls(
            query=value.get("query", ""),
            context=tuple(context_items),
            candidate_intents=_string_sequence(value.get("candidate_intents"), "candidate_intents"),
            excluded_intents=_string_sequence(value.get("excluded_intents"), "excluded_intents"),
        )

    def to_dict(self) -> dict[str, object]:
        return {
            "query": self.query,
            "context": [message.to_dict() for message in self.context],
            "candidate_intents": list(self.candidate_intents),
            "excluded_intents": list(self.excluded_intents),
        }


@dataclass(frozen=True, slots=True)
class IntentResult:
    route: IntentRoute
    intents: tuple[StandardIntent, ...] = ()
    confidence: float | None = None
    reason: IntentReason | None = None

    def __post_init__(self) -> None:
        if not isinstance(self.route, IntentRoute):
            raise TypeError("route must be an IntentRoute")
        if not all(isinstance(intent, StandardIntent) for intent in self.intents):
            raise TypeError("intents must contain StandardIntent values")
        if self.confidence is not None and not 0.0 <= self.confidence <= 1.0:
            raise ValueError("confidence must be between 0 and 1")
        if self.route is IntentRoute.GATE:
            if len(self.intents) != 1 or self.reason is not None:
                raise ValueError("GATE requires exactly one Intent and no reason")
        elif self.route is IntentRoute.LOOP:
            if not self.intents or self.reason not in _LOOP_REASONS:
                raise ValueError("LOOP requires Intents and a compatible reason")
        elif self.intents or self.reason not in _NO_MATCH_REASONS:
            raise ValueError("NO_MATCH requires no Intents and a compatible reason")

    def to_dict(self) -> dict[str, object]:
        return {
            "route": self.route.value,
            "intents": [intent.to_result_dict() for intent in self.intents],
            "confidence": self.confidence,
            "reason": self.reason.value if self.reason else None,
        }


@dataclass(frozen=True, slots=True)
class IntentError:
    code: IntentErrorCode
    message: str
    retryable: bool

    def __post_init__(self) -> None:
        if not isinstance(self.code, IntentErrorCode):
            raise TypeError("code must be an IntentErrorCode")
        _non_blank(self.message, "message")
        if not isinstance(self.retryable, bool):
            raise TypeError("retryable must be boolean")

    def to_dict(self) -> dict[str, object]:
        return {
            "code": self.code.value,
            "message": self.message,
            "retryable": self.retryable,
        }


@dataclass(frozen=True, slots=True)
class IntentAgentResponse:
    status: ResponseStatus
    result: IntentResult | None = None
    error: IntentError | None = None

    def __post_init__(self) -> None:
        if self.status is ResponseStatus.SUCCESS:
            if self.result is None or self.error is not None:
                raise ValueError("SUCCESS requires result and forbids error")
        elif self.status is ResponseStatus.ERROR:
            if self.error is None or self.result is not None:
                raise ValueError("ERROR requires error and forbids result")
        else:
            raise ValueError("status must be SUCCESS or ERROR")

    @classmethod
    def success(cls, result: IntentResult) -> IntentAgentResponse:
        return cls(status=ResponseStatus.SUCCESS, result=result)

    @classmethod
    def failure(
        cls,
        code: IntentErrorCode,
        message: str,
        *,
        retryable: bool,
    ) -> IntentAgentResponse:
        return cls(
            status=ResponseStatus.ERROR,
            error=IntentError(code=code, message=message, retryable=retryable),
        )

    def to_dict(self) -> dict[str, object]:
        return {
            "status": self.status.value,
            "result": self.result.to_dict() if self.result else None,
            "error": self.error.to_dict() if self.error else None,
        }


RouterConfig = Mapping[str, Any]
