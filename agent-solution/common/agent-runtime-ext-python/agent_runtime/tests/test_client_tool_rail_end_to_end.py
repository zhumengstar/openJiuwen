# coding: utf-8

"""端侧工具轨经**真框架回调管理器**的端到端锚点（`FEAT-009:97`）。

## 为什么要这一组

此前全部判据都**直调** `rail.before_tool_call(ctx)`，绕开了框架的注册与分发。
两轮独立复核都指出同一件事：直调层面的断言测不到「这件事在生产上会怎样」——
拒绝抛出的异常正是在框架那一段被剥壳、被当成工具错误喂回模型的，
而直调判据完全看不见那一段。

本组把轨**注册进真的 `AgentCallbackManager`**，验证两件在直调层面看不出的事：

1. 真管理器**接受**我方的轨（按结构满足 `AgentRail`，不继承它）——
   契约一旦漂移，这里立刻红，而直调判据永远不会
2. 拒绝经**框架的上下文对象**表达（`request_force_finish`），
   不是抛一个会被剥壳吞掉的异常

## 它不做什么

**不驱动完整的模型循环**：那要真模型或一整套模型替身，代价远超收益，
且引入的不确定性会让判据变成偶发失败的源头。
本组守的是「轨与框架的接缝」，模型循环内部的行为由框架自己的判据负责。
"""
from __future__ import annotations

import asyncio
from typing import Any

from openjiuwen.core.session.interaction.interactive_input import InteractiveInput
from openjiuwen.core.single_agent.agent_callback_manager import AgentCallbackManager

from agent_runtime.adapters.outbound.agentcore.client_tool_rail import ClientToolRail
from agent_runtime.domain.client_tool_view import parse_client_tool_view
from agent_runtime.domain.context import ServeRequest


def _view(*names: str) -> Any:
    return parse_client_tool_view(
        ServeRequest(
            conversation_id="c-1",
            metadata={"clientTools": [{"name": n} for n in names]},
        )
    )


class _Agent:
    """框架注册轨时只要一个对象标识归属，不碰它的方法面。"""


def test_the_real_callback_manager_accepts_our_rail() -> None:
    """真框架的回调管理器**接受**我方的轨（`FEAT-009:97` 的落地前提）。

    我方轨按结构满足 `AgentRail` 而不继承它——**契约一旦漂移
    （框架加了必需方法、或改了签名），注册就会失败**。
    而全部直调判据都不经过注册，看不见这件事。

    ## 它守得住什么、守不住什么

    **守得住**：注册这一步能不能过。框架对轨的结构要求变了、
    `register_rail` 的签名变了、我方轨少了某个必需方法——这里都会红。

    **守不住**：注册之后框架内部记了什么。实测该管理器对裸对象注册
    无可观察副作用（`vars(manager)` 只有 `agent_id` 与 `event_namespace`，
    `vars(agent)` 为空），故本条只能断言「不抛」。

    要验「注册之后回调真的会被分发」得驱动完整的模型循环——
    那要真模型或一整套模型替身，代价远超收益（见 §12.3 的边界登记）。

    **`register_rail` 是协程函数，必须 await**：漏掉时那一句根本不执行，
    这条判据会测一个空场景而照样绿。本仓三次栽在漏 await 上，
    现有 `tools/unawaited_coroutine_guard.py` 按真实签名扫这一类。
    """
    manager = AgentCallbackManager(agent_id="a", event_namespace="ns")
    rail = ClientToolRail(
        conversation_id="c-1", view=_view("read_file"), resume_anchor="call-A"
    )
    # **必须 await**：`register_rail` 是协程函数，漏掉时那一句根本不执行，
    # 这条判据会测一个空场景而照样绿（独立复核 2026-08-18，009b R4-01）。
    asyncio.run(manager.register_rail(rail, _Agent()))


def test_a_rejection_travels_through_the_framework_context() -> None:
    """拒绝经**框架的上下文对象**表达，不是抛异常（`FEAT-009:97`）。

    抛出的异常会被框架的回调分发剥壳（`raise e.cause`），
    而 `ability_manager` 只特判 `ToolInterruptException`——
    其余一律转成 `Ability execution error: …` **喂回模型**，
    Agent 循环继续、Task 推进为 COMPLETED，非法请求被当成一次正常对话。

    本条用真管理器注册之后再触发拒绝，断言终止请求落在上下文上。
    """
    manager = AgentCallbackManager(agent_id="a", event_namespace="ns")
    rail = ClientToolRail(
        conversation_id="c-1", view=_view("read_file"), resume_anchor="call-A"
    )
    asyncio.run(manager.register_rail(rail, _Agent()))

    interactive = InteractiveInput()
    interactive.update("call-other", "别的调用的结果")

    class _ToolCall:
        id = "call-A"
        name = "read_file"

    class _Sess:
        session_id = "c-1"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx:
        _force_finish_request = None

        def request_force_finish(self, result: Any) -> None:
            self._force_finish_request = result

        session = _Sess()
        inputs = _Inputs()
        extra: dict = {"_resume_user_input": interactive}

    ctx = _Ctx()
    asyncio.run(rail.before_tool_call(ctx))

    finish = getattr(ctx, "_force_finish_request", None)
    assert finish is not None, (
        "注册进真管理器之后，拒绝仍没有落到框架的终止入口上"
    )
    assert finish.get("status") == "failed", f"终止结果没标失败：{finish}"


def test_every_declared_callback_takes_the_upstream_priority() -> None:
    """框架按事件取回调优先级：openjiuwen 0.1.19 起 `register_rail` 对每个声明的事件调
    `rail.callback_priority(event)`，此前只读 `priority`。本类按鸭子类型对接框架，缺这个成员时
    注册直接 `AttributeError`，请求以内部错误失败。

    每个声明的事件都取上游同值 70（上游 `ClientToolRail` 构造末尾 `setPriority(70)`）。
    不经真管理器断言，是为了在装 0.1.18 及以前框架的环境里同样判得出缺这个成员。
    """
    rail = ClientToolRail(
        conversation_id="c-1", view=_view("read_file"), resume_anchor="call-A"
    )
    events = list(rail.get_callbacks())
    assert events, "本轨至少要声明一个回调事件"
    assert {e: rail.callback_priority(e) for e in events} == dict.fromkeys(events, 70)
