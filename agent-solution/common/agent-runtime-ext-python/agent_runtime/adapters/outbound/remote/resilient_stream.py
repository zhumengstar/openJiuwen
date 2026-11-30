# coding: utf-8

"""断流降级（Feat-Func-004b §7.4）。

## 它解决什么

远端流在执行中断开时，**不直接判失败**——存量的既有行为是重订阅回捞。
直接判失败会把可恢复的中断变成不可恢复的失败，而远端那边任务其实已经在跑或已完成。

## 三级顺序，不可调换

| 级 | 动作 | 拿到结果就返回 |
|---|---|---|
| 一 | **重订阅**已受理的远端任务，至多三次 | 是 |
| 二 | 按远端任务标识**查询**终态 | 是 |
| 三 | 抛出 | —— |

**任何一级拿到结果即返回**。三级全部无果才判失败——这是「断流不是失败」这条
（§8.4）的实现面。

三级降级之前还有一步**首投重发**，它不属于断流降级，见下面「唯一的例外」一节。

## 重试的对象是订阅，不是发起（§7.4.1）

断流后**不重新发起调用**。远端已经受理并在跑，再发一次请求它无从知道这是同一次
调用的续接，只能当新调用受理——于是同一份工作跑两遍，两份结果都回来，
调用方看到重复内容。订阅是「接着看已经在跑的那个」，正是断流要恢复的语义。

**这一条同时兜住了「已产出的块不重发」（§7.4.4）**：订阅返回的是远端自订阅时刻起的
后续事件，已推送过的不在其中。故本件不做块级去重、不记内容指纹——本地去重要回答
「内容相同的两个块是远端真重复还是重连副作用」，那个问题在本层无解。

## 唯一的例外：首投未获应答的传输故障，照上游重发

上游 Java 核心 `A2ARemoteAgentClient.submitInvocation` 对**发送本身**的失败重发：
`isRetryableTransportFailure` 判为瞬时传输故障（远端回 5xx，或网络层故障含读超时）时，
按 `retryBackoffBaseMillis`（200 毫秒）逐次翻倍退避，至多重发 `MAX_RETRY_ATTEMPTS`（3）次，
共至多投递 4 次；每次原样发同一份请求参数（同一个消息标识、同样的片段）。
4xx、参数与 JSON 错误、远端业务失败一律不重发；**发送返回之后**经事件回调浮出的失败
也从不进这条路——那时远端已经受理，重发会让它跑两遍。

本件的对应判定是「远端**尚未受理**这一次投递，且失败属可重发传输故障」
（`is_retryable_first_delivery_failure`）。两个条件缺一不可：

- 受理由客户端判（`RemoteAgentClient.delivery_acknowledged`）：回过事件（哪怕只是不产结果块的
  任务对象或进行中状态），或已回 2xx、事件流已建立（首个事件前断开也算）。受理之后的中断
  照旧走下面的三级降级，不重发——对应上游「流建立之后经回调浮出的失败不重发」；
- 没回过事件但失败不属传输故障（4xx、协议库未挂传输层原因的业务错误、
  流解析失败、本仓的 `RemoteProtocolError`），远端给的是明确拒绝，重发多少次都一样。

重发耗尽后直接判 `REMOTE_UNAVAILABLE`，不再进三级降级——上游耗尽即令本次调用失败。
文案带上最后一次失败的 HTTP 状态码（上游回灌的是异常原文，其判据断言含 `HTTP 500`）；
**不带协议库异常原文**：那段原文逐字含远端完整地址，而错误文案会回灌给本地智能体、
进而出现在对外输出里。

## 远端没受理这次投递、或无远端标识，不降级（§7.4.2）

首投重发之后，尚未拿到远端任务标识就断流的直接判失败：没有标识可订阅、可查询，
剩下的恢复动作只有重发，而对已受理或明确拒绝的调用重发正是上面排除的那条路。

**远端没受理这次投递时同样直接判失败，不看标识在不在**：进降级的前提与首投重发用同一个信号
（远端回过事件，或已回 2xx 建立了事件流），缺它即判失败。续轮在投递之前就预置了远端任务标识，
那是远端**等输入的原任务**，不是这次投递被受理后在跑的任务：续轮首投被明确拒绝（4xx 含 429，
或协议库未挂传输层原因的业务错误）时，若凭这个标识进降级，对原任务重订阅会一直挂着（它在等输入、
一个事件也不发）直到调用超时，最后报成超时、还会对原任务发取消。上游对这类失败当场令本次调用失败
（`A2ARemoteAgentClient.submitInvocation`：不重发，客户端没有订阅、查终态、取消这条路）。
对外文案与首轮同一情形相同。

## 为什么单独一件而不是塞进传输件

传输件是纯传输：给它请求、它产流。降级需要判断「断在哪一步」「远端标识拿到没有」
「退避到第几档」——那是编排语义。混进传输件后，它的输出就不再由入参唯一决定，
南向差分也就不成立了（§2.3.1 分层）。

本件包在传输件之外：入参是「发起产流」「重订阅产流」「查询终态」三个可调用，
产出仍是结果块流。
"""
from __future__ import annotations

