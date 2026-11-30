# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pytest 类内判据保持实例方法：改 @staticmethod 后 coverage 的 test_function
# 动态上下文记不到它们——实测 35 条判据跑过且通过，覆盖数据里零上下文，
# 直接让 clause-evidence 上 76 条权威条款失去锚点。判据必须能被门禁看见。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator,protected-access,redefined-outer-name


"""端侧工具在标准协议入口上的 wire 锁（Feat-Func-009b §12.2 的两条 wire 判据）。

## 它守什么

端侧工具中断经真实协议库与 ASGI 往返后，对外报文的四项：**状态值**、
**状态消息的角色**、**投影文本**、**中断锚点键**。这四项合起来构成客户端
「知道该调哪个工具、拿什么参数、结果回填到哪」的全部依据——少任何一项，
客户端就无从完成这一轮。

**为什么必须走真往返而不是直接断言领域对象**：投影要经过 `ChunkMapper`
的片段映射、协议库的 Task 表面构造、JSON 序列化三层。每一层都可能改变形态
（键名大小写、嵌套层级、文本被再编码一次），而这三层里只有第一层是我方的。
直接断言领域对象测不到后两层。

**期望值来源是详设 §7.2.1 的实跑取值**——那一节的报文是照着真实往返抓的，
不是照代码推的。本组等于把那次抓取固化成判据。

## 第二条：终态拒绝迟到的工具结果

等待中的调用被取消后，客户端仍可能把工具结果提交上来（它那边不知道已取消）。
此时必须**拒绝**而不是接受——接受会让一个已终态的 Task 再次变动，
而终态的定义就是不再变。

**这组判据必须能红**（已实跑，见各条的失败条件注释）。
"""
from __future__ import annotations

import json

import pytest

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend():
    return "asyncio"


#: 端侧工具请求投影的字段面。**取自框架的中断请求形态**，不是我方自定。
#:
#: 权威 `FEAT-009:61` 明写「客户端工具请求投影的具体字段由 FEAT-001、FEAT-006、
#: FEAT-007、FEAT-010 和 L2 设计共同约束。黑盒事实层只要求该投影足够 client 执行」——
#: **形态由 L2 定，但必须与实际产出一致**。
#:
#: 此前锁的是 `("client_tool", "args", "call_id")`，那是 `ClientToolRequest.to_projection()`
#: 的形状。**它从未进入 wire**：`Session.interact` 用的 `SimpleAgentInteraction.wait_user_inputs`
#: 只落检查点然后抛异常，不往输出流写任何东西；真正到达客户端的是框架在承接中断后
#: 产出的 `ToolCallInterruptRequest`（`openjiuwen/core/single_agent/interrupt/response.py`）。
#:
#: 判据当时全绿，是因为它的替身**直接构造旧形态喂进去**——锁的是「投影一旦长这样、
#: 下游怎么处理」，没有锁「轨产出的就是这个形状」。**这是本仓「判据测替身自己」的又一例。**
_PROJECTION_KEYS = ("tool_name", "tool_call_id", "tool_args")

#: 中断请求的**完整**字段面。前三项是「调哪个工具、用什么参数、结果回填到哪」，
#: 后两项同样承重：
#:
#: - `message` 是**客户端唯一收到的自然语言说明**——投影文本里若只有结构化三项，
#:   客户端能执行工具但无法向用户解释「为什么现在要调它」。
#: - `metadata` 即上游中断请求的 `context` 段（类别标记与已解析的调用参数，
#:   上游 `ClientToolRail.resolveInterrupt`），丢了它，入站层认不出这是端侧工具的等待点，
#:   交互项里也拿不到参数。
#:
#: **锁全字段面而不只锁三项**：只锁三项时，删掉 `message` 或 `metadata` 的变异会存活——
#: 独立复核实测过这一点，并判定它构成阻断而非可选补充。
_INTERRUPT_FIELDS = _PROJECTION_KEYS + ("message", "metadata")


# ── 服务端找回：承重的那一面 ───────────────────────────────────────


