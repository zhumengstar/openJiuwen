# coding: utf-8
# pytest 类式判据与端口替身：判据方法与替身方法实现的是协议契约，
# 必须保持实例方法——上游 Java 侧实现接口的方法同样不能是 static（G.CLS.07 对其不成立）。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator


"""FEAT-017 控制面桥判据：事件 → 标准 A2A 请求 → 标准入口。

## 本片是整个特性最承重的一件

权威 `Technical-AF/docs/develop/02-features/FEAT-017-bus-event-subscription-consumption.md:42`
是 MUST：「事件消费后必须进入与 `FEAT-001` 标准 A2A 服务入口**等价**的 Task 控制面，
**不得新增 bus 专用执行协议**」。同文 `FEAT-017:115` 进一步禁止「绕过 TaskStore、MainEventBus、
Task 状态机或 handler 执行边界直接驱动业务 Agent」。

**这两条在代码里的表现是同一件事**：桥接只能调 a2a-sdk 的 `RequestHandler`，
不能自己碰 Task、不能自己调 handler、不能自己写状态。判据因此分两组：

- **行为组**：五类事件各自落到 `RequestHandler` 的哪个方法上
- **结构组**：AST 扫桥接的源码，确认它不 import 任何执行件、不碰任何状态写入面

结构组不可省。行为组用替身 handler 时，「桥接自己另外还做了什么」看不见——
替身只记录自己被调用，不知道调用方在它之外干了什么。

## 判 `on_message_send` 还是 `on_message_send_stream`

由载荷的方法名决定（`SendMessage` vs `SendStreamingMessage`），**不由事件类型决定**。
上游同级详设 §3.2 逐字：「创建事件中的 payload 决定阻塞或流式 send 语义；
事件名称不额外复制 A2A method」。
"""
from __future__ import annotations

import ast
import asyncio
import base64
import json
import pathlib
from typing import Any

import pytest

from agent_runtime.adapters.inbound.bus.a2a_bridge import A2AControlPlaneBridge
from agent_runtime.domain.bus.envelope import parse_envelope

_NOW = 1_800_000_000.0
_SERVICE = "billing-runtime"


def _envelope(**over):
    base = {
        "schemaVersion": "1.0",
        "eventType": "CLIENT_INVOCATION_REQUESTED",
        "messageId": "msg-1",
        "tenantId": "t-1",
        "sourceServiceId": "gateway",
        "targetServiceId": _SERVICE,
        "correlationId": "corr-1",
        "traceId": "trace-1",
        "idempotencyKey": "idem-1",
        "deadline": _NOW + 60,
        "inlinePayload": '{"jsonrpc":"2.0","id":"r-1",'
                         '"method":"SendMessage","params":{"message":{"parts":[{"text":"你好"}]}}}',
    }
    base.update(over)
    return parse_envelope(base, now=_NOW, service_id=_SERVICE)


class _Handler:
    """a2a-sdk `RequestHandler` 的替身：**只记账**，不含判断。

    方法面取自 `.venv/lib/python3.12/site-packages/a2a/server/request_handlers/request_handler.py`
    的 `on_get_task`／`on_cancel_task`／`on_message_send`／`on_message_send_stream`，
    不自造——桥接按端口调用，替身少一个方法就等于放宽了考核面。
    """

    def __init__(self, *, task_id: str = "task-1", state: Any = None) -> None:
        self.task_id = task_id
        #: 标准入口返回时 Task 的状态。默认 `None`（状态未知）——
        #: 既有判据验的是路由与参数，不涉及状态。
        self.state = state
        self.calls: list[tuple[str, Any]] = []
        #: **调用上下文也要记**：租户经上下文交给标准入口，
        #: 不记它则「桥接有没有把租户交出去」没有任何考核面——
        #: 实测过，那一行删掉时本文件十九条判据全绿。
        self.contexts: list[Any] = []

    async def on_message_send(self, params, context=None):
        self.calls.append(("on_message_send", params))
        self.contexts.append(context)
        return _Task(self.task_id, self.state)

    async def on_message_send_stream(self, params, context=None):
        self.calls.append(("on_message_send_stream", params))
        self.contexts.append(context)
        yield _Task(self.task_id, self.state)

    async def on_get_task(self, params, context=None):
        self.calls.append(("on_get_task", params))
        self.contexts.append(context)
        return _Task(self.task_id, self.state)

    async def on_cancel_task(self, params, context=None):
        self.calls.append(("on_cancel_task", params))
        self.contexts.append(context)
        return _Task(self.task_id, self.state)


class _Status:
    def __init__(self, state: Any) -> None:
        self.state = state


class _Task:
    """Task 替身。**必须能带状态**：桥接按状态判「本次窗口内跑完了没有」，
    状态恒缺时那条判断在本文件恒取同一支——两发变异实测全绿。
    """

    def __init__(self, task_id: str, state: Any = None) -> None:
        self.id = task_id
        self.status = _Status(state)


def _bridge(handler=None, **over) -> A2AControlPlaneBridge:
    return A2AControlPlaneBridge(request_handler=handler or _Handler(), **over)


def _run(bridge, envelope, *, task_id: str):
    return asyncio.run(bridge.dispatch(envelope, task_id=task_id))