import asyncio
import logging
import re
from typing import Any, AsyncIterator, Callable, Literal, Optional

import httpx
from a2a.client.errors import A2AClientError
from a2a.types import InvalidParamsError, TaskNotFoundError, UnsupportedOperationError
from a2a.utils.errors import A2AError

from agent_runtime.adapters.outbound.remote.agent_event_rail import RemoteProtocolError
from agent_runtime.domain.interrupt_anchor import is_blank_text
from agent_runtime.domain.remote.delegation import CATEGORY_PROTOCOL_ERROR, CATEGORY_RATE_LIMITED
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.outbound_security import (
    OutboundSecurityError,
    outbound_security_reason_text,
    safe_message,
    tls_failure_note,
)

_logger = logging.getLogger(__name__)

#: 已识别为握手期 TLS 失败的固定提示（详设 §4.6.1；不含主机名、不含目标标识）。
_TLS_HINT_RECOGNIZED = "TLS 握手失败，请核对证书、客户端证书与协议范围"

#: 未识别（读错误/写错误/HTTP 层协议错误，带目标 TLS 目标）的固定提示。
_TLS_HINT_UNRECOGNIZED = "本目标启用了目标 TLS，若持续出现请核对证书与协议范围"

#: 重订阅次数上限。存量冻结断言：耗尽时重订阅调用次数为 3
#: （`test_drive_sub_agent.py` 的 `subscribe_calls == 3`）。
DEFAULT_MAX_RESUBSCRIBES = 3

#: 退避基数。第 n 次重订阅前等 `BASE ** n` 秒 → `[2, 4, 8]`
#: （存量冻结断言 `test_drive_sub_agent.py` 的 `sleeps == [2, 4, 8]`）。
#: **不是固定值**——固定退避会在远端持续不可用时形成密集重试（§7.4.3）。
BACKOFF_BASE_S = 2


def backoff_delay_s(attempt: int) -> int:
    """第 `attempt` 次重订阅前的退避秒数（`attempt` 从 1 起）。

    存量是 `2 ** retry_count`，取值序列 `[2, 4, 8]`。
    """
    return BACKOFF_BASE_S ** max(1, attempt)


#: 首投重发次数上限：首投之外至多再发 3 次，共至多 4 次
#: （上游 `A2ARemoteAgentClient.MAX_RETRY_ATTEMPTS = 3`，其判据断言远端收到 4 次请求）。
MAX_FIRST_DELIVERY_RETRIES = 3

#: 首投重发的退避基数（秒），第 n 次重发前等 `基数 × 2^(n-1)` → `[0.2, 0.4, 0.8]`
#: （上游 `retryBackoffBaseMillis = 200L`，`awaitRetryBackoff` 左移 `attempt - 1` 位）。
#: **是模块常量不是配置项**：上游这个值是私有字段、没有配置入口，只在判据里经反射缩小。
FIRST_DELIVERY_BACKOFF_BASE_S = 0.2


def first_delivery_backoff_s(attempt: int) -> float:
    """第 `attempt` 次首投重发前的退避秒数（`attempt` 从 1 起）。

    **调用时才读基数**，判据可以把它调小而不改退避形状。
    """
    return FIRST_DELIVERY_BACKOFF_BASE_S * (2 ** (max(1, attempt) - 1))


