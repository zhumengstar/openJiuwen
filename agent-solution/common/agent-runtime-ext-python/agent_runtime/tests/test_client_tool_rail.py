# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,redefined-outer-name


"""端侧工具走**请求级轨**而非实例能力注册（`FEAT-009:32`／`:80`）。

## 它守什么

权威两条明文钉死了落点：

- `FEAT-009:32`（MUST）：视图须绑定到**当前服务端 Task 的执行上下文**
- `FEAT-009:80`：runtime **不把它注册为平台全局工具、服务端工具目录、Skill Hub、
  MCP 或 agent-middleware 工具**

把视图装进 `agent.ability_manager` 同时违反这两条——那是进程内、跨请求共享的工具目录，
既不是「Task 执行上下文」，又正好落在 `:80` 列举的禁止项里。

## 形态取自上游，框架接口与它同构

上游 `agent-solution@common` 的 `ClientToolRail`：
`registerRail` 注册轨（`:176`）→ 每次回调先 `belongsToCurrentRequest(ctx)` 按会话标识
过滤（`:98`／`:121`／`:289-298`）→ `before_model_call` 把工具面并进本次调用入参
（`:114-116`）→ `Binding.close()` 时 `unregisterRail`（`:394`）。**全程不碰
`AbilityManager`。**

框架侧接口一一对应：`AgentCallbackManager.register_rail`／`unregister_rail`、
`AgentRail.before_model_call(ctx)`、`ModelCallInputs.tools`、`AgentCallbackContext.session`。

## 承重的那一条是归属校验

只做「注册-注销」不够：注册期间若有别的请求触发回调，它会读到本轨的工具面。
上游那道 `belongsToCurrentRequest` 才是隔离的实处，而**单请求判据永远看不见它**——
本组因此有并发判据。

**这组判据必须能红**（各条注有失败条件，均已实跑变异）。
"""
from __future__ import annotations

import ast
import asyncio

import pytest

from agent_runtime.adapters.outbound.agentcore.client_tool_rail import (
    ClientToolRail,
)
from agent_runtime.domain.client_tool_view import parse_client_tool_view
from agent_runtime.domain.context import ServeRequest


def _calls_to(root: ast.AST, name: str) -> list[ast.Call]:
    """走一棵语法树，取出对某个**具名函数**的全部调用。

    **提成具名函数**：内联成推导式时那条 `if` 要跨三行，
    上游 CodeCheck 判「推导式子句跨行」。
    """
    #: **显式循环不是推导式**：上游那条规则只管推导式与生成器表达式，
    #: 而写成推导式时判定要提到函数外，类型收窄跨不过函数边界。
    out: list[ast.Call] = []
    for n in ast.walk(root):
        if isinstance(n, ast.Call) and isinstance(n.func, ast.Name) and n.func.id == name:
            out.append(n)
    return out


def _tool_interrupt_cls() -> type:
    """取宿主框架特判的那个中断异常类型。

    **四条判据共用一个取型点**：各自 import 一次同一个名字会被上游 CodeCheck
    判重复导入；提到模块顶层又会让没装宿主框架的机器连收集本文件都失败。
    """
    from openjiuwen.core.single_agent.interrupt.exception import (  # noqa: PLC0415
        ToolInterruptException,
    )

    return ToolInterruptException


pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend():
    return "asyncio"


def _view(*names: str):
    return parse_client_tool_view(
        ServeRequest(conversation_id="c-1", metadata={"clientTools": [{"name": n} for n in names]})
    )


class _Session:
    """框架 `Session` 的替身。

    **会话标识是方法不是属性**：框架侧
    `openjiuwen/core/session/agent.py` 的 `get_session_id()` 才是取值入口。
    替身此前写成 `self.session_id` 属性——那是**替身编造了框架契约**，
    于是判据测的是替身自己，真实运行时归属校验取不到值、恒判否。
    """

    def __init__(self, sid: str) -> None:
        self._sid = sid

    def get_session_id(self) -> str:
        return self._sid


class _Inputs:
    """`ModelCallInputs` 的替身：只保留本轨会碰的 `tools` 字段。"""

    def __init__(self, tools=None) -> None:
        self.tools = tools


class _Ctx:
    #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
    #: **替身缺它，产品代码那行会抛 AttributeError**——
    #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
    _force_finish_request = None

    def request_force_finish(self, result):
        self._force_finish_request = result

    def __init__(self, sid: str, tools=None) -> None:
        self.session = _Session(sid)
        self.inputs = _Inputs(tools)


# ── 落点：不碰能力管理器 ──────────────────────────────────


async def test_the_rail_never_touches_the_ability_manager():
    """轨不调用能力管理器的任何注册入口。

    **按调用面判而不是按结果判**：装完之后去数 `ability_manager` 里有几个工具，
    只能发现「装了」，发现不了「装了又摘」这种把污染窗口缩小但没消除的写法。

    失败条件（实测）：在 `ClientToolRail` 里加一行 `manager.add_ability(...)`，本条转红。
    """
    import pathlib

    src = (
        pathlib.Path(__file__).resolve().parents[1]
        / "adapters" / "outbound" / "agentcore" / "client_tool_rail.py"
    ).read_text(encoding="utf-8")

    # **只看调在别人身上的方法**：`self._pending.add(...)` 是轨自己的集合操作，
    # 与能力注册无关。初版把裸 `add` 列进禁用名，于是轨一持有 set 就假红——
    # **禁用名要配上接收者才判得准**，光看方法名会把同名的无关调用一并算进来。
    called = set()
    for node in ast.walk(ast.parse(src)):
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute):
            recv = node.func.value
            # 排除 self.* 与本地集合上的调用
            if (
                isinstance(recv, ast.Attribute)
                and isinstance(recv.value, ast.Name)
                and recv.value.id == "self"
            ):
                continue
            called.add(node.func.attr)

    forbidden = {"add_ability", "remove_ability", "register_ability"}
    hit = sorted(called & forbidden)
    assert not hit, f"轨调用了能力注册入口 {hit}——权威 FEAT-009:80 明写不得注册为服务端工具目录"


# ── 工具面并进本次调用入参 ────────────────────────────────


