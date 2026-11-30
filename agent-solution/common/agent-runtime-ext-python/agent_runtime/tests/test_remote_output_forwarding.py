# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long,no-self-use,add-staticmethod-or-classmethod-decorator,redefined-outer-name


"""远端成员中间输出的转发判据（对外兼容 + 遵从上位）。

## 这组判据防的是什么

上游与存量**都逐帧转发**远端成员的中间输出，我方此前不转发：

| 来源 | 事实 |
|---|---|
| 上游 | `openJiuwen/agent-runtime-java` · `service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/RemoteInvocationBatchCoordinator.java:491-499` 的 `memberOutputObserver`——成员每产一个 chunk 即 `forwardRemoteOutput`，`:518-531` 转成 `TYPE_REMOTE_AGENT_OUTPUT` 交父流 |
| 存量 | `openJiuwen/agent-runtime` · `.legacy-oracle/applications/a2a_service/orchestrator/handlers/remote_agent_handler.py:775-779`——每个 artifact 事件经 `_emit_sub_task` 上抛北向，**对外可观察** |
| 我方（修前） | 委派路径 `await` 到全部成员落定后一次性回灌，中间不产出任何块 |

## 并发结构的三条避坑

`agent_runtime/adapters/outbound/interruptible.py:16-24` 逐字记着两次同类尝试的实测失败
（上下文跨任务导致整条执行链失败、队列泵阻塞导致死锁）。本实现据此写死三条：
入队用 `put_nowait` 且队列不设上限、批次在本协程起的任务上跑、收尾只做同步的 `cancel()`。
第三条由本组第三条判据锚住。

## 每条判据怎样会失败

- 转发钩子不接或不调用 → 第一条读不到远端输出帧
- 帧的载荷形态改了 → 第二条读到出处缺项
- 父流提前关闭时不取消批次 → 第三条读到批次任务仍在跑
- 调用器不支持钩子时硬失败 → 第四条红
"""
from __future__ import annotations

import asyncio
from typing import Any

import pytest

from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler


def _is_progress(chunk) -> bool:  # noqa: ANN001
    """是不是成员的**过程输出**帧。

    过程输出与生命周期边界帧（`node_start` / `node_end`）共用 `remote_agent_output`
    这一条帧类型，两者都带内层原始帧，故只能按内层事件名区分——
    按「带不带内层」区分会把两者一起滤掉。
    """
    if chunk.type != QueryChunk.TYPE_REMOTE_AGENT_OUTPUT:
        return False
    source = chunk.data.get("source")
    if isinstance(source, dict) and (source.get("event") or source.get("type")) in ("node_start", "node_end"):
        return False
    return True


REMOTE_PROGRESS = "远端过程输出"


class _DelegatingHandler(ConformingHandler):
    agent_id = "forward-probe"

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        if request.is_resume:
            yield QueryChunk.of_final_answer("父答")
            return
        yield QueryChunk.of_interrupt(
            delegation=RemoteDelegation(
                tool_call_id="c1", agent_id="weather-agent", node_id="n1"
            )
        )


class _ForwardingRunner:
    """批次执行件替身：每个成员先产一帧过程输出，再给结果。"""

    async def complete_resume(  # noqa: ANN201
        self, *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
    ):
        """签名与端口一致；本替身不写影子，没有可删的。"""
        return None

    async def run_batch(
        self,
        delegations,  # noqa: ANN001
        *,
        parent_context_id: str = "",
        parent_task_id: str = "",
        #: 本轮链路标识（需求九）。替身的方法面照端口写——少一个形参，
        #: 真实调用方多传一个就 TypeError，而那与被测行为无关。
        parent_trace_id: str = "",
        agent_id: str = "",
        call_depth: int = 0,
        on_member_output=None, cancel_signal=None, parent_request=None,  # noqa: ANN001
    ) -> dict:
        for delegation in delegations:
            if on_member_output is not None:
                on_member_output(
                    delegation, QueryChunk.of_chunk({"content": REMOTE_PROGRESS})
                )
        return {
            d.tool_call_id: MemberOutcome(
                tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED, content="远端结果"
            )
            for d in delegations
        }


