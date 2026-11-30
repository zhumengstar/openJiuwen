# coding: utf-8
# 模块级 fixture 与判据形参同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name

"""远端首投即失败时照上游重发（社区 issue #401 的成立部分；Feat-Func-004b §7.4.1 的例外）。

## 缺陷

远端对**第一次投递**就回 HTTP 5xx 或连接失败时（还没回过任何事件、也就没有远端任务标识），
本版只投递一次：断流降级件的第一级接住异常，查无标识，直接回灌 `REMOTE_UNAVAILABLE`。
上游 Java 核心在同一处重发。

## 期望值来源（全部取自上游 Java，不取自被测代码）

- `A2ARemoteAgentClient.submitInvocation`（`origin/develop` 4642486e）：`sendMessage` 抛出且
  `isRetryableTransportFailure` 为真时重发，`MAX_RETRY_ATTEMPTS = 3`，即**共至多 4 次投递**；
  `awaitRetryBackoff` 退避 `retryBackoffBaseMillis << (attempt - 1)`，基数 `200L` 毫秒，
  即 **0.2、0.4、0.8 秒**；请求参数在 `prepareCall` 里构造一次、每次原样再发
  （`Message.Builder.build()` 只在消息标识为空时取随机值，故**消息标识逐次相同**）。
- `isRetryableTransportFailure`：`A2AClientHTTPError` 状态码 ≥ 500，或 `A2AClientException`
  （网络故障）为真；**4xx、参数与 JSON 错误、远端业务失败为假**；发送返回之后经事件回调
  浮出的失败从不进重发路径。
- 判据 `L2StubRemotePartsIntegrationTest`：`remoteClientRetriesTransient5xxWithBackoffAndPartsPreserved`
  （前 3 次失败 → 远端收到 4 次、每次片段相同、父任务 `TASK_STATE_COMPLETED`）与
  `remoteClientExhaustsRetriesThenResumesWithUnavailable`（恒失败 → 远端收到 4 次、
  回灌 `ok=false`、`code=REMOTE_UNAVAILABLE`、`message` 含状态码、父任务照样 `TASK_STATE_COMPLETED`）。
- 回灌文案不得带远端地址：`test_versatile_http_status_no_url_leak.py` 记的既有缺陷
  （httpx 异常原文逐字含 `for url '<完整地址>'`）。

## 链路是真的

远端是本 runtime 装配出来的真 A2A 服务端（`create_a2a_app`），前面只加一层故障注入
（上游判据的 GatewayStub 同形）；父侧是真 A2A 入站、真 `build_remote_coordinator`
（真 a2a-sdk 客户端）、真批次执行件与真 `InMemoryTaskStore`。替身只有两端的业务智能体。
退避不真等：把协调件用的降级件换成**同一个函数、只注入记录用的 `sleep`**，
与上游判据经反射把退避基数调小同理，退避形状照样可断言。

## 每条断言怎样会失败

- 去掉首投重发循环 → 前 3 次失败的用例只投递 1 次，成员失败、父任务回灌不可达。
- 可重发判定放宽到 4xx → 4xx 用例投递 4 次。
- 消息标识按次现取 → 逐次比对的请求参数不同。
- 不看「远端回没回过事件」、只看远端标识 → 续轮首投的 5xx 不重发，改走重订阅。
- 不看「远端回没回过事件」、也不看远端标识 → 远端已受理后断流也重发，远端跑两遍。
- 只凭「回没回过事件」判受理 → 远端已回 2xx、事件流已建立、首个事件前断开也重发，远端收到 4 次。
- 把非流式的 2xx 也算成事件流已建立 → 非流式 2xx 读正文断开不再重发，与上游非流式同步重发相反。
- 受理不看状态码 → 5xx 读正文时断开也被当成已受理，不再重发。
- 耗尽文案不带状态码或带异常原文 → 状态码断言或地址断言转红。
"""
from __future__ import annotations

import asyncio
import json
from typing import Any, AsyncIterator, Optional

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")
pytest.importorskip("sse_starlette", reason="裸环境无 sse-starlette")

