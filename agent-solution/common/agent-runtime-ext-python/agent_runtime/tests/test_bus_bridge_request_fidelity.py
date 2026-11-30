# coding: utf-8
# 受保护访问只有一处：端侧工具面那条判据把框架 `ReActAgent` 的模型客户端 `_llm`
# 换成脚本模型——框架没有公开的换模型入口，而不换就要发真实网络请求。
# fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,redefined-outer-name


"""总线控制面桥的两处保真（FEAT-017，清单 B34、B35）：经**真协议库、真用例、真发布端**端到端。

## 判什么

一、**投影载荷里的任务状态写协议枚举名**（B34）。桥把标准入口返回的 Task 装进
`*_RESPONSE` 投影的载荷，状态此前写成数值文本（失败是 `"4"`）：协议库的状态在 Python
侧是整数，没有 `name` 属性，而桥的取名函数按「有 `name` 就取」写的。

二、**创建类事件的请求级参数整段交给标准入口**（B35）。桥此前只搬 `params.message`，
`params.metadata` 与 `params.configuration` 整段丢掉——端侧工具面（`metadata.clientTools`）、
立即返回、回调配置经总线一律送不进执行器，而同一报文经 HTTP 是完好的。

## 期望值从哪来（不取自被测代码）

- 状态名：上游 `TaskStoreProjectionPostProcessor.project`（agent-solution `common`，
  `agent-service-bus-consumer`）取 `task.status().state().name()`，分派里逐字列出
  `TASK_STATE_COMPLETED`／`TASK_STATE_FAILED`／`TASK_STATE_INPUT_REQUIRED`，以及协议库认不出的值
  `UNRECOGNIZED`。本文件写字面量，**不调协议库的取名函数算期望值**——那与被测代码同源，
  二者一起错时照样绿。
- 请求级参数：上游 `BusA2AJsonRpcSupport.parseParams` 把整段 `params` 反序列化成
  `MessageSendParams(message, configuration, metadata, tenant)`，`RequestHandlerBusA2aBridge.send`
  把这个对象原样交给 `onMessageSend`／`onMessageSendStream`；`validateKnownFields` 只放行
  `message`／`configuration`／`metadata`／`tenant` 四个顶层键；`normalizeInlinePushNotificationConfig`
  把顶层 `pushNotificationConfig` 收进 `configuration.taskPushNotificationConfig`（`callbackUrl`
  改名 `url`）并置 `returnImmediately`。工具名、回调地址、令牌都是本文件自己写进报文的值。
- 失败的投影类别：我方详设 Feat-Func-017b 第 8 节错误表「载荷不是合法 A2A 请求：确定失败，
  `*_FAILED`」。
- 请求级参数不合法时的错误码与载荷：见 `test_an_invalid_request_level_parameter_projects_the_upstream_a2a_error`
  的文档串，期望值取自上游 Java 与权威错误表，不取自被测代码。

## 怎么判

**判到总线的对外产出**：发布端收到的投影（`InProcessBusPublisher.sent`），以及回调地址
收到的 HTTP 请求——不判桥的中间返回值。装配照部署级端到端的总线服务端 `e2e_bus_server.py`：
先建投影器，经 `task_observer` 包进任务存储，再把 `app.state.execution_handler` 交给
`build_bus_consumer`。

**此前为什么没发现**：既有桥判据用记账替身 handler，没有一条读过载荷里的状态值；
端侧工具面的判据经 HTTP 走，没有一条经总线送过请求级 metadata。

**不在本文件的一条**：端侧工具面不合法时经总线的结果（清单 B32 的失败形态）依赖 B32 的修复，
本分支的基线不含它；B32 与本修复都合入后另补。
"""
from __future__ import annotations

import json
import time
import uuid
from typing import Any, Optional

import httpx
import pytest

from agent_runtime.domain.bus.event_types import ProjectionKind

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend():
    return "asyncio"


_SERVICE = "billing-runtime"
_TENANT = "t-1"


# ── 装配：照参考宿主，全部真件 ─────────────────────────────────────────────────


