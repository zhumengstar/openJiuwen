# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name


"""Slice 4 Tier1：openJiuwen agent-core Handler 接线契约。

用 stub Runner（产真实结构的 OutputSchema stand-in 流）+ ServeRequest 驱动，
断言：ctx→agent-core inputs 契约（query/conversation_id/user_id，react_agent.py:471/1490/
1514）、三形态驱动正确入口（run_agent_streaming vs run_workflow_streaming）、OutputSchema→
QueryChunk 经共享 adapter、协作取消、start 委托底层。非对外考卷——真实执行由集成/
E2E 盲判。asyncio.run 驱动，无 async 插件依赖。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.agentcore.handler import (
    DeepAgentHandler,
    ReActAgentHandler,
    WorkflowAgentHandler,
)
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ScriptedRunner


class _OutputSchema:
    """真实 agent-core OutputSchema{type,index,payload} 的忠实 stand-in（base.py）。"""

    def __init__(self, type_, payload, index=0):
        self.type = type_
        self.index = index
        self.payload = payload


class _StubResourceMgr:
    """资源管理器替身：只回答「这个标识是不是已登记的工作流」。"""

    def __init__(self, workflows) -> None:
        self._workflows = set(workflows)

    def get_workflow(self, workflow_id):  # noqa: ANN001,ANN201
        return workflow_id if workflow_id in self._workflows else None


class _StubRunner(ScriptedRunner):
    """带资源管理器的执行入口替身：适配器据资源登记判定标识是不是工作流（择取执行入口）。

    **替身必须有这一面**——真实框架正是这样登记工作流的，没有它就等于
    断言「所有标识都不是工作流」，那测的是另一件事。
    """

    def __init__(self, schemas, *, workflows=()) -> None:  # noqa: ANN001
        super().__init__(schemas)
        self.resource_mgr = _StubResourceMgr(workflows)


def test_react_handler_bridges_ctx_to_inputs_and_maps_stream():
    """执行上下文桥接为框架输入，框架的流映射回 `QueryChunk`。

    权威 `FEAT-002:41` MUST：当前版本通过本地框架处理器托管可经 Runner 执行的 Agent；
    `FEAT-002:95` 要求 Handler 一律通过 `query()`（同步）或 `streamQuery()`（异步）执行，
    即使底层框架是同步的也不例外。本判据核对这两步桥接的入参与出参都落在约定形态上。
    """
    async def _run():
        schemas = [
            _OutputSchema("llm_output", {"content": "片段", "result_type": "answer"}),
            _OutputSchema("answer", {"output": "最终答", "result_type": "answer"}),
        ]
        runner = _StubRunner(schemas)
        handler = ReActAgentHandler("agent-x", runner)
        ctx = ServeRequest.of_text("你好", conversation_id="conv-1", user_id="u1")
        results = [r async for r in handler.stream_query(ctx)]
        return results, runner.agent_call

    results, agent_call = asyncio.run(_run())
    agent_id, inputs = agent_call
    assert agent_id == "agent-x"
    # ctx → agent-core inputs 契约（真实 react_agent 读的键）
    assert inputs == {"query": "你好", "conversation_id": "conv-1", "user_id": "u1"}
    # OutputSchema 流 → QueryChunk 流（经共享 adapter）
    assert [r.type for r in results] == [QueryChunk.TYPE_CHUNK, QueryChunk.TYPE_CHUNK]
    assert results[1].content == "最终答"


def test_deep_agent_handler_uses_agent_streaming():
    async def _run():
        runner = _StubRunner([_OutputSchema("answer", {"output": "d", "result_type": "answer"})])
        handler = DeepAgentHandler("deep-x", runner)
        results = [r async for r in handler.stream_query(ServeRequest.of_text("q", conversation_id="c"))]
        return results, runner.agent_call, runner.workflow_call

    results, agent_call, workflow_call = asyncio.run(_run())
    assert agent_call is not None and workflow_call is None  # 走 run_agent_streaming
    assert results[0].is_final_answer


def test_workflow_handler_uses_workflow_streaming():
    async def _run():
        runner = _StubRunner([_OutputSchema("workflow_final", {"ans": "工作流完成"})], workflows={"wf-x"})
        handler = WorkflowAgentHandler("wf-x", runner)
        results = [r async for r in handler.stream_query(ServeRequest.of_text("go", conversation_id="c"))]
        return results, runner.workflow_call, runner.agent_call

    results, workflow_call, agent_call = asyncio.run(_run())
    assert workflow_call is not None and agent_call is None  # 走 run_workflow_streaming
    assert results[0].is_final_answer
    assert "工作流完成" in results[0].content


def test_consumer_aclose_stops_stream():
    async def _run():
        schemas = [_OutputSchema("llm_output", {"content": str(i)}) for i in range(5)]
        runner = _StubRunner(schemas)
        handler = ReActAgentHandler("a", runner)
        gen = handler.stream_query(ServeRequest.of_text("q", conversation_id="c"))
        first = await gen.__anext__()
        # 决策A（002 §2.3）：取消经**消费侧停止迭代 / aclose()** 传导，不设 cancel SPI。
        await gen.aclose()
        closed = True
        try:
            await gen.__anext__()
            closed = False
        except StopAsyncIteration:
            pass
        return first, closed

    first, closed = asyncio.run(_run())
    assert first.type == QueryChunk.TYPE_CHUNK
    assert closed is True  # aclose 后生成器终止，不再产出（取消生效）


def test_start_delegates_to_runner():
    async def _run():
        runner = _StubRunner([])
        handler = ReActAgentHandler("a", runner)
        await handler.start()
        return runner.started

    assert asyncio.run(_run()) is True


def test_missing_user_omits_user_id():
    async def _run():
        runner = _StubRunner([])
        handler = ReActAgentHandler("a", runner)
        _ = [r async for r in handler.stream_query(ServeRequest.of_text("q", conversation_id="c"))]
        return runner.agent_call[1]

    inputs = asyncio.run(_run())
    assert inputs == {"query": "q", "conversation_id": "c"}  # 无 user 时不塞 user_id


# ── 三类收敛为一类（权威 FEAT-002:63「不区分类型」）──────────────


def test_three_legacy_names_are_the_same_class():
    """三个旧名指向**同一个类**。

    权威明写适配器「接受任意 agent，不区分推理型／深度型／工作流型」。
    此前分三个子类，其中两个逐字重复，且调用方必须提前知道智能体是什么形态。

    **这条判据能失败**：把任一旧名改回独立子类立刻转红。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler

    assert ReActAgentHandler is AgentCoreHandler
    assert DeepAgentHandler is AgentCoreHandler
    assert WorkflowAgentHandler is AgentCoreHandler


