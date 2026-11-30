# coding: utf-8
# 判据按上游 Java 同包语义组织：读执行器与存储的内部状态、复用同组判据的装配件不构成受保护访问。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转。
# pylint: disable=line-too-long,protected-access

"""批次成员已全部落定、影子还在时，续接以快照里同一份结果重新恢复本地智能体，不再调用远端（Feat-Func-004b §4.8）。

## 判什么

远端批次的成员全部落定、批次影子还在，出现在两种情形：本地智能体以批次结果续跑时抛错或被取消（影子保留），
或最后一个等输入的成员被推送回调落定（回调不触发续跑）。此后客户端的续接：

1. 以快照里同一份结果恢复本地智能体（回灌映射与首次恢复时逐键相同），远端成员一个都不再调用；
2. 这一轮续跑正常结束后影子删除；
3. 经真 A2A 入口续接（不定向，或定向到已落定的成员）时同样如此，Task 照常完成；
4. 「全部落定」只看影子里最近写入的那个批次：早先批次留下的条目不进回灌；批次还有成员在运行中时维持此前的判定。

## 期望值来源（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop`（4642486e）
`service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/`：

- `RemoteInvocationBatchCoordinator.resume`：影子状态为 `READY_TO_RESUME` 时走 `resumeReadyBatch`：定向目标不在
  批次里即 `REMOTE_TOOL_INPUT_TARGET_UNKNOWN`，否则返回 `batchMapper.resolution(batch)`，不提交任何远端调用；
- `A2AEnabledServeOrchestrator.tryResumePending` → `streamBatchResolution` → `buildBatchResumeRequest`：以批次结果
  （`runtime.remoteToolResults`）恢复 Core；续跑正常完成后 `completeResume` 删影子。

权威 `Technical-AF/docs` `origin/main`（7901b539）L2 `Feat-Func-019`：「若 core resume 调用抛错，释放本实例 claim 但保留
`READY_TO_RESUME` shadow 快照……后续仍使用该快照中的同一 `batchId` 和结果集合重新执行 Core resume，不重新调用已完成的
远端成员」；L2 `Feat-Func-004` 场景验收「READY resume 失败重试：复用 READY shadow 结果，不重复远端调用」。

## 每条怎样会失败

- 执行端口在成员全部落定时仍答「没有远端等待点」→ 一、三红（本地智能体收到的是客户端文本，回灌为空）；
- 答了但编排层不以结果恢复本地智能体、或重新调用远端 → 一红；
- 续跑正常结束后不删影子 → 二红；
- 不按最近写入的批次圈定 → 四的早先批次那一条红。
"""
from __future__ import annotations

import asyncio
import json
from typing import Any

import pytest

pytest.importorskip("a2a", reason="裸环境无协议库")
pytest.importorskip("httpx", reason="裸环境无 httpx")

from a2a.server.context import ServerCallContext  # noqa: E402
from a2a.server.tasks import InMemoryTaskStore  # noqa: E402
from a2a.types import Task  # noqa: E402

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.domain.remote.delegation import (  # noqa: E402
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    MemberOutcome,
    RemoteContinuationRejected,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.ports.remote_batch import ReadyBatchResume  # noqa: E402
from agent_runtime.tests import test_shadow_deleted_after_continuation as shadow_rig  # noqa: E402

#: 首轮：a 失败、b 完成，两者的回灌值（`MemberOutcome.to_backfill_value` 的两支：失败为结构化结果、完成为正文）。
FAILURE_A = {"ok": False, "code": "REMOTE_ERROR", "message": "远端连接中断", "remoteAgentId": "remote-agent"}
BACKFILL = {"node-a": FAILURE_A, "node-b": "ok-b"}


class _RaisesOnceOnBackfill(shadow_rig._Handler):
    """本地智能体：第一次被回灌恢复时抛错（上游 Core resume 报错），之后照常给终答。"""

    def __init__(self, store: InMemoryTaskStore, first: list[str]) -> None:
        super().__init__(store, first, after_backfill=[QueryChunk.of_final_answer("本地终答")])
        self.raised = False

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        if request.is_resume and request.resume_keyed_results and not self.raised:
            self.raised = True
            self.resumes.append((dict(request.resume_keyed_results), request.resume_user_supplement))
            raise RuntimeError("本地智能体续跑失败")
        async for chunk in super().stream_query(request):
            yield chunk


def _assemble_raising() -> tuple[ServeOrchestrator, shadow_rig._Caller, InMemoryTaskStore, _RaisesOnceOnBackfill]:
    store = InMemoryTaskStore()
    caller = shadow_rig._Caller({"a": [shadow_rig._failed("远端连接中断")], "b": [shadow_rig._completed("ok-b")]})
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=Task)
    caller.executor = executor
    handler = _RaisesOnceOnBackfill(store, ["a", "b"])
    return ServeOrchestrator(handler, batch_runner=executor), caller, store, handler


# ── 一、二 · 续跑抛错后影子留着：再次续接以同一份结果恢复本地智能体，不调远端 ─────────────────


