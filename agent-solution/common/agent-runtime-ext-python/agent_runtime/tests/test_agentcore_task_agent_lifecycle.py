# coding: utf-8
# pylint: disable=protected-access
"""任务对象生命周期的其余确定性判据（Feat-DFX-002b §4.1，F10／F11／F12／F15／F16／F22／F23）。

## 与既有文件的边界

- `test_agent_instances_manager.py` 判**管理器自己**：互斥、占位、销毁恰好一次。
- `test_agentcore_task_scope.py` 判**处理器接缝**：构造期校验、取不到就抛、卡片核对、令牌守卫的空操作。
- `test_orchestrator_task_agent_hooks.py` 判**编排器**的取还配对与取消、续跑。
- 本文件判上面三处都只盖住一半的**收尾语义**：消费侧提前关闭、带内错误帧、销毁失败、
  陈旧令牌落在新对象在途时、直接路径的并发、两个处理器之间、空会话标识的并发。

## 期望值来源

逐条取自详设第 12 章对应行的「预期结果」栏，不取自实现的返回值。每条都写明改了哪处会让它红。
"""
from __future__ import annotations

import asyncio
from typing import Any, Optional

import pytest

from agent_runtime.adapters.outbound.agentcore.handler import (
    CONVERSATION_BUSY_TEXT,
    AgentCoreHandler,
)
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.ports.task_agent import TaskAgentRejected


class _Card:
    def __init__(self, agent_id: str) -> None:
        self.id = agent_id


class _Agent:
    def __init__(self, agent_id: str = "agent-1") -> None:
        self.card = _Card(agent_id)
        self.cleared = 0
        self.agent_callback_manager = self

    def clear(self) -> None:
        self.cleared += 1

    async def stream(self, inputs: Any, session: Any = None):  # noqa: ARG002
        return
        yield  # pragma: no cover


class _Factory:
    """工厂替身：数量、失败注入都可控。"""

    def __init__(
        self,
        *,
        agent_id: str = "agent-1",
        destroy_raises: Optional[BaseException] = None,
        create_raises: Optional[BaseException] = None,
    ) -> None:
        self._agent_id = agent_id
        self._destroy_raises = destroy_raises
        self._create_raises = create_raises
        self.created: list[_Agent] = []
        self.destroyed: list[_Agent] = []

    async def create(self) -> _Agent:
        if self._create_raises is not None:
            raise self._create_raises
        agent = _Agent(self._agent_id)
        self.created.append(agent)
        return agent

    async def destroy(self, agent: _Agent) -> None:
        self.destroyed.append(agent)
        if self._destroy_raises is not None:
            raise self._destroy_raises


class _OutputSchema:
    """真实 agent-core `OutputSchema{type,index,payload}` 的忠实替身（同 `test_agentcore_handler.py`）。"""

    def __init__(self, type_: str, payload: dict, index: int = 0) -> None:
        self.type = type_
        self.index = index
        self.payload = payload


def _answer_frame(text: str = "片段") -> _OutputSchema:
    return _OutputSchema("answer", {"output": text, "result_type": "answer"})


class _StreamingRunner:
    """运行入口替身：按脚本产帧；`raises` 在产完 `frames` 之后抛（模拟框架执行期异常）。

    **首帧之前挂起一次**（`await asyncio.sleep(0)`）：真实框架在产第一帧之前一定要 await，
    替身若一路同步跑完，两个并发任务根本不会重叠——并发类判据会变成「串行执行也算通过」。
    """

    def __init__(self, frames: Optional[list[Any]] = None, raises: Optional[BaseException] = None):
        self.resource_mgr = self
        self._frames = frames if frames is not None else [_answer_frame(), _answer_frame("第二段")]
        self._raises = raises
        self.calls = 0

    async def start(self) -> None:
        return None

    async def get_agent(self, agent_id: str):  # noqa: ARG002
        return None

    async def get_workflow(self, agent_id: str):  # noqa: ARG002
        return None

    async def run_agent_streaming(self, agent_or_id: Any, payload: Any, **kwargs: Any):  # noqa: ARG002
        self.calls += 1
        await asyncio.sleep(0)  # 让出一次：并发任务得以重叠（判据要的正是重叠时的手势）
        for frame in self._frames:
            yield frame
        if self._raises is not None:
            raise self._raises

    async def run_workflow_streaming(self, agent_or_id: Any, payload: Any, **kwargs: Any):  # noqa: ARG002
        self.calls += 1
        await asyncio.sleep(0)
        for frame in self._frames:
            yield frame
        if self._raises is not None:
            raise self._raises


def _handler(
    factory: Any, *, runner: Any = None, agent_id: str = "agent-1"
) -> AgentCoreHandler:
    return AgentCoreHandler(
        agent_id=agent_id,
        runner=runner if runner is not None else _StreamingRunner(),
        agent_factory=factory,
    )