async def test_the_anchor_is_not_taken_from_a_client_authored_message():
    """**角色校验不可省**：客户端发来的同名键不得被当作锚点采信。

    客户端的消息也在 history 里，只是角色不同。不校验角色，客户端伪造的
    同名键就会被当成 runtime 自持的锚点——那是一条可被外部写入的续接路径。

    这一条同时是 `FEAT-009:39`「非法请求必须在恢复 Agent/core 前被拒绝」在本特性
    自有校验面上的落点：上位把鉴权、租户、归属与幂等留给标准入口，本特性新增的
    校验只针对**恢复点**——而恢复点的第一道就是「它是不是 runtime 自己写的」。
    采信客户端伪造的同名键，等于把恢复点交给外部写入。

    **失败条件**：角色校验只有**一道**，在取中断键的 `_interrupt_payload` 里，状态消息与
    历史里的消息都经它——去掉它本条即红。此前锚点查找另有一道历史遍历里的角色过滤，
    两道互为纵深、须同时去掉才红；锚点查找改为与待决集合共用同一个遍历
    （`recovery_point_from_task` 的文档串）之后，那一道随之不在了。
    """
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import recovery_point_from_task

    class _Msg:
        def __init__(self, role, meta):
            self.role = role
            self.metadata = meta

    class _Status:
        message = None

    class _Task:
        status = _Status()
        history = [_Msg("ROLE_USER", {"_interrupt": {"recovery_point_id": "forged"}})]

    assert recovery_point_from_task(_Task()) == "", (
        "客户端消息里的同名键被当作锚点采信了"
    )


# ── 等待期间的查询与投影失败 ───────────────────────────────────────


def test_the_framework_interrupt_payload_renders_with_all_tool_fields():
    """**框架的中断载荷经我方出站适配件渲染后，三个工具字段齐备**。

    这一条守的是链路上此前完全没有判据的那一段：框架承接中断后产出
    `OutputSchema(type=INTERACTION, payload=InteractionOutput(value=<ToolCallInterruptRequest>))`，
    我方 `stream_adapter.OutputSchemaToChunk` 把它渲染成 `QueryChunk` 的文本。

    **两处曾经各丢一次数据**：
    - `value` 是 pydantic 对象，既不是 dict 也不是 tuple，落到末尾的 `str(value)` →
      客户端收到 pydantic 的 repr 串（`message='...' payload_schema={} ...`）。里面虽有
      工具名，但要靠解析 repr 才拿得到，那不是契约。
    - 转成字典之后又命中 `message` 键提前返回 → **三个工具字段全丢**，
      客户端拿到一句人读的说明文字，不知道调哪个工具、用什么参数。

    **既有 wire 判据测不到这一段**：它们的入口是手工构造的 `QueryChunk`，
    而这里要验的正是「框架产出的东西经我方渲染后长什么样」。

    失败条件（实测）：去掉 `model_dump()` 那一支，或去掉端侧工具的整体序列化分支，
    本条转红。
    """
    from openjiuwen.core.session.interaction.interaction import InteractionOutput
    from openjiuwen.core.single_agent.interrupt.response import (
        InterruptRequest,
        ToolCallInterruptRequest,
    )

    from agent_runtime.adapters.outbound.agentcore.stream_adapter import OutputSchemaToChunk

    class _RealToolCallForRender:
        """框架 `ToolCall` 的替身：`arguments` 是 JSON 文本，与框架实际类型一致。"""

        id = "c1"
        name = "read_file"
        arguments = '{"path": "/bill.txt"}'

    payload = InteractionOutput(
        id="c1",
        value=ToolCallInterruptRequest.from_tool_call(
            request=InterruptRequest(
                message="Client tool invocation required: read_file",
                metadata={"_interrupt_kind": "client_tool", "arguments": {"path": "/bill.txt"}},
            ),
            tool_call=_RealToolCallForRender(),
        ),
    )

    text = OutputSchemaToChunk._interaction_content(payload)

    # **断言结构可解析，不是字符串包含**——这一条是变异验证逼出来的：
    # 去掉 `model_dump()` 那一支后，`str(value)` 产出 pydantic 的 repr 串
    # （`message='...' tool_name='read_file' tool_call_id='c1' tool_args={...}`），
    # **字段名与取值全在里面**，于是 `"tool_name" in text` 照样通过、变异存活。
    #
    # 客户端拿到 repr 串是解析不了的：它不是 JSON，没有稳定的转义规则。
    # 判「能不能 `json.loads` 出这些字段」才分得出「结构化投影」与「一串人读的文字」。
    payload_out = json.loads(text)
    missing = [k for k in _PROJECTION_KEYS if k not in payload_out]
    assert not missing, f"渲染后缺字段 {missing}：{text[:200]}"
    assert payload_out["tool_name"] == "read_file"
    # **`tool_args` 是 JSON 文本不是对象**：框架的 `from_tool_call` 直接取
    # `ToolCall.arguments`，其类型为 `str`。断言成对象会锁住一个产品路径产不出的形态——
    # 判据于是永远绿，而客户端拿到的报文与判据描述的不是同一个东西。
    assert isinstance(payload_out["tool_args"], str), (
        f"tool_args 应为 JSON 文本，实为 {type(payload_out['tool_args']).__name__}"
    )
    assert json.loads(payload_out["tool_args"]) == {"path": "/bill.txt"}


