"""Reference sampling adapters and deterministic sanitization gate."""

from __future__ import annotations

import re

from .models import (
    DatasetFactoryError,
    GroundedBuildRequest,
    ProvenanceKind,
    QuestionSeed,
    SourceRecord,
    TestIdentity,
)

_PROHIBITED = (
    ("mobile-cn", re.compile(r"\b1[3-9]\d{9}\b")),
    ("id-card-cn", re.compile(r"\b\d{17}[\dXx]\b")),
    ("email-address", re.compile(r"\b[\w.+-]+@[\w-]+\.[\w.-]+\b")),
    ("credential-marker", re.compile(r"(?i)\b(api[_ -]?key|password|secret|token)\s*[:=]")),
    (
        "network-endpoint",
        re.compile(
            r"(?i)\b(?:https?|wss?|jdbc|postgres(?:ql)?|mysql|redis|mongodb(?:\+srv)?):\/\/"
        ),
    ),
)


def enforce_public_safe_text(value: str) -> str:
    """Reject persisted free text containing public-safe contract violations."""

    if any(pattern.search(value) for _, pattern in _PROHIBITED):
        raise DatasetFactoryError(
            "sanitization-failed",
            "persisted text did not pass the public-safe sanitization gate",
        )
    return value


def enforce_public_safe_projection(value: object) -> None:
    """Reject prohibited text anywhere in a JSON-compatible persisted value."""

    if isinstance(value, str):
        enforce_public_safe_text(value)
        return
    if isinstance(value, dict):
        for key, item in value.items():
            enforce_public_safe_projection(key)
            enforce_public_safe_projection(item)
        return
    if isinstance(value, (list, tuple)):
        for item in value:
            enforce_public_safe_projection(item)


def enforce_public_safe(record: SourceRecord) -> SourceRecord:
    enforce_public_safe_projection(record.model_dump(mode="json"))
    if record.provenance not in {
        ProvenanceKind.SANITIZED_SEED,
        ProvenanceKind.REFERENCE_FIXTURE,
    }:
        raise DatasetFactoryError(
            "sanitization-failed",
            "sampled source material must declare sanitized or reference provenance",
        )
    return record


class UnavailableSamplingPort:
    @staticmethod
    def sample_corpus(request: GroundedBuildRequest) -> tuple[SourceRecord, ...]:
        del request
        raise DatasetFactoryError(
            "source-sampling-unavailable", "authorized corpus sampling is not connected"
        )

    @staticmethod
    def sample(
        *,
        tenant_id: str,
        question: QuestionSeed,
        identity: TestIdentity,
        source_refs: tuple[str, ...],
    ) -> tuple[SourceRecord, ...]:
        del tenant_id, question, identity, source_refs
        raise DatasetFactoryError(
            "source-sampling-unavailable",
            "authorized source sampling is not connected",
        )


class ReferenceSamplingPort:
    """Public-safe fixture sampler keyed by question reference."""

    def __init__(self, records_by_question: dict[str, tuple[SourceRecord, ...]]) -> None:
        self._records = dict(records_by_question)

    def sample(
        self,
        *,
        tenant_id: str,
        question: QuestionSeed,
        identity: TestIdentity,
        source_refs: tuple[str, ...],
    ) -> tuple[SourceRecord, ...]:
        del tenant_id, identity
        allowed = set(source_refs)
        return tuple(
            enforce_public_safe(item)
            for item in self._records.get(question.question_ref, ())
            if item.source_id in allowed
        )


class ReferenceCorpusSamplingPort:
    """Reference-only corpus sampler, independent of generated questions."""

    def __init__(self, records: tuple[SourceRecord, ...]) -> None:
        self.records = records

    def sample_corpus(self, request: GroundedBuildRequest) -> tuple[SourceRecord, ...]:
        if request.material_mode != "authorized-sample":
            raise DatasetFactoryError("invalid-build-request", "sampling mode is required")
        selected = tuple(
            enforce_public_safe(item)
            for item in self.records
            if item.source_id in request.source_refs
        )
        if not selected:
            raise DatasetFactoryError(
                "source-sampling-unavailable", "authorized sampling returned no records"
            )
        return selected
