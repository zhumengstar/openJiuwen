# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Placeholder parsing and runtime-context resolution for script catalogs.

Catalogs declare script inputs either as structured parameters or as a legacy
flat argument list.  Both forms use ``<placeholder>`` and ``<runtime.field>``
tokens; this module is the single parser for those tokens so the tool entry and
the direct-execution entry can never drift apart.
"""

from __future__ import annotations

import re
from typing import Any, Mapping, Optional, Set

RUNTIME_PLACEHOLDER_PATTERN = re.compile(r"^<runtime\.([\w\-]+)>$")
OPTIONAL_PLACEHOLDER_PATTERN = re.compile(r"^<\?([^>]+)>$")

# Canonical runtime key to runtime-context field.  Dashed aliases are folded by
# ``canonical_runtime_key`` instead of being duplicated in the table.
RUNTIME_KEY_TO_CONTEXT_FIELD: Mapping[str, str] = {
    "session_id": "session_id",
    "run_id": "run_id",
    "turn_id": "turn_id",
    "user_id": "user_id",
    "workspace_id": "workspace_id",
    "selected_ontology_id": "selected_ontology_id",
    "ontology_id": "selected_ontology_id",
    "selected_ontology_version": "selected_ontology_version",
    "ontology_version": "selected_ontology_version",
    "selected_version": "selected_ontology_version",
}


def canonical_runtime_key(key: str) -> str:
    """Normalize ``session-id``/``session_id`` to one lookup key."""
    return str(key or "").strip().replace("-", "_")


def runtime_context_field(key: str) -> Optional[str]:
    """Resolve a dashed or underscored runtime key to one context field."""
    return RUNTIME_KEY_TO_CONTEXT_FIELD.get(canonical_runtime_key(key))


def runtime_placeholder_key(value: str) -> Optional[str]:
    """Return the raw ``<runtime.xxx>`` key, or ``None`` for other tokens."""
    match = RUNTIME_PLACEHOLDER_PATTERN.match(str(value or "").strip())
    return match.group(1) if match else None


def is_runtime_placeholder(value: str) -> bool:
    """Whether *value* is a ``<runtime.xxx>`` token."""
    return bool(RUNTIME_PLACEHOLDER_PATTERN.match(str(value or "").strip()))


def is_optional_placeholder(value: str) -> bool:
    """Whether *value* is a ``<?xxx>`` optional token."""
    return bool(OPTIONAL_PLACEHOLDER_PATTERN.match(str(value or "").strip()))


def context_lookup(context: Any, field: Optional[str]) -> Any:
    """Read a runtime value from a mapping or from a context object.

    ``RuntimeContext`` is a dataclass with ``get``; the tool path passes a plain
    dict.  Both expose ``get``, but the attribute fallback keeps the core usable
    for lightweight adapters.
    """
    if not field:
        return None
    if context is None:
        return None
    getter = getattr(context, "get", None)
    if callable(getter):
        return getter(field)
    return getattr(context, field, None)


def runtime_placeholder_argument_keys(placeholder: str, *, flag: str = "") -> Set[str]:
    """Return every request-facing alias reserved for one runtime token."""
    raw_key = runtime_placeholder_key(placeholder)
    if raw_key is None:
        return set()
    context_field = runtime_context_field(raw_key) or canonical_runtime_key(raw_key)
    keys: Set[str] = set()
    for candidate in (raw_key, context_field, str(flag or "").strip()):
        if not candidate:
            continue
        keys.update(
            {
                candidate,
                candidate.lstrip("-"),
                candidate.replace("-", "_"),
                candidate.replace("_", "-"),
                "--" + candidate.lstrip("-").replace("_", "-"),
            }
        )
    return keys
