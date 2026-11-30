# coding: utf-8

"""控制面桥：把总线事件翻译成标准 A2A 请求，交给标准入口。

## 本件是整个特性最承重的一件

权威 `Technical-AF/docs/develop/02-features/`CL-5fe539dfef59``
是 MUST：「事件消费后必须进入与 `FEAT-001` 标准 A2A 服务入口**等价**的 Task 控制面，
**不得新增 bus 专用执行协议**」。同文 `CL-716e1eee5a77` 进一步禁止「绕过 TaskStore、MainEventBus、
Task 状态机或 handler 执行边界直接驱动业务 Agent」；`:194` 重申同一件事。

**这三条在代码里是同一个约束**：本件只调 a2a-sdk `RequestHandler` 的四个标准方法，
不自己碰 Task、不自己调处理器、不自己写状态。判据
`agent_runtime/tests/test_bus_a2a_bridge.py` 的 `TestNoPrivateExecutionPath`
用 AST 把这三条钉死——行为判据用替身 handler 时，「桥接自己另外还做了什么」看不见。

## 阻塞还是流式，由载荷决定

上游同级详设 §3.2 逐字：「创建事件中的 payload 决定阻塞或流式 send 语义；
**事件名称不额外复制 A2A method**」。同一个 `CLIENT_INVOCATION_REQUESTED`，
载荷写 `SendMessage` 走阻塞、写 `SendStreamingMessage` 走流式。

## 它注入的是标准入口那个 handler 实例，不是同一个类

两条入口各建一个实例会让在途流登记表分裂——取消与订阅在两张表上各看各的，
而那种错不会有任何东西报错。装配处（`agent_runtime/bootstrap/bus_wiring.py`）
从标准入口的装配结果里取，不另建。
"""
from __future__ import annotations

import json
import logging
import math
import re
import unicodedata
import uuid
from typing import Any, Mapping, Optional

from agent_runtime.adapters.bus_wire import query_result, send_message_response
from agent_runtime.adapters.inbound.bus.stream_reference import StreamReferenceService
from agent_runtime.adapters.task_state_mapping import kind_of_state
from agent_runtime.domain.bus.envelope import BusEventEnvelope, is_java_blank, request_id_of
from agent_runtime.domain.bus.event_types import InboundEventType, ProjectionKind
from agent_runtime.ports.bus import BridgeOutcome, BridgeRequestInvalid

_logger = logging.getLogger(__name__)


#: JSON-RPC 2.0 的「参数无效」错误码（规范错误码表；协议库 `a2a.utils.errors` 把
#: `InvalidParamsError` 映射到同一个值）。
JSONRPC_INVALID_PARAMS = -32602

#: JSON-RPC 2.0 的「请求无效」错误码与原因文本（规范错误码表；上游
#: `BusA2AJsonRpcSupport.validateEnvelope` 抛 `InvalidRequestError("Invalid Request")`）。
JSONRPC_INVALID_REQUEST = -32600
_INVALID_REQUEST_TEXT = "Invalid Request"

#: JSON-RPC 2.0 的「解析错误」错误码与原因文本（上游 `BusA2AJsonRpcSupport.parseRoot` 抛
#: `JSONParseError("Parse error")`）。
JSONRPC_PARSE_ERROR = -32700
_PARSE_ERROR_TEXT = "Parse error"

#: JSON-RPC 2.0 的「方法不存在」错误码（上游 `parseRequest` 抛 `MethodNotFoundError`）。
JSONRPC_METHOD_NOT_FOUND = -32601

#: 上游 `BusA2AJsonRpcSupport.JSON_RPC_VERSION`。
_JSONRPC_VERSION = "2.0"

#: 失败投影载荷里放 JSON-RPC 错误响应的键（上游 `RuntimeBusEventConsumer.failedWithResponse`）。
A2A_RESPONSE_FIELD = "a2aResponse"


class MalformedMessage(BridgeRequestInvalid):
    """载荷里的 `message`（或同级的请求参数）不是合法的 A2A 发消息参数。

    **不静默丢弃看不懂的部分**：只搬认识的字段、其余丢掉时，「载荷坏了」与「载荷没带那些字段」
    在下游看起来一模一样。

    **它是端口异常 `BridgeRequestInvalid` 的子类**，构造时按上游算好对外错误码与失败载荷：

    - `code`：JSON-RPC 错误码；
    - `rpc_message`：对外的原因文本，逐字照上游（如 `Invalid params: unknown field <名>`），
      细节不进它——细节只进日志；
    - `request_id`：载荷顶层的 JSON-RPC 请求标识，取不到时为 `None`。

    选码照上游 `RuntimeBusEventConsumer.failedA2ARequest` 的末两支：取不到请求标识投
    `PAYLOAD_INVALID`，取得到投 `A2A_ERROR_` 加 JSON-RPC 错误码；两支的载荷都在
    `a2aResponse` 下带完整错误响应（`error_response`）。沿革见台账 NAR-0086。
    """

    def __init__(
        self,
        reason: str,
        *,
        code: int = JSONRPC_INVALID_PARAMS,
        rpc_message: str = "Invalid params",
        request_id: "str | int | float | None" = None,
    ) -> None:
        self.code = code
        self.rpc_message = rpc_message
        self.request_id = request_id
        super().__init__(
            reason,
            error_code="PAYLOAD_INVALID" if request_id is None else f"A2A_ERROR_{code}",
            failure_payload={A2A_RESPONSE_FIELD: self.error_response()},
        )

    def error_response(self) -> "dict[str, object]":
        """完整的 JSON-RPC 错误响应体。

        形态照上游 `A2aJsonRpcResponseSerializer.errorResponse`：取不到请求标识时显式写
        `"id": null`，错误对象只含 `code` 与 `message`。
        """
        return {
            "jsonrpc": "2.0",
            "id": self.request_id,
            "error": {"code": self.code, "message": self.rpc_message},
        }


class TenantMismatch(MalformedMessage):
    """载荷自带的租户与信封的不符。

    **不悄悄以信封为准覆盖**：两者不符说明调用方要么搞错了目标、要么在试探，
    悄悄覆盖会让第二种情形看起来成功了。

    **它是请求不合法的一种，对外照上游投 A2A 错误**：上游
    `BusA2AJsonRpcSupport.validateTenant` 对租户不符抛
    `InvalidParamsError("Invalid params: tenant does not match runtime")`，
    经 `RuntimeBusEventConsumer.failedA2ARequest` 投 `A2A_ERROR_-32602`（取不到请求标识时投
    `PAYLOAD_INVALID`）并带错误响应。查询不存在或他租户的 Task 是另一条路径
    （标准入口按调用上下文的租户核验归属），与本异常无关。
    """


# 入站消息的角色**必须显式给**——本仓有实证：不给时 wire 上缺 `ROLE_USER`，
# 而那只在真往返里暴露（部署级 E2E 抓出过同型缺陷）。
# 取值在 `_send_message_request` 里从协议库直接取枚举，**不写裸数字**：
# 数字与枚举名的对应关系随协议版本变，而静态检查看不出来。

#: 走流式发消息的载荷方法名。其余创建类载荷走阻塞。
_STREAMING_METHOD = "SendStreamingMessage"

