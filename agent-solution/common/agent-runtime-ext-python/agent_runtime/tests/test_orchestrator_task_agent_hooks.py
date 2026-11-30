# coding: utf-8

"""编排器的任务对象钩子（Feat-DFX-002b §4.1.1 第 8 步、§4.1.3）。

## 判据对象

`ServeOrchestrator` 在**登记在途流句柄之后、`try` 之内**取任务对象，在 `finally` 里还；
取失败（`TaskAgentRejected`）时把结构化拒绝转成**一个**错误帧、且不启动执行；处理器不实现
`TaskScopedHandler` 时两个钩子都不发生（既有行为逐字不变）。

## 为什么这些判据不能只判处理器

处理器的 `prepare_task`／`complete_task` 各自单测绿，不等于编排器会调它们。此前同类缺口
（准入控制）就是这样漏的：能力实现了、装配没接、回归里两边读数相同。

## 期望值来源

- 拒绝帧的字段来源：详设 §4.1.1「取失败时把 `TaskAgentRejected` 转成错误帧」，码与
  可重试位逐项取自异常（判据 F25）。
- 「还的调用恒有、拒绝路径令牌为 `None`」：同节第 8 步与 F25 的验收列。
- 取消落在销毁等待期间时句柄照样注销：同节第 8 步（F32（b））——嵌套 `try/finally`，
  不得写成同一 `finally` 里的顺序语句。
"""

from __future__ import annotations

import asyncio
from typing import Any

import pytest

from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.task_agent import TaskAgentRejected


class _TaskScopedHandler:
    """实现 `TaskScopedHandler` 的处理器替身：记录取／还，执行流可编排。"""

    agent_id = "hooked-agent"
    priority = 0

    def __init__(
        self,
        *,
        reject: bool = False,
        chunks: tuple[QueryChunk, ...] = (),
        complete_raises: BaseException | None = None,
    ) -> None:
        self._reject = reject
        self._chunks = chunks
        self._complete_raises = complete_raises
        self.prepared: list[Any] = []
        self.completed: list[Any] = []
        self.executed = 0

    @staticmethod
    def is_healthy() -> bool:
        return True

    async def start(self) -> None:
        return None

    async def stop(self) -> None:
        return None

    async def clear_session(self, conversation_id: str) -> None:  # noqa: ARG002
        return None

    async def query(self, ctx: Any):  # noqa: ARG002
        raise AssertionError("本判据只驱动 stream_query")

    async def prepare_task(self, ctx: ServeRequest) -> object | None:  # noqa: ARG002
        if self._reject:
            raise TaskAgentRejected(
                "Conversation busy: another task is still running for this conversation",
                code="CONVERSATION_BUSY",
                retryable=True,
            )
        token = object()
        self.prepared.append(token)
        return token

    async def complete_task(self, token: object | None) -> None:
        self.completed.append(token)
        if self._complete_raises is not None:
            raise self._complete_raises

    async def stream_query(self, ctx: ServeRequest):  # noqa: ARG002
        self.executed += 1
        for chunk in self._chunks:
            yield chunk


class _PlainHandler(_TaskScopedHandler):
    """不实现 `TaskScopedHandler` 的处理器：两个钩子都不该被召唤。"""

    prepare_task = None  # type: ignore[assignment]
    complete_task = None  # type: ignore[assignment]


def _request(conversation_id: str = "c1") -> ServeRequest:
    return ServeRequest.of_text("hi", conversation_id=conversation_id)


async def _drain(stream) -> list[QueryChunk]:
    return [chunk async for chunk in stream]


async def _slot_is_free(handler: Any, conversation_id: str = "c1") -> bool:
    """同一会话**再取一次**令牌必须拿得到：说明上一轮真把令牌还回去了。

    **判据形态**：早前这几处直接读 `handler._task_leases`（私有表）。详设第 12 章 F26 的判据栏
    写的是「`prepare_task`、`complete_task` 各 1 次；`create` 1、`destroy` 1」，并未要求读私有表，
    故改成行为判据：残留的令牌会让同一会话被判忙、这里就取不到——鉴别力等价，且不再越界读私有成员。
    取到后立刻还回去，不留副作用（此前 `created`／`destroyed` 的配平已断言过）。
    """
    token = await handler.prepare_task(_request(conversation_id))
    if token is None:
        return False
    await handler.complete_task(token)
    return True


