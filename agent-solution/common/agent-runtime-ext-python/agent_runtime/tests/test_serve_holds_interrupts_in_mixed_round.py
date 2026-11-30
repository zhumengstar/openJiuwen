"""装配了批次执行器时，编排层把委派之外的中断扣到本轮流结束再定（FEAT-004，Func-004b 混合中断一节）。

期望来源：上游 Java `A2AEnabledServeOrchestrator.runAgentAndCaptureInterrupt` 用 `interruptHolder` 扣住
一轮的中断，流结束后由 `handleInterrupt` 决定转发、派发还是失败——混合的一轮（有远端委派、又有别的
中断）只交 `onError`，消费方见不到那个别的中断。

怎样会失败（修前实测，2026-09-25 确认检视）：编排层对委派之外的中断当场转出，逐帧转发的自定义 REST
入口先把审批提示交给客户端、再收到失败帧，同步回包为 `success:true` 带审批提示、失败原因丢失，任务停在
要求输入。
"""

from __future__ import annotations

import asyncio
from typing import cast

from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import RemoteDelegation
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.handler import AgentHandler
from agent_runtime.ports.remote_batch import RemoteBatchRunner


class _Handler:
    """一轮先产出一个用户交互中断，再按需产出一个远端委派。"""

    def __init__(self, *, with_delegation: bool, then_error: bool = False) -> None:
        self._with_delegation = with_delegation
        self._then_error = then_error

    async def stream_query(self, ctx):  # noqa: ANN001, ANN201
        yield QueryChunk.of_interrupt(content="确认转账？", interaction_id="call-T")
        if self._then_error:
            yield QueryChunk.of_error("下游失败", code="AGENT_EXECUTION_FAILED")
        if self._with_delegation:
            yield QueryChunk.of_interrupt(
                delegation=RemoteDelegation(tool_call_id="r1", agent_id="weather", tool_name="weather")
            )


class _Batch:
    """替身批次执行器：被调用即记下，本判据要求混合的一轮一次都不调。"""

    def __init__(self) -> None:
        self.calls = 0

    async def run_batch(self, delegations, **kwargs):  # noqa: ANN001, ANN003, ANN201
        self.calls += 1
        return {}


def _frames(handler: _Handler, batch: _Batch) -> list[QueryChunk]:
    async def _collect() -> list[QueryChunk]:
        # 两个替身只实现本判据会调到的那部分接口，按端口类型交给编排层。
        orchestrator = ServeOrchestrator(
            cast(AgentHandler, handler), batch_runner=cast(RemoteBatchRunner, batch)
        )
        return [c async for c in orchestrator.stream_query(ServeRequest(conversation_id="conv-1", messages=[]))]

    return asyncio.run(_collect())


def test_a_mixed_round_yields_only_the_failure_frame_and_never_the_other_interrupt() -> None:
    """有委派、又有别的中断：消费方只收到失败帧，那个别的中断一帧都不出，远端不派发。"""
    batch = _Batch()
    frames = _frames(_Handler(with_delegation=True), batch)

    assert [f.type for f in frames] == [QueryChunk.TYPE_ERROR], [f.type for f in frames]
    assert batch.calls == 0


def test_without_a_delegation_the_held_interrupt_is_released_unchanged() -> None:
    """只有别的中断、没有委派：扣住的中断在流结束后原样放出，消费方读数与不扣时相同。"""
    frames = _frames(_Handler(with_delegation=False), _Batch())

    assert [f.type for f in frames] == [QueryChunk.TYPE_INTERRUPT], [f.type for f in frames]
    assert frames[0].interaction_id == "call-T"


def test_an_error_after_a_held_interrupt_drops_the_interrupt() -> None:
    """中断之后本轮又出错误帧：只放出错误帧，扣住的中断不再放出（上游 `runAgentAndCaptureInterrupt`
    在 `onError` 里置 `callbackFailed`、不转发 holder）。

    怎样会失败（2026-09-25 确认检视实测）：扣住的中断排到错误帧之后放出，自定义 REST 流式最后一个
    事件从失败翻成成功、任务落要求输入。
    """
    frames = _frames(_Handler(with_delegation=False, then_error=True), _Batch())

    assert [f.type for f in frames] == [QueryChunk.TYPE_ERROR], [f.type for f in frames]