class TestEventToStandardEntry:
    """创建、查询、订阅各两族，共六类事件落到标准入口的方法。"""

    @pytest.mark.parametrize(
        "event_type,wrong_method",
        [
            ("CLIENT_INVOCATION_QUERY_REQUESTED", "ListTasks"),
            ("CLIENT_INVOCATION_QUERY_REQUESTED", "CancelTask"),
            ("CLIENT_STREAM_SUBSCRIBE_REQUESTED", "GetTask"),
        ],
    )
    def test_a_payload_method_that_contradicts_the_event_type_is_refused(
        self, event_type, wrong_method
    ) -> None:
        """载荷方法名与事件类型矛盾时拒绝（上游 `requireMethod`）。

        上游逐字如此：查询事件要求 `GetTask`、订阅事件要求 `SubscribeToTask`，
        不匹配即 `InvalidRequestError`
        （`openJiuwen/agent-solution/common/agent-runtime-ext-java/agent-service-bus-consumer/`
        `src/main/java/com/openjiuwen/service/bus/consumer/a2a/RequestHandlerBusA2aBridge.java`）。

        **不校验的后果是静默改语义**：载荷写 `CancelTask` 而事件类型是查询时，
        本件按事件类型走查询——调用方以为取消了，Task 还在跑。

        锚两条：`FEAT-017:155`（**查询事件不得创建新 Task**）、
        `FEAT-017:156`（**取消事件必须进入 Task owner 的取消语义，
        不得只在总线侧标记取消**）。本条断言方法名不符时标准入口一次都没被调到，
        那是这两条的前置：走错方法就没有「不建 Task」「进所有者语义」可言。
        `ListTasks` 同理：`FEAT-017:68` 提到「查询 Task 或任务列表」，
        而列表形态**上游未实现、本版不跟进**，被这条一并拦住而不是当成单 Task 查询。
        """
        handler = _Handler()
        with pytest.raises(ValueError) as excinfo:
            _run(_bridge(handler), _envelope(
                eventType=event_type,
                inlinePayload='{"jsonrpc":"2.0","id":"r-1","method":"%s","params":{"id":"task-1"}}' % wrong_method,
            ), task_id="task-1")

        assert "method" in str(excinfo.value).lower() or "方法" in str(excinfo.value)
        assert handler.calls == [], "方法名不匹配却已经调了标准入口"

    def test_a_payload_without_a_method_name_is_an_invalid_request(self) -> None:
        """载荷不带方法名 → -32600 `Invalid Request`，标准入口一次都不调（待修清单 N112）。

        上游 `BusA2AJsonRpcSupport.validateEnvelope`：`method` 缺省、不是字符串或为空白即
        `InvalidRequestError("Invalid Request")`。此前本侧按事件类型取默认方法名照常受理。
        """
        from agent_runtime.adapters.inbound.bus.a2a_bridge import MalformedMessage  # noqa: PLC0415

        handler = _Handler()
        with pytest.raises(MalformedMessage) as excinfo:
            _run(_bridge(handler), _envelope(
                eventType="CLIENT_INVOCATION_QUERY_REQUESTED",
                inlinePayload='{"jsonrpc":"2.0","id":"r-1","params":{"id":"task-1"}}',
            ), task_id="task-1")

        assert (excinfo.value.code, excinfo.value.request_id) == (-32600, "r-1")
        assert handler.calls == []

    @pytest.mark.parametrize(
        "state_name",
        [
            "TASK_STATE_COMPLETED", "TASK_STATE_FAILED", "TASK_STATE_CANCELED", "TASK_STATE_REJECTED",
            "TASK_STATE_WORKING", "TASK_STATE_INPUT_REQUIRED", "TASK_STATE_SUBMITTED",
        ],
    )
    def test_a_blocking_call_brings_back_the_whole_json_rpc_response_whatever_the_state(self, state_name) -> None:
        """阻塞调用返回什么都带回：载荷只有 `a2aResponse` 一项，是整段 JSON-RPC 响应，`result` 下包一层 `task`
        （待修清单 N109）。

        上游 `RuntimeBusEventConsumer.admitAndProject`：`result.response() != null` 即 `projectResponse`，不判是否落定；
        数据是 `bridge.response(payload, result)` 经 `A2aJsonRpcResponseSerializer.sendMessage` 编出的响应（JDK 17 实测
        形态 `{"jsonrpc":"2.0","id":…,"result":{"task":{…}}}`）。**怎样才会失败**：此前只在终态带回、且只带标识与状态。
        """
        from a2a.types import a2a_pb2

        handler = _Handler(state=getattr(a2a_pb2, state_name))
        outcome = _run(_bridge(handler), _envelope(), task_id="task-1")

        assert set(outcome.payload) == {"a2aResponse"}
        response = outcome.payload["a2aResponse"]
        assert (response["jsonrpc"], set(response["result"])) == ("2.0", {"task"})
        assert response["result"]["task"]["id"] == "task-1"
        assert response["result"]["task"]["status"]["state"] == state_name

    @pytest.mark.parametrize(
        "event_type,payload_method",
        [
            ("CLIENT_INVOCATION_REQUESTED", "SendMessage"),
            ("CLIENT_INVOCATION_QUERY_REQUESTED", "GetTask"),
            ("CLIENT_STREAM_SUBSCRIBE_REQUESTED", "SubscribeToTask"),
        ],
    )
    def test_every_path_hands_the_tenant_to_the_standard_entry(
        self, event_type, payload_method
    ) -> None:
        """**每条路径**都把租户放进调用上下文交给标准入口（`FEAT-017:56`／`:164`）。

        **为什么必须逐条覆盖**：租户是读路径核验 Task 归属的唯一依据
        （协议库的 `on_get_task` 只按标识取、不看 `params.tenant`，
        `a2a-sdk 1.0.0 · server/request_handlers/default_request_handler.py`
        的 `DefaultRequestHandler.on_get_task`）。哪条路径漏了，那条路径上的
        跨租户查询就照常返回别人的 Task，而对外表现是「查询正常工作」。
        上游同法：其桥接把 `params.tenant()` 传进 `onGetTask`。

        **这条判的是交出去了没有，不是核验逻辑本身**——后者由
        `test_bus_task_projector.py` 的 `TestProjectingTaskStore` 覆盖。
        实测过：桥接构造上下文那一行去掉租户后，本组转红而那二十一条全绿。
        """
        handler = _Handler()
        bridge = _bridge(handler)
        # 发消息的 `params` 只认 `message`／`configuration`／`metadata`／`tenant` 四个顶层键
        # （上游 `BusA2AJsonRpcSupport.validateKnownFields`），故创建类路径带消息、不带 `id`。
        params = (
            '{"message":{"parts":[{"text":"hi"}]}}'
            if payload_method == "SendMessage" else '{"id":"task-1"}'
        )
        _run(bridge, _envelope(
            eventType=event_type,
            tenantId="t-owner",
            inlinePayload='{"jsonrpc":"2.0","id":"r-1","method":"%s","params":%s}' % (payload_method, params),
        ), task_id="task-1")

        assert handler.contexts, "标准入口一次都没被调到"
        for ctx in handler.contexts:
            assert getattr(ctx, "tenant", "") == "t-owner", (
                f"{event_type} 这条路径没把租户交给标准入口：{ctx!r}"
            )

    def test_a_blocking_create_lands_on_message_send(self) -> None:
        """TC-017-001 载荷方法名是 `SendMessage` → 阻塞发消息。

        锚三条：`FEAT-017:42`（进入与标准入口等价的 Task 控制面，不新增 bus
        专用执行协议）、`FEAT-017:44`（对载荷的解释保持 A2A JSON-RPC 语义兼容，
        业务处理器不感知调用来自 HTTP 还是总线）、`FEAT-017:47`（等待窗口内
        可完成的一次性调用发响应投影，载荷为 A2A JSON-RPC 响应）。
        """
        handler = _Handler()
        _run(_bridge(handler), _envelope(), task_id="task-1")
        assert [name for name, _ in handler.calls] == ["on_message_send"]

    def test_a_streaming_create_lands_on_message_send_stream(self) -> None:
        """载荷方法名是 `SendStreamingMessage` → 流式发消息。

        **由载荷决定，不由事件类型决定**：上游同级详设 §3.2 逐字
        「创建事件中的 payload 决定阻塞或流式 send 语义；事件名称不额外复制 A2A method」。
        同一个 `CLIENT_INVOCATION_REQUESTED` 两种载荷落到两个方法上。
        """
        handler = _Handler()
        _run(
            _bridge(handler),
            _envelope(inlinePayload='{"jsonrpc":"2.0","id":"r-1",'
                                    '"method":"SendStreamingMessage","params":{"message":{"parts":[{"text":"跑"}]}}}'),
            task_id="task-1",
        )
        assert [name for name, _ in handler.calls] == ["on_message_send_stream"]

    @pytest.mark.parametrize(
        "event_type, method, expected",
        [
            ("CLIENT_INVOCATION_QUERY_REQUESTED", "GetTask", ["on_get_task"]),
            ("A2A_CALL_QUERY_REQUESTED", "GetTask", ["on_get_task"]),
        ],
    )
    def test_control_events_land_on_their_standard_methods(
        self, event_type, method, expected
    ) -> None:
        """TC-017-002/006 查询**逐个**落到标准方法（取消事件上游不收，待修清单 N87）。

        锚两条：`FEAT-017:72`（服务间查询须返回 A2A 兼容 Task 快照或错误投影）、
        `FEAT-017:113`（总线事件消费与 HTTP 调用共享同一套 Task 生命周期语义）。
        """
        handler = _Handler()
        _run(
            _bridge(handler),
            _envelope(
                eventType=event_type,
                inlinePayload='{"jsonrpc":"2.0","id":"r-1","method":"%s","params":{"id":"task-9"}}' % method,
            ),
            task_id="task-9",
        )
        assert [name for name, _ in handler.calls] == expected

    @pytest.mark.parametrize(
        "event_type",
        ["CLIENT_STREAM_SUBSCRIBE_REQUESTED", "A2A_STREAM_SUBSCRIBE_REQUESTED"],
    )
    def test_subscribe_checks_availability_via_get_task(self, event_type) -> None:
        """TC-017-004/008 订阅事件走**可订阅性检查**（取 Task），不建流。

        上游同级详设 §3.2：订阅事件映射到「`onGetTask` 的可订阅性检查」——
        真正的 SSE 由调用方经 HTTP 建立，总线上只发「流可订阅了」这个事实。

        另锚 `FEAT-017:157`（**订阅事件只准备已有 Task 的 SSE 订阅面，
        不得在找不到 Task 时新建**）——本条断言订阅走的是取 Task 那一步，
        而不是发消息建 Task。走成建 Task 时本条转红。

        锚 `FEAT-017:49`（Task 的 SSE 可被订阅时必须发流准备投影并携带任务标识
        与流引用）。
        """
        handler = _Handler()
        outcome = _run(
            _bridge(handler),
            _envelope(
                eventType=event_type,
                inlinePayload='{"jsonrpc":"2.0","id":"r-1","method":"SubscribeToTask","params":{"id":"task-9"}}',
            ),
            task_id="task-9",
        )
        assert [name for name, _ in handler.calls] == ["on_get_task"]
        assert outcome.stream_ref, "订阅事件须签发流引用"

    def test_the_task_id_flows_into_the_standard_params(self) -> None:
        """传入的目标任务标识进查询标准请求参数——桥接不另生成一个。

        锚 `FEAT-017:74`（服务间订阅须基于远端任务标识发布流准备或失败投影）——
        标识从事件一路流到标准入口，是那条投影能带对标识的前提。
        """
        handler = _Handler()
        _run(
            _bridge(handler),
            _envelope(
                eventType="CLIENT_INVOCATION_QUERY_REQUESTED",
                inlinePayload='{"jsonrpc":"2.0","id":"r-1","method":"GetTask","params":{"id":"task-9"}}',
            ),
            task_id="task-9",
        )
        _, params = handler.calls[0]
        assert getattr(params, "id", None) == "task-9"