def is_retryable_first_delivery_failure(exc: BaseException) -> bool:
    """首投失败是否属可重发的瞬时传输故障（上游 `isRetryableTransportFailure` 的对应物）。

    上游按协议库异常类型分：`A2AClientHTTPError` 且状态码 ≥ 500，或 `A2AClientException`
    （网络与连接故障，含读超时）为真，其余一律为假。本仓用的 a2a-sdk 把这些故障统一包成
    `A2AClientError`（超时是其子类 `A2AClientTimeoutError`），并用 `raise ... from e`
    挂上 httpx 的原始异常——故按 `__cause__` 分：

    - `httpx.HTTPStatusError`：状态码 ≥ 500 为真，4xx 为假；
    - `httpx.TransportError`（连接、读写、超时、HTTP 层协议故障）为真；
    - 其余原因（SSE 解析错误、JSON 解码错误）与无原因（协议库直接构造的业务错误）为假。

    **本仓的 `RemoteProtocolError` 与 `httpx.RemoteProtocolError` 同名不同物**：前者是下游
    帧不合契约，本函数不会见到它（调用方先行原样抛出）；后者是 HTTP 连接层故障，属传输故障。
    """
    if not isinstance(exc, A2AClientError):
        return False
    cause = exc.__cause__
    if isinstance(cause, httpx.HTTPStatusError):
        return cause.response.status_code >= 500
    return isinstance(cause, httpx.TransportError)


def _failure_detail(exc: BaseException) -> str:
    """对外文案里的失败要点：HTTP 状态码或传输故障类名，**不含异常原文**（原文带远端地址）。

    TLS 失败注记（详设 §4.6.1，提示位置两种、不可合并——测试逐字钉）：
    - 已识别：括号内详情不变，固定提示在整句之后（T53：`…仍不可达（ConnectError）TLS 握手失败…`）；
    - 未识别：括号内类名之后追加（T88/T58：`（ReadError，本目标启用了目标 TLS…）`）。
    """
    cause = exc.__cause__
    if isinstance(cause, httpx.HTTPStatusError):
        return f"HTTP {cause.response.status_code}"
    detail = type(cause).__name__ if cause is not None else type(exc).__name__
    if tls_failure_note(exc) is False:
        detail = f"{detail}，{_TLS_HINT_UNRECOGNIZED}"
    return detail


def tls_failure_suffix(exc: BaseException) -> str:
    """已识别注记在整句之后（右括号外）的固定提示；无注记或未识别为空串。"""
    if tls_failure_note(exc) is True:
        return f"{_TLS_HINT_RECOGNIZED}"
    return ""


def _ose_match_text(exc: BaseException) -> str:
    """`OutboundSecurityError` 归类的匹配文本（详设 043b §4.6.1）。

    取原异常（`__cause__`）的原文，照上游 `safeMessage`（原文空白取类名，`RemoteProtocolError`
    这类类名会因此命中 `protocol` 归协议错误，与上游同）；无原异常时取自身原因句。目标标识不进匹配。
    沿革见台账 NAR-0385。
    """
    cause = exc.__cause__
    if cause is None or cause is exc:
        return outbound_security_reason_text(exc) or ""
    return safe_message(cause)


def is_rate_limited(exc: BaseException) -> bool:
    """远端是否以限流拒收，照上游 `RemoteInvocationBatchMapper.isRateLimited`。

    **有 HTTP 状态就只看状态码是不是 429**：上游的消息固定为「Request failed with HTTP <状态码>」，
    本侧协议库与 httpx 的异常文本却带远端完整地址，按文本匹配会把地址里的 429 误当限流。取不到
    HTTP 状态时才照上游按文本匹配 `429`、`rate limit`、`too many requests`，文本取远端原文
    （`_remote_text`：去掉协议库前缀「JSON-RPC Error <码>: 」、抹掉地址），否则前缀里的错误码 429
    会被当成限流。

    **`429` 只认独立的一段**（前后都不是字母或数字）：本侧异常文本还带任务标识、耗时等数字。
    **只看这一个异常自己的原文**（待修清单 N49）：上游 `applyOutcome` 先 `unwrap` 两层包装再取
    `safeMessage`；协议库包装传输故障时已把原因文本写进自己的消息（`handle_http_exceptions`）。

    **`OutboundSecurityError` 的唯一例外**（详设 §4.6.1）：匹配读原异常（`__cause__`）的原文，
    与上游 `safeMessage(cause)` 相同，无原异常时取自身原因句（`outbound_security_reason_text`）；
    目标标识不进匹配（T37/T87 负照），原异常原文本身含这些字样时照上游归类（详设 §13 已登记）。
    这条路径照上游用裸 `contains`，不继承独立段 `429` 规则——那条规则是防本侧地址误判的本地偏离，
    令牌服务异常原文的误判风险与上游相同。原异常原文同时是展示文案（T42）。沿革见台账 NAR-0386。
    """
    reason = outbound_security_reason_text(exc)
    if reason is not None:
        # 照上游裸 contains（详设 §4.6.1，2026-10-21 裁定）：不继承非 OSE 路径的独立段 429。
        text = _ose_match_text(exc).lower()
        return "429" in text or "rate limit" in text or "too many requests" in text
    else:
        cause = exc.__cause__
        if isinstance(cause, httpx.HTTPStatusError):
            return cause.response.status_code == 429
        text = _remote_text(exc).lower()
    return bool(_STANDALONE_429.search(text)) or "rate limit" in text or "too many requests" in text


