"""Candidate-producing vector-similarity workflow."""

from __future__ import annotations

from collections.abc import Iterable, Mapping, Sequence
from typing import Any

from intent_agent.catalog import IntentCatalog
from intent_agent.contracts import IntentRequest

from .clients import KnowledgeServiceClient, QueryRewriteClient
from .contracts import SampleCandidate, VectorWorkflowConfig, VectorWorkflowError


def _render_prompt(config: VectorWorkflowConfig, request: IntentRequest) -> str:
    context = "\n".join(f"{message.role}: {message.content}" for message in request.context)
    return config.query_rewrite.prompt.replace("{{context}}", context).replace("{{query}}", request.query)


def _candidate(value: object) -> SampleCandidate:
    if not isinstance(value, Mapping):
        raise VectorWorkflowError("candidate must be an object")
    expected = {"sample_id", "intent_name", "content", "score", "route"}
    if set(value) != expected:
        raise VectorWorkflowError("candidate fields are invalid")
    try:
        return SampleCandidate(
            sample_id=value["sample_id"],
            intent_name=value["intent_name"],
            content=value["content"],
            score=value["score"],
            route=value["route"],
        )
    except (TypeError, ValueError) as exc:
        raise VectorWorkflowError("candidate values are invalid") from exc


def _candidate_values(response: Mapping[str, Any]) -> Sequence[object]:
    if set(response) != {"candidates"}:
        raise VectorWorkflowError("retrieval response fields are invalid")
    values = response["candidates"]
    if isinstance(values, (str, bytes)) or not isinstance(values, Sequence):
        raise VectorWorkflowError("retrieval candidates must be a list")
    return values


class VectorSimilarityWorkflow:
    """Rewrite, retrieve, filter and optionally rerank sample candidates."""

    def __init__(
        self,
        query_rewriter: QueryRewriteClient,
        knowledge_service: KnowledgeServiceClient,
    ) -> None:
        self._query_rewriter = query_rewriter
        self._knowledge_service = knowledge_service

    async def run(
        self,
        request: IntentRequest,
        catalog: IntentCatalog,
        allowed_intents: Iterable[str],
        config: VectorWorkflowConfig,
    ) -> tuple[SampleCandidate, ...]:
        query = request.query
        if request.context:
            try:
                query = await self._query_rewriter.rewrite(
                    query=request.query,
                    context=request.context,
                    model_client=config.query_rewrite.model_client,
                    model_request=config.query_rewrite.model_request,
                    prompt=_render_prompt(config, request),
                )
            except TimeoutError as exc:
                raise VectorWorkflowError("query rewrite timed out") from exc
            except Exception as exc:
                raise VectorWorkflowError("query rewrite failed") from exc
            if not isinstance(query, str) or not query.strip():
                raise VectorWorkflowError("query rewrite returned an invalid query")

        retrieval_payload = {
            "query": query,
            "routes": [{"name": route.name, "top_k": route.top_k} for route in config.retrieval.routes],
            "max_candidates": config.retrieval.max_candidates,
        }
        response = await self._call_service(
            endpoint=config.retrieval.endpoint,
            headers=config.headers,
            payload=retrieval_payload,
            timeout=config.retrieval.timeout,
            operation="retrieval",
        )

        catalog_names = set(catalog)
        allowed = set(allowed_intents)
        best: dict[str, SampleCandidate] = {}
        for raw in _candidate_values(response):
            candidate = _candidate(raw)
            if candidate.intent_name not in catalog_names or candidate.intent_name not in allowed:
                continue
            current = best.get(candidate.sample_id)
            if current is None or candidate.score > current.score:
                best[candidate.sample_id] = candidate
        candidates = tuple(
            sorted(best.values(), key=lambda item: (-item.score, item.sample_id))[: config.retrieval.max_candidates]
        )
        if not config.reranker.enabled or not candidates:
            return candidates

        best_by_intent: dict[str, SampleCandidate] = {}
        for candidate in candidates:
            best_by_intent.setdefault(candidate.intent_name, candidate)
        rerank_input = tuple(best_by_intent.values())[: config.reranker.input_limit]
        rerank_payload = {
            "query": query,
            "candidates": [
                {
                    "sample_id": item.sample_id,
                    "intent_name": item.intent_name,
                    "intent_description": catalog[item.intent_name].intent_description,
                    "content": item.content,
                    "score": item.score,
                    "route": item.route,
                }
                for item in rerank_input
            ],
            "output_limit": config.reranker.output_limit,
        }
        reranked = await self._call_service(
            endpoint=config.reranker.endpoint or "",
            headers=config.headers,
            payload=rerank_payload,
            timeout=config.reranker.timeout,
            operation="reranker",
        )
        if set(reranked) != {"candidate_ids"}:
            raise VectorWorkflowError("reranker response fields are invalid")
        ids = reranked["candidate_ids"]
        if isinstance(ids, (str, bytes)) or not isinstance(ids, Sequence):
            raise VectorWorkflowError("reranker candidate_ids must be a list")
        if not all(isinstance(item, str) for item in ids):
            raise VectorWorkflowError("reranker candidate_ids are invalid")
        if len(ids) > config.reranker.output_limit or len(set(ids)) != len(ids):
            raise VectorWorkflowError("reranker candidate_ids are invalid")
        by_id = {item.sample_id: item for item in rerank_input}
        try:
            return tuple(by_id[item] for item in ids)
        except (KeyError, TypeError) as exc:
            raise VectorWorkflowError("reranker returned an unknown candidate") from exc

    async def _call_service(
        self,
        *,
        endpoint: str,
        headers: Mapping[str, str],
        payload: Mapping[str, Any],
        timeout: float,
        operation: str,
    ) -> Mapping[str, Any]:
        try:
            return await self._knowledge_service.post(
                endpoint=endpoint,
                headers=headers,
                payload=payload,
                timeout=timeout,
            )
        except TimeoutError as exc:
            raise VectorWorkflowError(f"Knowledge Service {operation} timed out") from exc
        except VectorWorkflowError as exc:
            raise VectorWorkflowError(f"Knowledge Service {operation} failed") from exc
        except Exception as exc:
            raise VectorWorkflowError(f"Knowledge Service {operation} failed") from exc