# ── 载荷保真：本组写成模块级函数，不写成类 ──────────────────────────────
#
# 本文件其余各组都是类。**这一组刻意不是**：上游扫描的 `add-staticmethod-or-classmethod-decorator`
# 对「类里带 self 却不用 self 的方法」逐条报，本文件既有的那些方法全在它的命中里
# （靠基线扣掉，不是靠豁免），而**本仓的 pylint 抑制标记上游不认**——同模块另一处
# 踩过：就地抑制后重推，上游仍报同一处。新增的判据要么用上 self，要么别放进类。
# 用不上 self 而硬凑一个，是为了迁就尺子改代码；写成模块级函数则本来就没有这个问题。
#
# 权威 `FEAT-017` 的「A2A payload 兼容」是 MUST：「runtime 对事件 payload 的解释必须
# 保持 A2A JSON-RPC / Task / SSE 语义兼容；业务 handler 不应感知调用来自 HTTP 还是总线」。
# **有损重建不是解释**——业务处理器从 HTTP 那条路能拿到的东西，从总线这条路也必须拿得到。
#
# 这一组是特性审计记的两处假绿的直接对应物：桥接此前只搬带文本的片段，`taskId`
# 从来没被读过。**既有的三十九条判据一条都不红**——它们问的是「落到哪个方法上」
# 「带没带租户」，没有一条问过「消息本身搬全了没有」。