async def test_the_tool_face_is_merged_into_this_call_inputs():
    """`before_model_call` 把客户端工具并进本次调用的 `tools`，服务端在前。

    次序与上游 `ClientToolRail.beforeModelCall` 的
    `merged = new ArrayList<>(current); merged.addAll(visibleTools)` 一致。

    失败条件（实测）：不写回 `ctx.inputs.tools`，本条转红。
    """
    rail = ClientToolRail(conversation_id="c-1", view=_view("c1", "c2"))
    ctx = _Ctx("c-1", tools=["s1"])

    await rail.before_model_call(ctx)

    assert [getattr(t, "name", t) for t in ctx.inputs.tools] == ["s1", "c1", "c2"]


async def test_an_empty_view_does_not_rebuild_the_inputs_list():
    """空视图**连列表对象都不重建**，不只是内容相同。

    **这一条是变异验证逼出来的**：初版只断言 `ctx.inputs.tools == ["s1"]`，而去掉
    空视图短路那发变异**存活**——空视图时新增项为空，重建出的列表内容与原值相等，
    等值断言分辨不出「没碰」与「碰了但结果一样」。

    分辨它有实际意义：重建列表会丢掉框架放在原列表上的身份（同一个对象被别处
    持有时，替换成等值的新对象会让那一侧看到的不再是同一份）。

    判据形态：断言**同一个对象**（`is`），不是等值。

    失败条件（实测）：去掉 `self._view.is_empty()` 短路，本条转红。
    """
    rail = ClientToolRail(conversation_id="c-1", view=_view())
    original = ["s1"]
    ctx = _Ctx("c-1", tools=original)

    await rail.before_model_call(ctx)

    assert ctx.inputs.tools is original, "空视图不该重建入参列表"


# ── 承重：归属校验 ────────────────────────────────────────


async def test_a_callback_from_another_session_is_ignored():
    """**别的会话触发的回调，本轨不动它的入参**。

    这是上游 `belongsToCurrentRequest` 那道（`ClientToolRail.java:289-298`：
    比对 `ctx.getSession().getSessionId()` 与本轨的 `conversationId`）。

    没有这道，注册期间任何一个并发请求的回调都会被本轨改写工具面——
    A 客户端的工具面会出现在 B 的模型调用里。

    失败条件（实测）：去掉归属校验，本条转红。
    """
    rail = ClientToolRail(conversation_id="c-1", view=_view("c1"))
    other = _Ctx("c-2", tools=["s1"])

    await rail.before_model_call(other)

    assert other.inputs.tools == ["s1"], "别的会话的入参被本轨改写了"


async def test_a_context_without_a_session_is_ignored():
    """无会话标识的回调一律不认——认它等于放弃归属这一维。"""
    rail = ClientToolRail(conversation_id="c-1", view=_view("c1"))

    class _NoSession:
        session = None
        inputs = _Inputs(["s1"])

    ctx = _NoSession()
    await rail.before_model_call(ctx)

    assert ctx.inputs.tools == ["s1"]


# ── 并发：单请求判据看不见的那一面 ────────────────────────


async def test_two_concurrent_requests_keep_separate_tool_faces():
    """两个在途请求各自的工具面互不串。

    **会合点是关键**：两条协程都进到「已绑定、尚未收尾」的窗口里再各自触发回调，
    才测得到隔离；顺序执行（绑定→回调→注销→下一个）永远绿。

    失败条件（实测）：去掉归属校验，两条协程会互相改写对方入参，本条转红。
    """
    gate = asyncio.Event()

    async def one(sid: str, tool: str, server: str):
        rail = ClientToolRail(conversation_id=sid, view=_view(tool))
        gate.set()
        await gate.wait()          # 两条都进到窗口里再往下
        ctx = _Ctx(sid, tools=[server])
        await rail.before_model_call(ctx)
        return [getattr(t, "name", t) for t in ctx.inputs.tools]

    a, b = await asyncio.gather(one("c-1", "tool_a", "s1"), one("c-2", "tool_b", "s2"))

    assert a == ["s1", "tool_a"]
    assert b == ["s2", "tool_b"]


async def test_two_concurrent_requests_may_declare_the_same_tool_name():
    """**同名端侧工具的两个并发请求都该成功**。

    这一条守的是一个真实缺陷：把工具装进共享的能力管理器时，第二个请求会因
    「与服务端工具重名」被拒——而那个「服务端工具」正是第一个请求刚装进去的。
    合法请求被判成冲突，且对外呈现为内部错误。

    走请求级轨则天然没有这个问题：两条轨互不可见。

    失败条件（实测）：把落点改回共享注册表，本条转红。
    """
    gate = asyncio.Event()

    async def one(sid: str, server: str):
        rail = ClientToolRail(conversation_id=sid, view=_view("read_file"))
        gate.set()
        await gate.wait()
        ctx = _Ctx(sid, tools=[server])
        await rail.before_model_call(ctx)
        return [getattr(t, "name", t) for t in ctx.inputs.tools]

    a, b = await asyncio.gather(one("c-1", "s1"), one("c-2", "s2"))

    assert a == ["s1", "read_file"]
    assert b == ["s2", "read_file"]


# ── 框架契约：三处曾被写错的假定 ──────────────────────────
#
# 这三条不是「功能是否正确」，是**我方对框架契约的假定是否与框架实际一致**。
# 它们各对应一次真实缺陷：会话标识写成属性（归属校验恒判否，工具面真实运行时
# 根本没并进去）、短路开关写成填 `tool_result`（服务端仍执行一遍并覆盖客户端结果）、
# 参数当成字典（投影给客户端的参数永远是空的）。
#
# **三次都是单测全绿而真实运行时不成立**——因为替身按我方的假定写，判据于是
# 测的是替身自己。所以这组判据读的是**框架源码**，不是替身。


def test_the_session_id_getter_matches_the_framework():
    """会话标识的取值入口是 `get_session_id()` 方法。

    失败条件（实测）：框架若改回属性形态，本条转红，提示归属校验要跟着改。
    """
    from openjiuwen.core.session.agent import Session

    assert callable(getattr(Session, "get_session_id", None)), (
        "框架的会话标识取值入口变了——归属校验的取法要同步核对"
    )


