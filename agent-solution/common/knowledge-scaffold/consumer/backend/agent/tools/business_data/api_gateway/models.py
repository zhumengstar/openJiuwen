# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Validated logical query context passed to the API gateway adapter."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Mapping, Tuple


@dataclass(frozen=True)
class ResolvedObjectDataResource:
    object_key: str
    resource_id: str
    provider_alias: str = ""
    primary_key: Tuple[str, ...] = ()
    field_sources: Mapping[str, str] = field(default_factory=dict)
    readable_fields: Tuple[str, ...] = ()
    requested_fields: Tuple[str, ...] = ()
    max_rows: int = 100
    required_filter_fields: Tuple[str, ...] = ()


@dataclass(frozen=True)
class ApiGatewayPlannedQuery:
    resource: str
    operation: str
    arguments: Mapping[str, Any]
    revision: str
    max_rows: int
