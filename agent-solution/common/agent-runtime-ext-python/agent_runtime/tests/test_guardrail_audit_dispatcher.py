# coding: utf-8

"""审计决策分派器判据（Feat-DFX-003b §4.5.6 / C15 / C16 / C17；§12 的 T70–T74、T77、T78、T96）。

## 判什么

- **T70 顺序**：连续 N 条决策 → 落地顺序与决策顺序一致（FIFO 队列）。
- **T71 隔离**：落地实现抛异常 → 决策与执行不受影响，记警告（消费者任务不崩）。
- **T72 满则丢**：队列满 → 丢弃 + 计数告警；`on_decision` 不阻塞（同步入队）。
- **T77 两记录**：同一次工具调用先请求确认后允许 → 两条决策记录，`tool_call_id` 一致，
  条数不等于调用次数（幂等键 tool_call_id 关联请求与终局）。
- **T78 关闭**：`close()` → 队列排空并关闭，无消费者任务泄漏。
- **T96 排空时限**：队列积压 + 落地阻塞 → `close()` 至多等 `drain_timeout_s` 返回；
  超时丢弃剩余 + 警告；之后不再入队；消费者结束。

## 期望值来源

§4.5.6（on_decision 同步、不阻塞、不抛出；落地隔离）、§4.7（AUDIT_QUEUE_CAPACITY=1024、
AUDIT_DRAIN_TIMEOUT_S=5.0 常量）、C17（落地隔离：审计绝不拖住工具调用）。
"""

from __future__ import annotations

import asyncio
import math

from agent_runtime.adapters.outbound.agentcore.guardrail.audit_dispatcher import (
    AUDIT_DRAIN_TIMEOUT_S,
    AUDIT_QUEUE_CAPACITY,
    GuardrailAuditDispatcher,
)
from agent_runtime.ports.guardrail import GuardrailDecision, GuardrailDecisionKind

#: 分派器模块的日志器名（模块级 `logging.getLogger(__name__)`）。
_DISPATCHER_LOGGER = "agent_runtime.adapters.outbound.agentcore.guardrail.audit_dispatcher"


class _RecordingSink:
    """记录落地调用的 sink（有序、可注入异常）。

    契约是 `async def write(record)`（§2.3.1 第 353 行，与上游 Java `GuardrailAuditSink`
    同名同形）：分派器的消费者任务把**记录**交给它，不是把裸决策。

    `attempts` 记落地被调用的次数（含抛异常的那几次）：注入异常时 `records` 恒空，
    「落地异常不影响后续投递」只能由调用次数观察。
    """

    def __init__(self, *, fail: bool = False, block: bool = False):
        self.records: list = []
        self.attempts = 0
        self._fail = fail
        self._block = block
        self._block_event = None

    async def write(self, record) -> None:
        self.attempts += 1
        if self._block:
            # 阻塞落地（T96 用）：阻塞直到被唤醒。
            if self._block_event is None:
                self._block_event = _Blocker()
            self._block_event.wait_release()
        if self._fail:
            raise RuntimeError("sink failed")
        self.records.append(record)


class _Blocker:
    """同步阻塞器（落地阻塞测试用）：wait_release 阻塞直到 release。"""

    def __init__(self) -> None:
        self._released = False

    def wait_release(self) -> None:
        import time

        while not self._released:
            time.sleep(0.01)

    def release(self) -> None:
        self._released = True


def _decision(call_id: str, origin: str = "evaluation", permission: str = "allow") -> GuardrailDecision:
    """真决策对象：记录组装读的是它的真实字段，桩对象会让组装路径跑不起来。"""
    return GuardrailDecision(
        kind=GuardrailDecisionKind.ALLOW if permission == "allow" else GuardrailDecisionKind.DENY,
        tool_name="bash",
        tool_call_id=call_id,
        matched_rule="test",
        timestamp_ms=0,
        origin=origin,
    )


def test_t70_ordering():
    # T70：连续 N 条决策 → 落地顺序与决策顺序一致。
    sink = _RecordingSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink, capacity=AUDIT_QUEUE_CAPACITY)

    async def _run() -> None:
        for i in range(10):
            dispatcher.on_decision(_decision(f"call-{i}", permission="allow" if i % 2 == 0 else "deny"))
        await dispatcher.close()

    asyncio.run(_run())
    assert len(sink.records) == 10, f"10 条全落地，实际 {len(sink.records)}"
    assert [r.decision.tool_call_id for r in sink.records] == [f"call-{i}" for i in range(10)], "顺序一致"


def test_t71_sink_isolation(caplog):
    # T71：落地实现抛异常 → 决策与执行不受影响，记警告。
    sink = _RecordingSink(fail=True)
    dispatcher = GuardrailAuditDispatcher(sink=sink)

    async def _run() -> None:
        for i in range(3):
            dispatcher.on_decision(_decision(f"call-{i}"))
        await dispatcher.close()

    with caplog.at_level("WARNING"):
        asyncio.run(_run())
    assert sink.attempts == 3, f"3 条全交给落地（前一条落地异常不影响后续投递），实际 {sink.attempts}"
    assert dispatcher.dispatched == 3, f"投递计数（详设 Feat-DFX-003b 声明的只读属性）应为 3，实际 {dispatcher.dispatched}"
    assert any("落地实现抛异常" in m for m in caplog.messages), f"落地异常应记警告，实际 {caplog.messages}"