import httpx  # noqa: E402
from a2a.client.errors import A2AClientError, A2AClientTimeoutError  # noqa: E402

from agent_runtime.adapters.outbound.remote import resilient_stream  # noqa: E402
from agent_runtime.adapters.outbound.remote.agent_event_rail import (  # noqa: E402
    RemoteProtocolError,
)
from agent_runtime.adapters.outbound.remote.config import (  # noqa: E402
    RemoteAgentConfig,
    RemoteEndpoint,
)
from agent_runtime.domain.result import QueryChunk  # noqa: E402

#: 上游 `MAX_RETRY_ATTEMPTS = 3`：首投加 3 次重发，共 4 次投递。
JAVA_MAX_DELIVERIES = 4
#: 上游 `retryBackoffBaseMillis = 200L`，第 n 次重发前等 `200 << (n - 1)` 毫秒。
JAVA_BACKOFF_S = [0.2, 0.4, 0.8]
#: 存量冻结的重订阅首档退避（`test_differential_stream_fallback.py` 同源），用来认出走的是重订阅。
LEGACY_FIRST_RESUBSCRIBE_BACKOFF_S = 2

_REMOTE_HOST = "gateway-stub"
_REMOTE_URL = f"https://{_REMOTE_HOST}/a2a/"
_QUERY = "analyze attachment"


# ── 降级件一层：判定的每一支 ───────────────────────────────────


def _sdk_error_from(cause: BaseException) -> A2AClientError:
    """按 a2a-sdk `handle_http_exceptions` 的形态构造：`raise A2AClientError(...) from cause`。"""
    err = (A2AClientTimeoutError if isinstance(cause, httpx.TimeoutException) else A2AClientError)(
        f"wrapped: {cause}"
    )
    err.__cause__ = cause
    return err


def _status(code: int) -> A2AClientError:
    request = httpx.Request("POST", _REMOTE_URL)
    response = httpx.Response(code, request=request)
    return _sdk_error_from(httpx.HTTPStatusError(f"status {code}", request=request, response=response))


_REQUEST = httpx.Request("POST", _REMOTE_URL)

_RESENT = [
    pytest.param(_status(500), id="http-500"),
    pytest.param(_status(503), id="http-503"),
    pytest.param(_sdk_error_from(httpx.ConnectError("refused", request=_REQUEST)), id="connect"),
    pytest.param(_sdk_error_from(httpx.ReadTimeout("timed out", request=_REQUEST)), id="read-timeout"),
    pytest.param(
        _sdk_error_from(httpx.RemoteProtocolError("server disconnected", request=_REQUEST)),
        id="http-connection-protocol-error",
    ),
]

_NOT_RESENT = [
    pytest.param(_status(400), id="http-400"),
    pytest.param(_status(499), id="http-499"),
    pytest.param(A2AClientError("json-rpc business error"), id="sdk-error-without-cause"),
    pytest.param(_sdk_error_from(json.JSONDecodeError("bad", "x", 0)), id="json-decode"),
    pytest.param(ConnectionError("not raised by the sdk"), id="non-sdk-error"),
    pytest.param(A2AClientError("JSON-RPC Error -32000: Server busy"), id="sdk-prefixed-server-error"),
    pytest.param(
        ConnectionError("connect to http://10.0.0.1:8080/a2a refused"),  # NOSONAR(S1313)
        id="address-in-text",
    ),
    pytest.param(A2AClientError("JSON-RPC Error -32000: rate limit exceeded"), id="sdk-prefixed-rate-limit"),
    pytest.param(A2AClientError("JSON-RPC Error 429: Server busy"), id="sdk-prefixed-code-429"),
    pytest.param(A2AClientError("  Server busy  "), id="padded-text"),
    pytest.param(A2AClientError("JSON-RPC Error -32000:   Server busy  "), id="sdk-prefixed-padded-text"),
    pytest.param(ConnectionError(""), id="empty-text"),
    pytest.param(A2AClientError("   "), id="blank-text"),
]

