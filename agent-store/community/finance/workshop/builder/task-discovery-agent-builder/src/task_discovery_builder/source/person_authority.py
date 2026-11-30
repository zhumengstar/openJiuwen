"""Current, authorized person lookup for personal-term interpretation."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Protocol

from .models import AccessContext
from .reference_query_adapters import ReferenceSourceQueryAdapter


class PersonAuthorityUnavailable(RuntimeError):
    """The authoritative person source cannot currently validate a target."""


@dataclass(frozen=True)
class AuthorizedPerson:
    person_id: str
    name: str
    organization: str
    title: str

    @property
    def label(self) -> str:
        details = " · ".join(value for value in (self.organization, self.title) if value)
        return f"{self.name}（{details}）" if details else self.name


class PersonAuthority(Protocol):
    connection_level: str

    def candidates(self, context: AccessContext, mention: str) -> tuple[AuthorizedPerson, ...]:
        ...

    def resolve(self, context: AccessContext, person_id: str) -> AuthorizedPerson | None:
        ...


class ReferencePersonAuthority:
    """Reference directory plus a fresh source ACL check on every operation."""

    connection_level = "reference"

    def __init__(
        self,
        directory: dict[str, dict[str, str]],
        adapter: ReferenceSourceQueryAdapter,
    ) -> None:
        if adapter.capability.source_kind != "people":
            raise ValueError("person authority requires a people source")
        self._directory = directory
        self._adapter = adapter

    def _check_available(self) -> None:
        if not self._adapter.available:
            raise PersonAuthorityUnavailable("person authority unavailable")

    def resolve(self, context: AccessContext, person_id: str) -> AuthorizedPerson | None:
        self._check_available()
        if not self._adapter.capability.visible_to(context):
            return None
        matches = [
            (name, info) for name, info in self._directory.items()
            if info.get("person_id") == person_id
        ]
        if len(matches) != 1:
            return None
        name, info = matches[0]
        if self._adapter.resolve_evidence(f"people-{person_id}", context) is None:
            return None
        return AuthorizedPerson(
            person_id=person_id,
            name=name,
            organization=info.get("org", ""),
            title=info.get("title", ""),
        )

    def candidates(self, context: AccessContext, mention: str) -> tuple[AuthorizedPerson, ...]:
        self._check_available()
        mention = mention.strip()
        if not mention or len(mention) > 32:
            return ()
        surname = mention[1:] if len(mention) == 2 and mention[0] in {"老", "小"} else None
        matching_ids = set()
        for name, info in self._directory.items():
            if not info.get("person_id"):
                continue
            if name == mention or (surname is not None and name.startswith(surname)):
                matching_ids.add(info["person_id"])
        ids = sorted(matching_ids)
        candidates = []
        for person_id in ids:
            candidate = self.resolve(context, person_id)
            if candidate is not None:
                candidates.append(candidate)
        return tuple(candidates)
