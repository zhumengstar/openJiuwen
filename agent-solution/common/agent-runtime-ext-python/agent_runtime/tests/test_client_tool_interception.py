# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name


"""端侧工具**调用被拦截并投影给客户端**（`FEAT-009:33`／`:34`／`:42` 在轨上的落点）。

## 与另外几组的分工

轨那组锁「工具面进了模型入参」——那只解决**看得见**。本组锁**调得动**：
模型选中一个端侧工具后，runtime 必须拦下它、把请求投影给客户端、拿回结果作为
工具结果交回执行链路，而**不是在服务端执行它**（`FEAT-009:42`）。

两者缺一不可，且缺后者时故障形态很隐蔽：工具面完全正确、判据全绿，
而 Agent 一旦真去调用就落进框架的常规执行路径，找不到可执行体。
复核报告 §9.1 把这一类叫「只测东西存在，没测东西被用上」。

## 形态取自上游

`ClientToolRail.beforeToolCall`（`:119-142`）：先按会话归属过滤、判入参类型，
取工具调用标识与工具名；命中本轨可见工具则校验两者非空、身份一致，再转中断投影。
我方的投影载体是端侧工具替身既有的那条路径（`ClientToolRequest.to_projection()`
经会话交互挂起、`ClientToolOutcome.from_raw` 归一），不另造一套。

## 短路执行靠什么成立

框架在触发本钩子之后会读回 `ToolCallInputs.tool_result`——填了它就不再走真实执行
（`openjiuwen/core/single_agent/ability_manager.py` 的 `execute`）。这是本组
「服务端零执行」那几条断言的机制基础。
"""
from __future__ import annotations

import pytest

pytest.importorskip("openjiuwen")

from openjiuwen.core.single_agent.rail.base import ToolCallInputs  # noqa: E402

from agent_runtime.adapters.outbound.agentcore.client_tool_rail import (  # noqa: E402
    ClientToolRail,
)
from agent_runtime.domain.client_tool_view import parse_client_tool_view  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402

pytestmark = pytest.mark.anyio

_CONV = "conv-intercept"


@pytest.fixture
def anyio_backend():
    return "asyncio"


class _Session:
    """会话替身：记录投影出去的内容，按预设回灌客户端结果。"""

    def __init__(self, session_id=_CONV, outcome=None, fail=False):
        self.session_id = session_id
        self.projected = []
        self._outcome = outcome if outcome is not None else {"status": "success", "value": "页面正文"}
        self._fail = fail

    async def interact(self, projection):
        self.projected.append(projection)
        if self._fail:
            raise RuntimeError("投影通道故障")
        return self._outcome


class _Ctx:
    def __init__(self, inputs, session=None):
        self.inputs = inputs
        self.session = session if session is not None else _Session()


class _ToolCall:
    def __init__(self, id_="call-1", name="readCurrentPage"):
        self.id = id_
        self.name = name


def _rail(*names, conversation_id=_CONV):
    view = parse_client_tool_view(ServeRequest(
        conversation_id=conversation_id,
        metadata={"clientTools": [{"name": n, "description": f"{n} 描述"} for n in names]},
    ))
    return ClientToolRail(conversation_id=conversation_id, view=view)


def _inputs(tool_name="readCurrentPage", args=None, call_id="call-1"):
    return ToolCallInputs(
        tool_call=_ToolCall(id_=call_id, name=tool_name),
        tool_name=tool_name,
        tool_args=args if args is not None else {"selector": "#main"},
    )


# ── 命中：拦截、投影、回灌 ──────────────────────────────────────────────


async def test_a_visible_client_tool_call_is_projected_instead_of_executed():
    """模型调用端侧工具时，请求被**投影给客户端**而不是在服务端执行。

    这是 `FEAT-009:42`（runtime 不直接访问客户端本地工具）在调用这一侧的落点：
    判据断言投影确实发出去了，且工具结果**逐字来自客户端回灌的那份**——
    服务端若自己算出了什么，这个等式就不成立。

    失败条件（实测）：钩子不填 `tool_result`，框架会走真实执行路径，本条转红。
    """
    rail, inputs = _rail("readCurrentPage"), _inputs()
    ctx = _Ctx(inputs)

    await rail.before_tool_call(ctx)

    assert ctx.session.projected == [
        {"client_tool": "readCurrentPage", "args": {"selector": "#main"}, "call_id": "call-1"}
    ]
    assert inputs.tool_result == "页面正文"


