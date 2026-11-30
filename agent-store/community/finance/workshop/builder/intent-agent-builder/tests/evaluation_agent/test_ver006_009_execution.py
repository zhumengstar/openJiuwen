"""VER-006~009：执行约束、三类错误分类、进度事件、取消语义与隐私边界。"""

from __future__ import annotations

import asyncio
import json
import time

from evaluation_agent.execution import EvaluationRunEngine, ProgressEvent, ResultCategory
from evaluation_agent.input import build_snapshot, validate_evaluation_task
from evaluation_agent.invoker import A2ASampleInvoker, TargetBusinessError
from tests.evaluation_agent.fake_target import FakeTargetAgent
from tests.evaluation_agent.feat002_helpers import (
    make_sample,
    make_task_input,
    write_catalog,
    write_testset,
)

FAST = {"max_concurrency": 4, "sample_timeout_seconds": 5.0, "transient_retry_backoff_seconds": 0.05}


async def _run(
    tmp_path,
    fake,
    samples,
    *,
    run_id="run-1",
    constraints=None,
    events=None,
    heartbeat=5.0,
    cancel_event=None,
    testset_id="ts-1",
):
    catalog = write_catalog(tmp_path)
    locator = write_testset(tmp_path, "ts.json", samples, testset_id=testset_id)
    task = make_task_input(fake.rpc_url, [locator], catalog, constraints=constraints)
    snapshot = await build_snapshot(validate_evaluation_task(task), tmp_path)
    engine = EvaluationRunEngine(
        workspace_root=tmp_path,
        run_id=run_id,
        invoker=A2ASampleInvoker(endpoint_url=fake.rpc_url, run_id=run_id),
        constraints=snapshot.constraints,
        cancel_event=cancel_event,
        on_progress=events.append if events is not None else None,
        heartbeat_seconds=heartbeat,
    )
    return await engine.run(snapshot)


# ------------------------------------------------------------------ VER-006


async def test_ver_006_concurrency_never_exceeds_cap(tmp_path):
    """VER-006：并发执行受上限约束（服务端实测在调峰值 ≤ 上限）。"""
    samples = [make_sample(f"s{i}", f"MARK-C{i} 查账单", ["账单查询"]) for i in range(6)]
    behaviors = {f"MARK-C{i}": {"type": "labels", "labels": ["账单查询"], "delay": 0.3} for i in range(6)}
    constraints = {**FAST, "max_concurrency": 2}
    async with FakeTargetAgent(behaviors) as fake:
        started = time.monotonic()
        outcome = await _run(tmp_path, fake, samples, constraints=constraints)
        elapsed = time.monotonic() - started
    assert fake.max_inflight <= 2, f"并发超过上限：{fake.max_inflight}"
    assert fake.max_inflight >= 1
    assert elapsed >= 0.55, f"上限未生效（6 样本 ÷ 并发 2 × 0.3s 应 ≥0.6s 量级）：{elapsed}"
    assert outcome.tallies[0].executed == 6


async def test_ver_006_timeout_retry_and_three_way_classification(tmp_path):
    """VER-006：超时按约束标记；瞬时失败重试一次后仍失败归技术失败； 业务错误/技术失败/未执行分别统计不共用分母。"""
    samples = [
        make_sample("s-ok", "MARK-OK 查账单", ["账单查询"]),
        make_sample("s-slow", "MARK-SLOW 慢样本", ["账单查询"]),
        make_sample("s-rl1", "MARK-RL1 限流一次", ["账单查询"]),
        make_sample("s-rl9", "MARK-RL9 持续限流", ["账单查询"]),
        make_sample("s-biz", "MARK-BIZ 业务失败", ["账单查询"]),
    ]
    behaviors = {
        "MARK-OK": {"type": "labels", "labels": ["账单查询"]},
        "MARK-SLOW": {"type": "slow", "sleep": 5.0, "labels": ["账单查询"]},
        "MARK-RL1": {"type": "ratelimit", "times": 1, "labels": ["账单查询"]},
        "MARK-RL9": {"type": "ratelimit", "times": 9, "labels": ["账单查询"]},
        "MARK-BIZ": {"type": "fail_task"},
    }
    constraints = {**FAST, "sample_timeout_seconds": 0.6}
    async with FakeTargetAgent(behaviors) as fake:
        outcome = await _run(tmp_path, fake, samples, constraints=constraints)

    records = {record.sample_id: record for record in outcome.records}
    # 超时样本按约束标记为技术失败，其余样本继续
    assert records["s-slow"].category is ResultCategory.TECHNICAL_FAILURE
    assert records["s-slow"].error.code == "evaluation.sample_timeout"
    assert records["s-slow"].attempts == 1
    # 瞬时失败重试一次成功
    assert records["s-rl1"].category is ResultCategory.EXECUTED
    assert records["s-rl1"].attempts == 2
    assert fake.ratelimit_hits.get("MARK-RL1") == 1
    # 持续限流：重试一次后仍失败 → 技术失败（重试不掩盖持续失败）
    assert records["s-rl9"].category is ResultCategory.TECHNICAL_FAILURE
    assert records["s-rl9"].error.code == "evaluation.sample_transient_failure"
    assert records["s-rl9"].attempts == 2
    assert fake.ratelimit_hits.get("MARK-RL9") == 2
    # 业务错误与技术失败分类分离
    assert records["s-biz"].category is ResultCategory.BUSINESS_ERROR
    # 三类分别统计：成功分母只含已执行样本
    tally = outcome.tallies[0]
    assert tally.total == 5
    assert tally.executed == 2
    assert tally.matched + tally.mismatched == tally.executed
    assert tally.business_error == 1
    assert tally.technical_failure == 2
    assert tally.executed + tally.business_error + tally.technical_failure + tally.not_executed == 5