def test_the_skip_switch_is_the_extra_key_not_the_tool_result():
    """短路真实执行的开关是 `ctx.extra["_skip_tool"]`。

    **只填 `tool_result` 不够**：框架先 `ctx.extra.pop("_skip_tool", None)`，
    取到真值才返回已填的结果，否则照常执行并覆盖。

    失败条件（实测）：框架换掉这个键名，本条转红。
    """
    import inspect

    from openjiuwen.core.single_agent import ability_manager

    src = inspect.getsource(ability_manager)
    assert '"_skip_tool"' in src or "'_skip_tool'" in src, (
        "框架的短路开关键名变了——不置对开关会让服务端把客户端的工具再执行一遍"
    )


def test_the_rail_sets_the_skip_switch_after_projecting():
    """轨投影完必须置上短路开关——**这一条测的是我方行为，不是框架契约**。

    失败条件（实测）：删掉置开关那两行，本条转红。
    """
    import pathlib

    src = (
        pathlib.Path(__file__).resolve().parents[1]
        / "adapters" / "outbound" / "agentcore" / "client_tool_rail.py"
    ).read_text(encoding="utf-8")

    fn = next(
        n for n in ast.walk(ast.parse(src))
        if isinstance(n, ast.AsyncFunctionDef) and n.name == "before_tool_call"
    )
    keys = {
        node.slice.value
        for node in ast.walk(fn)
        if isinstance(node, ast.Subscript) and isinstance(node.slice, ast.Constant)
    }
    assert "_skip_tool" in keys, (
        "投影之后没置短路开关——服务端会把客户端刚做完的工具再执行一遍并覆盖结果"
    )


async def test_json_text_arguments_reach_the_client_projection():
    """**参数是 JSON 文本时要解出来再投影**——客户端拿的是参数不是空表。

    框架的 `ToolCall.arguments` 类型为 `str`，`ToolCallInputs.tool_args` 承的就是它。
    只判 `isinstance(args, dict)` 会让真实运行时一律落到 `{}`：投影发出去了、
    客户端也收到了，但**参数永远是空的**，它不知道该用什么参数调这个工具。

    **这一条是变异验证逼出来的**：修好实现后变异「不解 JSON」**存活**——
    上面三条契约判据读的是框架源码与我方 AST，没有一条真跑 `before_tool_call`。
    修了实现却没有判据看着，下一次改动就会把它改回去。

    失败条件（实测）：把 JSON 解析那段去掉，本条转红。
    """
    import json as _json

    captured: dict = {}

    class _Sess:
        @staticmethod
        def get_session_id() -> str:
            return "c-1"

        @staticmethod
        async def interact(projection):
            captured["projection"] = projection
            return "已读取"

    class _ToolCall:
        id = "call-1"
        name = "read_file"

    class _ToolInputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = '{"path": "/bill.txt", "lines": 20}'
        tool_result = None

    class _Ctx2:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _ToolInputs()
        extra: dict = {}

    rail = ClientToolRail(conversation_id="c-1", view=_view("read_file"))
    ctx = _Ctx2()
    await rail.before_tool_call(ctx)

    payload = (
        _json.loads(captured["projection"])
        if isinstance(captured.get("projection"), str)
        else captured.get("projection")
    )
    assert payload["args"] == {"path": "/bill.txt", "lines": 20}, (
        f"JSON 文本参数没被解出来，客户端收到的是：{payload.get('args')!r}"
    )
    assert ctx.extra.get("_skip_tool") is True
    assert ctx.inputs.tool_result == "已读取"


def test_the_merged_tool_face_carries_tool_info_not_cards():
    """并进模型入参的必须是 `ToolInfo`，**不是 `ToolCard`**。

    框架的消费面读 `.type`／`.function`，那是 `ToolInfo` 的字段；`ToolCard` 没有它们，
    但自带 `tool_info()` 转换方法——**框架提供这个方法本身就说明两者不能互换**。

    放 `ToolCard` 的后果不是「格式不好看」：任何携带端侧工具的调用都会在模型调用
    那一步抛 `AttributeError`，**整条请求失败**。

    失败条件（实测）：把 `stand_in.card.tool_info()` 改回 `stand_in.card`，本条转红。
    """
    import pathlib as _p

    from openjiuwen.core.foundation.tool.base import ToolCard

    assert callable(getattr(ToolCard, "tool_info", None)), (
        "框架的 ToolCard 不再提供 tool_info()——并进模型入参的形态要重新核对"
    )

    # **上面那条只锁框架契约，锁不住我方有没有照它用**——实测：只留上面那条时，
    # 变异「放卡片不转 ToolInfo」**存活**。读我方 AST 才测得到调用点。
    src = (
        _p.Path(__file__).resolve().parents[1]
        / "adapters" / "outbound" / "agentcore" / "client_tool_rail.py"
    ).read_text(encoding="utf-8")
    fn = next(
        n for n in ast.walk(ast.parse(src))
        if isinstance(n, ast.AsyncFunctionDef) and n.name == "before_model_call"
    )
    called = {
        n.func.attr for n in ast.walk(fn)
        if isinstance(n, ast.Call) and isinstance(n.func, ast.Attribute)
    }
    assert "tool_info" in called, (
        "并进模型入参前没调 tool_info()——放 ToolCard 进去会让模型调用抛 AttributeError"
    )


async def test_the_projection_fills_both_result_and_message():
    """短路返回的是**两个值**：`tool_result` 与 `tool_msg`。

    框架 `ability_manager.py` 取到 `_skip_tool` 后
    `return ctx.inputs.tool_result, ctx.inputs.tool_msg` ——只填第一个，
    第二个是 `None`，**工具回复不进模型上下文**：模型看不到这次工具调用的结果，
    下一轮推理等于工具没被调用过。

    失败条件（实测）：去掉填 `tool_msg` 那行，本条转红。
    """
    class _Sess:
        @staticmethod
        def get_session_id() -> str:
            return "c-1"

        @staticmethod
        async def interact(projection):
            return "页面标题是账单"

    class _ToolCall:
        id = "call-1"
        name = "read_page"

    class _ToolInputs:
        tool_name = "read_page"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx3:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _ToolInputs()
        extra: dict = {}

    rail = ClientToolRail(conversation_id="c-1", view=_view("read_page"))
    ctx = _Ctx3()
    await rail.before_tool_call(ctx)

    assert ctx.inputs.tool_result == "页面标题是账单"
    assert ctx.inputs.tool_msg is not None, (
        "只填了 tool_result：框架短路时返回的第二个值是 None，工具回复不进模型上下文"
    )