#: 各类事件认的载荷方法名。**带了方法名就必须对得上**，不是「按事件类型走」——
#: 载荷写 `SendMessage` 而事件类型是查询时按查询走，调用方以为消息已发出、实际只查了一次状态。
#: 对不上照上游 `RequestHandlerBusA2aBridge.requireMethod`／`params(decoded, 类型)` 抛
#: `InvalidRequestError("A2A method does not match bus event")`（-32600）。
#:
#: **方法名必填且非空白**：与上游 `validateEnvelope` 相同，由外层预检拒绝缺失或空白；不按事件类型补值。
#:
#: 六类事件与上游 `BusEnvelopeValidator.EVENTS` 相同；`CancelTask` 不在上游方法表里，与 `ListTasks` 一样是
#: 「方法不存在」（待修清单 N87 收窄前本侧另有两类取消事件认它）。
_EVENT_METHODS: "dict[InboundEventType, tuple[str, ...]]" = {
    InboundEventType.CLIENT_INVOCATION_REQUESTED: ("SendMessage", _STREAMING_METHOD),
    InboundEventType.A2A_CALL_REQUESTED: ("SendMessage", _STREAMING_METHOD),
    InboundEventType.CLIENT_INVOCATION_QUERY_REQUESTED: ("GetTask",),
    InboundEventType.A2A_CALL_QUERY_REQUESTED: ("GetTask",),
    InboundEventType.CLIENT_STREAM_SUBSCRIBE_REQUESTED: ("SubscribeToTask",),
    InboundEventType.A2A_STREAM_SUBSCRIBE_REQUESTED: ("SubscribeToTask",),
}

#: 上游 `BusA2AJsonRpcSupport.SUPPORTED_METHODS`：不在其中的方法名投 -32601 `Method not found: <名>`。
_SUPPORTED_METHODS = frozenset({"SendMessage", _STREAMING_METHOD, "GetTask", "SubscribeToTask"})

#: 发消息两法。
_SEND_METHODS = frozenset({"SendMessage", _STREAMING_METHOD})

#: 按 Task 标识操作的方法各自允许的 `params` 顶层键。逐字照上游 `validateKnownFields`。
_TASK_PARAMS_FIELDS = {
    "GetTask": frozenset({"id", "historyLength", "tenant"}),
    "SubscribeToTask": frozenset({"id", "tenant"}),
}

#: 上游 `requireMethod` 的原因文本。
_METHOD_MISMATCH_TEXT = "A2A method does not match bus event"



_SUBSCRIBE_EVENTS = frozenset(
    {
        InboundEventType.CLIENT_STREAM_SUBSCRIBE_REQUESTED,
        InboundEventType.A2A_STREAM_SUBSCRIBE_REQUESTED,
    }
)

#: 查询类事件。
_QUERY_EVENTS = frozenset(
    {
        InboundEventType.CLIENT_INVOCATION_QUERY_REQUESTED,
        InboundEventType.A2A_CALL_QUERY_REQUESTED,
    }
)


def _call_context(tenant_id: str = "") -> Any:
    """构造协议库的调用上下文。

    **不能传 `None`**：协议库的处理器要读 `context.user`，传空即
    `'NoneType' object has no attribute 'user'`。这条同样是**部署级 E2E 抓出来的**——
    替身 handler 根本不看第二个参数，进程内判据因此一次都没暴露它。

    **带租户、不带认证主体**：租户放进上下文是因为读路径要据它核验 Task 归属
    （`ProjectingTaskStore.get`）——协议库的 `on_get_task` 只按标识取、不看
    `params.tenant`，不放进来那条防线就是空的。上游同法（其桥接把
    `params.tenant()` 传进 `onGetTask`）。

    调用方身份仍由宿主的投递适配层负责：`CL-080a2ff2b87f` 要的是租户隔离，
    而租户已在信封校验里强制过。

    **ingress_tenant_id（Feat-DFX-003b §3.1）**：在 state 表另放信封租户，
    供审计身份绑定（T68）读取。不改请求头映射。
    """
    from a2a.server.context import ServerCallContext  # noqa: PLC0415

    ctx = ServerCallContext(tenant=tenant_id)
    if tenant_id:
        ctx.state["ingress_tenant_id"] = tenant_id
    return ctx


def _require_tenant(payload: Mapping[str, Any], envelope_tenant: str) -> None:
    """载荷带了租户就必须与信封一致。照上游 `BusA2AJsonRpcSupport.validateTenant`：
    只核对、不补：不带时由调用处以信封的租户填进标准请求（上游 `withTenant`），带了而不同即拒。

    **空白串算没带**：上游 `withTenant` 对 `tenant` 为空或 `isBlank()` 的参数以信封租户填入，
    `validateTenant` 随后比对的是填入后的值，故空白租户照常受理。
    """
    payload_tenant = (payload.get("params") or {}).get("tenant")
    if payload_tenant is None:
        return
    text = str(payload_tenant)
    if is_java_blank(text):
        return
    if text != envelope_tenant:
        raise TenantMismatch(
            f"载荷声明的租户与事件信封不符（载荷 {payload_tenant!r}、"
            f"信封 {envelope_tenant!r}）",
            **_rpc_error(payload, "Invalid params: tenant does not match runtime"),
        )


def _payload_method(payload: Mapping[str, Any]) -> str:
    """本次请求的方法名。外层检查已保证它是非空白字符串；不在上游方法表里投 -32601 `Method not found: <名>`
    （上游 `parseRequest` 紧接外层检查之后判）。
    """
    method = str(payload.get("method"))
    if method not in _SUPPORTED_METHODS:
        raise MalformedMessage(
            f"载荷 method {method!r} 不存在",
            **_rpc_error(payload, f"Method not found: {method}", code=JSONRPC_METHOD_NOT_FOUND),
        )
    return method


def _require_event_method(payload: Mapping[str, Any], method: str, event_type: InboundEventType) -> None:
    """载荷方法名必须与事件类型相符；**排在参数检查之后**。

    上游先按载荷方法名完整解析参数（`parseRequest`），再由桥判方法与事件是否相符
    （查询、订阅走 `requireMethod`，创建类在 `requestedTaskId` 里经 `params(decoded, MessageSendParams.class)`），
    不符抛 `InvalidRequestError("A2A method does not match bus event")`。
    矛盾时按事件类型走等于静默改语义——载荷写发消息而事件类型是查询，调用方以为消息已发出，而实际只查了一次状态。
    """
    if method not in _EVENT_METHODS[event_type]:
        raise MalformedMessage(
            f"载荷 method {method!r} 与事件类型 {event_type.value} 不符",
            **_rpc_error(payload, _METHOD_MISMATCH_TEXT, code=JSONRPC_INVALID_REQUEST),
        )


def _control_task_id(payload: Mapping[str, Any]) -> Any:
    """按 Task 标识操作的请求的目标标识：只取 `params.id`，取法与用例层 `_task_id_from` 相同。

    两处取法不同时，这里核过的标识与实际送进标准入口的会是两个。**载荷顶层 `taskId` 不看**：
    上游 `RequestHandlerBusA2aBridge` 只读 `params.id`，顶层任何值都不看。沿革见台账 NAR-0087。
    """
    params = payload.get("params")
    return params.get("id") if isinstance(params, Mapping) else None


def _check_task_params(payload: Mapping[str, Any], method: str, envelope_tenant: str) -> None:
    """查询／订阅请求的参数检查，先后照上游 `parseRequest`：未知键 → 反序列化 → 必填 → 租户。

    - 未知键：`validateKnownFields`，报报文顺序的第一个；
    - 反序列化：标识是对象或数组时 Gson 解不成字符串，落进 `parseParams` 的捕获分支 `Invalid params`
      （数值与布尔会被 Gson 转成字符串，照收）；
    - 必填：`validateRequiredParams` 对标识为空或 `isBlank()` 抛 `Invalid params: task id is required`；
    - 租户：`validateTenant`。
    """
    params = payload.get("params") or {}
    unknown = [key for key in params if key not in _TASK_PARAMS_FIELDS[method]]
    if unknown:
        raise MalformedMessage(
            f"载荷里的 params 含未知字段：{', '.join(unknown)}",
            **_rpc_error(payload, f"Invalid params: unknown field {unknown[0]}"),
        )
    task_id = _control_task_id(payload)
    if isinstance(task_id, (Mapping, list)):
        raise MalformedMessage(
            f"载荷里的任务标识不是标量：{type(task_id).__name__}", **_rpc_error(payload, "Invalid params")
        )
    if not _deserializes_like_gson(params):
        raise MalformedMessage(
            "载荷里的 historyLength 或 tenant 类型不对", **_rpc_error(payload, "Invalid params")
        )
    if task_id is None or is_java_blank(str(task_id)):
        raise MalformedMessage(
            "载荷里没有任务标识", **_rpc_error(payload, "Invalid params: task id is required")
        )
    _require_tenant(payload, envelope_tenant)


