"""Owner-scoped personal terminology memory; never a source of evidence or ACL."""

from __future__ import annotations

import unicodedata
from dataclasses import dataclass
from typing import Protocol

from task_discovery_builder.source import AccessContext


class MemoryConflict(RuntimeError):
    """The caller's observed version is no longer current."""


class MemoryUnavailable(RuntimeError):
    """The configured persistence boundary could not be read or written."""


def normalize_term(value: str) -> str:
    normalized = unicodedata.normalize("NFKC", value).strip()
    if not normalized or len(normalized) > 32 or any(ord(char) < 32 for char in normalized):
        raise ValueError("personal term must be 1-32 printable characters")
    return normalized


def normalize_scope(value: str) -> str:
    normalized = unicodedata.normalize("NFKC", value).strip()
    if not normalized or len(normalized) > 64 or any(ord(char) < 32 for char in normalized):
        raise ValueError("personal term scope must be 1-64 printable characters")
    return normalized


@dataclass(frozen=True)
class PersonalTermRecord:
    term: str
    scope: str
    person_id: str
    version: int
    confirmed_at: str
    active: bool = True


class PersonalMemoryStore(Protocol):
    """Replaceable atomic store; owner always comes from trusted AccessContext."""

    connection_level: str

    def get(self, context: AccessContext, term: str, scope: str = "general") -> PersonalTermRecord | None:
        ...

    def list_active(self, context: AccessContext) -> tuple[PersonalTermRecord, ...]:
        ...

    def confirm(
        self,
        context: AccessContext,
        *,
        term: str,
        scope: str,
        person_id: str,
        confirmation_key: str,
        expected_version: int | None,
    ) -> PersonalTermRecord:
        ...

    def forget(
        self,
        context: AccessContext,
        *,
        term: str,
        scope: str,
        expected_version: int,
    ) -> PersonalTermRecord:
        ...

    def move_scope(
        self,
        context: AccessContext,
        *,
        term: str,
        from_scope: str,
        to_scope: str,
        person_id: str,
        confirmation_key: str,
        expected_version: int,
    ) -> PersonalTermRecord:
        ...