async def test_a_derived_sub_session_still_belongs_to_this_request():
    """派生子会话（`<会话标识>_<序号>`）算本次请求。

    深度型智能体会把会话派生成子会话再执行。只做全等比对，这类部署下**工具面
    全部落空**——归属校验判否，视图一次都并不进去，而单会话判据看不出来。

    形态照上游 `ClientToolRail` 的 `derivedSessionPattern`：
    `Pattern.compile("^" + quote(conversationId) + "_[0-9]+$")`。

    失败条件（实测）：去掉派生匹配那条分支，本条转红。
    """
    rail = ClientToolRail(conversation_id="c-1", view=_view("t"))
    derived = _Ctx("c-1_7", tools=["s1"])

    await rail.before_model_call(derived)

    assert [getattr(x, "name", x) for x in derived.inputs.tools] == ["s1", "t"]


async def test_a_lookalike_session_id_does_not_belong():
    """**形似但不是派生的会话不算**——`c-1x`、`c-1_a`、`c-10` 都不匹配。

    正则若写松（例如用 `startswith`），`c-10` 会被当成 `c-1` 的派生子会话，
    于是两个不相干请求的工具面互相串——比不做匹配更坏。

    失败条件（实测）：把派生匹配改成前缀判断，本条转红。
    """
    rail = ClientToolRail(conversation_id="c-1", view=_view("t"))

    for sid in ("c-1x", "c-1_a", "c-10", "c-1_", "xc-1_7"):
        ctx = _Ctx(sid, tools=["s1"])
        await rail.before_model_call(ctx)
        assert ctx.inputs.tools == ["s1"], f"{sid} 被误判为本次请求的派生会话"


async def test_the_first_call_suspends_instead_of_returning_a_result():
    """**首次调用挂起，不返回结果**——且挂起异常要传得出回调框架。

    框架 `session/agent.py` 的 `interact` 调 `wait_user_inputs`：没有已提交的结果就
    落检查点并 `raise AgentInterrupt`。我方此前写成 `raw = await session.interact(...)`，
    把它当同步返回用——**首次调用永远拿不到值**。

    更隐蔽的是第二层：回调框架的 `trigger` 只放行 `AbortError`
    （`runner/callback/framework.py`：`except AbortError: ... raise e.cause`），
    其余一律 `except Exception` 吞掉并记日志。**直接抛挂起异常等于什么都没发生**——
    挂起传不出去、字段一个没设上、框架照常走真实执行，而服务端没有这个工具的执行体。

    失败条件（实测）：去掉 `AbortError` 包装改为直接 `raise`，本条转红。
    """

    class _Interrupted(Exception):
        """框架 `AgentInterrupt` 的替身：`interact` 首次调用抛出的那一类。"""

    class _Sess:
        @staticmethod
        def get_session_id() -> str:
            return "c-1"

        @staticmethod
        async def interact(projection):
            raise _Interrupted("等待客户端提交结果")

    class _ToolCall:
        id = "call-1"
        name = "read_page"

    class _ToolInputs:
        tool_name = "read_page"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx4:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _ToolInputs()
        extra: dict = {}

    rail = ClientToolRail(conversation_id="c-1", view=_view("read_page"))
    ctx = _Ctx4()

    # **两层都要对，缺一等于没做**：
    #
    # 外层是 `AbortError`——回调框架的 `trigger` 只放行它（`except AbortError: ...
    # raise e.cause`），其余一律吞掉。本判据直接调轨、不经回调层，故这里拿到的是外层。
    #
    # 内层（`cause`）必须是 `ToolInterruptException`——框架 `ability_manager.py` 的结果
    # 归并段**只特判这一个子类**：`if isinstance(result, ToolInterruptException)` 才算中断，
    # 父类 `AgentInterrupt` 落到 `error_msg = f"Ability execution error: ..."`。
    # **净效果是「不挂起、报执行错误」**，与什么都没做一样。
    from openjiuwen.core.runner.callback.errors import AbortError

    with pytest.raises(AbortError) as e:
        await rail.before_tool_call(ctx)

    assert isinstance(e.value.cause, _tool_interrupt_cls()), (
        f"cause 不是框架特判的中断子类，挂起会被当成执行错误：{e.value.cause!r}"
    )
    # 中断请求要带工具身份，客户端据它知道该调哪个工具。
    assert e.value.cause.tool_call is ctx.inputs.tool_call
    # 挂起路径上不该设短路开关——这一轮工具压根没有结果。
    assert ctx.extra.get("_skip_tool") is None
    assert ctx.inputs.tool_result is None


# ── 续接半程：客户端提交结果之后 ──────────────────────────


async def test_a_resumed_call_takes_the_submitted_result_instead_of_projecting_again():
    """**续接轮取已提交的结果，不再投影**（`FEAT-009:36`／`:37`）。

    去程挂起后，客户端把工具结果提交回来，框架在续接轮把它放进
    `ctx.extra["_resume_user_input"]`（键名取自框架
    `openjiuwen/core/single_agent/interrupt/state.py` 的 `RESUME_USER_INPUT_KEY`），
    按本次 `tool_call.id` 对号。

    **不读这个键的后果**：轨会把同一个工具请求**再投影一次**，客户端刚做完又被要求
    做一遍，Task 永远推进不下去——本能力只有去程、没有回程。

    回填形态照框架的 `_skip_tool`（`harness/rails/interrupt/interrupt_base.py`）：
    一次填齐 `tool_result`、`tool_msg`、`ctx.extra["_skip_tool"]`。

    失败条件（实测）：去掉读取续接输入那段，本条转红——`interact` 会被调用。
    """
    projected: list = []

    class _Sess:
        @staticmethod
        def get_session_id() -> str:
            return "c-1"

        @staticmethod
        async def interact(projection):
            projected.append(projection)
            raise RuntimeError("不该走到投影：本轮是续接")

    class _ToolCall:
        id = "call-7"
        name = "read_file"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = '{"path": "/bill.txt"}'
        tool_result = None
        tool_msg = None

    class _Ctx:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _Inputs()
        # 框架按 tool_call_id 对号，dict 形态是它支持的两种之一
        extra: dict = {"_resume_user_input": {"call-7": "账单余额 6312.58"}}

    rail = ClientToolRail(conversation_id="c-1", view=_view("read_file"))
    ctx = _Ctx()

    await rail.before_tool_call(ctx)

    assert projected == [], "续接轮又投影了一次——客户端会被要求重做同一个工具"
    assert ctx.inputs.tool_result == "账单余额 6312.58"
    assert ctx.inputs.tool_msg is not None, "没填 tool_msg，工具回复不进模型上下文"
    assert ctx.extra.get("_skip_tool") is True, "没置短路开关，框架会再执行一遍"


