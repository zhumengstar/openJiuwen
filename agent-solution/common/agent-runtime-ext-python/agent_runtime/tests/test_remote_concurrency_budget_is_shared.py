# coding: utf-8
# 判据读执行器的在途计数这一内部运行态；与被测件同属本仓、随同一次改动一起变。
# pylint: disable=protected-access

"""远端委派的并发预算与等待队列由执行器上的所有批次共享，预算小于等于 0 拒收（FEAT-004，待修清单 B29）。

## 判什么

1. 并发的两个批次共用一份并发预算：预算 1 时远端同时在跑的调用最多 1 个；
2. 队列容量同样跨批次计：预算 1、队列 0，别的批次占着那 1 个名额时，本批次的委托当场判「队列已满」；
3. 批次被撤销后名额归还：再来的批次照常受理；
4. 预算配 0 或负数：加载配置与直接构造执行器都拒收，不再静默夹成 1。

## 装配

执行器与成员调用器经 `build_remote_batch_runner` 装出（生产装配）；远端协调件是替身，记下同时在跑的调用数，
以事件把住远端答复的时机，不靠睡眠猜调度。

## 期望值从哪来（不由被测代码推出）

用户 2026-09-24 裁定「照 Java：进程级、默认 16、≤0 拒收」。上游 `openJiuwen/agent-runtime-java`
`origin/develop`（41e8543b）`service/agent-service-app/.../orchestrator/`：

- `RemoteInvocationDispatcher`：类文档「Process-wide remote invocation permits and FIFO queue」；`submit` 在
  `running.size() < maxConcurrency` 时发起，否则 `queue.size() < maxQueueSize` 时排队，否则以
  `REMOTE_OVERLOADED`／「Remote invocation queue is full」判失败；由 `HostedRuntimeAutoConfiguration.hostedRemoteDispatcher`
  建一个、所有协调器共用；
- `RemoteInvocationBatchCoordinator.createDispatcher`：`maxConcurrency <= 0` 抛
  「maxConcurrency must be greater than zero」。

## 怎样会失败

并发槽按批次新建（修前形态）：第 1 条读到同时在跑 2 个；队列容量按批次算（修前形态）：第 2 条的第二批被受理；
预算小于等于 0 被夹成 1（修前形态）：第 4 条不抛。
"""
from __future__ import annotations

import asyncio
import pathlib
from typing import Any

import pytest

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner
from agent_runtime.domain.remote.delegation import RemoteDelegation
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import RecordingTaskStore

_QUEUE_FULL = {"code": "REMOTE_OVERLOADED", "content": "Remote invocation queue is full"}


class _Task:
    def __init__(self) -> None:
        self.id = ""
        self.metadata: dict = {}


class _GatedRemote:
    """远端协调件替身：每个调用进来即计入在跑数，等 `release` 置位才答复；`quick` 里的目标不等、当场答复。"""

    def __init__(self, quick: frozenset = frozenset()) -> None:
        self._quick = quick
        self.finished: list[str] = []
        self.release = asyncio.Event()
        self.entered = asyncio.Event()
        self.running = 0
        self.peak = 0
        self.calls: list[str] = []

    def call(  # noqa: ANN201
        self, agent_id, message, *, context_id="", metadata=None,  # noqa: ANN001, ARG002
        session_context=None, on_remote_task_id=None, cancel_signal=None,  # noqa: ANN001, ARG002
        event_rail=None, parts=(), task_id="",  # noqa: ANN001, ARG002
    ):
        self.calls.append(agent_id)

        async def _gen():  # noqa: ANN202
            self.running += 1
            self.peak = max(self.peak, self.running)
            self.entered.set()
            try:
                if agent_id not in self._quick:
                    await self.release.wait()
                yield QueryChunk.of_final_answer(f"answer-from-{agent_id}")
                yield QueryChunk.of_completion(content=f"answer-from-{agent_id}")
            finally:
                self.running -= 1
                self.finished.append(agent_id)

        return _gen()


