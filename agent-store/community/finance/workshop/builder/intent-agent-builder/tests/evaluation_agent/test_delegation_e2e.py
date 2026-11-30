"""FEAT-002 委托点端到端：装配后的 Evaluation Agent 接收结构化评测任务并委托执行引擎。

同时守护委托点回归：普通文本消息仍走 FEAT-001 空壳探针路径。
"""

from __future__ import annotations

import json
import uuid
from pathlib import Path

import httpx

from evaluation_agent.agent import READY_TEXT
from evaluation_agent.assembly import assemble
from tests.evaluation_agent.conftest import RunningAssembly
from tests.evaluation_agent.fake_target import FakeTargetAgent
from tests.evaluation_agent.feat002_helpers import (
    make_sample,
    make_task_input,
    write_catalog,
    write_testset,
)


def _message_with_metadata(text: str, context_id: str, metadata: dict) -> dict:
    return {
        "role": "user",
        "parts": [{"kind": "text", "text": text}],
        "messageId": uuid.uuid4().hex,
        "contextId": context_id,
        "kind": "message",
        "metadata": metadata,
    }


async def _stream_collect(rpc_url: str, message: dict) -> str:
    chunks = await _stream_collect_events_raw(rpc_url, message)
    return "\n".join(chunks)


async def _stream_collect_events_raw(rpc_url: str, message: dict) -> list[str]:
    body = {
        "jsonrpc": "2.0",
        "id": uuid.uuid4().hex,
        "method": "message/stream",
        "params": {"message": message},
    }
    chunks: list[str] = []
    async with httpx.AsyncClient() as client:
        async with client.stream("POST", rpc_url, json=body, timeout=httpx.Timeout(30.0, read=30.0)) as response:
            async for line in response.aiter_lines():
                if line.startswith("data:"):
                    chunks.append(line[5:].strip())
    return chunks


def _terminal_artifact_parts(chunks: list[str]) -> list[dict]:
    """从 SSE 事件中收集 artifact-update / task 事件携带的 artifact parts。

    线协议形状（a2a-sdk 1.0.0 JSON 传输实测核验）：产物经独立
    ``artifact-update`` 事件传输（终态 status-update 不携带 artifacts）；
    文件引用为 ``{"kind": "file", "file": {"uri": ...}}``，结构化数据为
    ``{"kind": "data", "data": {...}}``。
    """
    parts: list[dict] = []
    for raw in chunks:
        try:
            event = json.loads(raw)
        except json.JSONDecodeError:
            continue
        result = event.get("result")
        if not isinstance(result, dict):
            continue
        if result.get("kind") == "artifact-update":
            artifact = result.get("artifact") or {}
            parts.extend(artifact.get("parts") or [])
        elif result.get("kind") == "task":
            for artifact in result.get("artifacts") or []:
                parts.extend(artifact.get("parts") or [])
    return parts


async def _send(rpc_url: str, message: dict) -> dict:
    body = {
        "jsonrpc": "2.0",
        "id": uuid.uuid4().hex,
        "method": "message/send",
        "params": {"message": message},
    }
    async with httpx.AsyncClient() as client:
        response = await client.post(rpc_url, json=body, timeout=30.0)
    return response.json()


def _workspace(deployment_config) -> Path:
    return Path(deployment_config.workspace_root)