class _Bus:
    """一套独立的 runtime + 总线消费装配。"""

    def __init__(
        self, handler: Any, *, admission_store: Any = None, projection_store: Any = None, publisher: Any = None,
        settings_kw: Optional[dict[str, Any]] = None, **app_kw: Any,
    ) -> None:
        from a2a.server.tasks import InMemoryTaskStore

        from agent_runtime.adapters.outbound.bus.in_process import (
            InProcessBusDelivery,
            InProcessBusPublisher,
        )
        from agent_runtime.adapters.outbound.bus.memory_store import (
            InMemoryAdmissionStore,
            InMemoryProjectionStore,
        )
        from agent_runtime.adapters.outbound.bus.task_projector import TaskStateProjector
        from agent_runtime.bootstrap.a2a_app import create_a2a_app
        from agent_runtime.bootstrap.bus_wiring import BusSettings, build_bus_consumer

        self.publisher = publisher if publisher is not None else InProcessBusPublisher()
        # 准入存储可换成 Redis 版（判据涉及准入记录时两版都跑）；缺省进程内版
        admission = admission_store if admission_store is not None else InMemoryAdmissionStore(capacity=64)
        self.admission = admission
        projections = projection_store if projection_store is not None else InMemoryProjectionStore(capacity=64)
        projector = TaskStateProjector(
            admission=admission, publisher=self.publisher, projections=projections
        )
        self.app = create_a2a_app(
            handler,
            name=_SERVICE,
            task_store=app_kw.pop("task_store", None) or InMemoryTaskStore(),
            task_observer=projector.observe,
            task_tenant_of=projector.tenant_of_task,
            **app_kw,
        )
        settings = BusSettings(enabled=True, service_id=_SERVICE, tenant_id=_TENANT, **(settings_kw or {}))
        runtime = build_bus_consumer(
            settings,
            request_handler=self.app.state.execution_handler,
            delivery=InProcessBusDelivery(),
            publisher=self.publisher,
            admission=admission,
            projections=projections,
            projector=projector,
        )
        if runtime is None:
            raise RuntimeError("开关已开却没装配出总线消费")
        projector.attach_task_store(self.app.state.task_store)
        self.runtime = runtime
        self.use_case = runtime.use_case
        self.correlation = f"corr-{uuid.uuid4().hex[:8]}"

    async def consume(
        self,
        params: Any,
        *,
        event_type: str = "CLIENT_INVOCATION_REQUESTED",
        method: Optional[str] = "SendMessage",
        request_id: Any = "r-1",
    ) -> Any:
        """整段 JSON-RPC 请求（`jsonrpc`、`id`、`method`、`params` 都带，上游外层检查要求四项齐全）。

        `method` 或 `request_id` 给 `None` 即不带那一项。
        """
        payload: dict[str, Any] = {"jsonrpc": "2.0", "params": params}
        if method:
            payload["method"] = method
        if request_id is not None:
            payload["id"] = request_id
        return await self.consume_payload(payload, event_type=event_type)

    async def consume_payload(
        self,
        payload: dict[str, Any],
        *,
        event_type: str = "CLIENT_INVOCATION_REQUESTED",
        idempotency_key: Optional[str] = None,
    ) -> Any:
        """整段载荷原样放进事件（判外层字段各自缺省、顶层 `taskId` 等形态时用）。"""
        raw = {
            "schemaVersion": "1.0",
            "eventType": event_type,
            "messageId": uuid.uuid4().hex,
            "tenantId": _TENANT,
            "sourceServiceId": "gateway",
            "targetServiceId": _SERVICE,
            "correlationId": self.correlation,
            "traceId": "trace-1",
            "idempotencyKey": idempotency_key or uuid.uuid4().hex,
            # 用例按真时钟校验截止时刻。
            "deadline": time.time() + 60,
            "inlinePayload": json.dumps(payload, ensure_ascii=False),
        }
        return await self.use_case.consume_once(raw)

    def sent(self, kind: ProjectionKind) -> list[Any]:
        return [p for p in self.publisher.sent if p.kind is kind]

    def created_task_id(self) -> str:
        accepted = self.sent(ProjectionKind.ACCEPTED)
        assert accepted, f"没有接受投影：{self.publisher.sent}"
        return accepted[-1].task_id

    async def get_task(self, task_id: str) -> dict[str, Any]:
        """经标准 HTTP 入口查回 Task（调用方之后能拿到的那一份；`GetTask` 的 result 即 Task 本身）。"""
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=self.app), base_url="https://r"
        ) as client:
            response = await client.post(
                "/a2a/",
                json={"jsonrpc": "2.0", "id": "q", "method": "GetTask", "params": {"id": task_id}},
                headers={"Content-Type": "application/json", "A2A-Version": "1.0"},
            )
        return (response.json().get("result") or {})

    async def cancel_via_http(self, task_id: str) -> dict[str, Any]:
        """经标准 HTTP 入口取消 Task（总线不收取消事件，上游 `BusEnvelopeValidator.EVENTS` 只有六类）。"""
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=self.app), base_url="https://r"
        ) as client:
            response = await client.post(
                "/a2a/",
                json={"jsonrpc": "2.0", "id": "c", "method": "CancelTask", "params": {"id": task_id}},
                headers={"Content-Type": "application/json", "A2A-Version": "1.0"},
            )
        return dict(response.json())

    async def direct_error(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        """同一请求经标准 HTTP 入口（直连路径）得到的 JSON-RPC 错误对象。"""
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=self.app), base_url="https://r"
        ) as client:
            response = await client.post(
                "/a2a/",
                json={"jsonrpc": "2.0", "id": "d", "method": method, "params": params},
                headers={"Content-Type": "application/json", "A2A-Version": "1.0"},
            )
        return dict(response.json().get("error") or {})


