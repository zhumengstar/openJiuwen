# coding: utf-8

"""A2A 入口把身份三项传进执行请求的判据（生态融入：两条入口喂同一份输入）。

## 它锁的是什么

`ServeRequest` 的七字段面在权威里逐字点名
（`Technical-AF/docs/develop/02-features/FEAT-002-heterogeneous-agent-framework-compatibility.md:35`
的 MUST：「Adapter 必须以 `ServeRequest` 作为执行输入，消费其中的 `tenantId`、`userId`、
`conversationId`、`messages`、`stream`、`spaceId` 和 `metadata`」）。

修前 A2A 入口只填三样（文本、会话、租户），`user_id` / `space_id` 恒空、`stream` 恒真。
而**它们不是死字段**：同一份处理器 `adapters/outbound/agentcore/handler.py` 的
`_request_envs` 把它们组装成执行环境交给框架——走自定义 REST 入口时拿得到
（`adapters/inbound/rest/mobile_bank.py` 从 `x-user-id` 取），走 A2A 入口时恒拿不到。
**同一个 handler 被两条入口喂了不同的执行输入**，而「生态融入」要的正是
「把 handler 从 Java 侧搬过来行为不变」。

## 缺省值与上游同源

`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
com/openjiuwen/service/app/controller/a2a/A2AProtocolAdapter.java:49-62`：
`userId` 缺省 `anonymous`、`spaceId` 缺省 `default`、`tenantId` 有才设、
`stream` 显式置假再由流式执行器覆写。

## 每条判据怎样会失败

- 任一字段不再从头取 → 第一条红
- 缺省值改掉 → 第二条红
- `stream` 退回恒真 → 第三条红
"""
from __future__ import annotations

from agent_runtime.adapters.inbound.a2a.protocol_adapter import to_execution_context
from agent_runtime.tests.doubles import FakeRequestContext


class _CallContext:
    """协议库的调用上下文替身。

    `state` 里同时放请求头与方法名，与协议库自己的写法一致
    （`.venv/lib/python3.12/site-packages/a2a/server/routes/common.py:65` 写 `headers`，
    `.venv/.../routes/jsonrpc_dispatcher.py:304` 写 `method`）——**两个键必须在同一个
    字典里**，分开放会让判据绕过被验的那条取值路径。
    """

    def __init__(self, headers: dict, method: str = "") -> None:
        self.state: dict = {"headers": headers}
        if method:
            self.state["method"] = method


def _ctx(headers: dict | None = None, method: str = "", tenant: str = "") -> FakeRequestContext:
    """去协议化实际读取的那几项；`tenant` 对应协议库的 `RequestContext.tenant`。"""
    call_context = _CallContext(headers, method) if headers is not None else None
    return FakeRequestContext(
        user_input="查余额", task_id="", tenant=tenant, call_context=call_context
    )


def test_identity_headers_reach_the_execution_request() -> None:
    """`x-user-id` / `x-space-id` / `x-tenant-id` 进到执行请求里。

    **这条判据能失败**：任一字段不再从头取立刻转红。

    权威 `FEAT-001:37` MUST（普通 client inbound 调用）：runtime 须允许外部 client 直接
    通过标准 A2A 服务入口调用 Agent，**该入口不得要求调用方了解底层 Agent 框架**。
    本判据里调用方只给了三个标准请求头，标识就落进了执行请求——
    它不需要知道后面是哪个框架，也没有一处地方要它交代这件事。

    另据 `FEAT-001:105`：runtime 可以在日志、metadata、trace 或网关层区分调用来源，
    但**不得为不同来源定义互相漂移的执行语义**。本判据里来源信息只是被带进执行请求，
    没有据此分出第二条执行路径——区分止于上下文，不进入语义。
    """
    request = to_execution_context(
        _ctx({"X-User-Id": "u-42", "x-space-id": "s-9", "X-Tenant-Id": "t-7"})
    )

    assert request.user_id == "u-42", f"用户标识没进来：{request.user_id!r}"
    assert request.space_id == "s-9", f"空间标识没进来：{request.space_id!r}"
    assert request.tenant_id == "t-7", f"租户标识没进来：{request.tenant_id!r}"