def _request(conversation_id: str = "conv-1") -> ServeRequest:
    return ServeRequest.of_text("hi", conversation_id=conversation_id)


async def _drain(stream) -> list[Any]:
    return [chunk async for chunk in stream]


# ── F10：消费侧在首帧之后关闭 ────────────────────────────────────


@pytest.mark.asyncio
async def test_f10_aclose_after_the_first_frame_still_destroys_once_and_frees_the_slot():
    """F10：消费侧在首帧之后 `aclose()` → 销毁恰 1 次、槽位释放、令牌清除、同会话可再取。

    **这条判的是「放弃」而不是「取消」**：`aclose()` 不置取消标志、不通知处理器，只是停止
    消费。所以收尾不能依赖取消链路——它必须挂在编排器的 `finally` 上。

    **能红的改法**：把 `complete_task` 挪出 `finally`（放弃路径不还对象，槽位与会话永久占住）。
    """
    factory = _Factory()
    handler = _handler(factory)
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    stream = orchestrator.stream_query(_request())
    first = await stream.__anext__()
    assert first is not None
    await stream.aclose()

    # **收尾不保证在 `aclose()` 返回的同一刻完成**（实测差一个事件循环周期：`GeneratorExit`
    # 之后 `complete_task` 里的 await 要到下一轮才跑完）。这不是缺陷——详设把「销毁尚在进行」
    # 明确算作忙冲突的来源之一，同会话此时再来请求得到的是可重试的忙冲突而不是并发对象。
    # 判据因此等条件成立，而不是掐一个睡眠时长。
    for _ in range(100):
        if not handler._task_leases:  # noqa: SLF001
            break
        await asyncio.sleep(0)

    assert factory.destroyed == factory.created, "放弃路径必须照样销毁该对象，且只一次"
    assert handler._task_leases == {}, "令牌条目必须清除"  # noqa: SLF001

    # 槽位已释放：同会话新请求能再取一个对象。
    chunks = await _drain(orchestrator.stream_query(_request()))
    assert [chunk.type for chunk in chunks if chunk.type == chunk.TYPE_ERROR] == [], (
        "放弃一轮之后，同会话新请求必须能正常跑完（不是忙冲突、也不是报错）"
    )
    assert len(factory.created) == 2, "同会话新请求必须能重新取到对象"
    assert len(factory.destroyed) == 2, "第二轮结束时也照样销毁自己的对象"


# ── F11：带内错误帧之后同样销毁 ──────────────────────────────────


@pytest.mark.asyncio
async def test_f11_framework_error_becomes_an_error_frame_and_still_destroys_once():
    """F11：框架执行期异常被处理器翻成错误帧、编排流正常结束 → `destroy` 恰 1 次。

    **为什么它不能替代 F35**：这一轮是**正常**收尾（错误被翻成帧），`finally` 在成功与失败
    两条路上都跑到，所以它对「编排器漏了 finally」不转红；那一条由 F35 判。

    **能红的改法**：错误帧分支提前 `return` 而不经过 `finally` 的还对象。
    """
    factory = _Factory()
    handler = _handler(factory, runner=_StreamingRunner(raises=RuntimeError("boom")))
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    chunks = await _drain(orchestrator.stream_query(_request()))

    errors = [chunk for chunk in chunks if chunk.type == chunk.TYPE_ERROR]
    assert errors, f"框架异常必须落成错误帧，实得 {[c.type for c in chunks]}"
    assert len(factory.created) == 1
    assert factory.destroyed == factory.created, "带内错误帧之后仍要销毁一次"
    assert handler._task_leases == {}, "令牌条目必须清除"  # noqa: SLF001


# ── F12：销毁失败不改结果 ────────────────────────────────────────