class _Sess:
    @staticmethod
    def get_session_id() -> str:
        return "c-1"

    @staticmethod
    async def interact(projection):
        raise RuntimeError("挂起")


async def test_a_resume_payload_for_another_call_does_not_short_circuit_this_one():
    """**按调用标识对号**：别的调用的结果不能短路本次。

    同一轮里可能有多个在途工具调用。不按 `tool_call.id` 取值，A 调用的结果会被
    当成 B 调用的答案交回执行链路——**那比不实现续接更坏**，因为它静默给出错误答案。

    失败条件（实测）：把按标识取值改成取第一个值，本条转红。
    """
    class _ToolCall:
        id = "call-7"
        name = "read_file"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _Inputs()
        extra: dict = {"_resume_user_input": {"call-99": "别的调用的结果"}}

    from openjiuwen.core.runner.callback.errors import AbortError

    rail = ClientToolRail(conversation_id="c-1", view=_view("read_file"))
    ctx = _Ctx()

    # 本次没有已提交结果 → 仍走挂起，而不是拿别人的结果short-circuit
    with pytest.raises(AbortError):
        await rail.before_tool_call(ctx)

    assert ctx.inputs.tool_result is None, "拿了别的调用的结果当本次答案"


def test_the_generic_resume_key_is_what_the_framework_falls_back_to():
    """**框架在无定向键时落到通用键**——我方轨读的正是它。

    框架 `core/single_agent/interrupt/handler.py` 的 `_resume_user_input_keys_for_state`：
    逐个中断请求读 `metadata["resume_user_input_key"]`，取不到就置 `needs_generic_key`，
    最终 `resume_keys.add(RESUME_USER_INPUT_KEY)`。随后
    `ctx.extra.update({key: user_input for key in resume_user_input_keys})`。

    **我方轨不设那个定向键是有意的**：本能力一次调用只有一个工具请求，
    通用键足够；设定向键要额外维护键名与清理时机，多一处可漂移的约定。

    **这条判据锁的是「不设也能通」**：框架若改成「无定向键就不写任何键」，
    续接输入永远到不了轨，而单测里我们自己往 `ctx.extra` 塞值，看不出这一点。

    失败条件（实测）：框架改掉这个回退分支，本条转红。
    """
    import inspect

    from openjiuwen.core.single_agent.interrupt import handler as fw_handler

    src = (
        inspect.getsource(fw_handler._ToolInterruptHandlerMixin)
        if hasattr(fw_handler, "_ToolInterruptHandlerMixin")
        else inspect.getsource(fw_handler)
    )

    assert "needs_generic_key" in src and "RESUME_USER_INPUT_KEY" in src, (
        "框架不再有「无定向键则落通用键」的回退——续接输入将到不了轨"
    )
    # 该键的字面值必须与轨读的一致
    from openjiuwen.core.single_agent.interrupt.state import RESUME_USER_INPUT_KEY

    assert RESUME_USER_INPUT_KEY == "_resume_user_input"


async def test_a_second_pending_call_in_a_resume_round_is_suspended_not_rejected():
    """续接轮里 Agent 再请求另一个工具时**挂起**，不拒绝（`FEAT-009:102`）。

    ## 判定依据是「这次请求的是哪个调用」，不是「有几个待决」

    客户端交回 `call-A` 的结果之后，Agent 接着请求 `call-B`——
    **那是合法的多轮协作**，该挂起等 B 的结果。权威三处互相印证：

    - `FEAT-009:102`「Agent/core 可以据此继续、换工具、**再次请求客户端工具**、失败或结束」
    - 同文 `:37`（Task 恢复 MUST）「由 Agent/core 决定继续、完成、失败、**再次请求客户端工具**」
    - 同文 `:70`（场景表）「Agent/core 决定继续、完成、失败、**再次请求工具**或进入其他等待」

    拒绝它会让多轮端侧工具协作在第二轮就断。

    真正该拒绝的是「本轮声称续接某个调用、却没交回它的结果」（重复提交、错关联），
    那条由 `test_a_duplicate_submission_for_a_pending_call_is_rejected` 守。
    两者的差别是**这次请求的是哪个调用**。

    ## 这条判据的来历

    此前把这个场景登记为缺口并挂 `strict xfail`，那是误判——
    我把「这次请求的是哪个调用」读成了「有几个待决」，还为它写了一整份修法文档。
    实测走的是挂起（抛 `AbortError`、`cause` 是 `ToolInterruptException`），与权威一致。

    独立复核 2026-08-18 核实撤销依据成立（第五轮·遵从上位 违反三），
    同时指出文档字符串的标题句与断言相反、旧论证整段未清——本次一并订正。
    """
    from openjiuwen.core.runner.callback.errors import AbortError
    from openjiuwen.core.session.interaction.interactive_input import InteractiveInput

    interactive = InteractiveInput()
    interactive.update("call-A", "客户端交回的是 A 的结果")

    class _ToolCall:
        id = "call-B"
        name = "read_file"

    class _Sess:
        session_id = "c-1"  # **必须与轨的 conversation_id 一致**：不一致时归属判定直接返回假，
        #: 整个钩子提前 return，判据读到的是「什么都没发生」

    class _Inputs:
        # **工具面取自 `ctx.inputs`**，不是 `ctx`——放错位置时前置分支直接 return。
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        id = "call-B"
        name = "read_file"
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None
        session = _Sess()
        inputs = _Inputs()
        extra: dict = {"_resume_user_input": interactive}

    ctx = _Ctx()
    # 锚点绑在 call-A 上——这正是生产形态：一个锚点，多个待决调用
    rail = ClientToolRail(conversation_id="c-1", view=_view("read_file"), resume_anchor="call-A")

    # **断言挂起而不是拒绝**：续接轮里请求另一个工具是合法的多轮协作。

    with pytest.raises(AbortError) as excinfo:
        await rail.before_tool_call(ctx)

    assert isinstance(excinfo.value.cause, _tool_interrupt_cls()), (
        "续接轮里请求另一个工具被当成了错误——那是合法的多轮协作，应挂起等结果"
    )
    assert getattr(ctx, "_force_finish_request", None) is None, (
        "续接轮里的新调用被拒绝了——多轮端侧工具协作会在第二轮就断"
    )