@pytest.mark.asyncio
async def test_f25_rejection_becomes_one_error_frame_and_still_returns_none():
    """F25：拒绝 → 恰一个错误帧，字段与异常一致；处理器执行体未被调用；还的调用令牌为 `None`。"""
    handler = _TaskScopedHandler(reject=True)
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    chunks = await _drain(orchestrator.stream_query(_request()))

    assert len(chunks) == 1, f"只该一个错误帧：{[c.type for c in chunks]}"
    frame = chunks[0]
    assert frame.type == frame.TYPE_ERROR
    assert frame.message == (
        "Conversation busy: another task is still running for this conversation"
    )
    assert frame.code == "CONVERSATION_BUSY"
    assert frame.retryable is True
    assert handler.executed == 0, "取失败不得启动执行"
    assert handler.completed == [None], "还的调用恒有，拒绝路径的令牌为 None"


@pytest.mark.asyncio
async def test_take_and_return_bracket_one_stream():
    """正常一轮：取一次、还一次，且还的是取到的那个对象。"""
    handler = _TaskScopedHandler(chunks=(QueryChunk.of_final_answer("ok"),))
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    await _drain(orchestrator.stream_query(_request()))

    assert handler.executed == 1
    assert len(handler.prepared) == 1
    assert handler.completed == handler.prepared, "还的必须是取到的那个对象"


@pytest.mark.asyncio
async def test_f28_plain_handler_sees_no_hooks():
    """F28：处理器不实现 `TaskScopedHandler` 时不调用任何钩子，执行照常。"""
    handler = _PlainHandler(chunks=(QueryChunk.of_final_answer("ok"),))
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    chunks = await _drain(orchestrator.stream_query(_request()))

    assert handler.executed == 1
    assert [c.type for c in chunks] == [QueryChunk.TYPE_CHUNK]


@pytest.mark.asyncio
async def test_f32b_cancel_during_destroy_wait_still_unregisters_the_handle():
    """F32（b）：`complete_task` 在销毁等待期间被取消 → `CancelledError` 逸出，
    **在途流登记表照样归零**。

    **为什么必须是嵌套 `try/finally`**：写成同一 `finally` 里的两条顺序语句时，
    `complete_task` 抛 `CancelledError` 会跳过注销，登记表留下 1 条，关停排水永远等不到零
    （详设第 8 步；上游 `9d18ef48` 同形修法）。

    **能红的改法**：把 `complete_task` 与注销写成同一 `finally` 的顺序语句。
    """
    handler = _TaskScopedHandler(
        chunks=(QueryChunk.of_final_answer("ok"),),
        complete_raises=asyncio.CancelledError(),
    )
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    with pytest.raises(asyncio.CancelledError):
        await _drain(orchestrator.stream_query(_request()))

    assert orchestrator.active_streams.active_count() == 0, (
        "取消从还的那一步逸出时，注销仍必须执行（否则句柄泄漏、排水等不到零）"
    )


# ── F32（a）：销毁挂起期间同会话再请求 ─────────────────────────────


class _Card:
    def __init__(self, agent_id: str) -> None:
        self.id = agent_id


class _RealTaskAgent:
    """配工厂时的任务对象替身：卡片标识与处理器一致，`stream` 为空流。"""

    def __init__(self, agent_id: str) -> None:
        self.card = _Card(agent_id)
        self.cleared = 0
        self.agent_callback_manager = self

    def clear(self) -> None:
        self.cleared += 1

    async def stream(self, inputs: Any, session: Any = None):  # noqa: ARG002
        return
        yield  # pragma: no cover


class _CountingFactory:
    """工厂替身：只数创建与销毁，销毁立即返回。"""

    def __init__(self, agent_id: str) -> None:
        self._agent_id = agent_id
        self.created: list[_RealTaskAgent] = []
        self.destroyed: list[_RealTaskAgent] = []

    def create(self) -> _RealTaskAgent:
        agent = _RealTaskAgent(self._agent_id)
        self.created.append(agent)
        return agent

    async def destroy(self, agent: Any) -> None:
        self.destroyed.append(agent)


class _GatedFactory:
    """`destroy` 挂在事件门上：用来把「销毁尚在进行」这个窗口拉长到可观测。"""

    def __init__(self, agent_id: str, gate: asyncio.Event) -> None:
        self._agent_id = agent_id
        self._gate = gate
        self.created: list[_RealTaskAgent] = []
        self.destroyed: list[_RealTaskAgent] = []

    def create(self) -> _RealTaskAgent:
        agent = _RealTaskAgent(self._agent_id)
        self.created.append(agent)
        return agent

    async def destroy(self, agent: Any) -> None:
        await self._gate.wait()
        self.destroyed.append(agent)


