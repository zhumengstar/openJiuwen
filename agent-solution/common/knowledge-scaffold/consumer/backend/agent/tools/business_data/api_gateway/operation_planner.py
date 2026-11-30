# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Catalog-constrained deterministic planner for the vertical slice."""

from __future__ import annotations

import re
from typing import Any, Mapping

from jsonschema import ValidationError, validate

from .models import ApiGatewayPlannedQuery, ResolvedObjectDataResource


_TOKEN_RE = re.compile(r"[A-Za-z][A-Za-z0-9_.:-]{1,127}|(?<!\d)\d{4}(?!\d)")


class ApiGatewayPlanningError(ValueError):
    def __init__(self, code: str, message: str, *, missing: tuple[str, ...] = ()) -> None:
        super().__init__(message)
        self.code = code
        self.missing = missing


def _catalog_resource(catalog: Mapping[str, Any], resource_id: str) -> Mapping[str, Any]:
    resources = catalog.get("resources")
    if not isinstance(resources, list):
        raise ApiGatewayPlanningError("INVALID_CATALOG", "Adapter Catalog 格式无效")
    matches = [
        item
        for item in resources
        if isinstance(item, Mapping) and str(item.get("id") or "") == resource_id
    ]
    if len(matches) != 1:
        raise ApiGatewayPlanningError(
            "UNKNOWN_RESOURCE" if not matches else "RESOURCE_AMBIGUOUS",
            "Adapter Catalog 中无法精确确定 Resource '{}'".format(resource_id),
        )
    return matches[0]


def _candidate_operations(
    resource: Mapping[str, Any],
    requested_fields: tuple[str, ...],
) -> list[Mapping[str, Any]]:
    operations = resource.get("operations")
    if not isinstance(operations, list):
        raise ApiGatewayPlanningError("INVALID_CATALOG", "Catalog Operation 格式无效")
    requested = set(requested_fields)
    candidates = []
    for operation in operations:
        if not isinstance(operation, Mapping):
            continue
        outputs = operation.get("output_fields")
        if not isinstance(outputs, list):
            continue
        if requested and requested.issubset({str(item) for item in outputs}):
            candidates.append(operation)
    if not requested:
        raise ApiGatewayPlanningError(
            "OPERATION_NOT_RESOLVED",
            "用户问题未命中可查询的对象字段",
        )
    if not candidates:
        raise ApiGatewayPlanningError(
            "OPERATION_NOT_RESOLVED",
            "没有 Operation 能返回目标字段",
        )
    if len(candidates) > 1:
        raise ApiGatewayPlanningError(
            "OPERATION_AMBIGUOUS",
            "多个 Operation 都能返回目标字段",
        )
    return candidates


def _extract_arguments(
    question: str,
    schema: Mapping[str, Any],
    *,
    excluded_identifiers: set[str],
) -> dict[str, Any]:
    required = schema.get("required")
    properties = schema.get("properties")
    if not isinstance(required, list) or not isinstance(properties, Mapping):
        raise ApiGatewayPlanningError("INVALID_CATALOG", "Operation 输入 Schema 格式无效")
    tokens = _TOKEN_RE.findall(str(question or ""))
    arguments: dict[str, Any] = {}
    missing = []
    for raw_name in required:
        name = str(raw_name or "")
        definition = properties.get(name)
        if not isinstance(definition, Mapping):
            raise ApiGatewayPlanningError("INVALID_CATALOG", "Operation 必填参数没有 Schema")
        extractor = definition.get("x-extractor")
        extractor = extractor if isinstance(extractor, Mapping) else {}
        pattern = str(
            extractor.get("pattern") or definition.get("pattern") or ""
        ).strip()
        if not pattern:
            missing.append(name)
            continue
        try:
            compiled = re.compile(pattern)
        except re.error as exc:
            raise ApiGatewayPlanningError("INVALID_CATALOG", "Operation 参数正则无效") from exc
        if extractor:
            group = str(extractor.get("group") or "value").strip()
            candidates = []
            for match in compiled.finditer(str(question or "")):
                try:
                    value = match.group(group)
                except (IndexError, KeyError):
                    value = match.group(0)
                if value:
                    candidates.append(str(value))
        else:
            candidates = [token for token in tokens if compiled.fullmatch(token)]
        candidates = list(
            dict.fromkeys(
                candidate
                for candidate in candidates
                if candidate not in excluded_identifiers
            )
        )
        if len(candidates) != 1:
            missing.append(name)
            continue
        arguments[name] = candidates[0]
    if missing:
        missing_tuple = tuple(missing)
        raise ApiGatewayPlanningError(
            "MISSING_ARGUMENTS",
            "缺少或无法唯一识别查询参数: {}".format(", ".join(missing_tuple)),
            missing=missing_tuple,
        )
    try:
        validate(instance=arguments, schema=dict(schema))
    except ValidationError as exc:
        raise ApiGatewayPlanningError("VALIDATION_FAILED", "查询参数不满足 Operation Schema") from exc
    return arguments


def plan_catalog_query(
    *,
    catalog: Mapping[str, Any],
    data_resource: ResolvedObjectDataResource,
    question: str,
    consumer_max_rows: int,
) -> ApiGatewayPlannedQuery:
    revision = str(catalog.get("revision") or "").strip()
    if not revision:
        raise ApiGatewayPlanningError("INVALID_CATALOG", "Adapter Catalog 缺少 Revision")
    resource = _catalog_resource(catalog, data_resource.resource_id)
    operation = _candidate_operations(resource, data_resource.requested_fields)[0]
    operation_id = str(operation.get("id") or "").strip()
    input_schema = operation.get("input_schema")
    if not operation_id or not isinstance(input_schema, Mapping):
        raise ApiGatewayPlanningError("INVALID_CATALOG", "Catalog Operation 定义不完整")
    excluded_identifiers = set()
    identifier_groups = (
        data_resource.field_sources.keys(),
        data_resource.requested_fields,
        input_schema.get("properties", {}).keys(),
    )
    for identifiers in identifier_groups:
        for item in identifiers:
            normalized_item = str(item or "").strip()
            if normalized_item:
                excluded_identifiers.add(normalized_item)
    arguments = _extract_arguments(
        question,
        input_schema,
        excluded_identifiers=excluded_identifiers,
    )
    return ApiGatewayPlannedQuery(
        resource=data_resource.resource_id,
        operation=operation_id,
        arguments=arguments,
        revision=revision,
        max_rows=max(1, min(data_resource.max_rows, int(consumer_max_rows))),
    )