def test_the_defaults_match_the_upstream_ones() -> None:
    """不带身份头时取上游的同一组缺省值。

    上游 `A2AProtocolAdapter.java:49-62`：`userId` → `anonymous`、`spaceId` → `default`。

    **这条判据能失败**：把缺省改成空串（即修前的行为）立刻转红。
    """
    request = to_execution_context(_ctx({}))

    assert request.user_id == "anonymous", f"用户标识缺省不是 anonymous：{request.user_id!r}"
    assert request.space_id == "default", f"空间标识缺省不是 default：{request.space_id!r}"


def test_the_stream_flag_follows_the_actual_method() -> None:
    """`stream` 跟随本次调用的真实方法，不是恒定值。

    ## 恒定值的两个版本都错过

    最早恒为真：非流式的 `SendMessage` 进来时执行输入也说自己是流式的。
    改后恒为假、并在注释里声称「由执行器在流式路径覆写」——**那个覆写点从未存在**
    （`agent_runtime/adapters/inbound/a2a/executor.py` 全文没有写 `stream` 的语句），
    于是流式调用反过来被判成非流式。两个版本各错一半，且都不报错。

    判据因此要**两个方向都锁**：只锁默认值，就是上一版通过的那种锁法。

    上游据 `_a2a_stream` 分流（`openJiuwen/agent-runtime-java/service/agent-service-app/
    src/main/java/com/openjiuwen/service/app/controller/a2a/A2AAgentExecutor.java:87-88`
    与 `:121`）；协议库这一侧的等价标记是 `state['method']`。

    **这条判据能失败**：退回任一恒定值立刻转红（恒真则第一条挂，恒假则第二、三条挂）。
    """
    assert to_execution_context(_ctx({}, method="SendMessage")).stream is False
    assert to_execution_context(_ctx({}, method="SendStreamingMessage")).stream is True
    # 订阅既有任务同样是流式路径——协议库把两者放在同一个分支里
    # （`.venv/lib/python3.12/site-packages/a2a/server/routes/jsonrpc_dispatcher.py:308`）。
    assert to_execution_context(_ctx({}, method="SubscribeToTask")).stream is True


def test_the_stream_flag_defaults_to_false_without_a_method() -> None:
    """取不到方法名时按非流式——与上游缺省一致，也与阻塞语义一致。

    宿主换掉上下文构造器、或不经 JSON-RPC 派发直接调执行器时会走到这一支。
    """
    assert to_execution_context(_ctx({})).stream is False
    assert to_execution_context(_ctx(None)).stream is False


def test_no_call_context_falls_back_to_the_defaults() -> None:
    """宿主换掉上下文构造器、取不到头时，各字段走各自缺省，不抛。

    取不到头是合法形态（`call_context` 为 `None`），不该让整条请求失败。
    """
    request = to_execution_context(_ctx(None))

    assert request.user_id == "anonymous"
    assert request.space_id == "default"
    assert request.tenant_id == ""


def test_protocol_tenant_cannot_override_the_trusted_tenant_header() -> None:
    """请求参数里的 `tenant` 与请求头 `x-tenant-id` 同时出现时，执行请求取请求头。

    期望值来源：权威 FEAT-001 L2 的入站 header 透传约定——租户只来自请求头白名单
    `x-tenant-id`，任意其他来源不进入 Agent 上下文；上游
    `A2AProtocolAdapter.toServeRequest` 只从请求头取 `tenantId`（上游提交 1d84f41
    删掉了协议租户的读取）。

    **这是安全边界**：协议库把客户端自填的 `params.tenant` 原样放进请求上下文
    （a2a-sdk 1.0.0 `server/routes/jsonrpc_dispatcher.py` 的 `handle_requests`：
    `call_context.tenant = getattr(specific_request, 'tenant', '')`）。采信它，
    客户端就能盖掉网关写入的受信租户头。

    **这条判据能失败**：租户改回「协议租户优先、请求头回退」即红。
    """
    request = to_execution_context(_ctx({"x-tenant-id": "tenant-b"}, tenant="tenant-a"))

    assert request.tenant_id == "tenant-b", (
        f"客户端自填的租户盖掉了受信请求头：{request.tenant_id!r}"
    )


def test_protocol_tenant_alone_does_not_reach_the_execution_request() -> None:
    """只有请求参数里的 `tenant`、没有请求头时，执行请求的租户为空。

    **这条判据能失败**：把协议租户当作请求头缺失时的回退值即红——
    那样未经网关写头的请求仍能自报租户。
    """
    request = to_execution_context(_ctx({}, tenant="tenant-a"))

    assert request.tenant_id == "", f"协议租户进了执行请求：{request.tenant_id!r}"
