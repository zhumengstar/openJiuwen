# coding: utf-8

"""事件信封：runtime 中立的事件外层结构。

**它不规定总线的线上序列化格式**——适配层负责把线上契约映射成它
（权威 `Technical-AF/docs/develop/02-features/`CL-d99eb92a6b6e``：
「A2A JSON-RPC 只能作为载荷」，外层字段由本结构承载）。

## 校验顺序即语义

权威 `CL-7dfb2059624d` 逐字要求「消费事件时必须**先**按信封校验租户、目标、schema、
截止、载荷描述和 correlation，**再**进入 Task 控制面」。同一信封多处不合法时，先判出的那一处决定
对外的原因码，故 `parse_envelope` 的先后逐条照上游 `BusEnvelopeValidator.validate`：信封缺失 → 事件类型
→ 必填与超长 → 租户 → 目标 → 截止 → 前视 → 载荷二选一 → 载荷大小。

**不校验请求侧 `schemaVersion`**：上游请求信封 `AgentBusEventEnvelope` 没有这个字段（ISSUE-160 删了这一步），
权威 Feat-Func-017 同样写「该模型不构造或校验请求 `schemaVersion`」。上游同期删掉的 metadata 大小上限
（ISSUE-161）与 `payloadContentType` 校验（ISSUE-162）本侧同样不设，信封不读这三个字段。

**畸形输入一律抛 `EnvelopeInvalid`**：越过本函数的裸异常会被消费循环当成暂时故障退回重投，
同一条消息每次同样失败（上游确定性拒绝一律提交，`BrokerDeliveryLoop.tick`）。
"""
from __future__ import annotations

import decimal
import math
from dataclasses import dataclass
from typing import Any, Mapping, Optional

from agent_runtime.domain.bus.event_types import InboundEventType

#: 信封校验的拒绝原因，取值集合同上游 `BusEnvelopeValidator.validate` 的返回值（权威 Feat-Func-017 第 7.2.1 节
#: 错误表列的也是这几个），判定先后见模块文档。用例层把它原样作投影错误码与确认原因。
ENVELOPE_NULL = "ENVELOPE_NULL"
UNSUPPORTED_EVENT_TYPE = "UNSUPPORTED_EVENT_TYPE"
INVALID_ENVELOPE = "INVALID_ENVELOPE"
TENANT_SCOPE_VIOLATION = "TENANT_SCOPE_VIOLATION"
TARGET_MISMATCH = "TARGET_MISMATCH"
DEADLINE_EXCEEDED = "DEADLINE_EXCEEDED"
PAYLOAD_REFERENCE_INVALID = "PAYLOAD_REFERENCE_INVALID"
PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE"

#: 三个上限，逐字照上游 `BusEnvelopeValidator`（待修清单 N104）：关联字段至多 1024 个字符（Java `String.length`，
#: 即 UTF-16 码元数）；内联载荷至多 65536 字节（UTF-8）；截止时刻至多在当前时刻之后 86400 秒。
MAX_FIELD_CHARS = 1024
DEFAULT_MAX_INLINE_PAYLOAD_BYTES = 65_536
DEFAULT_MAX_DEADLINE_AHEAD_S = 86_400.0


class EnvelopeInvalid(ValueError):
    """信封校验不通过。

    字段 reason：**拒绝原因码**，取上面几个常量之一。不对一切信封非法投同一个码：
    那样的码不在权威错误表里，而权威同节规则 4 不许新造对外错误码。
    **原因码定在抛出点而不是靠解析错误文案**：按文案判会在改一句提示语时静默失效。

    属性 tenant_scope_violation：**这一类是不是「租户越界」**，由原因码派生。
    调用方据它决定要不要发拒绝投影——往越界事件里那个租户发投影
    本身就是一次跨租户写（`CL-080a2ff2b87f`）。沿革见台账 NAR-0633。
    """

    def __init__(self, message: str, *, reason: str) -> None:
        super().__init__(message)
        self.reason = reason

    @property
    def tenant_scope_violation(self) -> bool:
        return self.reason == TENANT_SCOPE_VIOLATION


