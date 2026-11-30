"""评审 major 修复的回归测试：

1. 跨测试集复用同一 sample_id 时，结果/指标按 (testset_id, sample_id) 复合键映射，
   result.jsonl 各自记录正确的真实标签；
2. contextId 纳入 testset_id（{run_id}::{testset_id}::{sample_id}），跨测试集同 ID
   样本不共享目标 Agent 会话；
3. 取消只中止本 Run 登记的样本任务，不误伤同进程内其它并发 Run。
"""

from __future__ import annotations

import asyncio
import json
import time
from pathlib import Path

from evaluation_agent.execution import EvaluationRunEngine, ResultCategory
from evaluation_agent.input import build_snapshot, validate_evaluation_task
from evaluation_agent.invoker import A2ASampleInvoker
from tests.evaluation_agent.fake_target import FakeTargetAgent
from tests.evaluation_agent.feat002_helpers import (
    make_sample,
    make_task_input,
    write_catalog,
    write_testset,
)
from transport_policy import loopback_service_url

FAST = {
    "max_concurrency": 2,
    "sample_timeout_seconds": 10.0,
    "transient_retry_backoff_seconds": 0.05,
}


async def _build_snapshot(workspace: Path, endpoint: str, testsets: list[str]) -> object:
    catalog = write_catalog(workspace)
    task = make_task_input(endpoint, testsets, catalog, constraints=dict(FAST))
    return await build_snapshot(validate_evaluation_task(task), workspace)


async def _start_engine(
    workspace: Path, endpoint: str, snapshot, *, run_id: str, cancel_event: asyncio.Event | None = None
) -> asyncio.Task:
    engine = EvaluationRunEngine(
        workspace_root=workspace,
        run_id=run_id,
        invoker=A2ASampleInvoker(endpoint_url=endpoint, run_id=run_id),
        constraints=snapshot.constraints,
        cancel_event=cancel_event,
        heartbeat_seconds=0.2,
    )
    return asyncio.create_task(engine.run(snapshot))


# ------------------------------------------ 修复 1：跨测试集样本身份（结果映射）


