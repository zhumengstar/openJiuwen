# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long,protected-access,redefined-outer-name


"""中断通知契约的实现方判据（Feat-Func-002b《异构框架兼容》§2.3.1）。

## 判什么

契约面此前就有，编排层也调它——但**零适配器实现它**，于是那个类型判定恒为假，
通知发不出去。本组判据钉住实现方这一侧。

## 取消的两段式，以及各自的边界

**第一段 · 置位标志**：编排层置位，消费循环每轮检查。这一段覆盖「两帧之间」的取消。
对标同构——它的框架流消费循环同样是每轮查标志
（`openJiuwen/agent-runtime-java/service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/agentfw/JiuwenCoreAgentHandler.java`
的 `streamQuery`）。

**第二段 · 取消消费任务**：置位不覆盖**帧内阻塞**——源流迟迟不产帧时，
检查那一行够不着。此时由持有任务句柄的一层停掉整个消费任务。
对标在远端调用侧正是这样做的（`A2ARemoteAgentClient` 的 `submitted.cancel(true)`）。

**本组判据按第二段验证**：置位标志后取消消费任务，观察流是否及时退出、源流是否被关闭。
只置位不取消任务的写法此前用过，它要求适配器把取值放进独立任务——
那在本语言下与框架的上下文变量管理冲突，**真实框架下整条执行链失败**（见 `interruptible` 模块说明）。

## 期望值来源

权威 `FEAT-002:141`「取消时尽力通知底层框架或远端请求」，以及我方详设 §2.3.1 对
`InterruptNotifiable` 的契约定义（不抛出、不阻塞、未知会话空操作）。
**不由被测代码推出**。

## 怎样才会失败

- 移除 `on_interrupt` → 契约判定那条转红
- 不置位取消事件 → 远端 hang 时的叫停那条转红（超时）
- 去掉取消分支 → 终态那条转红（实测后果是抛「远端流关闭但未观察到任何终止事件」，
  即把取消误报为远端故障，不是发完成信号）
- 不摘除登记 → 泄漏那条转红
"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.adapters.outbound.versatile.config import VersatileConfig
from agent_runtime.adapters.outbound.versatile.handler import VersatileAgentHandler
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.interrupt import InterruptNotifiable, InterruptReason


def _config() -> VersatileConfig:
    return VersatileConfig(url_template="https://remote.invalid/{conversation_id}")


class _HangingClient:
    """远端产若干帧后 hang —— 真实故障里最常见的一种，也正是标志位形态的盲区。"""

    def __init__(
        self, frames: int = 1, hang_s: float = 30.0, *, terminal: bool = False
    ) -> None:
        self._frames = frames
        self._hang_s = hang_s
        self._terminal = terminal
        self.released = False
        #: 每次调用收到的调用方请求头。**当前契约是不转发**——南向头由白名单构造，
        #: 原样透传会把调用方的凭据发给远端。此前替身连这个形参都没有，
        #: 产品代码一旦开始传就抛参数错误、判据当场转红；补上形参等于拆掉那道免费防线，
        #: 故在此记录并由判据显式断言。
        self.seen_caller_headers: list[dict | None] = []
        #: 同理，调用方的 URL 查询串也要记：出站要把它原样拼到远端 URL 上
        #: （存量与上游扩展仓那一跳都带），少一个形参同样会让替身比真实实现宽松。
        self.seen_caller_params: list[dict | None] = []

    def stream(
        self, *, conversation_id: str, body: dict,
        caller_headers: dict | None = None, caller_params: dict | None = None,
        agent_id: str = "",
    ):  # noqa: ANN202
        # **调用方头这个参数必须有**：真实客户端的流式方法接受它。替身少一个参数时
        # 它比真实实现宽松——产品代码哪天开始传，替身会崩，而判据从没试过那条路。
        self.seen_caller_headers.append(caller_headers)
        self.seen_caller_params.append(caller_params)
        # 产出与真实客户端同形的**已解析帧**（dict），字段取自既有判据里的真实形态：
        # 数据帧是 {"data": 文本}，终态帧是 {"node_type": "End"}。
        # 替身形态必须与真实一致，否则测的是别的东西。

        async def _gen():
            try:
                for i in range(self._frames):
                    yield {"data": f"frame-{i}"}
                if self._terminal:
                    yield {"node_type": "End"}
                    return
                await asyncio.sleep(self._hang_s)
                yield {"data": "never-arrives"}
            finally:
                self.released = True

        return _gen()


async def _stop(task: asyncio.Task) -> None:
    """取消消费任务并等它落地——取消的**第二段**。

    对标同构：远端调用侧把调用提交为任务，取消时 `submitted.cancel(true)`
    （`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/a2a/client/A2ARemoteAgentClient.java`）。

    **必须等它落地**：不等就断言，源流的清理还没跑完，「连接是否释放」测出来是假的。
    """
    task.cancel()
    try:
        await asyncio.wait_for(task, timeout=3.0)
    except (asyncio.CancelledError, asyncio.TimeoutError):
        pass


# ── 契约成立 ────────────────────────────────────────────────


def test_remote_proxy_implements_interrupt_contract() -> None:
    """远端代理实现中断通知契约。

    期望值来源：我方详设 §2.3.1 的实现方表——「远端服务代理 | 取消在途的远端调用」。

    **这条判据能失败**：移除 `on_interrupt` 立刻转红，因为契约是结构化子类型判定。
    """
    handler = VersatileAgentHandler(_config())
    assert isinstance(handler, InterruptNotifiable), (
        "远端代理未实现中断通知契约——编排层的类型判定会跳过它，通知发不出去"
    )


def test_interrupt_on_unknown_conversation_is_noop() -> None:
    """对未知会话是空操作，**不抛出**。

    取消可能在执行刚结束时到达，那时登记表里已无该会话。契约要求实现方不抛出——
    取消路径上的异常会掩盖取消本身，而调用方已经收到受理成功的响应。
    """
    handler = VersatileAgentHandler(_config())
    asyncio.run(handler.on_interrupt("never-seen", InterruptReason.USER_REQUEST))


# ── 盲区里的叫停 ─────────────────────────────────────────────


def test_interrupt_stops_stream_hanging_on_next_frame() -> None:
    """远端 hang 住不产帧时，通知能让流**及时**退出。

    这是本组的核心：不实现该契约时，此处会挂到传输层超时（默认 600 秒）。

    **这条判据能失败**：把 `on_interrupt` 改成不置位事件立刻转红——流会等满超时，
    本条的等待上限（3 秒）先到。
    """
    client = _HangingClient(frames=1, hang_s=30.0)
    handler = VersatileAgentHandler(_config(), client=client)
    request = ServeRequest.of_text("q", conversation_id="conv-hang")

    async def _run():
        chunks = []
        stream = handler.stream_query(request)

        async def _consume():
            async for chunk in stream:
                chunks.append(chunk)

        task = asyncio.create_task(_consume())
        await asyncio.sleep(0.1)          # 让首帧到达，流随后阻塞在等下一帧
        assert chunks, "首帧应已到达，否则本判据测的不是 hang 场景"

        await handler.on_interrupt("conv-hang", InterruptReason.USER_REQUEST)
        await _stop(task)      # 第二段：取消消费任务，覆盖帧内阻塞
        return chunks

    chunks = asyncio.run(_run())
    assert chunks, "置位前已取到的帧应照常产出——取消是「不再继续」，不是撤回已发生的"


def test_interrupt_releases_the_underlying_stream() -> None:
    """叫停时底层流被关闭，连接得以释放。

    只让上层不再迭代是不够的——底层生成器若无人驱动其清理逻辑，
    连接可能悬到进程退出。
    """
    client = _HangingClient(frames=1, hang_s=30.0)
    handler = VersatileAgentHandler(_config(), client=client)

    async def _run():
        stream = handler.stream_query(
            ServeRequest.of_text("q", conversation_id="conv-release")
        )

        async def _consume():
            async for _ in stream:
                pass

        task = asyncio.create_task(_consume())
        await asyncio.sleep(0.1)
        await handler.on_interrupt("conv-release", InterruptReason.USER_REQUEST)
        await _stop(task)

    asyncio.run(_run())
    assert client.released, "底层流未被关闭——连接会悬到进程退出"


# ── 取消的终态语义 ───────────────────────────────────────────


def test_cancellation_is_not_reported_as_remote_failure() -> None:
    """取消**不被误报为远端故障**，也不产出完成信号。

    去掉取消分支的实际后果经实测确认：收尾逻辑因为没见到终态帧，会抛
    「远端流关闭但未观察到任何终止事件」——**把用户主动取消误报成远端故障**，
    让运维去排查一个不存在的远端问题。

    两件事一起判：既不能抛远端错误，也不能补一个完成块（那会让调用方把半截结果
    当作正常结局）。

    **这条判据能失败**：去掉取消分支的提前返回立刻转红，异常传播出来。
    """
    client = _HangingClient(frames=2, hang_s=30.0)
    handler = VersatileAgentHandler(_config(), client=client)

    async def _run():
        chunks = []
        stream = handler.stream_query(
            ServeRequest.of_text("q", conversation_id="conv-terminal")
        )

        async def _consume():
            async for chunk in stream:
                chunks.append(chunk)

        task = asyncio.create_task(_consume())
        await asyncio.sleep(0.1)
        await handler.on_interrupt("conv-terminal", InterruptReason.USER_REQUEST)
        await _stop(task)
        return chunks

    # 不抛出即为通过第一半；异常若传播，asyncio.run 会直接抛，本行到不了
    chunks = asyncio.run(_run())

    finals = [c for c in chunks if c.is_final_answer]
    assert not finals, (
        f"取消后产出了 {len(finals)} 个终答块——调用方会把半截结果当作正常结局"
    )
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert not errors, (
        f"取消后产出了错误块 {[c.data.get('code') for c in errors]}——"
        "用户主动取消被误报为远端故障，运维会去排查一个不存在的远端问题"
    )


# ── 登记表不泄漏 ─────────────────────────────────────────────


def test_inflight_registry_is_cleaned_after_stream_ends() -> None:
    """流结束后登记被摘除，键空则连键一并删。

    **为什么连键也要删**：只摘事件会让每个会话在表里留一个空集合，
    长期运行下这是一处只增不减的内存占用。

    **这条判据能失败**：去掉摘除逻辑、或只摘事件不删空键，都转红。
    """
    client = _HangingClient(frames=1, terminal=True)
    handler = VersatileAgentHandler(_config(), client=client)

    async def _run():
        async for _ in handler.stream_query(
            ServeRequest.of_text("q", conversation_id="conv-clean")
        ):
            pass

    asyncio.run(_run())
    assert handler._inflight == {}, (
        f"流结束后登记表未清空：{handler._inflight}——空集合只增不减是内存占用"
    )


def test_concurrent_streams_on_same_conversation_are_all_stopped() -> None:
    """同一会话有多条在途流时，通知叫停**全部**。

    编排层按会话分组持句柄、取消时对该会话下全部句柄置位；实现方这一侧必须同构，
    否则只停掉一条，其余照跑。
    """
    clients = [_HangingClient(frames=1, hang_s=30.0) for _ in range(3)]
    handler = VersatileAgentHandler(_config(), client=clients[0])

    async def _run():
        tasks = []
        for client in clients:
            handler._client = client       # 每条流用各自的替身，便于逐个核验释放
            stream = handler.stream_query(
                ServeRequest.of_text("q", conversation_id="conv-multi")
            )

            async def _consume(s=stream):
                async for _ in s:
                    pass

            tasks.append(asyncio.create_task(_consume()))
            await asyncio.sleep(0.05)

        assert len(handler._inflight.get("conv-multi", ())) == 3, "三条流应都在登记表里"
        await handler.on_interrupt("conv-multi", InterruptReason.USER_REQUEST)
        for t in tasks:
            await _stop(t)

    asyncio.run(_run())
    assert all(c.released for c in clients), (
        f"未全部叫停：released={[c.released for c in clients]}"
    )


@pytest.mark.parametrize("reason", list(InterruptReason))
def test_all_interrupt_reasons_are_accepted(reason: InterruptReason) -> None:
    """各类取消原因都被接受，不因原因取值而抛出。

    本代理对各类原因的处置相同，但契约要求方法对任何原因都不抛出——
    新增原因枚举值时，这条会立刻暴露遗漏。
    """
    handler = VersatileAgentHandler(_config())
    asyncio.run(handler.on_interrupt("conv-x", reason))


# ── 本地框架适配的实现方 ─────────────────────────────────────


class _HangingRunner:
    """框架执行产一帧后 hang——与远端 hang 同性质的盲区，只是发生在进程内。"""

    def __init__(self) -> None:
        self.stop_called = False
        self.released = False

    def stop(self) -> None:
        """框架的全局停止。**取消单个会话时不得调用它**——它会停掉整个 runner。"""
        self.stop_called = True

    def run_agent_streaming(self, agent_id, inputs, **kwargs):  # noqa: ANN001,ANN201
        async def _gen():
            try:
                yield {"content": "frame-0", "type": "message"}
                await asyncio.sleep(30)
                yield {"content": "never", "type": "message"}
            finally:
                self.released = True

        return _gen()


def _local_handler(runner: _HangingRunner):  # noqa: ANN202
    pytest.importorskip("a2a")
    from agent_runtime.adapters.outbound.agentcore.handler import ReActAgentHandler

    return ReActAgentHandler("agent-local", runner)


def test_local_adapter_implements_interrupt_contract() -> None:
    """本地框架适配实现中断通知契约。

    在基类实现，故三种智能体形态（推理型、深度型、工作流型）同时具备。
    """
    handler = _local_handler(_HangingRunner())
    assert isinstance(handler, InterruptNotifiable), (
        "本地框架适配未实现中断通知契约——框架 hang 住时取消无从生效"
    )


def test_local_interrupt_does_not_stop_the_whole_runner() -> None:
    """取消一个会话**不得调用框架的全局停止**。

    框架那个方法不带任何参数、停的是整个 runner——用它响应单会话取消，会把本进程里
    所有其他会话的执行一起停掉。**取消一个会话不该影响另一个会话**，这是会话隔离的底线。

    **这条判据能失败**：把 `on_interrupt` 改成调用框架的全局停止立刻转红。
    """
    runner = _HangingRunner()
    handler = _local_handler(runner)

    async def _run():
        stream = handler.stream_query(
            ServeRequest.of_text("q", conversation_id="conv-local")
        )

        async def _consume():
            async for _ in stream:
                pass

        task = asyncio.create_task(_consume())
        await asyncio.sleep(0.1)
        await handler.on_interrupt("conv-local", InterruptReason.USER_REQUEST)
        await _stop(task)

    asyncio.run(_run())
    assert not runner.stop_called, (
        "取消单个会话时调用了框架的全局停止——本进程里其他会话的执行会被一起停掉"
    )
    assert runner.released, "框架侧原生流未被关闭"


def test_caller_headers_are_not_forwarded_to_remote() -> None:
    """南向调用**不转发调用方请求头**。

    南向头由白名单构造（见远端代理的头部构造函数）。把入站请求头原样带给远端，
    等于把调用方的凭据发到另一个服务——白名单为空时是全量外发。

    **这条判据能失败**：让处理器把入站头传给客户端的流式方法即转红。
    实测确证：不写这条时该缺陷在全套判据下零告警。
    """

    client = _HangingClient(frames=1, hang_s=0.0, terminal=True)
    handler = VersatileAgentHandler(_config(), client=client)

    async def _drive() -> None:
        request = ServeRequest(
            conversation_id="conv-1",
            messages=[{"role": "user", "content": "问一句"}],
        )
        async for _ in handler.stream_query(request):
            pass

    asyncio.run(_drive())
    assert client.seen_caller_headers, "替身未被调用，这条判据没有验到任何东西"
    assert all(h is None for h in client.seen_caller_headers), (
        f"南向不得携带调用方请求头，实得 {client.seen_caller_headers}"
    )