#: Java `int` 的取值范围（Gson 解 `Integer` 超出即 `NumberFormatException`）。
_JAVA_INT_MIN, _JAVA_INT_MAX = -(2**31), 2**31 - 1


def _gson_int(value: object) -> "int | None":
    """照 Gson 解 `Integer`（`JsonReader.nextInt`）：解得成返回整数，解不成返回 None。

    - 数字：小数部分为零即可（`1.0`、`1e2` 照收），超出 `int` 范围不收；
    - 文本：先按 `Integer.parseInt`（可带正负号，数字可以是 BMP 内的 Unicode 十进制数字，
      如全角 `１２`），再按 `Double.parseDouble`（`_java_parse_double`），
      得数须是 `int` 范围内的整数值。

    期望写法以上游 `BusA2AJsonRpcSupport` 源码与 Java 协议库 1.0.0.Final、Gson 2.13.2（JDK 17）
    的行为为准：`"1.0f"`、`"1d"`、`"0x10p0"`、`"\u00015"`、`"１２"` 收；`"1_000"`、`"１.０"`、
    前后带不换行空格、`"1e10"` 不收。不能先用 Python `float` 解文本：它认下划线与全角数字、
    自己去掉 Unicode 空白，却不认类型后缀与十六进制。沿革见台账 NAR-0088。
    """
    if isinstance(value, bool):
        return None
    if isinstance(value, str):
        parsed = _java_parse_int(value)
        if parsed is not None:
            return parsed
        value = _java_parse_double(value)
    if isinstance(value, float):
        if value != value or value in (float("inf"), float("-inf")) or value != int(value):
            return None
        value = int(value)
    if not isinstance(value, int) or not _JAVA_INT_MIN <= value <= _JAVA_INT_MAX:
        return None
    return value


def _java_parse_int(text: str) -> "int | None":
    """照 `Integer.parseInt(text)`：可选一个正负号，其后全是十进制数字（`Character.digit`，含全角等 Unicode
    十进制数字），不去空白；补充平面字符在 Java 中是代理对，按 char 解析不认；超出 `int` 范围返回 None。"""
    body = text[1:] if text[:1] in ("+", "-") else text
    if not body:
        return None
    digits = [unicodedata.decimal(ch, None) if ord(ch) <= 0xFFFF else None for ch in body]
    if None in digits:
        return None
    number = 0
    for digit in digits:
        number = number * 10 + int(digit or 0)
    number = -number if text[:1] == "-" else number
    return number if _JAVA_INT_MIN <= number <= _JAVA_INT_MAX else None


#: `Double.parseDouble` 认的十进制写法：只认 ASCII 数字，末尾可带类型后缀 `f`／`F`／`d`／`D`。
_JAVA_DECIMAL = re.compile(r"([+-]?(?:[0-9]+\.?[0-9]*|\.[0-9]+)(?:[eE][+-]?[0-9]+)?)[fFdD]?")

#: `Double.parseDouble` 认的十六进制浮点写法（二进制指数必填）。
_JAVA_HEX = re.compile(r"([+-]?)0[xX]([0-9a-fA-F]+\.?|[0-9a-fA-F]*\.[0-9a-fA-F]+)[pP]([+-]?[0-9]+)[fFdD]?")

#: `String.trim` 去掉的字符：码位不大于空格的全部字符。
_JAVA_TRIMMED = "".join(chr(code) for code in range(0x21))


def _java_parse_double(text: str) -> "float | None":
    """照 `Double.parseDouble(text)`：先 `trim`（只去码位不大于空格的字符，不去不换行空格），再认十进制、
    十六进制浮点、`NaN`、`Infinity`；解不成返回 None。"""
    trimmed = text.strip(_JAVA_TRIMMED)
    unsigned = trimmed[1:] if trimmed[:1] in ("+", "-") else trimmed
    if unsigned in ("NaN", "Infinity"):
        return float(trimmed)
    decimal = _JAVA_DECIMAL.fullmatch(trimmed)
    if decimal is not None:
        return float(decimal.group(1))
    hexadecimal = _JAVA_HEX.fullmatch(trimmed)
    if hexadecimal is not None:
        sign, mantissa, exponent = hexadecimal.groups()
        try:
            return float.fromhex(f"{sign}0x{mantissa}p{exponent}")
        except OverflowError:
            # Double.parseDouble 溢出为无穷；由 nextInt 对应的范围检查拒绝，不能逸出成处理故障。
            return float("-inf") if sign == "-" else float("inf")
    return None


def _history_length_of(payload: Mapping[str, Any]) -> "int | None":
    """查询载荷里 `params.historyLength` 照 Gson 解出的值；没带（缺省或 `null`）为 None。

    只在预检放行之后调：解不成的写法那时已拒收。
    """
    params = payload.get("params")
    history = params.get("historyLength") if isinstance(params, Mapping) else None
    return None if history is None else _gson_int(history)


def _deserializes_like_gson(params: Mapping[str, Any]) -> bool:
    """`historyLength` 与 `tenant` 能否像上游 Gson 那样解成 `TaskQueryParams` 的字段。

    上游 `parseParams` 以 `JsonUtil.fromJson` 解参数对象，类型不符（`historyLength` 解不成 `int`、
    `tenant` 是对象或数组）抛 `JsonProcessingException`，落进捕获分支 `Invalid params`。

    **负值本侧同样拒收为 `Invalid params`**：上游参数对象构造时抛 `IllegalArgumentException`，而 Gson 把它包成
    `RuntimeException`，`parseParams` 的捕获分支接不住，异常逸出投递循环（上游缺陷）；
    本侧照源码意图给文案。沿革见台账 NAR-0089。
    """
    history = params.get("historyLength")
    if history is not None:
        number = _gson_int(history)
        if number is None or number < 0:
            return False
    return not isinstance(params.get("tenant"), (Mapping, list))


def _is_settled(task: Any) -> bool:
    """Task 是否已落终态（上游 `TaskState.isFinal()`；订阅可订阅性检查用它）。

    **终态集复用共享的状态映射件**（`agent_runtime/adapters/task_state_mapping.py`），
    不在这里另立一份：两份状态清单必然漂移，而漂移的那一刻两条通路对同一个 Task
    会给出互相矛盾的判断——一边说跑完了、一边不发终态投影。
    """
    state = getattr(getattr(task, "status", None), "state", None)
    return kind_of_state(state) is ProjectionKind.TERMINAL


def _require_subscribable(task: Any) -> None:
    """已结束的 Task 不签流引用，抛「操作不支持」（-32004）。

    照上游 `RequestHandlerBusA2aBridge.ensureSubscribable`：
    `onGetTask` 之后判 `task.status().state().isFinal()`，是即抛 `UnsupportedOperationError`，
    原因文本 `"Cannot subscribe to task " + id + " - task is in terminal state: " + state`，
    经 `failedA2ARequest` 投 `UNSUPPORTED_OPERATION` 并带错误响应。`isFinal` 为真的是完成、取消、
    失败、拒绝四个终态与协议库认不出的值（`UNRECOGNIZED`），
    状态写枚举名（Java 协议库 1.0.0.Final）。照发流就绪投影会让调用方拿着引用去订阅一条不会再有事件
    的流。

    权威 Feat-Func-017 第 5.2 节与第 7.2.1 节写这里返回 `STREAM_NOT_AVAILABLE`，与上游实现不一致，
    照上游。沿革见台账 NAR-0090。
    """
    state = getattr(getattr(task, "status", None), "state", None)
    name = _state_name(state) if state is not None else ""
    if _is_settled(task):
        from a2a.utils.errors import UnsupportedOperationError  # noqa: PLC0415

        task_id = str(getattr(task, "id", "") or "")
        raise UnsupportedOperationError(
            message=f"Cannot subscribe to task {task_id} - task is in terminal state: {name}"
        )


