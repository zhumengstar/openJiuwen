# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

import json

import pytest

from agent.tools.business_data.api_gateway import (
    ApiGatewayPlanningError,
    plan_catalog_query,
    resolve_object_data_resource,
)


def _write_object_and_mapping(tmp_path):
    objects = tmp_path / "objects"
    mappings = tmp_path / "mappings"
    objects.mkdir()
    mappings.mkdir()
    object_path = objects / "配线信息.md"
    object_path.write_text(
        "\n".join(
            [
                "---",
                "resource: object",
                "key: 配线信息",
                "title: 10kV配线/馈线",
                "aliases:",
                "  - 配线",
                "---",
                "",
                "| 字段 key | 中文名 | 类型 |",
                "| --- | --- | --- |",
                "| feeder_id | 配线ID | string |",
                "| max_load | 年最大负荷 | number |",
            ]
        ),
        encoding="utf-8",
    )
    (mappings / "object-data-mappings.json").write_text(
        json.dumps(
            {
                "schema_version": "0.1",
                "default_provider_alias": "pkg",
                "objects": {
                    "配线信息": {
                        "provider_alias": "pkg",
                        "resource": "配线信息",
                        "primary_key": ["feeder_id"],
                        "fields": {
                            "feeder_id": {
                                "source": "feeder_id",
                                "type": "string",
                                "required": True,
                                "readable": True,
                            },
                            "max_load": {
                                "source": "max_load",
                                "type": "number",
                                "readable": True,
                            },
                        },
                        "policy": {"read_only": True, "max_rows": 100},
                    }
                },
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    return object_path


def _catalog():
    return {
        "protocol_version": "1.0",
        "profile": "workspace_demo",
        "revision": "revision_001",
        "resources": [
            {
                "id": "配线信息",
                "operations": [
                    {
                        "id": "query_detail",
                        "input_schema": {
                            "type": "object",
                            "required": ["feeder_id"],
                            "properties": {
                                "feeder_id": {
                                    "type": "string",
                                    "pattern": "^[A-Za-z][A-Za-z0-9_-]{1,63}$",
                                    "x-extractor": {
                                        "pattern": "(?<![A-Za-z0-9_])(?P<value>line_[A-Za-z0-9-]+)(?![A-Za-z0-9_])",
                                        "group": "value",
                                    },
                                }
                            },
                        },
                        "output_fields": ["feeder_id"],
                    },
                    {
                        "id": "query_annual_max",
                        "input_schema": {
                            "type": "object",
                            "additionalProperties": False,
                            "required": ["feeder_id", "period"],
                            "properties": {
                                "feeder_id": {
                                    "type": "string",
                                    "pattern": "^[A-Za-z][A-Za-z0-9_-]{1,63}$",
                                    "x-extractor": {
                                        "pattern": "(?<![A-Za-z0-9_])(?P<value>line_[A-Za-z0-9-]+)(?![A-Za-z0-9_])",
                                        "group": "value",
                                    },
                                },
                                "period": {"type": "string", "pattern": "^[0-9]{4}$"},
                            },
                        },
                        "output_fields": ["feeder_id", "max_load"],
                    },
                ],
            }
        ],
    }


def test_mapping_resource_and_catalog_plan_are_resolved_exactly(tmp_path):
    _write_object_and_mapping(tmp_path)
    resource = resolve_object_data_resource(
        ontology_dir=tmp_path,
        object_key="配线信息",
        field_alias_mappings=(("年最大负荷", "max_load"),),
    )
    planned = plan_catalog_query(
        catalog=_catalog(),
        data_resource=resource,
        question="查询配线 line_0001 在 2026 年的年最大负荷",
        consumer_max_rows=10,
    )
    assert resource.resource_id == "配线信息"
    assert resource.requested_fields == ("max_load",)
    assert planned.operation == "query_annual_max"
    assert planned.arguments == {"feeder_id": "line_0001", "period": "2026"}
    assert planned.max_rows == 10


def test_planner_fails_closed_for_unknown_resource_or_missing_period(tmp_path):
    _write_object_and_mapping(tmp_path)
    resource = resolve_object_data_resource(
        ontology_dir=tmp_path,
        object_key="配线信息",
        field_alias_mappings=(("年最大负荷", "max_load"),),
    )
    with pytest.raises(ApiGatewayPlanningError, match="无法精确确定") as unknown:
        plan_catalog_query(
            catalog={**_catalog(), "resources": []},
            data_resource=resource,
            question="查询配线 line_0001 在 2026 年的年最大负荷",
            consumer_max_rows=10,
        )
    assert unknown.value.code == "UNKNOWN_RESOURCE"
    with pytest.raises(ApiGatewayPlanningError, match="缺少或无法唯一识别") as missing:
        plan_catalog_query(
            catalog=_catalog(),
            data_resource=resource,
            question="查询配线 line_0001 的年最大负荷",
            consumer_max_rows=10,
        )
    assert missing.value.code == "MISSING_ARGUMENTS"
    assert missing.value.missing == ("period",)


def test_planner_does_not_treat_logical_field_key_as_identifier(tmp_path):
    _write_object_and_mapping(tmp_path)
    resource = resolve_object_data_resource(
        ontology_dir=tmp_path,
        object_key="配线信息",
        field_alias_mappings=(),
        query="查询 max_load",
    )
    planned = plan_catalog_query(
        catalog=_catalog(),
        data_resource=resource,
        question="查询配线 line_0001 在 2026 年的 max_load",
        consumer_max_rows=10,
    )
    assert resource.requested_fields == ("max_load",)
    assert planned.arguments == {"feeder_id": "line_0001", "period": "2026"}
