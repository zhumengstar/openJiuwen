# coding: utf-8
# 模块级 fixture 与判据形参同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name

"""带定向输入、却没有远端成员在等输入的请求：照上游拒绝，不交给本地智能体（独立检视 2026-09-24 第 3 条）。

## 判什么

客户端在文本片段的 `metadata.toolCallId` 上指明「这段输入回应哪个远端成员」，而此刻没有任何远端成员
在等输入。此前执行端口在这种时候返回「没有远端等待点」，编排层把这一轮交给本地智能体——回应远端的那段
输入被当成本地智能体的续接输入。判据读最终出口：对外 Task 的状态与状态消息正文，本地智能体与远端各自
有没有被调用。

## 期望值从哪来（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop` 4642486e：

- `A2AEnabledServeOrchestrator.tryResumePending` 对每个请求都先调 `RemoteInvocationBatchCoordinator.resume`；
- `resume`：没有影子任务而带定向输入 → `IllegalArgumentException("REMOTE_BATCH_PARENT_MISMATCH")`；
  上游 L2 `Feat-Func-019` §11.2（唯一 shadow 结构）写明「请求已携带定向输入却找不到对应父 Task shadow 时，
  当前实现返回 `REMOTE_BATCH_PARENT_MISMATCH`」；
- `resumeReadyBatch`（影子在、成员都已落定）：目标不在批次里 → `"REMOTE_TOOL_INPUT_TARGET_UNKNOWN: " + toolCallId`，
  否则以 `batchMapper.resolution(batch)` 恢复 Core；
- 上游批次落定、本地智能体续完之后删影子（`completeResume`），此后带定向输入的请求落进第一条，
  目标是不是批次成员都一样；影子只在续跑被取消或抛错时留着（`abortResume` 不删），那时才走 `resumeReadyBatch`；
- `A2AAgentExecutor.failAndDrain`：`IllegalArgumentException` 的原文就是对外失败状态消息的正文。

## 装配

两端都是本 runtime 装配出来的真 A2A 服务端，中间走真 a2a-sdk 客户端与 JSON-RPC 报文，任务存储用
真的 `InMemoryTaskStore`。定向输入由入站适配层从文本片段解析，与生产同一条路。

## 每条怎样会失败

- 没有影子而带定向输入时交本地 → (a)(b)(c) 红；
- 本地智能体续跑完成后不删影子 → (c) 的两个目标不在批次里的参数红（落进 `resumeReadyBatch` 那一支）；
- 影子留着、成员都已落定时带定向输入交本地，目标不在批次里时不报 `TARGET_UNKNOWN`、或不按定向顺序报第一个，
  或目标都是批次成员时不以批次结果恢复本地智能体 → (e) 红；
- 不带定向输入的续接不再交本地（把这条改动扩大化）→ (d) 红。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")
pytest.importorskip("sse_starlette", reason="裸环境无 sse-starlette")


from agent_runtime.domain.remote.delegation import RemoteDelegation  # noqa: E402

REMOTE_AGENT = "remote-agent"
CALL_A, CALL_B = "call-a", "call-b"
NODE_A, NODE_B = "node-a", "node-b"
#: 本地智能体自己的中断（不是远端委派）。
LOCAL_INTERRUPT = "local-confirm"


# ── (e) 影子留着（续跑被取消或抛错）、成员都已落定时的定向输入 ─────────────────


@pytest.mark.parametrize(
    ("targets", "expected"),
    [
        pytest.param({"call-unknown": "x"}, ("REMOTE_TOOL_INPUT_TARGET_UNKNOWN", "call-unknown"), id="目标不在批次里"),
        pytest.param(
            {CALL_B: "y", "call-unknown": "x", "call-other": "z"},
            ("REMOTE_TOOL_INPUT_TARGET_UNKNOWN", "call-unknown"),
            id="按定向顺序报第一个不在批次里的",
        ),
        pytest.param({CALL_A: "6222"}, "ready", id="目标都是已落定的批次成员"),
        pytest.param({}, None, id="不带定向输入、锚点是本地中断交本地"),
    ],
)
def test_a_retained_settled_shadow_rejects_targets_outside_the_batch(
    targets: dict[str, str], expected: object
) -> None:
    """(e) 影子还在、成员都已落定（本地智能体续跑被取消或抛错后，上游 `abortResume` 不删影子）。

    期望值：目标不在批次里照上游 `resumeReadyBatch` 按定向顺序报第一个
    `REMOTE_TOOL_INPUT_TARGET_UNKNOWN`（正文为委托关联键）；目标都是批次成员时照上游 `resumeReadyBatch`
    以批次结果重新恢复本地智能体（执行端口答 `ReadyBatchResume`，结果集合见
    `test_remote_ready_batch_resume.py`）；不带定向输入、本轮锚点是本地智能体自己的中断时交本地（`None`）。
    走执行器真件与协议库的 `InMemoryTaskStore`，快照由成员落态写入。
    """
    from a2a.server.tasks import InMemoryTaskStore  # noqa: PLC0415
    from a2a.types.a2a_pb2 import Task  # noqa: PLC0415

    from agent_runtime.adapters.outbound.remote.batch_runner import (  # noqa: PLC0415
        RemoteBatchExecutor,
    )
    from agent_runtime.domain.remote.delegation import (  # noqa: PLC0415
        OUTCOME_COMPLETED,
        MemberOutcome,
        RemoteContinuationRejected,
    )

    executor = RemoteBatchExecutor(None, task_store=InMemoryTaskStore(), task_factory=Task)

    async def go() -> object:
        for call_id in (CALL_A, CALL_B):
            await executor._record_wait_state(  # pylint: disable=protected-access
                "parent-1", "local-agent",
                RemoteDelegation(tool_call_id=call_id, agent_id=REMOTE_AGENT, remote_task_id=f"rt-{call_id}"),
                MemberOutcome(tool_call_id=call_id, outcome=OUTCOME_COMPLETED, content="已完成"),
                round_id="round-1",
            )
        return await executor.waiting_member(
            parent_task_id="parent-1", agent_id="local-agent", tool_call_id=LOCAL_INTERRUPT,
            targeted_inputs=targets,
        )

    verdict = asyncio.run(go())
    if expected is None:
        assert verdict is None, verdict
        return
    if expected == "ready":
        from agent_runtime.ports.remote_batch import ReadyBatchResume  # noqa: PLC0415

        assert isinstance(verdict, ReadyBatchResume), verdict
        assert verdict.tool_call_ids == (CALL_A, CALL_B), verdict
        return
    assert isinstance(verdict, RemoteContinuationRejected), verdict
    assert (verdict.code, verdict.message) == expected, verdict