def _state_name(state: Any) -> str:
    """状态的协议枚举名（`TASK_STATE_*`），与 A2A 报文上的写法一致。

    **协议库的状态在 Python 侧是整数，没有 `name` 属性**：名字要经 `TaskState.Name` 从描述符取。
    原样转字符串会让投影载荷里的状态成为数值文本（失败写成 `"4"`），调用方按状态名判断时一律对不上。
    上游写的是枚举常量名：`TaskStoreProjectionPostProcessor.project` 取
    `task.status().state().name()`，按 `TASK_STATE_COMPLETED` 等名字分派。

    **协议库认不出的整数写 `UNRECOGNIZED`**：上游协议库的 `TaskState` 对版本之外的值
    给出常量 `UNRECOGNIZED`，同一处 `project` 的分派里逐字列出这个名字。
    抛出会让整条响应投影发不出去，写数值文本则又让调用方对不上状态名。
    已是字符串的状态（替身常如此）原样保留。沿革见台账 NAR-0091。
    """
    if isinstance(state, str):
        return state
    from a2a.types.a2a_pb2 import TaskState  # noqa: PLC0415

    try:
        return str(TaskState.Name(state))
    except (ValueError, TypeError):
        return "UNRECOGNIZED"


#: 发消息请求 `params` 顶层允许出现的键。照上游 `BusA2AJsonRpcSupport.validateKnownFields`
#: 对 `SendMessage`／`SendStreamingMessage` 的白名单；其余键确定失败，不静默丢弃。
_SEND_PARAMS_FIELDS = frozenset({"message", "configuration", "metadata", "tenant"})


def _normalize_inline_push_config(params: dict[str, Any]) -> None:
    """把顶层 `pushNotificationConfig` 收进 `configuration`。照上游
    `BusA2AJsonRpcSupport.normalizeInlinePushNotificationConfig` 逐支对齐：

    - 顶层键先取走，缺省或为 null 时什么都不做；
    - `configuration` 缺省或为 null 时新建；已有但不是对象时放弃收纳（顶层键仍已取走）；
    - 回调配置里的 `callbackUrl` 在没有 `url` 时改名为 `url`；
    - 写入 `configuration.taskPushNotificationConfig`，并置 `returnImmediately` 为真。

    上游在白名单检查之前做这一步，故带顶层回调配置的报文不因白名单被拒。
    """
    inline = params.pop("pushNotificationConfig", None)
    if inline is None:
        return
    configuration = params.get("configuration")
    if configuration is None:
        configuration = {}
    elif isinstance(configuration, Mapping):
        configuration = dict(configuration)
    else:
        return
    normalized = inline
    if isinstance(inline, Mapping):
        normalized = dict(inline)
        callback_url = normalized.pop("callbackUrl", None)
        if callback_url is not None and "url" not in normalized:
            normalized["url"] = callback_url
    configuration["taskPushNotificationConfig"] = normalized
    configuration["returnImmediately"] = True
    params["configuration"] = configuration


def _request_id_of(payload: Mapping[str, Any]) -> "str | int | float | None":
    """取请求标识；数值溢出照 Java `originalId` 的 `decimalValue` 失败出口。

    Jackson 能读 `1e400`，但 DoubleNode 转 BigDecimal 抛 NumberFormatException。
    Java 消费者捕获 IllegalArgumentException，投不可重试 FAILED、错误码取异常文字且不带 A2A 响应；
    不是 JSON 解析失败，也不能让 Python 的 inf 进入准入记录与响应。
    """
    value = request_id_of(payload)
    if isinstance(value, float) and not math.isfinite(value):
        reason = 'Character I is neither a decimal digit number, decimal point, nor "e" notation exponential mark.'
        raise BridgeRequestInvalid(reason, error_code=reason, failure_payload=None)
    return value


def _require_json_rpc_envelope(payload: Mapping[str, Any]) -> None:
    """JSON-RPC 外层，逐项照上游 `BusA2AJsonRpcSupport.validateEnvelope`。

    `jsonrpc` 须为字符串 `"2.0"`、`method` 须为非空白字符串、`params` 须为对象，
    任一不满足即 -32600 `Invalid Request`，错误响应带取得到的请求标识；
    三项都在而请求标识取不到（缺省、`null`、布尔、对象、数组），同样 -32600，标识为空。

    上游对缺 `jsonrpc`、缺请求标识、缺方法名、缺 `params` 的请求投 `PAYLOAD_INVALID` 或
    `A2A_ERROR_-32600` 并带错误响应；受理它们会让投影帧的 `id` 为空，上游编解码器解不开。
    沿革见台账 NAR-0092。
    """
    error_id = _request_id_of(payload)
    method = payload.get("method")
    defect = ""
    if payload.get("jsonrpc") != _JSONRPC_VERSION:
        defect = "载荷 jsonrpc 不是 \"2.0\""
    elif not isinstance(method, str) or is_java_blank(method):
        defect = f"载荷 method 缺省、不是字符串或为空白：{method!r}"
    elif not isinstance(payload.get("params"), Mapping):
        defect = f"载荷 params 不是 JSON object：{type(payload.get('params')).__name__}"
    elif error_id is None:
        defect = "载荷没有可用的请求标识"
    if defect:
        raise MalformedMessage(
            defect, code=JSONRPC_INVALID_REQUEST, rpc_message=_INVALID_REQUEST_TEXT, request_id=error_id,
        )


def _rpc_error(
    payload: Mapping[str, Any], rpc_message: str, *, code: int = JSONRPC_INVALID_PARAMS
) -> "dict[str, Any]":
    """一次拒收对外带的 JSON-RPC 错误，请求标识取载荷顶层 `id`。

    外层（`jsonrpc`、`method`、`params`、请求标识）已由 `_require_json_rpc_envelope` 先判过（上游 `parseRequest` 先
    `validateEnvelope`），走到这里的请求外层都合规，错误就是调用处给的那个。
    """
    return {"code": code, "rpc_message": rpc_message, "request_id": _request_id_of(payload)}


#: 上游 `BusA2AJsonRpcSupport.isMessageRole` 认的三个角色名。
_MESSAGE_ROLES = frozenset({"ROLE_USER", "ROLE_AGENT", "ROLE_UNSPECIFIED"})


def _require_message_role(payload: Mapping[str, Any], raw_message: "dict[str, Any]") -> None:
    """消息角色带了就必须是合法角色名；缺省、`null`、空白视为未带并从待解析的消息里去掉。

    照上游 `BusA2AJsonRpcSupport.normalizeMessageRequest`：角色不是字符串或不在三个角色名里即
    `InvalidParamsError("Invalid params: message role is invalid")`。**不能交给协议库的 JSON 解析**：
    本件以忽略未知值的方式解析，认不出的角色名会被静默丢掉，随后被下面的恒定角色覆盖成
    `ROLE_USER`——调用照常成功。空白串若留着，解析反而报错，而上游把它当未带补默认值。
    """
    role = raw_message.get("role")
    if role is None or (isinstance(role, str) and is_java_blank(role)):
        raw_message.pop("role", None)
        return
    if not isinstance(role, str) or role not in _MESSAGE_ROLES:
        raise MalformedMessage(
            f"载荷里的 message.role 不是合法角色：{role!r}",
            **_rpc_error(payload, "Invalid params: message role is invalid"),
        )


