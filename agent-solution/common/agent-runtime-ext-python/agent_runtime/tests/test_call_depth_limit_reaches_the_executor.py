# coding: utf-8

"""调用深度上限从装配根走到消费点的判据（依赖倒置 · 状态外置）。

## 它锁的是什么

装配根 `agent_runtime/bootstrap/remote_wiring.py` 的 `build_remote_batch_runner`
此前**没有 `max_call_depth` 这个参数**，构造执行器时也不传，于是经组合根装出来的
执行器恒取自己的默认 3——宿主配什么都不生效。

这与排队层那处（`queue_limit` 曾经同样不通）是同一种断法：**两端都在、断的是中间**。
执行器有这个参数、宿主侧有配置意图的入口
（`agent_runtime/bootstrap/legacy_compat/env_bridge.py` 的 `delegation_limits`
读 `MAX_CALL_DEPTH`），而中间这一跳不传。

**它比排队层更难发现**：排队层恒关闭有明显现象（一条也不排队），
深度上限恒为 3 表现为「深一点的委派链被拒」，看起来像业务限制而不是配置没生效。

## 为什么断言消费点的行为而不是构造参数

只验「参数被接受」的判据在工厂漏传时照样绿——工厂签名有这个形参、
调用方传了、而工厂内部构造执行器时不转交，判据一样通过。

所以本组判据走到**深度判定真正生效的那一步**：给一个超过配置上限的调用深度，
断言整批被跳过；给一个不超过的，断言正常发起。那一步读的是执行器实际持有的值。

## 期望值来源（不由被测代码推出）

- **详设** `Feat-Func-004b-task-driven-remote-agent-communication.md` §6.3.1
  「调用深度上限与跳过清单」定默认 3、对齐存量。
- **同仓的另一处同类断法**：`queue_limit` 参数此前也缺在这个工厂上，
  已修并在该参数的注释里留了记录——本条是同一处工厂的第二个缺口。

**这组判据必须能红**（各条注有失败条件，均已实跑变异）。
"""
from __future__ import annotations

import asyncio
from typing import Any

import pytest

from agent_runtime.application.remote_batch import SKIP_REASON_MAX_DEPTH
from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner
from agent_runtime.domain.remote.delegation import RemoteDelegation
from agent_runtime.domain.result import QueryChunk


class _RecordingCaller:
    """满足 `RemoteAgentCaller` 的最小调用器：记下自己被调用过几次。

    **是异步生成器不是普通协程**——成员调用件对返回值 `async for`，
    普通协程会在那里抛 `TypeError` 并被成员失败隔离吞掉，
    于是「放行了」这件事在判据里看不出来。
    """

    def __init__(self) -> None:
        self.calls: list[str] = []

    async def call(  # noqa: PLR0913
        self,
        agent_id: str,
        message: str,
        *,
        context_id: str = "",
        metadata: Any = None,
        session_context: Any = None,
        on_remote_task_id: Any = None,
        cancel_signal: Any = None,
        event_rail: Any = None,
        parts: Any = (),
        task_id: str = "",
    ) -> Any:
        self.calls.append(agent_id)
        yield QueryChunk.of_final_answer("ok")


def _executor(*, max_call_depth: int | None = None) -> tuple[Any, _RecordingCaller]:
    caller = _RecordingCaller()
    kwargs: dict[str, Any] = {
        "task_store": None,
        "task_factory": lambda: None,
    }
    if max_call_depth is not None:
        kwargs["max_call_depth"] = max_call_depth
    return build_remote_batch_runner(caller, **kwargs), caller


def _members(count: int = 2) -> list[RemoteDelegation]:
    return [
        RemoteDelegation(
            tool_call_id=f"call-{i}", agent_id="planner", arguments={"query": "q"}
        )
        for i in range(count)
    ]


@pytest.mark.parametrize(
    ("configured", "depth", "should_skip"),
    [
        # 配 1：深度 1 已达上限，整批跳过；深度 0 未达，放行。
        (1, 1, True),
        (1, 0, False),
        # 配 5：深度 3 未达上限——若工厂漏传，执行器取默认 3，此处会被判为已达而跳过。
        (5, 3, False),
        (5, 5, True),
    ],
)
def test_the_configured_depth_limit_governs_the_admission(
    configured: int, depth: int, should_skip: bool
) -> None:
    """**深度判定用的是装配根传进来的上限，不是执行器的默认值。**

    第三组（配 5、深度 3）是关键：工厂漏传时执行器取默认 3，深度 3 会被判为
    已达上限而整批跳过——**与配了 5 应有的行为相反**。只测配 1 那两组会漏掉这个，
    因为 1 比默认值 3 更严，漏传时的表现恰好也是「跳过」。

    失败条件（实测）：把工厂里的 `max_call_depth=max_call_depth` 那一行去掉，
    第三组转红（配 5 深度 3 被误判为超限）。
    """
    executor, caller = _executor(max_call_depth=configured)
    members = _members()

    outcomes = asyncio.run(executor.run_batch(members, call_depth=depth))

    if should_skip:
        assert caller.calls == [], "达到上限时不该发起任何调用"
        assert len(outcomes) == len(members), "达到上限时整批应进跳过清单"
        assert all(
            outcome.skip_reason == SKIP_REASON_MAX_DEPTH for outcome in outcomes.values()
        ), f"跳过原因应是深度达限，实得 {[outcome.skip_reason for outcome in outcomes.values()]}"
    else:
        assert caller.calls == ["planner", "planner"], "未达上限时应逐个发起调用"


def test_the_default_stays_three_when_the_host_does_not_configure_it() -> None:
    """**宿主不配时默认 3，对齐存量（详设 §6.3.1）。**

    新增参数不得改变既有默认行为。

    失败条件（实测）：把工厂形参默认值由 3 改成别的数，本条转红。
    """
    executor, caller = _executor()

    at_limit = asyncio.run(executor.run_batch(_members(), call_depth=3))
    assert len(at_limit) == 2, "深度 3 应达默认上限、整批跳过"
    assert caller.calls == [], "达限时不该发起调用"

    below, caller_below = _executor()
    asyncio.run(below.run_batch(_members(), call_depth=2))
    assert caller_below.calls == ["planner", "planner"], "深度 2 未达默认上限，应放行"


def test_the_env_bridge_reads_the_hosts_intent() -> None:
    """**环境桥读得到宿主配置的深度上限。**

    它是宿主侧配置意图的入口，此前零生产消费方——全仓只有判据引用它。
    接通装配根这一跳之后，它读出来的值才有落点。

    本条只锁「读得到」这一端；「传到消费点」由上面两条锁。两端合起来才是一条通路。

    失败条件（实测）：把 `delegation_limits` 里读 `MAX_CALL_DEPTH` 那一支去掉，
    返回的字典没有 `max_call_depth` 键，本条转红。
    """
    from agent_runtime.bootstrap.legacy_compat.env_bridge import delegation_limits

    limits = delegation_limits({"MAX_CALL_DEPTH": "7"})

    assert limits.get("max_call_depth") == 7