# ── B34：投影载荷里的状态写协议枚举名 ─────────────────────────────────────────


async def test_a_state_value_the_protocol_has_no_name_for_is_projected_as_unrecognized():
    """协议库认不出的状态值写 `UNRECOGNIZED`，不抛、不写数值文本。

    期望值取上游：Java 协议库对版本之外的状态值给出常量 `UNRECOGNIZED`，
    `TaskStoreProjectionPostProcessor.project` 的分派逐字列出这个名字。

    **只有业务处理器是替身**：协议库比本版新时才会出现这种值，真处理器造不出来。
    事件照样经真用例（`build_bus_consumer` 装出的 `consume_once`）与真桥进来，
    判的是发布端收到的响应投影。
    """
    from a2a.types import a2a_pb2

    from agent_runtime.adapters.outbound.bus.in_process import (
        InProcessBusDelivery,
        InProcessBusPublisher,
    )
    from agent_runtime.bootstrap.bus_wiring import BusSettings, build_bus_consumer

    class _Unknown:
        async def on_get_task(self, params, context=None):
            task = a2a_pb2.Task(id=params.id)
            task.status.state = 99  # type: ignore[assignment]  # 协议库版本之外的状态值
            return task

    publisher = InProcessBusPublisher()
    runtime = build_bus_consumer(
        BusSettings(enabled=True, service_id=_SERVICE, tenant_id=_TENANT),
        request_handler=_Unknown(),
        delivery=InProcessBusDelivery(),
        publisher=publisher,
    )
    assert runtime is not None
    await runtime.use_case.consume_once(
        {
            "schemaVersion": "1.0", "eventType": "CLIENT_INVOCATION_QUERY_REQUESTED",
            "messageId": "m-1", "tenantId": _TENANT, "sourceServiceId": "gateway",
            "targetServiceId": _SERVICE, "correlationId": "corr-1", "traceId": "trace-1",
            "idempotencyKey": "idem-1", "deadline": time.time() + 60,
            "inlinePayload": json.dumps(
                {"jsonrpc": "2.0", "id": "q-9", "method": "GetTask", "params": {"id": "task-9"}}
            ),
        }
    )

    responses = [p for p in publisher.sent if p.kind is ProjectionKind.RESPONSE]
    assert [r.inline_payload["a2aResponse"]["result"] for r in responses] == [
        {"id": "task-9", "status": {"state": "UNRECOGNIZED"}}
    ], publisher.sent


# ── 镜像评审 0b5f2de5e：控制类同处置、不合法不留预留、外层先判、租户与角色 ─────────
#
# 以下判据的期望值一律取自上游 Java（agent-solution `common`，`agent-service-bus-consumer` 模块的
# `BusA2AJsonRpcSupport`、`RequestHandlerBusA2aBridge`、`RuntimeBusEventConsumer`）与权威
# Feat-Func-017 第 7.2 节，不取自被测代码。错误码数值取 JSON-RPC 2.0 规范：-32600「Invalid Request」、
# -32602「Invalid params」。


