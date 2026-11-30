# coding: utf-8
# pytest 类式判据与端口替身：判据方法与替身方法实现的是协议契约，
# 必须保持实例方法——上游 Java 侧实现接口的方法同样不能是 static（G.CLS.07 对其不成立）。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator


"""远端成员超时的对外文案与存量一致的判据（对外兼容）。

## 它锁的是什么

远端成员超时时，对外收敛边界的情境键取值必须是存量那个**固定字面量**
`sub agent timeout`，而不是本仓内部的中文原文或错误码。

修前 `agent_runtime/adapters/inbound/rest/projection.py` 写作
`frame.get("content") or _TIMEOUT_WIRE_TEXT`——字面量只在 `content` 为空时才顶上。
而本仓最主要那条超时路径（协调件的超时窗）产的是
`QueryChunk.of_error("远端调用超时", code="REMOTE_TIMEOUT")`，`content` 非空，
于是内部中文原文直接上了对外面：

    对外投射 {'event':'node_end','status':'timeout','error':'远端调用超时'}

与本仓自己立过的红线（内部原文只进日志）相反，也与存量不一致。

## 期望值来源（存量，不由被测代码推出）

`.legacy-oracle/applications/a2a_service/orchestrator/handlers/
remote_agent_handler.py:876-882`：子智能体族的超时产出点落在
`except asyncio.TimeoutError:` 里，发
`{"event":"node_end","status":"timeout","error":"sub agent timeout"}`
——**无任何条件分支**。同文 `:663-668` 的工作流族同形（写死 `"workflow timeout"`）。
即存量该位不是兜底值，是唯一值。

## 为什么必须走真实链路

修前那条缺陷是三段接起来才显形的：协调件产的错误块**有正文** → 归结时正文进
`content` → 投射处的 `or` 于是取了正文。任何一段用替身短路，缺陷都不出现——
独立复核指出，全量判据与部署级 E2E 当时都是绿的。

故本判据只把远端 A2A 客户端（外部世界的边界）与被托管处理器换成替身，
协调件、单成员调用件、批次执行件、编排层、REST 投影全部是生产实现，
超时由协调件自己的超时窗真实触发。

## 每条判据怎样会失败

- 投射处退回「取不到才用」→ 第一条红（对外面上出现内部中文原文）
- 内部错误码泄漏到对外面 → 第二条红
- 内部原文不再进日志 → 第三条红（诊断能力丢失，与对外收窄是两件事）
"""
from __future__ import annotations

import asyncio
import logging
from typing import Any

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.adapters.outbound.remote.config import (
    RemoteAgentConfig,
    RemoteEndpoint,
)
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import RemoteDelegation
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler

SUB_TASK_PATH_META_KEY = ServeRequest.SUB_TASK_PATH_META_KEY

#: 存量对子智能体超时的固定字面量。**从存量抄来，不从被测代码读**。
_EXPECTED_WIRE_TEXT = "sub agent timeout"

#: 本仓内部那条超时错误的正文与错误码。它们**不得出现在对外面**。
_INTERNAL_TEXT = "远端调用超时"
_INTERNAL_CODE = "REMOTE_TIMEOUT"

#: 远端比这个窗口慢，超时窗才会真的触发。
_TIMEOUT_S = 0.02


class _SlowRemoteClient:
    """比超时窗更慢的远端客户端替身——链路上唯一的外部世界边界。"""

    def __init__(self) -> None:
        self.cancelled = False

    @staticmethod
    async def stream(message, *, context_id="", metadata=None, **_kw):  # noqa: ANN001, ANN003, ANN201
        await asyncio.sleep(_TIMEOUT_S * 20)
        yield QueryChunk.of_final_answer("这一帧永远来不及")

    async def cancel(self) -> None:
        self.cancelled = True


class _DelegatingHandler(ConformingHandler):
    agent_id = "root-agent"

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        if request.is_resume:
            yield QueryChunk.of_final_answer("父答")
            return
        yield QueryChunk.of_interrupt(
            delegation=RemoteDelegation(
                tool_call_id="call-1", agent_id="planner", node_id="n1"
            )
        )


def _end_frame() -> dict[str, Any]:
    """跑一轮完整链路，取自定义 REST 出口上那一帧收敛边界的内层载荷。"""
    async def _go() -> dict[str, Any]:
        directory = RemoteAgentDirectory()
        directory.mark_available("planner", "https://planner/a2a/", [{"id": "plan"}])
        coordinator = RemoteCallCoordinator(
            RemoteAgentConfig(
                endpoints=(
                    RemoteEndpoint("planner", "https://planner/a2a/", timeout_s=_TIMEOUT_S),
                )
            ),
            directory,
            lambda url, **_: _SlowRemoteClient(),
        )
        member_caller = RemoteMemberCaller(coordinator)
        executor = RemoteBatchExecutor(member_caller)
        executor.attach_caller(member_caller)
        orchestrator = ServeOrchestrator(_DelegatingHandler(), batch_runner=executor)

        request = ServeRequest(
            conversation_id="conv-timeout",
            metadata={SUB_TASK_PATH_META_KEY: ["root-agent"]},
        )
        channel = MobileBankChannel()
        ends: list[dict[str, Any]] = []
        async for chunk in orchestrator.stream_query(request):
            envelope = channel.format_event(
                chunk, agent_id="agent-x", conversation_id="conv-timeout", elapsed=0.1
            )
            if envelope is None:
                continue
            inner = envelope["custom_rsp_data"].get("data")
            if isinstance(inner, dict) and inner.get("event") == "node_end":
                ends.append(inner)
        assert len(ends) == 1, f"应恰有一帧收敛边界，实得 {len(ends)}：{ends}"
        return ends[0]

    return asyncio.run(_go())