@pytest.mark.asyncio
async def test_f12_destroy_failure_does_not_change_the_result_and_logs_only_the_type(caplog):
    """F12：`destroy` 抛错 → 请求结果照常、日志只有 WARNING 且**不含异常消息**、同会话可再取。

    **失败安全方向**：销毁失败的唯一后果是对象没毁掉（资源可能滞留），它无权把一次成功的
    执行改判为失败；反过来，若把销毁异常上抛，用户看到的失败原因跟真实原因完全无关。

    **能红的改法**：`release` 不吞 `destroy` 异常（异常从编排流逸出）；或日志带上 `exc_info`
    / 异常消息（`destroy-failed` 出现在日志里）。
    """
    import logging

    caplog.set_level(logging.WARNING)
    factory = _Factory(destroy_raises=RuntimeError("destroy-failed"))
    handler = _handler(factory)
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    chunks = await _drain(orchestrator.stream_query(_request()))

    assert [chunk.type for chunk in chunks if chunk.type == chunk.TYPE_ERROR] == [], (
        "销毁失败不得把这一轮改判为失败"
    )
    assert handler._task_leases == {}, "令牌条目必须清除（否则会话永久忙）"  # noqa: SLF001

    hits = [record for record in caplog.records if record.levelno == logging.WARNING]
    assert any("RuntimeError" in record.getMessage() for record in hits), (
        f"销毁失败要记 WARNING 且带异常类型名：{[r.getMessage() for r in hits]}"
    )
    for record in caplog.records:
        assert "destroy-failed" not in record.getMessage(), "只记异常类型名，不记消息"

    # 槽位已在销毁前同步移出：同会话新请求照样能取，且**它自己也照样正常收尾**
    # （第二轮的销毁同样失败，判据顺带再验一次「不改判结果」）。
    second = await _drain(orchestrator.stream_query(_request()))
    assert [chunk.type for chunk in second if chunk.type == chunk.TYPE_ERROR] == [], (
        "第二轮同样不得被销毁失败改判"
    )
    assert len(factory.created) == 2, "销毁失败不影响同会话的下一次取"
    assert len(factory.destroyed) == 2, "第二轮也照样尝试销毁（失败照旧只记日志）"


# ── F15：令牌守卫（B 在途时释放旧令牌）──────────────────────────


@pytest.mark.asyncio
async def test_f15_stale_token_of_a_released_task_does_not_touch_the_new_object():
    """F15：A 已释放、B 同会话在途时，再还 A 的旧令牌 tA → **B 不被销毁**、缓存条目仍是 tB。

    **这是令牌守卫最容易写错的一条**：按「会话标识」清条目会在这种情况下把 B 的条目删掉，
    B 随后无人还、对象泄漏；按令牌**同一性**比才安全。

    **能红的改法**：`complete_task` 判陈旧令牌时用会话标识比对，或在陈旧分支里仍然删条目。
    """
    factory = _Factory()
    handler = _handler(factory)

    token_a = await handler.prepare_task(_request())
    assert token_a is not None
    await handler.complete_task(token_a)  # A 释放、销毁
    destroyed_after_a = list(factory.destroyed)
    assert len(destroyed_after_a) == 1

    token_b = await handler.prepare_task(_request())  # 同会话取 B
    assert token_b is not None and token_b is not token_a

    # 陈旧令牌 tA：此刻同会话已有在途对象 B。
    await handler.complete_task(token_a)
    assert factory.destroyed == destroyed_after_a, "B 不得被旧令牌销毁"

    # 缓存条目仍是 tB：同会话再取仍是忙冲突。
    with pytest.raises(TaskAgentRejected) as caught:
        await handler.prepare_task(_request())
    assert caught.value.code == "CONVERSATION_BUSY"

    await handler.complete_task(token_b)
    assert len(factory.destroyed) == 2, "B 最终由它自己的令牌销毁一次"


# ── F16：直接路径的同会话并发 ────────────────────────────────────


@pytest.mark.asyncio
async def test_f16_concurrent_direct_path_requests_conflict_with_the_same_error_frame():
    """F16（并发腿）：同会话**两个直接路径**请求并发 → 第二个得忙冲突错误帧，逐项同 F03。

    **这是忙冲突转换的第三处**（编排器一处、编排器接住管理器一处、直接路径一处）：直接路径
    没有编排器替它转，本层必须自己产出文案、码与可重试位都一样的帧。

    **能红的改法**：直接路径的 `except ConversationBusyError` 改成直接上抛，或换一套码/文案。
    """
    entered = asyncio.Event()
    gate = asyncio.Event()

    class _HangingFactory(_Factory):
        async def create(self) -> _Agent:
            entered.set()
            await gate.wait()
            agent = _Agent("agent-1")
            self.created.append(agent)
            return agent

    factory = _HangingFactory()
    handler = _handler(factory)

    first = asyncio.create_task(_drain(handler.stream_query(_request())))
    await asyncio.wait_for(entered.wait(), timeout=5.0)
    created_before = len(factory.created)

    second = await _drain(handler.stream_query(_request()))
    assert len(second) == 1 and second[0].type == second[0].TYPE_ERROR
    assert second[0].message == CONVERSATION_BUSY_TEXT
    assert second[0].code == "CONVERSATION_BUSY"
    assert second[0].retryable is True
    # 第一个请求还挂在创建上（`created` 只在创建返回后记），故判「没有新增」而不是「等于 1」。
    assert len(factory.created) == created_before, "忙冲突的请求不得创建对象"

    gate.set()
    await asyncio.wait_for(first, timeout=5.0)
    assert len(factory.destroyed) == 1, "第一个请求收尾时销毁它自己的对象"
    assert handler._task_leases == {}  # noqa: SLF001