@pytest.mark.parametrize(
    "targeted",
    [pytest.param(None, id="不定向"), pytest.param({"b": "重试"}, id="定向到已落定的成员")],
)
def test_after_the_backfill_round_raised_a_retry_resumes_with_the_same_results(targeted: Any) -> None:
    """本地智能体以批次结果续跑时抛错，影子留着；客户端再续接：本地智能体收到与第一次逐键相同的回灌，远端不再被调用。"""
    orchestrator, caller, store, handler = _assemble_raising()

    async def go() -> tuple[dict, list[QueryChunk], object]:
        with pytest.raises(RuntimeError):
            await shadow_rig._collect(orchestrator.stream_query(shadow_rig._request()))
        kept = await shadow_rig._states(store)
        request = shadow_rig._request()
        if targeted:
            from dataclasses import replace  # noqa: PLC0415

            request = replace(request, metadata={**request.metadata, request.REMOTE_TOOL_INPUTS_META_KEY: targeted})
        chunks = await shadow_rig._collect(
            orchestrator.resume_query(request, shadow_rig.ResumeInput(user_supplement="重试"))
        )
        return kept, chunks, await store.get(shadow_rig.SHADOW_ID, ServerCallContext())

    kept, chunks, after = asyncio.run(go())
    assert kept == {"a": "FAILED", "b": "COMPLETED"}, f"前提：抛错后影子留着、成员全部落定，实为 {kept}"
    assert shadow_rig._error_codes(chunks) == [], chunks
    assert handler.resumes == [(BACKFILL, ""), (BACKFILL, "")], (
        f"再次续接应以同一份批次结果恢复本地智能体：{handler.resumes}"
    )
    assert [call for call, _, _ in caller.calls] == ["a", "b"], f"远端成员不应被再次调用：{caller.calls}"
    assert after is None, "以批次结果续跑正常结束后影子应被删除"


# ── 四 · 「全部落定」只看最近写入的那个批次 ─────────────────────────────


async def _write(executor: RemoteBatchExecutor, call: str, outcome: str, round_id: str) -> None:
    await executor._record_wait_state(
        "parent-1", "local-agent",
        RemoteDelegation(tool_call_id=call, agent_id="remote", node_id=f"node-{call}", remote_task_id=f"rt-{call}"),
        MemberOutcome(
            tool_call_id=call, outcome=outcome, content=f"结果-{call}",
            error_code="REMOTE_ERROR" if outcome == OUTCOME_FAILED else "",
        ),
        round_id=round_id,
    )


def test_only_the_most_recently_written_batch_is_resumed_from_the_snapshot() -> None:
    """影子里先有早先批次 r0（x 已完成），后写入批次 r1（y、z 已完成）：答复只带 r1 的成员与结果。"""
    executor = RemoteBatchExecutor(None, task_store=InMemoryTaskStore(), task_factory=Task)

    async def go() -> object:
        await _write(executor, "x", OUTCOME_COMPLETED, "r0")
        await _write(executor, "y", OUTCOME_COMPLETED, "r1")
        await _write(executor, "z", OUTCOME_FAILED, "r1")
        return await executor.waiting_member(parent_task_id="parent-1", agent_id="local-agent", tool_call_id="")

    verdict = asyncio.run(go())
    assert isinstance(verdict, ReadyBatchResume), verdict
    assert verdict.tool_call_ids == ("y", "z"), verdict
    assert [(r.node_id, r.value) for r in verdict.results] == [
        ("node-y", "结果-y"),
        ("node-z", {"ok": False, "code": "REMOTE_ERROR", "message": "结果-z", "remoteAgentId": "remote"}),
    ], verdict


@pytest.mark.parametrize(
    ("targets", "expected"),
    [
        pytest.param({}, None, id="不定向交本地"),
        pytest.param({"y": "x"}, ("REMOTE_BATCH_PARENT_MISMATCH", ""), id="定向到批次成员仍拒"),
    ],
)
def test_a_batch_with_a_member_still_running_is_not_resumed_from_the_snapshot(targets: dict, expected: Any) -> None:
    """最近写入的批次里 y 已完成、w 还在运行中（登记了远端标识、尚未落定）：不算全部落定，维持此前的判定。"""
    executor = RemoteBatchExecutor(None, task_store=InMemoryTaskStore(), task_factory=Task)

    async def go() -> object:
        await _write(executor, "y", OUTCOME_COMPLETED, "r1")
        await executor.register_member(
            parent_task_id="parent-1", agent_id="local-agent", tool_call_id="w", remote_task_id="rt-w"
        )
        return await executor.waiting_member(
            parent_task_id="parent-1", agent_id="local-agent", tool_call_id="", targeted_inputs=targets
        )

    verdict = asyncio.run(go())
    if expected is None:
        assert verdict is None, verdict
        return
    assert isinstance(verdict, RemoteContinuationRejected), verdict
    assert (verdict.code, verdict.message) == expected, verdict


def test_the_snapshot_members_read_back_as_written() -> None:
    """对照：`_write` 落下的条目读回即所写（圈定判据依赖条目次序与轮次标识）。"""
    store = InMemoryTaskStore()
    executor = RemoteBatchExecutor(None, task_store=store, task_factory=Task)

    async def go() -> list:
        await _write(executor, "x", OUTCOME_COMPLETED, "r0")
        await _write(executor, "y", OUTCOME_COMPLETED, "r1")
        shadow = await store.get("shadow:local-agent:parent-1", ServerCallContext())
        assert shadow is not None
        return [(m["toolCallId"], m.get("roundId"), m.get("state")) for m in json.loads(shadow.metadata["_remote_batch"])["members"]]

    assert asyncio.run(go()) == [("x", "r0", "COMPLETED"), ("y", "r1", "COMPLETED")]
