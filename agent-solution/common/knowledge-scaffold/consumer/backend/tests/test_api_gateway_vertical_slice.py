# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

import asyncio
import json
from types import SimpleNamespace

import requests

from agent.tools.base import ToolContext
from agent.tools.business_data.resolver import ResolvedBusinessDataSource
from agent.tools.business_data_search import BusinessDataSearchTool


class _Response:
    status_code = 200
    text = ""
    content = b"{}"

    def __init__(self, payload):
        self._payload = payload

    def json(self):
        return self._payload


def _write_package(tmp_path):
    objects = tmp_path / "objects"
    mappings = tmp_path / "mappings"
    objects.mkdir()
    mappings.mkdir()
    (objects / "index.md").write_text(
        "---\nresource: object_index\nkey: objects\ntitle: 对象目录\n---\n\n"
        "| key | title |\n| --- | --- |\n| 配线信息 | 10kV配线/馈线 |\n",
        encoding="utf-8",
    )
    (objects / "配线信息.md").write_text(
        "---\nresource: object\nkey: 配线信息\ntitle: 10kV配线/馈线\n"
        "aliases:\n  - 配线\n  - 馈线\n---\n\n"
        "# 字段\n\n"
        "| 字段 key | 中文名 | 类型 | 必填 | 业务说明 | 别名 |\n"
        "| --- | --- | --- | --- | --- | --- |\n"
        "| feeder_id | 配线ID | string | 是 | 配线唯一标识 | |\n"
        "| max_load | 年最大负荷 | number | 否 | 单位MW | |\n",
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
                        "policy": {"read_only": True, "max_rows": 10},
                    }
                },
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )


def test_vertical_slice_resolves_object_mapping_catalog_and_standard_result(tmp_path, monkeypatch):
    _write_package(tmp_path)
    ontology = SimpleNamespace(ontology_dir=str(tmp_path))
    monkeypatch.setattr(
        "agent.tools.business_data_search.get_ontology_manifest",
        lambda *args, **kwargs: (ontology, None),
    )
    monkeypatch.setattr(
        "agent.tools.business_data_search.resolve_business_data_source",
        lambda **kwargs: ResolvedBusinessDataSource(
            ontology_id=kwargs["ontology_id"],
            provider="api_gateway",
            config={
                "url": "https://adapter.example.net",
                "token": "your-api-key-here",
                "profile": "workspace_demo",
                "timeout_seconds": 30,
                "max_retries": 1,
                "max_result_rows": 10,
                "catalog_ttl_seconds": 60,
            },
        ),
    )
    captured_query = {}

    def fake_get(_session, url, **kwargs):
        assert url == "https://adapter.example.net/v1/catalog"
        return _Response(
            {
                "protocol_version": "1.0",
                "profile": "workspace_demo",
                "revision": "revision_001",
                "resources": [
                    {
                        "id": "配线信息",
                        "operations": [
                            {
                                "id": "query_annual_max",
                                "input_schema": {
                                    "type": "object",
                                    "additionalProperties": False,
                                    "required": ["feeder_id", "period"],
                                    "properties": {
                                        "feeder_id": {
                                            "type": "string",
                                            "pattern": (
                                                "^[A-Za-z][A-Za-z0-9_-]{1,63}$"
                                            ),
                                            "x-extractor": {
                                                "pattern": (
                                                    "(?<![A-Za-z0-9_])"
                                                    "(?P<value>line_[A-Za-z0-9-]+)"
                                                    "(?![A-Za-z0-9_])"
                                                ),
                                                "group": "value",
                                            },
                                        },
                                        "period": {"type": "string", "pattern": "^[0-9]{4}$"},
                                    },
                                },
                                "output_fields": ["feeder_id", "max_load"],
                            }
                        ],
                    }
                ],
            }
        )

    def fake_post(_session, url, **kwargs):
        assert url == "https://adapter.example.net/v1/query"
        captured_query.update(kwargs["json"])
        return _Response(
            {
                "protocol_version": "1.0",
                "request_id": kwargs["json"]["request_id"],
                "status": "succeeded",
                "data": {
                    "schema": [
                        {"name": "feeder_id", "type": "string"},
                        {"name": "max_load", "type": "decimal", "unit": "MW"},
                        {"name": "unrequested_field", "type": "string"},
                    ],
                    "rows": [
                        {
                            "feeder_id": "line_0001",
                            "max_load": 12.6,
                            "unrequested_field": "must-not-reach-consumer",
                        }
                    ],
                },
                "metadata": {"row_count": 1, "config_revision": "revision_001"},
                "error": None,
            }
        )

    monkeypatch.setattr(requests.Session, "get", fake_get)
    monkeypatch.setattr(requests.Session, "post", fake_post)
    progress = []
    context = ToolContext(
        memory_manager=None,
        messages=[
            {
                "role": "user",
                "content": "查询配线 line_0001 在 2026 年的年最大负荷",
            }
        ],
        run_id="run_demo",
        session_id="session_demo",
        turn_id=1,
        # The tool never inspects the agent config; a sentinel keeps this slice
        # independent from the application's full config defaults.
        agent_config=None,
        caller="main",
        workspace_id="demo-workspace",
        agent_iteration=1,
        model_profile_id="model_demo",
        selected_ontology_id="demo-ontology",
        selected_ontology_version="",
        observer=None,
    )
    outcome = asyncio.run(
        BusinessDataSearchTool().aexecute(
            args={
                "ontology_id": "demo-ontology",
                "entity": "配线",
                "query": "查询配线 line_0001 的 max_load",
            },
            context=context,
            tool_call_id="call_demo",
            event_emitter=progress.append,
        )
    )

    payload = json.loads(outcome.content)
    assert payload["entity"] == "配线信息"
    assert payload["resource"] == "配线信息"
    assert payload["operation"] == "query_annual_max"
    assert payload["data"]["rows"] == [{"feeder_id": "line_0001", "max_load": 12.6}]
    assert captured_query["resource"] == "配线信息"
    assert captured_query["arguments"] == {"feeder_id": "line_0001", "period": "2026"}
    assert "DEVICE_ID" not in json.dumps(captured_query, ensure_ascii=False)
    final_progress = next(item for item in progress if item["type"] == "final")
    assert json.loads(final_progress["content"])["data"]["rows"] == [
        {"feeder_id": "line_0001", "max_load": 12.6}
    ]
    plan_progress = next(
        item for item in progress if item.get("stage") == "provider_plan"
    )
    assert plan_progress["resource"] == "配线信息"
    assert plan_progress["operation"] == "query_annual_max"
    assert plan_progress["argument_names"] == ["feeder_id", "period"]
    assert "line_0001" not in plan_progress["content"]
    assert "2026" not in plan_progress["content"]