@dataclass(frozen=True)
class BusEventEnvelope:
    """一条入站事件的中立结构。

    **不可变**：每请求独立、不共享可变状态（根设计 §9.2 的横切并发不变量）。
    """

    event_type: InboundEventType
    message_id: str
    tenant_id: str
    source_service_id: str
    target_service_id: str
    correlation_id: str
    trace_id: str
    deadline: float
    idempotency_key: str = ""
    inline_payload: str = ""
    payload_ref: str = ""
    #: 路由句柄。**只用于目标核验与审计，不解析为公开物理端点**（`CL-d99eb92a6b6e`）。
    route_handle: str = ""

    @property
    def has_usable_payload(self) -> bool:
        """本事件带得出可用载荷吗。

        **仅有引用时为假**：引用协议尚未定义，把引用串当 A2A JSON 解析会产出
        无法诊断的解析错误。此时确定性返回空载荷、投射 `*_FAILED`
        （详设 §2.2）——它是**确定失败**，不是信封非法，两者的投影族不同。
        """
        return bool(self.inline_payload)


#: Java `Character.isWhitespace` 不算空白、而 Python `str.isspace` 算空白的字符：不换行空格三个与 U+0085。
_NOT_JAVA_WHITESPACE = frozenset("\u00a0\u2007\u202f\u0085")


def is_java_blank(value: str) -> bool:
    """照 Java `String.isBlank`：空串或全由 `Character.isWhitespace` 字符组成。

    总线载荷里哪些值「算没带」由上游 Java 以 `isBlank` 判（方法名、租户、角色、任务标识、
    续接标识），用例层与控制面桥两处都要用同一判法——各写一份时两处对同一个值可能给出
    相反结论，核过的标识与送进标准入口的就是两个。沿革见台账 NAR-0634。
    """
    return all(ch.isspace() and ch not in _NOT_JAVA_WHITESPACE for ch in value)


def request_id_of(payload: Mapping[str, Any]) -> "str | int | float | None":
    """载荷顶层的 JSON-RPC 请求标识；取不到时为 `None`。

    照上游 `BusA2AJsonRpcSupport.originalId`：字符串与数值算标识，缺省、`null`、布尔、对象与数组都算取不到
    （Python 的布尔是整数的子类，须单独排除）。用例层在预留时记下它（上游 `Admission.requestId`），
    状态投影据它回填错误响应与终态帧里的请求标识。
    """
    request_id = payload.get("id")
    if isinstance(request_id, bool) or not isinstance(request_id, (str, int, float)):
        return None
    return request_id


def _java_length(value: str) -> int:
    """Java `String.length()`：UTF-16 码元数（基本平面之外的字符算两个，孤立代理字符算一个）。

    孤立代理字符由 JSON 的 `\\ud800` 这类转义原样产出，严格编码会抛 `UnicodeEncodeError`，
    越过信封校验，消息不确认、反复重投。
    """
    return len(value.encode("utf-16-le", errors="surrogatepass")) // 2


#: 缺失时的说明，未列的写「信封缺 <字段>」。
_MISSING = {"tenantId": "信封缺租户标识——它是后续每一次读写的隔离维度"}


def _require_field(raw: Mapping[str, Any], key: str, missing: str) -> str:
    """必填关联字段：缺失或空白、超过 1024 个字符都归 `INVALID_ENVELOPE`（上游 `hasMissingRequiredField`
    与 `hasOversizedField` 同一分支）。"""
    value = _text(raw, key)
    if is_java_blank(value):
        raise EnvelopeInvalid(missing, reason=INVALID_ENVELOPE)
    if _java_length(value) > MAX_FIELD_CHARS:
        raise EnvelopeInvalid(f"信封字段 {key} 超过 {MAX_FIELD_CHARS} 个字符", reason=INVALID_ENVELOPE)
    return value


def _text(raw: Mapping[str, Any], key: str) -> str:
    """字段原值（缺失为空串）。

    **不修剪**：上游信封字段原样使用——租户、目标按原值比对，标识按原值带进投影；
    「算没带」只按 Java `isBlank` 判（`_require_field`）。先修剪会把首尾带空白的租户判成
    本租户、把只含不换行空格的字段判成缺失。沿革见台账 NAR-0635。
    """
    return envelope_text(raw.get(key), strict=True)