#: 与 `_NOT_RESENT` 同序的期望回灌：上游 `applyOutcome` 按失败原文归类（含协议类字样归协议错误，其余归
#: 不可用），文案带出原因——有 HTTP 状态取「HTTP <状态码>」，否则取失败原文（上游 `safeMessage`）。逐组手写。
_REJECTION_DETAILS = [
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（HTTP 400）"),
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（HTTP 499）"),
    ("REMOTE_PROTOCOL_ERROR", "远端响应不合协议（json-rpc business error）"),
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（wrapped: bad: line 1 column 1 (char 0)）"),
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（not raised by the sdk）"),
    # 协议库给未映射错误码加的「JSON-RPC Error <码>: 」前缀不参与归类、不进文案（上游消息只有远端原文）
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（Server busy）"),
    # 原文里的地址一律抹掉（回灌不带远端地址）
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（connect to <address> refused）"),
    # 远端以 JSON-RPC 错误自报限流：归限流，文案同样只留远端原文（上游 isRateLimited 支回灌 safeMessage）
    ("REMOTE_RATE_LIMITED", "远端限流，拒收本次投递（rate limit exceeded）"),
    # 协议库前缀里的错误码 429 不是限流：上游消息里没有这段前缀，远端原文里没有限流字样即归不可用
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（Server busy）"),
    # 非空白原文首尾空白原样保留（上游 safeMessage 只在消息为空或空白时另取类名，否则原样返回；待修清单 N49）
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（  Server busy  ）"),
    # 协议库给未映射错误码的形态：前缀去掉之后，远端原文的首尾空白同样原样保留
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（  Server busy  ）"),
    # 原文为空时取类的简单名（上游 safeMessage；协议库异常自带默认文案，取不到空原文，故用非协议库异常）
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（ConnectionError）"),
    # 原文全空白同样取类的简单名（上游 `isBlank`）
    ("REMOTE_UNAVAILABLE", "远端拒收本次投递（A2AClientError）"),
]


class _Calls:
    def __init__(self) -> None:
        self.opens = 0
        self.subscribes = 0
        self.sleeps: list[float] = []

    async def sleep(self, seconds: float) -> None:
        self.sleeps.append(seconds)


async def _drain(gen: AsyncIterator[QueryChunk]) -> list[QueryChunk]:
    return [c async for c in gen]


def _failing(calls: _Calls, exc: BaseException, *, first_chunk: Optional[str] = None):  # noqa: ANN202
    def _open() -> AsyncIterator[QueryChunk]:
        calls.opens += 1

        async def _gen() -> AsyncIterator[QueryChunk]:
            if first_chunk is not None:
                yield QueryChunk.of_event("final_answer_chunk", content=first_chunk)
            raise exc

        return _gen()

    return _open


@pytest.mark.parametrize("exc", _RESENT)
async def test_transient_transport_failures_are_resent_until_exhausted(exc: BaseException) -> None:
    calls = _Calls()
    chunks = await _drain(resilient_stream.stream_with_fallback(
        _failing(calls, exc), remote_task_id_of=lambda: "",
        delivery_acknowledged=lambda: False, sleep=calls.sleep,
    ))
    assert calls.opens == JAVA_MAX_DELIVERIES
    assert calls.sleeps == JAVA_BACKOFF_S
    assert len(chunks) == 1 and chunks[0].code == "REMOTE_UNAVAILABLE"


@pytest.mark.parametrize(
    ("exc", "detail"),
    [pytest.param(p.values[0], d, id=p.id) for p, d in zip(_NOT_RESENT, _REJECTION_DETAILS, strict=True)],
)
async def test_permanent_failures_are_not_resent(exc: BaseException, detail: tuple[str, str]) -> None:
    calls = _Calls()
    chunks = await _drain(resilient_stream.stream_with_fallback(
        _failing(calls, exc), remote_task_id_of=lambda: "",
        delivery_acknowledged=lambda: False, sleep=calls.sleep,
    ))
    assert calls.opens == 1
    assert calls.sleeps == []
    assert [(c.code, c.data["message"]) for c in chunks] == [detail]


