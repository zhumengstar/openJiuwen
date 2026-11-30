"""Safe mapping access helpers shared by Builder boundaries."""

from __future__ import annotations

from collections.abc import Mapping
from typing import TypeVar

KeyT = TypeVar("KeyT")
ValueT = TypeVar("ValueT")


def required_value(
    mapping: Mapping[KeyT, ValueT],
    key: KeyT,
    *,
    context: str,
) -> ValueT:
    """Return a required value while converting a missing key to ValueError."""
    try:
        return mapping[key]
    except KeyError as exc:
        raise ValueError(f"missing required {context}: {key}") from exc