def test_entry_chosen_by_framework_registry_not_by_class():
    """执行入口按**框架的资源登记**择取，不按调用方用了哪个名字。

    这是收敛之后的关键行为：同一个类，标识登记为工作流就走工作流入口，
    否则走通用入口。**调用方不必先分类**——它换个形态重新部署时，
    不该同时改一行装配代码。

    **这条判据能失败**：把择取改回按类型分支立刻转红——
    本判据用同一个类名跑出两种入口。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler

    async def _drive(runner, agent_id):
        handler = AgentCoreHandler(agent_id, runner)
        stream = handler.stream_query(ServeRequest.of_text("go", conversation_id="c"))
        return [r async for r in stream]

    # 同一个类、同一段调用代码，只因框架登记不同而走了不同入口
    wf_runner = _StubRunner([_OutputSchema("workflow_final", {"a": "1"})], workflows={"wf-1"})
    asyncio.run(_drive(wf_runner, "wf-1"))
    assert wf_runner.workflow_call is not None and wf_runner.agent_call is None, (
        "已登记为工作流的标识未走工作流入口"
    )

    agent_runner = _StubRunner([_OutputSchema("answer", {"output": "x", "result_type": "answer"})])
    asyncio.run(_drive(agent_runner, "agent-1"))
    assert agent_runner.agent_call is not None and agent_runner.workflow_call is None, (
        "未登记为工作流的标识未走通用入口"
    )


def test_missing_registry_falls_back_to_agent_entry():
    """框架不提供资源登记面时**退回通用入口**，不报错。

    通用入口是框架的主路径，工作流是其分支。判不出时走主路径——
    最坏是框架自己报「这不是一个智能体」，那比走错分支后得到一个语焉不详的空流
    可诊断得多。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler

    class _Bare:
        agent_call = None
        workflow_call = None

        def run_agent_streaming(self, agent_id, inputs, **kwargs):  # noqa: ANN001,ANN201
            self.agent_call = (agent_id, inputs)

            async def _gen():
                return
                yield

            return _gen()

    runner = _Bare()
    asyncio.run(_drain(AgentCoreHandler("x", runner)))
    assert runner.agent_call is not None, "无资源登记面时未退回通用入口"