def envelope_text(value: object, *, strict: bool = False) -> str:
    """信封字段值的文本，缺失（`None`）为空串。**总线链路上信封字段转文本一律走这里**（消费循环、本模块、消费用例）。

    与 `str` 只差在 `str` 抛 `ValueError` 时：
    - 超过 CPython 整数转串上限（4300 位）的整数照 Java 原样转成十进制文本（上游 Jackson 把数字强转成 `String` 字段、
      `BigInteger.toString` 不设上限），之后照常走长度上限、事件类型与租户比对，确认键也是原文；
    - 其余转不成文本的值（容器里嵌着这种整数）没有对应的 Java 文本：`strict`（信封解析）归 `INVALID_ENVELOPE`；
      不 `strict`（解析之外的确认、日志、拒绝投影）取空串、按没带算——**不造占位文本**，占位会被当成合法标识受理，
      不同消息撞成同一个幂等键（全量检视 2026-10-28 实测）。
    不这样做时裸 `ValueError` 越过确认、被当暂时故障退回重投（TC-017-120）。
    """
    if value is None:
        return ""
    try:
        return str(value)
    except ValueError as exc:
        if isinstance(value, int):
            return format(decimal.Decimal(value), "f")
        if strict:
            raise EnvelopeInvalid(f"信封字段值转不成文本：{type(value).__name__}", reason=INVALID_ENVELOPE) from exc
        return ""


def _deadline(raw: Any, *, now: float, max_ahead_s: float) -> float:
    """截止时刻：缺失或不晚于当前为 `DEADLINE_EXCEEDED`，晚于前视上限为 `INVALID_ENVELOPE`（上游同两支）。

    非时刻值归 `INVALID_ENVELOPE`：上游截止时刻是毫秒整数解成的 `Instant`，没有这类输入。
    非数与任何时刻比较都为假，不拦会同时漏过两支；超出浮点范围的整数 `float()` 抛 `OverflowError`。
    信息里只写取值的类型、不写原值：超过 4300 位的整数连字符串表示都会抛（Python 的整数位数上限）。
    """
    if raw is None:
        raise EnvelopeInvalid("信封缺 deadline", reason=DEADLINE_EXCEEDED)
    try:
        deadline = float(raw)
    except (TypeError, ValueError, OverflowError) as exc:
        raise EnvelopeInvalid(f"deadline 不是时刻值：{type(raw).__name__}", reason=INVALID_ENVELOPE) from exc
    if math.isnan(deadline):
        raise EnvelopeInvalid(f"deadline 不是时刻值：{type(raw).__name__}", reason=INVALID_ENVELOPE)
    if deadline <= now:
        raise EnvelopeInvalid(f"事件截止时刻已过（{deadline} <= {now}）", reason=DEADLINE_EXCEEDED)
    # 前视过远防无限占资源（上游 `deadline.isAfter(now.plusSeconds(maxDeadlineAheadSeconds))`，待修清单 N104）。
    if deadline > now + max_ahead_s:
        raise EnvelopeInvalid(
            f"事件截止时刻超出前视上限（{deadline} > {now} + {max_ahead_s}）", reason=INVALID_ENVELOPE
        )
    return deadline


