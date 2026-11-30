# coding: utf-8
# 模块级 fixture 与判据形参同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name

"""续接远端等待链的**真实链路**判据：续轮携带原远端任务标识，先续远端、再续本地智能体。

## 权威依据

- `CL-6906cdb16370`（远端交互式中断投影，MUST）：远端 Task 进入 `INPUT_REQUIRED` 时，
  本地把等待点投影到本地 Task，客户端通过本地 Task 续接；
  `CL-435fc9704bee`（多轮交互，MUST）：同一 Task 支持顺序发生多轮 `WORKING -> INPUT_REQUIRED -> WORKING`；
  `FEAT-008` 的远端交互边界一节把「本地到远端的续接」划给远端调用特性（原文写作 FEAT-005）。
- 上游 L2 `Feat-Func-019` 的行为承诺：只在全部成员可生成结果时调用本地智能体的恢复；
  上游 `RemoteInvocationBatchMapper` 的 `snapshot` 为非等输入成员存 `result`、`restore` 读回、
  `resolution` 遍历全部成员组结果。
- 上游 L2 `Feat-Func-008` §1.2（能力对齐矩阵）「同 Task 续接」行：「Runtime 必须先恢复原本地或远端等待链」；
  「当前实例内恢复」行：「远端场景通过已有 Task 绑定续接对应远端等待点」。
- 上游 L2 `Feat-Func-019` §5.2.1（A2A Client 状态与结果契约）：「续轮携带该成员的 `remoteTaskId`」。
- 上游实现 `A2AEnabledServeOrchestrator.tryResumePending` 先于 `runAgentAndCaptureInterrupt`，
  `RemoteInvocationBatchCoordinator.start` 以 `member.remoteTaskId` 构造 `RemoteCall`。

## 为什么必须走真实链路

此前远端中断投影的判据挂在 `adapters/outbound/remote/remote_tool.py` 上，
而那个件已废弃、生产零调用点。本片两端都用本 runtime 装配出来的真 A2A 服务端，
中间走真 a2a-sdk 客户端与 JSON-RPC 报文，任务存储用真的 `InMemoryTaskStore`：
「续轮报文里有没有任务标识」「远端协议库会不会因此新建一个 Task」这两件事
都发生在协议库内部，替身跨不过去。

## 每条断言怎样会失败

- 续轮不经远端、直接把用户原文交给本地智能体 → 发往远端的请求只有一条，(a) 红；
  远端原 Task 停在 `INPUT_REQUIRED`，(c) 红；本地智能体收到的是用户原文，(e) 红。
- 续轮经远端但不带任务标识 → 远端协议库按「非同 Task」新建第二个 Task，(a)(b)(c) 红。
- 先续本地智能体、后续远端 → 本地智能体拿不到远端结果，(e) 红。
- 续轮建投射轨按「已有远端标识」抑制委派边，或不带入首轮远端标识 → (f) 红。
- 续轮成员再次要求输入时等待态没有写回批次快照 → 第三轮找不到远端等待点，(g) 红。
- 两个远端成员同轮要求输入、续轮挑其中一个续发 → 以半个批次恢复本地智能体，(h) 红。
- 首轮已完成的成员不把回灌值写进批次快照，或续轮不把它们带回回灌 → 本地智能体只拿到等输入那一个
  成员的结果，(i) 红。
"""
from __future__ import annotations

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")
pytest.importorskip("sse_starlette", reason="裸环境无 sse-starlette")


from agent_runtime.domain.remote.delegation import RemoteDelegation  # noqa: E402

REMOTE_AGENT = "remote-agent"
TOOL_CALL_ID = "call-1"


def test_continuation_rail_publishes_the_delegation_edge_once_with_the_first_round_identity() -> None:
    """(f) 续轮照发一次委派边，产物标识与首轮相同；续轮远端回来的标识与首轮不一致即判协议错误。

    上游每次远端调用新建一个观察者，「委派边已发」是观察者的实例字段，发不发只看它，
    与成员有没有 `remoteTaskId` 无关（`RemoteInvocationBatchCoordinator` 的 `MemberEventObserver`
    与 `observeRemoteTask`）；上游 L2 `Feat-Func-027` §3.1（直接下游流式事件投射）：
    「delegation 只在 observer 生命周期内发布一次」。续轮是一次新调用，于是照发。
    产物标识的期望值取上游 `publishDelegation` 的拼法 `"delegation:" + 父任务 + ":" + 远端任务`。

    续轮建轨带入首轮远端标识的用途是一致性校验（`CL-83fbc8173752`；上游 `observeRemoteTask`
    先比对成员已有的 `remoteTaskId`）。

    **这条判据能失败**：续轮建轨按「已有远端标识」抑制委派边 → 续轮那一条转红；
    续轮建轨不带入首轮标识 → 不一致那一条转红。
    """
    from agent_runtime.adapters.outbound.remote.agent_event_rail import (  # noqa: PLC0415
        RemoteProtocolError,
    )
    from agent_runtime.adapters.outbound.remote.batch_context import (  # noqa: PLC0415
        reset_batch_context,
        set_batch_context,
    )
    from agent_runtime.adapters.outbound.remote.member_caller import (  # noqa: PLC0415
        build_event_rail_for,
    )

    continued = RemoteDelegation(
        tool_call_id=TOOL_CALL_ID, agent_id=REMOTE_AGENT, remote_task_id="remote-task-1"
    )
    token = set_batch_context({"parent_task_id": "parent-1", "agent_id": "local-agent"})
    try:
        first = build_event_rail_for(
            RemoteDelegation(tool_call_id=TOOL_CALL_ID, agent_id=REMOTE_AGENT)
        )
        again = build_event_rail_for(continued)
        mismatched = build_event_rail_for(continued)
    finally:
        reset_batch_context(token)
    assert first is not None and again is not None and mismatched is not None

    first_edges = first.observe_remote_task("remote-task-1")
    again_edges = again.observe_remote_task("remote-task-1")
    assert len(first_edges) == 1, "首轮应发一条委派边"
    assert len(again_edges) == 1, "续轮是一次新调用，应照发一条委派边"
    expected_id = "delegation:parent-1:remote-task-1"
    assert [e.data["artifactId"] for e in first_edges + again_edges] == [expected_id, expected_id]
    assert again.observe_remote_task("remote-task-1") == [], "同一次调用内只发一次"
    with pytest.raises(RemoteProtocolError):
        mismatched.observe_remote_task("remote-task-2")