class _HandlerRunner:
    """处理器侧的运行入口替身：`get_workflow` 返回 None（不是工作流），流为空。

    `calls` 记下每次进入框架执行的次数——「取消后没有进入框架执行」这条只能靠它判，
    否则「执行了但没产出帧」与「根本没执行」读数相同。
    """

    def __init__(self) -> None:
        self.resource_mgr = self
        self.calls = 0

    async def start(self) -> None:
        return None

    async def get_agent(self, agent_id: str):  # noqa: ARG002
        return None

    async def get_workflow(self, agent_id: str):  # noqa: ARG002
        return None

    async def run_agent_streaming(self, agent_or_id: Any, payload: Any, **kwargs: Any):  # noqa: ARG002
        self.calls += 1
        return
        yield  # pragma: no cover

    async def run_workflow_streaming(self, agent_or_id: Any, payload: Any, **kwargs: Any):  # noqa: ARG002
        return
        yield  # pragma: no cover


@pytest.mark.asyncio
async def test_f32a_request_during_destroy_wait_is_busy_and_succeeds_after_release():
    """F32（a）：销毁挂起期间同会话的请求得忙冲突；放开门后销毁完成恰一次，其后的请求成功。

    **为什么这一腿不能省**：只判「取消」那一腿（F32b）会漏掉半边——不取消时，令牌条目必须
    一直留在缓存里直到销毁结束，否则同会话的两个对象会并发写同一份检查点。忙冲突的来源正是
    那个条目（管理器槽位在销毁开始时就已同步移出，等不到它拦）。

    **能红的改法**：`complete_task` 里先删令牌条目再 `release`（挂起期间不再忙，第二个请求
    会拿到新对象）；或 `release` 之后不清条目（放开门后第三个请求仍被判忙）。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import (
        CONVERSATION_BUSY_TEXT,
        AgentCoreHandler,
    )

    gate = asyncio.Event()
    factory = _GatedFactory("gated-agent", gate)
    handler = AgentCoreHandler("gated-agent", runner=_HandlerRunner(), agent_factory=factory)
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    # 第一轮：跑完自然收尾，`complete_task` 会卡在销毁上。
    first = asyncio.create_task(_drain(orchestrator.stream_query(_request())))
    for _ in range(200):
        if factory.created:
            break
        await asyncio.sleep(0)
    assert factory.created, "第一轮应当已创建任务对象"

    # 销毁尚未完成：同会话的第二个请求必须被判忙。
    second = await _drain(orchestrator.stream_query(_request()))
    assert len(second) == 1 and second[0].type == second[0].TYPE_ERROR
    assert second[0].code == "CONVERSATION_BUSY"
    assert second[0].message == CONVERSATION_BUSY_TEXT
    assert second[0].retryable is True
    assert len(factory.created) == 1, "忙冲突的请求不得创建对象"

    # 放开门：销毁完成，条目随之清掉。
    gate.set()
    await first
    assert factory.destroyed == [factory.created[0]], "该对象只该被销毁一次"

    third = await _drain(orchestrator.stream_query(_request()))
    assert [chunk.type for chunk in third] == [], "第三个请求应能重新取得对象并正常结束"
    assert len(factory.created) == 2, "放开门之后应可创建新对象"


# ── F26：自动续跑路径同样取还任务对象 ───────────────────────────


class _CountingHandler:
    """真处理器的转调壳：行为逐字委托，只多数 `prepare_task`／`complete_task` 的调用次数。

    详设 F26 的预期就写成「`prepare_task`、`complete_task` 各 1 次」。只数工厂的创建与销毁
    判不出这一点——**直接路径**（不经钩子）同样会创建并销毁一个对象，读数完全一样。
    """

    def __init__(self, inner: Any) -> None:
        self._inner = inner
        self.prepared: list[Any] = []
        self.completed: list[Any] = []

    async def prepare_task(self, request: Any) -> Any:
        token = await self._inner.prepare_task(request)
        self.prepared.append(token)
        return token

    async def complete_task(self, token: Any) -> None:
        self.completed.append(token)
        await self._inner.complete_task(token)

    def __getattr__(self, name: str) -> Any:
        return getattr(self._inner, name)


@pytest.mark.asyncio
async def test_f26_auto_resume_takes_and_returns_the_task_object():
    """F26：推送回调触发的自动续跑（`resume_ready_batch`）同样取／还各一次。

    **为什么不能只判 `stream_query`**：续跑走的是另一个入口，钩子若只接在 `stream_query` 上，
    推送回调这条路上根本没有任务对象——而它执行的仍是同一个本地智能体、写同一份检查点。

    **能红的改法**：`resume_ready_batch` 不经 `_run_with_task_agent`（取还各 0 次）；
    或只取不还（`completed` 为空）。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
    from agent_runtime.ports.remote_batch import ReadyBatchResume

    factory = _CountingFactory("resume-agent")
    inner = AgentCoreHandler("resume-agent", runner=_HandlerRunner(), agent_factory=factory)
    handler = _CountingHandler(inner)
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    chunks = await _drain(orchestrator.resume_ready_batch(_request(), ReadyBatchResume(results=())))

    assert chunks == [], "空批次续跑不该产出帧（本地智能体流为空）"
    assert len(handler.prepared) == 1, "自动续跑必须经 `prepare_task` 取一次"
    assert len(handler.completed) == 1, "自动续跑必须经 `complete_task` 还一次"
    assert len(factory.created) == 1, "续跑必须经工厂取对象"
    assert factory.destroyed == factory.created, "续跑结束时那个对象必须被销毁一次"
    assert await _slot_is_free(inner), "取与还必须成对：同一会话必须马上能再取一次"


