"""FEAT-004 / T001（TEST-001）：A2A 完成终态结构化（DF-01 修复）。

真实装配的 Evaluation 完成一轮评测后，终态携带结论 Data Part（三态 + run 关联）
与 Result/Report 产物工作区相对引用，被 Orchestrator FEAT-003 完成门禁
（``require_structured_result``）如实接受，且 Orchestrator 结论解析
（``read_evaluation_verdict``，loop.py 既有读取字段）得到三态结论。

字段对齐以两侧源码核验为准：
- 门禁：``orchestrator/a2a/client.py::require_structured_result`` 要求
  ``HandoverBundle.has_structured_result``（refs 或 data_parts 非空）；
- 结论解析：``orchestrator/decision/loop.py::_verdict_from_mapping`` 读取
  ``conclusion``/``completed``/``completion_note``(或 ``note``)/
  ``attribution``(或 ``summary``)；报告引用取 ``summary.json``/``result.jsonl``
  后缀的工作区相对 locator。
"""

from __future__ import annotations

import asyncio
from pathlib import Path

from evaluation_agent.assembly import assemble
from orchestrator.a2a.artifacts import HandoverBundle
from orchestrator.a2a.client import (
    DownstreamEvent,
    DownstreamState,
    SpecialistA2AClient,
    require_structured_result,
)
from orchestrator.config import DownstreamAgentsSection
from orchestrator.decision.loop import (
    EvaluationVerdictConclusion,
    read_evaluation_verdict,
)
from orchestrator.session.state import AGENT_ID_EVALUATION
from tests.evaluation_agent.conftest import RunningAssembly
from tests.evaluation_agent.fake_target import FakeTargetAgent
from tests.evaluation_agent.feat002_helpers import (
    make_sample,
    make_task_input,
    write_catalog,
    write_testset,
)


def _merge_handover(events: list[DownstreamEvent]) -> HandoverBundle:
    """与 ``SpecialistA2AClient.call`` 相同的跨事件合并语义。"""
    merged = HandoverBundle()
    for event in events:
        merged.refs = [*merged.refs, *event.handover.refs]
        merged.data_parts = [*merged.data_parts, *event.handover.data_parts]
        merged.notes = [*merged.notes, *event.handover.notes]
    return merged


