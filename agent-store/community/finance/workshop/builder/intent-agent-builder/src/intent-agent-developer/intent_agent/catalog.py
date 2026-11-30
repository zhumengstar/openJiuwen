"""Strict standard Intent JSONL loading and request-scope resolution."""

from __future__ import annotations

import json
from collections.abc import Iterable, Iterator, Mapping
from pathlib import Path
from types import MappingProxyType
from typing import Any

from .contracts import IntentRequest, StandardIntent


class CatalogValidationError(ValueError):
    """The complete catalog is rejected when one JSONL record is invalid."""


class RequestScopeError(ValueError):
    """A request references an unknown Intent or resolves to an empty scope."""


class IntentCatalog(Mapping[str, StandardIntent]):
    """Immutable authoritative snapshot of all routable standard Intents."""

    def __init__(self, intents: Mapping[str, StandardIntent]) -> None:
        if not intents:
            raise CatalogValidationError("standard Intent catalog must not be empty")
        self._intents = MappingProxyType(dict(intents))

    @classmethod
    def from_path(cls, path: str | Path) -> IntentCatalog:
        source = Path(path)
        try:
            with source.open("r", encoding="utf-8") as stream:
                return cls.from_lines(stream)
        except UnicodeDecodeError as exc:
            raise CatalogValidationError("catalog must be valid UTF-8") from exc
        except OSError as exc:
            raise CatalogValidationError(f"cannot read catalog: {exc}") from exc

    @classmethod
    def from_lines(cls, lines: Iterable[str]) -> IntentCatalog:
        parsed: dict[str, StandardIntent] = {}
        for line_number, raw_line in enumerate(lines, start=1):
            text = raw_line.strip()
            if not text:
                raise CatalogValidationError(f"line {line_number}: blank lines are not allowed")
            try:
                value: Any = json.loads(text)
            except json.JSONDecodeError as exc:
                raise CatalogValidationError(f"line {line_number}: invalid JSON at column {exc.colno}") from exc
            if not isinstance(value, dict):
                raise CatalogValidationError(f"line {line_number}: record must be an object")
            expected = {"intent_name", "intent_description"}
            if set(value) != expected:
                missing = sorted(expected - set(value))
                unknown = sorted(set(value) - expected)
                details: list[str] = []
                if missing:
                    details.append(f"missing {', '.join(missing)}")
                if unknown:
                    details.append(f"unknown {', '.join(unknown)}")
                raise CatalogValidationError(f"line {line_number}: invalid fields ({'; '.join(details)})")
            try:
                intent = StandardIntent(
                    intent_name=value["intent_name"],
                    intent_description=value["intent_description"],
                )
            except ValueError as exc:
                raise CatalogValidationError(f"line {line_number}: {exc}") from exc
            if intent.intent_name in parsed:
                raise CatalogValidationError(f"line {line_number}: duplicate intent_name {intent.intent_name!r}")
            parsed[intent.intent_name] = intent
        return cls(parsed)

    def __getitem__(self, key: str) -> StandardIntent:
        return self._intents[key]

    def __iter__(self) -> Iterator[str]:
        return iter(self._intents)

    def __len__(self) -> int:
        return len(self._intents)

    @property
    def intents(self) -> tuple[StandardIntent, ...]:
        return tuple(self._intents.values())

    def resolve_scope(self, request: IntentRequest) -> frozenset[str]:
        candidates = request.candidate_intents or tuple(self._intents)
        unknown_candidates = sorted(set(candidates) - self._intents.keys())
        unknown_exclusions = sorted(set(request.excluded_intents) - self._intents.keys())
        if unknown_candidates:
            raise RequestScopeError(f"unknown candidate_intents: {', '.join(unknown_candidates)}")
        if unknown_exclusions:
            raise RequestScopeError(f"unknown excluded_intents: {', '.join(unknown_exclusions)}")
        allowed = frozenset(candidates) - frozenset(request.excluded_intents)
        if not allowed:
            raise RequestScopeError("candidate and exclusion constraints resolve to an empty set")
        return allowed