# ------------------------------------------------------------------ VER-007


async def test_ver_007_progress_events_continue_with_totals(tmp_path):
    """VER-007：长任务执行期间持续产生进度事件，含当前测试集与已完成/总量。"""
    samples = [make_sample(f"s{i}", f"MARK-P{i} 查账单", ["账单查询"]) for i in range(4)]
    behaviors = {f"MARK-P{i}": {"type": "labels", "labels": ["账单查询"], "delay": 0.6} for i in range(4)}
    constraints = {**FAST, "max_concurrency": 2}
    events: list[ProgressEvent] = []
    async with FakeTargetAgent(behaviors) as fake:
        await _run(tmp_path, fake, samples, constraints=constraints, events=events, heartbeat=0.15)
    assert len(events) >= 6, f"进度事件不持续：{len(events)}"
    heartbeats = [event for event in events if event.kind == "heartbeat"]
    assert len(heartbeats) >= 2, "心跳事件必须持续产出"
    for event in events:
        assert event.testset_id == "ts-1"
        assert event.run_total == 4
        assert event.testset_total == 4
        assert 0 <= event.run_completed <= 4
        assert 0 <= event.testset_completed <= 4
    completed_seq = [event.run_completed for event in events]
    assert completed_seq == sorted(completed_seq), "进度计数必须单调不退"
    assert events[-1].run_completed == 4


# ------------------------------------------------------------------ VER-008


async def test_ver_008_cancel_stops_scheduling_and_preserves_results(tmp_path):
    """VER-008：取消后不再调度新样本，活动中调用经 tasks/cancel 尽力停止， 已完成结果保留。"""
    samples = [make_sample(f"s{i}", f"MARK-X{i} 查账单", ["账单查询"]) for i in range(6)]
    behaviors = {f"MARK-X{i}": {"type": "slow", "sleep": 2.0, "labels": ["账单查询"]} for i in range(6)}
    constraints = {**FAST, "max_concurrency": 2}
    cancel_event = asyncio.Event()
    events: list[ProgressEvent] = []

    async with FakeTargetAgent(behaviors) as fake:
        catalog = write_catalog(tmp_path)
        locator = write_testset(tmp_path, "ts.json", samples, testset_id="ts-1")
        task_input = make_task_input(fake.rpc_url, [locator], catalog, constraints=constraints)
        snapshot = await build_snapshot(validate_evaluation_task(task_input), tmp_path)
        engine = EvaluationRunEngine(
            workspace_root=tmp_path,
            run_id="run-cancel",
            invoker=A2ASampleInvoker(endpoint_url=fake.rpc_url, run_id="run-cancel"),
            constraints=snapshot.constraints,
            cancel_event=cancel_event,
            on_progress=events.append,
            heartbeat_seconds=0.2,
        )
        run_task = asyncio.create_task(engine.run(snapshot))
        # 等前 2 个样本完成、后 2 个样本进入在调后取消
        deadline = time.monotonic() + 15.0
        while time.monotonic() < deadline:
            if len(fake.requests) >= 4 and any(e.run_completed >= 2 for e in events):
                break
            await asyncio.sleep(0.05)
        else:
            run_task.cancel()
            raise AssertionError("取消场景未建立（前 2 完成 + 后 2 在调）")
        cancel_event.set()
        outcome = await asyncio.wait_for(run_task, timeout=20.0)

    assert outcome.cancelled is True
    # 不再调度新样本：目标只见到 4 次调用（2 完成 + 2 在调）
    assert len(fake.requests) == 4
    # 活动中调用经 tasks/cancel 尽力停止：目标侧记录到取消
    assert fake.cancelled_task_ids, "tasks/cancel 未到达目标 Agent"
    # 已完成结果保留
    records = outcome.records
    executed = [r for r in records if r.category is ResultCategory.EXECUTED]
    assert len(executed) == 2
    assert all(r.matched is True for r in executed)
    # 在调被取消 → 技术失败；未调度 → 未执行
    assert sum(1 for r in records if r.category is ResultCategory.TECHNICAL_FAILURE) == 2
    assert sum(1 for r in records if r.category is ResultCategory.NOT_EXECUTED) == 2
    tally = outcome.tallies[0]
    assert (tally.executed, tally.technical_failure, tally.not_executed) == (2, 2, 2)
    # 已写入工作区的执行记录完整保留（含取消后补记的未执行项）
    records_file = tmp_path / outcome.records_path
    lines = records_file.read_text(encoding="utf-8").strip().splitlines()
    assert len(lines) == 6