def _require_message_parts(payload: Mapping[str, Any], raw_message: Mapping[str, Any]) -> None:
    """消息必须有片段，且至少一个文本片段的文本不是空白。

    照上游 `BusA2AJsonRpcSupport.validateRequiredParams`：

    - 没有消息、片段缺省或为空：`Invalid params: message parts are required`；
    - 没有一个文本片段带非空白文本（空白按 Java `isBlank`）：`Invalid params: message parts require non-blank text`。
      只带文件、数据、链接片段的消息同样落在这一支——上游只认 `TextPart`。

    排在反序列化之后、租户核对之前，与上游 `parseRequest` 同序。**必须在准入预留之前判**：
    空片段若到标准入口里才被协议库拒，那时预留已经留下，重投被判成复用。
    上游 Java 协议库 1.0.0.Final 对空片段在反序列化时就抛运行期异常、到不了这一步，那是上游的缺陷；
    本侧照上游源码意图给出 `validateRequiredParams` 的文案。沿革见台账 NAR-0093。
    """
    parts = raw_message.get("parts")
    if not isinstance(parts, list) or not parts:
        raise MalformedMessage(
            "载荷里的消息没有片段", **_rpc_error(payload, "Invalid params: message parts are required")
        )
    usable = any(
        isinstance(part, Mapping) and isinstance(part.get("text"), str) and not is_java_blank(part["text"])
        for part in parts
    )
    if not usable:
        raise MalformedMessage(
            "载荷里的消息没有非空白的文本片段",
            **_rpc_error(payload, "Invalid params: message parts require non-blank text"),
        )


#: 协议库自有 JSON 形态的消息类型前缀（`Struct`、`Value` 等）。它们的形态由
#: 协议库的解析自己判，不归下面的形态检查管。
_WELL_KNOWN_PREFIX = "google.protobuf."


def _misshapen_field(value: Mapping[str, Any], descriptor: Any, path: str) -> str:
    """找出第一处「应为对象、实为别的」的消息字段，返回其路径；没有则返回空串。

    **为什么要自己查**：协议库的 JSON 解析在 `ignore_unknown_fields=True` 下，把字符串、
    空串、数组交给消息类型字段时不报错——它把值当成键的序列逐个查字段，查不到的一律忽略，
    结果是一个空消息。于是 `"configuration": "abc"` 被当成「没带配置」、调用照常成功，
    与静默丢弃同形。上游经协议库 `JsonUtil.fromJson`（Gson）反序列化，这些形态一律抛
    `JsonProcessingException`，由 `parseParams` 转成 `InvalidParamsError("Invalid params")`。

    **逐层走描述符**，不只查 `configuration` 一处：同一现象在任意深度都有
    （如 `message.parts` 的元素、`configuration.taskPushNotificationConfig`）。
    `null` 视为未带，与上游一致。
    """
    fields: dict[str, Any] = {}
    for field in descriptor.fields:
        fields[field.name] = field
        fields[field.json_name] = field
    for key, item in value.items():
        field = fields.get(key)
        if field is None or item is None or field.message_type is None:
            continue
        if field.message_type.full_name.startswith(_WELL_KNOWN_PREFIX):
            continue
        items = item if field.is_repeated and isinstance(item, list) else [item]
        for element in items:
            where = f"{path}.{key}"
            if not isinstance(element, Mapping):
                return where
            found = _misshapen_field(element, field.message_type, where)
            if found:
                return found
    return ""


def _get_task_request(task_id: str, tenant_id: str, history_length: "int | None" = None) -> Any:
    """构造标准 `GetTaskRequest`。

    **必须是协议库的真类型，不能是鸭子对象**：协议库的处理器对参数做 protobuf
    操作（读 `DESCRIPTOR`、序列化），鸭子对象在那一步炸。

    这条是**部署级 E2E 抓出来的**：前五片判据用替身 handler，替身只读 `params.id`，
    于是「参数是不是真类型」这件事在进程内一次都没被验到——真进程一跑立刻报
    `'_Params' object has no attribute 'DESCRIPTOR'`。**替身放宽了参数契约。**

    **延迟导入**：协议类型只在本函数体内出现，领域层与用例层的导入面保持干净
    （生态融入原则：协议绑定只在适配层）。
    """
    from a2a.types.a2a_pb2 import GetTaskRequest  # noqa: PLC0415

    request = GetTaskRequest(id=task_id, tenant=tenant_id)
    if history_length is not None:
        # **查询带的 `historyLength` 交给标准入口**：上游 `parseParams` 把它解进 `TaskQueryParams`，
        # `handle` 原样交给 `onGetTask`。查询答复经 `query_result` 把整个 Task 放进 `a2aResponse`，截取后的
        # 历史随之出现在总线投影里，与上游同。
        request.history_length = history_length
    return request