async def test_downstream_contract_violation_is_raised_not_resent() -> None:
    """本仓的 `RemoteProtocolError`（下游帧不合契约）原样抛出，不重发（`CL-73a637c85d35`）。"""
    calls = _Calls()
    with pytest.raises(RemoteProtocolError):
        await _drain(resilient_stream.stream_with_fallback(
            _failing(calls, RemoteProtocolError("bad frame")), remote_task_id_of=lambda: "",
            delivery_acknowledged=lambda: False, sleep=calls.sleep,
        ))
    assert calls.opens == 1


async def test_failure_after_a_chunk_was_yielded_is_not_resent() -> None:
    """已产出过块再断：块已交给调用方，重发会让它看到重复内容（§7.4.4）。"""
    calls = _Calls()
    chunks = await _drain(resilient_stream.stream_with_fallback(
        _failing(calls, _status(503), first_chunk="部分内容"), remote_task_id_of=lambda: "",
        delivery_acknowledged=lambda: False, sleep=calls.sleep,
    ))
    assert calls.opens == 1
    assert calls.sleeps == []
    assert [c.content for c in chunks][0] == "部分内容"
    assert chunks[-1].code == "REMOTE_UNAVAILABLE"


async def test_without_acknowledgement_probe_a_known_task_id_blocks_the_resend() -> None:
    """不提供「远端回没回过事件」时以远端标识近似：已知标识即视为已受理，走重订阅不重发。"""
    calls = _Calls()

    def _resubscribe(task_id: str) -> AsyncIterator[QueryChunk]:
        calls.subscribes += 1

        async def _gen() -> AsyncIterator[QueryChunk]:
            yield QueryChunk.of_completion("recovered")

        return _gen()

    chunks = await _drain(resilient_stream.stream_with_fallback(
        _failing(calls, _status(503)), resubscribe=_resubscribe,
        remote_task_id_of=lambda: "child-1", sleep=calls.sleep,
    ))
    assert calls.opens == 1
    assert calls.subscribes == 1
    assert calls.sleeps == [LEGACY_FIRST_RESUBSCRIBE_BACKOFF_S]
    assert chunks[-1].content == "recovered"


# ── 续轮：投递前预置的是远端等输入的原任务，没被受理的投递不进降级、不取消它 ─────────────
#
# 期望值来源：上游 `A2ARemoteAgentClient.submitInvocation`（`origin/develop` 4642486e）对 4xx 与协议库业务错误
# 当场 `completeExceptionally`，客户端没有订阅、查终态、取消这条路；上游对调用失败从不向远端发取消
# （`RemoteInvocationCoordinatorState.failBatch` 只做本地清理）。权威 FEAT-008 远端续接失败一节：
# 「本地 Task 应按上游调用失败语义进入失败表面；远端 Task 生命周期继续由远端 Runtime 管理」。
# 对外文案带出拒收原因（HTTP 状态码或故障类名），照上游 `applyOutcome` 以 `safeMessage(cause)` 回灌；
# 已受理后断开且无标识的情形另见 `test_a_stream_established_with_2xx_then_broken_before_the_first_event_is_not_resent`。

_CONTINUED_TASK = "t-prev"


