# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""A2A 1.0 HTTP+JSON boundary projections.

The canonical runtime remains the source of truth. This module only validates
standard-shaped messages and projects task snapshots into public DTOs.
"""

from __future__ import annotations

import base64
import json
from collections.abc import Mapping
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any

from api.protocols.a2a.models import A2ATaskSnapshot, A2ATaskState


def _normalize_rfc3339_timestamp(value: str | None) -> str | None:
    """Return a canonical UTC RFC3339 timestamp for the standard wire DTO."""
    raw = str(value or "").strip()
    if not raw:
        return None
    try:
        parsed = datetime.fromisoformat(raw.replace("Z", "+00:00"))
    except ValueError:
        return None
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")


@dataclass(frozen=True)
class StandardMessage:
    role: str
    text: str
    message_id: str
    context_id: str | None
    task_id: str | None
    return_immediately: bool = False
    history_length: int | None = None


class UnsupportedOperationError(ValueError):
    """A well-formed operation is not supported by this interface."""


class ContentTypeNotSupportedError(ValueError):
    """A message part uses content outside the advertised input modes."""


class PushNotificationNotSupportedError(ValueError):
    """A push notification configuration was requested but is not supported."""


def parse_message(payload: dict[str, Any]) -> StandardMessage:
    raw_message = payload.get("message")
    if not isinstance(raw_message, dict):
        raise ValueError("message must be an object")

    role = str(raw_message.get("role") or "").strip()
    if role not in {"ROLE_USER", "user"}:
        raise ValueError("message.role must be ROLE_USER")

    parts = raw_message.get("parts")
    if not isinstance(parts, list) or not parts:
        raise ValueError("message.parts must contain at least one text part")

    text_parts: list[str] = []
    for part in parts:
        if not isinstance(part, dict):
            raise ValueError("message parts must be objects")
        content_fields = [key for key in ("text", "raw", "url", "data") if key in part]
        if len(content_fields) != 1:
            raise ValueError("message parts must contain exactly one content field")
        if content_fields[0] != "text":
            raise ContentTypeNotSupportedError("only text message parts are supported")
        if not isinstance(part["text"], str):
            raise ValueError("message part text must be a string")
        media_type = part.get("mediaType")
        if media_type is not None:
            if not isinstance(media_type, str):
                raise ValueError("message part mediaType must be a string")
            if media_type.split(";", 1)[0].strip().lower() not in {"", "text/plain"}:
                raise ContentTypeNotSupportedError("only text/plain input is supported")
        text = part["text"].strip()
        if text:
            text_parts.append(text)
    if not text_parts:
        raise ValueError("message.parts must contain non-empty text")

    message_id = str(raw_message.get("messageId") or "").strip()
    if not message_id:
        raise ValueError("message.messageId is required")

    context_id = _optional_id(raw_message.get("contextId"))
    task_id = _optional_id(raw_message.get("taskId"))
    # §3.4.2 task-identifier semantics are enforced by the route (task
    # existence requires the workspace-scoped service): an unknown
    # client-provided taskId maps to TaskNotFoundError(404), a known one is
    # refused as a follow-up (multi-turn continuation stays excluded).
    # Client-provided taskIds for *creating* tasks remain unsupported.

    # §3.2.2 SendMessageConfiguration: parse instead of silently dropping.
    # Blocking mode (returnImmediately false/unset) is enforced by the route
    # through the service wait loop; historyLength is validated here and the
    # Task projection never carries history, so the constraint is satisfied
    # vacuously (same ruling as ListTasks historyLength).
    return_immediately = False
    history_length: int | None = None
    configuration = payload.get("configuration")
    if configuration is not None:
        if not isinstance(configuration, dict):
            raise ValueError("configuration must be an object")
        raw_return_immediately = configuration.get("returnImmediately")
        if raw_return_immediately is not None:
            if not isinstance(raw_return_immediately, bool):
                raise ValueError("configuration.returnImmediately must be a boolean")
            return_immediately = raw_return_immediately
        raw_history_length = configuration.get("historyLength")
        if raw_history_length is not None:
            if isinstance(raw_history_length, bool) or not isinstance(
                raw_history_length, int
            ):
                raise ValueError("configuration.historyLength must be an integer")
            if raw_history_length < 0:
                raise ValueError("configuration.historyLength must be non-negative")
            history_length = raw_history_length
        raw_accepted_output_modes = configuration.get("acceptedOutputModes")
        if raw_accepted_output_modes is not None:
            if not isinstance(raw_accepted_output_modes, list) or not all(
                isinstance(mode, str) for mode in raw_accepted_output_modes
            ):
                raise ValueError(
                    "configuration.acceptedOutputModes must be a list of strings"
                )
        # §3.3.4: pushNotifications=false means push configuration requests
        # must fail with PushNotificationNotSupportedError, including the
        # in-send taskPushNotificationConfig field.
        if configuration.get("taskPushNotificationConfig") is not None:
            raise PushNotificationNotSupportedError(
                "Push notifications are not supported"
            )
    return StandardMessage(
        role="ROLE_USER",
        text="\n".join(text_parts),
        message_id=message_id,
        context_id=context_id,
        task_id=task_id,
        return_immediately=return_immediately,
        history_length=history_length,
    )


def project_task(
    view: A2ATaskSnapshot,
    *,
    input_message_id: str | None = None,
) -> dict[str, Any]:
    status: dict[str, Any] = {"state": _map_state(view.state)}
    normalized_updated_at = _normalize_rfc3339_timestamp(view.updated_at)
    if normalized_updated_at:
        status["timestamp"] = normalized_updated_at

    status_text = _result_text(view.result) if view.state is A2ATaskState.COMPLETED else None
    if not status_text and view.error:
        status_text = view.error
    if status_text:
        status["message"] = {
            "role": "ROLE_AGENT",
            "parts": [{"text": status_text}],
            "messageId": "status-{}".format(view.id),
            "taskId": view.id,
            "contextId": view.session_id,
        }

    task: dict[str, Any] = {
        "id": view.id,
        "contextId": view.session_id,
        "status": status,
    }
    if input_message_id:
        task["metadata"] = {"inputMessageId": input_message_id}
    return task


_LIST_PAGE_SIZE_DEFAULT = 20
_LIST_PAGE_SIZE_MAX = 100
_LIST_STATUS_VALUES = frozenset(
    {
        "TASK_STATE_SUBMITTED",
        "TASK_STATE_WORKING",
        "TASK_STATE_COMPLETED",
        "TASK_STATE_FAILED",
        "TASK_STATE_CANCELED",
        "TASK_STATE_REJECTED",
        "TASK_STATE_INPUT_REQUIRED",
        "TASK_STATE_AUTH_REQUIRED",
    }
)


@dataclass(frozen=True)
class ListTasksQuery:
    """Validated §3.1.4 ListTasks request parameters (§11 camelCase form)."""

    context_id: str | None
    status: str | None
    page_size: int
    after_key: tuple[str, str] | None
    history_length: int | None
    status_timestamp_after: str | None
    include_artifacts: bool


def _parse_positive_int(raw: str, field: str, *, minimum: int, maximum: int) -> int:
    try:
        value = int(raw)
    except ValueError as exc:
        raise ValueError("{} must be an integer".format(field)) from exc
    if not minimum <= value <= maximum:
        raise ValueError(
            "{} must be between {} and {} inclusive, got {}".format(
                field, minimum, maximum, value
            )
        )
    return value


def _decode_list_cursor(token: str) -> tuple[str, str]:
    """Decode an opaque keyset cursor into its (timestamp, task id) key."""
    try:
        payload = json.loads(base64.urlsafe_b64decode(token.encode("ascii")))
        cursor_timestamp = str(payload["t"])
        cursor_task_id = str(payload["i"])
    # ValueError covers binascii.Error (bad base64) and UnicodeEncodeError
    # (non-ascii token), so only the parent exception is captured (G.ERR.09).
    except (ValueError, KeyError, TypeError):
        raise ValueError("pageToken is not a valid cursor") from None
    return cursor_timestamp, cursor_task_id


def _encode_list_cursor(key: tuple[str, str]) -> str:
    payload = json.dumps({"t": key[0], "i": key[1]}, separators=(",", ":"))
    return base64.urlsafe_b64encode(payload.encode("ascii")).decode("ascii")


def parse_list_tasks_query(params: Mapping[str, str]) -> ListTasksQuery:
    """Validate ListTasks query parameters per §3.1.4 and §11 naming."""

    context_id = str(params.get("contextId") or "").strip() or None

    status = str(params.get("status") or "").strip() or None
    if status is not None and status not in _LIST_STATUS_VALUES:
        raise ValueError(
            "Invalid status value '{}'. Must be one of: {}".format(
                status, ", ".join(sorted(_LIST_STATUS_VALUES))
            )
        )

    raw_page_size = str(params.get("pageSize") or "").strip()
    page_size = (
        _LIST_PAGE_SIZE_DEFAULT
        if not raw_page_size
        else _parse_positive_int(
            raw_page_size, "pageSize", minimum=1, maximum=_LIST_PAGE_SIZE_MAX
        )
    )

    raw_page_token = str(params.get("pageToken") or "").strip()
    after_key = _decode_list_cursor(raw_page_token) if raw_page_token else None

    raw_history_length = str(params.get("historyLength") or "").strip()
    history_length = (
        None
        if not raw_history_length
        else _parse_positive_int(
            raw_history_length, "historyLength", minimum=0, maximum=2**31 - 1
        )
    )

    raw_after = str(params.get("statusTimestampAfter") or "").strip()
    status_timestamp_after = None
    if raw_after:
        status_timestamp_after = _normalize_rfc3339_timestamp(raw_after)
        if not status_timestamp_after:
            raise ValueError("statusTimestampAfter must be an RFC3339 timestamp")

    raw_include_artifacts = str(params.get("includeArtifacts") or "").strip().lower()
    include_artifacts = raw_include_artifacts in {"true", "1"}
    if raw_include_artifacts and raw_include_artifacts not in {"true", "false", "1", "0"}:
        raise ValueError("includeArtifacts must be a boolean")

    return ListTasksQuery(
        context_id=context_id,
        status=status,
        page_size=page_size,
        after_key=after_key,
        history_length=history_length,
        status_timestamp_after=status_timestamp_after,
        include_artifacts=include_artifacts,
    )


def _task_sort_key(task: dict[str, Any]) -> tuple[str, str]:
    timestamp = str((task.get("status") or {}).get("timestamp") or "")
    return timestamp, str(task.get("id") or "")


def build_task_list_response(
    views: list[A2ATaskSnapshot],
    query: ListTasksQuery,
) -> dict[str, Any]:
    """Project, filter, sort, and paginate snapshots into a TaskList DTO.

    Sorting follows §3.1.4: status timestamp descending (most recently updated
    first), with the task id as a deterministic tie-breaker. Pagination is a
    keyset cursor over that ordering, so a client resuming from a token never
    sees duplicated or skipped tasks even when timestamps collide.
    """

    tasks = [project_task(view) for view in views]
    if query.context_id is not None:
        tasks = [t for t in tasks if t.get("contextId") == query.context_id]
    if query.status is not None:
        tasks = [t for t in tasks if t["status"]["state"] == query.status]
    if query.status_timestamp_after is not None:
        after = query.status_timestamp_after
        tasks = [
            t
            for t in tasks
            if str(t["status"].get("timestamp") or "") > after
        ]
    tasks.sort(key=_task_sort_key, reverse=True)
    # totalSize counts every task matching the filters, across all pages,
    # matching the spec's pagination example (10-task page, totalSize 15).
    total_size = len(tasks)
    if query.after_key is not None:
        tasks = [t for t in tasks if _task_sort_key(t) < query.after_key]

    page = tasks[: query.page_size]
    next_page_token = ""
    if len(tasks) > query.page_size:
        next_page_token = _encode_list_cursor(_task_sort_key(page[-1]))
    if query.include_artifacts:
        # This implementation produces no artifacts; the spec allows the
        # actual content to be an empty array when includeArtifacts is true.
        for task in page:
            task["artifacts"] = []
    return {
        "tasks": page,
        "nextPageToken": next_page_token,
        "pageSize": query.page_size,
        "totalSize": total_size,
    }


def standard_agent_card(*, base_url: str) -> dict[str, Any]:
    return {
        "name": "onto-agent",
        "description": "Knowledge analysis agent exposed through A2A 1.0 HTTP+JSON.",
        "version": "1.0.0",
        "supportedInterfaces": [
            {
                "url": "{}/a2a/rest".format(base_url),
                "protocolBinding": "HTTP+JSON",
                "protocolVersion": "1.0",
            }
        ],
        "securitySchemes": {
            "bearerAuth": {
                "httpAuthSecurityScheme": {
                    "scheme": "bearer",
                    "description": "Bearer authentication; task requests also require X-Workspace-Id.",
                }
            }
        },
        "securityRequirements": [
            {"schemes": {"bearerAuth": {"list": []}}}
        ],
        "capabilities": {
            "streaming": False,
            "pushNotifications": False,
        },
        "defaultInputModes": ["text/plain"],
        "defaultOutputModes": ["text/plain"],
        "skills": [
            {
                "id": "knowledge-analysis",
                "name": "Knowledge analysis",
                "description": "Answer questions using the configured knowledge and data capabilities.",
                "tags": ["knowledge", "analysis"],
                "examples": [],
            }
        ],
    }


_A2A_ERROR_DOMAIN = "a2a-protocol.org"
_PROJECT_ERROR_DOMAIN = "knowledge-scaffold.local"

# key -> (http_status, google.rpc status name, ErrorInfo reason, ErrorInfo domain)
# A2A-specific errors carry a §3.3.2 vocabulary reason under the A2A domain;
# project extensions keep their own domain; generic validation/system errors
# carry no A2A reason (validation 400s use a google.rpc.BadRequest detail).
_ERROR_DEFINITIONS: dict[str, tuple[int, str, str | None, str | None]] = {
    "NOT_FOUND": (404, "NOT_FOUND", "TASK_NOT_FOUND", _A2A_ERROR_DOMAIN),
    "TASK_NOT_CANCELABLE": (
        400,
        "FAILED_PRECONDITION",
        "TASK_NOT_CANCELABLE",
        _A2A_ERROR_DOMAIN,
    ),
    "UNSUPPORTED_VERSION": (
        400,
        "FAILED_PRECONDITION",
        "VERSION_NOT_SUPPORTED",
        _A2A_ERROR_DOMAIN,
    ),
    "UNSUPPORTED_OPERATION": (
        400, "FAILED_PRECONDITION", "UNSUPPORTED_OPERATION", _A2A_ERROR_DOMAIN,
    ),
    "PUSH_NOTIFICATION_NOT_SUPPORTED": (
        400, "FAILED_PRECONDITION", "PUSH_NOTIFICATION_NOT_SUPPORTED", _A2A_ERROR_DOMAIN,
    ),
    "CONTENT_TYPE_NOT_SUPPORTED": (
        400, "INVALID_ARGUMENT", "CONTENT_TYPE_NOT_SUPPORTED", _A2A_ERROR_DOMAIN,
    ),
    "CONFLICT": (409, "ALREADY_EXISTS", "CONFLICT", _PROJECT_ERROR_DOMAIN),
    "IDEMPOTENCY_CONFLICT": (
        409,
        "ALREADY_EXISTS",
        "IDEMPOTENCY_CONFLICT",
        _PROJECT_ERROR_DOMAIN,
    ),
    "INVALID_ARGUMENT": (400, "INVALID_ARGUMENT", None, None),
    "INTERNAL": (500, "INTERNAL", None, None),
}


def error_response(code: str, message: str) -> dict[str, Any]:
    """Build an A2A 1.0.1 §11.6 HTTP+JSON error response.

    `error.code` carries the HTTP status code. A2A-specific errors attach a
    google.rpc.ErrorInfo detail whose reason is the §3.3.2 error type in
    UPPER_SNAKE_CASE under the a2a-protocol.org domain. Generic validation
    failures attach a google.rpc.BadRequest detail instead; project-specific
    extensions keep their own ErrorInfo domain. The project code remains in
    metadata so clients can retain CAFF-specific categories without parsing
    human text.
    """
    http_status, status, reason, domain = _ERROR_DEFINITIONS.get(
        code, _ERROR_DEFINITIONS["INTERNAL"]
    )
    error: dict[str, Any] = {
        "code": http_status,
        "status": status,
        "message": message,
    }
    details: list[dict[str, Any]] = []
    if reason is not None:
        details.append(
            {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": reason,
                "domain": domain,
                "metadata": {"a2a_code": code},
            }
        )
    elif http_status == 400:
        details.append(
            {
                "@type": "type.googleapis.com/google.rpc.BadRequest",
                "fieldViolations": [{"description": message}],
            }
        )
    if details:
        error["details"] = details
    return {"error": error}


def _map_state(state: A2ATaskState) -> str:
    return {
        A2ATaskState.PENDING: "TASK_STATE_SUBMITTED",
        A2ATaskState.IN_PROGRESS: "TASK_STATE_WORKING",
        A2ATaskState.INPUT_REQUIRED: "TASK_STATE_INPUT_REQUIRED",
        A2ATaskState.COMPLETED: "TASK_STATE_COMPLETED",
        A2ATaskState.FAILED: "TASK_STATE_FAILED",
        A2ATaskState.CANCELED: "TASK_STATE_CANCELED",
    }.get(state, "TASK_STATE_UNKNOWN")


def _result_text(result: dict[str, Any] | None) -> str | None:
    if not isinstance(result, dict):
        return None
    for key in ("output", "content", "text", "answer"):
        value = result.get(key)
        if isinstance(value, str) and value.strip():
            return value.strip()
    for key in ("final_output", "structured_content"):
        nested = result.get(key)
        if isinstance(nested, dict):
            text = _result_text(nested)
            if text:
                return text
    return None


def _optional_id(value: Any) -> str | None:
    value = str(value or "").strip()
    return value or None
