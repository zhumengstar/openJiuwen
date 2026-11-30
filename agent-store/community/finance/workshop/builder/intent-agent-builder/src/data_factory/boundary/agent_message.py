"""AgentMessage data structure and validation (L2 §4.2).

Defines the AgentMessage shape (natural language + workspace paths + File Parts
+ Data Part) and AgentMessageValidator for forbidden-field detection, Data Part
whitelist, and path format validation.
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from typing import Any

logger = logging.getLogger(__name__)


@dataclass
class FilePart:
    """A2A File Part: filename + raw bytes."""

    filename: str
    content: bytes


@dataclass
class AgentMessage:
    """Agent Message (L2 §4.2).

    - natural_language: natural language requirement description
    - workspace_paths: workspace-relative path references
    - file_parts: A2A File Parts
    - data_part: non-secret configuration items
    """

    natural_language: str = ""
    workspace_paths: list[str] = field(default_factory=list)
    file_parts: list[FilePart] = field(default_factory=list)
    data_part: dict[str, Any] = field(default_factory=dict)


@dataclass
class ValidationResult:
    ok: bool
    code: str | None = None  # FORBIDDEN_FIELD | FORBIDDEN_DATA_PART | INVALID_PATH
    message: str | None = None


# Fields forbidden in A2A structured fields / Data Part keys (L2 §4.2)
FORBIDDEN_FIELDS = frozenset(
    {
        "operation",
        "run_mode",
        "work_id",
        "task_id",
        "api_key",
        "connection_string",
        "password",
        "secret",
        "token",
        "api_base",
        "base_url",
    }
)

# Data Part whitelist: non-secret parameters allowed through (L2 §4.2)
DATA_PART_WHITELIST = frozenset(
    {
        "lineage_operation",
        "diagnosis_operation",
        "target_count",
        "default_target_count",
        "per_intent_targets",
        "intent_targets",
        "max_query_chars",
        "max_query_length",
        "split_ratio",
        "split_enabled",
        "enabled",
        "threshold",
        "same_intent_strategy",
        "style",
        "train_ratio",
        "val_ratio",
        "test_ratio",
        "random_seed",
        "batch_size",
    }
)
LINEAGE_OPERATION_VALUES = frozenset({"inspect_lineage", "reconcile_affected_data"})
DIAGNOSIS_OPERATION_VALUES = frozenset({"diagnose_wrong_routes"})


class AgentMessageValidator:
    """Validates an AgentMessage (L2 §4.2).

    Checks:
      1. Forbidden fields in structured fields / Data Part keys
      2. Data Part whitelist (no credentials, connection strings, absolute paths)
      3. Path format (no boundary-crossing attempts)
    """

    @staticmethod
    def validate(message: AgentMessage) -> ValidationResult:
        data_part = message.data_part or {}

        # 1. Forbidden fields in Data Part keys
        for key in data_part:
            if key.lower() in FORBIDDEN_FIELDS:
                return ValidationResult(
                    ok=False,
                    code="FORBIDDEN_FIELD",
                    message=f"Forbidden field in data_part: {key}",
                )

        # 2. Data Part whitelist + credential-like value detection
        for key, value in data_part.items():
            if key.lower() not in DATA_PART_WHITELIST:
                return ValidationResult(
                    ok=False,
                    code="FORBIDDEN_DATA_PART",
                    message=f"Data Part key not allowed: {key}",
                )
            if isinstance(value, str) and _looks_like_credential(value):
                return ValidationResult(
                    ok=False,
                    code="FORBIDDEN_DATA_PART",
                    message=f"Data Part value for '{key}' appears to be a credential",
                )
            if key.lower() == "lineage_operation" and value not in LINEAGE_OPERATION_VALUES:
                return ValidationResult(
                    ok=False,
                    code="FORBIDDEN_DATA_PART",
                    message="Unsupported lineage_operation",
                )
            if key.lower() == "diagnosis_operation" and value not in DIAGNOSIS_OPERATION_VALUES:
                return ValidationResult(
                    ok=False,
                    code="FORBIDDEN_DATA_PART",
                    message="Unsupported diagnosis_operation",
                )

        if data_part.get("lineage_operation") and data_part.get("diagnosis_operation"):
            return ValidationResult(
                ok=False,
                code="FORBIDDEN_DATA_PART",
                message="lineage_operation and diagnosis_operation are mutually exclusive",
            )

        # 3. Path format validation (boundary crossing attempts)
        for path in message.workspace_paths:
            if not isinstance(path, str) or not path:
                return ValidationResult(
                    ok=False,
                    code="INVALID_PATH",
                    message="Workspace path must be a non-empty string",
                )
            contains_parent_reference = ".." in path
            has_posix_prefix = path.startswith("/")
            contains_windows_separator = "\\" in path
            if any((contains_parent_reference, has_posix_prefix, contains_windows_separator)):
                return ValidationResult(
                    ok=False,
                    code="INVALID_PATH",
                    message=f"Invalid workspace path: {path}",
                )

        return ValidationResult(ok=True)


def _looks_like_credential(value: str) -> bool:
    """Heuristic: detect strings that look like API keys or connection strings."""
    if not value:
        return False
    if value.startswith(("postgresql://", "mysql://", "mongodb://", "redis://")):
        return True
    from transport_policy import has_web_scheme

    if has_web_scheme(value):
        return True
    # Long alphanumeric strings without spaces are typical API key formats
    if len(value) > 30 and not any(c in value for c in " \t\n/."):
        return True
    return False
