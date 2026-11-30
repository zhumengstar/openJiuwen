"""Resolve Data Factory runtime settings from config and environment."""

from __future__ import annotations

import os
from typing import Any


def env_str(name: str, default: str = "") -> str:
    """Return stripped environment variable value, or ``default`` if unset/empty."""
    value = os.environ.get(name)
    if value is None or not str(value).strip():
        return default
    return str(value).strip()


def resolve_base_url(cfg_value: Any, env_name: str) -> str:
    """Prefer explicit config ``base_url``, then environment variable.

    No public API host is hardcoded; callers must supply config or env.
    """
    if cfg_value is not None and str(cfg_value).strip():
        return str(cfg_value).strip().rstrip("/")
    return env_str(env_name).rstrip("/")
