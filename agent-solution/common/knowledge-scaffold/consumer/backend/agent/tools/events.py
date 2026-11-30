# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Tool-level SSE event emission helpers."""

from __future__ import annotations

from contextlib import contextmanager
from contextvars import ContextVar
import json
import math
from typing import Any, Callable, Dict, Mapping, Optional, Sequence
from urllib.parse import urlsplit

from agent.core.shared.evidence_receipts import (
    attach_receipts_to_projection,
    legacy_business_receipt,
    normalize_status,
    sanitize_receipts,
    worst_status,
)
from agent.core.shared.tool_outcome_status import parsed_indicates_failure
from integration.observability import ToolRuntimeTrace, ToolSpanKeys, resolve_runtime_identity
from utils.streaming import emit_agent_event
from utils.logging import get_logger
from utils.security.redaction import redact_sensitive_text, redact_sensitive_value
from agent.tools.base import ToolContext

logger = get_logger("tools.events")

ToolOutputArtifactWriter = Callable[[Optional[str], str], Optional[Dict[str, Any]]]
_tool_output_artifact_writer_var: ContextVar[Optional[ToolOutputArtifactWriter]] = ContextVar(
    "tool_output_artifact_writer",
    default=None,
)

_SUBAGENT_LINEAGE_FIELDS = (
    "subagent_id",
    "task_id",
    "group_id",
    "depth",
    "parent_subagent_id",
    "root_tool_call_id",
)

_WEB_SEARCH_RESULT_LIMIT = 8
_WEB_SEARCH_SCAN_LIMIT = 32
_WEB_SEARCH_URL_LIMIT = 2048
_BUSINESS_EXECUTED_STEP_LIMIT = 8
_BUSINESS_EXECUTED_STEP_SUMMARY_LIMIT = 300
_ONTOLOGY_EVIDENCE_HIT_LIMIT = 5
_EVIDENCE_ID_LIMIT = 160
_FULL_TRACE_OUTPUT_TOOLS = {
    "ontology_context",
    "ontology_evidence_search",
    "business_data_search",
}


def _bounded_text(value: Any, limit: int) -> str:
    return redact_sensitive_text(value).strip()[:limit]


def _finite_number(value: Any) -> Optional[Any]:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    return value if math.isfinite(float(value)) else None


def _web_search_url_key(parsed_url: Any) -> Optional[tuple]:
    scheme = str(parsed_url.scheme or "").lower()
    hostname = str(parsed_url.hostname or "").lower()
    try:
        port = parsed_url.port
    except ValueError:
        return None
    if (scheme, port) in {("http", 80), ("https", 443)}:
        port = None
    return (
        scheme,
        hostname,
        port,
        parsed_url.path or "/",
        parsed_url.query or "",
    )


def _build_web_search_projection(raw_output: str) -> Optional[Dict[str, Any]]:
    try:
        parsed = json.loads(raw_output)
    except (TypeError, ValueError):
        return None
    if not isinstance(parsed, dict) or not isinstance(parsed.get("results"), list):
        return None

    results = []
    seen_urls = set()
    for item in parsed["results"][:_WEB_SEARCH_SCAN_LIMIT]:
        if len(results) >= _WEB_SEARCH_RESULT_LIMIT:
            break
        if not isinstance(item, dict):
            continue
        url = _bounded_text(item.get("url") or item.get("link"), _WEB_SEARCH_URL_LIMIT + 1)
        if not url or len(url) > _WEB_SEARCH_URL_LIMIT:
            continue
        try:
            parsed_url = urlsplit(url)
        except ValueError:
            continue
        if parsed_url.scheme.lower() not in {"http", "https"} or not parsed_url.hostname:
            continue
        url_key = _web_search_url_key(parsed_url)
        if url_key is None or url_key in seen_urls:
            continue
        seen_urls.add(url_key)
        domain = _bounded_text(item.get("domain"), 160)
        if not domain:
            domain = _bounded_text(parsed_url.hostname, 160)
        results.append({
            "title": _bounded_text(item.get("title") or domain or url, 200),
            "url": url,
            "domain": domain,
            "snippet": _bounded_text(
                item.get("snippet") or item.get("content") or item.get("description"),
                320,
            ),
            "published_at": _bounded_text(
                item.get("published_at") or item.get("published_date"),
                80,
            ),
        })

    return {
        "ok": parsed.get("ok") is True,
        "query": _bounded_text(parsed.get("query"), 500),
        "provider": _bounded_text(parsed.get("provider"), 100),
        "response_time": _finite_number(parsed.get("response_time")),
        "result_count": len(parsed["results"]),
        "results": results,
    }