@pytest.mark.parametrize(
    ("exc", "detail"),
    [pytest.param(p.values[0], d, id=p.id) for p, d in zip(_NOT_RESENT, _REJECTION_DETAILS, strict=True)],
)
async def test_a_rejected_continuation_does_not_enter_degradation(
    exc: BaseException, detail: tuple[str, str]
) -> None:
    """降级件一层：已知远端标识（续轮预置）而这次投递没被受理，失败又不可重发：不重订阅、不查终态。

    协议库未挂传输层原因的业务错误（JSON-RPC 错误）在其中；受理信号与首投重发用的是同一个。
    """
    calls = _Calls()
    fetched: list[str] = []

    def _resubscribe(task_id: str) -> AsyncIterator[QueryChunk]:
        calls.subscribes += 1

        async def _gen() -> AsyncIterator[QueryChunk]:
            yield QueryChunk.of_completion("不该到这里")

        return _gen()

    async def _fetch(task_id: str) -> Optional[QueryChunk]:
        fetched.append(task_id)
        return QueryChunk.of_completion("不该到这里")

    chunks = await _drain(resilient_stream.stream_with_fallback(
        _failing(calls, exc), resubscribe=_resubscribe, fetch_final=_fetch,
        remote_task_id_of=lambda: _CONTINUED_TASK, delivery_acknowledged=lambda: False, sleep=calls.sleep,
    ))
    assert (calls.opens, calls.subscribes, fetched, calls.sleeps) == (1, 0, [], [])
    # 明确拒收带出原因（2026-09-25 镜像评审实测：此前文案是「远端流中断且无任务标识可恢复」，远端其实
    # 从未建立流，原因丢失；上游 `applyOutcome` 回灌 `safeMessage(cause)`）
    assert [(c.code, c.data["message"]) for c in chunks] == [detail]


class _HangingClient:
    """协调件一层的传输替身：`acknowledged` 为真时先回一个事件（远端已受理），之后都挂着不结束。"""

    def __init__(self, *, preset: str, acknowledged: bool) -> None:
        self._acknowledged = acknowledged
        self.remote_task_id = preset
        self.delivery_acknowledged = False
        self.cancels = 0

    async def stream(self, text: str, **_kwargs: Any) -> AsyncIterator[QueryChunk]:
        if self._acknowledged:
            self.delivery_acknowledged = True
            self.remote_task_id = self.remote_task_id or "child-1"
            yield QueryChunk.of_event("remote_output", content="处理中")
        await asyncio.sleep(3600)

    async def cancel(self) -> None:
        self.cancels += 1


@pytest.mark.parametrize(
    ("task_id", "acknowledged", "cancels"),
    [
        pytest.param(_CONTINUED_TASK, False, 0, id="续轮没被受理即超时：不取消原任务"),
        pytest.param(_CONTINUED_TASK, True, 1, id="对照：续轮已被受理后超时照常取消"),
        pytest.param("", True, 1, id="对照：首轮已被受理后超时照常取消"),
    ],
)
async def test_a_continuation_timing_out_before_acceptance_does_not_cancel_the_waiting_task(
    task_id: str, acknowledged: bool, cancels: int
) -> None:
    """调用超时：只对这次投递被受理后在跑的远端任务发取消；续轮投递一次都没被受理时不取消。"""
    from agent_runtime.adapters.outbound.remote.coordinator import (  # noqa: PLC0415
        RemoteCallCoordinator,
    )
    from agent_runtime.adapters.outbound.remote.directory import (  # noqa: PLC0415
        RemoteAgentDirectory,
    )

    client = _HangingClient(preset=task_id, acknowledged=acknowledged)
    directory = RemoteAgentDirectory()
    directory.mark_available("gw", _REMOTE_URL, [])
    coordinator = RemoteCallCoordinator(
        RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="gw", url=_REMOTE_URL, timeout_s=0.2),)),
        directory, lambda _url, **_kw: client,
    )
    chunks = await _drain(coordinator.call("gw", _QUERY, task_id=task_id))

    assert [c.code for c in chunks if c.type == QueryChunk.TYPE_ERROR] == ["REMOTE_TIMEOUT"], chunks
    assert client.cancels == cancels


def _client_error(status: int, url: str) -> BaseException:
    """协议库形态的首投失败：`A2AClientError` 挂着 httpx 的状态码异常，异常文本逐字带远端地址。"""
    request = httpx.Request("POST", url)
    response = httpx.Response(status, request=request)
    error = A2AClientError("HTTP error")
    # 与 `raise ... from ...` 相同：设 `__cause__`（同时置 `__suppress_context__`）。
    error.__cause__ = httpx.HTTPStatusError(
        f"Client error '{status}' for url '{url}'", request=request, response=response
    )
    return error


