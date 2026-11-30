# coding: utf-8

"""入站 metadata 边界的判据（依赖倒置：投射规则属适配层；wire 类型不穿透）。

## 这组判据防的是什么

我方根设计 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md:151` 逐字写着 `ServeRequest` 的
「**A2A wire 类型不穿透**」；同文 `:116`（§1.1）写着「投影是投射，**投射规则属适配层**」。

修前两处都不成立：

1. **wire 类型穿透**。A2A 侧原本是 `dict(context.metadata)`——而协议报文里的 metadata
   是 protobuf `Struct`，`dict()` 只拆一层。实测嵌套值的运行时类型是：

       标量 "task_id": "T1"       -> str
       嵌套 "_resume": {...}       -> Struct     （**非 dict**）
       列表 "sub_task_path": [...] -> ListValue  （**非 list**）

   于是领域层那几个 `isinstance(..., dict)` / `isinstance(..., (list, tuple))` 判别
   **对任何直接来自 A2A 报文的嵌套值恒为假**——领域的正确性取决于外层有没有先替它转类型，
   而端口与领域对此零声明。

2. **控制键可被客户端置位**。`_resume` 决定一次请求算不算续接。当时它没被伪造成功，
   **靠的正是上面那条类型不匹配**——`Struct` 不是 `dict`，所以 `is_resume` 恒假。
   安全建立在一个类型 bug 上：一旦有人把 metadata 也过一遍归一（正是修复要做的事），
   注入立刻成立。**两件事必须一起做，只做归一会打开注入面。**

## 期望值的来源

- 根设计 `:140`（wire 类型不穿透）与 `:105`（投射规则属适配层）
- 同一条纪律在相邻代码里已被写下并执行：
  `agent_runtime/adapters/inbound/a2a/executor.py:160`——「客户端若在自己的请求里带了
  同名键，**不采信**——那是它伪造的，采信它等于把续接位置的控制权交给客户端」。
  那一处守的是 Task 元数据里的锚点，metadata 这一侧此前没有守。

## 每条判据怎样会失败

- 控制键不再剔除 → 第一、二条读到客户端伪造的值生效
- 类型归一被摘掉 → 第三条读到 `Struct` / `ListValue`
- 归一时把非控制键也吃掉 → 第四条读到业务字段丢失
- REST 通道从闭集变成透传口袋 → 第五条红
"""

from __future__ import annotations

from google.protobuf.struct_pb2 import Struct

from agent_runtime.adapters.inbound.a2a.protocol_adapter import to_execution_context
from agent_runtime.domain.context import ServeRequest
from agent_runtime.tests.doubles import FakeRequestContext

#: 适配层从协议上下文取到的**权威**任务标识。客户端说什么都不作数。
AUTHORITATIVE_TASK_ID = "T-authoritative"


def _from_wire(payload: dict) -> ServeRequest:
    """把一份**协议原样**的 metadata 走一遍去协议化。

    **经 protobuf `Struct` 构造**，不直接传原生字典——直接传原生字典测不出
    类型穿透那一半，而那正是修前的真实形态。
    """
    struct = Struct()
    struct.update(payload)
    return to_execution_context(
        FakeRequestContext(user_input="你好", task_id=AUTHORITATIVE_TASK_ID, metadata=dict(struct))
    )


def test_a_client_cannot_forge_a_resume_request_through_metadata() -> None:
    """客户端在自己的报文 metadata 里带续接标记时，**不采信**。

    采信它等于把「这次请求算不算续接」的控制权交给客户端——
    与 `executor.py:160` 守 Task 锚点是同一条纪律。

    **这条判据能失败**：不再剔除控制键立刻转红。
    """
    request = _from_wire({"_resume": {"recovery_point_id": "客户端伪造的锚点"}})

    assert request.is_resume is False
    assert ServeRequest.RESUME_META_KEY not in request.metadata


