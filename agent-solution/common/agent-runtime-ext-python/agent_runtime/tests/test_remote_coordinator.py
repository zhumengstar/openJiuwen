# coding: utf-8

"""FEAT-004 RemoteCallCoordinator 远程调用编排（裸；注入 fake RemoteAgentClient）。

验单一控制面边界:可用→驱动、不可用→失败、metadata 白名单转发、取消级联、超时孤儿取消、
嵌套护栏。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig, RemoteEndpoint
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
from agent_runtime.domain.result import QueryChunk


class _FakeRemoteClient:
    def __init__(self, results, delay=0.0):
        self._results = results
        self._delay = delay
        self.cancelled = False
        self.metadata = None

    async def stream(self, message, *, context_id="", metadata=None):
        self.metadata = metadata
        for r in self._results:
            if self._delay:
                await asyncio.sleep(self._delay)
            yield r

    async def cancel(self):
        self.cancelled = True


def _dir_with(agent_id="planner", available=True):
    d = RemoteAgentDirectory()
    if available:
        d.mark_available(agent_id, "https://planner/a2a/", [{"id": "plan"}])
    else:
        d.mark_unavailable(agent_id)
    return d


def _collect(agen):
    async def run():
        return [r async for r in agen]

    return asyncio.run(run())


def test_available_drives_client():
    client = _FakeRemoteClient(
        [QueryChunk.of_event("thought", content="想"), QueryChunk.of_final_answer("答")]
    )
    coord = RemoteCallCoordinator(
        RemoteAgentConfig(endpoints=(RemoteEndpoint("planner", "https://planner/a2a/"),)),
        _dir_with(),
        lambda url, **_: client,
    )
    results = _collect(coord.call("planner", "查询"))
    assert [r.type for r in results] == [QueryChunk.TYPE_CHUNK, QueryChunk.TYPE_CHUNK]


def test_unavailable_fails():
    coord = RemoteCallCoordinator(RemoteAgentConfig(), _dir_with(available=False), lambda u, **_: None)
    results = _collect(coord.call("planner", "q"))
    assert results[0].type == QueryChunk.TYPE_ERROR
    assert results[0].code == "REMOTE_UNAVAILABLE"


def test_metadata_whitelist_forwarded():
    client = _FakeRemoteClient([QueryChunk.of_final_answer("ok")])
    coord = RemoteCallCoordinator(
        RemoteAgentConfig(
            endpoints=(RemoteEndpoint("planner", "https://planner/a2a/", forward_metadata_keys=("trace_id",)),)
        ),
        _dir_with(),
        lambda url, **_: client,
    )
    _collect(coord.call("planner", "q", metadata={"trace_id": "x", "secret": "leak"}))
    assert client.metadata == {"trace_id": "x"}  # secret 不转发


def test_cancel_cascades_and_stops():
    client = _FakeRemoteClient(
        [QueryChunk.of_event("a", content="1"), QueryChunk.of_event("b", content="2")]
    )
    coord = RemoteCallCoordinator(
        RemoteAgentConfig(endpoints=(RemoteEndpoint("planner", "https://planner/a2a/"),)),
        _dir_with(),
        lambda url, **_: client,
    )

    # **取消标志按调用传入，不是协调器的实例状态**：置位方是编排层的在途流句柄，
    # 协调器只查不改（`agent_runtime/ports/remote.py` 的 `CancellationSignal`）。
    class _Signal:
        cancelled = False

    signal = _Signal()

    async def run():
        got = []
        async for r in coord.call("planner", "q", cancel_signal=signal):
            got.append(r)
            signal.cancelled = True  # 第一条后取消
        return got

    got = asyncio.run(run())
    assert len(got) == 1  # 取消后停止消费
    assert client.cancelled is True  # 级联 CancelTask


def test_call_without_signal_runs_to_completion():
    """不传取消标志时照常跑完——取消是可选的调用要素，不是必填项。

    与它相对的一条在 `test_cooperative_cancel_reaches_the_wire`：**传了**标志且置位时，
    成员必须归结为取消态而非完成态。两条合起来锁住「标志决定落态」这一条因果，
    单有任一条都锁不住：只有本条时不传标志同样是绿的，只有那条时看不出标志是必要条件。
    """
    client = _FakeRemoteClient(
        [QueryChunk.of_event("a", content="1"), QueryChunk.of_event("b", content="2")]
    )
    coord = RemoteCallCoordinator(
        RemoteAgentConfig(endpoints=(RemoteEndpoint("planner", "https://planner/a2a/"),)),
        _dir_with(),
        lambda url, **_: client,
    )
    got = _collect(coord.call("planner", "q"))
    assert len(got) == 2
    assert client.cancelled is False


def test_timeout_fails_and_cancels_orphan():
    client = _FakeRemoteClient([QueryChunk.of_final_answer("late")], delay=0.2)
    coord = RemoteCallCoordinator(
        RemoteAgentConfig(endpoints=(RemoteEndpoint("planner", "https://planner/a2a/", timeout_s=0.05),)),
        _dir_with(),
        lambda url, **_: client,
    )
    results = _collect(coord.call("planner", "q"))
    assert results[-1].type == QueryChunk.TYPE_ERROR
    assert results[-1].code == "REMOTE_TIMEOUT"
    assert client.cancelled is True  # 孤儿远端任务取消


def test_nested_call_unsupported():
    """**真的在一次调用之内**再发起调用时被拒。

    此前这条判据直接置实例字段来「模拟已在调用中」——那模拟不出嵌套与并发的区别，
    而护栏正是在这个区别上出过错：多成员批次共用一个协调件、成员并发在途，
    被误判成嵌套，于是整批只有第一个成员发得出去（独立验证实测确证）。

    改为真嵌套：在消费外层结果流的过程中发起内层调用。

    **这条判据能失败**：护栏去掉即转红。
    """
    coord = RemoteCallCoordinator(
        RemoteAgentConfig(endpoints=(RemoteEndpoint("planner", "https://planner/a2a/"),)),
        _dir_with(),
        lambda url, **_: _FakeRemoteClient([QueryChunk.of_event("answer", content="外层")]),
    )

    async def _drive():
        inner: list = []
        async for _ in coord.call("planner", "q-outer"):
            # 外层尚未结束，此刻发起的就是真嵌套
            async for chunk in coord.call("planner", "q-inner"):
                inner.append(chunk)
        return inner

    results = asyncio.run(_drive())
    assert results and results[0].code == "REMOTE_NESTED_UNSUPPORTED", (
        f"真嵌套未被拒：{results}"
    )


def test_concurrent_calls_are_not_treated_as_nested():
    """**并发**的多次调用不算嵌套——它们各自独立在途。

    这是上一条的反面，也是护栏此前出错的地方：多成员批次共用一个协调件，
    成员并发发起时若被判成嵌套，整批只有第一个成员发得出去。

    **这条判据能失败**：护栏改回实例字段即转红。
    """
    coord = RemoteCallCoordinator(
        RemoteAgentConfig(endpoints=(RemoteEndpoint("planner", "https://planner/a2a/"),)),
        _dir_with(),
        # **带延迟**：替身瞬间产完帧时四路调用实际是串行跑完的，
        # 「并发」这个条件根本没成立——实测过，那时护栏用实例字段也不会转红。
        lambda url, **_: _FakeRemoteClient(
            [QueryChunk.of_event("answer", content="ok")], delay=0.01
        ),
    )

    async def _one(tag: str) -> list:
        return [c async for c in coord.call("planner", tag)]

    async def _drive():
        return await asyncio.gather(*(_one(f"q-{i}") for i in range(4)))

    batches = asyncio.run(_drive())
    for index, chunks in enumerate(batches):
        codes = [getattr(c, "code", "") for c in chunks]
        assert "REMOTE_NESTED_UNSUPPORTED" not in codes, (
            f"并发的第 {index} 次调用被误判成嵌套：{codes}"
        )


def test_early_exit_does_not_leak_nested_guard():
    """消费方**提前退出流**后，嵌套护栏不残留。

    护栏是在异步生成器里置的。消费方 `break` 时生成器不会立即关闭，收尾推迟到
    回收时在另一个上下文里跑——用令牌复位会抛「令牌创建于不同上下文」，
    而那个异常又打断同一收尾块里的其余动作，护栏于是残留为真：
    **该执行流后续所有远端调用都被误判成嵌套**。实测确证过。

    **这条判据能失败**：复位改回用令牌即转红。
    """
    coord = RemoteCallCoordinator(
        RemoteAgentConfig(endpoints=(RemoteEndpoint("planner", "https://planner/a2a/"),)),
        _dir_with(),
        lambda url, **_: _FakeRemoteClient(
            [QueryChunk.of_event("answer", content=str(i)) for i in range(5)], delay=0.001
        ),
    )

    async def _drive():
        # **按生产形态收尾**：两个生产消费点要么完整消费到底、要么在收尾块里关闭流。
        # 裸 `break` 且不关闭是测试写法——那时异步生成器的收尾推迟到回收，标记残留，
        # 属已登记的残余（处置方向：护栏的生命周期交给调用方而非生成器自身）。
        gen = coord.call("planner", "q-1")
        try:
            async for _ in gen:
                break
        finally:
            await gen.aclose()
        return [c async for c in coord.call("planner", "q-2")]

    results = asyncio.run(_drive())
    codes = [getattr(c, "code", "") for c in results]
    assert "REMOTE_NESTED_UNSUPPORTED" not in codes, (
        f"提前退出后护栏残留，后续独立调用被误判成嵌套：{codes}"
    )


def test_concurrent_calls_get_their_own_remote_task_id():
    """并发调用各自拿到**自己的**远端任务标识。

    远端标识若从一个被复用的传输件实例上读，后发起的会覆盖先发起的——
    成员随即被登记上别人的标识，回调认领因此认错成员。实测确证过
    （一路调用拿到了另一路的标识）。

    **这条判据能失败**：传输件改回按端点复用同一个包装件即转红。
    """
    class _PerCallClient:
        """按调用建的传输件：标识由本次调用的消息决定。"""

        def __init__(self, tag_holder: dict) -> None:
            self.remote_task_id = ""
            self._holder = tag_holder

        async def stream(self, message, *, context_id="", metadata=None):  # noqa: ANN001,ANN201
            self.remote_task_id = f"REMOTE-{message}"
            await asyncio.sleep(0.01)
            yield QueryChunk.of_final_answer("ok")

        @staticmethod
        async def cancel() -> None:
            ...

    holder: dict = {}
    coord = RemoteCallCoordinator(
        RemoteAgentConfig(endpoints=(RemoteEndpoint("planner", "https://planner/a2a/"),)),
        _dir_with(),
        lambda url, **_: _PerCallClient(holder),   # 每次调用一个新实例
    )

    seen: dict[str, list] = {}

    async def _one(tag: str) -> None:
        captured: list = []
        async for _ in coord.call("planner", tag, on_remote_task_id=captured.append):
            pass
        seen[tag] = captured

    async def _drive():
        await asyncio.gather(_one("A"), _one("B"))

    asyncio.run(_drive())
    assert seen["A"] == ["REMOTE-A"], f"A 拿到了别人的标识：{seen}"
    assert seen["B"] == ["REMOTE-B"], f"B 拿到了别人的标识：{seen}"
