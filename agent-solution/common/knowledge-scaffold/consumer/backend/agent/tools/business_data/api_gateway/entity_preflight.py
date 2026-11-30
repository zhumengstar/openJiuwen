# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Deterministic object/field consistency checks for API Gateway queries."""

from __future__ import annotations

import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Optional, Tuple

from ontology.ontology_catalog import (
    ObjectReferenceResolution,
    find_field_alias_matches,
    resolve_object_reference_result,
)

from .mapping_resolver import (
    ObjectDataResourceError,
    list_object_data_mapping_keys,
    resolve_object_data_resource,
)


@dataclass(frozen=True)
class ApiGatewayEntityPreflightResult:
    requested_entity: str
    resolved_entity: str
    requested_fields: Tuple[str, ...] = ()
    resolution: Optional[ObjectReferenceResolution] = None
    corrected: bool = False


class ApiGatewayEntityPreflightError(ValueError):
    def __init__(
        self,
        code: str,
        message: str,
        *,
        requested_entity: str,
        requested_fields: Tuple[str, ...] = (),
        candidates: Tuple[str, ...] = (),
    ) -> None:
        super().__init__(message)
        self.code = code
        self.requested_entity = requested_entity
        self.requested_fields = requested_fields
        self.candidates = candidates


def preflight_api_gateway_entity(
    *,
    ontology_dir: Path,
    requested_entity: str,
    query: str,
    resolved_entity: str,
    resolution: Optional[ObjectReferenceResolution],
) -> ApiGatewayEntityPreflightResult:
    """Ensure the selected object can provide fields named by the question.

    The model may select a valid ontology object that is semantically wrong for
    the requested field. This check never guesses from Catalog resources: it
    only uses the ontology's own object field definitions and data mappings.
    A correction is made only when exactly one other object is compatible.
    """
    requested = str(requested_entity or "").strip()
    current_key = str(resolved_entity or requested).strip()
    current = _resolve_resource(
        ontology_dir=ontology_dir,
        object_key=current_key,
        query=query,
        resolution=resolution,
    )
    if current is None:
        return ApiGatewayEntityPreflightResult(
            requested_entity=requested,
            resolved_entity=current_key,
            resolution=resolution,
        )
    current_resource, current_resolution = current
    if current_resource.requested_fields:
        return ApiGatewayEntityPreflightResult(
            requested_entity=requested,
            resolved_entity=current_key,
            requested_fields=current_resource.requested_fields,
            resolution=current_resolution,
        )

    # If the selected object has no field match, look for a unique object whose
    # own field definition matches the user's query. Do not auto-correct when
    # there is no field signal or when more than one object matches.
    candidates: list[tuple[str, Any, Optional[ObjectReferenceResolution]]] = []
    for object_key in list_object_data_mapping_keys(ontology_dir):
        if object_key == current_key:
            continue
        candidate = _resolve_resource(
            ontology_dir=ontology_dir,
            object_key=object_key,
            query=query,
            resolution=None,
        )
        if candidate is None:
            continue
        resource, candidate_resolution = candidate
        if resource.requested_fields:
            candidates.append((object_key, resource, candidate_resolution))

    if len(candidates) == 1:
        object_key, resource, candidate_resolution = candidates[0]
        return ApiGatewayEntityPreflightResult(
            requested_entity=requested,
            resolved_entity=object_key,
            requested_fields=resource.requested_fields,
            resolution=candidate_resolution,
            corrected=True,
        )
    if len(candidates) > 1:
        names = tuple(sorted({item[0] for item in candidates}))
        raise ApiGatewayEntityPreflightError(
            "ENTITY_AMBIGUOUS",
            "目标字段对应多个可查询对象，无法自动确定",
            requested_entity=requested,
            candidates=names,
        )
    raise ApiGatewayEntityPreflightError(
        "ENTITY_FIELD_MISMATCH",
        "对象“{}”不包含用户问题中的可查询目标字段".format(current_key),
        requested_entity=requested,
        requested_fields=(),
    )


def build_entity_preflight_error(
    error: ApiGatewayEntityPreflightError,
) -> str:
    payload: dict[str, Any] = {
        "success": False,
        "status": "error",
        "provider": "api_gateway",
        "error_code": error.code,
        "message": str(error),
        "retryable": False,
        "entity": error.requested_entity,
    }
    if error.requested_fields:
        payload["requested_fields"] = list(error.requested_fields)
    if error.candidates:
        payload["candidates"] = list(error.candidates)
    return json.dumps(payload, ensure_ascii=False)


def _resolve_resource(
    *,
    ontology_dir: Path,
    object_key: str,
    query: str,
    resolution: Optional[ObjectReferenceResolution],
) -> Optional[tuple[Any, Optional[ObjectReferenceResolution]]]:
    object_resolution = resolution
    if object_resolution is None:
        reference = resolve_object_reference_result(ontology_dir, object_key)
        if reference.resolution is not None:
            object_resolution = reference.resolution
    field_aliases = ()
    if object_resolution is not None:
        field_aliases = find_field_alias_matches(object_resolution.path, query)
    try:
        resource = resolve_object_data_resource(
            ontology_dir=ontology_dir,
            object_key=object_key,
            field_alias_mappings=field_aliases,
            query=query,
        )
    except ObjectDataResourceError:
        return None
    return resource, object_resolution
