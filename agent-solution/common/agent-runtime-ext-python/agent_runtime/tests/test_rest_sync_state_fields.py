# coding: utf-8

"""自定义 REST 同步信封的投影点与状态位（Feat-Func-022b §4.7，用户 2026-08-26 裁定 B1）。

## 它锁什么

- 参考通道 `MobileBankChannel(sync_state_fields=True)`：基础键之后追加 `state`／`event`，中断时
  `message`；基础键（成功与中断两键、失败三键 `success`／`answer`／`error`）不动；
  键序 success、answer、(error)、state、event、message
- 默认通道：仍只有基础键（失败态的 `success: false` 由 `test_mobile_bank_projection` 同时锁）
- 投影点 `format_response` 是 `RestChannel` 的必须方法（与上游 `fromA2ATask` 同构）：没有它的通道在装配时被拒；
  返回空按 `adapter_execution_failed` 以 500 报出，不发 `null`
- 信封里的状态是结算回读的 Task 状态（未接存储时按同一份规则兜底）：调用方主动取消 → CANCELED、
  关停等协作式取消 → WORKING、同轮先中断后失败 → FAILED（照上游丢弃收齐的中断，2026-09-25 改）
- 失败前已有终答时 `answer` 保留（存量同形）；`SyncOutcome` 带会话／Task／智能体标识；跨请求零串扰

权威 `CL-c05625af3c7e`（FEAT-022：自定义响应信封字段名可由用户定义，但结果和错误语义必须可追溯
到标准入口）、`CL-469ca664c069`（仍在执行、中断或超时时响应不得声明任务已成功完成）、
`CL-ff172cc663ac`（错误响应须能表达执行失败，不得伪装为成功完成；用户 2026-08-26 裁定失败态
`success: false`，社区 issue #152）。

## 每条判据怎样会失败

- 路由层不再交通道投影、或状态推导错（失败判成完成、中断判成完成、取消判成完成）→ 对应判据红
- 参考通道漏键、改了两键取值、键序不对、失败态泄漏诊断 → 第一组红
- 默认通道多出键 → 第二条红
- 通道没有投影点时路由层崩、或不回落两键 → 第三条红
"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.bootstrap.rest_app import create_rest_app
from agent_runtime.tests.doubles import ConformingHandler

# ── 投影点是必须方法：缺失在装配时被拒，返回空按 500 报出 ───────────────


class _ChannelMissingProjection:
    """只实现了流式帧与错误投影的通道——模拟没跟上协议的宿主通道。"""

    name = "no-projection"

    def __init__(self):
        self._inner = MobileBankChannel()

    def parse_request(self, body, *, path_params, headers=None, params=None):
        return self._inner.parse_request(body, path_params=path_params, headers=headers, params=params)

    def build_context(self, parsed):
        return self._inner.build_context(parsed)

    def format_event(self, result, *, agent_id, conversation_id, elapsed):
        return self._inner.format_event(result, agent_id=agent_id, conversation_id=conversation_id, elapsed=elapsed)

    def format_error(self, error, *, stage):
        return self._inner.format_error(error, stage=stage)


def test_a_channel_without_a_projection_point_is_rejected_at_assembly():
    """`format_response` 是协议的必须方法：装配时结构化子类型检查即拒，不留到请求期。"""
    with pytest.raises((TypeError, ValueError)):
        create_rest_app(ConformingHandler(), channel=_ChannelMissingProjection())


# ── 状态是结算回读值：取消、先中断后失败、失败保留终答 ─────────────────


def _cancel_during_blocking(reason, channel):
    """执行中途按给定理由取消一次阻塞调用，返回信封（复用关停取消判据的驱动件）。"""
    import asyncio

    from agent_runtime.adapters.inbound.rest.router import _aggregate, _RequestPlan
    from agent_runtime.application.active_streams import ActiveStreamRegistry
    from agent_runtime.application.serve import ServeOrchestrator
    from agent_runtime.domain.context import ServeRequest
    from agent_runtime.tests.test_shutdown_cancel_settlement import _LongRunningHandler

    registry = ActiveStreamRegistry()
    orch = ServeOrchestrator(_LongRunningHandler(), streams=registry)
    ctx = ServeRequest.of_text("查余额", conversation_id="conv-cancel")

    async def go():
        fut = asyncio.ensure_future(
            _aggregate(
                _RequestPlan(
                    channel, orch, ctx, "a", "conv-cancel", {}, None, None,
                )
            )
        )
        for _ in range(50):
            await asyncio.sleep(0)
            if registry.active_count():
                break
        assert registry.active_count() == 1
        await orch.cancel_active("conv-cancel", reason=reason)
        return await fut

    return asyncio.run(go())


def test_shutdown_cancel_projects_working_not_completed():
    """关停排水取消：一个终态都不落 → 信封 `TASK_STATE_WORKING`／`task_working`，`success` 仍真。"""
    from agent_runtime.ports.interrupt import InterruptReason

    body = _cancel_during_blocking(InterruptReason.LIFECYCLE_SHUTDOWN, MobileBankChannel(sync_state_fields=True))
    assert body == {"success": True, "answer": "", "state": "TASK_STATE_WORKING", "event": "task_working"}, body


def test_user_cancel_projects_canceled_not_completed():
    """调用方主动取消：取消端点已落取消终态。

    信封 `TASK_STATE_CANCELED`／`task_canceled`，`success` 仍真
    （用户 2026-08-26 裁定：取消不是失败）。默认通道两键与存量同形。
    """
    from agent_runtime.ports.interrupt import InterruptReason

    body = _cancel_during_blocking(InterruptReason.USER_REQUEST, MobileBankChannel(sync_state_fields=True))
    assert body == {"success": True, "answer": "", "state": "TASK_STATE_CANCELED", "event": "task_canceled"}, body
    plain = _cancel_during_blocking(InterruptReason.USER_REQUEST, MobileBankChannel())
    assert plain == {"success": True, "answer": ""}, plain
