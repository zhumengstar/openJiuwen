# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

import json

import pytest

from agent.tools.business_data.api_gateway.entity_preflight import (
    ApiGatewayEntityPreflightError,
    preflight_api_gateway_entity,
)
from ontology.ontology_catalog import resolve_object_reference_result


def _write_package(tmp_path, *, ambiguous=False):
    objects = tmp_path / "objects"
    mappings = tmp_path / "mappings"
    objects.mkdir()
    mappings.mkdir()
    (objects / "index.md").write_text(
        "| object key | title | alias |\n| --- | --- | --- |\n"
        "| 配线信息 | 10kV配线/馈线 | 配线 |\n"
        "| 运行数据 | 馈线运行数据 | 运行数据 |\n"
        + ("| 备用配线 | 备用配线 | 备用 |\n" if ambiguous else ""),
        encoding="utf-8",
    )
    (objects / "配线信息.md").write_text(
        "---\nresource: object\nkey: 配线信息\ntitle: 10kV配线/馈线\naliases:\n  - 配线\n---\n\n"
        "# 字段\n\n| 字段 key | 中文名 | 别名 |\n| --- | --- | --- |\n"
        "| feeder_id | 配线ID | |\n| max_load | 年最大负荷 | |\n",
        encoding="utf-8",
    )
    (objects / "运行数据.md").write_text(
        "---\nresource: object\nkey: 运行数据\ntitle: 馈线运行数据\naliases:\n  - 运行数据\n---\n\n"
        "# 字段\n\n| 字段 key | 中文名 | 别名 |\n| --- | --- | --- |\n"
        "| feeder_id | 所属配线ID | |\n| max_current | 近两年最大电流 | |\n",
        encoding="utf-8",
    )
    if ambiguous:
        (objects / "备用配线.md").write_text(
            "---\nresource: object\nkey: 备用配线\ntitle: 备用配线\naliases:\n  - 备用\n---\n\n"
            "# 字段\n\n| 字段 key | 中文名 | 别名 |\n| --- | --- | --- |\n"
            "| max_load | 年最大负荷 | |\n",
            encoding="utf-8",
        )
    mapping = {
        "schema_version": "0.1",
        "objects": {
            "配线信息": {
                "resource": "配线信息",
                "primary_key": ["feeder_id"],
                "fields": {
                    "feeder_id": {"source": "feeder_id", "readable": True},
                    "max_load": {"source": "max_load", "readable": True},
                },
            },
            "运行数据": {
                "resource": "运行数据",
                "primary_key": ["feeder_id"],
                "fields": {
                    "feeder_id": {"source": "feeder_id", "readable": True},
                    "max_current": {"source": "max_current", "readable": True},
                },
            },
        },
    }
    if ambiguous:
        mapping["objects"]["备用配线"] = {
            "resource": "备用配线",
            "primary_key": ["max_load"],
            "fields": {"max_load": {"source": "max_load", "readable": True}},
        }
    (mappings / "object-data-mappings.json").write_text(
        json.dumps(mapping, ensure_ascii=False),
        encoding="utf-8",
    )


def test_api_gateway_preflight_corrects_wrong_object_using_target_field(tmp_path):
    _write_package(tmp_path)
    reference = resolve_object_reference_result(tmp_path, "运行数据")
    result = preflight_api_gateway_entity(
        ontology_dir=tmp_path,
        requested_entity="运行数据",
        resolved_entity="运行数据",
        resolution=reference.resolution,
        query="查询配线 02DKX-16695 在 2025 年的年最大负荷",
    )

    assert result.corrected is True
    assert result.requested_entity == "运行数据"
    assert result.resolved_entity == "配线信息"
    assert result.requested_fields == ("max_load",)


def test_api_gateway_preflight_blocks_ambiguous_field_object(tmp_path):
    _write_package(tmp_path, ambiguous=True)
    reference = resolve_object_reference_result(tmp_path, "运行数据")
    with pytest.raises(ApiGatewayEntityPreflightError) as failure:
        preflight_api_gateway_entity(
            ontology_dir=tmp_path,
            requested_entity="运行数据",
            resolved_entity="运行数据",
            resolution=reference.resolution,
            query="查询年最大负荷",
        )

    assert failure.value.code == "ENTITY_AMBIGUOUS"
    assert failure.value.candidates == ("备用配线", "配线信息")
