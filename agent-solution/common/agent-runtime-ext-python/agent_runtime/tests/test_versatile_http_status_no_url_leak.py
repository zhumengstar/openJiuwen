# coding: utf-8

"""远端返回 4xx/5xx 时，**对外帧不得带远端 URL**。

来源：2026-08-24 的缺陷报告 `internal/archive/2026-08/bug_report_requirements_1_2.md` 的 Bug-002，
两次真实往返（远端 422 与 404）各抓到一次完整 URL 出现在 SSE 帧的 `error` 与
`custom_rsp_data.content` 两位，含内网 IP、端口、路径与查询参数。

**期望值不取自被测代码**：URL 泄不泄漏由 httpx 的异常文案决定，本文件实测过
`httpx.HTTPStatusError` 的 `str()` 逐字包含 `for url '<完整地址>'`；判据据此断言
「我方产的文案里没有它」。存量在同一路径也不泄漏——
`applications/versatile_adapter/adapters/versatile_proxy.py` 的
`except httpx.HTTPStatusError` 只把状态码与 url 记进日志然后 `raise`，不产对外帧。

**替身只替最外层 I/O**：用 `httpx.MockTransport` 让真实的 `httpx.AsyncClient`
走真实的 `raise_for_status()`、抛真实的 `HTTPStatusError`，再经我方真实的包装逻辑。
用一个自造的假 response 会让这条判据测不到任何真东西——它要测的正是
「httpx 的原生文案有没有被换掉」。
"""
from __future__ import annotations

import httpx
import pytest

from agent_runtime.adapters.outbound.versatile.client import (
    VersatileClient,
    VersatileHttpStatusError,
)
from agent_runtime.adapters.outbound.versatile.config import VersatileConfig
from agent_runtime.adapters.outbound.versatile.handler import VersatileAgentHandler
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests._test_net_fixtures import TEST_NET_IP_23

#: 远端地址的每一段都不许出现在对外文案里。
_HOST = TEST_NET_IP_23
_PORT = "3001"
_PATH_SEG = "mock_project_id"
_QUERY = "workspace_id=1"
_URL_TEMPLATE = (
    f"https://{_HOST}:{_PORT}/v1/{_PATH_SEG}/agents/a/conversations/"
    "{conversation_id}?type=controller&" + _QUERY
)


def _handler(status: int):
    """真 httpx 客户端 + MockTransport：只有网络 I/O 是假的。"""
    cfg = VersatileConfig(url_template=_URL_TEMPLATE)
    transport = httpx.MockTransport(
        lambda request: httpx.Response(status, json={"detail": "远端拒绝"})
    )
    return VersatileAgentHandler(
        cfg,
        client=VersatileClient(
            cfg, http_client_factory=lambda: httpx.AsyncClient(transport=transport)
        ),
    )


async def _collect_error_chunk(status: int) -> QueryChunk:
    chunks = []
    with pytest.raises(VersatileHttpStatusError):
        async for chunk in _handler(status).stream_query(
            ServeRequest.of_text("查余额", conversation_id="conv-leak")
        ):
            chunks.append(chunk)
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert errors, f"远端 {status} 却没有产出错误块——失败被静默吞掉了"
    return errors[0]


@pytest.mark.parametrize("status", [400, 404, 422, 500, 502])
@pytest.mark.asyncio
async def test_remote_url_never_reaches_the_error_chunk(status: int) -> None:
    """错误块的文案不含远端主机、端口、路径段与查询参数。

    **这条判据能失败（实测）**：把 `client.py` 的 `_raise_for_status` 换回裸
    `response.raise_for_status()`，httpx 的原生文案直接上位，五个状态码全部转红。

    覆盖 4xx 与 5xx 两族：httpx 对它们的文案分别是 `Client error '...' for url '...'`
    与 `Server error '...' for url '...'`，两句都带 URL，只测一族会漏掉另一族。
    """
    message = (await _collect_error_chunk(status)).message
    for leaked in (_HOST, _PORT, _PATH_SEG, _QUERY, "for url", "conv-leak"):
        assert leaked not in message, f"远端地址片段 {leaked!r} 泄漏进对外文案：{message!r}"