async def test_a_resume_without_a_recovery_anchor_is_rejected_not_reprojected():
    """**提交了结果却没带恢复锚点 → 拒绝，不是重投**（`FEAT-009:39`）。

    我方续接入口有三条分支，第三条（既无 `keyed_results` 也无 `recovery_point_id`）
    产出 `InteractiveInput(raw_inputs=…)`——它的 `user_inputs` 是空表。

    **不区分这一支的后果是客户端进入循环**：轨按调用标识取不到值 → 落到投影分支 →
    把同一个工具请求再投影一遍 → 客户端再提交 → 再收到同一个请求。实测过
    `raw_inputs 形态的 user_inputs: {}`。

    权威 `FEAT-009:39`（MUST）要求「提交结果与 pending 调用集合的对应关系」被校验，
    「非法请求必须在恢复 Agent/core 前被拒绝或映射为标准错误」——**静默重投既不是拒绝、
    也不是标准错误**。

    判别信号：`raw_inputs` 非空而 `user_inputs` 为空，即「提交了东西但没说对应哪次调用」。

    失败条件（实测）：去掉这一支判别，本条转红——会抛挂起（重投）而非参数错误。
    """
    from openjiuwen.core.session.interaction.interactive_input import InteractiveInput

    class _ToolCall:
        id = "call-7"
        name = "read_file"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _Inputs()
        extra: dict = {"_resume_user_input": InteractiveInput("客户端交回的裸文本")}

    rail = ClientToolRail(conversation_id="c-1", view=_view("read_file"), resume_anchor="call-7")
    ctx = _Ctx()

    # **拒绝表达成终止请求**（`rail/base.py:299`）：抛异常会被框架
    # 剥壳后当成工具错误喂回模型，Agent 循环继续——那不是拒绝。
    await rail.before_tool_call(ctx)

    assert getattr(ctx, "_force_finish_request", None) is not None, (
        "续接对不上却没有终止本轮——非法请求会被当成一次正常对话"
    )
    # **拒绝的内容要指明原因**：终止结果里带着失败标记与原因文本，
    # 那是对外唯一能看出「这是拒绝而不是正常收尾」的地方。
    finish = ctx._force_finish_request
    assert finish.get("status") == "failed", f"终止结果没标失败：{finish}"
    assert "对应" in finish.get("error", "") or "锚点" in finish.get("reason", ""), (
        f"拒绝原因没指明续接对不上：{finish}"
    )


async def test_a_resume_carrying_another_calls_result_is_rejected_not_reprojected():
    """**错关联的续接要拒绝，不是重投**（`FEAT-009:97`）。

    权威 `:97` 逐字：「**重复 continuation**、**错关联 continuation**、终态 Task
    continuation 或恢复上下文缺失必须被拒绝或映射为标准错误，不得隐式创建新 Task。」

    **最容易触发的日常路径是重复提交**：客户端重发一次已消费过的 continuation，
    本轮 `user_inputs` 里已没有该 `call_id`——若与「本轮不是续接」走同一分支，
    就会被再投影一次，客户端收到同一个请求、再提交，成环。

    **判别信号分两问，不是一问**：
    - 本轮是不是一次续接 → 看 `_resume_user_input` 键在不在
    - 提交结果能否对应到本次 pending 调用 → 看取不取得到本次 `call_id` 的值

    第一问否 → 投影挂起；第一问是而第二问否 → 拒绝（无论是没带锚点还是号对不上）。

    **上一版的信号选错了维度**：判的是「有没有带锚点」（`raw_inputs` 非空而
    `user_inputs` 为空），于是 `user_inputs` 非空但不含本次标识的情形漏了。

    失败条件（**实测重取**）：把最后那个 `raise _ResumeMismatch` 改成 `return None`
    （即「对不上就当没续接、照常投影」），本条与另外四条一并转红。

    上一版这里写的是「把判别改回『只看有没有带锚点』本条转红」——**实测不成立**，
    该变异下本文件 27 条全绿。承重的不是第一问的判别式，是第三问之后的拒绝分支：
    第一问放宽只会让更多轮被当成续接，而它们随后仍走到同一个拒绝点上。
    本仓通则：写「去掉 X 会红」之前先跑一次变异，不靠推断。
    """

    class _ToolCall:
        id = "call-7"
        name = "read_file"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _Inputs()
        # 键存在（是一次续接），但装的是别的调用的结果——重复提交的典型形态
        extra: dict = {"_resume_user_input": {"call-99": "上一轮已消费过的结果"}}

    rail = ClientToolRail(conversation_id="c-1", view=_view("read_file"), resume_anchor="call-7")
    ctx = _Ctx()

    # **拒绝表达成终止请求**（`rail/base.py:299`）：抛异常会被框架
    # 剥壳后当成工具错误喂回模型，Agent 循环继续——那不是拒绝。
    await rail.before_tool_call(ctx)

    assert getattr(ctx, "_force_finish_request", None) is not None, (
        "续接对不上却没有终止本轮——非法请求会被当成一次正常对话"
    )
    assert ctx.inputs.tool_result is None, "拿了别的调用的结果当本次答案"