def _runner(remote: _GatedRemote, **limits: Any) -> RemoteBatchExecutor:
    return build_remote_batch_runner(remote, task_store=RecordingTaskStore(), task_factory=_Task, **limits)


def _batch(runner: RemoteBatchExecutor, parent: str, *agents: str) -> "asyncio.Task[dict]":
    """一个批次，每个目标一个委托；委托关联键为 `call-<父任务>`（单成员）或 `call-<父任务>-<序号>`。"""
    members = [
        RemoteDelegation(
            tool_call_id=f"call-{parent}" if len(agents) == 1 else f"call-{parent}-{index}",
            agent_id=agent, tool_name=agent, node_id=f"n{index}",
        )
        for index, agent in enumerate(agents)
    ]
    return asyncio.ensure_future(
        runner.run_batch(members, parent_context_id=f"ctx-{parent}", parent_task_id=parent, agent_id="local")
    )


async def _settle() -> None:
    """让已就绪的协程各走到下一个等待点（事件循环空转几轮，不计时）。"""
    for _ in range(20):
        await asyncio.sleep(0)


def test_concurrent_batches_share_one_concurrency_budget() -> None:
    """预算 1：两个批次并发，远端同时在跑的调用最多 1 个，两个委托都完成。"""
    async def scenario() -> tuple[int, list[str], list[dict]]:
        remote = _GatedRemote()
        runner = _runner(remote, concurrency=1)
        first, second = _batch(runner, "p1", "sub-a"), _batch(runner, "p2", "sub-b")
        await remote.entered.wait()
        await _settle()
        peak_while_held = remote.peak
        remote.release.set()
        results = await asyncio.gather(first, second)
        return peak_while_held, remote.calls, list(results)

    peak, calls, results = asyncio.run(scenario())

    assert peak == 1, f"预算 1 却同时在跑 {peak} 个：并发槽没有跨批次共享"
    assert sorted(calls) == ["sub-a", "sub-b"], calls
    assert [r[next(iter(r))].outcome for r in results] == ["completed", "completed"], results


def test_queue_capacity_counts_members_of_other_batches() -> None:
    """预算 1、队列 0：别的批次占着那 1 个名额时，本批次的委托当场判「队列已满」、不发起。"""
    async def scenario() -> tuple[Any, list[str], int]:
        remote = _GatedRemote()
        runner = _runner(remote, concurrency=1, queue_limit=0)
        first = _batch(runner, "p1", "sub-a")
        await remote.entered.wait()
        second = _batch(runner, "p2", "sub-b")
        # 判「队列已满」不需要远端答复，第二批应当场结束；给它一个远大于空转的上限，
        # 到点没结束（被受理、在等远端）就放行远端，让它以「完成」结束而使下面的断言转红，不挂住。
        await asyncio.wait({second}, timeout=1.0)
        remote.release.set()
        results = await asyncio.gather(first, second)
        return results[1]["call-p2"], remote.calls, getattr(runner, "_in_flight", 0)

    overloaded, calls, in_flight = asyncio.run(scenario())

    assert {"code": overloaded.error_code, "content": overloaded.content} == _QUEUE_FULL, overloaded
    assert calls == ["sub-a"], f"队列已满的委托仍被发到了远端：{calls}"
    assert in_flight == 0, f"两个批次都结束后在途数应归零，实得 {in_flight}"


def test_a_cancelled_batch_returns_its_budget() -> None:
    """批次的委托还在排队时被撤销：它占的名额归还，在途只剩别的批次那一个；之后照常受理。

    撤销落在排队等待上，成员自己的归还那一步走不到，靠批次收尾一并归还（上游 `stopOwner` 把队列里的调用摘出）。
    怎样会失败：批次收尾不归还余数——撤销之后在途数多出 1，预算 1、队列 1 时后来的批次被判「队列已满」。
    """
    async def scenario() -> tuple[int, Any, int]:
        remote = _GatedRemote()
        runner = _runner(remote, concurrency=1, queue_limit=1)
        holder = _batch(runner, "p1", "sub-a")
        await remote.entered.wait()
        queued = _batch(runner, "p2", "sub-b")
        await _settle()
        queued.cancel()
        await asyncio.gather(queued, return_exceptions=True)
        after_cancel = getattr(runner, "_in_flight", 0)
        later = _batch(runner, "p3", "sub-c")
        await asyncio.wait({later}, timeout=1.0)
        remote.release.set()
        results = await asyncio.gather(holder, later)
        return after_cancel, results[1]["call-p3"], getattr(runner, "_in_flight", 0)

    after_cancel, outcome, at_rest = asyncio.run(scenario())

    assert after_cancel == 1, f"撤销后在途应只剩占着名额的那 1 个，实得 {after_cancel}"
    assert outcome.outcome == "completed", outcome
    assert at_rest == 0, f"全部结束后在途数应归零，实得 {at_rest}"