def _sent_message(payload: dict):
    """发一条载荷，把交到标准入口的那个消息取回来。"""
    handler = _Handler()
    _run(
        _bridge(handler),
        _envelope(inlinePayload=json.dumps({"jsonrpc": "2.0", "id": "r-1", **payload}, ensure_ascii=False)),
        task_id="task-1",
    )
    name, params = handler.calls[0]
    assert name == "on_message_send"
    return params.message


def test_a_payload_task_id_reaches_the_standard_request() -> None:
    """带 `taskId` 的载荷是**续接**，不能被降级成新建。

    我方详设逐字禁止这个降级——「禁止把续接降级成新建请求」。降级不报错：
    客户端以为自己在推进已有 Task，而运行时每一条事件都另起一轮。

    怎样才会失败：不把载荷的 `taskId` 交出去即红。
    """
    message = _sent_message({
        "method": "SendMessage",
        "params": {"message": {"taskId": "task-existing", "parts": [{"text": "接着说"}]}},
    })
    assert message.task_id == "task-existing", (
        f"载荷带了 taskId，标准请求里却没有：{message}")


def test_non_text_parts_survive_the_crossing() -> None:
    """文件、数据、链接三类片段与片段级属性都要过得来。

    此前只搬带 `text` 的片段，**只带附件的消息到达业务处理器时片段为空**——
    而它在 HTTP 那条路上是完好的。

    怎样才会失败：改回只搬 text 即红。
    """
    raw_b64 = base64.b64encode(b"PDF-bytes").decode()
    message = _sent_message({
        "method": "SendMessage",
        "params": {"message": {"parts": [
            {"raw": raw_b64, "filename": "report.pdf", "mediaType": "application/pdf"},
            {"url": "https://example.com/a.png", "mediaType": "image/png"},
            {"data": {"amount": 12, "currency": "CNY"}},
            {"text": "见附件", "metadata": {"lang": "zh"}},
        ]}},
    })
    assert len(message.parts) == 4, f"片段少了：{message.parts}"
    assert message.parts[0].raw == b"PDF-bytes"
    assert message.parts[0].filename == "report.pdf"
    assert message.parts[0].media_type == "application/pdf"
    assert message.parts[1].url == "https://example.com/a.png"
    assert message.parts[2].data.struct_value["amount"] == 12
    assert message.parts[3].text == "见附件"
    assert dict(message.parts[3].metadata) == {"lang": "zh"}