def test_the_timeout_wire_text_is_the_legacy_literal() -> None:
    """超时的对外文案是存量那个固定字面量，不是内部中文原文。"""
    end = _end_frame()

    assert end.get("status") == "timeout", (
        f"远端超时的落态应是 `timeout`，实得 {end.get('status')!r}：{end}"
    )
    assert end.get("error") == _EXPECTED_WIRE_TEXT, (
        f"超时的对外文案应是存量字面量 {_EXPECTED_WIRE_TEXT!r}，实得 {end.get('error')!r}。"
        f"存量那位在 `except asyncio.TimeoutError:` 里写死、无条件分支——"
        f"它不是兜底值而是唯一值，「取不到才用」这个形态本身就会让内部原文上 wire"
    )


def test_no_internal_wording_or_code_reaches_the_wire() -> None:
    """整帧里不出现任何内部原文与内部错误码。

    与上一条分开：上一条盯的是那一个键取值对不对，本条盯的是**整帧任何位置**
    都不许漏内部措辞——修前那条缺陷正是从一个没人盯的键上漏出去的。
    """
    serialized = repr(_end_frame())

    assert _INTERNAL_TEXT not in serialized, (
        f"内部中文原文 {_INTERNAL_TEXT!r} 出现在对外帧里：{serialized}"
    )
    assert _INTERNAL_CODE not in serialized, (
        f"内部错误码 {_INTERNAL_CODE!r} 出现在对外帧里：{serialized}"
    )


class _TimingOutCaller:
    """按端口方法面写、调用即抛超时的协调件——**第二条超时来源**。

    同一个对外落态有两条来源，只锁一条不够：

    | 来源 | 走哪条分支 |
    |---|---|
    | 本仓协调件的超时窗 | 产错误块 → 归结规则按**错误码**分类 |
    | 端口实现方直接抛 `TimeoutError` | 成员调用的 `except` 分支按**异常类型**分类 |

    上面三条判据只覆盖第一条。第二条的分类若退化（超时并进兜底失败类），
    对外落态会从 `timeout` 变成 `failed`——集成方按存量词表分流时分不出这两种。

    **这里用替身是形态本身要求的，不是图省事**：`RemoteAgentCaller` 明写允许鸭型
    满足（给宿主注入自有实现留的口子），而宿主的实现完全可能让超时直接抛出，
    而不是像本仓协调件那样在内部捕获并转成错误块。本判据要的正是那一种。
    """

    async def call(  # noqa: ANN201
        self, agent_id, message, *, context_id="", metadata=None,  # noqa: ANN001
        session_context=None, on_remote_task_id=None, cancel_signal=None,  # noqa: ANN001
        event_rail=None, parts=(), task_id="",  # noqa: ANN001
    ):
        for _ in ():  # 使其成为异步生成器，与端口的返回形态一致
            yield
        raise asyncio.TimeoutError("宿主实现的远端调用超时")


def test_a_timeout_raised_by_the_port_implementation_still_lands_as_timeout() -> None:
    """端口实现方直接抛出的超时，对外落态仍是 `timeout`，不是兜底的失败态。"""
    async def _go() -> dict[str, Any]:
        member_caller = RemoteMemberCaller(_TimingOutCaller())
        executor = RemoteBatchExecutor(member_caller)
        executor.attach_caller(member_caller)
        orchestrator = ServeOrchestrator(_DelegatingHandler(), batch_runner=executor)

        request = ServeRequest(
            conversation_id="conv-timeout-2",
            metadata={SUB_TASK_PATH_META_KEY: ["root-agent"]},
        )
        channel = MobileBankChannel()
        ends: list[dict[str, Any]] = []
        async for chunk in orchestrator.stream_query(request):
            envelope = channel.format_event(
                chunk, agent_id="agent-x", conversation_id="conv-timeout-2", elapsed=0.1
            )
            if envelope is None:
                continue
            inner = envelope["custom_rsp_data"].get("data")
            if isinstance(inner, dict) and inner.get("event") == "node_end":
                ends.append(inner)
        assert len(ends) == 1, f"应恰有一帧收敛边界，实得 {len(ends)}：{ends}"
        return ends[0]

    end = asyncio.run(_go())
    assert end.get("status") == "timeout", (
        f"成员调用内部抛出的超时，对外落态应是 `timeout`，实得 {end.get('status')!r}：{end}。"
        f"并进兜底失败类之后，按存量词表分流的集成方分不出「超时」与「其他失败」"
    )
    assert end.get("error") == _EXPECTED_WIRE_TEXT, (
        f"这条来源的对外文案也应是存量字面量 {_EXPECTED_WIRE_TEXT!r}，实得 {end.get('error')!r}"
    )


def test_the_internal_wording_still_reaches_the_log(caplog: Any) -> None:
    """内部原文仍要进日志——对外收窄不等于把诊断能力一起收掉。

    没有这条，把内部原文整个删掉同样能让上面两条通过，而那会让超时排障
    只剩一个对所有超时都相同的字面量。
    """
    with caplog.at_level(logging.INFO):
        _end_frame()

    logged = "\n".join(record.getMessage() for record in caplog.records)
    assert _INTERNAL_TEXT in logged or _INTERNAL_CODE in logged, (
        "内部超时原文与错误码都没有进日志——对外面收窄之后，"
        "这条路径上就再没有任何地方能分辨「哪一种超时」了"
    )