def _error_body(request_id: Any, code: int, message: str) -> dict[str, Any]:
    """上游 `A2aJsonRpcResponseSerializer.errorResponse` 的形态：取不到标识时显式写 `"id": null`。"""
    return {"a2aResponse": {"jsonrpc": "2.0", "id": request_id, "error": {"code": code, "message": message}}}


#: 表示「这个外层字段不出现在报文里」。
_ABSENT = object()


# ── 镜像评审 8e0a30d88：方法名、必填参数、空白租户、控制类参数白名单 ──────────────
#
# 期望值来源（均不取自被测代码）：
#
# - 上游源码：agent-solution `origin/common@9d7bdaea012a`，`agent-service-bus-consumer` 模块的
#   `BusA2AJsonRpcSupport`（`parseRequest`、`validateEnvelope`、`SUPPORTED_METHODS`、`validateKnownFields`、
#   `validateRequiredParams`、`withTenant`、`validateTenant`）、`RequestHandlerBusA2aBridge`（`handle`、
#   `requestedTaskId`、`requireMethod`、`params`）、`RuntimeBusEventConsumer.failedA2ARequest`。
# - 上游实测：用 JDK 17 把上游 `BusA2AJsonRpcSupport` 源码与 Java 协议库 1.0.0.Final 一起编译，逐条喂本节
#   报文读 `parseRequest` 的结果（2026-09-25）。实测与源码意图不一致的两处在各判据文档串里写明。


def _query(params: Any, *, method: Any = "GetTask", request_id: Any = "q-1", **outer: Any) -> dict[str, Any]:
    payload: dict[str, Any] = {"jsonrpc": "2.0", "id": request_id, "method": method, "params": params}
    payload.update(outer)
    return {key: value for key, value in payload.items() if value is not _ABSENT}


# ── 覆盖检视 9df415e46：Task 不存在投 TASK_NOT_FOUND、预留后确定失败不判复用 ─────────────
#
# 期望值来源（均不取自被测代码）：
#
# - 选码：上游 `RuntimeBusEventConsumer.failedA2ARequest`（agent-solution `origin/common@9d7bdaea012a`）——
#   `TaskNotFoundError` 且取得到请求标识：`failedWithResponse(envelope, null, "TASK_NOT_FOUND", errorResponseJson(...))`；
#   取不到：`failed(envelope, null, "TASK_NOT_FOUND", false)`，不带错误响应。权威 Feat-Func-017 第 7.2.1 节列出
#   `TASK_NOT_FOUND`；同文「taskId 不存在或 tenant 不匹配时确定失败」。
# - 错误码 -32001：用 JDK 17 加 Java 协议库 1.0.0.Final 实测 `new TaskNotFoundError().getCode()`。
# - 错误原因文本：上游 `errorResponseJson(protocolError.getCode(), protocolError.getMessage(), id)` 取标准入口抛出的
#   原文，`failedWithResponse` 的文档串写明目的是「与直连（HTTP）路径语义相同」。故期望值取同一应用经标准 HTTP
#   入口发同一请求得到的错误对象，不取桥的实现。
# - 重投：上游 `consumeCreation` 对已有而未受理（`state != ADMITTED`）的记录从不投 `REUSED`——续接目标就是记录里
#   那个标识时重新派发，否则 `RETRY("RESERVED_TASK_REQUIRES_ID_AWARE_BRIDGE")`（权威第 7.2.2 节）。


