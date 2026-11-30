# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator,protected-access


"""Versatile 出站客户端跨请求复用与关闭的判据（生态融入 · 状态外置）。

## 它锁的是什么

出站 HTTP 客户端必须是**常驻实例**：一个客户端服务全部请求，而不是每次调用建一个。
修前 `client.py` 在 `stream()` 里建、在 `finally` 里无条件 `aclose`——
连接与 TLS 握手一次都复用不到，每一轮对话都要重新握手。

复用之后必须有人关它，否则连接泄漏、事件循环收尾时报未关闭的传输。
关闭挂在 `AgentHandler.stop()` 上（宿主义务 H-LIFE-1 已要求接入 `runtime_lifespan`）。

## 期望值来源（不由被测代码推出）

- **对标** `agent-solution/common/agent-runtime-ext-java/agent-service-adapters/`
  `agent-service-adapters-versatile/src/main/java/com/openjiuwen/service/adapters/`
  `versatile/agentfw/VersatileHttpClient.java:52` 把 `HttpClient` 声明为
  `private final` 实例字段，`:57-59` 构造期建一次；持有它的
  `VersatileAgentHandler.java:35` 同样是 final 字段、`:42` 构造期建。
  两个权威 Java 仓 main 源码 8 处 HTTP 客户端构造全部如此，零处每调用新建。
- **本篇详设** §9.3（`Feat-Func-002b-versatile-remote-service-proxy.md`）
  已按裁定原文的顺序先行改写设计前提，再改的实现。

## 关闭这一条为什么与对标不同形

对标侧没有关闭动作——Java 的 `HttpClient` 由运行时与其内建连接池自管。
Python 这边必须有：`httpx.AsyncClient` 持有真实传输层对象。
**这不是「跟进上游未实现的能力」**，是同一个设计在另一个生态里的必要落地。

**这组判据必须能红**（各条注有失败条件，均已实跑变异）。
"""
from __future__ import annotations

from typing import Any

import pytest

from agent_runtime.adapters.outbound.versatile.client import VersatileClient
from agent_runtime.adapters.outbound.versatile.config import VersatileConfig
from agent_runtime.adapters.outbound.versatile.handler import VersatileAgentHandler


class _FakeResponse:
    @staticmethod
    def raise_for_status() -> None:
        return None

    @staticmethod
    async def aiter_lines():
        yield 'data: {"event":"message","content":"x"}'

    async def __aenter__(self) -> "_FakeResponse":
        return self

    async def __aexit__(self, *_exc: Any) -> None:
        return None


class _CountingClient:
    """记下自己被建了几次、关了几次。构造计数在类上。"""

    instances = 0

    def __init__(self) -> None:
        type(self).instances += 1
        self.closed = 0

    @staticmethod
    def stream(*_args: Any, **_kwargs: Any) -> _FakeResponse:
        return _FakeResponse()

    async def aclose(self) -> None:
        self.closed += 1


def _config() -> VersatileConfig:
    return VersatileConfig(url_template="https://remote/v1/{conversation_id}/run")


async def _drain(client: VersatileClient, conv: str) -> list[dict[str, Any]]:
    return [frame async for frame in client.stream(conversation_id=conv, body={})]


@pytest.mark.asyncio
async def test_three_calls_share_one_client_instance() -> None:
    """**三次调用只建一个客户端实例。**

    断言的是**构造次数**，不是「客户端非空」——后者在每调用新建时同样成立。

    失败条件（实测）：把 `stream()` 里的 `_ensure_client()` 换回 `_new_client()`，
    构造次数变 3，本条转红。
    """
    _CountingClient.instances = 0
    client = VersatileClient(_config(), http_client_factory=_CountingClient)

    for conv in ("c1", "c2", "c3"):
        await _drain(client, conv)

    assert _CountingClient.instances == 1, "三次调用应共用同一个客户端实例"


@pytest.mark.asyncio
async def test_the_stream_call_does_not_close_the_shared_client() -> None:
    """**一次调用结束不关客户端——关它就等于没复用。**

    修前 `stream()` 的 `finally` 无条件 `aclose`，下一次调用只能重建。

    失败条件（实测）：在 `stream()` 末尾恢复 `finally: await client.aclose()`，
    `closed` 变 1，本条转红。
    """
    _CountingClient.instances = 0
    client = VersatileClient(_config(), http_client_factory=_CountingClient)

    await _drain(client, "c1")

    assert client._client is not None, "调用结束后客户端应仍在"
    assert client._client.closed == 0, "单次调用结束不得关闭常驻客户端"


@pytest.mark.asyncio
async def test_aclose_releases_the_client_and_is_repeatable() -> None:
    """**`aclose()` 关闭客户端，且可重复调用。**

    重复关必须是空操作：宿主的关停路径可能被走两次（信号 + 生命周期钩子），
    第二次抛异常会让关停链路断在这里。

    失败条件（实测）：把 `aclose()` 里的 `client, self._client = self._client, None`
    改成只读不清（保留 `self._client`），第二次关时 `closed` 变 2，本条转红。
    """
    _CountingClient.instances = 0
    client = VersatileClient(_config(), http_client_factory=_CountingClient)
    await _drain(client, "c1")
    underlying = client._client

    await client.aclose()
    await client.aclose()

    assert underlying.closed == 1, "重复关闭应是空操作"
    assert client._client is None, "关闭后应释放引用，下次调用重建"