# ── F22：处理器之间独立 ─────────────────────────────────────────


@pytest.mark.asyncio
async def test_f22_two_handlers_do_not_exclude_each_other_on_the_same_conversation():
    """F22：两个处理器（同一工厂对象、不同工厂对象各一组）用同一会话标识 → 不互斥，各 `create` 1 次。

    **为什么必须按处理器隔离**：互斥的目的是「同一个会话不出现两个对象并发写检查点」，
    而两个处理器执行的是不同的智能体、写的是不同的检查点——把它们也互斥等于让部署里
    两个智能体互相拖死。

    **能红的改法**：把令牌缓存做成模块级单例（跨处理器共享）。
    """
    # 同一工厂对象
    shared = _Factory()
    left, right = _handler(shared), _handler(shared)
    left_token = await left.prepare_task(_request())
    right_token = await right.prepare_task(_request())
    assert left_token is not None and right_token is not None, "两个处理器不得互相判忙"
    assert len(shared.created) == 2, "各自取一次对象"
    await left.complete_task(left_token)
    await right.complete_task(right_token)

    # 不同工厂对象
    (f1, f2) = _Factory(), _Factory()
    h1, h2 = _handler(f1), _handler(f2)
    t1 = await h1.prepare_task(_request())
    t2 = await h2.prepare_task(_request())
    assert t1 is not None and t2 is not None
    assert (len(f1.created), len(f2.created)) == (1, 1)
    await h1.complete_task(t1)
    await h2.complete_task(t2)


# ── F23：空会话标识 ─────────────────────────────────────────────


@pytest.mark.asyncio
async def test_f23_empty_conversation_id_requests_run_concurrently_and_both_create():
    """F23：会话标识为空串时两个并发请求都成功、各 `create` 1 次，不互斥；`prepare_task` 返回 `None`。

    **空标识的含义是「这些请求互相独立」**（框架对空标识自生成唯一会话）。把它们按 `""`
    互斥会让并发的匿名请求全部互拒；反过来，若它们共用槽位，两个对象会并发写同一份检查点。

    **能红的改法**：直接路径对空标识也用 `request.conversation_id`（`""`）当槽位键。
    """
    factory = _Factory()
    handler = _handler(factory)

    assert await handler.prepare_task(_request(conversation_id="")) is None, (
        "空会话标识不进任务作用域（与未配工厂同形）"
    )

    both = await asyncio.gather(
        _drain(handler.stream_query(_request(conversation_id=""))),
        _drain(handler.stream_query(_request(conversation_id=""))),
    )
    for chunks in both:
        assert [chunk.type for chunk in chunks if chunk.type == chunk.TYPE_ERROR] == [], (
            "空标识的并发请求不得互判忙冲突"
        )
    assert len(factory.created) == 2, "两个并发请求各取一个对象"
    assert len(factory.destroyed) == 2, "各自收尾时销毁自己的对象"
    assert handler._task_leases == {}  # noqa: SLF001

# ── F06(a)：创建中被取消（编排器层）──────────────────────────────


@pytest.mark.asyncio
async def test_f06a_cancel_during_creation_withdraws_the_placeholder_and_destroys_nothing():
    """F06(a)：`create` 挂在事件门上时取消流任务 → 占位撤回、`destroy` 0 次、同会话新请求不是忙冲突。

    **判的是「占位必须撤回」**：创建中被取消时对象还没造出来，管理器里留下的是占位符。占位
    不撤，该会话之后每个请求都被判忙——一个没人跑的会话被永久占住，且没有任何异常或日志。

    **能红的改法**：`acquire` 的取消路径不撤占位（`CancelledError` 直接上抛、跳过清理）。
    """
    entered = asyncio.Event()
    gate = asyncio.Event()

    class _HangingFactory(_Factory):
        async def create(self) -> _Agent:
            entered.set()
            await gate.wait()
            agent = _Agent("agent-1")
            self.created.append(agent)
            return agent

    factory = _HangingFactory()
    handler = _handler(factory)
    orchestrator = ServeOrchestrator(handler)  # type: ignore[arg-type]

    stream = orchestrator.stream_query(_request())
    task = asyncio.create_task(_drain_or_ignore(stream))
    await asyncio.wait_for(entered.wait(), timeout=5.0)

    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task

    # 占位已撤回：同会话再取不是忙冲突。
    gate.set()
    token = await handler.prepare_task(_request())
    assert token is not None, "创建中被取消后，同会话新请求不得被判忙（占位必须撤回）"
    assert factory.destroyed == [], "当时还没有对象，取消不该销毁任何东西"
    await handler.complete_task(token)


async def _drain_or_ignore(stream) -> list[Any]:
    return [chunk async for chunk in stream]