def _drive(runner: Any) -> list:
    async def _run() -> list:
        orchestrator = ServeOrchestrator(_DelegatingHandler(), batch_runner=runner)
        stream = orchestrator.stream_query(ServeRequest(conversation_id="conv-1"))
        return [chunk async for chunk in stream]

    return asyncio.run(_run())


def test_member_progress_reaches_the_parent_stream() -> None:
    """远端成员的过程输出以 `remote_agent_output` 上抛父流。

    修前：委派路径等全部成员落定后一次性回灌，中间不产出任何块。

    **这条判据能失败**：转发钩子不接或不调用立刻转红。
    """
    chunks = _drive(_ForwardingRunner())

    forwarded = [c for c in chunks if _is_progress(c)]
    assert forwarded, f"父流里没有远端输出帧：{[c.type for c in chunks]}"
    assert forwarded[0].data["content"] == REMOTE_PROGRESS
    # 过程输出在父答之前——它是过程，不是结果
    assert chunks.index(forwarded[0]) < len(chunks) - 1


def test_the_forwarded_frame_carries_its_provenance() -> None:
    """转发帧带来源出处：委托关联键与目标。

    出处是这个类型存在的理由——没有它，父智能体分不清哪一帧来自哪个远端。
    形态照上游产出点（`RemoteInvocationBatchCoordinator.java:518-531`）。

    **这条判据能失败**：出处少任一项立刻转红。
    """
    chunks = _drive(_ForwardingRunner())
    forwarded = [c for c in chunks if c.type == QueryChunk.TYPE_REMOTE_AGENT_OUTPUT][0]

    projection = forwarded.data["projection"]
    assert projection["toolCallId"] == "c1"
    assert projection["target"] == "weather-agent"
    assert projection["kind"] == QueryChunk.TYPE_REMOTE_AGENT_OUTPUT


def test_closing_the_parent_stream_cancels_the_batch() -> None:
    """父流提前关闭时，批次任务被取消——不留一个跑到进程退出的任务。

    **收尾只能做同步动作**：生成器被关闭时无法再 `await`
    （`adapters/outbound/interruptible.py:16-24` 记录的第二个坑）。
    故实现里用的是 `task.cancel()`，本条锚的就是它。

    **这条判据能失败**：去掉收尾的取消立刻转红——批次任务会停在未完成状态。
    """
    started = asyncio.Event()

    class _NeverEnding:
        def __init__(self) -> None:
            self.cancelled = False

        async def run_batch(self, delegations, **_kwargs):  # noqa: ANN001, ANN003, ANN201
            started.set()
            try:
                await asyncio.Event().wait()
            except asyncio.CancelledError:
                self.cancelled = True
                raise
            return {}

        async def waiting_member(  # noqa: ANN201
            self, *, parent_task_id: str, agent_id: str, tool_call_id: str,
            targeted_inputs: object = None,
        ):
            """签名与端口一致；本替身没有远端等待点。"""
            return None

        async def release_wait_point(  # noqa: ANN201
            self, *, parent_task_id: str, agent_id: str, tool_call_id: str, claim: str = "",
        ):
            """签名与端口一致；本替身没有被占住的等待点可还。"""
            return None

        async def complete_resume(  # noqa: ANN201
            self, *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
        ):
            """签名与端口一致；本替身不写影子，没有可删的。"""
            return None

    runner = _NeverEnding()
    snapshot: list[bool] = []

    async def _run() -> None:
        orchestrator = ServeOrchestrator(_DelegatingHandler(), batch_runner=runner)
        stream = orchestrator.stream_query(ServeRequest(conversation_id="conv-2"))
        consume = asyncio.ensure_future(stream.__anext__())
        await started.wait()
        # **先取消消费、再关闭生成器**：生成器正在运行时 `aclose()` 直接抛
        #「asynchronous generator is already running」。这一步顺序是判据自身的要求，
        # 不是被测行为的一部分。
        consume.cancel()
        try:
            await consume
        except asyncio.CancelledError:
            pass
        # `aclose` 在异步生成器上运行期存在，而 `AsyncIterator` 的静态签名没有它——
        # 提前关闭父流正是本判据要驱动的动作，抑制只加在这一行。
        await stream.aclose()  # type: ignore[attr-defined]
        await asyncio.sleep(0)  # 让取消传导一轮
        # **快照必须在协程内取**：`asyncio.run` 收尾时会取消所有未完成任务，
        # 等它返回后再看，读到的是「最终被取消了」而不是「收尾处取消了它」——
        # 变异验证当场读出这一点：删掉收尾的取消时，那一版判据一条不红。
        snapshot.append(runner.cancelled)

    asyncio.run(_run())

    assert snapshot == [True], "父流关闭时批次任务没有被取消（收尾处没做取消）"