async def test_an_abnormal_outcome_comes_back_as_a_tool_result_not_a_failure():
    """客户端返回异常分类时，它仍作为**工具结果**交回，不是执行失败。

    `FEAT-009:38` 明写 runtime 不应仅因结果表示失败就把 Task 置为失败。
    落地形态是分类被渲染进结果文本、控制流不变——判据据此断言拿到的是带分类
    前缀的结果，而不是一个抛出。
    """
    rail = _rail("readCurrentPage")
    inputs = _inputs()
    ctx = _Ctx(inputs, session=_Session(outcome={"status": "rejected", "value": "用户拒绝"}))

    await rail.before_tool_call(ctx)

    assert inputs.tool_result == "[rejected] 用户拒绝"


async def test_the_projection_carries_the_model_supplied_arguments():
    """模型给的入参原样投影出去——客户端据它执行本地工具。

    丢掉入参的话，客户端收到一个没有参数的请求，只能猜或报错。
    """
    rail = _rail("readCurrentPage")
    inputs = _inputs(args={"selector": "#bill", "format": "text"})
    ctx = _Ctx(inputs)

    await rail.before_tool_call(ctx)

    assert ctx.session.projected[0]["args"] == {"selector": "#bill", "format": "text"}


# ── 不命中：不是本轨的事 ────────────────────────────────────────────────


async def test_a_server_tool_call_is_left_alone():
    """调用的不是本次视图里的工具时，一概不碰。

    **这条守的是「不越界」**：轨拦下服务端工具会让那个工具永远调不通，
    而故障表现为「工具没反应」，排查时看不出是被一条无关的轨截走了。
    """
    rail = _rail("readCurrentPage")
    inputs = _inputs(tool_name="serverSearch")
    ctx = _Ctx(inputs)

    await rail.before_tool_call(ctx)

    assert ctx.session.projected == []
    assert inputs.tool_result is None


async def test_a_call_from_another_request_is_left_alone():
    """会话归属不符时不拦——**并发下这条是承重的**。

    轨注册在实例上，注册期间任何并发请求的工具调用都会进到本轨的方法里。
    不校验归属，A 请求的端侧工具调用会被 B 的轨截走并投影到 B 的客户端。

    失败条件（实测）：去掉归属校验，本条转红。
    """
    rail = _rail("readCurrentPage", conversation_id="conv-A")
    inputs = _inputs()
    ctx = _Ctx(inputs, session=_Session(session_id="conv-B"))

    await rail.before_tool_call(ctx)

    assert ctx.session.projected == []
    assert inputs.tool_result is None


async def test_a_context_without_a_session_is_left_alone():
    """拿不到会话标识时不拦——认它等于放弃归属这一维。"""
    rail = _rail("readCurrentPage")
    inputs = _inputs()
    ctx = _Ctx(inputs, session=None)
    ctx.session = None

    await rail.before_tool_call(ctx)

    assert inputs.tool_result is None


async def test_an_empty_view_never_intercepts():
    """空视图不拦任何调用——未携带工具面的调用与没有本能力时逐字相同。"""
    rail = ClientToolRail(conversation_id=_CONV, view=parse_client_tool_view(
        ServeRequest(conversation_id=_CONV)
    ))
    inputs = _inputs()
    ctx = _Ctx(inputs)

    await rail.before_tool_call(ctx)

    assert ctx.session.projected == []
    assert inputs.tool_result is None


# ── 身份校验：防结果错配 ────────────────────────────────────────────────