async def test_completed_terminal_structured_and_gate_accepted(deployment_config, injected_credentials):
    """完成终态结构化：门禁接受 + 结论解析 + 产物引用真实可读（VER-001 前段/004）。

    进度事件断言（VER-002 前段）：流式 WORKING 事件含实际测试集标识与
    样本进度，而非仅最终 chunk。
    """
    workspace = Path(deployment_config.workspace_root)
    samples = [
        make_sample("s1", "MARK-T1 查账单", ["账单查询"]),
        make_sample("s2", "MARK-T2 我要转账", ["转账"]),
    ]
    testset = write_testset(workspace, "ts-term.json", samples, testset_id="ts-term")
    catalog = write_catalog(workspace)
    behaviors = {
        "MARK-T1": {"type": "labels", "labels": ["账单查询"]},
        "MARK-T2": {"type": "labels", "labels": ["转账"]},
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
            client = SpecialistA2AClient(
                endpoints=DownstreamAgentsSection.model_validate({"evaluation": {"url": running.a2a_rpc_url}}),
                request_timeout_seconds=60.0,
            )
            try:
                events = []
                async for event in client.stream_call(
                    AGENT_ID_EVALUATION,
                    goal="执行评测任务",
                    session_id="bs-eval-terminal",
                    extra_metadata={"evaluation_task": task_input},
                ):
                    events.append(event)
            finally:
                await client.aclose()

    assert events, "真实 Evaluation 未返回任何事件"
    final = events[-1]
    assert final.state is DownstreamState.COMPLETED, f"终态非完成: {final.state}"

    # VER-002 前段：进度事件含实际测试集标识与样本进度（非仅最终 chunk）。
    working = [event for event in events if event.state is DownstreamState.WORKING]
    assert working, "缺少执行中的进度事件"
    progress_text = "\n".join(event.text for event in working)
    assert "ts-term" in progress_text
    assert "总进度" in progress_text

    # FEAT-003 完成门禁：合并交接后必须被如实接受（不再 IncompleteResultError）。
    merged = _merge_handover(events)
    merged_event = final.model_copy(update={"handover": merged, "final": True})
    assert require_structured_result(merged_event) is merged_event

    # 结论 Data Part：三态 + run 关联 + 完成度（loop.py 读取字段逐一核验）。
    verdict_parts = [part for part in merged.data_parts if "conclusion" in part]
    assert len(verdict_parts) == 1, f"结论 Data Part 缺失或不唯一: {merged.data_parts}"
    verdict_part = verdict_parts[0]
    assert verdict_part["conclusion"] == "passed"
    assert verdict_part["completed"] is True
    run_id = verdict_part["run_id"]
    assert run_id and verdict_part["snapshot_id"]

    # 产物工作区相对引用：Result/Report/附属摘要，且真实可读。
    locators = {ref.locator for ref in merged.refs}
    assert f"evaluations/{run_id}/result.jsonl" in locators
    assert f"reports/{run_id}/report.md" in locators
    assert f"reports/{run_id}/summary.json" in locators
    for locator in locators:
        assert not Path(locator).is_absolute(), f"产物引用必须是工作区相对路径: {locator}"
        assert (workspace / locator).is_file(), f"产物引用不可读: {locator}"

    # FEAT-004 结论解析（loop.py 既有入口）：三态达标 + 完成 + 报告引用。
    verdict = read_evaluation_verdict(merged_event, workspace)
    assert verdict is not None, "Orchestrator 结论解析未读出结构化结论"
    assert verdict.conclusion is EvaluationVerdictConclusion.PASSED
    assert verdict.completed is True
    assert verdict.report_locator.endswith(("summary.json", "result.jsonl"))

    # VER-004 前段：终态与引用不含服务端绝对路径。
    exposed = "\n".join(
        [event.text for event in events]
        + [ref.locator for ref in merged.refs]
        + [str(part) for part in merged.data_parts]
    )
    assert str(workspace) not in exposed


async def test_cancelled_terminal_keeps_honest_text_and_structure(deployment_config, injected_credentials):
    """取消终态：CANCELLED 如实映射，结构化产物引用随终态保留（已写文件保留）。"""
    workspace = Path(deployment_config.workspace_root)
    samples = [
        make_sample("s1", "MARK-C1 查账单", ["账单查询"]),
        make_sample("s2", "MARK-C2 慢样本", ["转账"]),
        make_sample("s3", "MARK-C3 慢样本", ["余额查询"]),
    ]
    testset = write_testset(workspace, "ts-cancel.json", samples, testset_id="ts-cancel")
    catalog = write_catalog(workspace)
    behaviors = {
        "MARK-C1": {"type": "labels", "labels": ["账单查询"]},
        "MARK-C2": {"type": "slow", "sleep": 30.0, "labels": ["转账"]},
        "MARK-C3": {"type": "slow", "sleep": 30.0, "labels": ["余额查询"]},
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
                    "sample_timeout_seconds": 30.0,
                    "transient_retry_backoff_seconds": 0.05,
                },
            )
            client = SpecialistA2AClient(
                endpoints=DownstreamAgentsSection.model_validate({"evaluation": {"url": running.a2a_rpc_url}}),
                request_timeout_seconds=60.0,
            )
            task_id = ""
            try:
                events: list[DownstreamEvent] = []
                stream = client.stream_call(
                    AGENT_ID_EVALUATION,
                    goal="执行评测任务",
                    session_id="bs-eval-terminal-cancel",
                    extra_metadata={"evaluation_task": task_input},
                )
                async for event in stream:
                    events.append(event)
                    if not task_id and event.task_id:
                        task_id = event.task_id
                    # 首个样本完成后取消在途评测 Task（真实 A2A 取消）。
                    if any("总进度 1/3" in item.text for item in events):
                        break
                assert task_id, "未从流事件中取得评测 Task 标识"
                cancelled = await client.cancel_task(AGENT_ID_EVALUATION, task_id)
                assert cancelled is True
                async for event in stream:
                    events.append(event)
            finally:
                await client.aclose()

    final = events[-1]
    assert final.state is DownstreamState.CANCELLED, f"终态非取消: {final.state}"
    # 已写文件保留：取消 Run 的快照/执行记录/Result/Report 仍存在于工作区
    # （取消后引擎如实收尾落盘，允许短暂收尾窗口）。
    runs = list(workspace.glob("evaluations/*/execution-records.jsonl"))
    assert runs, "取消后已写入的执行记录未保留"
    deadline = asyncio.get_event_loop().time() + 15.0
    while asyncio.get_event_loop().time() < deadline:
        summary_docs = list(workspace.glob("reports/*/summary.json"))
        if summary_docs:
            break
        await asyncio.sleep(0.2)
    else:
        raise AssertionError("取消后已写入的 Report 摘要未保留")