def test_a_runner_without_the_hook_still_works() -> None:
    """不接转发钩子的批次执行件照常工作——转发是可选能力。

    端口那个参数带默认值，既有实现不传照常跑；只是没有过程输出上抛。

    **这条判据能失败**：把钩子做成必需（不接即抛）立刻转红。
    """

    class _NoHook:
        @staticmethod
        async def complete_resume(  # noqa: ANN205
            *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
        ):
            """签名与端口一致；本替身不写影子，没有可删的。"""
            return None

        @staticmethod
        async def run_batch(delegations, **_kwargs):  # noqa: ANN001, ANN003, ANN201
            return {
                d.tool_call_id: MemberOutcome(
                    tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED, content="结果"
                )
                for d in delegations
            }

    chunks = _drive(_NoHook())

    # **只断言没有过程输出**：生命周期边界帧（`node_start` / `node_end`）由编排层
    # 直接发、不经这个钩子，故它们照常在——那正是「成员发起与收敛的边界与成员
    # 自己产不产出无关」。
    assert not [c for c in chunks if _is_progress(c)]
    assert chunks, "不接钩子的执行件把整条链路弄挂了"


def test_the_shipped_executor_uses_the_contracted_carrier() -> None:
    """**产品自己的执行件**也照契约用事件名位——不是只有「另写的实现」被看管。

    ## 为什么这条与上一条不能互相替代

    上一条验的是「照契约写的实现能被识别」——它构造自己的帧，产品实现改坏了它照样绿。
    独立复核实测：把 `agent_runtime/adapters/outbound/remote/batch_runner.py` 的
    `_lifecycle_start_chunk` 改成把事件名写进 `data`（契约明禁的形态），
    **全量判据 + 13 条部署级 E2E 一条不转红**。

    契约有了、另写的实现被验了，而**产品自己那一份没人看管**——
    这正是「判据锁住零件、没锁住零件被装上」在契约面上的复现。

    **这条判据能失败**：产品执行件把事件名挪出 `of_event` 的事件名位立刻转红。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import _lifecycle_start_chunk

    chunk = _lifecycle_start_chunk(
        RemoteDelegation(tool_call_id="c1", agent_id="sub-x", node_id="n1")
    )

    # 事件名必须在 `of_event` 的事件名位（结果块的 `event_type`），
    # 那是端口契约 `agent_runtime/ports/remote_batch.py` 必须保证清单第五条写明的载体。
    assert chunk.data.get("event_type") == "node_start", (
        f"发起边界帧的事件名不在契约规定的载体上：{chunk.data}"
    )
    assert (chunk.data.get("data") or {}).get("entity_name") == "sub-x", (
        f"发起边界帧没带被调方标识：{chunk.data}"
    )


def test_a_contract_conforming_implementation_is_recognised() -> None:
    """**照端口契约写的另一实现**，其发起边界照样被识别。

    契约（`agent_runtime/ports/remote_batch.py` 的必须保证清单第五条）写明用
    `QueryChunk.of_event("node_start", data={"entity_name": …})` 构造，
    且事件名必须落在事件名位。本条按那条契约写一个**与本仓实现无关**的执行件，
    验编排层认得它。

    上一版契约只说「送出一帧发起边界」而没写载体，于是照契约写的实现（把事件名
    写进 `data`）不被识别——收敛边界归零、事件名在 wire 上丢失（独立复核实测）。

    **这条判据能失败**：编排层改按别的位置识别立刻转红。
    """

    class _ContractRunner:
        """只照端口契约写，不引用本仓执行件的任何内部约定。"""

        @staticmethod
        async def run_batch(delegations, *, on_member_output=None, **_kwargs):  # noqa: ANN001, ANN003, ANN201
            for d in delegations:
                if on_member_output is not None:
                    on_member_output(
                        d,
                        QueryChunk.of_event(
                            "node_start", data={"entity_name": d.agent_id}
                        ),
                    )
            return {
                d.tool_call_id: MemberOutcome(
                    tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED, content="结果"
                )
                for d in delegations
            }

        @staticmethod
        async def waiting_member(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_id: str,
            targeted_inputs: object = None,
        ):
            """签名与端口一致；本替身没有远端等待点。"""
            return None

        @staticmethod
        async def release_wait_point(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_id: str, claim: str = "",
        ):
            """签名与端口一致；本替身没有被占住的等待点可还。"""
            return None

        @staticmethod
        async def complete_resume(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
        ):
            """签名与端口一致；本替身不写影子，没有可删的。"""
            return None

    async def _run() -> list[dict]:
        orchestrator = ServeOrchestrator(
            _DelegatingHandler(), batch_runner=_ContractRunner()
        )
        frames = []
        async for chunk in orchestrator.stream_query(ServeRequest(conversation_id="c1")):
            source = chunk.data.get("source") if chunk.data else None
            if chunk.type == QueryChunk.TYPE_REMOTE_AGENT_OUTPUT and isinstance(source, dict):
                frames.append(source)
        return frames

    frames = asyncio.run(_run())
    starts = [f for f in frames if (f.get("event") or f.get("type")) == "node_start"]
    ends = [f for f in frames if (f.get("event") or f.get("type")) == "node_end"]

    assert starts, (
        f"照契约写的实现，其发起边界没被识别——事件名在 wire 上丢失：{frames}"
    )
    assert starts[0].get("entity_name") == "weather-agent", starts[0]
    assert len(ends) == len(starts), f"{len(starts)} 起 {len(ends)} 收"


def test_host_cancellation_propagates_and_emits_no_frame() -> None:
    """**宿主级撤销**：取消照常向上传播，且**不发边界帧**。

    ## 为什么不发

    `asyncio.CancelledError` 的语义是整条流被拆掉——**同时拆掉的还有帧的唯一消费者**。
    曾有一版在抛出前先送一帧取消边界，独立复核用完整编排链路实测：三种取消形态下
    对外恒 0 条（帧进了一个此后不再被排空的队列）。
    **发一帧到不了的帧，等于对外撒谎**，而代码与台账三处都把它陈述为已是对外形态。

    取消帧该挂的是**协作式取消**，见下一条判据。

    **这条判据能失败**：吞掉取消（不抛）→ `wait_for` 拿到结果而非超时；
    或在抛出前又去发帧 → 帧数不为零。
    """
    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller

    frames: list[QueryChunk] = []

    class _HangingCoordinator:
        cancelled = False

        @staticmethod
        def call(agent_id, message, **_kwargs):  # noqa: ANN001, ANN003, ANN201
            async def _gen():  # noqa: ANN202
                yield QueryChunk.of_chunk({"content": "第一帧"})
                await asyncio.sleep(30)

            return _gen()

    caller = RemoteMemberCaller(_HangingCoordinator())
    delegation = RemoteDelegation(tool_call_id="c1", agent_id="sub", node_id="n1")

    async def _run() -> None:
        await asyncio.wait_for(
            caller(delegation, "", on_output=lambda _d, c: frames.append(c)),
            timeout=0.05,
        )

    with pytest.raises((asyncio.TimeoutError, TimeoutError)):
        asyncio.run(_run())

    ends = [f for f in frames if f.data.get("event_type") == "node_end"]
    assert not ends, (
        f"宿主撤销时发了边界帧——那一帧到不了对外（消费者已被同时拆掉）：{ends}"
    )


def test_cooperative_cancellation_reaches_the_wire_as_the_incumbent_shape() -> None:
    """**协作式取消**：成员归结为取消态，且边界帧以**存量形态**到达对外出口。

    ## 这条走对外出口，不看内部载荷

    上一版从 `RemoteMemberCaller` 的内部钩子收帧、断 `QueryChunk` 的内部字段
    （`f.data["event_type"]`）——三处都踩在假绿形态上：从被测件内部构造入口进、
    断内部形态而非 wire 形态。实测代价：**该判据绿、而产品在对外出口上 0 帧**。

    本条经真实编排链路跑到 `MobileBankChannel.format_event` 的自定义 REST 出口，
    断的是出口上那一帧的字段集与取值——与存量
    `.legacy-oracle/applications/a2a_service/orchestrator/handlers/
    remote_agent_handler.py:840`／`:854` 的 `{"event","status","reason"}` 逐项对照。

    **这条判据能失败**：不据取消位归结、或边界帧形态改动，立刻转红。
    """
    from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel

    class _CancelledRunner:
        """批次执行件替身：成员被协作式取消，返回取消态结果。"""

        @staticmethod
        async def run_batch(delegations, *, on_member_output=None, **_kwargs):  # noqa: ANN001, ANN003, ANN201
            from agent_runtime.domain.remote.delegation import OUTCOME_CANCELED

            for d in delegations:
                if on_member_output is not None:
                    on_member_output(
                        d,
                        QueryChunk.of_event("node_start", data={"entity_name": d.agent_id}),
                    )
            return {
                d.tool_call_id: MemberOutcome(
                    tool_call_id=d.tool_call_id, outcome=OUTCOME_CANCELED, content="用户取消"
                )
                for d in delegations
            }

        @staticmethod
        async def waiting_member(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_id: str,
            targeted_inputs: object = None,
        ):
            """签名与端口一致；本替身没有远端等待点。"""
            return None

        @staticmethod
        async def release_wait_point(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_id: str, claim: str = "",
        ):
            """签名与端口一致；本替身没有被占住的等待点可还。"""
            return None

        @staticmethod
        async def complete_resume(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
        ):
            """签名与端口一致；本替身不写影子，没有可删的。"""
            return None

    async def _run() -> list[dict]:
        orchestrator = ServeOrchestrator(
            _DelegatingHandler(), batch_runner=_CancelledRunner()
        )
        channel = MobileBankChannel()
        out = []
        async for chunk in orchestrator.stream_query(ServeRequest(conversation_id="c1")):
            envelope = channel.format_event(
                chunk, agent_id="root", conversation_id="c1", elapsed=0.0
            )
            if envelope is None:
                continue
            inner = envelope.get("custom_rsp_data") or {}
            if inner.get("event") == "sub_task":
                out.append(inner.get("data") or {})
        return out

    inners = asyncio.run(_run())
    ends = [i for i in inners if i.get("event") == "node_end"]

    assert ends, f"协作式取消在对外出口上没有收敛边界帧：{inners}"
    end = ends[0]
    assert end.get("status") == "cancelled", (
        f"出口上的落态不是存量的 cancelled：{end}"
    )
    assert end.get("reason") == "用户取消", (
        f"出口上的情境键不是存量的 `reason: 用户取消`：{end}"
    )
    assert "error" not in end, f"取消帧带了失败态才有的 `error` 键：{end}"


def test_the_member_caller_forwards_each_frame() -> None:
    """**经真实的成员调用器**验证逐帧转发。

    上面几条用的是批次执行件替身（它自己调钩子），**测不到成员调用器那一层**——
    变异「成员调用器不转发」时它们一条不红。本条直接驱动
    `agent_runtime/adapters/outbound/remote/member_caller.py` 的调用器，
    锚住「远端流的每一帧都经它交给钩子」。

    **这条判据能失败**：把调用器里的转发去掉立刻转红。
    """
    from agent_runtime.adapters.outbound.remote.member_caller import (  # noqa: PLC0415
        RemoteMemberCaller,
    )

    frames = [
        QueryChunk.of_chunk({"content": "第一帧"}),
        QueryChunk.of_chunk({"content": "第二帧"}),
        QueryChunk.of_final_answer("终答"),
    ]

    class _Coordinator:
        @staticmethod
        def call(agent_id, message, **_kwargs):  # noqa: ANN001, ANN003, ANN201
            async def _gen():  # noqa: ANN202
                for frame in frames:
                    yield frame

            return _gen()

    seen: list = []
    caller = RemoteMemberCaller(_Coordinator())
    delegation = RemoteDelegation(tool_call_id="c1", agent_id="remote", node_id="n1")

    asyncio.run(
        caller(delegation, "member-ctx", on_output=lambda d, c: seen.append((d, c)))
    )

    assert [c.content for _, c in seen] == ["第一帧", "第二帧", "终答"], (
        f"成员调用器没有逐帧转发：{[c.content for _, c in seen]}"
    )
    assert all(d is delegation for d, _ in seen), "转发时没带上是哪个委托"


def test_the_forwarded_frame_is_projected_as_a_sub_task_event() -> None:
    """转发帧在自定义 REST 上投射为 `sub_task` 帧，与存量逐帧转发同形。

    ## 这条判据的上一版锁住的是一个错误的期望值

    上一版叫 `test_the_forwarded_frame_is_not_surfaced_to_clients`，断言两条入口都
    **不投射**该类型，理由写着「存量对子智能体族只发 `node_start` / `node_end`
    两个边界事件，不逐帧上抛」，引
    `.legacy-oracle/applications/a2a_service/orchestrator/handlers/
    remote_agent_handler.py:812-816` 与 `:863-867`。

    **那两处是同一个族里的两个端点，中间 90 行外的逐帧转发没被读到**：
    同文 `:964` 是 `await self._emit_sub_task(turn_ctx, path, "agent", frame)`
    ——远端每来一个 artifact 帧就发一次，`node_kind` 正是 `"agent"`。
    它位于 `_drive_sub_agent`（`:899` 定义、`:823` 调用），确属子智能体族。

    **判据锁住违背对外兼容的行为时，比没有判据更坏**：它让每一次正确的修改转红，
    于是正确的改动看起来像是"破坏了测试"。这是本仓第六次遇到这一族。

    **核法**：该文件的 `_emit_sub_task` 共 17 个调用点，逐个看落在哪个族，
    而不是看 grep 命中的那两行。

    **这条判据能失败**：REST 侧退回 `return None` 立刻转红。
    """
    from agent_runtime.adapters.inbound.rest.mobile_bank import (  # noqa: PLC0415
        MobileBankChannel,
    )

    chunk = QueryChunk.of_remote_agent_output(
        "远端过程", batch_id="b", tool_call_id="c1", target="weather-agent"
    )

    envelope = MobileBankChannel().format_event(
        chunk, agent_id="a", conversation_id="cv", elapsed=0.0
    )

    assert envelope is not None, "远端成员的过程输出被丢弃了——客户端整段执行期一帧收不到"
    # **三个键在 `custom_rsp_data` 这一层**；它的 `data` 是内层渲染结果（智能体派），
    # 与存量 `_emit_sub_task` 产出的 `data.{sub_task_path,node_kind,data}` 同构。
    rsp = envelope["custom_rsp_data"]
    assert rsp["event"] == "sub_task", f"不是 sub_task 帧：{rsp}"
    assert rsp["node_kind"] == "agent", "子智能体族的 node_kind 应为 agent"
    assert rsp["sub_task_path"] == ["weather-agent"], (
        f"路径未取远端智能体标识：{rsp['sub_task_path']}"
    )
    assert rsp["data"]["content"] == "远端过程", "远端输出正文没进内层"


def test_the_standard_protocol_entry_still_does_not_enqueue_it() -> None:
    """标准协议入口仍不投射该类型——**存量没有 A2A 入口，这一侧无兼容基线**。

    该类型在执行器里走状态事件分支，而状态事件构造只认 `error` 与 `interrupt`。
    上游把它挂进片段元数据（`ChunkMapper.java:40-45`），我方是否跟进属另一条待定，
    不在本条范围内。

    **这条判据能失败**：状态事件构造开始认这个类型立刻转红。
    """
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import (  # noqa: PLC0415
        result_to_status_event,
    )

    chunk = QueryChunk.of_remote_agent_output(
        "远端过程", batch_id="b", tool_call_id="c1", target="weather-agent"
    )
    assert result_to_status_event(chunk, task_id="t", context_id="x") is None