async def test_delegation_stream_end_to_end(deployment_config, injected_credentials):
    """端到端：请求 Session 工作区内完成输入加载、评测与产物落盘。"""
    configured_workspace = _workspace(deployment_config)
    workspace = configured_workspace / "bs-eval"
    workspace.mkdir(parents=True)
    samples = [
        make_sample("s1", "MARK-E1 查账单", ["账单查询"]),
        make_sample("s2", "MARK-E2 我要转账", ["转账"]),
    ]
    testset = write_testset(workspace, "ts-e2e.json", samples, testset_id="ts-e2e")
    catalog = write_catalog(workspace)
    behaviors = {
        "MARK-E1": {"type": "labels", "labels": ["账单查询"]},
        "MARK-E2": {"type": "labels", "labels": ["转账"]},
    }
    async with FakeTargetAgent(behaviors) as fake:
        assembly = await assemble(deployment_config)
        async with RunningAssembly(assembly) as running:
            task_input = make_task_input(
                fake.rpc_url,
                [testset],
                catalog,
                constraints={
                    "max_concurrency": 2,
                    "sample_timeout_seconds": 5.0,
                    "transient_retry_backoff_seconds": 0.05,
                },
            )
            message = _message_with_metadata(
                "执行评测任务",
                "bs-eval",
                {
                    "evaluation_task": task_input,
                    "workspace_root": str(workspace),
                },
            )
            chunks = await _stream_collect_events_raw(running.a2a_rpc_url, message)
            wire = "\n".join(chunks)

    assert "评测进度" in wire, f"缺少流式进度事件: {wire[:400]}"
    assert "ts-e2e" in wire
    # VER-011：A2A 终态为自然语言结论（结论、关键指标、未执行项、相对路径）
    assert "整体结论：达标" in wire, f"终态缺少整体结论: {wire[-400:]}"
    assert "关键指标" in wire
    assert "accuracy" in wire
    assert "（2/2）" in wire
    assert "evaluations/" in wire and "reports/" in wire
    assert str(workspace) not in wire, "终态不得包含服务端绝对路径"
    # FEAT-004：终态结构化——结论 Data Part + Result/Report 产物相对引用
    # （DF-01 修复；完成门禁所需的结构化交接）。
    terminal_parts = _terminal_artifact_parts(chunks)
    verdicts = [
        part["data"] for part in terminal_parts if isinstance(part.get("data"), dict) and "conclusion" in part["data"]
    ]
    assert len(verdicts) == 1, f"终态缺少结论 Data Part: {terminal_parts}"
    assert verdicts[0]["conclusion"] == "passed"
    assert verdicts[0]["completed"] is True
    assert verdicts[0]["run_id"]
    url_locators = [(part.get("file") or {}).get("uri") for part in terminal_parts if part.get("kind") == "file"]
    assert any(str(loc).endswith("summary.json") for loc in url_locators)
    assert any(str(loc).endswith("result.jsonl") for loc in url_locators)
    assert any(str(loc).endswith("report.md") for loc in url_locators)
    for locator in url_locators:
        assert not Path(str(locator)).is_absolute()
        assert (workspace / str(locator)).is_file()
    # 工作区落盘：输入快照 + 逐样本执行记录
    snapshots = list(workspace.glob("evaluations/*/snapshot.json"))
    records = list(workspace.glob("evaluations/*/execution-records.jsonl"))
    assert len(snapshots) == 1 and len(records) == 1
    assert not list(configured_workspace.glob("evaluations/*/snapshot.json"))
    lines = records[0].read_text(encoding="utf-8").strip().splitlines()
    assert len(lines) == 2
    snapshot_doc = json.loads(snapshots[0].read_text(encoding="utf-8"))
    assert snapshot_doc["testsets"][0]["testset_id"] == "ts-e2e"
    assert snapshot_doc["agent"]["config"]["model"] == "fixture-model"


async def test_delegation_missing_material_returns_clarification(deployment_config, injected_credentials):
    """输入缺失（无标准清单）→ 终态反问，列出具体缺失项，不伪造默认材料。"""
    workspace = _workspace(deployment_config)
    testset = write_testset(
        workspace,
        "ts-e2e.json",
        [make_sample("s1", "查账单", ["账单查询"])],
        testset_id="ts-e2e",
    )
    task_input = make_task_input("http://127.0.0.1:9/a2a/jsonrpc/", [testset], None)
    assembly = await assemble(deployment_config)
    async with RunningAssembly(assembly) as running:
        message = _message_with_metadata("执行评测任务", "bs-eval-clarify", {"evaluation_task": task_input})
        payload = await _send(running.a2a_rpc_url, message)
    wire = json.dumps(payload, ensure_ascii=False)
    assert "error" not in payload, f"A2A 调用失败: {wire[:300]}"
    assert "输入不足以开始" in wire
    assert "intent_catalog" in wire
    assert "清单" in wire


async def test_delegation_plain_text_still_shell_echo(deployment_config, injected_credentials):
    """委托点回归：普通文本消息仍走 FEAT-001 空壳探针路径。"""
    assembly = await assemble(deployment_config)
    async with RunningAssembly(assembly) as running:
        message = _message_with_metadata("装配探针", "bs-probe-keep", {})
        message.pop("metadata")
        payload = await _send(running.a2a_rpc_url, message)
    wire = json.dumps(payload, ensure_ascii=False)
    assert "error" not in payload
    assert READY_TEXT in wire