async def test_a_resume_key_present_with_empty_payload_is_still_a_resume():
    """**键在但载荷为空，仍算一次续接**——该拒绝，不是挂起。

    第一问看的是「键在不在」，不是「值是不是空」。框架写这个键时值取自我方
    `_build_interactive_input` 的产出；若那一支产出了空载荷，本轮**仍然是续接轮**，
    只是它对不上任何 pending 调用——按权威 `FEAT-009:97` 该拒绝。

    **这一条是变异验证逼出来的**：把第一问从「键在不在」改成「值是不是 None」时，
    上面几条判据全绿——因为没有一条喂过「键在而值为空」的载荷。**判别条件被换掉
    却无人报警，说明那一维没有判据覆盖。**

    失败条件（实测）：第一问改判「值是不是 None」，本条转红。
    """

    class _ToolCall:
        id = "call-7"
        name = "read_file"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _Inputs()
        extra: dict = {"_resume_user_input": None}   # 键在，值为空

    rail = ClientToolRail(conversation_id="c-1", view=_view("read_file"), resume_anchor="call-7")
    ctx = _Ctx()

    # **拒绝表达成终止请求**：键在而值为空时若被当成「本轮不是续接」，
    # 就会重投，客户端收到同一个工具请求并成环。
    await rail.before_tool_call(ctx)

    assert getattr(ctx, "_force_finish_request", None) is not None, (
        "键在而值为空时没有终止本轮——客户端会收到重投并成环"
    )


async def test_a_new_tool_request_in_a_resume_round_is_projected_not_rejected():
    """**续接轮里新产生的工具调用要投影，不是拒绝**（`FEAT-009:37`／`:102`）。

    权威两处明写续接轮可再次请求端侧工具：`:37`「由 Agent/core 决定继续、完成、失败、
    **再次请求客户端工具**或进入其他等待状态」、`:102`「可以据此继续、换工具、
    **再次请求客户端工具**、失败或完成」。

    **两问判别把两件事合成了一件**：新产生的调用当然取不到值（它还没被投影过），
    于是被误判成「错关联」。后果是客户端交回第一个工具的结果后，Agent 想再调一个
    端侧工具时 runtime 直接报错——**多轮端侧工具协作在第二轮就断**。

    第三个信号是**本次 `call_id` 在不在轨自持的 pending 集合里**（权威 `:39`：
    校验的是「提交结果与 **pending 调用集合**的对应关系」，不是「有没有值」）：
    - 在 pending 集合却取不到值 → 重复提交／错关联 → 拒绝
    - 不在 pending 集合 → 新请求 → 投影挂起

    形态对齐上游 `ClientToolRail` 的 `pendingCallsById`（它同样自持这个集合）。

    失败条件（实测）：去掉 pending 集合判别，本条转红——新调用会被拒而非投影。
    """
    from openjiuwen.core.runner.callback.errors import AbortError

    class _ToolCall:
        id = "call-NEW"          # 本轮新产生，轨没投影过它
        name = "read_file"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _Inputs()
        # 是续接轮（键在），装的是上一轮那次调用的结果
        extra: dict = {"_resume_user_input": {"call-OLD": "上一个工具的结果"}}

    rail = ClientToolRail(conversation_id="c-1", view=_view("read_file"), resume_anchor="call-7")
    ctx = _Ctx()

    with pytest.raises(AbortError) as e:
        await rail.before_tool_call(ctx)

    # 新调用该走投影挂起 → cause 是框架认的中断，不是拒绝
    assert isinstance(e.value.cause, _tool_interrupt_cls()), (
        f"续接轮里的新工具调用被拒了——多轮协作会在第二轮断：{e.value.cause!r}"
    )


async def test_a_duplicate_submission_for_a_pending_call_is_rejected():
    """**已投影过的调用再次进来却取不到值 → 拒绝**（重复提交／错关联）。

    与上一条的区别只在一处：本次 `call_id` **在轨的 pending 集合里**——
    说明它被投影过、客户端本该交回它的结果，现在却对不上号。

    失败条件（实测）：把 pending 判别改成恒假，本条转红——会被当成新请求投影。
    """

    class _ToolCall:
        id = "call-7"
        name = "read_file"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _Inputs()
        extra: dict = {"_resume_user_input": {"call-99": "别的调用的结果"}}

    rail = ClientToolRail(conversation_id="c-1", view=_view("read_file"), resume_anchor="call-7")
    ctx = _Ctx()

    # **拒绝表达成「终止循环并带回失败结果」**（`rail/base.py:299` 的
    # `request_force_finish`）。抛异常到不了对外面：框架剥壳后当成工具错误
    # 喂回模型，Agent 循环继续、Task 推进为 COMPLETED——非法请求被当成一次正常对话。
    await rail.before_tool_call(ctx)

    assert getattr(ctx, "_force_finish_request", None) is not None, (
        "已投影过的调用对不上号时没有终止本轮——客户端会收到重投并进入循环"
    )


async def test_pending_comes_from_the_request_boundary_not_a_cross_request_set():
    """**pending 判别的依据是请求边界上的恢复锚点**，不是轨自持的集合。

    **轨是请求级的**：`stream_query` 每次新建一条（`handler.py` 的 `_bind_client_tools`），
    续接是一次新请求 → 新轨 → 自持集合是空的。**用它判重复提交，生产路径上永远判不出来**
    ——判据此前全绿，是因为它们用 `remember_pending` 手工把状态摆好，
    而那是生产中不存在的形态（生产里投影与续接分属两条轨）。

    真实可得的信号是**恢复锚点**：我方在中断帧上给出的
    `metadata["_interrupt"]["recovery_point_id"]` 就是 `tool_call.id`，
    客户端回带后落在 `ServeRequest.resume_recovery_point_id`
    （`agent_runtime/domain/context.py` 的同名属性）。**它在请求边界上就可得**，
    与上游把 pending 从 `metadata["_interrupt"]` 解析出来是同一处信息。

    判别因此变为：本次 `tool_call.id` 是否等于本请求带回的恢复锚点——
    - 相等却取不到值 → 客户端说要续接这次调用，却没交回它的结果 → 拒绝
    - 不等 → 本轮新产生的调用 → 投影挂起

    失败条件（实测）：把 pending 判别改回轨自持集合，本条转红。
    """

    class _ToolCall:
        id = "call-7"
        name = "read_file"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _Inputs()
        extra: dict = {"_resume_user_input": {"call-99": "对不上号的结果"}}

    # 本请求带回的恢复锚点正是 call-7：客户端声称要续接它
    req = ServeRequest(
        conversation_id="c-1",
        metadata={
            "clientTools": [{"name": "read_file"}],
            ServeRequest.RESUME_META_KEY: {"recovery_point_id": "call-7"},
        },
    )
    rail = ClientToolRail(
        conversation_id="c-1",
        view=parse_client_tool_view(req),
        resume_anchor=req.resume_recovery_point_id,
    )

    # **拒绝表达成终止请求**（`rail/base.py:299`）：抛异常会被框架剥壳后
    # 当成工具错误喂回模型，客户端收到的是重投而不是拒绝。
    ctx = _Ctx()
    await rail.before_tool_call(ctx)

    assert getattr(ctx, "_force_finish_request", None) is not None, (
        "客户端声称续接 call-7 却没交回它的结果，应拒绝而不是重投"
    )