async def _drain(handler):
    stream = handler.stream_query(ServeRequest.of_text("q", conversation_id="c"))
    return [r async for r in stream]


# ── 持续健康探测的「不跟进」判断（Feat-Func-002b-heterogeneous §13）──────
#
# 该项登记为**缺口但当前不跟进**，依据是两个权威事实：
# 权威把它列为 SHOULD 且明写「由后续版本补齐」；对标当前版本亦无 `isHealthy()`。
# 依据「上游未实现的不跟进」这条既定规则，本版不做。
#
# **判断本身要有判据守住**：那两个事实一旦变化（权威升为 MUST、或对标补齐了探测），
# 「不跟进」就失去依据，须重新评估。没有判据时，这种失效不会有任何东西提示。


def test_start_and_stop_are_implemented() -> None:
    """权威 SHOULD 的**可做部分**已实现：适配器有启动与停止。

    权威该条含两半：`start()`/`stop()` 生命周期（本版已实现）、
    持续健康探测（明写由后续版本补齐，本版不跟进）。
    只因后半不做就把前半也放着，是把「部分不跟进」误读成「整条不做」。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler

    for name in ("start", "stop"):
        assert callable(getattr(AgentCoreHandler, name, None)), f"缺 {name}"


def test_not_following_up_still_rests_on_upstream_facts() -> None:
    """「不跟进」的两个权威依据仍然成立。

    依据一：权威把持续健康探测列为 SHOULD 且明写「由后续版本补齐」。
    依据二：对标当前版本亦无运行时健康查询方法。

    二者任一变化，「不跟进」即失去依据——**本条会在那时转红**，
    提醒重新评估而不是继续搁置。

    权威仓不可得时跳过：不能因为读不到就假定依据仍成立。
    """
    import pathlib

    import pytest

    # **从本仓位置推导，不用 `Path.home()`**：CI 的家目录是 `/home/runner`，
    # 基准仓落在 `dirname(GITHUB_WORKSPACE)` 下——写死 home 会让这条依据核对
    # 在 CI 上以「本机无权威规格」静默跳过。
    workspace = pathlib.Path(__file__).resolve().parents[3]

    spec = (
        workspace / "Technical-AF/docs/develop/02-features"
        / "FEAT-002-heterogeneous-agent-framework-compatibility.md"
    )
    if not spec.is_file():
        pytest.skip("本机无权威规格，跳过依据核对")

    text = spec.read_text(encoding="utf-8")
    assert "持续健康探测由后续版本补齐" in text, (
        "权威不再声明「由后续版本补齐」——「不跟进」的第一条依据已变"
    )
    assert "无 `isHealthy()` 方法可供运行时" in text, (
        "权威不再记载对标缺少运行时健康查询——「不跟进」的第二条依据已变"
    )