async def test_a_call_whose_identity_does_not_match_is_rejected():
    """工具调用自带的名字与入参声明的名字不一致即拒。

    对齐上游 `ClientToolRail.beforeToolCall` 的 `Pending client tool identity mismatch`
    那道。它防的是**结果错配**：拿着 A 的调用标识提交 B 的工具结果，
    执行链路会把 B 的产出当成 A 的答案继续推理，而两者毫不相干。

    本版无同轮多待决集合（详设 §13 已登记），故这道退化为**单次调用内**的
    一致性校验——两个名字必须指同一个工具。
    """
    rail = _rail("readCurrentPage")
    inputs = ToolCallInputs(
        tool_call=_ToolCall(id_="call-1", name="confirmAction"),  # 与下面的名字不一致
        tool_name="readCurrentPage",
        tool_args={},
    )
    ctx = _Ctx(inputs)

    with pytest.raises(ValueError, match="readCurrentPage|confirmAction"):
        await rail.before_tool_call(ctx)

    assert ctx.session.projected == [], "身份不一致时不得把请求投影出去"


async def test_a_blank_call_id_is_rejected():
    """调用标识为空即拒——它是结果回填的唯一依据。

    空标识下客户端提交回来的结果无从对应到任何一次调用，
    而那份结果仍会被当作某次调用的产出交回执行链路。
    """
    rail = _rail("readCurrentPage")
    inputs = ToolCallInputs(
        tool_call=_ToolCall(id_="", name="readCurrentPage"),
        tool_name="readCurrentPage",
        tool_args={},
    )
    ctx = _Ctx(inputs)

    with pytest.raises(ValueError, match="调用标识|call"):
        await rail.before_tool_call(ctx)


# ── 注册面：轨要真的挂得上去 ────────────────────────────────────────────


def test_the_rail_exposes_both_hooks_to_the_framework():
    """轨向框架声明**两个**钩子：模型调用前与工具调用前。

    框架按 `get_callbacks()` 的返回决定注册哪些事件。少声明工具调用那个，
    工具面会正常出现在模型入参里、而调用永远不被拦截——
    「看得见但调不动」，且模型入参那组判据照样全绿。

    失败条件（实测）：从 `get_callbacks()` 里去掉工具调用那项，本条转红。
    """
    from openjiuwen.core.single_agent.rail.base import AgentCallbackEvent

    callbacks = _rail("readCurrentPage").get_callbacks()

    assert AgentCallbackEvent.BEFORE_MODEL_CALL in callbacks
    assert AgentCallbackEvent.BEFORE_TOOL_CALL in callbacks


async def test_arguments_nested_beyond_the_parser_limit_are_rejected_as_not_a_json_object():
    """参数串嵌套 10 万层：按「不是 JSON 对象」报工具错误，不投影、不把 RecursionError 抛给框架（待修清单 N69）。

    期望来源：扩展仓 `ClientToolRail.parseArguments` 以 Jackson `readValue` 解析，
    `catch (JsonProcessingException)` 后抛「Client tool arguments must be a JSON object」；jackson-core
    2.21.5 对嵌套超限抛的 `StreamConstraintsException` 是 `JsonProcessingException` 的子类（类文件核实）。
    外层是 `AbortError`——回调框架只放行它（见 `test_client_tool_rail.py` 同一处置的判据）。

    框架 0.1.17.post1 的推理型智能体在执行工具前自行解析参数、同一输入先让智能体失败（实测），
    故本条直接调轨，判轨本身的规则。

    怎样会失败：参数解析的捕获漏掉 `RecursionError`——抛出的是 RecursionError，不是 AbortError。
    """
    from openjiuwen.core.runner.callback.errors import AbortError  # noqa: PLC0415

    rail, inputs = _rail("readCurrentPage"), _inputs(args="[" * 100_000)
    ctx = _Ctx(inputs)

    with pytest.raises(AbortError) as raised:
        await rail.before_tool_call(ctx)

    assert str(raised.value.cause) == "Client tool arguments must be a JSON object"
    assert ctx.session.projected == [], "参数不是 JSON 对象时不得投影给客户端"