async def test_cross_testset_same_sample_id_records_own_expected(tmp_path):
    """两个测试集复用同一 sample_id、不同期望标签：result.jsonl 与指标各自正确。"""
    locator_a = write_testset(
        tmp_path,
        "ts-a.json",
        [make_sample("s1", "MARK-TA 查账单", ["账单查询"])],
        testset_id="ts-a",
    )
    locator_b = write_testset(
        tmp_path,
        "ts-b.json",
        [make_sample("s1", "MARK-TB 我要转账", ["转账"])],
        testset_id="ts-b",
    )
    # 目标对两个样本都回答"账单查询"：ts-a 判正确，ts-b 判错误
    behaviors = {
        "MARK-TA": {"type": "labels", "labels": ["账单查询"]},
        "MARK-TB": {"type": "labels", "labels": ["账单查询"]},
    }
    async with FakeTargetAgent(behaviors) as fake:
        snapshot = await _build_snapshot(tmp_path, fake.rpc_url, [locator_a, locator_b])
        run_task = await _start_engine(tmp_path, fake.rpc_url, snapshot, run_id="run-x")
        outcome = await asyncio.wait_for(run_task, timeout=30.0)

    result_lines = [
        json.loads(line)
        for line in (tmp_path / outcome.result_path).read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    sample_lines = {
        (line["testset_id"], line["sample_id"]): line for line in result_lines if line.get("kind") == "sample"
    }
    assert set(sample_lines) == {("ts-a", "s1"), ("ts-b", "s1")}
    # 复合键映射：各自测试集的真实标签不被对方覆盖
    assert sample_lines[("ts-a", "s1")]["expected_intents"] == ["账单查询"]
    assert sample_lines[("ts-a", "s1")]["matched"] is True
    assert sample_lines[("ts-b", "s1")]["expected_intents"] == ["转账"]
    assert sample_lines[("ts-b", "s1")]["matched"] is False
    # 指标同样按测试集隔离：ts-a 准确率 1.0，ts-b 准确率 0.0
    summary = next(line for line in result_lines if line.get("kind") == "summary")
    accuracy = {
        (metric["testset_id"], metric["name"]): metric["value"]
        for metric in summary["metrics"]
        if metric["name"] == "accuracy"
    }
    assert accuracy[("ts-a", "accuracy")] == 1.0
    assert accuracy[("ts-b", "accuracy")] == 0.0


# ------------------------------------------ 修复 2：contextId 纳入 testset_id


async def test_cross_testset_same_sample_id_sessions_not_shared(tmp_path):
    """跨测试集同 ID 样本的 contextId 不同（目标 Agent 侧实测），不共享会话。"""
    locator_a = write_testset(
        tmp_path,
        "ts-a.json",
        [make_sample("s1", "MARK-TA 查账单", ["账单查询"])],
        testset_id="ts-a",
    )
    locator_b = write_testset(
        tmp_path,
        "ts-b.json",
        [make_sample("s1", "MARK-TB 我要转账", ["转账"])],
        testset_id="ts-b",
    )
    behaviors = {
        "MARK-TA": {"type": "labels", "labels": ["账单查询"]},
        "MARK-TB": {"type": "labels", "labels": ["转账"]},
    }
    async with FakeTargetAgent(behaviors) as fake:
        snapshot = await _build_snapshot(tmp_path, fake.rpc_url, [locator_a, locator_b])
        run_task = await _start_engine(tmp_path, fake.rpc_url, snapshot, run_id="run-iso")
        outcome = await asyncio.wait_for(run_task, timeout=30.0)

    # 目标 Agent 可观测的 contextId：同 sample_id 不同测试集 → 不同会话
    seen = {req["context_id"] for req in fake.requests}
    assert seen == {"run-iso::ts-a::s1", "run-iso::ts-b::s1"}
    # 执行记录与线上一致
    by_testset = {record.testset_id: record for record in outcome.records}
    assert by_testset["ts-a"].context_id == "run-iso::ts-a::s1"
    assert by_testset["ts-b"].context_id == "run-iso::ts-b::s1"
    assert by_testset["ts-a"].task_id != by_testset["ts-b"].task_id


# ------------------------------------------ 修复 3：取消不误伤并发 Run


async def test_cancel_one_run_does_not_disturb_concurrent_run(tmp_path):
    """两个并发 Run：只取消其一，另一个 Run 的样本执行与结果不受影响。"""
    workspace_a = tmp_path / "wa"
    workspace_b = tmp_path / "wb"
    slow = [make_sample(f"sa{i}", f"MARK-RA{i} 慢样本", ["账单查询"]) for i in range(4)]
    locator_a = write_testset(workspace_a, "ts-a.json", slow, testset_id="ts-a")
    locator_b = write_testset(
        workspace_b,
        "ts-b.json",
        [make_sample(f"sb{i}", f"MARK-RB{i} 慢样本", ["账单查询"]) for i in range(4)],
        testset_id="ts-b",
    )
    behaviors_a = {f"MARK-RA{i}": {"type": "slow", "sleep": 2.0, "labels": ["账单查询"]} for i in range(4)}
    behaviors_b = {f"MARK-RB{i}": {"type": "slow", "sleep": 2.0, "labels": ["账单查询"]} for i in range(4)}
    cancel_a = asyncio.Event()
    async with FakeTargetAgent(behaviors_a) as fake_a, FakeTargetAgent(behaviors_b) as fake_b:
        snapshot_a = await _build_snapshot(workspace_a, fake_a.rpc_url, [locator_a])
        snapshot_b = await _build_snapshot(workspace_b, fake_b.rpc_url, [locator_b])
        task_a = await _start_engine(
            workspace_a,
            fake_a.rpc_url,
            snapshot_a,
            run_id="run-cancel-a",
            cancel_event=cancel_a,
        )
        task_b = await _start_engine(
            workspace_b,
            fake_b.rpc_url,
            snapshot_b,
            run_id="run-keep-b",
        )
        # 等两个 Run 都各有 2 个样本在调，再取消 Run A
        deadline = time.monotonic() + 15.0
        while time.monotonic() < deadline:
            if len(fake_a.requests) >= 2 and len(fake_b.requests) >= 2:
                break
            await asyncio.sleep(0.05)
        else:
            task_a.cancel()
            task_b.cancel()
            raise AssertionError("并发场景未建立（两个 Run 均应有在调样本）")
        cancel_a.set()
        outcome_a = await asyncio.wait_for(task_a, timeout=30.0)
        outcome_b = await asyncio.wait_for(task_b, timeout=30.0)

    # Run A：取消生效——在调被中止、未调度记未执行、结果保留
    assert outcome_a.cancelled is True
    categories_a = [record.category for record in outcome_a.records]
    assert categories_a.count(ResultCategory.TECHNICAL_FAILURE) == 2
    assert categories_a.count(ResultCategory.NOT_EXECUTED) == 2
    assert len(fake_a.requests) == 2, "Run A 取消后不得再调度新样本"

    # Run B：完全不受影响——全部样本正常执行完成
    assert outcome_b.cancelled is False
    assert all(record.category is ResultCategory.EXECUTED for record in outcome_b.records)
    assert len(outcome_b.records) == 4
    assert all(record.matched is True for record in outcome_b.records)
    assert len(fake_b.requests) == 4


# ------------------------------------ 评审追加：contextId 分量编码无歧义


def test_context_id_encoding_unambiguous_and_readable():
    """分量含 ``::`` 时不碰撞；常规 ID 保持可读形态。

    评审实测：裸拼接下 testset_id="a::b"+sample_id="c" 与 testset_id="a"
    +sample_id="b::c" 产生同一 contextId（会话串扰）。percent-encoding 后无歧义。
    """
    from urllib.parse import unquote

    invoker = A2ASampleInvoker(endpoint_url=loopback_service_url("localhost", 1, "/a2a/jsonrpc/"), run_id="run-enc")
    component_separator = "::"
    left_testset_id = component_separator.join(("a", "b"))
    right_sample_id = component_separator.join(("b", "c"))
    left = invoker.context_id_for(left_testset_id, "c")
    right = invoker.context_id_for("a", right_sample_id)
    assert left != right, "含 :: 的分量仍碰撞，会话串扰未修复"
    expected_left = component_separator.join(("run-enc", "a%3A%3Ab", "c"))
    expected_right = component_separator.join(("run-enc", "a", "b%3A%3Ac"))
    assert left == expected_left
    assert right == expected_right
    # 编码后分量内不再有裸 "::"，切分 + percent-decode 可精确还原
    assert [unquote(part) for part in left.split(component_separator)] == [
        "run-enc",
        left_testset_id,
        "c",
    ]
    assert [unquote(part) for part in right.split(component_separator)] == [
        "run-enc",
        "a",
        right_sample_id,
    ]
    # 常规 ID 编码后不变，保持 {run_id}::{testset_id}::{sample_id} 可读形态
    expected_regular = component_separator.join(("run-enc", "ts-1", "s1"))
    assert invoker.context_id_for("ts-1", "s1") == expected_regular


async def test_context_id_collision_pair_isolated_on_wire(tmp_path):
    """全链路：评审给出的碰撞对经线上调用后，目标 Agent 侧收到两个不同 contextId。"""
    component_separator = "::"
    left_testset_id = component_separator.join(("a", "b"))
    right_sample_id = component_separator.join(("b", "c"))
    expected_left = component_separator.join(("run-col", "a%3A%3Ab", "c"))
    expected_right = component_separator.join(("run-col", "a", "b%3A%3Ac"))
    locator_left = write_testset(
        tmp_path,
        "ts-left.json",
        [make_sample("c", "MARK-LEFT 查账单", ["账单查询"])],
        testset_id=left_testset_id,
    )
    locator_right = write_testset(
        tmp_path,
        "ts-right.json",
        [make_sample(right_sample_id, "MARK-RIGHT 我要转账", ["转账"])],
        testset_id="a",
    )
    behaviors = {
        "MARK-LEFT": {"type": "labels", "labels": ["账单查询"]},
        "MARK-RIGHT": {"type": "labels", "labels": ["转账"]},
    }
    async with FakeTargetAgent(behaviors) as fake:
        snapshot = await _build_snapshot(tmp_path, fake.rpc_url, [locator_left, locator_right])
        run_task = await _start_engine(tmp_path, fake.rpc_url, snapshot, run_id="run-col")
        outcome = await asyncio.wait_for(run_task, timeout=30.0)

    seen = {req["context_id"] for req in fake.requests}
    assert seen == {expected_left, expected_right}
    assert len(seen) == 2, "碰撞对共享了同一个目标 Agent 会话"
    by_testset = {record.testset_id: record for record in outcome.records}
    assert by_testset[left_testset_id].context_id == expected_left
    assert by_testset["a"].context_id == expected_right
    assert all(record.matched is True for record in outcome.records)