def is_protocol_failure(exc: BaseException) -> bool:
    """失败是不是协议类错误，照上游 `RemoteInvocationBatchMapper.isProtocolFailure`。

    远端原文含 `json-rpc`、`jsonrpc`、`protocol`、`malformed`、`parse error` 任一即是。
    只看去掉协议库前缀「JSON-RPC Error <码>: 」后的远端原文，否则远端自定义错误码
    （如 -32000「Server busy」）一律被判成协议错误。有 HTTP 状态时不判协议错误（上游 HTTP 失败
    只归限流或不可用，理由同 `is_rate_limited`）。`OutboundSecurityError` 的例外同
    `is_rate_limited`（详设 §4.6.1）。沿革见台账 NAR-0388。
    """
    reason = outbound_security_reason_text(exc)
    if reason is not None:
        text = _ose_match_text(exc).lower()
        return any(
            word in text for word in ("json-rpc", "jsonrpc", "protocol", "malformed", "parse error")
        )
    else:
        if isinstance(exc.__cause__, httpx.HTTPStatusError):
            return False
        text = _remote_text(exc).lower()
    return any(word in text for word in ("json-rpc", "jsonrpc", "protocol", "malformed", "parse error"))


def _remote_text(exc: BaseException) -> str:
    """失败里远端或协议库给的原文：去掉协议库加的「JSON-RPC Error <码>: 」前缀，抹掉地址；全空白时为空串。

    非空白原文不去首尾空白，照上游 `safeMessage`（待修清单 N49）；空白时另取类名见
    `_rejection_detail`。沿革见台账 NAR-0389。
    """
    text = _scrub_addresses(_SDK_JSONRPC_PREFIX.sub("", str(exc), count=1))
    # 空白照 `safeMessage` 的 `isBlank` 判（`is_blank_text`，待修清单 N136）。
    return "" if is_blank_text(text) else text


def _scrub_addresses(text: str) -> str:
    """抹掉文本里的地址：「for url '…'」一段整段去掉，其余「协议://…」形式的地址换成占位。

    回灌与快照里的文案不得带远端地址（本模块对外文案的约定，判据
    `test_first_delivery_transport_resend`），而地址不止出现在 httpx 的「for url」一段。
    沿革见台账 NAR-0390。
    """
    return _ANY_URL.sub("<address>", _URL_CLAUSE.sub("", text))


def _rejection_detail(exc: BaseException) -> str:
    """明确拒收时回灌文案里的原因：有 HTTP 状态就是「HTTP <状态码>」，否则取失败原文（去掉地址段），
    原文为空取类名——上游 `safeMessage(cause)`：消息为空白时取类的简单名。

    `OutboundSecurityError` 直接取 `str(异常)`、**先于 `__cause__` 判断**（地址按模块惯例抹掉）：
    扩展透传 `httpx.HTTPStatusError`（令牌服务回 429/503）时，若先查 `__cause__`，文案会变成
    「HTTP 429」，把令牌服务的状态码冒充成远端智能体的状态（T87）。已识别 TLS 注记在现行详情之后
    追加固定提示（括号内），现行详情里的原文保留（照上游不过滤）。
    """
    if isinstance(exc, OutboundSecurityError):
        return _scrub_addresses(str(exc))
    cause = exc.__cause__
    if isinstance(cause, httpx.HTTPStatusError):
        detail = f"HTTP {cause.response.status_code}"
    else:
        detail = _remote_text(exc) or type(exc).__name__
    if tls_failure_note(exc) is True:
        detail = f"{detail}，{_TLS_HINT_RECOGNIZED}"
    return detail


