"""Trusted control-plane access for deterministic Scheduling evaluation.

Business-user credentials must never unlock the global ``/__test`` APIs.
This client owns the evaluator credential and is the only Builder component
allowed to reset shared test state, freeze time, or read cross-principal trace.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from typing import Any

import httpx


class EvaluationControlError(RuntimeError):
    """The trusted evaluation infrastructure is unavailable or misconfigured."""


@dataclass(frozen=True)
class EvaluationObservation:
    request_logs: tuple[dict[str, Any], ...]
    created_rooms: tuple[dict[str, Any], ...]


class EvaluatorControlClient:
    """Access evaluator-only endpoints with an operator-provided credential."""

    def __init__(
        self,
        schedule_url: str,
        gateway_url: str,
        evaluator_token: str | None,
        *,
        timeout_seconds: float = 10,
    ) -> None:
        self.schedule_url = schedule_url.rstrip("/")
        self.gateway_url = gateway_url.rstrip("/")
        self._token = (evaluator_token or "").strip()
        self._timeout = timeout_seconds

    def reset(self) -> None:
        self._request("POST", f"{self.schedule_url}/__test/reset")

    def set_clock(self, value: datetime | str | None) -> None:
        if isinstance(value, datetime):
            frozen = value.isoformat()
        elif value is None:
            frozen = None
        else:
            frozen = str(value)
        self._request(
            "POST",
            f"{self.schedule_url}/__test/clock",
            json={"frozen": frozen},
        )

    def request_logs(self) -> tuple[dict[str, Any], ...]:
        body = self._request("GET", f"{self.schedule_url}/__test/request_logs")
        return tuple(body.get("data", {}).get("items", ()))

    def rooms(self) -> tuple[dict[str, Any], ...]:
        body = self._request("GET", f"{self.gateway_url}/__test/rooms")
        return tuple(body.get("items", ()))

    def observe(
        self,
        *,
        baseline_request_ids: set[str],
        baseline_room_ids: set[str],
    ) -> EvaluationObservation:
        request_logs = tuple(
            row for row in self.request_logs() if str(row.get("request_id", "")) not in baseline_request_ids
        )
        created_rooms = tuple(room for room in self.rooms() if str(room.get("room_id", "")) not in baseline_room_ids)
        return EvaluationObservation(
            request_logs=request_logs,
            created_rooms=created_rooms,
        )

    def _request(self, method: str, url: str, **kwargs: Any) -> dict[str, Any]:
        if not self._token:
            raise EvaluationControlError("evaluator credential is missing; set SCHEDULING_EVALUATOR_TOKEN")
        try:
            response = httpx.request(
                method,
                url,
                headers={"Authorization": f"Bearer {self._token}"},
                timeout=self._timeout,
                **kwargs,
            )
        except httpx.HTTPError as exc:
            raise EvaluationControlError(f"evaluation control endpoint is unavailable: {method} {url}") from exc
        if response.status_code == 404:
            raise EvaluationControlError(
                f"evaluation control endpoint is disabled: {method} {url}; enable service test mode"
            )
        if response.status_code == 403:
            raise EvaluationControlError(f"evaluator credential was rejected: {method} {url}")
        try:
            response.raise_for_status()
            payload = response.json()
        except (httpx.HTTPError, ValueError) as exc:
            raise EvaluationControlError(f"evaluation control request failed: {method} {url}") from exc
        return payload if isinstance(payload, dict) else {}


def request_log_trace_events(
    rows: tuple[dict[str, Any], ...],
    *,
    start_sequence: int,
) -> tuple[dict[str, Any], ...]:
    """Normalize authoritative schedule-it logs into Builder trace events."""

    output: list[dict[str, Any]] = []
    for offset, row in enumerate(rows):
        result_code = str(row.get("result_code", "UNKNOWN"))
        request_id = str(row.get("request_id", f"request-{offset}"))
        output.append(
            {
                "event_id": f"schedule-request-{offset:04d}",
                "sequence": start_sequence + offset,
                "component": "adapter",
                "operation": str(row.get("operation", "schedule_request")),
                "outcome": "COMPLETED" if result_code == "SUCCESS" else "FAILED",
                "error_code": None if result_code == "SUCCESS" else result_code,
                "correlation_id": request_id,
            }
        )
    return tuple(output)


__all__ = [
    "EvaluationControlError",
    "EvaluationObservation",
    "EvaluatorControlClient",
    "request_log_trace_events",
]