def test_a_member_that_timed_out_in_the_queue_returns_its_budget_before_its_batch_ends() -> None:
    """预算 1、队列 1：批次甲一个成员占着名额、一个排队超时；甲还没结束时，批次乙的委托应能排进队列。

    上游 `RemoteInvocationDispatcher.expireQueued` 把超时的调用从队列摘出，名额当场空出，不等整批结束。
    排队超时取 0.05 秒，等 0.5 秒（10 倍）再发乙；乙走完准入即放行远端，让它在超时之前拿到名额。
    怎样会失败：排队超时的成员不归还、只在批次收尾归还——乙被判「队列已满」。
    """
    async def scenario() -> tuple[Any, Any]:
        remote = _GatedRemote()
        runner = _runner(remote, concurrency=1, queue_limit=1, queue_timeout_s=0.05)
        first = _batch(runner, "p1", "sub-a-held", "sub-a-waiting")
        await remote.entered.wait()
        await asyncio.sleep(0.5)
        second = _batch(runner, "p2", "sub-b")
        await _settle()   # 乙走完准入：受理即在排队，判过载即已结束
        remote.release.set()
        results = await asyncio.gather(first, second)
        return results[0]["call-p1-1"], results[1]["call-p2"]

    expired, outcome = asyncio.run(scenario())

    assert (expired.error_code, expired.content) == (
        "REMOTE_OVERLOADED", "Remote invocation queue wait timed out"
    ), expired
    assert outcome.outcome == "completed", outcome


def test_a_member_that_finished_returns_its_budget_before_its_batch_ends() -> None:
    """预算 2、队列 0：批次甲两个成员，一个已完成、一个仍在跑；此时批次乙的委托应被受理（在途只剩 1 个）。

    上游 `RemoteInvocationDispatcher.finish` 在每个调用结束时归还名额，不等整批结束。
    怎样会失败：成员结束时不归还、只在批次结束时一并归还——乙被判「队列已满」。
    """
    async def scenario() -> Any:
        remote = _GatedRemote(quick=frozenset({"sub-a-quick"}))
        runner = _runner(remote, concurrency=2, queue_limit=0)
        first = _batch(runner, "p1", "sub-a-quick", "sub-a-held")
        for _ in range(1000):   # 空转到「快的已完成、慢的仍在跑」，有上限、不计时
            if "sub-a-quick" in remote.finished and remote.running == 1:
                break
            await asyncio.sleep(0)
        await _settle()
        assert remote.finished == ["sub-a-quick"] and remote.running == 1, (remote.finished, remote.running)
        second = _batch(runner, "p2", "sub-b")
        await asyncio.wait({second}, timeout=1.0)
        remote.release.set()
        results = await asyncio.gather(first, second)
        return results[1]["call-p2"]

    outcome = asyncio.run(scenario())

    assert outcome.outcome == "completed", outcome


@pytest.mark.parametrize("value", [0, -1])
def test_a_non_positive_budget_is_rejected_by_the_executor(value: int) -> None:
    """直接构造执行器时预算小于等于 0 拒收（此前被夹成 1）。"""
    with pytest.raises(ValueError):
        RemoteBatchExecutor(None, concurrency=value)