@pytest.mark.parametrize("status", [404, 500])
@pytest.mark.asyncio
async def test_status_code_still_reaches_the_caller(status: int) -> None:
    """状态码必须留在文案里——它是调用方区分「远端拒绝」与「远端不可达」的唯一线索。

    没有这一条，「不泄漏」会被一个空文案满足，而部署级 E2E
    部署级端到端 `run-versatile-down.sh` 的断言②（「只发失败位不带原因，
    运维拿不到任何线索」）恰恰禁止空文案。两条判据一起把取值夹在中间。

    **这条判据能失败**：把 `VersatileHttpStatusError` 的文案改成固定串（丢掉状态码）即转红。
    """
    assert str(status) in (await _collect_error_chunk(status)).message


@pytest.mark.asyncio
async def test_connect_failures_keep_their_original_text() -> None:
    """连接类异常的文案**照旧上 wire**——实测它们不含拓扑。

    `httpx.ConnectError` 的 `str()` 是 `All connection attempts failed`，
    `httpx.ConnectTimeout` 是空串，两者都没有地址。**本条锁的是「修复没有过度收窄」**：
    若把所有异常一律换成固定文案，`run-versatile-down.sh` 的断言②会转红，
    而那是部署级脚本，本地判据全绿也发现不了。
    """
    cfg = VersatileConfig(url_template=_URL_TEMPLATE)

    def _refuse(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("All connection attempts failed", request=request)

    handler = VersatileAgentHandler(
        cfg,
        client=VersatileClient(
            cfg,
            http_client_factory=lambda: httpx.AsyncClient(
                transport=httpx.MockTransport(_refuse)
            ),
        ),
    )
    chunks = []
    with pytest.raises(httpx.ConnectError):
        async for chunk in handler.stream_query(
            ServeRequest.of_text("查余额", conversation_id="conv-down")
        ):
            chunks.append(chunk)
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert errors and errors[0].message, "连接失败的错误文案被一并清空了"
    assert "All connection attempts failed" in errors[0].message


@pytest.mark.parametrize("status", [404, 503])
@pytest.mark.asyncio
async def test_http_status_gets_its_own_error_code(status: int) -> None:
    """HTTP 状态错误的码是 `VERSATILE_HTTP_STATUS_ERROR`，不是传输层那个码。

    **这条是补上来的，起因是一次变异读数**：删掉处理器里的
    `except VersatileHttpStatusError` 分支后，上面那几条判据**全绿**——
    异常落进兜底支，而那里的 `str(exc)` 拿到的已经是脱敏后的文案，
    于是「不泄漏」照样成立。拦住泄漏的是 `client.py` 的包装，不是这个分支。

    没有本条，那个分支就是一段无判据守护的代码：删掉它没有任何东西会红，
    而它承载的是一个真实区分——`VERSATILE_TRANSPORT_ERROR` 说的是「连不上远端」，
    HTTP 4xx/5xx 说的是「连上了，远端拒绝了请求」。两者的排障方向相反，
    而错误码是运维在日志里唯一能拿到的区分（码不上 wire，见 `chunk_mapper.py`
    对 `chunk.code` 的用法）。

    **这条判据能失败**：删掉该分支即转红。
    """
    assert (await _collect_error_chunk(status)).code == "VERSATILE_HTTP_STATUS_ERROR"


# ── URL 模板配置错误：报错同样不得带远端地址 ────────────────────────────────
#
# 模板在每个请求上渲染，渲染报错经处理器的兜底分支原样进对外错误帧，再进自定义 REST
# 同步信封的 `error` 位。模板里就是远端地址（主机、端口、路径段、查询参数），报错若回显
# 模板，泄漏的正是上面几条判据守的那几段。期望值来源：与远端 4xx/5xx 那几条同一份
# 「远端地址的每一段都不许出现在对外文案里」；另要求报错仍指出该改的配置项，
# 免得「不泄漏」被一个空文案满足（同 `test_status_code_still_reaches_the_caller` 的道理）。

_BASE = f"https://{_HOST}:{_PORT}/v1/{_PATH_SEG}/agents/"

#: 三种配置错误：位置占位、落单的右花括号、占位没有取值。各自的配置项提示取自报错本身。
_MISCONFIGURED = {
    "positional-placeholder": (_BASE + "{0}/run?" + _QUERY, "url-template"),
    "stray-closing-brace": (_BASE + "x}/run?" + _QUERY, "url-template"),
    "unconfigured-placeholder": (_BASE + "{tenant}/{conversation_id}?" + _QUERY, "url-variables"),
}


def _misconfigured_handler(template: str) -> VersatileAgentHandler:
    cfg = VersatileConfig(url_template=template)
    transport = httpx.MockTransport(lambda request: httpx.Response(200, text=""))
    return VersatileAgentHandler(
        cfg,
        client=VersatileClient(
            cfg, http_client_factory=lambda: httpx.AsyncClient(transport=transport)
        ),
    )


@pytest.mark.parametrize("shape", sorted(_MISCONFIGURED))
@pytest.mark.asyncio
async def test_a_misconfigured_url_template_never_reaches_the_error_chunk(shape: str) -> None:
    """模板写坏时，错误块的文案不含远端地址的任何一段，但仍指出该改的配置项。

    怎样才会失败：报错里回显模板原文（此前三种报错都带 `模板=<原文>`），本条三组全红。
    """
    template, config_key = _MISCONFIGURED[shape]
    chunks = []
    with pytest.raises(ValueError):
        async for chunk in _misconfigured_handler(template).stream_query(
            ServeRequest.of_text("查余额", conversation_id="conv-cfg")
        ):
            chunks.append(chunk)
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert errors, "模板配置错误却没有产出错误块"
    message = errors[0].message
    for leaked in (_HOST, _PORT, _PATH_SEG, _QUERY):
        assert leaked not in message, f"远端地址片段 {leaked!r} 泄漏进对外文案：{message!r}"
    assert config_key in message, f"报错没指出该改的配置项：{message!r}"


# ── 模板渲染出的地址 httpx 解析不了：报错同样不得带主机或端口 ──────────────────────
#
# 模板本身写对了、渲染也成功，但渲染出的主机不是合法的 IPv4 或域名、端口不是数字时，
# httpx 在发请求之前解析地址就抛 `InvalidURL`，而它的文案逐字带着那段主机或端口。
# 期望值取自 httpx 本身：三种写法各自的原生文案（`Invalid IPv4 address: '<主机>'`、
# `Invalid IDNA hostname: '<主机>'`、`Invalid port: '<端口>'`）里带的那一段，就是判据要求
# 不出现的那一段。**用处理器默认装配的真客户端**，与生产同一条装配路径；地址解析在连接之前
# 就失败，不发生任何网络访问。

_BAD_ADDRESSES = {
    "invalid-ipv4": ("https://10.20.30.400:3001/v1/secret_proj/{conversation_id}/run", "10.20.30.400"),
    "invalid-idna": ("https://secret-host-ß́--.internal/v1/{conversation_id}", "secret-host"),
    "invalid-port": ("https://10.20.30.40:30x1/v1/secret_proj/{conversation_id}/run", "30x1"),
}


@pytest.mark.parametrize("shape", sorted(_BAD_ADDRESSES))
@pytest.mark.asyncio
async def test_an_address_httpx_cannot_parse_never_reaches_the_error_chunk(shape: str) -> None:
    """模板渲染出 httpx 解析不了的主机或端口：错误块不含那段主机或端口与路径段，仍指出该改的配置项。

    怎样才会失败：客户端那层不换 httpx 的 `InvalidURL`，其原文经处理器兜底分支原样进错误块，
    三组全红（修复前实测 `Invalid IPv4 address: '10.20.30.400'` 一类）。
    """
    template, leaked = _BAD_ADDRESSES[shape]
    handler = VersatileAgentHandler(VersatileConfig(url_template=template))
    chunks = []
    with pytest.raises(ValueError):
        async for chunk in handler.stream_query(
            ServeRequest.of_text("查余额", conversation_id="conv-addr")
        ):
            chunks.append(chunk)
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert errors, "地址解析失败却没有产出错误块"
    message = errors[0].message
    for fragment in (leaked, "secret_proj"):
        assert fragment not in message, f"远端地址片段 {fragment!r} 泄漏进对外文案：{message!r}"
    assert "url-template" in message, f"报错没指出该改的配置项：{message!r}"