def parse_envelope(
    raw: Mapping[str, Any],
    *,
    now: float,
    service_id: str,
    tenant_id: Optional[str] = None,
    max_inline_payload_bytes: int = DEFAULT_MAX_INLINE_PAYLOAD_BYTES,
    max_deadline_ahead_s: float = DEFAULT_MAX_DEADLINE_AHEAD_S,
) -> BusEventEnvelope:
    """把线上映射解析成中立信封，按模块文档所述的先后校验。

    参数 service_id：本 runtime 的服务身份，必传。空白即任何目标都不符（上游 `blank(targetServiceId)`）。

    参数 tenant_id：本 runtime 的租户。传了空白即任何租户都拒收（上游 `blank(tenantId)`，待修清单 N121）；
    不传（`None`）才跳过，只供判据单测其余校验。

    参数 now：当前时刻。**由调用方给，不在这里读时钟**——领域层读时钟会让
    判据无法构造「截止刚好过期」这类边界。
    """
    # 上游 `envelope == null`。端口约定给映射，这里兜住约定外的输入，免得 `.get` 抛裸异常。
    if not isinstance(raw, Mapping):
        raise EnvelopeInvalid(f"信封不是映射：{type(raw).__name__}", reason=ENVELOPE_NULL)

    event_type_raw = _text(raw, "eventType")
    try:
        event_type = InboundEventType(event_type_raw)
    except ValueError as exc:
        raise EnvelopeInvalid(
            f"事件类型 {event_type_raw!r} 不在受支持的六类之内", reason=UNSUPPORTED_EVENT_TYPE
        ) from exc

    # 必填关联字段，逐个照上游 `requiredFields` 的次序；幂等键与其余关联字段同档必填（`CL-1497315dc055`／`:129`）。
    # **不只创建类需要幂等键**：控制类缺键则查不到那次创建的准入记录，投影族只能按当前事件猜。
    for field in (
        "messageId", "tenantId", "sourceServiceId", "targetServiceId", "correlationId", "traceId", "idempotencyKey",
    ):
        _require_field(raw, field, _MISSING.get(field, f"信封缺 {field}"))

    # **必须是本 runtime 的租户**（`CL-080a2ff2b87f`「tenant 不匹配：runtime 必须拒绝消费」）。
    # 只判非空是不够的：任何租户的事件投进本队列都会被消费、建出 Task，而对外表现是「一切正常」。
    envelope_tenant = _text(raw, "tenantId")
    if tenant_id is not None and (is_java_blank(tenant_id) or envelope_tenant != tenant_id):
        raise EnvelopeInvalid(
            f"事件租户 {envelope_tenant!r} 不是本 runtime 的租户（{tenant_id!r}）",
            reason=TENANT_SCOPE_VIOLATION,
        )

    # 目标匹配本 runtime。不匹配即拒，不是「转发给别人」。
    target = _text(raw, "targetServiceId")
    if is_java_blank(service_id) or target != service_id:
        raise EnvelopeInvalid(
            f"事件目标 {target!r} 不是本 runtime（{service_id!r}）", reason=TARGET_MISMATCH
        )

    deadline = _deadline(raw.get("deadline"), now=now, max_ahead_s=max_deadline_ahead_s)

    # 载荷二选一。同时存在或同时缺失均拒。
    #
    # **内联载荷按有没有带判、原样保留，不修剪**：上游 `BusEnvelopeValidator.validate` 以
    # `inlinePayload == null` 判缺失，载荷原样交桥解析——空串带了但为空，投 `PAYLOAD_EMPTY`；
    # 只有空白的交 `BusA2AJsonRpcSupport.parseRoot`，报 -32700 `Parse error`。先修剪会把
    # 只有空白的载荷当成没带。引用照上游按 `isBlank` 判。沿革见台账 NAR-0636。
    inline_raw = raw.get("inlinePayload")
    inline = envelope_text(inline_raw, strict=True)
    ref = _text(raw, "payloadRef")
    ref = "" if is_java_blank(ref) else ref
    if (inline_raw is not None) == bool(ref):
        raise EnvelopeInvalid(
            "内联载荷与载荷引用须二选一（同时存在或同时缺失均不合法）",
            reason=PAYLOAD_REFERENCE_INVALID,
        )
    # 内联载荷按 UTF-8 字节数限长（上游 `inlinePayload().length > maxInlinePayloadBytes`，待修清单 N104）。
    if inline_raw is not None and len(inline.encode("utf-8", errors="replace")) > max_inline_payload_bytes:
        raise EnvelopeInvalid(
            f"内联载荷超过 {max_inline_payload_bytes} 字节", reason=PAYLOAD_TOO_LARGE
        )

    return BusEventEnvelope(
        event_type=event_type,
        message_id=_text(raw, "messageId"),
        tenant_id=envelope_tenant,
        source_service_id=_text(raw, "sourceServiceId"),
        target_service_id=target,
        correlation_id=_text(raw, "correlationId"),
        trace_id=_text(raw, "traceId"),
        deadline=deadline,
        idempotency_key=_text(raw, "idempotencyKey"),
        inline_payload=inline,
        payload_ref=ref,
        route_handle=_text(raw, "routeHandle"),
    )
