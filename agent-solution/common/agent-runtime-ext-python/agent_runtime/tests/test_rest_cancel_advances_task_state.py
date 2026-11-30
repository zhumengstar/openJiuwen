# coding: utf-8

"""自定义 REST 的取消须推进 Task 终态的判据（遵从上位：标准取消语义必须被复用）。

## 它锁的是什么

权威 `Technical-AF/docs/develop/02-features/FEAT-022-custom-rest-api-agent-service-entrypoint.md:185`
是 MUST：「取消或中断 | **必须保留标准取消或中断语义**；不得承诺强制中断底层模型、
HTTP 或框架阻塞调用。」同文 `:208`：「必须复用标准 Agent 执行、Task、错误、**取消**、
中断和租户上下文。」

修前 REST 的 `/cancel` 只做两件事：置进程内取消标志、解除本地寻址。
`RestTaskBinding.clear` 的注释写着「不删 Task：**Task 的终态由取消链路自己推进**」
——**而那条链路在 REST 这一侧不存在**：全仓唯一推进 `CANCELED` 的
`canceled_status_event` 只被协议库的 `AgentExecutor.cancel` 回调调用，
只有 A2A 的 `CancelTask` 才走得到。

存量在同一端点写终态（`.legacy-oracle/applications/a2a_service/
orchestrator/executor.py:384-397` 的 `update_task_status(task_id, "CANCELED")`）。

## 每条判据怎样会失败

- 取消不再推终态（退回只解除寻址）→ 第一条红
- 取消把 Task 删掉而不是推终态 → 第一条红（读不到 CANCELED）
- 取消之后仍能续接该会话 → 第二条红
"""
from __future__ import annotations

import asyncio

from a2a.types.a2a_pb2 import TASK_STATE_CANCELED, TASK_STATE_INPUT_REQUIRED

from agent_runtime.adapters.call_context import system_call_context
from agent_runtime.adapters.inbound.rest.task_binding import RestTaskBinding
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import RecordingTaskStore


def _binding_with_waiting_task() -> tuple[RestTaskBinding, RecordingTaskStore]:
    """造一个「该会话有一个处于等待输入的 Task」的初态。"""
    store = RecordingTaskStore()
    binding = RestTaskBinding(store, call_context=system_call_context())

    async def _setup() -> None:
        await binding.remember_interrupt(
            "conv-1",
            QueryChunk.of_interrupt(content="请补充手机号", interaction_id="anchor-1"),
        )

    asyncio.run(_setup())
    return binding, store


def test_cancel_advances_the_task_to_the_canceled_state() -> None:
    """取消之后，该会话的 Task 状态是 `CANCELED`。

    **这条判据能失败**：把取消退回「只解除寻址」立刻转红。
    """
    binding, store = _binding_with_waiting_task()

    saved = list(store.tasks.values())
    assert saved, "前提被破坏：中断没有落下 Task"
    assert saved[0].status.state == TASK_STATE_INPUT_REQUIRED, (
        f"前提被破坏：中断后的状态不是等待输入，而是 {saved[0].status.state}"
    )

    asyncio.run(binding.cancel("conv-1"))

    after = list(store.tasks.values())
    assert after, "取消把 Task 删掉了——终态应当可查，而不是消失"
    assert after[0].status.state == TASK_STATE_CANCELED, (
        f"取消后 Task 仍是 {after[0].status.state}，标准取消语义没有被复用"
    )


def test_cancel_also_stops_the_conversation_from_resuming() -> None:
    """取消之后该会话不再可续接——下一条消息不会被当成续接输入。"""
    binding, _store = _binding_with_waiting_task()

    assert asyncio.run(binding.recovery_point("conv-1")) == "anchor-1", (
        "前提被破坏：取消前本该可续接"
    )

    asyncio.run(binding.cancel("conv-1"))

    assert asyncio.run(binding.recovery_point("conv-1")) is None, (
        "取消后仍报可续接——下一条消息会被误判为续接输入"
    )


def test_a_wait_without_an_anchor_is_still_continuable() -> None:
    """等待点不带锚点时仍可续接：返回空串（不绑定锚点续接），不是 None（不可续接）。

    上游 `A2AAgentExecutor.execute` 只看 Task 是否处于要求输入，存储里的中断值可有可无。
    此前两者合成一个串，这类等待点的回答被入口当成新请求；先有锚点的等待、再来一个
    不带锚点的等待时尤其如此（2026-09-25 确认检视实测）。
    """
    store = RecordingTaskStore()
    binding = RestTaskBinding(store, call_context=system_call_context())

    async def _go() -> object:
        await binding.remember_interrupt("conv-1", QueryChunk.of_interrupt(content="第一问", interaction_id="node-1"))
        await binding.remember_interrupt("conv-1", QueryChunk.of_interrupt(content="远端成员要验证码"))
        return await binding.recovery_point("conv-1")

    assert asyncio.run(_go()) == ""