@pytest.mark.parametrize("value", [0, -3])
def test_a_non_positive_budget_is_rejected_at_load(tmp_path: pathlib.Path, value: int) -> None:
    """配置文件按权威键名配 `max-concurrency` 为 0 或负数：加载即拒收。"""
    path = tmp_path / "runtime.yaml"
    path.write_text(
        "openjiuwen:\n  service:\n    a2a:\n      remote-invocation:\n"
        f"        max-concurrency: {value}\n",
        encoding="utf-8",
    )
    with pytest.raises(ConfigError):
        ConfigLoader().load(RuntimeConfig, sources=[ConfigSource(kind=SourceKind.FILE, location=str(path))])


def test_a_batch_that_fails_mid_flight_returns_each_members_budget_exactly_once() -> None:
    """成员协程有异常逃出、批次当场失败：每个成员的在途名额恰好归还一次，运行中的跑完才归还（迭代 1 远端与 REST 检视第 4 条）。

    上游 `RemoteInvocationDispatcher.finish` 以 `running.remove(invocation)` 的返回值判是否归还，重复归还是空操作；
    批次失败时 `removeBatch` 只把同批仍在队列里的调用摘掉，运行中的留在 `running` 里直到结束。
    期望值来源：批次失败那一刻在途数等于远端替身自己数到的在跑调用数（名额只随调用结束归还）；全部结束后为 0；
    此时预算 2、队列 1 的准入受理 3 个（上限 = 预算 + 队列），均不由被测代码推出。
    怎样会失败：批次收尾一次扣掉全部余数、成员结束时再各扣一次——失败那一刻在途 0 而远端仍在跑，
    全部结束后在途为负数，准入受理 5 个（检视实测）。
    """
    from agent_runtime.application.remote_batch import RemoteBatchAdmission

    async def scenario() -> tuple[int, int, int, int]:
        remote = _GatedRemote()
        runner = _runner(remote, concurrency=2, queue_limit=1)
        members = [
            RemoteDelegation(tool_call_id=f"call-{agent}", agent_id=agent, tool_name=agent, node_id=agent)
            for agent in ("sub-a", "sub-b", "sub-c")
        ]

        def on_output(delegation: RemoteDelegation, chunk: Any) -> None:  # noqa: ARG001
            if delegation.agent_id == "sub-a":
                raise RuntimeError("forwarding failed")

        batch = asyncio.ensure_future(runner.run_batch(
            members, parent_context_id="ctx-p1", parent_task_id="p1", agent_id="local",
            on_member_output=on_output,
        ))
        with pytest.raises(RuntimeError):
            await batch
        await _settle()
        at_failure = (runner._in_flight, remote.running)
        remote.release.set()
        for _ in range(1000):   # 空转到后台成员都结束，有上限、不计时
            if remote.running == 0:
                break
            await asyncio.sleep(0)
        await _settle()
        at_rest = runner._in_flight
        probe = [
            RemoteDelegation(tool_call_id=f"probe-{index}", agent_id="x", tool_name="x", node_id="x")
            for index in range(10)
        ]
        accepted, _overflow = RemoteBatchAdmission.admit(probe, budget=2, queue_limit=1, in_flight=at_rest)
        return at_failure[0], at_failure[1], at_rest, len(accepted)

    in_flight_at_failure, running_at_failure, at_rest, accepted = asyncio.run(scenario())

    assert running_at_failure >= 1, "场景没搭起来：批次失败时应仍有成员在跑"
    assert in_flight_at_failure == running_at_failure, (
        f"批次失败时在途 {in_flight_at_failure}，远端实际在跑 {running_at_failure}：运行中的名额被提前归还"
    )
    assert at_rest == 0, f"全部结束后在途数应归零，实得 {at_rest}"
    assert accepted == 3, f"预算 2、队列 1 应受理 3 个，实得 {accepted}"