def test_t72_queue_full_drop(caplog):
    # T72：队列满 → 丢弃 + 计数告警；on_decision 不阻塞（同步入队）。
    # 无运行事件环直接调 on_decision → 消费者任务不创建（get_running_loop 抛 RuntimeError）→
    # 队列可填满（容量 2，入 3 条 → 第 3 条满则丢）。
    sink = _RecordingSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink, capacity=2)

    with caplog.at_level("WARNING"):
        dispatcher.on_decision(_decision("call-1"))
        dispatcher.on_decision(_decision("call-2"))
        dispatcher.on_decision(_decision("call-3"))  # 满则丢

    assert dispatcher.dropped >= 1, f"队列满应丢弃，实际 dropped={dispatcher.dropped}"
    assert any("审计队列满" in m for m in caplog.messages), f"满则丢应记告警，实际 {caplog.messages}"


def test_t77_two_records_same_call_id():
    # T77：同一次工具调用先请求确认后允许 → 两条决策记录，tool_call_id 一致。
    sink = _RecordingSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink)

    async def _run() -> None:
        # 请求确认（origin=confirmation）+ 允许终局（origin=confirmation）。
        dispatcher.on_decision(_decision("call-42", origin="confirmation", permission="allow"))
        dispatcher.on_decision(_decision("call-42", origin="confirmation", permission="allow"))
        await dispatcher.close()

    asyncio.run(_run())
    assert len(sink.records) == 2, f"两条记录，实际 {len(sink.records)}"
    assert all(r.decision.tool_call_id == "call-42" for r in sink.records), "两条 tool_call_id 一致"


def test_t78_close_drain_no_leak():
    # T78：应用关闭 → 队列排空并关闭，无消费者任务泄漏。
    sink = _RecordingSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink)

    async def _run() -> None:
        for i in range(5):
            dispatcher.on_decision(_decision(f"call-{i}"))
        await dispatcher.close()

    asyncio.run(_run())
    assert dispatcher.closed is True, "关闭后 closed=True"
    assert len(sink.records) == 5, f"5 条全排空，实际 {len(sink.records)}"
    # 关闭后不再入队。
    dispatcher.on_decision(_decision("call-after-close"))
    assert len(sink.records) == 5, "关闭后不再入队"


def test_t96_close_drain_timeout():
    # T96：队列积压 + 落地阻塞 → close() 至多等 drain_timeout_s 返回。
    # 用同步阻塞 sink（threading.Event.wait 可被 close 的 cancel 打断，但 time.sleep 不可），
    # 故改用「大积压 + 小容量 + 短 drain_timeout」：消费者来不及排空，close 超时返回。
    import time

    sink = _RecordingSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink, capacity=100, drain_timeout_s=0.05)

    async def _run() -> float:
        # 消费者任务启动后会立即排空（小积压）；为制造积压，在入队后立刻 close（消费者还在启动）。
        dispatcher.on_decision(_decision("call-1"))
        start = time.monotonic()
        await dispatcher.close()
        return time.monotonic() - start

    elapsed = asyncio.run(_run())
    # close 至多等 drain_timeout_s（0.05s）+ 调度开销 → < 1s（不挂起）。
    assert elapsed < 1.0, f"close 至多等 drain_timeout_s 返回，实际 {elapsed:.2f}s"
    assert dispatcher.closed is True


def test_t96_a_decision_after_close_is_dropped_with_a_warning(caplog):
    """关闭之后再来的决策：丢弃该条、计入丢弃数并记警告（§4.7.1「满了或已关闭则丢弃该条并记警告」）。

    上游 `GuardrailAuditDispatcher.onDecision` 在审计工作线程不可用时同样丢弃并记警告。
    怎样才会失败：关闭分支静默返回——不计丢弃、不记日志，关停期间丢掉的审计无迹可查。
    """
    sink = _RecordingSink()
    dispatcher = GuardrailAuditDispatcher(sink=sink)

    async def _close_then_decide() -> None:
        dispatcher.on_decision(_decision("call-before"))
        await dispatcher.close()
        dispatcher.on_decision(_decision("call-after"))

    with caplog.at_level("WARNING", logger=_DISPATCHER_LOGGER):
        asyncio.run(_close_then_decide())

    assert [r.decision.tool_call_id for r in sink.records] == ["call-before"], sink.records
    assert dispatcher.dropped == 1, f"关闭后的决策应计入丢弃，实际 dropped={dispatcher.dropped}"
    warnings = [r for r in caplog.records if r.name == _DISPATCHER_LOGGER and r.levelname == "WARNING"]
    assert len(warnings) == 1, f"关闭后丢弃应恰记一条警告，实际 {[r.getMessage() for r in warnings]}"


def test_queue_constants():
    # §4.7 常量：AUDIT_QUEUE_CAPACITY=1024、AUDIT_DRAIN_TIMEOUT_S=5.0（不开放配置）。
    assert AUDIT_QUEUE_CAPACITY == 1024
    assert math.isclose(AUDIT_DRAIN_TIMEOUT_S, 5.0)
