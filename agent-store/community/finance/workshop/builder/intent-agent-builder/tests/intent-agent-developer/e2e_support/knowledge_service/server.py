"""Local HTTP Knowledge Service backed by the installed agent-core SDK.

This module deliberately lives under ``tests``. It implements the JSON contract
consumed by ``JsonHttpKnowledgeServiceClient`` without becoming production
application code.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
import re
from dataclasses import dataclass
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Literal

from openjiuwen.core.retrieval.common.config import KnowledgeBaseConfig, RetrievalConfig
from openjiuwen.core.retrieval.common.retrieval_result import RetrievalResult
from openjiuwen.core.retrieval.retriever.base import Retriever
from openjiuwen.core.retrieval.simple_knowledge_base import SimpleKnowledgeBase

logger = logging.getLogger(__name__)

_ROUTE_MODES: dict[str, Literal["vector", "sparse", "hybrid"]] = {
    "semantic": "vector",
    "keyword": "sparse",
    "hybrid": "hybrid",
}
_MAX_BODY_BYTES = 1_000_000


@dataclass(frozen=True, slots=True)
class SampleRecord:
    """One intent sample indexed by the test knowledge base."""

    sample_id: str
    intent_name: str
    content: str


def _terms(text: str) -> frozenset[str]:
    normalized = re.sub(r"\s+", "", text.casefold())
    characters = set(normalized)
    bigrams = {first + second for first, second in zip(normalized, normalized[1:])}
    words = set(re.findall(r"[a-z0-9_.]+", normalized))
    return frozenset(characters | bigrams | words)


def _score(query: str, content: str) -> float:
    query_terms = _terms(query)
    content_terms = _terms(content)
    if not query_terms or not content_terms:
        return 0.0
    overlap = len(query_terms & content_terms)
    dice = 2 * overlap / (len(query_terms) + len(content_terms))
    containment = overlap / len(query_terms)
    return round(min(1.0, 0.6 * containment + 0.4 * dice), 6)


class IntentSampleRetriever(Retriever):
    """Small in-memory Retriever that still uses agent-core retrieval contracts."""

    def __init__(self, samples: tuple[SampleRecord, ...]) -> None:
        self._samples = samples

    async def retrieve(
        self,
        query: str,
        top_k: int = 5,
        score_threshold: float | None = None,
        mode: Literal["vector", "sparse", "hybrid"] = "hybrid",
        **kwargs: Any,
    ) -> list[RetrievalResult]:
        del mode, kwargs
        threshold = score_threshold if score_threshold is not None else 0.0
        ranked: list[RetrievalResult] = []
        for sample in self._samples:
            score = _score(query, sample.content)
            if score <= threshold:
                continue
            ranked.append(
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
        ranked.sort(key=lambda item: (-item.score, item.doc_id or ""))
        return ranked[:top_k]

    async def batch_retrieve(
        self,
        queries: list[str],
        top_k: int = 5,
        **kwargs: Any,
    ) -> list[list[RetrievalResult]]:
        return [await self.retrieve(query, top_k=top_k, **kwargs) for query in queries]


def load_samples(path: str | Path) -> tuple[SampleRecord, ...]:
    """Load strict JSONL samples and reject duplicate IDs."""

    source = Path(path)
    samples: list[SampleRecord] = []
    seen: set[str] = set()
    with source.open(encoding="utf-8") as stream:
        for line_number, raw_line in enumerate(stream, start=1):
            if not raw_line.strip():
                raise ValueError(f"line {line_number}: blank lines are not allowed")
            value = json.loads(raw_line)
            expected = {"sample_id", "intent_name", "content"}
            if not isinstance(value, dict) or set(value) != expected:
                raise ValueError(f"line {line_number}: expected fields {sorted(expected)}")
            if not all(isinstance(value[name], str) and value[name].strip() for name in expected):
                raise ValueError(f"line {line_number}: every field must be a non-empty string")
            if value["sample_id"] in seen:
                raise ValueError(f"line {line_number}: duplicate sample_id")
            seen.add(value["sample_id"])
            samples.append(SampleRecord(**value))
    if not samples:
        raise ValueError("sample file must not be empty")
    return tuple(samples)


class KnowledgeService:
    """Translate the Intent Router HTTP contract to an agent-core knowledge base."""

    def __init__(self, samples: tuple[SampleRecord, ...]) -> None:
        self._samples = {sample.sample_id: sample for sample in samples}
        self._knowledge_base = SimpleKnowledgeBase(
            config=KnowledgeBaseConfig(kb_id="intent-agent-e2e", index_type="bm25"),
            retriever=IntentSampleRetriever(samples),
        )

    async def retrieve(self, payload: object) -> dict[str, object]:
        value = _object(payload)
        query = _text(value, "query")
        routes = value.get("routes")
        max_candidates = _positive_int(value, "max_candidates")
        if not isinstance(routes, list) or not routes:
            raise ValueError("routes must be a non-empty list")

        best: dict[str, dict[str, object]] = {}
        for raw_route in routes:
            route = _object(raw_route)
            name = _text(route, "name")
            top_k = _positive_int(route, "top_k")
            mode = _ROUTE_MODES.get(name)
            if mode is None:
                raise ValueError(f"unsupported route: {name}")
            results = await self._knowledge_base.retrieve(
                query,
                RetrievalConfig(top_k=top_k),
                mode=mode,
            )
            for result in results:
                sample_id = str(result.metadata["sample_id"])
                candidate = {
                    "sample_id": sample_id,
                    "intent_name": str(result.metadata["intent_name"]),
                    "content": result.text,
                    "score": float(result.score),
                    "route": name,
                }
                current = best.get(sample_id)
                if current is None or float(candidate["score"]) > float(current["score"]):
                    best[sample_id] = candidate

        candidates = sorted(
            best.values(),
            key=lambda item: (-float(item["score"]), str(item["sample_id"])),
        )[:max_candidates]
        return {"candidates": candidates}

    async def rerank(self, payload: object) -> dict[str, object]:
        value = _object(payload)
        query = _text(value, "query")
        output_limit = _positive_int(value, "output_limit")
        candidates = value.get("candidates")
        if not isinstance(candidates, list):
            raise TypeError("candidates must be a list")

        ranked: list[tuple[float, float, str]] = []
        for raw_candidate in candidates:
            candidate, rerank_text = self._rerank_candidate(raw_candidate)
            ranked.append(
                (
                    _score(query, rerank_text),
                    float(candidate["score"]),
                    str(candidate["sample_id"]),
                )
            )
        ranked.sort(key=lambda item: (-item[0], -item[1], item[2]))
        return {"candidate_ids": [item[2] for item in ranked[:output_limit]]}

    def _rerank_candidate(self, value: object) -> tuple[dict[str, Any], str]:
        candidate = _object(value)
        expected = {
            "sample_id",
            "intent_name",
            "intent_description",
            "content",
            "score",
            "route",
        }
        if set(candidate) != expected:
            raise ValueError(f"reranker candidate fields must be {sorted(expected)}")
        sample_id = _text(candidate, "sample_id")
        _text(candidate, "intent_name")
        intent_description = _text(candidate, "intent_description")
        content = _text(candidate, "content")
        _text(candidate, "route")
        raw_score = candidate["score"]
        if sample_id not in self._samples:
            raise ValueError(f"unknown sample_id: {sample_id}")
        if not isinstance(raw_score, (int, float)) or isinstance(raw_score, bool):
            raise TypeError("candidate score must be numeric")
        return candidate, f"{intent_description}\n{content}"


def _object(value: object) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise TypeError("request body must be an object")
    return value


def _text(value: dict[str, Any], field: str) -> str:
    item = value.get(field)
    if not isinstance(item, str) or not item.strip():
        raise ValueError(f"{field} must be a non-empty string")
    return item


def _positive_int(value: dict[str, Any], field: str) -> int:
    item = value.get(field)
    is_integer = isinstance(item, int)
    is_boolean = isinstance(item, bool)
    is_positive = is_integer and item > 0
    if not all((is_integer, not is_boolean, is_positive)):
        raise ValueError(f"{field} must be a positive integer")
    return item


def create_server(
    service: KnowledgeService,
    *,
    host: str = "127.0.0.1",
    port: int = 8765,
    token: str | None = None,
) -> ThreadingHTTPServer:
    """Create, but do not start, the local HTTP server."""

    class Handler(BaseHTTPRequestHandler):
        def do_get(self) -> None:
            if self.path != "/health":
                self._json(HTTPStatus.NOT_FOUND, {"error": "not found"})
                return
            self._json(HTTPStatus.OK, {"status": "ok", "provider": "openjiuwen"})

        def do_post(self) -> None:
            if token and self.headers.get("Authorization") != token:
                self._json(HTTPStatus.UNAUTHORIZED, {"error": "unauthorized"})
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > _MAX_BODY_BYTES:
                    raise ValueError("invalid request body size")
                payload = json.loads(self.rfile.read(length).decode("utf-8"))
                if self.path == "/retrieve":
                    result = asyncio.run(service.retrieve(payload))
                elif self.path == "/rerank":
                    result = asyncio.run(service.rerank(payload))
                else:
                    self._json(HTTPStatus.NOT_FOUND, {"error": "not found"})
                    return
            except (TypeError, ValueError) as exc:
                self._json(HTTPStatus.BAD_REQUEST, {"error": str(exc)})
                return
            self._json(HTTPStatus.OK, result)

        def log_message(self, format_string: str, *args: object) -> None:
            del format_string, args

        def _json(self, status: HTTPStatus, value: object) -> None:
            body = json.dumps(value, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    setattr(Handler, "do_GET", Handler.do_get)
    setattr(Handler, "do_POST", Handler.do_post)
    return ThreadingHTTPServer((host, port), Handler)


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

    service = KnowledgeService(load_samples(args.samples))
    server = create_server(
        service,
        host=args.host,
        port=args.port,
        token=os.getenv("KNOWLEDGE_TOKEN"),
    )
    logger.info("Knowledge Service listening on http://%s:%s", args.host, args.port)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
