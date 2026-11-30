# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Value types exchanged between the Consumer core and its plugins.

Everything here is plain data so both sides can construct and inspect it
without importing each other.  Optional plugin hooks that return these types
are read with ``getattr`` and a default, so a plugin written before a hook
existed keeps working.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Optional

# Events -------------------------------------------------------------------

# Statuses a plugin event may carry.  Terminal Run statuses stay owned by the
# core (``turn.finished``), so ``cancelled`` and ``queued`` are not allowed.
PLUGIN_EVENT_STATUSES = frozenset({"running", "completed", "failed", "awaiting_input"})

# First segments of the core event names; a plugin id may not reuse them.
CORE_EVENT_NAMESPACES = frozenset(
    {
        "business",
        "interaction",
        "iteration",
        "model",
        "reasoning",
        "run",
        "subagent",
        "subagent_group",
        "token",
        "tool",
        "turn",
    }
)

_EVENT_NAME_RE = re.compile(r"^[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)+$")


@dataclass(frozen=True)
class EventTypeSpec:
    """One public event type a plugin emits.

    ``name`` must live in the plugin's own namespace (``<plugin_id>.``).
    ``status`` is the event status the runtime stamps on it and ``component``
    the ``source.component`` (and span prefix) it is published under.
    """

    name: str
    status: str = "running"
    component: str = ""


def validate_event_type_spec(plugin_id: str, spec: EventTypeSpec) -> EventTypeSpec:
    if not isinstance(spec, EventTypeSpec):
        raise ValueError("plugin {} declared an invalid event type".format(plugin_id))
    if not _EVENT_NAME_RE.fullmatch(spec.name):
        raise ValueError("plugin {} event type name is invalid".format(plugin_id))
    if plugin_id in CORE_EVENT_NAMESPACES:
        raise ValueError("plugin id {} collides with a core event namespace".format(plugin_id))
    if not spec.name.startswith(plugin_id + "."):
        raise ValueError("plugin {} event type must start with '{}.'".format(plugin_id, plugin_id))
    if spec.status not in PLUGIN_EVENT_STATUSES:
        raise ValueError("plugin {} event type status is invalid".format(plugin_id))
    component = spec.component or plugin_id
    if not re.fullmatch(r"[a-z][a-z0-9_]*", component):
        raise ValueError("plugin {} event component is invalid".format(plugin_id))
    return EventTypeSpec(name=spec.name, status=spec.status, component=component)


# Prompt fragments ---------------------------------------------------------

# Places in the main and sub-agent system prompts where plugin text is spliced.
PROMPT_SLOTS = (
    "ontology_layout",
    "operation_match",
    "execution_modes",
    "argument_policy",
    "tool_rules",
    "subagent_rules",
)


@dataclass(frozen=True)
class PromptContext:
    """What a plugin may know when it contributes prompt text."""

    caller: str
    workspace_id: Optional[str] = None
    package_id: Optional[str] = None
    package_revision: Optional[str] = None
    include_orchestration: bool = True
    allow_user_interaction: bool = True


@dataclass(frozen=True)
class PromptFragment:
    slot: str
    text: str


# Package admission --------------------------------------------------------

OPERATION_AVAILABLE = "available"
OPERATION_CONTRACT_INVALID = "contract_invalid"
OPERATION_STATUSES = frozenset({OPERATION_AVAILABLE, OPERATION_CONTRACT_INVALID})


@dataclass(frozen=True)
class OperationAdmission:
    """Admission outcome of one plugin-owned operation.

    ``message`` is a generic, package-relative label; it never carries an
    absolute path or a bound runtime value.
    """

    operation_key: str
    execution_mode: str
    status: str = OPERATION_AVAILABLE
    error_code: str = ""
    message: str = ""


@dataclass(frozen=True)
class AdmissionIssue:
    """A contract problem that is not attributable to a single operation."""

    code: str
    message: str
    operation_keys: tuple[str, ...] = ()


@dataclass(frozen=True)
class AdmissionResult:
    extension_id: str
    validator_version: str
    operations: tuple[OperationAdmission, ...] = ()
    package_issues: tuple[AdmissionIssue, ...] = ()

    def unavailable_operations(self) -> dict[str, OperationAdmission]:
        unavailable: dict[str, OperationAdmission] = {}
        for operation in self.operations:
            if operation.status != OPERATION_AVAILABLE:
                unavailable[operation.operation_key] = operation
        return unavailable


class PackageSecurityError(ValueError):
    """Raised by an extension for findings that must reject the revision.

    Contract problems are reported through :class:`AdmissionResult` instead;
    only unsafe content (links, path escape, runtime binding data) raises.
    """

    def __init__(self, message: str, *, code: str = "package_security_violation") -> None:
        super().__init__(message)
        self.code = code


# Readiness ----------------------------------------------------------------


@dataclass(frozen=True)
class OperationReadiness:
    """Whether a plugin can serve an operation in a workspace right now.

    Computed from local state only; never contacts an external service.
    """

    ready: bool
    code: str = ""
    reason: str = ""


__all__ = [
    "CORE_EVENT_NAMESPACES",
    "OPERATION_AVAILABLE",
    "OPERATION_CONTRACT_INVALID",
    "OPERATION_STATUSES",
    "PLUGIN_EVENT_STATUSES",
    "PROMPT_SLOTS",
    "AdmissionIssue",
    "AdmissionResult",
    "EventTypeSpec",
    "OperationAdmission",
    "OperationReadiness",
    "PackageSecurityError",
    "PromptContext",
    "PromptFragment",
    "validate_event_type_spec",
]