def test_protocol_errors_from_the_standard_entry_are_projected_like_upstream():
    """标准入口抛出的协议错误照上游 `failedA2ARequest` 选码：操作不支持投 `UNSUPPORTED_OPERATION`，其余协议错误
    取得到请求标识投 `A2A_ERROR_<码>`、取不到投 `PAYLOAD_INVALID`，都带错误响应；码取协议库 JSON-RPC 错误码表。

    **怎样才会失败**：`_handler_failure` 的这两支此前没有判据，改掉选码或丢掉错误响应都看不出。
    """
    from a2a.utils.errors import TaskNotCancelableError, UnsupportedOperationError

    from agent_runtime.adapters.inbound.bus.a2a_bridge import _handler_failure

    unsupported = _handler_failure(_query({"id": "t"}), UnsupportedOperationError(message="no"))
    assert (unsupported.error_code, unsupported.failure_payload) == (
        "UNSUPPORTED_OPERATION", _error_body("q-1", -32004, "no"),
    )
    other = _handler_failure(_query({"id": "t"}), TaskNotCancelableError(message="done"))
    assert (other.error_code, other.failure_payload) == ("A2A_ERROR_-32002", _error_body("q-1", -32002, "done"))
    anonymous = _handler_failure(_query({"id": "t"}, request_id=_ABSENT), TaskNotCancelableError(message="done"))
    assert (anonymous.error_code, anonymous.failure_payload) == (
        "PAYLOAD_INVALID", _error_body(None, -32002, "done"),
    )


# ── 待修清单 N74：控制类任务标识照上游取、照上游转文本 ─────────────
#
# 期望值来源（均不取自被测代码）：JDK 17 加上游 `BusA2AJsonRpcSupport` 源码与 Java 协议库 1.0.0.Final 实测
# （2026-09-25）——`params.id` 经 Jackson 读写再由 Gson 解成字符串的结果，以及顶层 `taskId` 为数组或对象时
# 照常受理。项目支持 Java 17，`1e23` 也必须与该版本保持一致。


def test_unsupported_operation_without_a_request_id_carries_no_response_body():
    """标准入口抛「操作不支持」且取不到请求标识 → `UNSUPPORTED_OPERATION`、不带错误响应。

    上游 `failedA2ARequest`：`UnsupportedOperationError` 且 `requestId` 为空走 `failed(envelope, null,
    "UNSUPPORTED_OPERATION", false)`，不带 `a2aResponse`。本侧标准入口在总线路径上没有抛这个错误的输入
    （协议库 V2 处理器不抛；影子任务过滤只挂在对外入口上），故判到翻译函数。
    """
    from a2a.utils.errors import UnsupportedOperationError

    from agent_runtime.adapters.inbound.bus.a2a_bridge import _handler_failure

    failure = _handler_failure(_query({"id": "t"}, request_id=_ABSENT), UnsupportedOperationError(message="no"))
    assert (failure.error_code, failure.failure_payload) == ("UNSUPPORTED_OPERATION", None)


# ── 待修清单追加项（2026-09-25）：超范围整数与超深嵌套不得越过「载荷不合法」出口 ─────────────
#
# 期望值来源（均不取自被测代码）：权威 Feat-Func-017 第 7.2.1 节（A2A payload 无法解析为确定失败，协议错误以
# `A2A_ERROR_<码>` 透出）；上游 `BusA2AJsonRpcSupport.parseParams` 反序列化失败给 `Invalid params`、`parseRoot`
# 解析失败给 -32700 `Parse error`；嵌套深度的边界以 JDK 17 加上游源码与 Jackson 2.21 实测：深度 1000 照常解析
# （顶层数组即 -32600 `Invalid Request`），1001 起 -32700。**超范围整数一项与上游不同**：上游在这一步照收
# （Gson 读成双精度，实测元数据、消息元数据、数据片段三处都照常解析），本侧协议库表示不了这个值，归入同一
# 反序列化失败出口——此前它逸出用例层、消息不确认、被反复重投。


_CREATE, _QUERY = "CLIENT_INVOCATION_REQUESTED", "CLIENT_INVOCATION_QUERY_REQUESTED"


# ── 待修清单 N81 至 N86：信封可信才回应、查询失败带错误响应、投影族、控制类补投、认不出的状态、先发后标 ─────
#
# 期望值来源（均不取自被测代码）：上游 agent-solution `origin/common@9d7bdaea012a` 的 `agent-service-bus-consumer`
# 模块，各判据文档串写明类名与方法名；权威 Feat-Func-017（Technical-AF/docs `origin/main@7901b539`）第 7.2.1 节。