def _send_message_request(
    payload: Mapping[str, Any], *, message_id: str, tenant_id: str
) -> Any:
    """把载荷里的 `params` 整段构造成标准 `SendMessageRequest`。

    **请求级的 `metadata` 与 `configuration` 随消息一起交出去**：
    端侧工具面挂在请求级 metadata 上（协议库经 `RequestContext.metadata` 交给执行器），
    立即返回与回调配置挂在 configuration 上；只取 `params.message` 会让经总线来的调用送不进这两段，
    而同一报文经 HTTP 是完好的。
    上游同法：`BusA2AJsonRpcSupport.parseParams` 把整段 `params` 反序列化成
    `MessageSendParams(message, configuration, metadata, tenant)`，
    `RequestHandlerBusA2aBridge.send` 原样交给 `onMessageSend`／`onMessageSendStream`。

    **会话标识照上游三分**（`RequestHandlerBusA2aBridge.bindBusIdentity`）：
    载荷里调用方给了 `contextId` 即原样用；只给了 `taskId` 时不改，
    由标准入口按被续接的 Task 定会话；两者都空白才生成一个新的（上游 `UUID.randomUUID()`，
    与 HTTP 入口同口径）。不以信封 correlation 覆盖调用方给的 `contextId`。

    **`message_id` 载荷消息带了 `messageId` 即用它，没带时取总线的消息标识**：
    协议库把它标为必填（`validate_proto_required_fields` 报
    `message.message_id: Field is required.`），而载荷里的消息通常不带它——总线信封的消息标识正是这
    条消息在另一个协议面上的身份，用它回落既满足必填又保住可追溯：同一条报文在两侧同名。

    **整条消息交给协议库自己解**，不手抄认识的那几个字段。
    `CL-53583874e783` 要求「对载荷的解释保持 A2A JSON-RPC 语义兼容」——
    **有损重建不是解释**。只搬 `parts` 里带 `text` 的片段有两处代价，都不报错：

    - **`taskId` 读不到**，每一条创建类事件都新建一个 Task，「推进已有 Task」落空。
      我方详设逐字禁止这个形态（「禁止把续接降级成新建请求」）——降级会让客户端以为自己在续接，
      而运行时在另起一轮。
    - **文件、数据、链接三类片段整条丢弃**，`filename`／`mediaType`／片段级
      `metadata` 一并丢失；只带附件的消息到达业务处理器时片段为空。
      消息级的 `metadata`／`extensions`／`referenceTaskIds` 同样丢。

    用协议库的 JSON 解析而不是手抄：它按 proto 定义逐字段解——`raw` 的 base64、
    `data` 的任意 JSON 值、两级 `metadata` 的结构体都由它处理，**将来 proto 加字段
    也不必回来改这里**。手抄的写法每加一个字段就要有人记得回来补，而漏掉时
    不报错，只是悄悄少一块。

    **只有角色由本件决定、不取载荷的**：`role` 恒为 `ROLE_USER`。`message_id` 载荷优先、信封标识回落（见上），
    `context_id` 只在载荷与续接标识都空白时由本件生成（见上）。入站消息的角色必须显式给：
    不给时 wire 上缺该字段，而那只在真往返里暴露。载荷带了不合法的角色名则先拒
    （`_require_message_role`）；合法的非用户角色仍被覆盖，与上游
    `normalizeMessageRequest`（只在缺省时补 `ROLE_USER`）不同，属既定偏离。
    请求的 `tenant` 取信封的：载荷自带租户时在本函数末尾经 `_require_tenant` 核过一致。

    **请求级参数解不动同样抛 `MalformedMessage`**：metadata 不是对象、
    configuration 不是对象或字段类型不对时若静默丢掉，「报文坏了」与「报文没带」在下游又长得一样。
    `params` 顶层出现白名单之外的键同样确定失败（上游 `validateKnownFields`）；顶层
    `pushNotificationConfig` 先收进 `configuration`（上游 `normalizeInlinePushNotificationConfig`）。
    嵌套层的未知键仍然忽略：上游经协议库 `JsonUtil.fromJson` 反序列化，那是 Gson，默认忽略未知键。

    **异常携带上游同款的 JSON-RPC 错误**，对外结果由用例层投出。检查先后照上游
    `BusA2AJsonRpcSupport.parseRequest`：角色不合法是 `-32602`／`Invalid params: message role is invalid`，
    未知顶层键是 `-32602`／`Invalid params: unknown field <名>`（上游只报报文顺序的第一个），其余解析
    失败是 `-32602`／`Invalid params`（上游 `parseParams` 的捕获分支），最后租户不符是
    `-32602`／`Invalid params: tenant does not match runtime`。**外层有缺陷的请求**（缺 `jsonrpc`、
    缺请求标识、缺方法名）一旦要拒，一律给 `-32600`／`Invalid Request`——上游在 `validateEnvelope`
    就拒了，走不到后面（`_rpc_error`）。`params` 不是对象由调用方 `_checked_request` 先判。
    请求标识取载荷顶层 `id`。
    用例层据此照上游 `RuntimeBusEventConsumer.failedA2ARequest` 选错误码（有请求标识投
    `A2A_ERROR_<码>`，没有投 `PAYLOAD_INVALID`），并照 `failedWithResponse` 把错误响应体
    随失败投影带出。细节（哪个字段、解析器原话）只进异常正文与日志。沿革见台账 NAR-0094。
    """
    from a2a.types.a2a_pb2 import (  # noqa: PLC0415
        ROLE_USER,
        SendMessageRequest,
    )
    from google.protobuf import json_format  # noqa: PLC0415

    # `params` 是对象（或未带）由调用方 `_checked_request` 先判过，这里不再判第二次。
    raw_params = dict(payload.get("params") or {})
    # **只有缺省与 `null` 算没带消息**：`[]`、`""`、`0`、`false` 不是对象，上游 Gson 解不成 `Message`，
    # 落进 `parseParams` 的捕获分支 `Invalid params`；按真假值取会把这几种当成空消息，
    # 报成「message parts are required」。沿革见台账 NAR-0095。
    raw_message = raw_params.get("message")
    if raw_message is None:
        raw_message = {}
    if isinstance(raw_message, Mapping):
        raw_message = dict(raw_message)
        _require_message_role(payload, raw_message)
        raw_params["message"] = raw_message
    _normalize_inline_push_config(raw_params)
    unknown = [key for key in raw_params if key not in _SEND_PARAMS_FIELDS]
    if unknown:
        raise MalformedMessage(
            f"载荷里的 params 含未知字段：{', '.join(unknown)}",
            **_rpc_error(payload, f"Invalid params: unknown field {unknown[0]}"),
        )
    if not isinstance(raw_message, Mapping):
        #: **`message` 必须是 JSON object**：不是对象的形态有两种能绕开下面那段捕获——
        #: 数组（形如 `[["parts", []]]`）能被 `dict()` 转成字典、解析照样通过，随后
        #: 在捕获范围之外按键取 `messageId` 时抛属性错误；字符串在 `dict()` 里抛值错误，
        #: 而下面只捕解析错误、类型错误与属性错误。两者抛出的都不是本件声明的
        #: `MalformedMessage`，失败合同就此不成立。沿革见台账 NAR-0096。
        raise MalformedMessage(
            f"载荷里的 message 必须是 JSON object，实得 {type(raw_message).__name__}",
            **_rpc_error(payload, "Invalid params"),
        )
    misshapen = _misshapen_field(raw_params, SendMessageRequest.DESCRIPTOR, "params")
    if misshapen:
        raise MalformedMessage(
            f"载荷里的 {misshapen} 必须是 JSON object", **_rpc_error(payload, "Invalid params")
        )
    try:
        request = json_format.ParseDict(
            {**raw_params, "message": dict(raw_message)},
            SendMessageRequest(),
            ignore_unknown_fields=True,
        )
    except (json_format.ParseError, TypeError, AttributeError, OverflowError) as exc:
        # **只有超出双精度范围的整数归这一出口**：协议库把 `metadata`、数据片段这类结构体里的数字转成双精度。
        # 双精度范围内的超大整数（如 10 的 300 次方、`2**1024 - 2**970 - 1`）照上游转成浮点、照常受理——上游
        # Gson 同样把它们读成双精度。舍入后越界的（不小于 `2**1024 - 2**970`）
        # 转换时抛 `OverflowError`，不归这一出口就会逸出用例层，消息不确认、被反复重投。
        #
        # **这里与上游有意不同**：上游对越界整数照收、值为 `Infinity`。
        # 本侧协议库的整数转浮点在越界时直接抛错、给不出无穷大，
        # 若要照收须在交协议库解析前自行改写报文里的数值——那是改写调用方的载荷，
        # 故按上游 `parseParams` 反序列化失败的同一出口给 `Invalid params`。沿革见台账 NAR-0097。
        raise MalformedMessage(
            f"载荷里的 params 不是合法的 A2A 发消息参数：{exc}",
            **_rpc_error(payload, "Invalid params"),
        ) from exc
    _require_message_parts(payload, raw_message)
    # **租户核对排在最后**：上游 `parseRequest` 在未知键与反序列化之后才 `validateTenant`，
    # 同一报文既有未知键又租户不符时，对外报的是未知键。
    _require_tenant(payload, tenant_id)
    try:
        request.tenant = tenant_id
        request.message.message_id = str(raw_message.get("messageId") or message_id)
        if is_java_blank(request.message.context_id) and is_java_blank(request.message.task_id):
            request.message.context_id = str(uuid.uuid4())
    except UnicodeEncodeError as exc:
        # 信封标识里的孤立代理字符协议库写不进（字符串字段按 UTF-8 编码），与载荷里的同类字符
        # （`ParseDict` 报 `Unpaired surrogate`）同一出口；不拦时异常越过预检，消息退回重投、每次同样失败。
        raise MalformedMessage(f"信封标识含孤立代理字符：{exc}", **_rpc_error(payload, "Invalid params")) from exc
    request.message.role = ROLE_USER
    return request


#: 协议库错误码表里没有的错误按 JSON-RPC「Internal error」给码。
_JSONRPC_INTERNAL_ERROR = -32603


def _handler_failure(payload: Mapping[str, Any], exc: Exception) -> BridgeRequestInvalid:
    """把标准入口抛出的协议错误翻成端口异常，选码照上游 `RuntimeBusEventConsumer.failedA2ARequest`：

    - Task 不存在：`TASK_NOT_FOUND`；取得到请求标识时带错误响应，取不到时不带
      （上游这一支走 `failed(...)`，`queryFailureData` 取不到请求标识即原样返回、不加响应）；
    - 操作不支持：`UNSUPPORTED_OPERATION`，带不带响应同上；
    - 其余协议错误：取得到请求标识投 `A2A_ERROR_<码>`，取不到投 `PAYLOAD_INVALID`，两支都带错误响应。

    错误响应的码与原因取协议错误本身（上游 `errorResponseJson(protocolError.getCode(), getMessage(), id)`）：
    码查协议库的 JSON-RPC 错误码表，原因取错误的消息文本。任务标识不带（上游传 null）。
    """
    from a2a.utils.errors import (  # noqa: PLC0415
        JSON_RPC_ERROR_CODE_MAP,
        TaskNotFoundError,
        UnsupportedOperationError,
    )

    # 表里各错误类都直接继承协议错误基类、互不继承，按实例判取第一个即精确对应。
    codes = [value for kind, value in JSON_RPC_ERROR_CODE_MAP.items() if isinstance(exc, kind)]
    code = codes[0] if codes else _JSONRPC_INTERNAL_ERROR
    rpc_message = str(getattr(exc, "message", "") or exc)
    request_id = _request_id_of(payload)
    body = MalformedMessage(str(exc), code=code, rpc_message=rpc_message, request_id=request_id)
    if isinstance(exc, TaskNotFoundError):
        named = "TASK_NOT_FOUND"
    elif isinstance(exc, UnsupportedOperationError):
        named = "UNSUPPORTED_OPERATION"
    else:
        return body
    return BridgeRequestInvalid(
        f"标准入口：{exc}", error_code=named,
        failure_payload=body.failure_payload if request_id is not None else None,
    )


