# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""真实 AgentScope Agent 经本版适配件产出标准结果块（`FEAT-002:42`）。

## 这一层此前只有替身

两份 002b 详设（异构框架适配、本地框架适配）在第七轮被登记为
「无部署级验证载体」——部署级端到端没有一条脚本验它们，
现有证据只到单测层，**而单测跑在框架替身上，替身的行为是我们自己写的**。

本文件用**真实的 `agentscope.agent.Agent` 子类**（真基类、真 `Msg`、真 `TextBlock`）
驱动本版适配件，验「框架原生输出到标准结果块」这条映射面。

## 模型层用确定性桩，不是偷懒

权威 `FEAT-002:42` 要的是「包装宿主已构建的本地 Agent，把它的输出映射为
标准表面」——**要验的是映射层，不是 LLM 会不会答对**。
模型层引入真实推理只会让判据变成不确定的。真 LLM 那一维由
部署级端到端 `run-questioner-llm.sh` 承担，两者分工不同。

## AgentScope 2.0 的形态与权威描述不同

权威 `FEAT-002:42` 写的是 `Mono<Msg>` / `Flux<...>`——那是 **Java 版**
AgentScope 的 Reactor 类型。Python 版 2.0.6 没有可实例化的 `ReActAgent`
（`agentscope.types` 里只有 `ReActAgentHookTypes` 钩子类型），
对应物是 `agentscope.agent.Agent` 基类的 `reply` / `reply_stream`。
本文件按 Python 侧的真实形态验，差异登记在 `Feat-Func-002b-*` 的兼容章。
"""
from __future__ import annotations

import asyncio
from typing import Any

import pytest

agentscope = pytest.importorskip("agentscope", reason="未装 AgentScope，本维未查成")

from agentscope.agent import Agent  # noqa: E402
from agentscope.credential import CredentialBase  # noqa: E402
from agentscope.message import Msg, TextBlock  # noqa: E402
from agentscope.model import ChatModelBase, ChatResponse  # noqa: E402


class _DeterministicModel(ChatModelBase):
    """确定性模型桩：不打外部服务，让判据只测映射层。"""

    def __init__(self) -> None:
        super().__init__(
            credential=CredentialBase(), model="stub", parameters=None, stream=False  # type: ignore[arg-type]  # 框架类型名义不符，结构满足
        )

    async def _call_api(  # noqa: ANN401
        self,
        model_name: str,
        messages: list,
        tools: list | None = None,
        tool_choice: object | None = None,
        **kwargs: object,
    ) -> "ChatResponse":
        """基类的抽象方法。**本桩不走这条路**——它覆写的是 `__call__`，
        直接产出固定回答，`_call_api` 一次也不会被调到。补上它是为了不留
        「抽象方法未实现」，同时保留「真被调到就当场炸」这个信号。
        """
        raise NotImplementedError("确定性桩不打外部服务，不应走到 _call_api")


class _EchoAgent(Agent):
    """**真实的 AgentScope Agent**——真基类、真消息类型，只是回答固定。"""

    async def reply(  # type: ignore[override]  # 框架类型名义不符，结构满足
        self, inputs: object = None, structured_schema: object = None
    ) -> Msg:
        text = ""
        if isinstance(inputs, Msg) and inputs.content:
            text = inputs.content[0].text  # type: ignore[union-attr]  # 框架类型名义不符，结构满足
        elif isinstance(inputs, list) and inputs:
            text = inputs[-1].content[0].text
        return Msg(
            name=self.name,
            role="assistant",
            content=[TextBlock(type="text", text=f"账单共 12 笔（{text}）")],
        )


def _agent() -> Agent:
    return _EchoAgent(name="probe", system_prompt="p", model=_DeterministicModel())  # type: ignore[abstract]  # 框架类型名义不符，结构满足


def test_a_real_agentscope_agent_can_be_driven() -> None:
    """真实 AgentScope Agent 在本环境可构造、可驱动。

    **这是后面所有映射判据的前置**：它红了说明环境或版本形态变了，
    那时先看框架本身，不要去改映射层。
    """
    out = asyncio.run(_agent().reply(
        Msg(name="user", role="user", content=[TextBlock(type="text", text="查余额")])
    ))
    assert isinstance(out, Msg), f"真实 Agent 的返回不是 Msg：{type(out).__name__}"
    assert out.content[0].text.startswith("账单共 12 笔"), out.content[0].text  # type: ignore[union-attr]  # 框架类型名义不符，结构满足


def test_framework_output_maps_to_the_standard_result_block() -> None:
    """框架原生输出映射为标准结果块（`FEAT-002:42`）。

    **映射的是内容与角色，不是把框架类型透传出去**——
    `Msg` / `TextBlock` 是 AgentScope 的类型，不得出现在本版的对外结果里
    （原则「生态融入」：Python 生态绑定隔离在 adapter）。
    """
    from agent_runtime.adapters.outbound.framework.agentscope import (
        to_query_chunks,
    )

    out = asyncio.run(_agent().reply(
        Msg(name="user", role="user", content=[TextBlock(type="text", text="查余额")])
    ))
    chunks = to_query_chunks(out)

    assert chunks, "真实 Agent 的输出映射出零个结果块"
    texts = [c.content for c in chunks if c.content]
    assert any("账单共 12 笔" in t for t in texts), f"业务正文没进结果块：{texts}"
    for c in chunks:
        assert type(c).__name__ == "QueryChunk", (
            f"框架类型漏到了对外结果里：{type(c).__name__}"
        )


# ══════════════════════════════════════════════════════════════════
# 处理器：把真实 AgentScope Agent 接进本版的统一执行 SPI
# ══════════════════════════════════════════════════════════════════
#
# 上面那两条验的是**映射函数**，它够不着「这个框架能不能被本 runtime 托管」——
# 权威 `FEAT-002:42` 要的是「**包装**宿主已构建的本地 Agent」，
# 包装的产物必须落在统一执行 SPI 上，否则它进不了装配根、也起不了服务。


class _FailingAgent(Agent):
    """真实基类，但执行必抛——验失败语义（`FEAT-002:116`）。"""

    async def reply(  # type: ignore[override]  # 框架类型名义不符，结构满足
        self, inputs: object = None, structured_schema: object = None
    ) -> Msg:
        raise RuntimeError("模型服务不可达")


def _handler(agent: Agent | None = None):
    from agent_runtime.adapters.outbound.framework.agentscope import (
        AgentScopeAgentHandler,
    )

    return AgentScopeAgentHandler(agent or _agent(), agent_id="agentscope-probe")


def _request(text: str = "查余额"):
    from agent_runtime.domain.context import ServeRequest

    return ServeRequest(
        conversation_id="conv-agentscope",
        messages=[{"role": "user", "content": text}],
    )


async def _collect(handler, request) -> list:
    return [c async for c in handler.stream_query(request)]


def test_the_agentscope_handler_satisfies_the_execution_port() -> None:
    """包装的产物落在统一执行 SPI 上（`FEAT-002:42`「包装宿主已构建的本地 Agent」）。

    **不落在 SPI 上就等于没接进来**：装配根按 `AgentHandler` 装，
    组合根、生命周期、就绪探测全都问这个协议要方法。
    """
    from agent_runtime.ports.handler import AgentHandler

    handler = _handler()
    assert isinstance(handler, AgentHandler), "处理器不满足统一执行 SPI"
    for name in ("query", "stream_query", "start", "stop", "clear_session"):
        assert callable(getattr(handler, name, None)), f"缺权威五方法之一：{name}"


def test_streaming_a_real_agentscope_agent_produces_standard_chunks() -> None:
    """真实 AgentScope Agent 经处理器产出标准结果帧。

    **驱动的是真基类的 `reply`**，不是替身——`Msg` / `TextBlock` 由框架自己造，
    映射错了这条就红。
    """
    chunks = asyncio.run(_collect(_handler(), _request()))

    assert chunks, "真实 Agent 经处理器产出零帧"
    texts = [c.content for c in chunks if c.content]
    assert any("账单共 12 笔" in t for t in texts), f"业务正文没进结果帧：{texts}"
    for c in chunks:
        assert type(c).__name__ == "QueryChunk", (
            f"框架类型漏出了 adapter 层：{type(c).__name__}"
        )


def test_the_non_streaming_path_returns_the_same_answer() -> None:
    """非流式聚合与流式同源（SPI「实现可直接聚合自身 stream_query」）。

    **两条路径答案不一致是最难查的一类**：调用方按 `stream` 开关走不同分支，
    而两边各自都「有输出」，没有任何一侧会报错。
    """
    response = asyncio.run(_handler().query(_request()))

    assert "账单共 12 笔" in str(response.result), f"非流式没拿到业务正文：{response.result}"
    assert response.conversation_id == "conv-agentscope", (
        f"会话标识没带回：{response.conversation_id}"
    )


def test_a_framework_failure_becomes_an_error_frame_carrying_the_cause() -> None:
    """框架抛异常 → 错误帧，且保留异常因果（`FEAT-002:116`）。

    权威原文：该框架的本地 API「以 `Throwable` 表达执行失败，没有稳定的
    code-bearing error event 契约；adapter 必须映射为 `FAILED` 或 runtime 等价
    失败终态并**保留异常因果链**，但不承诺不存在的原生错误 code」。

    **两件事都要验**：异常不得穿透到调用方（那样它变成 500 而不是 FAILED），
    错误帧也不得把原因抹掉（那样现场只剩一句「执行失败」）。
    """
    chunks = asyncio.run(_collect(_handler(_failing_agent()), _request()))

    errors = [c for c in chunks if c.type == "error"]
    assert errors, f"框架抛异常却没产出错误帧：{[c.type for c in chunks]}"
    detail = str(errors[0].data)
    assert "模型服务不可达" in detail, f"错误帧把异常因果抹掉了：{detail}"


def _failing_agent() -> Agent:
    return _FailingAgent(name="broken", system_prompt="p", model=_DeterministicModel())  # type: ignore[abstract]  # 框架类型名义不符，结构满足


def test_only_the_latest_user_turn_is_handed_to_the_framework() -> None:
    """多轮请求只把**最后一条**用户消息交给框架。

    **这条是变异验证逼出来的**：上面那几条判据只摆一条消息，
    把「取最后一条」改成「取第一条」它们全绿——盲区，不是通过。

    为什么是最后一条：AgentScope 的会话历史由它自己的 memory 组件持有
    （宿主构建 Agent 时配的）。把本版的历史再灌一遍会造成重复上下文，
    而取错一端的后果是**框架回答上一轮的问题**，且外表完全正常。
    """
    from agent_runtime.domain.context import ServeRequest

    request = ServeRequest(
        conversation_id="conv-multi",
        messages=[
            {"role": "user", "content": "第一轮问的是天气"},
            {"role": "assistant", "content": "今天晴"},
            {"role": "user", "content": "第二轮问的是账单"},
        ],
    )
    chunks = asyncio.run(_collect(_handler(), request))
    texts = "".join(c.content for c in chunks if c.content)

    assert "第二轮问的是账单" in texts, f"交给框架的不是最后一轮：{texts}"
    assert "第一轮问的是天气" not in texts, f"把历史又灌了一遍：{texts}"


# ══════════════════════════════════════════════════════════════════
# 独立复核（2026-08-19）判不放行的五条，逐条落判据
# ══════════════════════════════════════════════════════════════════


def test_a_framework_failure_does_not_become_a_successful_answer() -> None:
    """框架失败不得在非流式路径上变成成功答案（`FEAT-002:136`）。

    权威逐字：「框架同步调用异常｜必须映射为 `FAILED`；**不得让异常绕过标准
    Task/error 表面**」。

    **上一版正是绕过了**：`query()` 把错误帧的 `message` 取出来装进
    `QueryResponse.result` 当正常答案返回，调用方拿到一次「成功」调用，
    内容是一句 `RuntimeError: 模型服务不可达`。

    两条判据合起来恰好绕开了那个分支——失败那条只走 `stream_query`，
    非流式那条只测成功路径。
    """
    with pytest.raises(Exception) as caught:  # noqa: PT011 —— 类型由实现定，此处只要求不静默
        asyncio.run(_handler(_failing_agent()).query(_request()))
    assert "模型服务不可达" in str(caught.value), (
        f"异常因果没传出来：{caught.value}"
    )


def test_the_adapter_emits_a_final_answer_frame() -> None:
    """产出流里必须有终答帧。

    「输出通过 `QueryChunk` 映射为 runtime 结果流」在 `FEAT-002:41`
    （本框架适配的那一条是 `:42`，它写的是「映射为 runtime query、stream、
    失败和暂停语义」）。两条相邻、都在讲映射——**引哪条就抄哪条的原文**。

    **不产终答帧的后果有两个，且都不报错**：
    A2A 完成终态不带答案（`adapters/inbound/a2a/executor.py` 只在
    `chunk.is_final_answer` 时记录终答），编排层非流式接口恒返回空串
    （`application/serve.py` 的 `query` 只累计终答块）。

    仓内另外三个出站处理器全都产终答帧——本件曾是唯一的例外。
    """
    chunks = asyncio.run(_collect(_handler(), _request()))

    finals = [c for c in chunks if c.is_final_answer]
    assert finals, f"没有终答帧：{[(c.type, c.content) for c in chunks]}"
    assert "账单共 12 笔" in finals[-1].content, f"终答帧不带正文：{finals[-1].content}"


def test_the_production_non_streaming_path_returns_the_answer() -> None:
    """经**编排层**的非流式路径拿得到答案。

    **上一版那条「两条路径同源」的判据测的不是生产路径**：它断言
    `AgentScopeAgentHandler.query()`，而生产上没有任何入口走它——
    标准 A2A 入口走 `ServeOrchestrator.stream_query`，宿主非流式接口走
    `ServeOrchestrator.query`。判据绿着，而真正的两条生产路径当时就是不一致的。
    """
    from agent_runtime.application.serve import ServeOrchestrator

    orchestrator = ServeOrchestrator(_handler())
    response = asyncio.run(orchestrator.query(_request()))

    assert "账单共 12 笔" in str(response.result), (
        f"编排层非流式路径拿到的是空答案：{response.result!r}"
    )


def test_each_conversation_gets_its_own_agent_instance() -> None:
    """会话标识必须被消费（`FEAT-002:35` MUST），落点是「按会话取实例」。

    **为什么落在这里**：AgentScope 2.0.6 的 `Agent.reply` 签名里没有会话参数
    （`(inputs, structured_schema)`），会话状态由构造期注入的 `AgentState` 承载——
    **实例本身就是会话作用域的**。把 `conversation_id` 交给框架的唯一形态，
    就是按它取不同的实例。

    不这么做的后果：宿主交进来的若是带 memory 的 Agent（`ReActAgent` 这一类，
    正是权威点名的适配对象），**所有会话共享同一份上下文**。
    """
    seen: list[str] = []

    def factory(conversation_id: str) -> Agent:
        seen.append(conversation_id)
        return _agent()

    from agent_runtime.adapters.outbound.framework.agentscope import (
        AgentScopeAgentHandler,
    )

    handler = AgentScopeAgentHandler(agent_factory=factory, agent_id="as-multi")
    asyncio.run(_collect(handler, _request()))
    asyncio.run(_collect(handler, _request()))          # 同会话：复用
    from agent_runtime.domain.context import ServeRequest

    asyncio.run(_collect(handler, ServeRequest(
        conversation_id="conv-other", messages=[{"role": "user", "content": "你好"}]
    )))

    assert seen == ["conv-agentscope", "conv-other"], (
        f"会话标识没有落到实例取用上：{seen}"
    )


def test_clearing_a_session_drops_that_conversation_state() -> None:
    """会话清理必须真的丢掉那一会话的框架侧状态（`FEAT-002:59`）。

    **空实现不算承接**：`clear_session` 不做事时，会话重置后的下一轮
    仍看得见旧对话——详设 A.6 写的「其释放由会话清理触发……两步都做才算清干净」
    对本适配件就不成立。
    """
    built: list[str] = []

    def factory(conversation_id: str) -> Agent:
        built.append(conversation_id)
        return _agent()

    from agent_runtime.adapters.outbound.framework.agentscope import (
        AgentScopeAgentHandler,
    )

    handler = AgentScopeAgentHandler(agent_factory=factory, agent_id="as-clear")
    asyncio.run(_collect(handler, _request()))
    asyncio.run(handler.clear_session("conv-agentscope"))
    asyncio.run(_collect(handler, _request()))

    assert built == ["conv-agentscope", "conv-agentscope"], (
        f"清理之后没有重建实例，旧上下文还在：{built}"
    )


#: `_MultiBlockAgent` 产出的块正文。**判据的期望值从这里导出，不是从被测代码推**——
#: 它是夹具自己定的输入，被测的是映射层与 A2A 投影怎么处置它。
_MULTI_BLOCKS = ("第一段：账单共 12 笔。", "第二段：最近一笔 6312.58 元。")


class _MultiBlockAgent(Agent):
    """一次产出**多个文本块**——`Msg.content` 是块序列，这是常见形态。"""

    async def reply(  # type: ignore[override]  # 框架类型名义不符，结构满足
        self, inputs: object = None, structured_schema: object = None
    ) -> Msg:
        return Msg(
            name=self.name,
            role="assistant",
            content=[TextBlock(type="text", text=x) for x in _MULTI_BLOCKS],
        )


class _ThinkingOnlyAgent(Agent):
    """只产出思考块、**没有任何业务文本**——`ReActAgent` 一类框架的常见形态。"""

    async def reply(  # type: ignore[override]  # 框架类型名义不符，结构满足
        self, inputs: object = None, structured_schema: object = None
    ) -> Msg:
        from agentscope.message import ThinkingBlock

        return Msg(
            name=self.name,
            role="assistant",
            content=[ThinkingBlock(type="thinking", thinking="我在想")],
        )


def test_the_final_answer_frame_carries_the_whole_answer_not_just_the_last_block() -> None:
    """终答帧带的是**完整答案**，不是最后一个增量。

    `QueryChunk.of_final_answer` 的语义是完整终答，而共用聚合件的规则是
    「终答优先，没有终答就拼增量」——**两者相扣的前提是终答自带全文**。
    交最后一块时，多块产出的前面几段被终答顶掉：A2A 完成终态的 message
    只剩最后一段，编排层非流式路径同样只拿到最后一段。

    仓内另外三个处理器交的都是全文。

    **取样形态过窄是根因**：原判据只摆单块产出，多块这一维没测过。
    独立复核 2026-08-19b（N1）用真实框架产两块实测到它。
    """
    agent = _MultiBlockAgent(  # type: ignore[abstract]  # 框架类型名义不符，结构满足
        name="multi", system_prompt="p", model=_DeterministicModel()  # type: ignore[abstract]  # 框架类型名义不符，结构满足
    )
    chunks = asyncio.run(_collect(_handler(agent), _request()))

    finals = [c for c in chunks if c.is_final_answer]
    assert finals, f"没有终答帧：{[(c.type, c.content) for c in chunks]}"
    answer = finals[-1].content
    assert "第一段：账单共 12 笔。" in answer, f"终答丢了前面的内容：{answer!r}"
    assert "第二段：最近一笔 6312.58 元。" in answer, f"终答缺最后一段：{answer!r}"


def test_a_round_with_no_business_text_is_not_settled_as_completed() -> None:
    """一轮没有任何业务文本产出时**不得结算成完成态**（`FEAT-002:140`／`:102`）。

    权威 `FEAT-002:140`：流关闭但无 terminal event，必须映射为 `INTERRUPTED`
    或失败，**不能映射为 completed**；同文 `:102`：未知原生结果类型必须失败
    或被显式过滤，**不得以空 completed 掩盖**。

    本件此前对非文本块一律静默丢弃、让流正常结束，执行器随后补 COMPLETED——
    正是被明禁的那一种。对照 agent-core 那侧：同族形态是**显式过滤 + 告警**。

    **取样形态过窄是根因**：判据只摆了「有文本产出」这一种。
    独立复核 2026-08-19b（N7）用只含思考块的产出实测到它。
    """
    from agent_runtime.domain.result import QueryChunk

    agent = _ThinkingOnlyAgent(  # type: ignore[abstract]  # 框架类型名义不符，结构满足
        name="thinker", system_prompt="p", model=_DeterministicModel()  # type: ignore[abstract]  # 框架类型名义不符，结构满足
    )
    chunks = asyncio.run(_collect(_handler(agent), _request()))

    assert chunks, "零业务文本时产出空流——执行器会据此补一个 COMPLETED"
    kinds = [c.type for c in chunks]
    assert QueryChunk.TYPE_CHUNK not in kinds or not any(c.content for c in chunks), (
        f"没有业务文本却产出了内容帧：{[(c.type, c.content) for c in chunks]}"
    )
    assert kinds[-1] in (QueryChunk.TYPE_ERROR, QueryChunk.TYPE_INTERRUPT), (
        f"零业务文本的一轮以 {kinds[-1]} 收尾——它会被结算成完成态，"
        f"而权威明禁「以空 completed 掩盖」：{[(c.type, c.data) for c in chunks]}"
    )


def test_the_execution_context_identity_reaches_the_framework() -> None:
    """执行上下文的身份字段要交给框架（`FEAT-002:35` MUST）。

    权威逐字要求 adapter 消费 `ServeRequest` 的七个字段：
    `tenantId`、`userId`、`conversationId`（兼任 session）、`messages`、
    `stream`、`spaceId`、`metadata`（透传 Map）。

    此前只消费了两个（`conversation_id` 走取实例、`messages` 走正文），
    其余四项零命中——**框架侧拿不到调用者是谁、在哪个空间**，
    宿主在 Agent 里配的按租户策略、按空间取数据都无从生效。

    落点是 `Msg.metadata`（该框架 2.0.6 的消息自带这个字段，实测可带任意映射）。
    `stream` 不进去：它是本 runtime 的出流形态，不是框架的输入。

    独立复核 2026-08-19b（N8）实测到这个缺口。

    **这条判据能失败**：把身份透传去掉立刻转红。
    """
    from agent_runtime.adapters.outbound.framework.agentscope import _to_native_input
    from agent_runtime.domain.context import ServeRequest

    native = _to_native_input(ServeRequest(
        conversation_id="conv-x", tenant_id="t-9", user_id="u-7", space_id="sp-3",
        messages=[{"role": "user", "content": "查余额"}],
        metadata={"trace_id": "tr-1"},
    ))

    carried = getattr(native, "metadata", None) or {}
    assert carried.get("tenantId") == "t-9", f"租户没交给框架：{carried}"
    assert carried.get("userId") == "u-7", f"用户没交给框架：{carried}"
    assert carried.get("spaceId") == "sp-3", f"空间没交给框架：{carried}"
    assert carried.get("conversationId") == "conv-x", f"会话标识没交给框架：{carried}"
    assert carried.get("trace_id") == "tr-1", (
        f"宿主的透传映射没带过去：{carried}——权威把 metadata 列为「透传 Map」"
    )


# ══════════════════════════════════════════════════════════════════
# 取样面：多块 × 零产出 × content 缺失 × 对外面发几份
# ══════════════════════════════════════════════════════════════════
#
# 前两轮复核连着点名同一个机制——**取样形态过窄**。第三轮它以三种形态复现，
# 其中两条（R2／R3）都是「只量被点名的那一个读数，没回头量完整形态」。
# 这一组按复核的建议**先把取样面补齐再改实现**：
# 帧序对不对是一回事，**对外面收到几份**是另一回事。


class _NoContentAgent(Agent):
    """`reply` 返回一个**没有 `content` 的对象**。

    本适配件的文档串自己声明入参域是「`Msg`，或任何带 `content` 序列的对象」——
    「拿到的对象没有 content」就在它声明的域之内。
    """

    async def reply(  # type: ignore[override]  # 框架类型名义不符，结构满足
        self, inputs: object = None, structured_schema: object = None
    ) -> Msg:
        return None  # type: ignore[return-value]  # 就是要造这个形态


def test_an_object_without_content_is_not_settled_as_completed() -> None:
    """`reply` 返回的对象**没有 `content`** 时同样不得以空完成收尾。

    上一轮的整改加在「有 content 但一个文本块都没有」那一支上，
    而**它前面还有一支提前返回空表**——拿到的对象没有 `content`（含返回 `None`）时，
    产出空流、流正常结束、执行器补 COMPLETED，正是权威明禁的那一种。

    **同族入口未闭合的又一例**：修了被点名的那一支，相邻分支原样。
    """
    from agent_runtime.domain.result import QueryChunk

    agent = _NoContentAgent(  # type: ignore[abstract]  # 框架类型名义不符，结构满足
        name="empty", system_prompt="p", model=_DeterministicModel()  # type: ignore[abstract]  # 框架类型名义不符，结构满足
    )
    chunks = asyncio.run(_collect(_handler(agent), _request()))

    assert chunks, "没有 content 的返回产出空流——执行器会据此补一个 COMPLETED"
    assert chunks[-1].type in (QueryChunk.TYPE_ERROR, QueryChunk.TYPE_INTERRUPT), (
        f"以 {chunks[-1].type} 收尾——它会被结算成完成态：{[(c.type, c.data) for c in chunks]}"
    )


def test_every_frame_carries_the_upstream_event_name() -> None:
    """内容帧的事件名**逐字等于上游的取值**，不是「非空即可」。

    **上一版判的是「非空」，那个考核面宽到分不出对错**：独立复核第六轮 G4 实测——
    把映射换成 `lambda block: "zzz-nonsense"`，全量 2255 条判据零条转红、
    部署级 7/7 通过。于是「透传框架的语义」这句话没有任何东西在守。

    取值抄上游的作业（用户 2026-08-19 裁定「抄 Java 版实现的作业」）：
    `agent-solution@common` 的 `AgentScopeEventMapper.java` 把文本增量映射为
    `answer_delta`，全仓事件名取值只有 `answer_delta`／`tool_call`／`__interaction__` 三个。

    此前本件写的是 `text`——**存量与上游两侧都不存在的形态**：
    存量在这条出口上的兜底逐字是 `thought`
    （`applications/a2a_service/channels/mobile_bank_channel.py` 与 `channels/normalizer.py`），
    上游的三个取值里也没有 `text`。
    """
    chunks = asyncio.run(_collect(_handler(), _request()))

    assert chunks, "零帧"
    content = [c for c in chunks if c.type == "chunk" and not c.is_final_answer]
    assert content, f"一个内容帧都没有：{[(c.type, c.event_type) for c in chunks]}"
    for chunk in content:
        assert chunk.event_type == "answer_delta", (
            f"内容帧的事件名是 {chunk.event_type!r}，上游逐字是 'answer_delta'——"
            "取值不等值的断言分不出「透传了语义」与「随手编了个名字」"
        )


def test_a_block_of_an_unknown_type_produces_no_frame() -> None:
    """**本 runtime 不认识的原生块类型，不产帧**——按上游的白名单做法。

    上一版这条判据测的是相反的事（「没类型的块也要走兜底拿到事件名」），
    而那个前提本身是错的：有兜底就意味着任何块都能产出帧，
    而权威 `FEAT-002:102` 要求未知原生结果类型**必须失败或被显式过滤**。
    上游的实现正是白名单——认识的四类各有映射，其余 `return Optional.empty()`。

    **不产帧不等于静默**：整轮一个认得出的块都没有时，
    下游那一支把它映射为失败帧，不会以空完成收尾。
    这条判据同时锁住这个衔接——它是「显式过滤」与「以空 completed 掩盖」的分界。
    """
    from agent_runtime.adapters.outbound.framework.agentscope import to_query_chunks

    class _Bare:
        """一个没有 type 的内容块——框架换版本时可能出现的形态。"""
        text = "无类型的正文"

    class _Msg:
        content = [_Bare()]

    chunks = to_query_chunks(_Msg())

    assert len(chunks) == 1 and chunks[0].type == "error", (
        f"未知块类型没有被映射为失败：{[(c.type, c.event_type, c.content) for c in chunks]}"
    )


def test_a_typed_block_outside_the_whitelist_gets_no_event_name() -> None:
    """**有类型但不在白名单里**的块，同样拿不到事件名。

    这条是变异验证逼出来的，本会话第四次栽在同一形态：把白名单的默认值
    从空串改回 `"text"`，上面三条判据**全绿**——它们摆的块要么是 `type="text"`
    （命中白名单，走不到默认值），要么根本没有 `type`
    （在类型判断那一步就提前返回了，也走不到默认值）。
    **只有「有 type 且未命中」这一格能走到 `.get(kind, default)` 那一行。**

    `thinking` 是这一格的真实形态：`ReActAgent` 一类框架产思考块，
    它有正文、有类型，而本 runtime 的对外面上没有它对应的事件名。
    """
    from agent_runtime.adapters.outbound.framework.agentscope import _event_name

    class _Thinking:
        type = "thinking"
        text = "我在想"

    assert _event_name(_Thinking()) == "", (
        "白名单外的块拿到了事件名——那意味着有兜底值，"
        "而兜底会让「框架产出了本 runtime 不认识的东西」静默通过"
    )


def test_a_known_block_type_is_not_dropped_by_the_whitelist() -> None:
    """白名单不许把**认识的**块类型一起挡掉——零误伤那一半。

    没有这一条，一个「什么都不认」的实现同样能通过上一条：
    所有块都被过滤、所有产出都变成失败帧，而判据只会说「未知块被正确过滤了」。
    """
    from agent_runtime.adapters.outbound.framework.agentscope import to_query_chunks

    class _Msg:
        content = [TextBlock(type="text", text="认得出的正文")]

    chunks = to_query_chunks(_Msg())

    kinds = [c.type for c in chunks]
    assert "error" not in kinds, (
        f"认识的文本块被白名单挡掉了：{[(c.type, c.event_type, c.content) for c in chunks]}"
    )
    assert any(c.event_type == "answer_delta" for c in chunks), (
        f"认识的文本块没拿到上游事件名：{[(c.type, c.event_type) for c in chunks]}"
    )


def test_the_native_input_takes_the_query_from_the_domain_rule() -> None:
    """送进框架的本轮输入，用**领域方法那一份规则**，不在适配层再写一遍。

    这一条被独立复核连记四轮，而四轮里判据一条都没转红——因为此前的判据
    只喂「角色写作小写 `user`、`content` 是普通字符串、且必有一条 user」的消息，
    那正是两份规则**恰好一致**的那一格。三处不等价各配一格取样：

    | 取样 | 适配层旧实现 | `ServeRequest.last_user_query()` |
    |---|---|---|
    | 角色写作 `"User"` | 送空串（大小写敏感，一条都匹配不上） | 取到该条 |
    | 最后一条 user 的 `content` 是 `None` | 送字符串 `"None"` | 跳过，回退到前一条 user |
    | 一条 user 都没有 | 送空串 | 回退到最后一条有内容的 |

    第二格尤其难看：框架会收到四个字符的 `"None"` 当作用户提问。
    """
    seen: list[str] = []

    class _Capture(Agent):
        async def reply(  # type: ignore[override]  # 框架类型名义不符，结构满足
            self, inputs: object = None, structured_schema: object = None
        ) -> Msg:
            assert isinstance(inputs, Msg)
            seen.append(str(inputs.content[0].text))  # type: ignore[union-attr]
            return Msg(name=self.name, role="assistant",
                       content=[TextBlock(type="text", text="ok")])

    cases: list[tuple[list[dict[str, Any]], str]] = [
        ([{"role": "User", "content": "大写角色"}], "大写角色"),
        ([{"role": "user", "content": "前一条"}, {"role": "user", "content": None}], "前一条"),
        ([{"role": "assistant", "content": "只有助手说过话"}], "只有助手说过话"),
    ]
    for messages, expected in cases:
        seen.clear()
        agent = _Capture(name="cap", system_prompt="p", model=_DeterministicModel())  # type: ignore[abstract]  # 框架类型名义不符，结构满足
        from agent_runtime.domain.context import ServeRequest

        request = ServeRequest(conversation_id="conv-rule", messages=messages)
        asyncio.run(_collect(_handler(agent), request))
        assert seen == [expected], (
            f"messages={messages} 送进框架的是 {seen}，领域规则给的是 {expected!r}——"
            "适配层又写了一份自己的选择规则"
        )


def test_text_only_form_parts_reach_the_native_message_and_plain_text_stays_bare():
    """自定义 REST 入口只带文本表单字段时，文本片段也进消息元数据（FEAT-036 R-RT-4）；
    纯文本请求照旧不带片段键。与 agent-core 适配件 `_put_parts` 同一规则。
    """
    from agent_runtime.adapters.outbound.framework.agentscope import (
        PARTS_METADATA_KEY,
        _to_native_input,
    )
    from agent_runtime.domain.context import ServeRequest
    from agent_runtime.domain.message_part import KIND_TEXT, MessagePart

    note = MessagePart(kind=KIND_TEXT, text="附注")
    form = _to_native_input(ServeRequest.of_parts("hi", [note], text_parts_are_content=True))
    plain = _to_native_input(ServeRequest.of_text("hi"))

    assert (getattr(form, "metadata", None) or {}).get(PARTS_METADATA_KEY) == [note]
    assert PARTS_METADATA_KEY not in (getattr(plain, "metadata", None) or {})