def test_a_client_cannot_override_the_authoritative_task_id_or_path() -> None:
    """客户端带的任务标识与层级路径不作数，权威值来自协议上下文。

    层级路径的长度即当前调用深度——客户端能改它，就能绕过调用深度收敛。

    **这条判据能失败**：不再剔除控制键立刻转红。
    """
    request = _from_wire(
        {"task_id": "客户端伪造的", "sub_task_path": ["伪造一", "伪造二", "伪造三"]}
    )

    assert request.task_id == AUTHORITATIVE_TASK_ID
    assert request.sub_task_path == ()


def test_wire_types_do_not_reach_the_domain() -> None:
    """协议库的结构类型不穿透进领域对象——嵌套值全是 Python 原生类型。

    根设计 `L2-overview.md:151` 对 `ServeRequest` 逐字写着「A2A wire 类型不穿透」。
    修前 `dict(Struct)` 只拆一层，嵌套值仍是 `Struct` 与 `ListValue`。

    **这条判据能失败**：把类型归一摘掉立刻转红——读到的会是协议库的类型。
    """
    request = _from_wire({"biz": {"nested": ["a", "b"], "flag": True, "n": 2}})

    biz = request.metadata["biz"]
    assert isinstance(biz, dict), f"嵌套映射仍是协议类型：{type(biz).__name__}"
    assert isinstance(biz["nested"], list), f"嵌套列表仍是协议类型：{type(biz['nested']).__name__}"
    assert biz["nested"] == ["a", "b"]
    assert biz["flag"] is True
    # protobuf 的数值一律是浮点——归一不做数值语义的改写，只做类型归一。
    assert biz["n"] == 2


def test_non_control_keys_are_passed_through() -> None:
    """非控制键照常透传——它们是业务侧的关联事实，不是 runtime 的控制面。

    **没有这一条，「剔除控制键」可以被实现成「把 metadata 整个丢掉」**，
    前两条判据照样绿而业务字段全丢。
    """
    request = _from_wire({"trace_id": "tr-1", "biz": {"k": "v"}, "_resume": {"x": 1}})

    assert request.metadata["trace_id"] == "tr-1"
    assert request.metadata["biz"] == {"k": "v"}


def test_the_rest_channel_metadata_stays_a_closed_set() -> None:
    """自定义 REST 通道的 metadata 是**闭集**，不是客户端字段的透传口袋。

    A2A 侧要剔除控制键，是因为那一侧把客户端 metadata 整个合并进来；
    REST 侧不需要，是因为它只写自己那几个键——三个关联事实加原始请求体（后者以专用键
    透传给宿主 Agent，与存量交给 Agent 的 `context["body"]` 对位，不是控制面）。**这条判据锁的正是那个前提**——
    哪天它改成透传客户端字段，注入面就在 REST 侧重新打开，而 A2A 侧的防护对它无效。

    **这条判据能失败**：把客户端字段并进该 metadata 立刻转红。
    """
    from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel  # noqa: PLC0415
    from agent_runtime.domain.context import CALLER_PARAMS_KEY  # noqa: PLC0415

    channel = MobileBankChannel()
    parsed = channel.parse_request(
        {"input": {"query": "问"}},
        path_params={"agent_id": "a", "conversation_id": "c", "project_id": "p"},
        headers={"content-type": "application/json"},
        params={"_resume": "伪造", "task_id": "伪造"},
    )
    request = channel.build_context(parsed)

    assert set(request.metadata) == {
        "trace_id",
        "agent_id",
        CALLER_PARAMS_KEY,
        ServeRequest.REQUEST_BODY_META_KEY,
    }, f"REST 通道的 metadata 不再是闭集：{sorted(request.metadata)}"
    assert request.is_resume is False
    # 查询串仍原样带下去——它落在专用键下，不是控制面。
    assert request.metadata[CALLER_PARAMS_KEY] == {"_resume": "伪造", "task_id": "伪造"}
    # 原始请求体同样落在专用键下、原样透传；查询串里的伪造控制键进不了它。
    assert request.request_body == {"input": {"query": "问"}}