@pytest.mark.asyncio
async def test_f26_auto_resume_on_a_busy_conversation_reports_busy_and_creates_nothing():
    """F26 第二组：同会话已有在途任务时，自动续跑得忙冲突错误帧、**不创建对象**。

    **不创建是关键**：忙冲突发生在取之前，若先创建再判忙，那一次创建就是白费的，
    且在销毁窗口里会多出一个无人持有的对象。

    **能红的改法**：把缓存检查挪到 `acquire` 之后（`created` 变成 2）。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
    from agent_runtime.ports.remote_batch import ReadyBatchResume

    factory = _CountingFactory("resume-agent")
    inner = AgentCoreHandler("resume-agent", runner=_HandlerRunner(), agent_factory=factory)
    handler = _CountingHandler(inner)

    first = await inner.prepare_task(_request())
    assert first is not None

    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]
    chunks = await _drain(orchestrator.resume_ready_batch(_request(), ReadyBatchResume(results=())))

    assert len(chunks) == 1 and chunks[0].type == chunks[0].TYPE_ERROR
    assert chunks[0].code == "CONVERSATION_BUSY"
    assert len(factory.created) == 1, "忙冲突不得创建对象"
    # 取的调用抛了拒绝，所以 `prepared` 不记；**还的调用照发且恒发一次**，令牌是 `None`。
    assert handler.completed == [None], "被拒时仍要还一次 `None`：取的次数等于还的次数"
    await inner.complete_task(first)


# ── F35：处理器抛出之后销毁 ──────────────────────────────────────


@pytest.mark.asyncio
async def test_f35_install_failure_propagates_and_still_destroys_the_task_object():
    """F35：远端工具安装抛错 → 异常从编排流逸出、对象销毁恰 1 次、令牌与槽位都干净。

    **安装失败不吞**（上游 `installBeforeRun` 不捕获）：吞掉的后果是模型看不到远端工具、
    只按本地能力作答，而调用方无从知道远端缺席。
    **但收尾不能跟着失败**：令牌条目与槽位若残留，这个会话就永久「忙」——一次安装失败
    变成永久不可用。

    **能红的改法**：把 `_install_remote_tools` 包进 `try/except` 吞掉；或收尾只在成功路径上做。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler

    class _FailingInstaller:
        """只失败一次：第二组要判「同会话后续请求能成功」，安装件得让它过。"""

        def __init__(self) -> None:
            self.calls = 0

        async def install_remote_tools(self, agent: Any) -> None:  # noqa: ARG002
            self.calls += 1
            if self.calls == 1:
                raise RuntimeError("install-failed")

    factory = _CountingFactory("install-agent")
    handler = AgentCoreHandler("install-agent", runner=_HandlerRunner(), agent_factory=factory)
    handler.set_remote_tools(_FailingInstaller())
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    with pytest.raises(RuntimeError, match="install-failed"):
        await _drain(orchestrator.stream_query(_request()))

    assert len(factory.created) == 1
    assert factory.destroyed == factory.created, "安装失败也必须销毁该对象，且只销毁一次"
    # 令牌表是否清空由下面的「再发一个请求」直接判：槽位没释放就建不出第二个对象（`created == 2`）。
    assert orchestrator.active_streams.active_count() == 0, "在途流句柄必须注销"

    # 同会话的后续请求仍能取到对象（槽位已释放）。
    chunks = await _drain(orchestrator.stream_query(_request()))
    assert [chunk.type for chunk in chunks] == []
    assert len(factory.created) == 2, "槽位必须已释放，后续请求才能创建新对象"