def _bounded_string_list(value: Any, *, limit: int, item_limit: int) -> list[str]:
    if not isinstance(value, list):
        return []
    return [
        item
        for item in (_bounded_text(raw, item_limit) for raw in value[:limit])
        if item
    ]


def _parse_json_object(raw_output: str) -> Optional[Dict[str, Any]]:
    try:
        parsed = json.loads(raw_output)
    except (TypeError, ValueError):
        return None
    return parsed if isinstance(parsed, dict) else None


def _build_business_data_search_projection(raw_output: str) -> Optional[Dict[str, Any]]:
    parsed = _parse_json_object(raw_output)
    if parsed is None:
        return None

    # lookup_values action produces a structured response distinct from the
    # plain query action.  Project it separately so the trace shows the right
    # summary fields.
    if parsed.get("action") == "lookup_values":
        return _build_lookup_values_projection(parsed)

    projection: Dict[str, Any] = {
        "success": parsed.get("success") is True,
        "provider": _bounded_text(parsed.get("provider"), 100),
        "entity": _bounded_text(parsed.get("entity"), 240),
        "resource": _bounded_text(parsed.get("resource"), 240),
        "operation": _bounded_text(parsed.get("operation"), 160),
        "query": _bounded_text(parsed.get("query"), 500),
    }
    result_count = (
        parsed.get("result_count")
        if parsed.get("result_count") is not None
        else parsed.get("row_count")
    )
    if isinstance(result_count, int) and not isinstance(result_count, bool):
        projection["result_count"] = max(0, result_count)

    executed_steps = []
    raw_steps = parsed.get("executed_steps")
    if isinstance(raw_steps, list):
        for raw_step in raw_steps[:_BUSINESS_EXECUTED_STEP_LIMIT]:
            if not isinstance(raw_step, dict):
                continue
            step = {
                "tool": _bounded_text(raw_step.get("tool"), 120),
                "summary": _bounded_text(
                    raw_step.get("summary"),
                    _BUSINESS_EXECUTED_STEP_SUMMARY_LIMIT,
                ),
            }
            step = {key: value for key, value in step.items() if value}
            if step:
                executed_steps.append(step)
    if executed_steps:
        projection["executed_steps"] = executed_steps

    evidence = parsed.get("evidence")
    if isinstance(evidence, list) and evidence:
        projection["has_evidence"] = True
        query_digest = next(
            (
                _bounded_text(item.get("query_digest"), 200)
                for item in evidence
                if isinstance(item, dict) and item.get("query_digest")
            ),
            "",
        )
        if query_digest:
            projection["query_digest"] = query_digest

    error_code = _bounded_text(parsed.get("error_code"), 160)
    if error_code:
        projection["error_code"] = error_code
    warnings = parsed.get("warnings")
    if isinstance(warnings, list):
        projected_warnings = [
            _bounded_text(warning, _BUSINESS_EXECUTED_STEP_SUMMARY_LIMIT)
            for warning in warnings[:8]
        ]
        projected_warnings = [warning for warning in projected_warnings if warning]
        if projected_warnings:
            projection["warnings"] = projected_warnings
    return {key: value for key, value in projection.items() if value not in ("", None)}


