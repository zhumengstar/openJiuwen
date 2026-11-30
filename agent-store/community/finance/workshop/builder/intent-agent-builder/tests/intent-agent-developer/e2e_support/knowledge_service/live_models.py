"""Model-backed Knowledge Service for manual end-to-end tests.

The service uses agent-core retrieval abstractions with DashScope
``text-embedding-v4`` and ``qwen3-rerank``. Credentials are read only from
environment variables and are never written to configuration or responses.
"""

from __future__ import annotations

import argparse
import asyncio
import logging
import math
import os
from pathlib import Path
from typing import Any, Literal

from openjiuwen.core.foundation.store.base_embedding import EmbeddingConfig
from openjiuwen.core.foundation.store.base_reranker import RerankerConfig
from openjiuwen.core.retrieval.common.config import KnowledgeBaseConfig
from openjiuwen.core.retrieval.common.retrieval_result import RetrievalResult
from openjiuwen.core.retrieval.embedding.api_embedding import APIEmbedding
from openjiuwen.core.retrieval.reranker.standard_reranker import StandardReranker
from openjiuwen.core.retrieval.retriever.base import Retriever
from openjiuwen.core.retrieval.simple_knowledge_base import SimpleKnowledgeBase

from .server import KnowledgeService, SampleRecord, create_server, load_samples

logger = logging.getLogger(__name__)


def _required_env(name: str) -> str:
    value = os.getenv(name)
    if not value:
        raise RuntimeError(f"required environment variable is missing: {name}")
    return value


def _embedding_endpoint(base_url: str) -> str:
    base = base_url.rstrip("/")
    return base if base.endswith("/embeddings") else f"{base}/embeddings"


def _reranker_base_url(base_url: str) -> str:
    base = base_url.rstrip("/")
    if base.endswith("/compatible-mode/v1"):
        return f"{base[: -len('/compatible-mode/v1')]}/compatible-api/v1"
    return base


def _cosine(left: list[float], right: list[float]) -> float:
    numerator = sum(a * b for a, b in zip(left, right, strict=True))
    denominator = math.sqrt(sum(item * item for item in left)) * math.sqrt(sum(item * item for item in right))
    return numerator / denominator if denominator else 0.0


class AgentCoreEmbeddingRetriever(Retriever):
    """In-memory vector Retriever backed by an agent-core Embedding."""

    def __init__(
        self,
        samples: tuple[SampleRecord, ...],
        embedding: APIEmbedding,
        vectors: list[list[float]],
    ) -> None:
        self._samples = samples
        self._embedding = embedding
        self._vectors = vectors

    async def retrieve(
        self,
        query: str,
        top_k: int = 5,
        score_threshold: float | None = None,
        mode: Literal["vector", "sparse", "hybrid"] = "vector",
        **kwargs: Any,
    ) -> list[RetrievalResult]:
        del mode, kwargs
        query_vector = await self._embedding.embed_query(query)
        results: list[RetrievalResult] = []
        for sample, vector in zip(self._samples, self._vectors, strict=True):
            score = _cosine(query_vector, vector)
            if score_threshold is not None and score < score_threshold:
                continue
            results.append(
                RetrievalResult(
                    text=sample.content,
                    score=score,
                    doc_id=sample.sample_id,
                    chunk_id=sample.sample_id,
                    metadata={
                        "sample_id": sample.sample_id,
                        "intent_name": sample.intent_name,
                    },
                )
            )
        results.sort(key=lambda item: (-item.score, item.doc_id or ""))
        return results[:top_k]

    async def batch_retrieve(
        self,
        queries: list[str],
        top_k: int = 5,
        **kwargs: Any,
    ) -> list[list[RetrievalResult]]:
        return [await self.retrieve(query, top_k=top_k, **kwargs) for query in queries]


class Qwen3Reranker(StandardReranker):
    """agent-core standard reranker with the qwen3 compatible endpoint."""

    end_point = "/reranks"


class ModelBackedKnowledgeService(KnowledgeService):
    """Knowledge Service using real DashScope embedding and reranking models."""

    def __init__(
        self,
        samples: tuple[SampleRecord, ...],
        knowledge_base: SimpleKnowledgeBase,
        reranker: Qwen3Reranker,
    ) -> None:
        super().__init__(samples)
        self._knowledge_base = knowledge_base
        self._model_reranker = reranker

    @classmethod
    async def create(
        cls,
        samples: tuple[SampleRecord, ...],
    ) -> ModelBackedKnowledgeService:
        base_url = _required_env("DASHSCOPE_BASE_URL")
        api_key = _required_env("DASHSCOPE_API_KEY")
        embedding = APIEmbedding(
            EmbeddingConfig(
                model_name="text-embedding-v4",
                base_url=_embedding_endpoint(base_url),
                api_key=api_key,
            ),
            timeout=30,
            max_retries=1,
        )
        vectors = await embedding.embed_documents([sample.content for sample in samples])
        retriever = AgentCoreEmbeddingRetriever(samples, embedding, vectors)
        knowledge_base = SimpleKnowledgeBase(
            KnowledgeBaseConfig(kb_id="intent-agent-live-e2e", index_type="vector"),
            retriever=retriever,
        )
        reranker = Qwen3Reranker(
            RerankerConfig(
                model="qwen3-rerank",
                api_base=_reranker_base_url(base_url),
                api_key=api_key,
                timeout=30,
            ),
            max_retries=1,
        )
        return cls(samples, knowledge_base, reranker)

    async def rerank(self, payload: object) -> dict[str, object]:
        if not isinstance(payload, dict):
            raise TypeError("request body must be an object")
        query = payload.get("query")
        candidates = payload.get("candidates")
        output_limit = payload.get("output_limit")
        if not isinstance(query, str) or not query.strip():
            raise ValueError("query must be a non-empty string")
        if not isinstance(candidates, list):
            raise TypeError("candidates must be a list")
        is_integer = isinstance(output_limit, int)
        is_boolean = isinstance(output_limit, bool)
        is_positive = is_integer and output_limit > 0
        if not all((is_integer, not is_boolean, is_positive)):
            raise ValueError("output_limit must be a positive integer")

        validated: list[tuple[dict[str, Any], str]] = []
        for candidate in candidates:
            validated.append(self._rerank_candidate(candidate))

        scores = await self._model_reranker.rerank(
            query,
            [rerank_text for _, rerank_text in validated],
            instruct=False,
        )
        validated.sort(
            key=lambda item: (
                -scores.get(item[1], 0.0),
                str(item[0]["sample_id"]),
            )
        )
        return {"candidate_ids": [str(candidate["sample_id"]) for candidate, _ in validated[:output_limit]]}


def main() -> None:
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(asctime)s | %(name)s | %(levelname)s | %(message)s"))
    logger.handlers.clear()
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False
    default_samples = Path(__file__).with_name("samples.jsonl")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", default=8765, type=int)
    parser.add_argument("--samples", default=default_samples, type=Path)
    args = parser.parse_args()

    service = asyncio.run(ModelBackedKnowledgeService.create(load_samples(args.samples)))
    server = create_server(
        service,
        host=args.host,
        port=args.port,
        token=os.getenv("KNOWLEDGE_TOKEN"),
    )
    logger.info(
        "Model-backed Knowledge Service listening on http://%s:%s",
        args.host,
        args.port,
    )
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
