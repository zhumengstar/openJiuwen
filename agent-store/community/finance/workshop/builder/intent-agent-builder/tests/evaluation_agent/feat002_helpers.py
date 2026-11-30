"""FEAT-002 契约测试公共构造：测试集/清单材料与任务输入。"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any


def make_sample(
    sample_id: str,
    query: str,
    expected: list[str],
    context: list[dict[str, str]] | None = None,
) -> dict[str, Any]:
    sample: dict[str, Any] = {
        "sample_id": sample_id,
        "query": query,
        "expected_intents": expected,
    }
    if context:
        sample["context"] = context
    return sample


def write_testset(
    workspace: Path,
    name: str,
    samples: list[dict[str, Any]],
    *,
    testset_id: str | None = None,
    version: str | None = "v1",
) -> str:
    """写入测试集材料，返回工作区相对路径。"""
    document: dict[str, Any] = {"samples": samples}
    if testset_id is not None:
        document["testset_id"] = testset_id
    if version is not None:
        document["version"] = version
    path = workspace / "testsets" / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(document, ensure_ascii=False), encoding="utf-8")
    return f"testsets/{name}"


def write_catalog(workspace: Path, *, name: str = "catalog.json") -> str:
    """写入标准 Intent 清单材料，返回工作区相对路径。"""
    document = {
        "version": "c1",
        "intents": [
            {"name": "账单查询", "description": "查询账单"},
            {"name": "转账", "description": "转账汇款"},
            {"name": "余额查询", "description": "查询余额"},
        ],
    }
    path = workspace / "requirements" / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(document, ensure_ascii=False), encoding="utf-8")
    return f"requirements/{name}"


def make_task_input(
    endpoint: str,
    testset_locators: list[str],
    catalog_locator: str | None,
    *,
    agents: list[dict[str, Any]] | None = None,
    acceptance_rules: dict[str, Any] | None = None,
    switches: dict[str, Any] | None = None,
    constraints: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """构造 Orchestrator 转交的评测任务输入。"""
    task: dict[str, Any] = {
        "agents": agents
        if agents is not None
        else [
            {
                "agent_id": "intent-agent-1",
                "source": {"kind": "workspace-path", "locator": "agents/intent-agent-1"},
                "config": {"model": "fixture-model", "temperature": 0},
            }
        ],
        "testsets": [{"kind": "workspace-path", "locator": locator} for locator in testset_locators],
        "target_endpoint": endpoint,
    }
    if catalog_locator is not None:
        task["intent_catalog"] = {"kind": "workspace-path", "locator": catalog_locator}
    if acceptance_rules is not None:
        task["acceptance_rules"] = acceptance_rules
    if switches is not None:
        task["switches"] = switches
    if constraints is not None:
        task["constraints"] = constraints
    return task