# ------------------------------------------------------------------ VER-009


async def test_ver_009_events_and_records_carry_no_query_or_secret(tmp_path):
    """VER-009：进度事件与执行记录不出现完整 Query、凭据或服务端绝对路径。"""
    secret_query = "SECRET-QUERY-全文不应外泄-98765"
    samples = [
        make_sample("s1", f"MARK-S {secret_query}", ["账单查询"]),
        make_sample("s2", "MARK-BAD 缺版本", ["账单查询"]),
    ]
    behaviors = {
        "MARK-S": {"type": "labels", "labels": ["账单查询"]},
        "MARK-BAD": {"type": "bad_payload"},
    }
    events: list[ProgressEvent] = []
    async with FakeTargetAgent(behaviors) as fake:
        outcome = await _run(tmp_path, fake, samples, events=events, heartbeat=0.1)

    events_json = json.dumps([e.model_dump(mode="json") for e in events], ensure_ascii=False)
    records_json = json.dumps([r.model_dump(mode="json") for r in outcome.records], ensure_ascii=False)
    for surface in (events_json, records_json):
        assert secret_query not in surface
        assert "sk-" not in surface
        assert "C:/" not in surface and "C:\\" not in surface
    records_file = (tmp_path / outcome.records_path).read_text(encoding="utf-8")
    assert secret_query not in records_file


async def test_ver_009_error_summaries_are_sanitized(tmp_path):
    """VER-009：错误摘要脱敏——目标侧错误文本中的绝对路径被改写。"""

    class DirtyInvoker:
        @staticmethod
        def context_id_for(testset_id: str, sample_id: str) -> str:
            return f"run-dirty::{testset_id}::{sample_id}"

        @staticmethod
        async def probe() -> None:
            return None

        @staticmethod
        async def invoke(case, *, context_id: str):
            raise TargetBusinessError("payload invalid at C:/Users/tester/secret.txt and /etc/passwd")

        @staticmethod
        async def cancel_sample(*, context_id: str, task_id: str | None = None) -> bool:
            return False

        @staticmethod
        async def aclose() -> None:
            return None

    samples = [make_sample("s1", "查账单", ["账单查询"])]
    catalog = write_catalog(tmp_path)
    locator = write_testset(tmp_path, "ts.json", samples, testset_id="ts-1")
    task = make_task_input("http://127.0.0.1:9/a2a/jsonrpc/", [locator], catalog)
    snapshot = await build_snapshot(validate_evaluation_task(task), tmp_path)
    engine = EvaluationRunEngine(
        workspace_root=tmp_path,
        run_id="run-dirty",
        invoker=DirtyInvoker(),
        constraints=snapshot.constraints,
    )
    outcome = await engine.run(snapshot)
    record = outcome.records[0]
    assert record.category is ResultCategory.BUSINESS_ERROR
    message = record.error.message
    assert "C:/Users" not in message and "/etc" not in message
    assert "<redacted-path>" in message
