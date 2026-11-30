from __future__ import annotations

import pytest
from pydantic import ValidationError

from task_discovery_builder.source.hybrid import (
    DeterministicEmbeddingProvider,
    build_chunks,
    normalize_content,
    split_text,
)
from task_discovery_builder.source.hybrid.models import RawDocument
from task_discovery_builder.source.models import EvidenceLocator


def _document(version: str = "v1", *, withdrawn: bool = False) -> RawDocument:
    return RawDocument(
        tenant_id="bank-a",
        connector_id="knowledge",
        source_kind="document",
        document_id="doc-001",
        source_version=version,
        title="制度",
        content="第一条  材料共享前脱敏。\r\n\r\n第二条 留存审批证据。",
        locator=EvidenceLocator(
            source_system="document",
            record_id="doc-001",
            location="制度库/doc-001",
            source_version=version,
        ),
        observed_at="2026-09-19T12:00:00Z",
        allowed_principals=("user-001",),
        withdrawn=withdrawn,
    )


def test_normalization_chunking_and_ids_are_repeatable() -> None:
    provider = DeterministicEmbeddingProvider(dimension=12)
    first = build_chunks((_document(),), provider, max_chars=32)
    second = build_chunks((_document(),), provider, max_chars=32)
    assert first == second
    assert normalize_content(" a  b\r\n\r\n c ") == "a b\nc"
    assert all(len(item) <= 32 for item in split_text(_document().content, max_chars=32))
    assert len({item.chunk_id for item in first}) == len(first)


def test_new_version_and_withdrawal_produce_new_projection_identity() -> None:
    provider = DeterministicEmbeddingProvider(dimension=8)
    current = build_chunks((_document("v1"),), provider)
    updated = build_chunks((_document("v2"),), provider)
    withdrawn = build_chunks((_document("v3", withdrawn=True),), provider)
    assert current[0].chunk_id != updated[0].chunk_id
    assert withdrawn[0].withdrawn is True


class PartialEmbeddingProvider(DeterministicEmbeddingProvider):
    def embed(self, texts):  # type: ignore[no-untyped-def]
        del texts
        return ()


def test_partial_embedding_batch_fails_before_publication() -> None:
    with pytest.raises(ValueError, match="partial batch"):
        build_chunks((_document(),), PartialEmbeddingProvider(dimension=8))


def test_empty_document_batch_does_not_call_embedding_provider() -> None:
    class RejectingProvider(DeterministicEmbeddingProvider):
        def embed(self, texts):  # type: ignore[no-untyped-def]
            raise AssertionError(f"unexpected embedding call: {texts}")

    assert build_chunks((), RejectingProvider(dimension=8)) == ()


def test_raw_document_requires_explicit_acl_time_and_locator() -> None:
    payload = _document().model_dump()
    payload.pop("allowed_principals")
    with pytest.raises(ValidationError, match="allowed_principals"):
        RawDocument.model_validate(payload)

    payload = _document().model_dump()
    payload.pop("observed_at")
    with pytest.raises(ValidationError, match="observed_at"):
        RawDocument.model_validate(payload)

    payload = _document().model_dump()
    payload["locator"]["location"] = ""
    with pytest.raises(ValidationError, match="locator"):
        RawDocument.model_validate(payload)


def test_one_empty_document_rejects_entire_batch_before_embedding() -> None:
    class RejectingProvider(DeterministicEmbeddingProvider):
        def embed(self, texts):  # type: ignore[no-untyped-def]
            raise AssertionError(f"unexpected embedding call: {texts}")

    empty = _document().model_copy(
        update={"document_id": "empty", "content": "   "}
    )
    with pytest.raises(ValueError, match="document produced no chunks"):
        build_chunks(
            (_document(), empty),
            RejectingProvider(dimension=8),
        )
