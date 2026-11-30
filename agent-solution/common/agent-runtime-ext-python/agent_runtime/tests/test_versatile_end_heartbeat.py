# coding: utf-8

"""Versatile 调用失败时，心跳信道那一帧终帧的对外形态与出帧位置。

**归属**：Versatile 远端服务代理（`FEAT-002` 异构智能体框架兼容，我方详设
`internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-002b-versatile-remote-service-proxy.md`
的 §13 与附录 A.1／A.6），出口是自定义 REST（`FEAT-022`）。下文提到 `FEAT-001`
只为说明这一帧为什么不与权威的「不引入预防层心跳保活机制」相撞，不表示归属。

## 补的是什么

存量的 Versatile 适配器调用在超时与异常两支各产一帧心跳终帧
（`.legacy-oracle/applications/a2a_service/orchestrator/handlers/remote_agent_handler.py`
的 `_call_versatile_adapter`），经事件队列上自定义 REST 的 SSE 出口。本版此前不产，
平滑替换时对外少一帧。用户 2026-08-27 裁定：为平滑替换须补，且不得违背六原则。

## 为什么不与权威相撞

权威否掉的是「预防层心跳保活机制」
（`Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md`
的新增段与显式边界表），讲的是 A2A 入口的缓存与断点续行语义。这一帧是**失败通知**
复用了心跳信道，且只在自定义 REST 出口产——不同出口的形态差异由分层投射解决，
按根设计 §1.1 的四项判定不入冲突台账。

## 四条各锁一句

- 超时产 `status="timeout"`，异常产 `status="error"`——存量这两支不同，合流即形态错
- 终帧排在失败帧**之前**——存量在 `except` 里先发心跳后落业务态，顺序是对外形态的一部分
- 子智能体路径**不产**心跳帧——存量 `_run_one_sub_agent` 只产 `node_end/timeout`，
  照抄成「所有远端失败都产」就是多产一帧
- 一次出流最多一帧——去重活在本次出流的局部作用域，不是模块级无界集合
"""
from __future__ import annotations

import httpx
import pytest

pytest.importorskip("fastapi")

from agent_runtime.adapters.outbound.versatile.client import (
    VersatileClient,
    VersatileTimeoutError,
)
from agent_runtime.adapters.outbound.versatile.config import VersatileConfig
from agent_runtime.adapters.outbound.versatile.handler import VersatileAgentHandler
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests._test_net_fixtures import TEST_NET_IP_23

pytestmark = pytest.mark.anyio

_URL_TEMPLATE = f"https://{TEST_NET_IP_23}:3001/v1/proj/agents/a/conversations/{{conversation_id}}"


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


def _timing_out_handler() -> VersatileAgentHandler:
    """真 httpx 客户端 + MockTransport 抛读超时——**只有网络 I/O 是假的**。

    翻译发生在 `VersatileClient` 内部（httpx 绑定隔离在那里），替身若替到
    stream client 这一层就把翻译整个跳过了，测的将是替身自己。
    """
    cfg = VersatileConfig(url_template=_URL_TEMPLATE)

    def _raise_timeout(request: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout("timed out", request=request)

    transport = httpx.MockTransport(_raise_timeout)
    return VersatileAgentHandler(
        cfg,
        client=VersatileClient(
            cfg, http_client_factory=lambda: httpx.AsyncClient(transport=transport)
        ),
    )


async def test_a_versatile_timeout_becomes_its_own_domain_exception() -> None:
    """httpx 的超时在 client 层翻成 `VersatileTimeoutError`，不落兜底。

    **这条判据能失败**：删掉 `client.py` 里 `except httpx.TimeoutException` 那一支，
    超时落进处理器的兜底、与连接失败同码，本条在异常类型断言处转红。
    """
    with pytest.raises(VersatileTimeoutError):
        async for _chunk in _timing_out_handler().stream_query(
            ServeRequest.of_text("查余额", conversation_id="conv-hb-timeout")
        ):
            pass


async def test_the_timeout_error_chunk_carries_the_distinguishing_code() -> None:
    """超时的错误块带 `VERSATILE_TIMEOUT`——投影层据它把终帧分成两支。"""
    chunks: list[QueryChunk] = []
    with pytest.raises(VersatileTimeoutError):
        async for chunk in _timing_out_handler().stream_query(
            ServeRequest.of_text("查余额", conversation_id="conv-hb-code")
        ):
            chunks.append(chunk)
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert errors, "超时却没产错误块——失败被静默吞掉了"
    assert errors[0].code == "VERSATILE_TIMEOUT", (
        f"超时错误块的码是 {errors[0].code!r}，与连接失败分不开"
    )