def test_failed_batch_releases_queued_admissions_before_returning() -> None:
    """Java removeBatch removes queued members synchronously; running calls keep their permits."""
    async def scenario() -> tuple[int, int, int]:
        remote = _GatedRemote(quick=frozenset({"sub-a"}))
        runner = _runner(remote, concurrency=2, queue_limit=3)
        members = [
            RemoteDelegation(tool_call_id=name, agent_id=name, tool_name=name, node_id=name)
            for name in ("sub-a", "sub-b", "sub-c", "sub-d", "sub-e")
        ]

        def on_output(delegation: RemoteDelegation, chunk: Any) -> None:  # noqa: ARG001
            if delegation.agent_id == "sub-a":
                raise RuntimeError("forwarding failed")

        try:
            with pytest.raises(RuntimeError, match="forwarding failed"):
                await runner.run_batch(
                    members, parent_context_id="ctx", parent_task_id="p", agent_id="local",
                    on_member_output=on_output,
                )
            at_failure = runner._in_flight
            running_at_failure = remote.running
        finally:
            remote.release.set()
            await _settle()
        return at_failure, running_at_failure, runner._in_flight

    in_flight, running, at_rest = asyncio.run(scenario())
    assert in_flight == running, "only running calls retain admission after batch failure"
    assert at_rest == 0, "queued members must not return their admission twice"


def _load_remote_invocation(tmp_path: pathlib.Path, key: str, raw: str) -> Any:
    path = tmp_path / "runtime.yaml"
    path.write_text(
        f"openjiuwen:\n  service:\n    a2a:\n      remote-invocation:\n        {key}: {raw}\n",
        encoding="utf-8",
    )
    return ConfigLoader().load(
        RuntimeConfig, sources=[ConfigSource(kind=SourceKind.FILE, location=str(path))]
    ).a2a.remote_invocation


@pytest.mark.parametrize(
    ("key", "raw"),
    [
        ("max-concurrency", "2.5"), ("max-concurrency", "true"), ("max-concurrency", ".inf"),
        ("max-queue-size", "false"), ("queue-timeout-seconds", "0.5"), ("max-call-depth", "1.5"),
    ],
)
def test_a_non_integer_limit_is_rejected_at_load_with_its_field_path(
    tmp_path: pathlib.Path, key: str, raw: str
) -> None:
    """整数项配成带小数的数、布尔值或无穷：加载即以 `ConfigError` 拒收、报错带字段路径（迭代 1 远端与 REST 检视第 5 条）。

    上游 Spring 绑定：布尔值、非整数文本绑整数字段转换失败，启动失败。**怎样会失败**：此前 2.5 静默截成 2、
    true 绑成 1、`.inf` 抛 `OverflowError`（逃出加载器声明的 `ConfigError`，不带字段路径）。
    """
    with pytest.raises(ConfigError) as caught:
        _load_remote_invocation(tmp_path, key, raw)
    assert "a2a.remote_invocation" in str(caught.value), str(caught.value)


def test_an_integral_float_still_binds_to_an_integer_limit(tmp_path: pathlib.Path) -> None:
    """整数值写成 `3.0` 照常接受、绑成整数 3（只拒收会改变取值的写法）。"""
    section = _load_remote_invocation(tmp_path, "max-concurrency", "3.0")
    assert section.max_concurrency == 3 and isinstance(section.max_concurrency, int)


@pytest.mark.parametrize("value", [0, -1])
def test_a_non_positive_call_depth_is_rejected_at_load_and_by_the_executor(
    tmp_path: pathlib.Path, value: int
) -> None:
    """深度上限配 0 或负数：加载即拒收，直接构造执行器同样拒收，不再静默夹成 1（迭代 1 远端与 REST 检视第 5 条）。

    与并发预算同类处理（待修清单 B29「小于等于 0 拒收」）。上游没有深度上限这一项，无直接对照。
    **怎样会失败**：此前加载通过、执行器以 `max(1, 值)` 夹成 1，配 0 的部署方以为关掉了远端委派、实际放行一层。
    """
    with pytest.raises(ConfigError) as caught:
        _load_remote_invocation(tmp_path, "max-call-depth", str(value))
    assert "max_call_depth" in str(caught.value), str(caught.value)
    with pytest.raises(ValueError):
        RemoteBatchExecutor(None, max_call_depth=value)
