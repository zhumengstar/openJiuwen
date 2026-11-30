# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Argument-evidence and structured consistency validation for the execute-script tool.

This module owns the argument-evidence collection/grounding helpers and the
structured-argument and structured-result consistency validators that the
execute-script tool entry point relies on.
"""

from __future__ import annotations

import json
import math
import re
import unicodedata
import uuid
from typing import Any, Dict, Iterator, List, Mapping, Optional, Sequence, Set


_REQUEST_ITEM_SPLIT_PATTERN = re.compile(r"[\r\n;；]+")
_EVIDENCE_NOISE_PATTERN = re.compile(r"[\W_]+", re.UNICODE)
_IDENTITY_FIELD_SUFFIXES = ("_id", "_no", "_code", "_name")
_IDENTITY_FIELD_NAMES = frozenset(
    {
        "code",
        "crude_name",
        "device",
        "device_name",
        "equipment",
        "equipment_name",
        "id",
        "identifier",
        "unit",
        "unit_name",
        "unit_no",
    }
)
_IDENTITY_FIELD_EXCLUSIONS = frozenset(
    {
        "batch_id",
        "batch_no",
        "record_id",
        "row_id",
    }
)


def _parse_tool_call_arguments(raw: Any) -> Optional[Dict[str, Any]]:
    if isinstance(raw, Mapping):
        return dict(raw)
    if not isinstance(raw, str) or not raw.strip():
        return None
    try:
        parsed = json.loads(raw)
    except (TypeError, ValueError):
        return None
    return dict(parsed) if isinstance(parsed, Mapping) else None


def _normalize_argument_evidence(value: Any) -> str:
    normalized = unicodedata.normalize("NFKC", str(value or "")).casefold()
    return _EVIDENCE_NOISE_PATTERN.sub("", normalized)


def _flatten_item_evidence(value: Any) -> List[str]:
    values: List[str] = []
    if isinstance(value, Mapping):
        for nested in value.values():
            values.extend(_flatten_item_evidence(nested))
    elif isinstance(value, (list, tuple)):
        for nested in value:
            values.extend(_flatten_item_evidence(nested))
    elif value is not None and not isinstance(value, bool):
        normalized = _normalize_argument_evidence(value)
        if len(normalized) >= 2:
            values.append(normalized)
    return list(dict.fromkeys(values))


def _flatten_item_field_evidence(
    value: Any,
    path: str = "",
) -> List[tuple[str, str]]:
    fields: List[tuple[str, str]] = []
    if isinstance(value, Mapping):
        for key, nested in value.items():
            child_path = "{}.{}".format(path, key) if path else str(key)
            fields.extend(_flatten_item_field_evidence(nested, child_path))
    elif isinstance(value, (list, tuple)):
        child_path = "{}[]".format(path) if path else "[]"
        for nested in value:
            fields.extend(_flatten_item_field_evidence(nested, child_path))
    elif value is not None and not isinstance(value, bool):
        normalized = _normalize_argument_evidence(value)
        if path and len(normalized) >= 2:
            fields.append((path, normalized))
    return list(dict.fromkeys(fields))


def _parse_embedded_json_container(value: Any) -> Any:
    if not isinstance(value, str):
        return value
    serialized = value.lstrip()
    if not serialized.startswith(("{", "[")):
        return value
    try:
        parsed = json.loads(serialized)
    except (json.JSONDecodeError, TypeError):
        return value
    return parsed if isinstance(parsed, (Mapping, list)) else value


def _is_identity_field(field_name: str) -> bool:
    normalized = str(field_name or "").strip().casefold()
    if not normalized or normalized in _IDENTITY_FIELD_EXCLUSIONS:
        return False
    return (
        normalized in _IDENTITY_FIELD_NAMES
        or normalized.endswith(_IDENTITY_FIELD_SUFFIXES)
        or any(marker in normalized for marker in ("编号", "名称", "设备号", "装置号"))
    )


def _identity_field_scalars(
    value: Any,
    path: str = "arguments",
) -> Iterator[tuple[str, Any]]:
    """Each scalar identity field with its value as given, embedded JSON included."""
    parsed = _parse_embedded_json_container(value)
    if isinstance(parsed, Mapping):
        for key, nested in parsed.items():
            child_path = "{}.{}".format(path, key)
            nested_parsed = _parse_embedded_json_container(nested)
            if _is_identity_field(str(key)) and not isinstance(nested_parsed, (Mapping, list, tuple)):
                yield child_path, nested_parsed
            yield from _identity_field_scalars(nested_parsed, child_path)
    elif isinstance(parsed, (list, tuple)):
        for index, nested in enumerate(parsed):
            yield from _identity_field_scalars(nested, "{}[{}]".format(path, index))


def _identity_field_evidence(
    value: Any,
    path: str = "arguments",
) -> List[tuple[str, str]]:
    fields: List[tuple[str, str]] = []
    for child_path, raw_value in _identity_field_scalars(value, path):
        normalized = _normalize_argument_evidence(raw_value)
        if normalized:
            fields.append((child_path, normalized))
    return list(dict.fromkeys(fields))


def _structured_collections(
    value: Any,
    path: str = "arguments",
) -> List[tuple[str, List[Mapping[str, Any]]]]:
    collections: List[tuple[str, List[Mapping[str, Any]]]] = []
    if isinstance(value, Mapping):
        for key, nested in value.items():
            child_path = "{}.{}".format(path, key)
            parsed = _parse_embedded_json_container(nested)
            if isinstance(parsed, list) and len(parsed) >= 2 and all(isinstance(item, Mapping) for item in parsed):
                collections.append((child_path, list(parsed)))
            else:
                collections.extend(_structured_collections(parsed, child_path))
    return collections


def _validate_structured_arguments_against_request(
    arguments: Mapping[str, Any],
    request_text: str,
    trusted_tool_evidence: str = "",
    *,
    generated_identifiers: Optional[Mapping[str, str]] = None,
    issues: Optional[List[Dict[str, str]]] = None,
    collection_anchors: Optional[Dict[str, Dict[str, int]]] = None,
    identity_values: Optional[Dict[str, str]] = None,
) -> List[str]:
    """Reject cross-item value pairing when the current request enumerates a collection.

    The check is deliberately conservative: it activates only when multiple scalar
    values from most items locate a unique request segment. It then verifies fields
    shared by the collection against each located segment. Collections built from
    internal data, or requests without item-level evidence, are ignored. Values every
    item shares do not locate segments, since a request usually states them once for all
    items; located items still verify those values against their own segments.

    ``collection_anchors`` receives, per collection path, how many items located a
    unique request segment, how many the pairing check requires, and the located
    segment positions in item order; ``identity_values`` receives each checked
    identity path with its normalized value.
    """
    full_request = _normalize_argument_evidence(request_text)
    normalized_tool_evidence = _normalize_argument_evidence(trusted_tool_evidence)
    errors: List[str] = []

    def reject(
        code: str, path: str, message: str, field_paths: Sequence[str] = (),
    ) -> None:
        errors.append(message)
        if issues is not None:
            issues.extend({"code": code, "path": field_path} for field_path in field_paths or (path,))

    evidence_records = _tool_evidence_records(trusted_tool_evidence)
    generated_values = _generated_identifier_values(arguments, generated_identifiers or {})
    for path, raw_value in generated_values.items():
        if not _is_generated_uuid4(raw_value):
            reject(
                "invalid_generated_identifier", path,
                "{} must be a generated UUID4 identifier".format(path),
            )
    for path, value in _identity_field_evidence(arguments):
        if path in generated_values:
            continue
        if identity_values is not None:
            identity_values[path] = value
        if value in full_request:
            continue
        field = path.rsplit(".", 1)[-1]
        if any(record.get(field) == value for record in evidence_records):
            continue
        reject(
            "ungrounded_identity", path,
            "{} identity value is not grounded in the current request or current tool evidence".format(
                path
            )
        )
    for path, record in _argument_records(arguments):
        supported = {
            field: value for field, value in record.items()
            if any(evidence.get(field) == value for evidence in evidence_records)
        }
        if (
            len(supported) >= 2
            and any(_is_identity_field(field) for field in supported)
            and not any(
                all(evidence.get(field) == value for field, value in supported.items())
                for evidence in evidence_records
            )
        ):
            reject("evidence_record_mismatch", path,
                   "{} combines fields from different tool-result records".format(path))
    raw_segments = [
        part.strip() for part in _REQUEST_ITEM_SPLIT_PATTERN.split(request_text) if _normalize_argument_evidence(part)
    ]
    segments = [_normalize_argument_evidence(part) for part in raw_segments]
    if len(segments) < 2:
        return errors
    for path, items in _structured_collections(arguments):
        if normalized_tool_evidence and all(
            _item_is_grounded_in_tool_evidence(item, evidence_records)
            for item in items
        ) and not any(
            sum(value in full_request for _field, value in _flatten_item_field_evidence(item)) >= 2
            for item in items
        ):
            continue
        item_fields = [_flatten_item_field_evidence(item) for item in items]
        # A value every item shares (such as a common category) is often stated once for the
        # whole collection, so it cannot show which request item a record was taken from.
        # It is left out when locating segments but still verified field by field below.
        shared_values = set.intersection(*(set(value for _field, value in fields) for fields in item_fields))
        anchored: List[tuple[int, int, List[tuple[str, str]]]] = []
        for index, fields in enumerate(item_fields):
            grounded_values = list(dict.fromkeys(
                value for _field, value in fields if value in full_request and value not in shared_values
            ))
            if len(grounded_values) < 2:
                continue
            scores = [sum(1 for value in grounded_values if value in segment) for segment in segments]
            best_score = max(scores, default=0)
            if best_score < 2:
                continue
            best_positions = [position for position, score in enumerate(scores) if score == best_score]
            if len(best_positions) == 1:
                anchored.append((index, best_positions[0], fields))

        minimum_anchor_count = max(2, (len(items) + 1) // 2)
        if collection_anchors is not None:
            collection_anchors[path] = {
                "items": len(items), "anchored": len(anchored), "required": minimum_anchor_count,
                "positions": [position for _index, position, _fields in anchored],
            }
        if len(anchored) >= minimum_anchor_count:
            field_item_counts: Dict[str, int] = {}
            field_segment_support: Set[str] = set()
            field_cross_segment_support: Dict[str, int] = {}
            field_values: Dict[str, Set[str]] = {}
            anchor_segment_positions = {position for _index, position, _fields in anchored}
            for _index, segment_position, fields in anchored:
                item_field_paths = {field for field, _value in fields}
                for field in item_field_paths:
                    field_item_counts[field] = field_item_counts.get(field, 0) + 1
                segment = segments[segment_position]
                field_segment_support.update(field for field, value in fields if value in segment)
                cross_supported_fields: Set[str] = set()
                for field, value in fields:
                    field_values.setdefault(field, set()).add(value)
                    if value in segment:
                        continue
                    if any(
                        value in segments[other_position]
                        for other_position in anchor_segment_positions
                        if other_position != segment_position
                    ):
                        cross_supported_fields.add(field)
                for field in cross_supported_fields:
                    field_cross_segment_support[field] = field_cross_segment_support.get(field, 0) + 1

            comparable_fields = set()
            for field, item_count in field_item_counts.items():
                field_has_segment_support = field in field_segment_support
                field_has_cross_segment_support = (
                    field_cross_segment_support.get(field, 0) >= 2 and len(field_values.get(field, set())) >= 2
                )
                if item_count >= 2 and (field_has_segment_support or field_has_cross_segment_support):
                    comparable_fields.add(field)
            conflicting_items: List[tuple[int, int]] = []
            conflicting_fields: Set[str] = set()
            conflicting_field_paths: List[str] = []
            for index, segment_position, fields in anchored:
                segment = segments[segment_position]
                mismatched = {field for field, value in fields if field in comparable_fields and value not in segment}
                if mismatched:
                    conflicting_items.append((index + 1, segment_position))
                    conflicting_fields.update(mismatched)
                    conflicting_field_paths.extend(
                        "{}[{}].{}".format(path, index, field) for field in sorted(mismatched)
                    )

            if conflicting_items:
                request_evidence = " | ".join(
                    "item {}: {}".format(
                        item_number,
                        raw_segments[segment_position].replace("\n", " ")[:240],
                    )
                    for item_number, segment_position in conflicting_items
                )
                reject(
                    "request_field_mismatch", path,
                    "{} item {} fields {} conflict with the corresponding "
                    "current-request items. Request evidence: {}".format(
                        path,
                        ", ".join(str(index) for index, _position in conflicting_items),
                        ", ".join(sorted(conflicting_fields)),
                        request_evidence,
                    ),
                    conflicting_field_paths,
                )
                continue

            sorted_anchors = sorted(anchored, key=lambda entry: entry[0])
            anchored_positions = [position for _index, position, _fields in sorted_anchors]
            positions_are_distinct = len(set(anchored_positions)) == len(anchored_positions)
            adjacent_positions = zip(anchored_positions, anchored_positions[1:])
            if positions_are_distinct and any(current < previous for previous, current in adjacent_positions):
                reject("request_item_order", path, "{} item order conflicts with the current request".format(path))
                continue

        item_values = [
            [value for value in _flatten_item_evidence(item) if value in full_request]
            for item in items
        ]
        evidenced: List[tuple[int, List[int]]] = []
        for index, values in enumerate(item_values):
            values = [value for value in values if value not in shared_values]
            if len(values) < 2:
                continue
            candidates = [
                segment_index
                for segment_index, segment in enumerate(segments)
                if all(value in segment for value in values)
            ]
            evidenced.append((index, candidates))

        if len(evidenced) < 2:
            continue
        matched_count = sum(1 for _index, candidates in evidenced if candidates)
        unmatched = [index + 1 for index, candidates in evidenced if not candidates]
        if unmatched and matched_count >= max(1, (len(evidenced) + 1) // 2):
            reject(
                "request_record_mismatch", path,
                "{} item {} combines values that do not co-occur in the current request".format(
                    path,
                    ", ".join(str(index) for index in unmatched),
                )
            )
            continue
        if unmatched:
            continue

        candidate_positions = {position for _index, candidates in evidenced for position in candidates}
        if len(candidate_positions) < len(evidenced):
            continue
        previous = -1
        ordered = True
        for _index, candidates in evidenced:
            next_position = next((position for position in candidates if position > previous), None)
            if next_position is None:
                ordered = False
                break
            previous = next_position
        if not ordered:
            reject("request_item_order", path, "{} item order conflicts with the current request".format(path))
    return errors


def _generated_identifier_values(
    value: Any, rules: Mapping[str, str], path: str = "arguments",
) -> Dict[str, Any]:
    if not rules:
        return {}
    parsed = _parse_embedded_json_container(value)
    rule_path = re.sub(r"\[\d+\]", "[]", path.removeprefix("arguments."))
    values = {path: parsed} if rules.get(rule_path) == "uuid4" else {}
    if isinstance(parsed, Mapping):
        for field, nested in parsed.items():
            values.update(_generated_identifier_values(nested, rules, "{}.{}".format(path, field)))
    elif isinstance(parsed, (list, tuple)):
        for index, nested in enumerate(parsed):
            values.update(_generated_identifier_values(nested, rules, "{}[{}]".format(path, index)))
    return values


def _is_generated_uuid4(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    try:
        identifier = uuid.UUID(value)
    except ValueError:
        return False
    return identifier.version == 4 and str(identifier) == value.lower()


def _argument_records(value: Any, path: str = "arguments") -> List[tuple[str, Dict[str, str]]]:
    """Keep scalar field associations within each JSON object, including embedded JSON."""
    value = _parse_embedded_json_container(value)
    records: List[tuple[str, Dict[str, str]]] = []
    if isinstance(value, Mapping):
        record = {}
        for field, nested in value.items():
            parsed = _parse_embedded_json_container(nested)
            if not isinstance(parsed, (Mapping, list, tuple)) and parsed is not None:
                record[str(field)] = _normalize_argument_evidence(parsed)
            records.extend(_argument_records(parsed, "{}.{}".format(path, field)))
        if record:
            records.append((path, record))
    elif isinstance(value, (list, tuple)):
        for index, nested in enumerate(value):
            records.extend(_argument_records(nested, "{}[{}]".format(path, index)))
    return records


def _tool_evidence_records(evidence: str) -> List[Dict[str, str]]:
    records = []
    try:
        documents = [json.loads(evidence)]
    except (ValueError, TypeError):
        documents = []
        for line in str(evidence or "").splitlines():
            try:
                documents.append(json.loads(line))
            except ValueError:
                continue
    for document in documents:
        records.extend(_successful_evidence_records(document))
    return records


def _successful_evidence_records(value: Any) -> List[Dict[str, str]]:
    """Do not promote failed rows or their nested diagnostics into evidence."""
    if _tool_payload_failed(value):
        return []
    records = []
    if isinstance(value, Mapping):
        scalars = {
            str(key): _normalize_argument_evidence(item)
            for key, item in value.items()
            if item is not None and not isinstance(item, (Mapping, list))
        }
        if scalars:
            records.append(scalars)
        for item in value.values():
            records.extend(_successful_evidence_records(item))
    elif isinstance(value, list):
        for item in value:
            records.extend(_successful_evidence_records(item))
    return records


def _tool_payload_failed(payload: Any) -> bool:
    return isinstance(payload, Mapping) and (
        any(payload.get(key) is False for key in ("ok", "success", "_success"))
        or any(bool(payload.get(key)) for key in ("error", "_error", "error_code"))
        or str(payload.get("status") or "").strip().casefold()
        in {"error", "failed", "failure", "cancelled", "timeout"}
    )


def _item_is_grounded_in_tool_evidence(
    item: Mapping[str, Any],
    evidence_records: Sequence[Mapping[str, str]],
) -> bool:
    records = _argument_records(item)
    return bool(records) and all(
        len(record) >= 2 and any(
            all(evidence.get(field) == value for field, value in record.items())
            for evidence in evidence_records
        )
        for _path, record in records
    )


def _successful_structured_tool_output(content: Any) -> Any:
    if isinstance(content, list) and all(isinstance(item, Mapping) for item in content):
        content = "\n".join(str(item.get("text") or item.get("content") or "") for item in content)
    try:
        payload = json.loads(content) if isinstance(content, str) else content
    except (TypeError, ValueError):
        return None
    if not isinstance(payload, (Mapping, list)):
        return None
    if _tool_payload_failed(payload):
        return None
    return payload


def _current_turn_business_data_evidence(
    messages: Sequence[Mapping[str, Any]],
    *,
    ontology_id: str = "",
    argument_continuation: Any = None,
) -> str:
    """Collect successful data/script results only after the latest user request.

    Script evidence requires a preceding execute_script call with the same call ID
    and selected package. Assistant prose and uncorrelated tool messages do not count.
    """
    latest_user_index = next((
        index for index in range(len(messages) - 1, -1, -1)
        if str(messages[index].get("role") or "").lower() == "user"
    ), -1)
    if latest_user_index < 0:
        return ""
    script_calls: Dict[str, Mapping[str, Any]] = {}
    rerun_calls: Dict[str, str] = {}
    evidence: List[str] = []
    for message in messages[latest_user_index + 1:]:
        role = str(message.get("role") or "").lower()
        if role == "assistant":
            for call in message.get("tool_calls") or []:
                if not isinstance(call, Mapping):
                    continue
                function = call.get("function") or call
                if isinstance(function, Mapping) and function.get("name") == "rerun_script":
                    rerun_args = _parse_tool_call_arguments(function.get("arguments")) or {}
                    rerun_calls[str(call.get("id") or "")] = str(rerun_args.get("execution_ref") or "")
                    continue
                if not isinstance(function, Mapping) or function.get("name") != "execute_script":
                    continue
                arguments = _parse_tool_call_arguments(function.get("arguments"))
                call_id = str(call.get("id") or "")
                if call_id and arguments and arguments.get("operation_key"):
                    script_calls[call_id] = arguments
            continue
        if role != "tool":
            continue
        tool_name = str(message.get("name") or message.get("tool_name") or "")
        if tool_name == "rerun_script":
            call_id = str(message.get("tool_call_id") or "")
            ref = rerun_calls.pop(call_id, None)
            recorder = getattr(argument_continuation, "recorder", argument_continuation)
            if ref and recorder is not None and recorder.snapshot()["scope"].get("ontology_id") == ontology_id:
                verified = recorder.rerun_result_evidence(call_id, ref)
                if verified is not None:
                    evidence.append(verified)
            continue
        if tool_name == "execute_script":
            call = script_calls.pop(str(message.get("tool_call_id") or ""), None)
            if call is None or not ontology_id or call.get("ontology_id") != ontology_id:
                continue
        elif tool_name != "business_data_search":
            continue
        if message.get("is_error") is True or str(message.get("status") or "").lower() in {"error", "failed"}:
            continue
        payload = _successful_structured_tool_output(message.get("content"))
        if payload is not None:
            evidence.append(json.dumps(payload, ensure_ascii=False))
    return "\n".join(evidence)


def _latest_user_request(messages: Sequence[Mapping[str, Any]]) -> str:
    for message in reversed(messages):
        if str(message.get("role") or "").lower() != "user":
            continue
        content = message.get("content")
        if isinstance(content, str):
            return content
        if isinstance(content, list):
            parts = [
                str(item.get("text") or "")
                for item in content
                if isinstance(item, Mapping) and item.get("type") in {None, "text"}
            ]
            return "\n".join(part for part in parts if part)
    return ""


_BUSINESS_SUMMARY_INCONSISTENT = "Error: BUSINESS_SUMMARY_INCONSISTENT"


def _finite_number(value: Any) -> Optional[float]:
    if isinstance(value, bool):
        return None
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return number if math.isfinite(number) else None


def _monthly_adjustments(payload: Mapping[str, Any]) -> Optional[Dict[str, float]]:
    """Tons per monthly unit that the package explains in ``adjustment_ledger``; None if malformed."""
    ledger = payload.get("adjustment_ledger")
    if ledger is None:
        return {}
    if not isinstance(ledger, list):
        return None
    adjustments: Dict[str, float] = {}
    for entry in ledger:
        if not isinstance(entry, Mapping) or not entry.get("unit") or not str(entry.get("reason") or "").strip():
            return None
        tons = _finite_number(entry.get("tons"))
        if tons is None:
            return None
        unit = str(entry["unit"])
        adjustments[unit] = adjustments.get(unit, 0.0) + tons
    return adjustments


def _validate_structured_result_consistency(content: str) -> Optional[str]:
    """Guard a monthly summary against silent drift from its per-batch values.

    Only summary entries whose package result declares ``batch_basis_field`` are
    compared: the package knows which per-batch field each monthly total sums, and
    bases may legitimately differ between units. A difference must be explained by
    an ``adjustment_ledger`` entry for the same monthly unit. Undeclared entries are
    skipped, as are entries whose declared field is missing from any returned batch;
    a declared value that is not a finite number is an inconsistency.
    """
    try:
        payload = json.loads(str(content or "").strip())
    except (TypeError, json.JSONDecodeError):
        return None
    if not isinstance(payload, Mapping):
        return None
    batches = payload.get("batches")
    monthly = payload.get("monthly_unit_load")
    if not isinstance(batches, list) or not isinstance(monthly, Mapping):
        return None
    units = monthly.get("units")
    if not isinstance(units, Mapping):
        return None
    adjustments = _monthly_adjustments(payload)
    if adjustments is None:
        return _BUSINESS_SUMMARY_INCONSISTENT
    for unit_name, status in units.items():
        if not isinstance(status, Mapping) or status.get("monthly_input_tons") is None:
            continue
        basis_field = status.get("batch_basis_field")
        if not isinstance(basis_field, str) or not basis_field.strip():
            continue
        if any(not isinstance(batch, Mapping) or batch.get(basis_field) is None for batch in batches):
            continue
        values = [_finite_number(batch[basis_field]) for batch in batches]
        actual = _finite_number(status.get("monthly_input_tons"))
        if actual is None or any(value is None for value in values):
            return _BUSINESS_SUMMARY_INCONSISTENT
        expected = sum(values) + adjustments.get(str(unit_name), 0.0)
        if abs(expected - actual) > 0.01:
            return _BUSINESS_SUMMARY_INCONSISTENT
    return None