def _build_lookup_values_projection(parsed: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    """Project a ``lookup_values`` response for trace/observability."""
    projection: Dict[str, Any] = {
        "action": "lookup_values",
        "entity": _bounded_text(parsed.get("entity"), 240),
        "status": _bounded_text(parsed.get("status"), 60) or "unknown",
    }
    value_results = parsed.get("value_results")
    if isinstance(value_results, list):
        projection["value_result_count"] = len(value_results)
        binding_keys = [
            _bounded_text(item.get("binding_key"), 120)
            for item in value_results
            if isinstance(item, dict) and item.get("binding_key")
        ]
        binding_keys = [key for key in binding_keys if key]
        if binding_keys:
            projection["binding_keys"] = binding_keys[:8]
    errors = parsed.get("errors")
    provider_error_count = 0
    if isinstance(errors, list) and errors:
        projection["error_count"] = len(errors)
        error_codes = [
            _bounded_text(item.get("code"), 160)
            for item in errors
            if isinstance(item, dict) and item.get("code")
        ]
        error_codes = [code for code in error_codes if code]
        provider_error_count = 0
        for item in errors:
            if isinstance(item, dict) and item.get("code") == "VALUE_PROVIDER_FAILED":
                provider_error_count += 1
        if error_codes:
            projection["error_codes"] = error_codes[:8]
    projection["provider_request_count"] = (
        int(projection.get("value_result_count") or 0) + provider_error_count
    )
    return {key: value for key, value in projection.items() if value not in ("", None)}


def _build_ontology_evidence_projection(raw_output: str) -> Optional[Dict[str, Any]]:
    parsed = _parse_json_object(raw_output)
    if not parsed or parsed.get("contract") != "OntologyEvidenceSearch/v1":
        return None
    raw_hits = parsed.get("hits") if isinstance(parsed.get("hits"), list) else []
    hits = []
    for item in raw_hits[:_ONTOLOGY_EVIDENCE_HIT_LIMIT]:
        if not isinstance(item, dict):
            continue
        hits.append({
            "evidence_id": _bounded_text(item.get("evidence_id"), _EVIDENCE_ID_LIMIT),
            "resource": _bounded_text(item.get("resource"), 40),
            "key": _bounded_text(item.get("key"), 256),
            "title": _bounded_text(item.get("title"), 240),
            "section": _bounded_text(item.get("section"), 240),
            "section_anchor": _bounded_text(item.get("section_anchor"), 240),
            "chunk_type": _bounded_text(item.get("chunk_type"), 80),
            "snippet": _bounded_text(item.get("snippet"), 240),
            "source_path": _bounded_text(item.get("source_path"), 512),
            "content_hash": _bounded_text(item.get("content_hash"), 96),
            "relevance_score": _finite_number(item.get("relevance_score")),
            "confidence_band": _bounded_text(item.get("confidence_band"), 20),
            "reason_codes": _bounded_string_list(item.get("reason_codes"), limit=8, item_limit=64),
            "loaded_before": item.get("loaded_before") is True,
        })
    retrieval = parsed.get("retrieval") if isinstance(parsed.get("retrieval"), dict) else {}
    projection: Dict[str, Any] = {
        "contract": "OntologyEvidenceSearch/v1",
        "success": parsed.get("success") is True,
        "status": _bounded_text(parsed.get("status"), 40),
        "result_code": _bounded_text(parsed.get("result_code"), 80),
        "ontology_id": _bounded_text(parsed.get("ontology_id"), 160),
        "ontology_version": _bounded_text(parsed.get("ontology_version"), 160),
        "ontology_epoch": _bounded_text(parsed.get("ontology_epoch"), 160),
        "index_generation": _bounded_text(parsed.get("index_generation"), 160),
        "query": _bounded_text(parsed.get("query"), 512),
        "retrieval": {
            "mode": _bounded_text(retrieval.get("mode"), 40),
            "degraded": retrieval.get("degraded") is True,
            "degraded_channels": _bounded_string_list(
                retrieval.get("degraded_channels"), limit=8, item_limit=64
            ),
        },
        "hits": hits,
        "projection_truncated": len(raw_hits) > len(hits),
    }
    error = parsed.get("error")
    if isinstance(error, dict):
        projection["error"] = {
            "code": _bounded_text(error.get("code"), 80),
            "message": _bounded_text(error.get("message"), 240),
            "retryable": error.get("retryable") is True,
        }
    return projection


def _build_ontology_context_projection(raw_output: str) -> Optional[Dict[str, Any]]:
    parsed = _parse_json_object(raw_output)
    if not parsed or parsed.get("contract") != "OntologyContext/v2":
        return None
    meta = parsed.get("context_meta") if isinstance(parsed.get("context_meta"), dict) else {}
    return {
        "contract": "OntologyContext/v2",
        "success": parsed.get("success") is True,
        "result_code": _bounded_text(parsed.get("result_code"), 80),
        "ontology_id": _bounded_text(parsed.get("ontology_id"), 160),
        "resource": _bounded_text(parsed.get("resource"), 40),
        "key": _bounded_text(parsed.get("key"), 256),
        "section": _bounded_text(parsed.get("section"), 240),
        "content": _bounded_text(parsed.get("content"), 480),
        "context_meta": {
            "ontology_version": _bounded_text(meta.get("ontology_version"), 160),
            "mutation_revision": meta.get("mutation_revision")
            if isinstance(meta.get("mutation_revision"), int) else None,
            "ontology_epoch": _bounded_text(meta.get("ontology_epoch"), 160),
            "index_generation": _bounded_text(meta.get("index_generation"), 160),
            "source_path": _bounded_text(meta.get("source_path"), 512),
            "content_hash": _bounded_text(meta.get("content_hash"), 96),
            "source_evidence_ids": _bounded_string_list(
                meta.get("source_evidence_ids"), limit=20, item_limit=_EVIDENCE_ID_LIMIT
            ),
            "grounding_recorded": meta.get("grounding_recorded") is True,
        },
    }


def _business_evidence_metadata(raw_output: str) -> Optional[Dict[str, Any]]:
    return _evidence_metadata_in(raw_output, _parse_json_object(raw_output))


def _evidence_metadata_in(raw_output: str, body: Optional[Dict[str, Any]]) -> Optional[Dict[str, Any]]:
    """Return the JSON ``body`` when it carries runtime_evidence, else the trailing server block."""
    if body and isinstance(body.get("runtime_evidence"), dict):
        return body
    # Only the server-appended block counts: it is always the last segment, so a
    # tag echoed inside the provider text can never be mistaken for the receipt.
    start_marker = "<runtime-evidence>"
    end_marker = "</runtime-evidence>"
    text = raw_output.rstrip()
    if not text.endswith(end_marker):
        return None
    start = text.rfind(start_marker)
    if start < 0:
        return None
    body_start = start + len(start_marker)
    body_end = len(text) - len(end_marker)
    return _parse_json_object(text[body_start:body_end].strip())


def _build_business_evidence_projection(
    raw_output: str,
    *,
    tool_status: str = "completed",
    side_receipt: Optional[Mapping[str, Any]] = None,
) -> Optional[Dict[str, Any]]:
    body = _parse_json_object(raw_output)
    parsed = _evidence_metadata_in(raw_output, body)
    receipt = parsed.get("runtime_evidence") if isinstance(parsed, dict) else None
    if not isinstance(receipt, dict):
        return None
    # The tool terminal status is the truth; the receipt metadata carries no success flag.
    failed = (
        tool_status != "completed"
        or parsed.get("success") is False
        or parsed_indicates_failure(body, raw_output)
    )
    return {
        "contract": "BusinessDataEvidenceProjection/v1",
        "success": not failed,
        "message": _bounded_text(parsed.get("message"), 240),
        "evidence_capability": _bounded_text(parsed.get("evidence_capability"), 80),
        "runtime_evidence": {
            "evidence_id": _bounded_text(receipt.get("evidence_id"), _EVIDENCE_ID_LIMIT),
            "persistence_status": _bounded_text(receipt.get("persistence_status"), 40),
            "grounding_status": _bounded_text(receipt.get("grounding_status"), 40),
            "grounding_warnings": _bounded_string_list(
                receipt.get("grounding_warnings"), limit=8, item_limit=160
            ),
            "derived_from": _bounded_string_list(
                receipt.get("derived_from"), limit=20, item_limit=_EVIDENCE_ID_LIMIT
            ),
            "status": _runtime_evidence_status(receipt, side_receipt, failed=failed),
            "kind": "provider_query",
        },
    }


def _runtime_evidence_status(
    body_receipt: Mapping[str, Any],
    side_receipt: Optional[Mapping[str, Any]],
    *,
    failed: bool,
) -> str:
    claimed = side_receipt.get("status") if side_receipt is not None else body_receipt.get("status")
    return worst_status(normalize_status(claimed), "failed" if failed else "success")


def _build_business_data_projection(
    raw_output: str,
    *,
    tool_status: str = "completed",
    side_receipt: Optional[Mapping[str, Any]] = None,
) -> Optional[Dict[str, Any]]:
    execution_projection = _build_business_data_search_projection(raw_output)
    evidence_projection = _build_business_evidence_projection(
        raw_output,
        tool_status=tool_status,
        side_receipt=side_receipt,
    )
    if execution_projection is None:
        return evidence_projection
    if evidence_projection is None:
        return execution_projection
    # Evidence-side success wins on purpose: the execution projection only trusts an
    # explicit ``success: true``, which providers do not always send.
    return {**execution_projection, **evidence_projection}


def _build_output_projection(
    tool_name: str,
    raw_output: str,
    *,
    tool_status: str = "completed",
    side_receipt: Optional[Mapping[str, Any]] = None,
) -> Optional[Dict[str, Any]]:
    normalized_name = str(tool_name or "").strip().lower()
    if normalized_name == "web_search":
        return _build_web_search_projection(raw_output)
    if normalized_name == "ontology_evidence_search":
        return _build_ontology_evidence_projection(raw_output)
    if normalized_name == "ontology_context":
        return _build_ontology_context_projection(raw_output)
    if normalized_name == "business_data_search":
        return _build_business_data_projection(raw_output, tool_status=tool_status, side_receipt=side_receipt)
    return None


def _provider_query_receipt(receipts: Optional[Sequence[Mapping[str, Any]]]) -> Optional[Mapping[str, Any]]:
    for receipt in receipts or ():
        if receipt.get("evidence_class") == "runtime" and receipt.get("kind") == "provider_query":
            return receipt
    return None


def _compat_business_receipts(
    tool_name: str,
    raw_output: str,
    projection: Mapping[str, Any],
    *,
    tool_status: str,
) -> tuple[Dict[str, Any], ...]:
    """Direct callers pass no side-channel receipts: rebuild the business one from the body."""
    if str(tool_name or "").strip().lower() != "business_data_search":
        return ()
    runtime_evidence = projection.get("runtime_evidence")
    metadata = _business_evidence_metadata(raw_output)
    if not isinstance(runtime_evidence, dict) or metadata is None:
        return ()
    receipt = legacy_business_receipt(metadata, status=runtime_evidence.get("status"))
    return sanitize_receipts((receipt,) if receipt is not None else (), tool_status=tool_status)


@contextmanager
def tool_output_artifact_writer_context(
    writer: Optional[ToolOutputArtifactWriter],
):
    """Bind the durable-output writer for the current run and child contexts."""
    token = _tool_output_artifact_writer_var.set(writer)
    try:
        yield
    finally:
        _tool_output_artifact_writer_var.reset(token)


def _inject_subagent_lineage(context: ToolContext, payload: Dict[str, Any]) -> Dict[str, Any]:
    enriched = dict(payload or {})
    if enriched.get("caller") in (None, ""):
        enriched["caller"] = str(context.caller or "main")
    if context.agent_iteration is not None and enriched.get("iteration") in (None, ""):
        enriched["iteration"] = int(context.agent_iteration)
    lineage = context.subagent_lineage if isinstance(context.subagent_lineage, dict) else {}
    if context.caller != "subagent" or not lineage:
        return enriched

    for key in _SUBAGENT_LINEAGE_FIELDS:
        current = enriched.get(key)
        if current not in (None, ""):
            continue
        value = lineage.get(key)
        if value not in (None, ""):
            enriched[key] = value
    return enriched


def emit_protocol_event(
    *,
    context: ToolContext,
    event_type: str,
    payload: Dict[str, Any],
    source: Dict[str, str],
    writer: Optional[Callable[[Dict[str, Any]], None]] = None,
    observability_payload: Optional[Dict[str, Any]] = None,
) -> None:
    """Emit the bounded protocol payload and optional observer-only detail."""
    if not context.run_id:
        return

    scoped_payload = redact_sensitive_value(
        _inject_subagent_lineage(context, payload)
    )
    scoped_observability_payload = (
        redact_sensitive_value(
            _inject_subagent_lineage(context, observability_payload)
        )
        if observability_payload is not None
        else scoped_payload
    )

    if context.caller == "subagent" and context.event_emitter and writer is None:
        _emit_tool_observability_event(
            context=context,
            event_type=event_type,
            payload=scoped_observability_payload,
        )
        context.event_emitter(event_type, scoped_payload)
        if context.protocol_event_observer:
            context.protocol_event_observer(event_type, scoped_payload)
        return

    _emit_tool_observability_event(
        context=context,
        event_type=event_type,
        payload=scoped_observability_payload,
    )
    span_keys = tool_span_keys(context)
    tool_span_key = span_keys.tool_key(scoped_payload.get("tool_name"), scoped_payload.get("tool_call_id"))
    _, _, tool_parent_span_id = resolve_runtime_identity(
        context.run_id,
        span_key=tool_span_key,
        parent_key=span_keys.batch_key,
    )
    emit_agent_event(
        run_id=context.run_id,
        session_id=context.session_id,
        turn_id=context.turn_id,
        event_type=event_type,
        source=source,
        payload=scoped_payload,
        writer=writer,
        span_key=tool_span_key,
        # Streamed tool nodes attach to the iteration node visible in the UI.
        parent_key=span_keys.iteration_key,
        parent_span_id=tool_parent_span_id,
    )
    if context.protocol_event_observer:
        context.protocol_event_observer(event_type, scoped_payload)


def emit_tool_started(
    *,
    context: ToolContext,
    tool_name: str,
    tool_call_id: Optional[str],
    tool_input: Optional[Dict[str, Any]],
    message: Optional[str],
) -> None:
    emit_protocol_event(
        context=context,
        event_type="tool.started",
        source={"node": "agent_loop", "component": "tool"},
        payload={
            "tool_call_id": tool_call_id,
            "tool_name": tool_name,
            "input": tool_input or {},
            "message": message or "调用工具 {}".format(tool_name),
        },
    )


def tool_observability_fields(spec: Any, args: Dict[str, Any]) -> Dict[str, Any]:
    """Observer-only labels: the tool category and, for solvers, the operation.

    Runs on the tool execution path, so it never raises: a malformed spec
    only costs the labels.
    """
    try:
        category = str(getattr(spec, "category", "") or "").strip()
        if not category:
            return {}
        fields: Dict[str, Any] = {"tool_category": category}
        if category == "solver":
            # ``solve`` takes the operation as an argument; per-operation solver
            # tools carry it in their binding.
            operation_key = (
                args.get("operation_key")
                if getattr(spec, "name", "") == "solve"
                else getattr(getattr(spec, "binding", None), "operation_key", None)
            )
            if operation_key:
                fields["operation_key"] = str(operation_key).strip()
        return fields
    except Exception:
        logger.debug("Failed to label tool %s for observers", getattr(spec, "name", ""), exc_info=True)
        return {}


def emit_tool_cancelled_observation(
    *,
    context: ToolContext,
    tool_name: str,
    tool_call_id: Optional[str],
    elapsed_ms: int,
    observability_fields: Optional[Dict[str, Any]] = None,
) -> None:
    """Close a cancelled tool's span for observers only; the stream is unchanged."""
    try:
        _emit_tool_observability_event(
            context=context,
            event_type="tool.finished",
            payload={
                **(observability_fields or {}),
                "tool_call_id": tool_call_id,
                "tool_name": tool_name,
                "status": "cancelled",
                "elapsed_ms": elapsed_ms,
            },
        )
    except Exception:
        logger.debug("Failed to report cancelled tool %s to observers", tool_name, exc_info=True)


def emit_tool_finished(
    *,
    context: ToolContext,
    tool_name: str,
    tool_call_id: Optional[str],
    status: str,
    raw_output: str,
    error: Optional[str],
    elapsed_ms: int,
    error_code: Optional[str] = None,
    timeout_seconds: Optional[float] = None,
    evidence_receipts: Optional[Sequence[Mapping[str, Any]]] = None,
    observability_fields: Optional[Dict[str, Any]] = None,
) -> None:
    payload = build_tool_finished_payload(
        tool_name=tool_name,
        tool_call_id=tool_call_id,
        status=status,
        raw_output=raw_output,
        error=error,
        elapsed_ms=elapsed_ms,
        error_code=error_code,
        timeout_seconds=timeout_seconds,
        evidence_receipts=evidence_receipts,
    )
    observability_payload = {**payload, **(observability_fields or {})}
    if tool_name in _FULL_TRACE_OUTPUT_TOOLS:
        observability_payload["output_full"] = str(raw_output or "")
    emit_protocol_event(
        context=context,
        event_type="tool.finished",
        source={"node": "agent_loop", "component": "tool"},
        payload=payload,
        observability_payload=observability_payload,
    )


def build_tool_finished_payload(
    *,
    tool_name: str,
    tool_call_id: Optional[str],
    status: str,
    raw_output: str,
    error: Optional[str],
    elapsed_ms: int,
    error_code: Optional[str] = None,
    timeout_seconds: Optional[float] = None,
    evidence_receipts: Optional[Sequence[Mapping[str, Any]]] = None,
) -> Dict[str, Any]:
    """Build the bounded public payload and persist its complete output.

    ``evidence_receipts`` is the complete side-channel receipt list of the call
    (executor path, possibly empty).  ``None`` marks a direct caller: only then
    is a provider_query receipt rebuilt from a business_data_search body.
    """
    text = redact_sensitive_text(raw_output)
    preview, truncated = _truncate_text(text, limit=4096)
    normalized_status = str(status or "").strip().lower()
    if normalized_status in {"cancelled", "canceled"}:
        normalized_status = "cancelled"
    elif normalized_status == "error":
        normalized_status = "error"
    else:
        normalized_status = "completed"
    payload: Dict[str, Any] = {
        "tool_call_id": tool_call_id,
        "tool_name": tool_name,
        "status": normalized_status,
        "output_preview": preview,
        "output_truncated": truncated,
        "output_size": len(text.encode("utf-8")),
        "error": redact_sensitive_text(error),
        "elapsed_ms": elapsed_ms,
    }
    if error_code:
        payload["error_code"] = str(error_code).strip()[:160]
    if timeout_seconds is not None:
        payload["timeout_seconds"] = max(0, float(timeout_seconds))
    receipts = (
        None
        if evidence_receipts is None
        else sanitize_receipts(evidence_receipts, tool_status=normalized_status)
    )
    output_projection = _build_output_projection(
        tool_name,
        text,
        tool_status=normalized_status,
        side_receipt=_provider_query_receipt(receipts),
    )
    if output_projection is not None:
        if receipts is None:
            receipts = _compat_business_receipts(tool_name, text, output_projection, tool_status=normalized_status)
        if receipts:
            output_projection = attach_receipts_to_projection(output_projection, receipts)
        payload["output_projection"] = output_projection

    artifact_writer = _tool_output_artifact_writer_var.get()
    if truncated and artifact_writer is not None:
        try:
            artifact = artifact_writer(tool_call_id, text)
        except Exception:
            logger.warning(
                "Failed to persist complete tool output tool=%s call=%s",
                tool_name,
                tool_call_id,
                exc_info=True,
            )
            artifact = None
        if isinstance(artifact, dict):
            output_ref = str(artifact.get("output_ref") or "").strip()
            try:
                output_size = int(artifact.get("output_size"))
            except (TypeError, ValueError):
                output_size = -1
            if output_ref and output_size == payload["output_size"]:
                payload["output_ref"] = output_ref
            elif output_ref:
                logger.warning(
                    "Ignored tool output artifact with mismatched size tool=%s call=%s",
                    tool_name,
                    tool_call_id,
                )

    return payload


def tool_span_keys(context: ToolContext) -> ToolSpanKeys:
    """Span keys of the tool calls made under ``context``'s iteration and batch."""
    return ToolSpanKeys.of(
        caller=context.caller,
        lineage=context.subagent_lineage,
        iteration=context.agent_iteration,
        batch_index=getattr(context, "tool_batch_index", None),
    )


def _emit_tool_observability_event(
    *,
    context: ToolContext,
    event_type: str,
    payload: Dict[str, Any],
) -> None:
    span_keys = tool_span_keys(context)
    ToolRuntimeTrace(
        observer=context.observer,
        run_id=context.run_id,
        session_id=context.session_id,
        turn_id=context.turn_id,
    ).report(
        event_type,
        span_key=span_keys.tool_key(payload.get("tool_name"), payload.get("tool_call_id")),
        parent_key=span_keys.batch_key,
        payload=payload,
    )


def _truncate_text(text: str, *, limit: int) -> tuple[str, bool]:
    if len(text) <= limit:
        return text, False
    return text[:limit], True