#: httpx 异常文本里带远端地址的那一段（「for url 'https://…'」），判限流前去掉。
_URL_CLAUSE = re.compile(r"for url '[^']*'", re.IGNORECASE)

#: 其余位置出现的「协议://…」形式的地址。
_ANY_URL = re.compile(r"\b[a-z][a-z0-9+.-]*://[^\s'\")]+", re.IGNORECASE)

#: Python 协议库给未映射的 JSON-RPC 错误码加的前缀（`_create_jsonrpc_error`）。
_SDK_JSONRPC_PREFIX = re.compile(r"^JSON-RPC Error -?\d+: ")

#: 文本里独立的 `429`：前后都不是数字，也不是十六进制标识的一段（字母数字相连即视为标识的一部分）。
_STANDALONE_429 = re.compile(r"(?<![0-9a-z])429(?![0-9a-z])")


#: 远端在流内给出的错误帧的 `kind`。调用编排件据它区分「远端自己说了失败」与「降级无果的不可达」：
#: 后者向远端发取消收掉孤儿任务，前者远端已自行收束，不发（上游流内错误同样不向远端发取消）。
#: 取值与版本化适配件对远端自报错误的标记同一个词（`adapters/outbound/versatile/handler.py`）。
REMOTE_REPORTED_KIND = "remote"


def _is_remote_reported_error(failure: Optional[BaseException]) -> bool:
    """受理之后的失败是不是远端在流里给出的错误，而不是连接断了。

    协议库把流里的 JSON-RPC 错误帧直接构造成异常抛出（`_create_jsonrpc_error`：已知错误码为具名的
    `A2AError` 子类，未知的为 `A2AClientError`），**不挂原因**；传输层故障则由 `handle_http_exceptions` 包成
    `A2AClientError` 并挂上 httpx 的原始异常。具名子类不是 `A2AClientError`，故按基类 `A2AError` 判；
    重订阅一级用同一个判法（待修清单 N79）。
    """
    return isinstance(failure, A2AError) and failure.__cause__ is None


#: 远端给出明确失败的场合（`_classified_failure` 的参数 occasion）。
FailureOccasion = Literal["delivery", "stream", "query"]

#: 各场合下「不可用」一支的文案前缀。
_UNAVAILABLE_PREFIX: dict[str, str] = {
    "delivery": "远端拒收本次投递",
    "stream": "远端在流内返回错误",
    "query": "远端查询终态时返回错误",
}


def _classified_failure(failure: Optional[BaseException], *, occasion: FailureOccasion) -> QueryChunk:
    """远端给出的明确失败 → 错误帧，照上游 `RemoteInvocationBatchMapper.applyOutcome` 的三支归类。

    限流（`isRateLimited`）归 `REMOTE_RATE_LIMITED`；原文含协议类字样（`isProtocolFailure`）归
    `REMOTE_PROTOCOL_ERROR`；其余归 `REMOTE_UNAVAILABLE`。文案带出原因：HTTP 状态码，或远端与协议库
    给的原文（上游 `safeMessage(cause)`），原文为空时取类名。

    参数 occasion（待修清单 N91）决定文案前缀与是否算远端已受理：``"delivery"`` 为首投或续轮投递被
    明确拒绝、远端未受理（「拒收本次投递」）；``"stream"`` 为受理后在首流或订阅流里回了错误
    （「在流内返回错误」）；``"query"`` 为断流后查终态时远端回了错误（「查询终态时返回错误」）。
    后两种帧带 `REMOTE_REPORTED_KIND`，调用编排件据它不向远端发取消。沿革见台账 NAR-0391。
    """
    accepted = occasion != "delivery"
    kind = REMOTE_REPORTED_KIND if accepted else ""
    detail = _rejection_detail(failure) if failure is not None else "未知原因"
    if failure is not None and is_rate_limited(failure):
        # 远端限流单独归类，不并入「不可用」：父智能体据此分辨该退避重试还是换路。
        # 沿革见台账 NAR-0392。
        text = f"远端限流（{detail}）" if accepted else f"远端限流，拒收本次投递（{detail}）"
        return QueryChunk.of_error(text, code=CATEGORY_RATE_LIMITED, kind=kind)
    if failure is not None and is_protocol_failure(failure):
        return QueryChunk.of_error(f"远端响应不合协议（{detail}）", code=CATEGORY_PROTOCOL_ERROR, kind=kind)
    return QueryChunk.of_error(f"{_UNAVAILABLE_PREFIX[occasion]}（{detail}）", code="REMOTE_UNAVAILABLE", kind=kind)