@pytest.mark.asyncio
async def test_a_call_after_close_builds_a_fresh_client() -> None:
    """关闭之后再调用，**建的是新客户端**，不是接着用已关的那个。

    ## 它补的是哪一段

    同族那条判据（`test_aclose_releases_the_client_and_is_repeatable`）的末行断言
    `client._client is None`，注释写「下次调用重建」——**而"下次调用"这件事它没做**。
    断言引用被清空，与「清空之后真的会重建一个可用的」是两件事：
    重建那一步若写漏，读数完全相同，而生产路径上第一次关停后的所有出站调用都会
    打在一个已关闭的客户端上（`httpx` 对已关客户端抛 `RuntimeError`），
    表现为「重启之前一直好好的，关停过一次之后全挂」。

    ## 判法

    调一次、关掉、再调一次，断言**建了两个实例**且第二次那个没被关。

    **失败条件**：把重建那一步改成复用已关实例（例如 `_ensure_client` 里
    去掉对 `self._client is None` 的判断），实例数停在 1，本条转红。
    """
    _CountingClient.instances = 0
    client = VersatileClient(_config(), http_client_factory=_CountingClient)

    await _drain(client, "c1")
    first = client._client
    await client.aclose()

    await _drain(client, "c2")
    second = client._client

    assert _CountingClient.instances == 2, (
        f"关闭后没有重建客户端，实例数 {_CountingClient.instances}——"
        f"「引用被清空」与「清空之后真的会重建一个可用的」是两件事"
    )
    assert second is not first, "第二次调用复用了已关闭的那个客户端"
    assert second.closed == 0, "新建的客户端不该是关闭态"


@pytest.mark.asyncio
async def test_the_handler_stop_closes_the_outbound_client() -> None:
    """**处理器的 `stop()` 关闭出站客户端。**

    这是复用的配套：客户端不再随调用开闭之后，关闭的责任落在生命周期钩子上。
    宿主义务 H-LIFE-1 已要求接入 `runtime_lifespan`，挂载点现成。

    失败条件（实测）：把 `handler.stop()` 的方法体改回空（只留 docstring），
    `closed` 保持 0，本条转红。
    """
    _CountingClient.instances = 0
    inner = VersatileClient(_config(), http_client_factory=_CountingClient)
    handler = VersatileAgentHandler(_config(), client=inner)
    await _drain(inner, "c1")
    underlying = inner._client

    await handler.stop()

    assert underlying.closed == 1, "stop() 必须关闭出站客户端"


@pytest.mark.asyncio
async def test_stop_tolerates_a_client_without_aclose() -> None:
    """**注入的客户端没有 `aclose` 时 `stop()` 不抛。**

    构造参数收的是结构类型（只要求 `stream`），测试替身与精简实现都可能没有 `aclose`。
    关停路径在这里抛异常会让宿主的整条关停链路断掉。

    失败条件（实测）：把 `stop()` 里的 `getattr(..., None)` 判空去掉、直接
    `await self._client.aclose()`，本条抛 `AttributeError` 转红。
    """

    class _NoClose:
        """**签名逐字照 `VersatileStreamClient`**（`client.py` 的 `VersatileStreamClient`），
        不是照「大概那个方法」写。替身比协议宽松时，判据测不到照协议写实现的一方
        会撞上的约束。
        """

        def stream(
            self,
            *,
            conversation_id: str,
            body: dict[str, Any],
            caller_headers: dict[str, str] | None = None,
            caller_params: dict[str, Any] | None = None,
            agent_id: str = "",
        ) -> Any:  # pragma: no cover - 本条不发起调用
            raise AssertionError("本条不该发起调用")

    handler = VersatileAgentHandler(_config(), client=_NoClose())

    await handler.stop()


def test_the_production_client_carries_connection_pool_limits() -> None:
    """**生产路径建出的 httpx 客户端带连接池上限。**

    复用的收益来自连接池，而池的大小不配就取 httpx 的默认（100/20）——
    对单个远端服务偏大。断言取值真的到了传输层，不是「参数被接受」。

    失败条件（实测）：去掉 `_new_client()` 里的 `limits=` 那一行，
    池上限回到 httpx 默认 100，本条转红。
    """
    httpx = pytest.importorskip("httpx")
    client = VersatileClient(_config())

    built = client._new_client()
    try:
        pool = built._transport._pool
        assert pool._max_connections == 32
        assert pool._max_keepalive_connections == 16
    finally:
        assert isinstance(built, httpx.AsyncClient)


def test_the_production_client_leaves_read_timeout_unbounded() -> None:
    """**生产路径建出的 httpx 客户端不对读超时设上限（对齐存量与上游）。**

    存量 `.legacy-oracle/applications/a2a_service/app.py:548-553` 显式
    `httpx.Timeout(timeout, read=None)`——VA 跑批阶段事件流会出现 >5 秒静默间隔，
    固定读超时曾把正常运行中的子任务误判超时（注释引用真实生产故障排查记录）。
    上游 `VersatileHttpClient.java` 用 JDK `HttpRequest.Builder.timeout()`，
    该超时按 JDK 语义只管首响应到达，随后的逐行流读取本就不受它约束——
    两边在「帧间读取不设上限」这一点上同向。

    失败条件（实测）：把 `_new_client()` 里的 `httpx.Timeout(self._config.timeout_s, read=None)`
    换回裸 `self._config.timeout_s`，`built.timeout.read` 从 `None` 变回
    `self._config.timeout_s`，本条转红。
    """
    client = VersatileClient(_config())

    built = client._new_client()
    try:
        timeout = built.timeout
        assert timeout.read is None, "读超时必须不设上限，对齐存量与上游"
        assert timeout.connect == client._config.timeout_s
        assert timeout.write == client._config.timeout_s
        assert timeout.pool == client._config.timeout_s
    finally:
        import httpx

        assert isinstance(built, httpx.AsyncClient)
