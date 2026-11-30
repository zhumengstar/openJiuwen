# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Resolve one canonical ontology Object to its standard Provider resource."""

from __future__ import annotations

from pathlib import Path
import re
import json
from typing import Any, Mapping, Tuple

from ontology.ontology_catalog import (
    ObjectDataMappingStatus,
    find_exact_object_data_mapping_result,
)

from .models import ResolvedObjectDataResource


def list_object_data_mapping_keys(ontology_dir: Path) -> Tuple[str, ...]:
    """Return object keys declared by the standard data-mapping file."""
    path = Path(ontology_dir).resolve() / "mappings" / "object-data-mappings.json"
    try:
        payload = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError):
        return ()
    objects = payload.get("objects") if isinstance(payload, Mapping) else None
    keys: list[str] = []
    if isinstance(objects, Mapping):
        keys = [str(key or "").strip() for key in objects]
    elif isinstance(objects, list):
        for item in objects:
            if not isinstance(item, Mapping):
                continue
            key = str(item.get("object_key") or item.get("key") or "").strip()
            if key:
                keys.append(key)
    else:
        key = str((payload or {}).get("object_key") or "").strip() if isinstance(payload, Mapping) else ""
        if key:
            keys.append(key)
    return tuple(dict.fromkeys(key for key in keys if key))


class ObjectDataResourceError(ValueError):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


def _positive_int(value: Any, default: int) -> int:
    if isinstance(value, bool):
        return default
    try:
        resolved = int(value)
    except (TypeError, ValueError):
        return default
    return resolved if resolved > 0 else default


def resolve_object_data_resource(
    *,
    ontology_dir: Path,
    object_key: str,
    field_alias_mappings: Tuple[Tuple[str, str], ...],
    query: str = "",
) -> ResolvedObjectDataResource:
    result = find_exact_object_data_mapping_result(ontology_dir, object_key)
    if result.status == ObjectDataMappingStatus.INVALID:
        raise ObjectDataResourceError(
            "INVALID_OBJECT_DATA_MAPPING",
            str(result.error or "对象数据 Mapping 无效").removeprefix("Error: "),
        )
    if result.status != ObjectDataMappingStatus.FOUND:
        raise ObjectDataResourceError(
            "OBJECT_DATA_MAPPING_MISSING",
            "对象 '{}' 未配置数据 Mapping".format(object_key),
        )
    mapping = result.mapping or {}
    resource_id = str(mapping.get("resource") or "").strip()
    if not resource_id:
        raise ObjectDataResourceError(
            "MAPPING_RESOURCE_MISSING",
            "对象 '{}' 的数据 Mapping 未声明 resource".format(object_key),
        )
    raw_fields = mapping.get("fields")
    if not isinstance(raw_fields, Mapping):
        raise ObjectDataResourceError(
            "INVALID_OBJECT_DATA_MAPPING",
            "对象 '{}' 的 fields 格式无效".format(object_key),
        )
    field_sources: dict[str, str] = {}
    readable_fields: list[str] = []
    for raw_key, raw_definition in raw_fields.items():
        field_key = str(raw_key or "").strip()
        if not field_key or not isinstance(raw_definition, Mapping):
            continue
        source = str(raw_definition.get("source") or "").strip()
        if not source:
            continue
        field_sources[field_key] = source
        if raw_definition.get("readable") is not False:
            readable_fields.append(field_key)
    requested = []
    for _display_name, raw_field_key in field_alias_mappings:
        field_key = str(raw_field_key or "").strip()
        if field_key and field_key not in requested:
            requested.append(field_key)
    normalized_query = str(query or "").strip()
    for field_key in field_sources:
        if (
            field_key not in requested
            and _query_contains_field_key(normalized_query, field_key)
        ):
            requested.append(field_key)
    unknown = [field for field in requested if field not in field_sources]
    if unknown:
        raise ObjectDataResourceError(
            "FIELD_NOT_FOUND",
            "对象 Mapping 中不存在目标字段: {}".format(", ".join(unknown)),
        )
    unreadable = [field for field in requested if field not in readable_fields]
    if unreadable:
        raise ObjectDataResourceError(
            "FIELD_NOT_READABLE",
            "目标字段不可读取: {}".format(", ".join(unreadable)),
        )
    primary_key = tuple(
        str(item or "").strip()
        for item in (mapping.get("primary_key") or [])
        if str(item or "").strip()
    )
    policy = mapping.get("policy") if isinstance(mapping.get("policy"), Mapping) else {}
    required_filters = tuple(
        str(item or "").strip()
        for item in (policy.get("require_user_filter") or [])
        if str(item or "").strip()
    )
    return ResolvedObjectDataResource(
        object_key=object_key,
        resource_id=resource_id,
        provider_alias=str(mapping.get("provider_alias") or "").strip(),
        primary_key=primary_key,
        field_sources=field_sources,
        readable_fields=tuple(readable_fields),
        requested_fields=tuple(requested),
        max_rows=_positive_int(policy.get("max_rows"), 100),
        required_filter_fields=required_filters,
    )


def _query_contains_field_key(query: str, field_key: str) -> bool:
    if not query or not field_key:
        return False
    if re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", field_key):
        return re.search(
            r"(?<![A-Za-z0-9_]){}(?![A-Za-z0-9_])".format(
                re.escape(field_key)
            ),
            query,
        ) is not None
    return field_key in query