# ── F43：创建期间的协作式取消 ────────────────────────────────────


class _HangingCreateFactory:
    """`create` 挂在事件门上：把「创建尚在进行」的窗口拉长到可观测。"""

    def __init__(self, agent_id: str, entered: asyncio.Event, gate: asyncio.Event) -> None:
        self._agent_id = agent_id
        self._entered = entered
        self._gate = gate
        self.created: list[_RealTaskAgent] = []
        self.destroyed: list[_RealTaskAgent] = []

    async def create(self) -> _RealTaskAgent:
        self._entered.set()
        await self._gate.wait()
        agent = _RealTaskAgent(self._agent_id)
        self.created.append(agent)
        return agent

    async def destroy(self, agent: Any) -> None:
        self.destroyed.append(agent)


@pytest.mark.asyncio
async def test_f43_cancel_during_creation_never_enters_the_framework_and_still_destroys():
    """F43：创建挂起期间取消 → 流正常结束、没进入框架执行、对象销毁恰 1 次、令牌清、回调报告取消。

    **为什么取消要能落在创建期间**：创建可能很慢（远端登记、连接建立）。这段窗口里若取消
    被忽略，用户的取消要等对象建好、执行跑完才生效；而 ReAct 的一轮可能几十秒。

    **能红的改法**：`prepare_task` 不检查取消标志（取消后照样建对象并执行）；
    或取消路径上跳过 `complete_task`（对象泄漏，`destroy` 0 次）。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler

    entered = asyncio.Event()
    gate = asyncio.Event()
    factory = _HangingCreateFactory("cancel-create-agent", entered, gate)
    runner = _HandlerRunner()
    handler = AgentCoreHandler("cancel-create-agent", runner=runner, agent_factory=factory)
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    reported: list[Any] = []
    task = asyncio.create_task(
        _drain(
            orchestrator.stream_query(
                _request(), on_cooperative_cancel=reported.append
            )
        )
    )
    await asyncio.wait_for(entered.wait(), timeout=5.0)

    # 创建挂起期间置取消标志（只置位、不通知处理器），再放开门。
    orchestrator.mark_cancelled(_request().conversation_id)
    gate.set()

    chunks = await asyncio.wait_for(task, timeout=5.0)

    assert chunks == [], "取消后不应产出内容帧"
    assert runner.calls == 0, "取消落在创建期间时不得进入框架执行"
    assert len(factory.created) == 1, "对象已经建出来了（取消落在建好之后的第一步）"
    assert factory.destroyed == factory.created, "取消路径必须照样销毁该对象，且只销毁一次"
    assert await _slot_is_free(handler), "令牌条目必须清除：同一会话必须马上能再取一次"
    assert reported, "入口层必须收到协作式取消的报告（否则这一轮的状态没人推进）"
    assert orchestrator.active_streams.active_count() == 0, "在途流句柄必须注销"


# ── F45：客户端续接一对钩子 ──────────────────────────────────────


@pytest.mark.asyncio
async def test_f45_client_resume_takes_and_returns_exactly_once():
    """F45：客户端续接（`resume_query`）走 `stream_query` 同一条路，取／还各恰一次。

    **一次续接恰一对**：续接先在 `resume_query` 里投影成续接请求、再转调 `stream_query`，
    钩子只在后者那一层发生一次。若两层各挂一对，一次续接就会取两次、还两次——第二次的
    令牌是外来的，对象被销毁两回（生产上表现为检查点被写坏）。

    **能红的改法**：在 `resume_query` 里再取一次（`create` 变 2）；或续接分支跳过还
    （`destroy` 为 0、令牌残留）。
    """
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
    from agent_runtime.domain.waiting.continuation import ResumeInput

    factory = _CountingFactory("resume-client-agent")
    inner = AgentCoreHandler("resume-client-agent", runner=_HandlerRunner(), agent_factory=factory)
    handler = _CountingHandler(inner)
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    chunks = await _drain(
        orchestrator.resume_query(_request(), ResumeInput(user_supplement="接着说"))
    )

    assert [chunk.type for chunk in chunks] == [], "本地智能体流为空，续接轮不该产出内容帧"
    assert len(handler.prepared) == 1, "一次续接恰取一次（经钩子，不经直接路径）"
    assert len(handler.completed) == 1, "一次续接恰还一次"
    assert len(factory.created) == 1, "一次续接恰取一次对象"
    assert factory.destroyed == factory.created, "一次续接恰还一次对象"
    assert await _slot_is_free(inner), "令牌条目必须清除：同一会话必须马上能再取一次"
