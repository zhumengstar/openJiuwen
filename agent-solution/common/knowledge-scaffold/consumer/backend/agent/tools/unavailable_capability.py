# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Placeholder cards for package operations that cannot be served.

A package may declare operations that need a plugin (for example a solver
workflow).  When no registered provider owns that execution mode the package
still imports and stays usable; each such operation is exposed as a card that
ends the Run with ``capability_not_registered`` so the model never improvises
the result.  Plugins reuse the same card, with their own code and message,
for operations they own but cannot serve (contract invalid, not ready).
"""

from __future__ import annotations

import hashlib
import re
import threading
import unicodedata
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Dict, Mapping, Optional, Set

from agent.tools.base import RESULT_POLICY_AUTHORITATIVE, ToolCaller, ToolContext, ToolOutcome, failure_terminal_outcome

CAPABILITY_NOT_REGISTERED = "capability_not_registered"
_NAME_PREFIX = "unavailable_"
_NAME_LIMIT = 64
_CACHE_LIMIT = 128
_CODE_RE = re.compile(r"^[a-z][a-z0-9_]{2,63}$")
_NAME_RE = re.compile(r"^[A-Za-z0-9_]{1,64}$")
_DEFAULT_DESCRIPTION = (
    "Operation \"{operation}\" cannot be executed in this environment ({reason}). If the user asks "
    "for this operation's result, call this tool so the request ends with a clear error; never "
    "compute, estimate or approximate the result yourself."
)


@dataclass(frozen=True)
class UnavailableCapabilityTool:
    name: str
    operation_key: str
    execution_mode: str
    schema: Dict[str, Any] = field(default_factory=dict)
    allowed_callers: Set[ToolCaller] = field(default_factory=lambda: {"main", "acp"})
    concurrency_safe: bool = False
    max_parallelism: Optional[int] = 1
    category: str = "unavailable_capability"
    result_policy: str = RESULT_POLICY_AUTHORITATIVE
    code: str = CAPABILITY_NOT_REGISTERED
    message: str = ""
    details: Mapping[str, Any] = field(default_factory=dict)

    def execute(
        self,
        *,
        args: Dict[str, Any],
        context: ToolContext,
        tool_call_id: Optional[str] = None,
        event_emitter: Optional[Callable[..., Any]] = None,
    ) -> ToolOutcome:
        del args, context, tool_call_id, event_emitter
        details: Dict[str, Any] = {"operation_key": self.operation_key, "execution_mode": self.execution_mode}
        details.update(dict(self.details))
        return failure_terminal_outcome(
            code=self.code,
            message=self.message or _default_message(self.operation_key, self.execution_mode),
            tool_name=self.name,
            retryable=False,
            details=details,
        )


def _default_message(operation_key: str, execution_mode: str) -> str:
    return "操作“{}”需要的能力（{}）未在当前环境启用，本次请求已停止。".format(operation_key, execution_mode)


def build_unavailable_tool(
    operation_key: str,
    *,
    code: str,
    message: str,
    name: Optional[str] = None,
    execution_mode: str = "",
    reason: str = "",
    description: Optional[str] = None,
    details: Optional[Mapping[str, Any]] = None,
) -> UnavailableCapabilityTool:
    """Build a card that ends the Run with ``code`` (never retryable).

    ``name`` lets a plugin keep its real card name, so a card that turns
    unavailable between schema exposure and execution is still found.
    """

    if not _CODE_RE.fullmatch(str(code or "")):
        raise ValueError("unavailable tool code is invalid")
    card_name = name if name is not None else _card_name(operation_key)
    if not _NAME_RE.fullmatch(str(card_name or "")):
        raise ValueError("unavailable tool name is invalid")
    text = description or _DEFAULT_DESCRIPTION.format(operation=operation_key, reason=reason or code)
    return UnavailableCapabilityTool(
        name=card_name,
        operation_key=operation_key,
        execution_mode=execution_mode,
        schema={
            "type": "function",
            "function": {
                "name": card_name,
                "description": text,
                "parameters": {"type": "object", "properties": {}, "additionalProperties": True},
            },
        },
        code=code,
        message=message,
        details=dict(details or {}),
    )


def build_unavailable_capability_tool(operation_key: str, execution_mode: str) -> UnavailableCapabilityTool:
    return build_unavailable_tool(
        operation_key,
        code=CAPABILITY_NOT_REGISTERED,
        message=_default_message(operation_key, execution_mode),
        execution_mode=execution_mode,
        description=(
            "Operation \"{}\" needs the \"{}\" capability, which is not enabled in this "
            "environment. If the user asks for this operation's result, call this tool so "
            "the request ends with a clear error; never compute or approximate the result "
            "yourself."
        ).format(operation_key, execution_mode),
    )


_CACHE_LOCK = threading.Lock()
_DECLARED_CACHE: dict[tuple[str, str, str], dict[str, str]] = {}


def placeholder_specs_for_package(
    ontology_dir: Path,
    *,
    package_revision: str,
    has_provider: Callable[[str], bool],
) -> tuple[UnavailableCapabilityTool, ...]:
    """Return one placeholder per plugin-owned operation without a provider."""

    from ontology.operation_execution import declared_extension_operations
    from ontology.plugin_admission import build_source_signature_digest

    # Keyed by the file-metadata signature as well, so a same-version
    # overwrite cannot keep serving the previous declarations.
    root = Path(ontology_dir)
    key = (str(root.resolve()), str(package_revision or ""), build_source_signature_digest(root))
    with _CACHE_LOCK:
        declared = _DECLARED_CACHE.get(key)
    if declared is None:
        declared = declared_extension_operations(root)
        with _CACHE_LOCK:
            if len(_DECLARED_CACHE) >= _CACHE_LIMIT:
                _DECLARED_CACHE.pop(next(iter(_DECLARED_CACHE)))
            _DECLARED_CACHE[key] = declared
    placeholders = []
    for operation_key, execution_mode in sorted(declared.items()):
        if not has_provider(execution_mode):
            placeholders.append(build_unavailable_capability_tool(operation_key, execution_mode))
    return tuple(placeholders)


def _card_name(operation_key: str) -> str:
    digest = hashlib.sha256(operation_key.encode("utf-8")).hexdigest()[:8]
    ascii_text = unicodedata.normalize("NFKD", operation_key).encode("ascii", "ignore").decode("ascii")
    slug = re.sub(r"[^A-Za-z0-9]+", "_", ascii_text).strip("_").lower() or "operation"
    budget = _NAME_LIMIT - len(_NAME_PREFIX) - len(digest) - 1
    return "{}{}_{}".format(_NAME_PREFIX, slug[:budget].rstrip("_") or "operation", digest)