class A2AControlPlaneBridge:
    """事件 → 标准 A2A 请求 → 标准入口。**不自己执行 Agent。**

    构造参数 request_handler：标准入口背后的那个执行器实例。见模块文档的最后一节。
    构造参数 stream_references：流引用服务。订阅类事件签发引用时用它。
    """

    def __init__(
        self,
        *,
        request_handler: Any,
        stream_references: Optional[StreamReferenceService] = None,
    ) -> None:
        self._handler = request_handler
        self._references = stream_references or StreamReferenceService()

    async def dispatch(
        self, envelope: BusEventEnvelope, *, task_id: str
    ) -> BridgeOutcome:
        """把一条事件送进标准入口。

        查询/订阅使用调用方给出的目标任务标识；新建任务时该参数只是准入占位标识。
        标准入口生成真实 Task 标识，本件返回它供准入记录校正和后续投影使用。
        """
        payload = self._payload_of(envelope)
        send_request = self._checked_request(envelope, payload)
        from a2a.utils.errors import A2AError  # noqa: PLC0415

        try:
            return await self._dispatch_checked(envelope, payload, send_request, task_id)
        except A2AError as exc:
            # **标准入口给出的协议层确定失败照上游翻成对外错误**（`RequestHandlerBusA2aBridge.handle`
            # 的 `catch (A2AError failure)` 包成 `A2ARequestFailure`，交 `failedA2ARequest` 选码），
            # 不落用例层的兜底 `BRIDGE_FAILED`。沿革见台账 NAR-0098。
            raise _handler_failure(payload, exc) from exc

    async def _dispatch_checked(
        self, envelope: BusEventEnvelope, payload: Mapping[str, Any], send_request: Any, task_id: str
    ) -> BridgeOutcome:
        """请求已判过合法之后，按事件类型调标准入口的三个方法之一（查询与订阅调 `on_get_task`，发消息按方法名调阻塞或流式）。"""
        event_type = envelope.event_type

        if event_type in _QUERY_EVENTS:
            task = await self._handler.on_get_task(
                _get_task_request(task_id, envelope.tenant_id, _history_length_of(payload)),
                _call_context(envelope.tenant_id),
            )
            # **带回 Task 快照**（`CL-c94928db9151`：查询响应必须返回 A2A 兼容的
            # Task 快照或错误投影）。丢掉它时订阅方收到一条「查到了」
            # 而里面什么都没有，只能再发一次 A2A 查询——那让整条总线查询链路
            # 失去意义。
            #
            # 上游同法：`RequestHandlerBusA2aBridge.java` 的 `handle`，正文是
            # `BusDispatchResult.task(requestHandler.onGetTask(params, context))`；投影载荷是
            # `response(payload, result)` 走 `queryResult` 编出的整段 JSON-RPC 响应（`result` 即 Task，待修清单 N109）。
            return BridgeOutcome(
                task_id=_task_id_of(task, task_id),
                created=False,
                payload={A2A_RESPONSE_FIELD: query_result(_request_id_of(payload), task)},
            )

        if event_type in _SUBSCRIBE_EVENTS:
            # 走**可订阅性检查**，不建流：真正的 SSE 由调用方经 HTTP 建立。
            task = await self._handler.on_get_task(
                _get_task_request(task_id, envelope.tenant_id), _call_context(envelope.tenant_id)
            )
            _require_subscribable(task)
            resolved = _task_id_of(task, task_id)
            return BridgeOutcome(
                task_id=resolved,
                created=False,
                stream_ref=self._references.issue(
                    tenant_id=envelope.tenant_id, task_id=resolved
                ),
            )

        return await self._send(envelope, payload, send_request, task_id)

    @staticmethod
    def query_failure_response(inline_payload: str, reason: str) -> Optional[Mapping[str, Any]]:
        """查询事件确定失败时随投影带回的错误响应（-32603、原因即失败码）；取不到请求标识返回 `None`。

        照上游 `RuntimeBusEventConsumer.queryFailureData`：查询事件带内联载荷时经
        `RequestHandlerBusA2aBridge.requestId` 取请求标识（`BusA2AJsonRpcSupport.parseRequestId`：空或空白、
        不成 JSON、顶层不是对象、`id` 缺省或不是字符串与数值，都算取不到），取得到即在失败数据里加
        `a2aResponse = errorResponseJson(-32603, reason, requestId)`，取不到原样不加。
        """
        if is_java_blank(inline_payload):
            return None
        try:
            parsed = _strict_json(inline_payload)
            request_id = _request_id_of(parsed) if isinstance(parsed, dict) else None
        except (ValueError, TypeError, RecursionError):
            return None
        if request_id is None:
            return None
        body = MalformedMessage(reason, code=_JSONRPC_INTERNAL_ERROR, rpc_message=reason, request_id=request_id)
        return {A2A_RESPONSE_FIELD: body.error_response()}

    async def validate(self, envelope: BusEventEnvelope) -> None:
        """只判请求合不合法，不进标准入口。不合法抛 `MalformedMessage`（端口异常的子类）。

        用例层在准入预留**之前**调它：上游 `RuntimeBusEventConsumer.consumeCreation` 在查找与预留
        准入记录之前经 `RequestHandlerBusA2aBridge.requestedTaskId` 完整解析一遍请求，不合法的请求
        不留预留记录，同一幂等键重投时再失败一次。判的内容与 `dispatch` 进标准入口前判的逐项相同
        （同一个 `_checked_request`）。
        """
        self._checked_request(envelope, self._payload_of(envelope))

    @staticmethod
    def _checked_request(envelope: BusEventEnvelope, payload: Mapping[str, Any]) -> Any:
        """进标准入口之前的全部请求检查。创建类返回构造好的发消息请求，控制类返回 `None`。

        先后照上游：JSON-RPC 外层（`validateEnvelope`：`jsonrpc`、`method`、`params`、请求标识）→ 方法名存在（`parseRequest` 的方法表）→
        **按载荷方法名**判参数（发消息：角色、未知键、反序列化、必填、租户；按标识操作：未知键、
        反序列化、必填、租户）→ 方法名与事件类型相符（桥的 `requireMethod`／`params(decoded, 类型)`）。
        参数按载荷方法名判而不按事件类型判：创建事件载荷写 `GetTask` 时，上游先按查询参数解析成功、
        再报方法与事件不符，而不是按发消息参数报未知键。
        """
        _require_json_rpc_envelope(payload)
        method = _payload_method(payload)
        request = None
        if method in _SEND_METHODS:
            request = _send_message_request(
                payload,
                message_id=envelope.message_id,
                tenant_id=envelope.tenant_id,
            )
        else:
            _check_task_params(payload, method, envelope.tenant_id)
        _require_event_method(payload, method, envelope.event_type)
        return request

    async def _send(
        self, envelope: BusEventEnvelope, payload: Mapping[str, Any], params: Any, task_id: str
    ) -> BridgeOutcome:
        """创建类事件：阻塞或流式发消息，**由载荷的方法名决定**。"""
        if str(payload.get("method") or "") == _STREAMING_METHOD:
            # **流式发消息至少要拉一帧**：一帧不拉时 handler 的执行体可能不会启动，
            # 而 Task 也就不会被推进——对外表现是「受理了但什么都没发生」。
            last: Any = None
            async for event in self._handler.on_message_send_stream(params, _call_context(envelope.tenant_id)):
                last = event
                # **只取首帧，不排空整条流**（`CL-cd11b7bf6398`／`:49`）。
                #
                # 排空意味着桥接要等到流结束才返回——而流的存在意义正是
                # 「结果分多次到达」，等它结束就等于把流式退化成阻塞调用，
                # 确认与投影也随之被拖到那时，与 `CL-212432c8c82b` 直接冲突。
                #
                # 上游同法：`RequestHandlerBusA2aBridge.java` 的 `send`，正文是
                # `BusDispatchResult.streaming(firstEvent(publisher))`。
                #
                # **首帧拉走之后不再拉**：执行体已因第一次拉取启动，
                # 这正是「受理即返回、执行异步继续」要的形态。
                break
            # **创建类流式也签发流引用**（`CL-b3f7b4e953ec`）：权威逐字「runtime Task 的
            # A2A SSE **可被订阅时**必须发布 STREAM_READY，并携带 taskId 和 streamRef」。
            # 首帧已经拉到，那条 SSE 此刻就可被订阅——正是权威说的那个时刻。
            #
            # 上游同法：`agent-runtime-ext-java` 的 `BusDispatchResult.streaming(...)`
            # 对创建类流式返回 `new BusDispatchResult(task.id(), null, task, true)`，
            # 末位那个 `true` 就是 `streamReady`。
            #
            # 不签的后果不是「少一个字段」：用例层的 `if bridge_outcome.stream_ref:`
            # 恒为假，整条 STREAM_READY 投影在创建类路径上零发布，
            # 而订阅方只能靠轮询去猜流什么时候能订阅。沿革见台账 NAR-0099。
            _created_id = _task_id_of(last, task_id)
            return BridgeOutcome(
                task_id=_created_id,
                created=True,
                stream_ref=self._references.issue(
                    tenant_id=envelope.tenant_id, task_id=_created_id
                ),
            )

        task = await self._handler.on_message_send(params, _call_context(envelope.tenant_id))
        resolved = _task_id_of(task, task_id)
        # **阻塞调用返回什么就带回什么**（上游 `admitAndProject`：`result.response() != null` 即 `projectResponse`，
        # 不判是否落定；载荷是 `sendMessage` 编出的整段 JSON-RPC 响应）。沿革见台账 NAR-0100。
        return BridgeOutcome(
            task_id=resolved, created=True,
            payload=(
                {A2A_RESPONSE_FIELD: send_message_response(_request_id_of(payload), task)}
                if task is not None else None
            ),
        )

    @staticmethod
    def _payload_of(envelope: BusEventEnvelope) -> Mapping[str, Any]:
        """解析载荷。没有可用载荷返回空映射（用例层已据此投 `PAYLOAD_EMPTY`）。

        **解析不成抛 `MalformedMessage`，照上游 `BusA2AJsonRpcSupport.parseRoot`**：
        不成 JSON（含重复键、`NaN` 这类非标准数值字面量——上游以开启重复键检测的 Jackson 解析，
        两者都报解析错误）给 -32700 `Parse error`，顶层不是对象给 -32600 `Invalid Request`，
        请求标识都取不到。用例层遇到解析不成的载荷会先调 `validate`，
        据此投 `PAYLOAD_INVALID` 并带错误响应。沿革见台账 NAR-0101。
        """
        if not envelope.has_usable_payload:
            return {}
        try:
            parsed = _strict_json(envelope.inline_payload)
        except (ValueError, TypeError, RecursionError) as exc:
            _logger.warning("控制面桥收到不可解析的载荷：消息=%s", envelope.message_id)
            raise MalformedMessage(
                f"载荷不是合法 JSON：{exc}", code=JSONRPC_PARSE_ERROR, rpc_message=_PARSE_ERROR_TEXT
            ) from exc
        if not isinstance(parsed, dict):
            raise MalformedMessage(
                f"载荷顶层不是 JSON object，实得 {type(parsed).__name__}",
                code=JSONRPC_INVALID_REQUEST, rpc_message=_INVALID_REQUEST_TEXT,
            )
        return parsed