async def stream_with_fallback(
    open_stream: Callable[[], AsyncIterator[QueryChunk]],
    *,
    resubscribe: Optional[Callable[[str], AsyncIterator[QueryChunk]]] = None,
    fetch_final: Optional[Callable[[str], Any]] = None,
    remote_task_id_of: Callable[[], str],
    delivery_acknowledged: Optional[Callable[[], bool]] = None,
    max_resubscribes: int = DEFAULT_MAX_RESUBSCRIBES,
    sleep: Callable[[float], Any] = asyncio.sleep,
) -> AsyncIterator[QueryChunk]:
    """按三级降级消费远端流。

    参数 open_stream：发起一次调用并产流。**只在首投重发时再调用**——远端尚未受理这次投递、
        且失败属可重发传输故障（模块文档「唯一的例外」一节）；
        每次调用必须原样发同一份请求。降级路径一律不重发（§7.4.1）。
    参数 delivery_acknowledged：远端是否已受理最近一次投递（回过任何事件，或已回 2xx 建立了
        事件流）。首投能否重发、断流后能否进降级都据它判。不传时以「是否已知远端任务标识」近似——
        那会把续轮预置的标识也当成已受理，续轮首投失败于是不重发、而是进降级。
    参数 resubscribe：按远端任务标识重订阅；不支持时传 None 或让它抛
        `UnsupportedOperationError` 一类——**不支持不是失败**，直接落到查询级。
    参数 fetch_final：按远端任务标识查询终态，返回结果块或 None。
    参数 remote_task_id_of：取当前已捕获的远端任务标识；未捕获到时返回空串。
        **每次调用都重新取**——标识往往在首个事件里才拿到。
    参数 sleep：退避实现，注入以便判据不真等。
    """
    # ── 一级：正常消费；首投未获应答的传输故障照上游重发 ──
    resends = 0
    while True:
        yielded = False
        terminal_yielded = False
        try:
            async for chunk in open_stream():
                yielded = True
                if (chunk.type in (QueryChunk.TYPE_ERROR, QueryChunk.TYPE_INTERRUPT)
                        or chunk.is_completion):
                    terminal_yielded = True
                yield chunk
            return
        except RemoteProtocolError:
            # **协议错误不是断流，原样抛出**（`CL-73a637c85d35` 要求两类可分辨）。
            # 断流可以退避、重订阅、查终态——那些对协议错误全都无用：下游送来的东西
            # 结构就是错的，重试多少次还是错的。吞进降级会让它对外落成
            # 「远端不可达」，把「对方发错了」表现成「对方挂了」，
            # 调用方于是去重试一件永远不会成功的事。
            raise
        except Exception as exc:  # noqa: BLE001  断流的具体类型由传输层决定
            failure = exc
        acknowledged = (
            delivery_acknowledged() if delivery_acknowledged is not None
            else bool(remote_task_id_of())
        )
        if yielded or acknowledged or not is_retryable_first_delivery_failure(failure):
            break
        if resends >= MAX_FIRST_DELIVERY_RETRIES:
            # 上游耗尽即令本次调用失败，不进断流降级：远端从未受理，没有可订阅的对象。
            _logger.warning(
                "远端首投失败，已重发 %d 次仍不可达，判为远端不可达：%s", resends, failure
            )
            yield QueryChunk.of_error(
                f"远端首投失败，已重发 {resends} 次仍不可达（{_failure_detail(failure)}）{tls_failure_suffix(failure)}",
                code="REMOTE_UNAVAILABLE",
            )
            return
        resends += 1
        _logger.warning(
            "远端首投遇到瞬时传输故障，第 %d/%d 次重发前退避 %.3f 秒：%s",
            resends, MAX_FIRST_DELIVERY_RETRIES, first_delivery_backoff_s(resends), failure,
        )
        await sleep(first_delivery_backoff_s(resends))
    if not (yielded or acknowledged):
        # 远端没受理这次投递、失败又不可重发（明确拒绝）：没有已受理的远端任务可订阅、可查询。
        # **不看标识在不在**——续轮预置的是等输入的原任务，见模块文档「远端没受理这次投递」一节。
        _logger.warning("远端未受理本次投递且失败不可重发，不降级：%s", failure)
        yield _classified_failure(failure, occasion="delivery")
        return
    if _is_remote_reported_error(failure):
        # 远端受理后在流里回的错误不是断流，不进降级（待修清单 N72）：重订阅、查终态拿不回别的东西。
        # 照上游 `completeOutcomeOnStreamEnd` 交给 `applyOutcome` 三分支归类，文案前缀换成流内错误。
        # 已产出终态（`terminal_yielded`）后不再追加错误帧，上游同样先查 `result.isDone()`。
        # 沿革见台账 NAR-0393。
        if not terminal_yielded:
            _logger.warning("远端受理后在流内返回错误，按远端给出的失败归类、不降级：%s", failure)
            yield _classified_failure(failure, occasion="stream")
        else:
            _logger.info("远端流已产出终态后收到错误，已有终态不覆盖：%s", failure)
        return
    _logger.info("远端流中断，进入降级：%s", failure)

    # 标识在首个事件里才拿到，故在中断之后取。
    task_id = remote_task_id_of() or ""
    if not task_id:
        # 走到这里的是远端已受理（产出过块，或已回 2xx 建立了事件流）却还没拿到标识就断开：
        # 无标识可订阅、可查询，剩下的恢复只能靠重发，而那会让远端执行两遍（§7.4.1、§7.4.2）。
        _logger.warning("断流时尚无远端任务标识，不降级")
        yield QueryChunk.of_error("远端流中断且无任务标识可恢复", code="REMOTE_UNAVAILABLE")
        return

    # ── 二级：重订阅，至多三次，指数退避 ──
    unsupported = resubscribe is None
    if resubscribe is not None:
        attempt = 0
        while attempt < max_resubscribes:
            attempt += 1
            this_round = attempt          # 供日志用：`attempt` 可能在流内被重置
            await sleep(backoff_delay_s(attempt))
            try:
                progressed = False
                async for chunk in resubscribe(task_id):
                    # 流内收到事件即说明连接已恢复：重置退避档位（§7.4.3）。
                    # 此后再断是新的一次中断，不继承上一次的档位。
                    if not progressed:
                        progressed = True
                        attempt = 0
                    if (chunk.type in (QueryChunk.TYPE_ERROR, QueryChunk.TYPE_INTERRUPT)
                            or chunk.is_completion):
                        terminal_yielded = True
                    yield chunk
                if progressed:
                    return
                # **零产出的正常结束不算拿到结果**（§7.4）：远端任务已在退避期间跑完，
                # 订阅只给订阅时刻之后的事件。就此返回会让调用方拿到空结果，
                # 而终态查询本来能取回完整答案。
                _logger.info("第 %d 次重订阅零产出，继续降级", this_round)
                break
            except RemoteProtocolError:
                # **协议错误不降级，原样抛出**（`CL-73a637c85d35` 要求两类可分辨）。
                # 降级三级（重试、重订阅、查终态）对断流有意义，
                # 对协议错误全都无效——下游发来的东西本身不合契约，重来多少次都一样。
                #
                # 吞掉它会落到 `REMOTE_UNAVAILABLE`：调用方看到「远端不可用」
                # 去查下游健康状态，而真正的问题是它发的帧不合契约。
                raise
            except (UnsupportedOperationError, TaskNotFoundError) as exc:
                # 不支持、任务未找到不是瞬时故障，重试没有意义（存量 `_drive_sub_agent`
                # 对这两类走独立分支）：首次识别即停止重订阅、降级到查询级，不再付其余退避。
                # 沿革见台账 NAR-0394。
                unsupported = True
                _logger.info("第 %d 次重订阅遇到远端明确不支持或任务未找到，不再重试：%s", this_round, exc)
                break
            except InvalidParamsError as exc:
                # 参数不合法（-32602）不归远端自报失败，也不再重订阅，立即落到查终态（待修清单 N79、
                # N88）：协议库服务端用它拒绝订阅已结束的任务，断流期间远端跑完是最常见的恢复情形，
                # 归成失败收束会丢掉已完成的结果。与上一支同一处置，照上游 Java 扩展
                # `AgentBusRemoteAgentCaller.streamFailed` 经 `isRemoteTaskAlreadyTerminal` 直接
                # `recoverTask`。沿革见台账 NAR-0395。
                unsupported = True
                _logger.info("第 %d 次重订阅被远端以参数不合法拒绝（多为任务已结束），不再重试、查终态：%s", this_round, exc)
                break
            except A2AError as exc:
                # **对齐存量按"故障是否传输层引起"分辨，不是"异常类型属于 a2a-sdk"就重试**。
                # 协议库把 httpx 传输故障包成 `A2AClientError`／`A2AClientTimeoutError`
                # 并挂 `__cause__`（`handle_http_exceptions`），远端回的 JSON-RPC 错误则直接构造、
                # 不挂 `__cause__`（已知码为具名 `A2AError` 子类，未映射的为 `A2AClientError`）：
                # 前者重试，后者不重试。按基类 `A2AError` 判，
                # 与首流分支同一个 `_is_remote_reported_error`（待修清单 N79）。
                # 业务拒绝按 `_classified_failure` 归类回灌、不原样抛出（待修清单 N77），
                # 照上游 `completeOutcomeOnStreamEnd`；远端已自行收束，不向它发取消。
                # 沿革见台账 NAR-0396。
                if _is_remote_reported_error(exc):
                    if not terminal_yielded:
                        _logger.warning("第 %d 次重订阅遇到远端返回的错误，按远端给出的失败归类、不再重试：%s", this_round, exc)
                        yield _classified_failure(exc, occasion="stream")
                    else:
                        _logger.info("重订阅流已产出终态后收到错误，已有终态不覆盖：%s", exc)
                    return
                _logger.info("第 %d 次重订阅未成功（传输层故障）：%s", this_round, exc)
            except Exception as exc:  # noqa: BLE001  非 a2a-sdk 客户端（多为测试替身）的兜底
                _logger.info("第 %d 次重订阅未成功：%s", this_round, exc)

    # ── 三级：按标识查询终态 ──
    if fetch_final is not None:
        try:
            final = await fetch_final(task_id)
        except RemoteProtocolError:
            # **协议错误不降级，原样抛出**（`CL-73a637c85d35` 要求两类可分辨）。
            # 降级三级（重试、重订阅、查终态）对断流有意义，
            # 对协议错误全都无效——下游发来的东西本身不合契约，重来多少次都一样。
            #
            # 吞掉它会落到 `REMOTE_UNAVAILABLE`：调用方看到「远端不可用」
            # 去查下游健康状态，而真正的问题是它发的帧不合契约。
            raise
        except Exception as exc:  # noqa: BLE001
            if _is_remote_reported_error(exc) and not isinstance(exc, UnsupportedOperationError):
                # 远端对查询回的错误按远端给出的失败归类回灌（待修清单 N89），与首流、
                # 重订阅同一个判法与归类，不吞成「远端流中断且无法恢复」、不向远端发取消。
                # 这是本侧判断：Java 核心没有查终态这一层；Java 扩展
                # `AgentBusRemoteAgentCaller.recoverTask` 经智能体总线包装后一律归协议错误，
                # 本件直连远端，取首流分支的口径。「不支持」除外，照旧落到下面的判不可达
                # （由调用编排件向远端发取消）。沿革见台账 NAR-0397。
                _logger.warning("终态查询遇到远端返回的错误，按远端给出的失败归类：%s", exc)
                yield _classified_failure(exc, occasion="query")
                return
            _logger.info("终态查询未成功：%s", exc)
            final = None
        if final is not None:
            # 非结果块的返回值兜底为**终答帧**：这一级取回的就是任务终态，
            # 产成普通事件帧会让调用方的终答位落空。
            yield final if isinstance(final, QueryChunk) else QueryChunk.of_completion(
                str(final)
            )
            return

    # ── 全部无果才判失败 ──
    _logger.warning(
        "降级全部无果，判为远端不可达：task=%s 重订阅%s",
        task_id, "不受支持" if unsupported else "已耗尽",
    )
    yield QueryChunk.of_error("远端流中断且无法恢复", code="REMOTE_UNAVAILABLE")
