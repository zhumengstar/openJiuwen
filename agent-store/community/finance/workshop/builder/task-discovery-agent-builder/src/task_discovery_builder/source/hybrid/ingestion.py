"""Deterministic source-document normalization and chunk projection."""

from __future__ import annotations

import hashlib
import re
from collections.abc import Sequence

from ..models import stable_id
from .models import IndexedChunk, RawDocument
from .ports import EmbeddingProvider


_BLANK_LINES = re.compile(r"\n\s*\n+")


def normalize_content(value: str) -> str:
    lines = (" ".join(line.split()) for line in value.replace("\r\n", "\n").split("\n"))
    return "\n".join(line for line in lines if line).strip()


def split_text(value: str, *, max_chars: int = 800) -> tuple[str, ...]:
    """Split at paragraph/sentence boundaries with deterministic hard limits."""

    if max_chars < 32:
        raise ValueError("max_chars must be at least 32")
    normalized = normalize_content(value)
    if not normalized:
        return ()
    paragraphs = [item.strip() for item in _BLANK_LINES.split(normalized) if item.strip()]
    if len(paragraphs) == 1:
        paragraphs = [item.strip() for item in re.split(r"(?<=[。！？.!?])", normalized) if item.strip()]
    chunks: list[str] = []
    current = ""
    for paragraph in paragraphs:
        pieces = tuple(
            paragraph[index:index + max_chars]
            for index in range(0, len(paragraph), max_chars)
        )
        for piece in pieces:
            candidate = f"{current}\n{piece}".strip() if current else piece
            if current and len(candidate) > max_chars:
                chunks.append(current)
                current = piece
            else:
                current = candidate
    if current:
        chunks.append(current)
    return tuple(chunks)


def build_chunks(
    documents: Sequence[RawDocument],
    embedding_provider: EmbeddingProvider,
    *,
    max_chars: int = 800,
) -> tuple[IndexedChunk, ...]:
    """Build a complete versioned projection or fail without partial output."""

    pending: list[tuple[RawDocument, int, str, str]] = []
    for document in sorted(
        documents,
        key=lambda item: (item.tenant_id, item.connector_id, item.document_id, item.source_version),
    ):
        document_chunks = split_text(document.content, max_chars=max_chars)
        if not document_chunks:
            raise ValueError(
                f"document produced no chunks: {document.connector_id}/{document.document_id}"
            )
        for ordinal, text in enumerate(document_chunks):
            digest = hashlib.sha256(text.encode("utf-8")).hexdigest()
            pending.append((document, ordinal, text, digest))
    if not pending:
        return ()
    vectors = embedding_provider.embed([text for _, _, text, _ in pending])
    if len(vectors) != len(pending):
        raise ValueError("embedding provider returned a partial batch")
    chunks: list[IndexedChunk] = []
    for (document, ordinal, text, digest), vector in zip(pending, vectors, strict=True):
        if len(vector) != embedding_provider.dimension:
            raise ValueError("embedding dimension mismatch")
        chunks.append(
            IndexedChunk(
                chunk_id=stable_id(
                    "chunk",
                    document.tenant_id,
                    document.connector_id,
                    document.document_id,
                    document.source_version,
                    ordinal,
                    digest,
                ),
                tenant_id=document.tenant_id,
                connector_id=document.connector_id,
                source_kind=document.source_kind,
                document_id=document.document_id,
                source_version=document.source_version,
                chunk_ordinal=ordinal,
                title=document.title,
                text=text,
                content_digest=digest,
                locator=document.locator,
                observed_at=document.observed_at,
                vector=vector,
                allowed_principals=document.allowed_principals,
                allowed_purposes=document.allowed_purposes,
                required_scopes=document.required_scopes,
                metadata=document.metadata,
                withdrawn=document.withdrawn,
            )
        )
    return tuple(chunks)