def test_message_level_metadata_and_reference_ids_survive() -> None:
    """消息级的 `metadata`／`extensions`／`referenceTaskIds` 同样不得丢。

    怎样才会失败：只搬 parts 不搬这三样即红。
    """
    message = _sent_message({
        "method": "SendMessage",
        "params": {"message": {
            "parts": [{"text": "hi"}],
            "metadata": {"channel": "bus"},
            "extensions": ["ext-a"],
            "referenceTaskIds": ["ref-1", "ref-2"],
        }},
    })
    assert dict(message.metadata) == {"channel": "bus"}
    assert list(message.extensions) == ["ext-a"]
    assert list(message.reference_task_ids) == ["ref-1", "ref-2"]


def test_the_fields_the_bridge_owns_are_still_the_bridges() -> None:
    """`messageId`（载荷没带时）与 `role` 仍由桥接决定；载荷里调用方给的 `contextId` 原样交给标准入口。

    期望值来源：上游 `RequestHandlerBusA2aBridge.bindBusIdentity`——`contextId` 非空白即「binds as-is」，不改载荷；
    协议库把消息标识标为必填、入站角色必须显式给。**怎样才会失败**：此前桥以信封 correlation 覆盖 `contextId`。
    """
    message = _sent_message({
        "method": "SendMessage",
        "params": {"message": {
            "contextId": "载荷自己写的会话",
            "role": "ROLE_AGENT",
            "parts": [{"text": "hi"}],
        }},
    })
    from a2a.types.a2a_pb2 import ROLE_USER  # noqa: PLC0415

    assert message.context_id == "载荷自己写的会话", "调用方给的会话标识应原样保留"
    assert message.role == ROLE_USER, "入站角色恒为 user"
    assert message.message_id == "msg-1", "消息标识应回落到信封的消息标识"


def test_a_continuation_without_a_context_id_is_left_to_the_standard_entry() -> None:
    """只带 `taskId`、不带 `contextId` → 桥不填会话标识，由标准入口按被续接的 Task 定（上游 `bindBusIdentity`
    这一支只用于轨迹身份、不改载荷）。
    """
    message = _sent_message({
        "method": "SendMessage",
        "params": {"message": {"taskId": "task-existing", "parts": [{"text": "接着说"}]}},
    })
    assert message.context_id == ""


def test_a_first_hop_without_context_or_task_gets_a_fresh_context_id() -> None:
    """`contextId` 与 `taskId` 都空白 → 桥生成一个新的会话标识，不取信封 correlation（上游 `UUID.randomUUID()`
    注入载荷）；两次首跳各得一个。
    """
    import uuid as _uuid  # noqa: PLC0415

    payload = {"method": "SendMessage", "params": {"message": {"contextId": "  ", "parts": [{"text": "hi"}]}}}
    first, second = _sent_message(payload), _sent_message(payload)
    assert first.context_id != "corr-1"
    assert str(_uuid.UUID(first.context_id)) == first.context_id
    assert first.context_id != second.context_id


def test_a_message_that_is_not_a_valid_a2a_message_is_refused() -> None:
    """载荷解不动时要抛，不能只搬认识的那部分。

    **静默裁剪会让「载荷坏了」与「载荷没带那些字段」在下游长得一样。**
    与同模块的租户不符同法：不悄悄以自己的理解覆盖。
    """
    from agent_runtime.adapters.inbound.bus.a2a_bridge import (  # noqa: PLC0415
        MalformedMessage,
    )

    with pytest.raises(MalformedMessage):
        _sent_message({
            "method": "SendMessage",
            "params": {"message": {"parts": [{"text": {"不是": "字符串"}}]}},
        })


def test_a_message_that_is_not_a_json_object_is_malformed() -> None:
    """`message` 不是 JSON object 时同样抛 `MalformedMessage`，不漏成别的异常。

    **两种形态能绕开解析那一段的捕获**：数组能被 `dict()` 转成字典、解析通过，
    随后在捕获范围之外按键取值时抛属性错误；字符串在 `dict()` 里抛值错误，
    而那一段只捕解析错误、类型错误与属性错误。抛出的不是本件声明的异常，
    「载荷坏了」与「载荷没带那些字段」在下游又长得一样了。

    社区 committer 2026-09-18 在 MR !531 上指出数组那一支；字符串一支是照它复现时
    一并查出的，只补数组一条测不到它。

    **这条判据能失败**：去掉解析前的「必须是 JSON object」校验，数组与字符串两种
    形态分别抛属性错误与值错误，本条转红。
    """
    from agent_runtime.adapters.inbound.bus.a2a_bridge import (  # noqa: PLC0415
        MalformedMessage,
    )

    for shape in ([["parts", []]], "hello", 3.5):
        with pytest.raises(MalformedMessage):
            _sent_message({"method": "SendMessage", "params": {"message": shape}})