#: JSON 嵌套深度上限（上游 Jackson `StreamReadConstraints` 的缺省值）：深度 1000 照常解析，
#: 1001 起报 -32700 `Parse error`。沿革见台账 NAR-0102。
_MAX_NESTING_DEPTH = 1000


def _require_nesting_within_limit(value: object) -> None:
    """对象与数组的嵌套深度不超过上限，超过抛 `ValueError`（按解析错误处置）。

    **逐层迭代地量，不递归**：递归量深度本身就会在极深的载荷上抛 `RecursionError`。极深的载荷在
    `json.loads` 里已抛 `RecursionError`，调用处同样按解析错误处置；不处置时它越过所有出口、
    逸出用例层，消息不确认、被反复重投。沿革见台账 NAR-0103。
    """
    pending: "list[tuple[object, int]]" = [(value, 1)]
    while pending:
        node, depth = pending.pop()
        if isinstance(node, dict):
            children: "list[object]" = list(node.values())
        elif isinstance(node, list):
            children = node
        else:
            continue
        if depth > _MAX_NESTING_DEPTH:
            raise ValueError(f"嵌套深度超过 {_MAX_NESTING_DEPTH}")
        pending.extend((child, depth + 1) for child in children)


def _strict_json(text: str) -> object:
    """照上游 `BusA2AJsonRpcSupport` 的严格解析：重复键与 `NaN` 类字面量不收，嵌套深度有上限。

    **只读首个 JSON 值，其后的内容不看**：上游 `STRICT_MAPPER.readTree` 用 Jackson 2 缺省配置，
    `FAIL_ON_TRAILING_TOKENS` 关闭（jackson-databind 2.21.5 下 `{"id":1} xyz`、
    `{"id":1}{}` 均照常解析出首个对象）。首个值是数值时其后须为空白或结尾、
    是 `true`／`false`／`null` 时其后不得紧跟标识符字符，否则 Jackson 报解析错误（`1]`、
    `truex` 报错，`true]` 照收）。沿革见台账 NAR-0104。
    """
    decoder = json.JSONDecoder(object_pairs_hook=_unique_keys, parse_constant=_reject_constant)
    parsed, end = decoder.raw_decode(text, len(text) - len(text.lstrip(_JSON_SPACE)))
    follower = text[end:end + 1]
    if follower and _glued(parsed, follower):
        raise ValueError(f"首个值之后紧跟 {follower!r}")
    _require_nesting_within_limit(parsed)
    return parsed


def _glued(value: object, follower: str) -> bool:
    """标量根之后紧跟的字符 Jackson 是否当解析错误：数值之后只许空白，字面量之后不许标识符字符。"""
    if value is None or isinstance(value, bool):
        return follower.isalnum() or follower in "_$"
    if isinstance(value, (int, float)):
        return follower not in _JSON_SPACE
    return False


#: JSON 空白（Jackson 与 Python `json` 同为空格、制表、回车、换行）。
_JSON_SPACE = " \t\r\n"


def _unique_keys(pairs: "list[tuple[str, object]]") -> "dict[str, object]":
    """JSON 对象不许重复键（上游 Jackson 开启 `STRICT_DUPLICATE_DETECTION`）。"""
    result: "dict[str, object]" = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"重复键 {key!r}")
        result[key] = value
    return result


def _reject_constant(name: str) -> float:
    """`NaN`／`Infinity` 不是标准 JSON 数值（上游 Jackson 默认不收）。"""
    raise ValueError(f"非标准数值字面量 {name}")


def _task_id_of(task: Any, fallback: str) -> str:
    """从标准入口的返回里取任务标识；取不到用预留的那个。

    **回落到预留标识是对的**：标准入口可能返回 `Message`（下游以消息直接答复、
    不产生 Task 生命周期），那是预期路径而非错误——上游同级详设把它列为
    「独立 Message 结果」。此时投影仍用预留的标识关联本次调用。
    """
    value = getattr(task, "id", None)
    return str(value) if value else fallback
