"""Embedding providers for similarity (FEAT-004)."""

from __future__ import annotations

import hashlib
import logging
import math
from collections.abc import Iterator
from itertools import islice
from typing import Any, Protocol

import requests

from data_factory.envconfig import env_str, resolve_base_url

logger = logging.getLogger(__name__)

DEFAULT_EMBEDDING_MODEL = "text-embedding-3-small"
DEFAULT_EMBEDDING_TIMEOUT = 60
DEFAULT_EMBEDDING_BATCH_SIZE = 64


def _batches(values: list[str], batch_size: int) -> Iterator[list[str]]:
    iterator = iter(values)
    while True:
        batch = list(islice(iterator, batch_size))
        if not batch:
            return
        yield batch


class Embedder(Protocol):
    def embed(self, texts: list[str]) -> list[list[float]]:
        ...


class MockEmbedding:
    """Deterministic embedder: identical/aliased queries share vectors."""

    def __init__(self, aliases: dict[str, str] | None = None) -> None:
        # map query -> canonical key for shared vector
        self.aliases = aliases or {}

    def embed(self, texts: list[str]) -> list[list[float]]:
        out: list[list[float]] = []
        for t in texts:
            key = self.aliases.get(t, t)
            digest = hashlib.sha256(key.encode("utf-8")).digest()
            # 8-dim pseudo unit vector from hash
            vals = [((digest[i] / 255.0) * 2 - 1) for i in range(8)]
            norm = math.sqrt(sum(v * v for v in vals)) or 1.0
            out.append([v / norm for v in vals])
        return out


class HttpEmbedding:
    """OpenAI-compatible embedding API client."""

    def __init__(self, cfg: dict[str, Any]) -> None:
        self.api_key = str(cfg.get("api_key", "")).strip()
        self.base_url = resolve_base_url(cfg.get("base_url"), "DF_EMBEDDING_BASE_URL")
        self.model = str(cfg.get("model") or env_str("DF_EMBEDDING_MODEL", DEFAULT_EMBEDDING_MODEL))
        self.timeout = int(cfg.get("timeout", DEFAULT_EMBEDDING_TIMEOUT))
        self.batch_size = int(cfg.get("batch_size", DEFAULT_EMBEDDING_BATCH_SIZE))

    def embed(self, texts: list[str]) -> list[list[float]]:
        if not texts:
            return []
        url = f"{self.base_url}/embeddings"
        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
        }
        all_vectors: list[list[float]] = []
        for batch in _batches(texts, self.batch_size):
            payload = {"model": self.model, "input": batch}
            logger.debug("embedding API call: model=%s batch=%d", self.model, len(batch))
            resp = requests.post(url, json=payload, headers=headers, timeout=self.timeout)
            resp.raise_for_status()
            data = resp.json()
            for item in data.get("data") or []:
                all_vectors.append(list(item.get("embedding") or []))
        return all_vectors


def build_embedder(similarity_cfg: dict[str, Any]) -> Embedder:
    emb = similarity_cfg.get("embedding") or similarity_cfg
    api_key = emb.get("api_key")
    raw_provider = emb.get("provider")
    if raw_provider is None or str(raw_provider).strip() == "":
        # L1: with API key use remote embedding; mock only when explicit or no key.
        provider = "mock" if not api_key else "openai"
    else:
        provider = str(raw_provider).lower()
    if provider == "mock" or not api_key:
        aliases = emb.get("aliases") or similarity_cfg.get("aliases") or {}
        return MockEmbedding(aliases={str(k): str(v) for k, v in dict(aliases).items()})
    return HttpEmbedding(emb)
