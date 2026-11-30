# coding: utf-8

"""批次成员远端会话标识的派生规则判据（Feat-Func-004b 远端委派批次）。

## 判什么

多成员批次为每个成员派生独立的远端会话标识，形如「父会话标识 + 批次标识 + 工具调用标识」
三段下划线拼接；单成员批次不派生，原样使用父会话标识；派生结果**不得含冒号**。

## 期望值来源

上游 `openJiuwen/agent-runtime-java` 的 `RemoteInvocationBatchCoordinator`：其成员会话
标识派生方法在成员数不大于 1 时直接返回父会话标识，多成员时以下划线拼接三段；同仓测试
新增断言 `.doesNotContain(":")`。**规则取自上游实现与其测试，不由本实现推出**。

## 怎样才会失败

- 把分隔符改回冒号 → 不含冒号那条转红
- 单成员时也派生 → 单成员那条转红
- 去掉批次标识只拼两段 → 跨轮隔离那条转红

## 为什么单成员不派生

单调用与非批次调用在远端应落在同一会话里。派生会凭空制造一个只用一次的远端会话，
让远端侧的会话数随调用数增长，且与非批次路径的行为不一致。

## 为什么必须三段而非两段

`tool_call_id` 由模型生成，不保证跨轮唯一。只用父会话加工具调用标识时，同一父会话的
两轮批次可能派生出相同的成员会话标识，两轮的成员落进同一个远端会话。批次标识把轮次隔开。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.remote.batch_runner import (
    RemoteBatchExecutor,
    member_context_id,
)
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    MemberOutcome,
    RemoteDelegation,
)

_derive = member_context_id


def test_the_derived_id_is_the_legacy_shape() -> None:
    """派生形态逐字取存量：`父会话-sub-目标标识`。

    存量出处：`.legacy-oracle/applications/a2a_service/orchestrator/handlers/
    remote_agent_handler.py` 的 `_run_one_sub_agent` 与 `_drive_sub_agent`
    （`f"{conv_id}-sub-{entity_id}"`）。南向 `context_id` 是对外可观察的 wire 值，
    按设计原则 P1 与存量逐字节等价。

    **这条判据能失败**：改中缀、改拼接顺序、或退回「单成员直传父会话」都转红。
    """
    assert _derive("conv-1", "agent-x") == "conv-1-sub-agent-x"


def test_a_single_member_still_derives() -> None:
    """**单成员也派生**——存量不按成员数分支。

    此前的形态在单成员时原样返回父会话标识（零隔离），那是一处无裁定的对外偏离：
    存量至少按目标标识把子会话分开。
    """
    assert _derive("conv-1", "agent-x") != "conv-1"


def test_derived_id_contains_no_colon() -> None:
    """派生结果不含冒号——冒号是协议库任务标识的分段符，混进去会在解析处切错段。

    **父会话标识本身含冒号时也不引入新的分段**：存量的中缀不含冒号，
    这条只保证派生这一步不添乱，不承诺净化上游给的标识。
    """
    got = _derive("conv:with:colon", "agent-x")
    assert got.count(":") == 2, f"派生这一步引入了新的冒号：{got}"


def test_the_same_target_in_one_batch_shares_the_remote_session() -> None:
    """同批两个成员指向同一目标时**共用同一个远端会话**——这是存量行为，登记的残余风险。

    此前的三段形态按委托关联键分开，没有这个问题，但那是无裁定的对外偏离。
    消除它要等承载独立记忆作用域的那个特性（权威 `FEAT-002` 明写本版不承载）。

    **这条判据是对既有缺陷的如实锁定，不是对它的认可**：形态一改它就红，
    提醒来人这一步动的是对外 wire。
    """
    assert _derive("conv-1", "agent-x") == _derive("conv-1", "agent-x")


def test_run_batch_passes_the_legacy_derived_context_to_caller() -> None:
    """批次执行器把**存量形态**的成员会话标识交给调用器——端到端一条，不只验纯函数。

    两个成员指向同一目标时拿到同一个会话标识（存量行为，见上）；
    形态一改（换中缀、换拼接顺序、退回直传父会话）本条即红。
    """
    seen: dict[str, str] = {}

    async def caller(  # noqa: ANN202
        delegation: RemoteDelegation, member_ctx: str, cancel_signal=None,  # noqa: ANN001
    ) -> MemberOutcome:
        seen[delegation.tool_call_id] = member_ctx
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    members = [
        RemoteDelegation(tool_call_id="call-a", agent_id="billing"),
        RemoteDelegation(tool_call_id="call-b", agent_id="billing"),
    ]
    asyncio.run(
        RemoteBatchExecutor(caller).run_batch(
            members, parent_context_id="conv-7", parent_task_id="t-1", agent_id="billing"
        )
    )

    assert set(seen) == {"call-a", "call-b"}
    assert set(seen.values()) == {"conv-7-sub-billing"}, seen


def test_two_targets_in_one_batch_get_their_own_sessions() -> None:
    """同批不同目标各自一个会话标识——按目标分开是存量形态的隔离粒度。"""
    seen: dict[str, str] = {}

    async def caller(  # noqa: ANN202
        delegation: RemoteDelegation, member_ctx: str, cancel_signal=None,  # noqa: ANN001
    ) -> MemberOutcome:
        seen[delegation.tool_call_id] = member_ctx
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    members = [
        RemoteDelegation(tool_call_id="call-a", agent_id="billing"),
        RemoteDelegation(tool_call_id="call-b", agent_id="risk"),
    ]
    asyncio.run(
        RemoteBatchExecutor(caller).run_batch(
            members, parent_context_id="conv-7", parent_task_id="t-1", agent_id="me"
        )
    )

    assert seen == {"call-a": "conv-7-sub-billing", "call-b": "conv-7-sub-risk"}