@pytest.mark.parametrize(
    "status, url, expected",
    [
        (429, "https://gw/a2a/", True),
        (403, "https://gw429/a2a/", False),
        (404, "https://gw:30429/a2a/", False),
        (503, "https://gw/429/a2a/", False),
    ],
    ids=["429", "地址含429的403", "端口含429的404", "路径含429的503"],
)
def test_rate_limit_is_judged_by_the_http_status_not_by_digits_in_the_url(status, url, expected) -> None:
    """有 HTTP 状态就只看状态码：地址里的 429 不算限流（2026-09-25 确认检视实测，此前 403 被判成限流）。"""
    from agent_runtime.adapters.outbound.remote.resilient_stream import (
        is_rate_limited,  # noqa: PLC0415
    )

    assert is_rate_limited(_client_error(status, url)) is expected


def test_without_an_http_status_only_the_rate_limit_phrases_count() -> None:
    """取不到 HTTP 状态时照上游 `isRateLimited` 认 `429`、`rate limit`、`too many requests`，地址一段先去掉。"""
    from agent_runtime.adapters.outbound.remote.resilient_stream import (
        is_rate_limited,  # noqa: PLC0415
    )

    assert is_rate_limited(RuntimeError("Too Many Requests")) is True
    assert is_rate_limited(RuntimeError("JSON-RPC error: HTTP 429 rate exceeded")) is True
    # 429 只认独立的数字：任务标识、耗时里带的 429 不算（2026-09-25 确认检视实测，此前判成限流）
    assert is_rate_limited(RuntimeError("Task 7f3a4291-0000-4000-8000-000000000000 not found")) is False
    assert is_rate_limited(RuntimeError("timeout after 1429 ms")) is False
    assert is_rate_limited(RuntimeError("boom for url 'https://rate limit.example/429'")) is False


def test_rate_limit_reads_the_failure_itself_not_its_cause() -> None:
    """限流判定只看这一个异常自己的原文，不看挂在它下面的原因异常（待修清单 N49）。

    期望来源：上游 `RemoteInvocationBatchMapper.applyOutcome` 先 `unwrap`（只剥 `CompletionException`／
    `ExecutionException`），再对剥出的那一个异常 `isRateLimited(safeMessage(cause))`，不读它的 `getCause()`。
    协议库包装传输故障时把原因文本写进自己的消息，故经协议库的路径两种读法结果相同；本条用手工挂的原因
    分辨这两种读法。

    怎样会失败：判定把原因异常的文本拼进来——远端原文没有限流字样也被判成限流。
    """
    from agent_runtime.adapters.outbound.remote.resilient_stream import (
        is_rate_limited,  # noqa: PLC0415
    )

    failure = A2AClientError("JSON-RPC Error -32000: Server busy")
    failure.__cause__ = RuntimeError("upstream said: too many requests (429)")

    assert is_rate_limited(failure) is False


async def test_an_http_rejection_is_never_a_protocol_error_whatever_its_reason_phrase() -> None:
    """有 HTTP 状态的拒收不看原因短语：上游 HTTP 失败消息固定为「Request failed with HTTP <状态码>」，只可能
    归限流或不可用（2026-09-25 覆盖检视实测：原因短语「Malformed Request」曾被判成协议错误）。
    """
    request = httpx.Request("POST", _REMOTE_URL)
    response = httpx.Response(400, request=request, extensions={"reason_phrase": b"Malformed Request"})
    err = A2AClientError("HTTP error")
    err.__cause__ = httpx.HTTPStatusError("400 Malformed Request", request=request, response=response)
    calls = _Calls()
    chunks = await _drain(resilient_stream.stream_with_fallback(
        _failing(calls, err), remote_task_id_of=lambda: "",
        delivery_acknowledged=lambda: False, sleep=calls.sleep,
    ))
    assert [(c.code, c.data["message"]) for c in chunks] == [("REMOTE_UNAVAILABLE", "远端拒收本次投递（HTTP 400）")]