async def test_a_call_other_than_the_resume_anchor_is_projected():
    """**不是本次续接锚点指向的调用 → 新请求，投影**。

    续接轮里 Agent 新发起的调用，其标识必然与本请求的恢复锚点不同——
    它该被投影，不是被拒。

    失败条件（实测）：把判别改成「只要是续接轮就拒」，本条转红。
    """
    from openjiuwen.core.runner.callback.errors import AbortError

    class _ToolCall:
        id = "call-NEW"
        name = "read_file"

    class _Inputs:
        tool_name = "read_file"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Ctx:
        #: 框架在 `AgentCallbackContext` 上的终止入口（`rail/base.py:299`）。
        #: **替身缺它，产品代码那行会抛 AttributeError**——
        #: 判据读到的是「拒绝没发生」，而真因是替身不完整。
        _force_finish_request = None

        def request_force_finish(self, result):
            self._force_finish_request = result

        session = _Sess()
        inputs = _Inputs()
        extra: dict = {"_resume_user_input": {"call-OLD": "上一次调用的结果"}}

    req = ServeRequest(
        conversation_id="c-1",
        metadata={
            "clientTools": [{"name": "read_file"}],
            ServeRequest.RESUME_META_KEY: {"recovery_point_id": "call-OLD"},
        },
    )
    rail = ClientToolRail(
        conversation_id="c-1",
        view=parse_client_tool_view(req),
        resume_anchor=req.resume_recovery_point_id,
    )

    with pytest.raises(AbortError) as e:
        await rail.before_tool_call(_Ctx())

    assert isinstance(e.value.cause, _tool_interrupt_cls()), (
        f"续接轮里的新调用被拒了——多轮协作会断：{e.value.cause!r}"
    )


def test_the_handler_passes_the_resume_anchor_into_the_rail():
    """**装配时把本请求的恢复锚点传进轨**——否则判别依据永远是空的。

    **这一条是变异验证逼出来的**：把 `handler.py` 里的
    `resume_anchor=request.resume_recovery_point_id` 改成空串，26 条判据全绿——
    因为它们都直接构造轨并手工传锚点，**没有一条走 handler 的装配路径**。
    这与上一版「判据用 `remember_pending` 手工摆状态」是同一种假绿。

    判据形态：读 handler 的 AST，确认装配调用里带了这个关键字实参且取自请求。

    失败条件（实测）：改成空串或删掉该实参，本条转红。
    """
    import pathlib

    src = (
        pathlib.Path(__file__).resolve().parents[1]
        / "adapters" / "outbound" / "agentcore" / "handler.py"
    ).read_text(encoding="utf-8")

    calls = _calls_to(ast.parse(src), "bind_client_tool_view")
    assert calls, "handler 里找不到装配调用"

    for call in calls:
        kw = {k.arg: k.value for k in call.keywords}
        assert "resume_anchor" in kw, "装配时没传恢复锚点——轨的判别依据永远为空"
        node = kw["resume_anchor"]
        assert isinstance(node, ast.Attribute) and node.attr == "resume_recovery_point_id", (
            "恢复锚点不是取自请求的 resume_recovery_point_id"
        )


@pytest.mark.anyio
async def test_bare_text_resume_on_the_anchor_is_accepted_not_rejected():
    """**锚点相符 + 裸文本载荷 → 接受**，这是唯一会真实走到的回程形态。

    与上一条判据（无恢复锚点 → 拒绝）是两支，分界在**载荷有没有按调用标识
    分发的映射**：

    - 有映射而本次调用不在其中 → 客户端说了续接哪次却没交回那次的结果 → 拒
      （上一条钉的就是这支，权威 `FEAT-009:39` 的「提交结果与 pending 调用集合的
      对应关系」）
    - 载荷是裸值 → **锚点本身已指明它属于哪次调用**，对应关系成立 → 接受

    **为什么这一支必须接受**：`ReActAgent` 的入口类型闸只收 `dict` 或 `str`，
    `AgentCoreHandler._build_resume_inputs` 对客户端续接只回 `{"query": <文本>}`，框架把
    该文本原样放进 `ctx.extra["_resume_user_input"]`；而 `inner_id = outer_id = tc.id`
    使锚点恒等于调用标识。混作一种拒掉，**每一次合法续接都会被判非法**——
    2026-09-06 审计判为 blocking 的正是这条（权威 `FEAT-009:37`：runtime 必须把
    客户端工具 outcome 作为恢复输入交回执行链路）。

    失败条件：去掉 `isinstance(inputs_map, dict)` 那个分界，本条转红（抛
    `_ResumeMismatch` 而不是返回文本）。
    """
    from agent_runtime.adapters.outbound.agentcore.client_tool_rail import (
        _submitted_result,
    )

    class _Ctx:
        extra = {"_resume_user_input": "客户端交回的裸文本"}

    got = _submitted_result(_Ctx(), "call-7", "call-7")
    assert got == "客户端交回的裸文本", f"锚点相符的裸文本该被接受，实得 {got!r}"


@pytest.mark.anyio
async def test_a_keyed_payload_missing_this_call_is_still_rejected():
    """对照组：**载荷带了映射、却没有本次调用那一项 → 仍然拒绝。**

    没有这一条，上一条的「接受裸值」可能被误读成「什么都接受」。
    这一支是权威 `FEAT-009:39` 要求的对应关系校验，不能被放宽。
    """
    from agent_runtime.adapters.outbound.agentcore.client_tool_rail import (
        _ResumeMismatch,
        _submitted_result,
    )

    class _Ctx:
        extra = {"_resume_user_input": {"call-other": "别的调用的结果"}}

    with pytest.raises(_ResumeMismatch):
        _submitted_result(_Ctx(), "call-7", "call-7")