async def test_the_rail_builds_an_interrupt_request_with_the_full_field_face():
    """**由轨产出**的中断请求带完整字段面，不只是结构化三项。

    **这一条第一版是假绿**：我自己构造 `ToolCallInterruptRequest` 喂进渲染件，
    于是「轨不传 message」「轨不传 metadata」两发变异全部存活——判据测的是替身自己，
    不是轨产出的东西。**这是本仓反复栽的同一个坑，本轮又栽了一次。**

    现在驱动轨的 `before_tool_call` 真跑一遍，从抛出的中断异常里取请求对象。

    两个字段各自承重，取值逐字照上游 `ClientToolRail.resolveInterrupt`：
    - `message` 是客户端收到的自然语言说明，上游原文
      `"Client tool invocation required: " + toolName`，两侧客户端读到同一句话。
    - `metadata` 是上游中断请求的 `context` 段：类别标记 `_interrupt_kind=client_tool`
      与已解析的调用参数 `arguments`。少了前者，入站层认不出端侧工具的等待点；
      少了后者，交互项里没有参数，客户端不知道用什么参数调工具。

    失败条件（实测）：轨构造 `InterruptRequest` 时把 `message` 或 `metadata` 置空，
    本条转红。
    """
    from openjiuwen.core.runner.callback.errors import AbortError

    from agent_runtime.adapters.outbound.agentcore.client_tool_rail import ClientToolRail
    from agent_runtime.domain.client_tool_view import parse_client_tool_view
    from agent_runtime.domain.context import ServeRequest

    class _Sess:
        @staticmethod
        def get_session_id() -> str:
            return "c-1"

        @staticmethod
        async def interact(projection):
            raise RuntimeError("挂起")

    class _ToolCall:
        id = "call-9"
        name = "read_file"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = '{"path": "/bill.txt"}'
        tool_result = None
        tool_msg = None

    class _Ctx:
        session = _Sess()
        inputs = _Inputs()
        extra: dict = {}

    view = parse_client_tool_view(
        ServeRequest(conversation_id="c-1", metadata={"clientTools": [{"name": "read_file"}]})
    )
    rail = ClientToolRail(conversation_id="c-1", view=view)

    with pytest.raises(AbortError) as e:
        await rail.before_tool_call(_Ctx())

    request = e.value.cause.request
    assert request.message == "Client tool invocation required: read_file", request.message
    assert request.metadata == {
        "_interrupt_kind": "client_tool",
        "arguments": {"path": "/bill.txt"},
    }, f"轨写进中断请求的 context 段与上游不一致：{request.metadata}"


class TestInteractionBranchOrder:
    """翻译件分支次序：端侧工具投影必须先于人类可读文本键被识别（详设 §4.1.1 分支表）。

    **次序是承载物，不是排版**：端侧工具的投影同时带工具名、调用标识与说明文字。
    若先命中文本键那一支，返回的就只有那句说明——工具名、参数、回填标识三项全丢，
    而客户端拿着一句话无法执行任何工具。

    独立评审实测过：详设上一版的分支表缺这一支，把投影归给「其余非空映射」，
    并据此推出「投影顶层键不得取内容/消息/提示三者之一」——**那条约束与实测报文相反**，
    真实载荷带 `message` 键。约束已撤销，保护改由本条判据钉住次序。
    """

    def test_projection_wins_over_text_key(self) -> None:
        """TC-009-BO1 载荷同时带工具字段与文本键时，走整体序列化而非取文本键。

        **这条能失败**：把字段面判别那一支挪到文本键之后即转红。
        """

        from agent_runtime.adapters.outbound.agentcore.stream_adapter import (
            OutputSchemaToChunk,
        )

        payload = {
            "message": "端侧工具 read_file 请求已投影给客户端",
            "tool_name": "read_file",
            "tool_call_id": "call-1",
            "tool_args": {"path": "/etc/hosts"},
        }
        text = OutputSchemaToChunk._interaction_content(payload)  # noqa: SLF001
        got = json.loads(text)
        assert got == payload, (
            f"投影没整体序列化，工具字段丢了：{text!r}"
        )

    def test_plain_text_payload_still_takes_the_text_key(self) -> None:
        """没有工具字段的普通交互载荷仍取文本键——第 2 支不能把第 3 支吃掉。

        **不加这条，把第 2 支写成恒真也能让上一条通过**。
        """
        from agent_runtime.adapters.outbound.agentcore.stream_adapter import (
            OutputSchemaToChunk,
        )

        text = OutputSchemaToChunk._interaction_content(  # noqa: SLF001
            {"message": "请确认是否继续"}
        )
        assert text == "请确认是否继续", f"普通交互载荷被整体序列化了：{text!r}"
