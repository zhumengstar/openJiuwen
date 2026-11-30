# coding: utf-8

"""单实例装配基线逐字比对（Feat-Func-037b §4.3.2，用例 T23、T25）。

抽取「单实例装配」这一步的零影响判据：`single_instance_baseline.json` 是**抽取之前**
录下的可观察面快照（采集代码见 `capture_single_instance_baseline.py`）。本用例在
每次运行重取同一组可观察面并逐字比较——抽取后任何一项变了，这里立刻转红，
判据不回读实现：期望值全部来自夹具。

夹具只在「抽取完成且全量单测绿」之后由人显式重采；测试自身永不写夹具。
"""
from __future__ import annotations

import inspect
import json

import pytest

pytest.importorskip("a2a")
pytest.importorskip("sse_starlette")
pytest.importorskip("grpc")

from agent_runtime.bootstrap.a2a_app import create_a2a_app  # noqa: E402
from agent_runtime.tests.capture_single_instance_baseline import (  # noqa: E402
    FIXTURE,
)


def test_t25_create_a2a_app_signature_unchanged() -> None:
    """T25：`create_a2a_app` 37 个形参（1 位置加 36 关键字），名字与默认值与基线相同。

    37 = 抽取前的 35 个，加迭代 4 合并进来的 `guardrail_audit_sink`（Feat-DFX-003b）与
    `response_metadata_provider`（Feat-Func-001b）；基线在合并前、抽取前的树上重采。
    """
    frozen = json.loads(FIXTURE.read_text(encoding="utf-8"))
    parameters = inspect.signature(create_a2a_app).parameters
    live = {
        "count": len(parameters),
        "params": [
            {
                "name": param.name,
                "kind": str(param.kind).split(".")[-1],
                "default": None
                if param.default is inspect.Parameter.empty
                else repr(param.default),
            }
            for param in parameters.values()
        ],
    }
    assert live == frozen["signature"]
    kinds = {p["kind"] for p in live["params"]}
    assert kinds == {"POSITIONAL_OR_KEYWORD", "KEYWORD_ONLY"}
    assert sum(1 for p in live["params"] if p["kind"] == "POSITIONAL_OR_KEYWORD") == 1
    assert sum(1 for p in live["params"] if p["kind"] == "KEYWORD_ONLY") == 36