class TestStreamReferenceIssuance:
    """流引用由桥接签发——它知道这个 Task 的流可不可订阅。"""

    def test_only_subscribe_events_get_a_reference(self) -> None:
        """**只有订阅事件签发引用**：其余事件的投影里不该有它。

        接受投影带引用会让调用方以为流已就绪，而那时 Task 可能刚建、还没产出任何东西
        （`FEAT-017:144`：接受与流准备必须分离）。
        """
        bridge = _bridge()
        create = _run(bridge, _envelope(), task_id="task-1")
        assert create.stream_ref == "", "创建类事件签发了流引用"

    def test_the_reference_binds_the_task_id_that_goes_on_the_wire(self) -> None:
        """引用绑的是**投影里那个任务标识**，不是预留的那个。

        权威 `FEAT-017:80` 要求流准备事件同时携带 `taskId` 与 `streamRef`，
        上游同级详设 §3.4 要求解析时「同时匹配 `tenantId + taskId`」——
        两者必须是同一个值，否则调用方拿投影里的标识配投影里的引用一定解析不通。

        投影用的是桥接的返回值（标准入口给的那个），故引用也绑它。
        **这一条测的正是「两处取同一个值」**：绑预留标识时，本条转红。
        """
        from agent_runtime.adapters.inbound.bus.stream_reference import (
            StreamReferenceService,
        )

        refs = StreamReferenceService(now=lambda: _NOW)
        # handler 返回的标识与预留的不同 —— 构造出「两个候选」的场景
        bridge = _bridge(_Handler(task_id="task-from-entry"), stream_references=refs)
        outcome = _run(
            bridge,
            _envelope(
                eventType="CLIENT_STREAM_SUBSCRIBE_REQUESTED",
                inlinePayload='{"jsonrpc":"2.0","id":"r-1","method":"SubscribeToTask","params":{"id":"task-9"}}',
            ),
            task_id="task-9",
        )
        assert outcome.task_id == "task-from-entry"
        assert refs.resolve(
            outcome.stream_ref, tenant_id="t-1", task_id=outcome.task_id
        ) is True, "引用没绑投影里那个标识"
        assert refs.resolve(
            outcome.stream_ref, tenant_id="t-2", task_id=outcome.task_id
        ) is False, "跨租户解析通了"


class TestNoPrivateExecutionPath:
    """TC-017-021 结构判据：桥接不新建执行协议（`FEAT-017:42`、`:115`、`:194`）。

    **不可省**：行为组用替身 handler 时，「桥接自己另外还做了什么」看不见——
    替身只记录自己被调用，不知道调用方在它之外干了什么。
    """

    @staticmethod
    def _source() -> str:
        path = (
            pathlib.Path(__file__).resolve().parents[1]
            / "adapters" / "inbound" / "bus" / "a2a_bridge.py"
        )
        assert path.is_file(), f"桥接件不存在：{path}"
        return path.read_text(encoding="utf-8")

    def _imports(self) -> set[str]:
        tree = ast.parse(self._source())
        names: set[str] = set()
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                names.update(a.name for a in node.names)
            elif isinstance(node, ast.ImportFrom) and node.module:
                names.add(node.module)
                # `from 包 import 子模块` 导入的是子模块本身，只看 module 会漏掉它
                names.update(f"{node.module}.{a.name}" for a in node.names)
        return names

    def test_it_does_not_import_any_execution_component(self) -> None:
        """不 import 编排层、处理器、执行器——那三样是标准入口背后的东西。

        **机械枚举被禁模块，不写死几个名字**：凡 `application.serve`、
        `adapters.inbound.a2a.executor` 一类都在禁列。桥接一旦碰它们，
        就等于在标准入口之外另开了一条执行路径。

        锚 `FEAT-017:115`：bus 事件不得绕过 TaskStore、主事件总线、Task 状态机
        或处理器执行边界直接驱动业务 Agent。
        """
        banned_prefixes = (
            "agent_runtime.application.serve",
            "agent_runtime.adapters.inbound.a2a.executor",
            "agent_runtime.adapters.outbound.agentcore",
            "agent_runtime.ports.handler",
        )
        for module in self._imports():
            for banned in banned_prefixes:
                assert not module.startswith(banned), (
                    f"桥接 import 了执行件 {module}——那是新建私有执行路径"
                    f"（FEAT-017:42、:115）"
                )

    def test_it_does_not_write_task_state(self) -> None:
        """不调任何状态写入方法——Task 状态机归 a2a-sdk（`FEAT-017:115`）。

        **判方法名，不判 import**：状态写入可以经一个已 import 的对象发生，
        import 面上看不出来。

        锚三条：`FEAT-017:155`（查询事件不得创建新 Task）、`FEAT-017:156`
        （取消事件必须进入 Task 所有者的取消语义、不得只在总线侧标记）、
        `FEAT-017:157`（订阅事件只准备已有 Task 的订阅，找不到时不得隐式重建）
        ——三条的共同落地形态就是「桥接不写状态、不建 Task」。
        """
        banned_calls = {"save", "update_status", "set_status", "advance", "CopyFrom"}
        tree = ast.parse(self._source())
        for node in ast.walk(tree):
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute):
                assert node.func.attr not in banned_calls, (
                    f"桥接调用了状态写入方法 `{node.func.attr}`——"
                    f"Task 状态机归 a2a-sdk，桥接只读不写（FEAT-017:115）"
                )

    def test_it_only_calls_the_standard_handler_methods(self) -> None:
        """桥接对 `RequestHandler` 的调用**只在四个标准方法之内**。

        多出任何一个，就说明它在用一套标准入口之外的接口。

        锚两条：`FEAT-017:153`（查询、取消与订阅必须基于 runtime 拥有的任务标识
        或 A2A 标准 Task 引用）、`FEAT-017:154`（网关调用标识、调用方本地 Task
        标识、工具调用标识或远端调用标识不得替代被调用方的任务标识）——
        标准方法面收的就是标准标识，用别的标识调不进去。
        """
        allowed = {
            "on_message_send", "on_message_send_stream",
            "on_get_task", "on_cancel_task",
        }
        tree = ast.parse(self._source())
        called_on_handler = set()
        for node in ast.walk(tree):
            if not (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)):
                continue
            if node.func.attr.startswith("on_"):
                called_on_handler.add(node.func.attr)
        assert called_on_handler <= allowed, (
            f"桥接调了标准方法面之外的东西：{sorted(called_on_handler - allowed)}"
        )
        assert called_on_handler, "桥接一个标准方法都没调——它没在复用标准入口"


