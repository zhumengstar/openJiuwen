"""A2A Agent Message receiver for Data Factory Agent (L2 §4.2).

FEAT-009: Replaces the old A2AOperationAdapter (RPC envelope) with
AgentMessageReceiver that validates and forwards Agent Messages to the
DataFactoryAgent business instance.

FEAT-010: Builds typed AgentMessage objects from A2A protocol fields.
"""

from __future__ import annotations

import logging
from collections.abc import Mapping
from typing import Any

from data_factory.agent import DataFactoryAgent
from data_factory.boundary.agent_message import (
    AgentMessage,
    AgentMessageValidator,
    FilePart,
    ValidationResult,
)
from data_factory.context.agent_session import validate_session_token

logger = logging.getLogger(__name__)


class AgentMessageReceiver:
    """Receives and validates Agent Messages, forwards to DataFactoryAgent."""

    def __init__(self, agent: DataFactoryAgent | None = None) -> None:
        self.agent = agent or DataFactoryAgent(require_core=True)
        self._validator = AgentMessageValidator()

    @staticmethod
    def build_agent_message(raw: dict[str, Any]) -> AgentMessage:
        """Extract AgentMessage fields from an A2A invoke request dict (L2 §4.2).

        Maps A2A protocol fields:
          - natural_language from message text
          - file_parts from A2A File Parts (type=file)
          - data_part from A2A Data Parts (type=data)
          - workspace_paths from metadata or message extraction
        """
        natural_language = str(raw.get("natural_language") or raw.get("text") or raw.get("query") or "").strip()

        workspace_paths = raw.get("workspace_paths") or raw.get("paths") or []
        if isinstance(workspace_paths, str):
            workspace_paths = [workspace_paths]

        file_parts = _extract_file_parts(raw)
        data_part = _extract_data_part(raw)

        return AgentMessage(
            natural_language=natural_language,
            workspace_paths=list(workspace_paths),
            file_parts=file_parts,
            data_part=data_part,
        )

    def validate(self, message: AgentMessage) -> ValidationResult:
        """Validate an AgentMessage (delegates to AgentMessageValidator)."""
        return self._validator.validate(message)

    # ── session_cleanup control message ─────────────────────────────────────

    def handle_control_message(self, raw: dict[str, Any]) -> dict[str, Any]:
        """Handle A2A control messages (session_cleanup, etc.).

        Control messages use type=data in A2A message.parts, not business Agent Messages.
        """
        msg_type = str(raw.get("type") or "").strip()
        if msg_type == "session_cleanup":
            session_id = str(raw.get("session_id") or "")
            if not session_id:
                return {
                    "ok": False,
                    "code": "INVALID_CONTROL",
                    "message": "session_id required",
                }
            try:
                session_id = validate_session_token(session_id)
            except ValueError as exc:
                return {
                    "ok": False,
                    "code": "INVALID_SESSION_TOKEN",
                    "message": str(exc),
                }
            result = self.agent.on_session_cleanup(session_id)
            return {
                "ok": True,
                "session_id": result.session_id,
                "cleaned": result.cleaned,
            }
        return {
            "ok": False,
            "code": "UNKNOWN_CONTROL_TYPE",
            "message": f"Unknown: {msg_type}",
        }


def _extract_file_parts(raw: dict[str, Any]) -> list[FilePart]:
    """Extract FilePart list from A2A request (message.parts type=file)."""
    parts = raw.get("file_parts") or raw.get("files") or raw.get("parts") or []
    if isinstance(parts, dict):
        parts = [parts]

    file_parts: list[FilePart] = []
    for part in parts:
        if not isinstance(part, dict):
            continue
        # A2A FilePart: {filename, content} or {name, bytes/content}
        filename = str(part.get("filename") or part.get("name") or part.get("file_name") or "")
        content = part.get("content") or part.get("bytes") or b""
        if isinstance(content, str):
            content = content.encode("utf-8")
        if isinstance(content, bytearray):
            content = bytes(content)
        if filename and isinstance(content, bytes):
            file_parts.append(FilePart(filename=filename, content=content))
    return file_parts


def _extract_data_part(raw: dict[str, Any]) -> dict[str, Any]:
    """Extract Data Part from A2A request (message.parts type=data)."""
    data = raw.get("data_part") or raw.get("data") or {}
    # openJiuwen's JSON-RPC ingress currently exposes nested metadata objects
    # as protobuf ``Struct`` instances.  Struct implements Mapping but is not
    # a dict, so a dict-only check silently discarded valid structured input.
    if isinstance(data, Mapping):
        return dict(data)
    return {}
