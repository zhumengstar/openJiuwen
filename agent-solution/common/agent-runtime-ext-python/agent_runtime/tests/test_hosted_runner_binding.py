"""托管运行器绑定点与共享 Runner 启停判据（§4.6.4；用例 T76、T113）。

绑定后 `AgentCoreHandler.start()` 只记已启动、不调 `Runner.start()`；`Runner` 由进程级
`SharedRunnerLifecycle` 只启动一次（await 完成再放行）、只停止一次（晚于全部处理器停止）。
重复绑定（已启动或已绑定）在改动共享 `Runner` 之前被拒。
"""

from __future__ import annotations

import pytest

from agent_runtime.adapters.outbound.agentcore.handler import _AgentCoreRuntimeHandler
from agent_runtime.bootstrap.hosted_lifespan import SharedRunnerLifecycle
from agent_runtime.ports.hosting import HostedAgentDefinitions, HostedAgentEntry


class _FakeRunner:
    def __init__(self) -> None:
        self.starts = 0
        self.stops = 0

    async def start(self) -> None:
        self.starts += 1

    async def stop(self) -> None:
        self.stops += 1


def _definitions(*handlers) -> HostedAgentDefinitions:
    entries = tuple(
        HostedAgentEntry(f"agent-{i}", h) for i, h in enumerate(handlers)
    )
    return HostedAgentDefinitions(entries=entries, default_agent_id="agent-0")


# —— T76：Runner.start 恰一次、先于任一处理器 start 且被等待；处理器 start 不调 Runner.start ——


async def test_t76_runner_started_once_before_handlers():
    runner = _FakeRunner()
    ha = _AgentCoreRuntimeHandler("a", runner)
    hb = _AgentCoreRuntimeHandler("b", runner)
    lifecycle = SharedRunnerLifecycle(runner)

    lifecycle.prepare("app", _definitions(ha, hb))
    # 绑定后处理器 start 不再触碰 Runner
    await ha.start()
    await hb.start()
    assert runner.starts == 0  # 处理器 start 没启动 Runner

    # 共享 Runner 由 lifecycle 启动一次（await 完成）
    await lifecycle.start()
    assert runner.starts == 1


async def test_t76_runner_stopped_once_after_all_handlers():
    runner = _FakeRunner()
    ha = _AgentCoreRuntimeHandler("a", runner)
    hb = _AgentCoreRuntimeHandler("b", runner)
    lifecycle = SharedRunnerLifecycle(runner)
    lifecycle.prepare("app", _definitions(ha, hb))
    await lifecycle.start()

    # 全部处理器先停止（各自直接返回，不触碰 Runner）
    await ha.stop()
    await hb.stop()
    assert runner.stops == 0

    await lifecycle.stop()
    assert runner.stops == 1  # Runner.stop 恰一次，晚于全部处理器 stop


# —— T113：已启动 / 已绑定 → 重复绑定被拒 ——


async def test_t113_rebind_rejected_when_started():
    runner = _FakeRunner()
    handler = _AgentCoreRuntimeHandler("a", runner)
    await handler.start()
    assert handler.started is True
    with pytest.raises(RuntimeError, match="already started or bound"):
        handler.bind_hosted_runner(runner)
    # 拒绝发生在改动共享 Runner 之前：Runner 未被绑定（读公开的托管绑定面）
    assert handler.hosted_runner is None


def test_t113_rebind_rejected_when_bound():
    runner = _FakeRunner()
    handler = _AgentCoreRuntimeHandler("a", runner)
    handler.bind_hosted_runner(runner)
    with pytest.raises(RuntimeError, match="already started or bound"):
        handler.bind_hosted_runner(runner)