def test_named_non_final_states_are_not_projection_points():
    """协议里有名字的非投影态（未指定、已提交、执行中）照旧不是投影时机——挡住「认不得」放宽成「非终态也算」。"""
    from a2a.types.a2a_pb2 import TASK_STATE_SUBMITTED, TASK_STATE_UNSPECIFIED, TASK_STATE_WORKING

    from agent_runtime.adapters.task_state_mapping import kind_of_state

    assert [kind_of_state(s) for s in (TASK_STATE_UNSPECIFIED, TASK_STATE_SUBMITTED, TASK_STATE_WORKING, True)] == [
        None, None, None, None,
    ]
    assert kind_of_state(99) is ProjectionKind.TERMINAL


# ── 待修清单 N109：投影数据与线上载荷照上游 ─────────────
#
# 期望形态取 JDK 17 加上游 `A2aJsonRpcResponseSerializer`、`AgentBusProjectionJsonCodec` 源码与 Java 协议库 1.0.0.Final
# 实测的编码结果（2026-09-25），例如接受投影 `{"schemaVersion":"1.0","projectionKind":"ACCEPTED","revision":0,
# "taskId":…,"idempotencyResult":"CREATED"}`、终态 `{…,"status":"completed","a2aResponse":{"jsonrpc":"2.0","id":…,
# "result":{"task":{"id":…,"contextId":…,"status":{"state":"TASK_STATE_COMPLETED","timestamp":…}}}}}`。


def _wire(projection: Any) -> dict[str, Any]:
    from agent_runtime.adapters.bus_wire import encode_projection

    return json.loads(encode_projection(projection))


@pytest.mark.parametrize("task_id", ["\u00a0", "\u2007", "\u202f", "\u0085"])
@pytest.mark.parametrize("kind", [
    ProjectionKind.ACCEPTED, ProjectionKind.INPUT_REQUIRED, ProjectionKind.STREAM_READY,
    ProjectionKind.TERMINAL, ProjectionKind.RESPONSE,
])
def test_projection_wire_keeps_java_nonblank_task_ids(task_id: str, kind: ProjectionKind) -> None:
    """Java AgentBusProjectionJsonCodec.putText 以 isBlank 判定；四种字符均是合法的非空白任务标识。"""
    from agent_runtime.domain.bus.event_types import EventFamily
    from agent_runtime.domain.bus.projection import BusProjection

    state = "TASK_STATE_INPUT_REQUIRED" if kind is ProjectionKind.INPUT_REQUIRED else "TASK_STATE_COMPLETED"
    response = {"jsonrpc": "2.0", "id": "r-1", "result": {"task": {"id": task_id, "status": {"state": state}}}}
    projection = BusProjection(
        kind=kind, family=EventFamily.INVOCATION, tenant_id="t", event_id="e", causation_message_id="m",
        correlation_id="c", trace_id="trace", occurred_at=1, task_id=task_id, stream_ref="stream",
        inline_payload={"idempotencyResult": "CREATED", "taskState": state, "a2aResponse": response},
    )

    encoded = _wire(projection)

    assert encoded["taskId"] == task_id
    assert encoded["a2aResponse"] == response


@pytest.mark.parametrize("wrapped", [True, False], ids=["task-wrapper", "direct-task"])
@pytest.mark.parametrize(
    ("task_id", "message"),
    [(" \t", "RESPONSE carrying a Task requires taskId"),
     ("different", "a2aResponse Task id does not match projection taskId")],
    ids=["missing-projection-id", "mismatched-projection-id"],
)
def test_projection_wire_rejects_missing_or_mismatched_response_task_id(
    *, task_id: str, message: str, wrapped: bool
) -> None:
    """Java validateJsonRpc：结果有非空白Task标识时，RESPONSE必须给相同的外层标识。"""
    from agent_runtime.domain.bus.event_types import EventFamily
    from agent_runtime.domain.bus.projection import BusProjection

    task = {"id": "\u00a0", "status": {"state": "TASK_STATE_COMPLETED"}}
    result = {"task": task} if wrapped else task
    projection = BusProjection(
        kind=ProjectionKind.RESPONSE, family=EventFamily.INVOCATION, tenant_id="t", event_id="e",
        causation_message_id="m", correlation_id="c", trace_id="trace", occurred_at=1, task_id=task_id,
        inline_payload={"a2aResponse": {"jsonrpc": "2.0", "id": "r-1", "result": result}},
    )

    with pytest.raises(ValueError, match=message):
        _wire(projection)