class TestTenantScoping:
    """TC-017-038 租户注入标准请求参数（`FEAT-017:56`）。

    ## 上游的做法：`withTenant` 与 `validateTenant`

    当前 `origin/common` 上，`BusA2AJsonRpcSupport` 的三个 `withTenant` 重载在载荷没带租户时
    写进信封的租户，`validateTenant` 对载荷自带而与信封不符的租户抛
    `InvalidParamsError("Invalid params: tenant does not match runtime")`。
    （此前这里引的 `RequestHandlerBusA2aBridge` 的 `scoped`／`requireTenant` 在当前版本里已不存在。）

    **协议本身就有这个字段**：实测 `GetTaskRequest` 与 `CancelTaskRequest` 的字段面
    都是 `['tenant', 'id', ...]`。我方桥接此前不填它——于是标准入口拿不到租户，
    独立复核的探针实测：租户 t-B 拿 t-A 的 taskId 取回了快照。

    **不需要动 Task 领域模型**：隔离由标准入口按 `tenant` 字段做，桥接只负责
    把信封的租户传下去。这也正是 `FEAT-017:42`「进入与标准入口等价的控制面」
    的含义——等价意味着连隔离维度也走同一条路。
    """

    def test_a_query_carries_the_envelope_tenant(self) -> None:
        handler = _Handler()
        _run(
            _bridge(handler),
            _envelope(
                eventType="CLIENT_INVOCATION_QUERY_REQUESTED",
                tenantId="t-alpha",
                inlinePayload='{"jsonrpc":"2.0","id":"r-1","method":"GetTask","params":{"id":"task-9"}}',
            ),
            task_id="task-9",
        )
        _, params = handler.calls[0]
        assert getattr(params, "tenant", "") == "t-alpha", (
            f"查询请求没带租户：{params}——标准入口无从做隔离"
        )

    def test_a_create_carries_the_envelope_tenant(self) -> None:
        handler = _Handler()
        _run(_bridge(handler), _envelope(tenantId="t-alpha"), task_id="task-1")
        _, params = handler.calls[0]
        assert getattr(params, "tenant", "") == "t-alpha"

    def test_a_payload_tenant_that_disagrees_is_refused(self) -> None:
        """载荷自带的租户与信封不符时**拒绝**（上游 `BusA2AJsonRpcSupport.validateTenant` 同法）。

        **不是「以信封为准悄悄覆盖」**：两者不符说明调用方要么搞错了目标，
        要么在试探——悄悄覆盖会让第二种情形看起来成功了。
        """
        from agent_runtime.adapters.inbound.bus.a2a_bridge import TenantMismatch

        with pytest.raises(TenantMismatch):
            _run(
                _bridge(),
                _envelope(
                    eventType="CLIENT_INVOCATION_QUERY_REQUESTED",
                    tenantId="t-alpha",
                    inlinePayload='{"jsonrpc":"2.0","id":"r-1",'
                                  '"method":"GetTask","params":{"id":"task-9","tenant":"t-beta"}}',
                ),
                task_id="task-9",
            )

    def test_a_matching_payload_tenant_passes(self) -> None:
        """载荷带的租户与信封一致时放行——那是合法的冗余表达。"""
        handler = _Handler()
        _run(
            _bridge(handler),
            _envelope(
                eventType="CLIENT_INVOCATION_QUERY_REQUESTED",
                tenantId="t-alpha",
                inlinePayload='{"jsonrpc":"2.0","id":"r-1",'
                              '"method":"GetTask","params":{"id":"task-9","tenant":"t-alpha"}}',
            ),
            task_id="task-9",
        )
        assert handler.calls, "一致的租户被误判为不符"


class _NoIdEvent:
    """一个不带 `.id` 的流事件——真实流的首帧常是状态更新或产物帧。

    **回落分支此前从未被走到**：既有替身的流事件全都带 `.id`，
    于是「取不到标识就回落到预留值」那一支在判据里零覆盖，
    而生产上正是它在生效。
    """

    def __init__(self, text: str = "首帧") -> None:
        self.text = text


