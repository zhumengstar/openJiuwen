# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""EvidenceReceipt/v1: bounded, server-built evidence receipts for tool.finished.

Receipts travel only in ``tool.finished.output_projection.evidence_receipts``;
they never enter model-visible tool content or agent state.  The normative
shape is ``ontology/contracts/evidence_receipt.v1.schema.json``.

Leaf module with pure functions and no I/O.  It must not import
``agent.tools`` so the Runtime Fact projector and the event layer can share it.
"""

from __future__ import annotations

import json
import re
from collections.abc import Container, Iterable, Mapping
from itertools import islice
from typing import Any, Dict, Optional

from utils.security.redaction import redact_sensitive_text

RECEIPT_CONTRACT = "EvidenceReceipt/v1"
WRAPPER_CONTRACT = "ToolEvidenceProjection/v1"
RECEIPTS_KEY = "evidence_receipts"

MAX_RECEIPTS_PER_CALL = 4
MAX_RECEIPT_BYTES = 4096
_MAX_RECEIPT_CANDIDATES = MAX_RECEIPTS_PER_CALL * 4
_MAX_LINKED_IDS = 20
_MAX_WARNINGS = 8

_STATUS_RANK = {"success": 0, "partial": 1, "failed": 2}
_STATUS_ALIASES = {
    "success": "success",
    "partial": "partial",
    "failed": "failed",
    # Tool terminal statuses as normalized by build_tool_finished_payload.
    "completed": "success",
    "error": "failed",
    "cancelled": "failed",
    "canceled": "failed",
}
_PERSISTENCE_BY_CLASS = {
    "ontology": frozenset({"static"}),
    "runtime": frozenset({"persisted", "pending", "persist_failed"}),
}
_GROUNDING_STATUSES = frozenset({"grounded", "unverified", "not_applicable"})
_SUBJECT_RESOURCES = frozenset({"object", "operation", "rule", "metric", "script"})
_KIND_LABELS = {"provider_query": "业务查询"}

_KIND_RE = re.compile(r"^[a-z][a-z0-9_]{2,47}$")
_OUTCOME_CODE_RE = re.compile(r"^[A-Za-z0-9_.:-]{1,80}$")
_WARNING_CODE_RE = re.compile(r"^[A-Z][A-Z0-9_]{1,63}$")
_RUNTIME_ID_RE = re.compile(r"^ev_[A-Za-z0-9]{16,64}$")
_STATIC_ID_RE = re.compile(r"^ont_ev_[A-Za-z0-9_]{16,120}$")
_SHA256_RE = re.compile(r"^(?:sha256:)?[0-9a-f]{64}$")
_DRIVE_PREFIX_RE = re.compile(r"^[A-Za-z]:")
_SOURCE_TEXT_LIMITS = (
    ("ontology_version", 160),
    ("ontology_epoch", 160),
    ("index_generation", 160),
    ("title", 120),
    ("snippet", 240),
)


def normalize_status(value: Any) -> Optional[str]:
    """Map a receipt or tool terminal status onto success / partial / failed."""
    return _STATUS_ALIASES.get(str(value or "").strip().lower())


def worst_status(*statuses: Optional[str]) -> Optional[str]:
    """Return the worst valid status (failed > partial > success), or None."""
    valid = [status for status in statuses if status in _STATUS_RANK]
    return max(valid, key=_STATUS_RANK.get) if valid else None


def build_runtime_receipt(
    *,
    kind: str,
    tool_name: str,
    outcome: Mapping[str, Any],
    subject: Mapping[str, Any],
    grounding: Mapping[str, Any],
) -> Dict[str, Any]:
    """Assemble one runtime-class receipt in canonical key order.

    ``outcome`` carries status / outcome_code / persistence_status /
    evidence_id; ``grounding`` carries grounding_status / grounding_warnings /
    derived_from.  The result is not bounded yet: publish it only through
    :func:`sanitize_receipts`.
    """
    return {
        "contract": RECEIPT_CONTRACT,
        "evidence_class": "runtime",
        "kind": kind,
        "kind_label": _KIND_LABELS.get(kind, ""),
        "tool_name": tool_name,
        "status": normalize_status(outcome.get("status")) or "failed",
        "outcome_code": outcome.get("outcome_code") or None,
        "persistence_status": outcome.get("persistence_status"),
        "evidence_id": outcome.get("evidence_id") or None,
        "subject": {
            "ontology_id": subject.get("ontology_id") or "",
            "resource": subject.get("resource") or None,
            "key": subject.get("key") or "",
        },
        "grounding_status": grounding.get("grounding_status") or "not_applicable",
        "grounding_warnings": list(grounding.get("grounding_warnings") or []),
        "derived_from": list(grounding.get("derived_from") or []),
    }


def legacy_business_receipt(metadata: Mapping[str, Any], *, status: Optional[str]) -> Optional[Dict[str, Any]]:
    """Rebuild a provider_query receipt from a business_data_search body.

    Compatibility path for callers that pass no side-channel receipts.
    ``metadata`` is the parsed JSON body or the trailing ``<runtime-evidence>``
    block; only server-written capabilities (``enabled`` / ``pending``) count.
    """
    runtime_evidence = metadata.get("runtime_evidence")
    if not isinstance(runtime_evidence, Mapping):
        return None
    if metadata.get("evidence_capability") not in {"enabled", "pending"}:
        return None
    evidence_error = metadata.get("evidence_error")
    persistence_code = evidence_error.get("code") if isinstance(evidence_error, Mapping) else None
    if normalize_status(status) == "failed":
        outcome_code = metadata.get("error_code") or metadata.get("code") or persistence_code
    else:
        outcome_code = persistence_code or metadata.get("error_code")
    return build_runtime_receipt(
        kind="provider_query",
        tool_name="business_data_search",
        outcome={
            "status": status,
            "outcome_code": outcome_code,
            "persistence_status": runtime_evidence.get("persistence_status"),
            "evidence_id": runtime_evidence.get("evidence_id"),
        },
        subject={"ontology_id": metadata.get("ontology_id"), "resource": "object", "key": metadata.get("entity")},
        grounding=runtime_evidence,
    )


def sanitize_receipts(
    receipts: Optional[Iterable[Any]],
    *,
    tool_status: Optional[str] = None,
) -> tuple[Dict[str, Any], ...]:
    """Bound receipts to the EvidenceReceipt/v1 contract and drop invalid ones.

    Runtime receipts report the worse of their own status and ``tool_status``;
    ontology receipts are always ``success``.  At most four receipts survive.
    """
    terminal_status = normalize_status(tool_status)
    sanitized = []
    for candidate in islice(receipts or (), _MAX_RECEIPT_CANDIDATES):
        if len(sanitized) >= MAX_RECEIPTS_PER_CALL:
            break
        receipt = _sanitize_receipt(candidate, terminal_status) if isinstance(candidate, Mapping) else None
        if receipt is not None:
            sanitized.append(receipt)
    return tuple(sanitized)


def attach_receipts_to_projection(
    projection: Mapping[str, Any],
    receipts: Iterable[Mapping[str, Any]],
) -> Dict[str, Any]:
    """Return a projection copy with ``evidence_receipts`` appended as the last key."""
    attached = {key: value for key, value in projection.items() if key != RECEIPTS_KEY}
    receipt_list = [dict(receipt) for receipt in receipts]
    if receipt_list:
        attached[RECEIPTS_KEY] = receipt_list
    return attached


def _sanitize_receipt(raw: Mapping[str, Any], terminal_status: Optional[str]) -> Optional[Dict[str, Any]]:
    receipt = _receipt_head(raw)
    if receipt is None:
        return None
    if receipt["evidence_class"] == "runtime":
        identity = _runtime_identity(raw, receipt, terminal_status)
    else:
        identity = _ontology_identity(raw, receipt)
    subject = _sanitize_subject(raw.get("subject"))
    grounding_status = _choice(raw.get("grounding_status"), _GROUNDING_STATUSES)
    if identity is None or subject is None or grounding_status is None:
        return None
    receipt.update(identity)
    receipt["subject"] = subject
    receipt["grounding_status"] = grounding_status
    receipt["grounding_warnings"] = _warning_codes(raw.get("grounding_warnings"))
    receipt["derived_from"] = _id_list(raw.get("derived_from"), allow_runtime=True)
    if receipt["evidence_class"] == "ontology" and raw.get("source") is not None:
        source = _sanitize_source(raw.get("source"))
        if source is None:
            return None
        receipt["source"] = source
    encoded = json.dumps(receipt, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return receipt if len(encoded) <= MAX_RECEIPT_BYTES else None


def _receipt_head(raw: Mapping[str, Any]) -> Optional[Dict[str, Any]]:
    evidence_class = _choice(raw.get("evidence_class"), _PERSISTENCE_BY_CLASS)
    kind = raw.get("kind")
    status = _choice(raw.get("status"), _STATUS_RANK)
    if raw.get("contract") != RECEIPT_CONTRACT or evidence_class is None or status is None:
        return None
    persistence_status = _choice(raw.get("persistence_status"), _PERSISTENCE_BY_CLASS[evidence_class])
    if persistence_status is None or not isinstance(kind, str) or not _KIND_RE.fullmatch(kind):
        return None
    return {
        "contract": RECEIPT_CONTRACT,
        "evidence_class": evidence_class,
        "kind": kind,
        "kind_label": _bounded_text(raw.get("kind_label"), 24),
        "tool_name": _bounded_text(raw.get("tool_name"), 120),
        "status": status,
        "outcome_code": _outcome_code(raw.get("outcome_code")),
        "persistence_status": persistence_status,
    }


def _runtime_identity(
    raw: Mapping[str, Any],
    head: Mapping[str, Any],
    terminal_status: Optional[str],
) -> Optional[Dict[str, Any]]:
    evidence_id = raw.get("evidence_id")
    # Only a persisted fact can be looked up; pending / persist_failed carry no ID.
    if head["persistence_status"] != "persisted":
        evidence_id = None
    elif not isinstance(evidence_id, str) or not _RUNTIME_ID_RE.fullmatch(evidence_id):
        return None
    return {"status": worst_status(head["status"], terminal_status), "evidence_id": evidence_id}


def _ontology_identity(raw: Mapping[str, Any], head: Mapping[str, Any]) -> Optional[Dict[str, Any]]:
    evidence_ids = _id_list(raw.get("evidence_ids"), allow_runtime=False)
    if head["status"] != "success" or not evidence_ids:
        return None
    return {"evidence_ids": evidence_ids}


def _sanitize_subject(value: Any) -> Optional[Dict[str, Any]]:
    if not isinstance(value, Mapping):
        return None
    resource = value.get("resource") or None
    if resource is not None and _choice(resource, _SUBJECT_RESOURCES) is None:
        return None
    return {
        "ontology_id": _bounded_text(value.get("ontology_id"), 160),
        "resource": resource,
        "key": _bounded_text(value.get("key"), 256),
    }


def _sanitize_source(value: Any) -> Optional[Dict[str, Any]]:
    if not isinstance(value, Mapping):
        return None
    source_path = value.get("source_path")
    digest = value.get("source_content_sha256")
    if not _is_package_relative_path(source_path):
        return None
    if not isinstance(digest, str) or not _SHA256_RE.fullmatch(digest):
        return None
    source: Dict[str, Any] = {"source_path": source_path, "source_content_sha256": digest}
    for name, limit in _SOURCE_TEXT_LIMITS:
        source[name] = _bounded_text(value.get(name), limit)
    return source


def _is_package_relative_path(value: Any) -> bool:
    if not isinstance(value, str) or not value or len(value) > 512:
        return False
    if value.startswith("/") or "\\" in value or _DRIVE_PREFIX_RE.match(value):
        return False
    return all(segment not in {"", ".", ".."} for segment in value.split("/"))


def _id_list(value: Any, *, allow_runtime: bool) -> list:
    if not isinstance(value, (list, tuple)):
        return []
    result: list = []
    for item in value:
        if len(result) >= _MAX_LINKED_IDS:
            break
        if not isinstance(item, str) or item in result:
            continue
        if _STATIC_ID_RE.fullmatch(item) or (allow_runtime and _RUNTIME_ID_RE.fullmatch(item)):
            result.append(item)
    return result


def _warning_codes(value: Any) -> list:
    if not isinstance(value, (list, tuple)):
        return []
    result: list = []
    for item in value:
        if len(result) >= _MAX_WARNINGS:
            break
        if isinstance(item, str) and _WARNING_CODE_RE.fullmatch(item) and item not in result:
            result.append(item)
    return result


def _choice(value: Any, allowed: Container[str]) -> Optional[str]:
    return value if isinstance(value, str) and value in allowed else None


def _outcome_code(value: Any) -> Optional[str]:
    if isinstance(value, bool) or not isinstance(value, (str, int)):
        return None
    text = str(value).strip()
    return text if _OUTCOME_CODE_RE.fullmatch(text) else None


def _bounded_text(value: Any, limit: int) -> str:
    if not isinstance(value, str):
        return ""
    return redact_sensitive_text(value).strip()[:limit]