class _StreamOnlyHandler(_Handler):
    """流式路径产出不带标识的事件。"""

    pulled = 0

    async def on_message_send_stream(self, params, context=None):
        self.calls.append(("on_message_send_stream", params))
        self.contexts.append(context)
        self.pulled += 1
        yield _NoIdEvent("首帧")
        self.pulled += 1
        yield _NoIdEvent("次帧")


def test_a_streaming_call_does_not_drain_the_whole_stream() -> None:
    """流式创建类调用**只取首帧**，不把整条流排空（`FEAT-017:45`／`:49`）。

    排空整条流意味着桥接要等到流结束才返回——而流的存在意义正是
    「结果分多次到达」，等它结束就等于把流式退化成阻塞调用，
    确认与投影也随之被拖到那时。

    上游同法：`RequestHandlerBusA2aBridge.java:154`
    `return BusDispatchResult.streaming(firstEvent(publisher))` —— 取首帧。

    **判法按消费了几帧**：替身产出两帧，桥接只应拉走第一帧。
    独立复核 2026-08-18 的真实装配探针抓出排空形态（017b R3-3）。
    """
    handler = _StreamOnlyHandler()
    bridge = _bridge(handler)
    envelope = _envelope(
        inlinePayload='{"jsonrpc":"2.0","id":"r-1",'
                      '"method":"SendStreamingMessage","params":{"message":{"parts":[{"text":"跑"}]}}}'
    )

    outcome = _run(bridge, envelope, task_id="bus-reserved-1")

    assert outcome is not None, "流式调用没有产出结果"
    consumed = [c for c in handler.calls if c[0] == "on_message_send_stream"]
    assert consumed, "流式路径没被调用——载荷的 method 判别失效"
    assert handler.pulled <= 1, (
        f"桥接把整条流排空了（拉了 {handler.pulled} 帧）——"
        "流式退化成阻塞调用，确认与投影被拖到流结束之后"
    )


def test_a_query_carries_the_task_snapshot_in_its_response() -> None:
    """查询类事件的响应投影**带回 Task 快照**（`FEAT-017:72`）。

    权威逐字要求查询响应「必须返回 A2A 兼容 Task 快照或错误投影」。
    而此前查询分支调了 `on_get_task`、拿到了快照，**却把它丢掉**：
    `BridgeOutcome` 不带 payload，于是响应投影是空的——
    订阅方收到一条「查到了」而里面什么都没有，只能再发一次 A2A 查询。
    那让整条总线查询链路失去意义。

    实测投影曾是 `[('INVOCATION_RESPONSE', 'e1aea677-…', '', None, '')]`——
    载荷 `None`（独立复核 2026-08-18 的真实装配探针，017b R3-4）。

    上游同法：`RequestHandlerBusA2aBridge.java:84`
    `BusDispatchResult.task(requestHandler.onGetTask(params, context))`，
    `RuntimeBusEventConsumer.java:272` 据它 `projectResponse`。
    """
    handler = _Handler()
    bridge = _bridge(handler)
    envelope = _envelope(
        eventType="CLIENT_INVOCATION_QUERY_REQUESTED",
        inlinePayload='{"jsonrpc":"2.0","id":"r-1","method":"GetTask","params":{"id":"t-1"}}',
    )

    outcome = _run(bridge, envelope, task_id="t-1")

    assert outcome is not None, "查询没有产出结果"
    assert outcome.payload, (
        "查询响应不带 Task 快照——订阅方收到一条空的「查到了」，"
        "只能再发一次 A2A 查询，整条总线查询链路失去意义"
    )


class TestStreamingCreationIssuesStreamRef:
    """创建类的流式请求也要签发流引用（`FEAT-017:49`）。"""

    def test_a_streaming_send_carries_a_stream_ref(self) -> None:
        """`SendStreamingMessage` 建 Task 之后，`stream_ref` 必须在结果里。

        ## 为什么这条判据存在

        权威 `FEAT-017:49` 逐字：「runtime Task 的 A2A SSE **可被订阅时**必须发布
        `INVOCATION_STREAM_READY` 或 `A2A_STREAM_READY`，并携带 `taskId` 和 `streamRef`」。

        上游同法（`agent-runtime-ext-java/.../model/BusDispatchResult.java` 的
        `streaming(StreamingEventKind)`）：创建类流式请求返回
        `new BusDispatchResult(task.id(), null, task, true)`——**`streamReady` 置真**。

        我方此前只有订阅类分支签发流引用，创建类分支的 `return` 不带它。
        用例层为此加了 `if bridge_outcome.stream_ref:` 的发布分支，
        **而那个条件在创建类路径上恒为假**——分支是死代码，投影零发布。
        当时那条判据用替身桥接设了 `stream_ref`，所以是绿的。
        独立复核 2026-08-18 抓出（第五轮·遵从上位 违反二 / 生态融入 1.2）。
        """
        envelope = _envelope(
            event_type="CLIENT_INVOCATION_REQUESTED",
            inlinePayload='{"jsonrpc":"2.0","id":"r-1",'
                          '"method":"SendStreamingMessage","params":{"message":{"parts":[{"text":"跑"}]}}}',
        )
        outcome = _run(_bridge(), envelope, task_id="t-stream")
        assert outcome.stream_ref, (
            "创建类流式请求没有签发流引用——用例层的 STREAM_READY 分支恒为假，"
            "订阅方拿不到「现在可以去订阅了」这个信号（FEAT-017:49）"
        )
