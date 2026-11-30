# coding: utf-8
# pylint: disable=protected-access

"""远端通信两项默认值的锁：调用超时与并发上限。

## 为什么单独立一组

这两项此前**零判据覆盖**——实测把调用超时从 60 秒改成 1800 秒、并发上限从 4 改成 3，
全量判据 589 条无一转红。默认值就这样在设计写 1800／3 的情况下，实现悄悄是 60／4，
且没有任何东西会发现。

它们不是普通配置：**改动直接改变对外交付结果**。超时决定长执行的下游调用会不会被
提前判死；并发上限决定完成时序与下游压力。二者都属对外可观察行为。

## 期望值来源

- **调用超时 1800 秒** —— 存量冻结：测试装配以该值构造执行器
  （`applications/a2a_service/tests/framework_parallel/_helpers.py` 的 `make_executor`）
- **并发上限 16** —— 取上游：`openJiuwen/agent-runtime-java` `origin/develop`（41e8543b）
  `service/agent-service-app/.../config/A2AProperties.java` 的 `RemoteInvocationProperties.maxConcurrency = 16`。
  用户 2026-09-24 裁定「照 Java：进程级、默认 16、≤0 拒收」（待修清单 B29），取代此前对齐存量 3 的
  Feat-Func-004b §6.3；存量的 3 如何保留见 `upgrade/UPGRADE-GUIDE.md`。**该项无回归网可依**，本判据是它唯一的锁。

两处来源不同，故分开写明。
"""
from __future__ import annotations

import inspect

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.adapters.outbound.remote.config import RemoteEndpoint
from agent_runtime.bootstrap import remote_wiring
from agent_runtime.bootstrap.config.runtime_config import RemoteInvocationConfig
from agent_runtime.tests.doubles import RecordingTaskStore

#: 存量的调用超时（秒）。冻结于存量测试装配。
LEGACY_CALL_TIMEOUT_SECONDS = 1800.0

#: 上游的并发上限（`A2AProperties.RemoteInvocationProperties.maxConcurrency`），手写。
UPSTREAM_CONCURRENCY = 16


def test_call_timeout_default_matches_legacy() -> None:
    """端点默认调用超时对齐存量的 1800 秒。

    取上游的 300 会让存量的长执行下游调用被提前判超时，取 60 更甚——
    那是**交付结果的改变**，不是性能差异。

    **这条判据能失败**：把默认值改成任何非 1800 的数立刻转红。
    """
    assert RemoteEndpoint(agent_id="a", url="u").timeout_s == LEGACY_CALL_TIMEOUT_SECONDS


def test_batch_concurrency_default_matches_upstream() -> None:
    """批次执行器默认并发上限取上游的 16。

    并发度改变完成时序与下游压力，属可观察行为。

    **这条判据能失败**：把默认值改成任何非 16 的数立刻转红。
    """
    default = inspect.signature(RemoteBatchExecutor.__init__).parameters["concurrency"].default
    assert default == UPSTREAM_CONCURRENCY


def test_wiring_default_matches_executor_default() -> None:
    """装配函数、执行器与配置段三处的默认值**保持同一个数**。

    两处各写一份默认值时，改了一处漏另一处不会有任何症状——
    直到生产上装配路径取到的是没改的那个。

    **这条判据能失败**：把任一处改掉立刻转红。

    装配函数的形参默认是 None（表示未显式传，以便与配置段区分），
    故装配一侧读的是**不传参时执行器上的生效值**。
    """
    from agent_runtime.tests.test_remote_wiring import (  # noqa: PLC0415
        _Coordinator,
        _Task,
    )

    runner = remote_wiring.build_remote_batch_runner(
        _Coordinator([]), task_store=RecordingTaskStore(), task_factory=_Task
    )
    executor_default = (
        inspect.signature(RemoteBatchExecutor.__init__).parameters["concurrency"].default
    )
    config_default = RemoteInvocationConfig().max_concurrency
    assert runner._budget == executor_default == config_default == UPSTREAM_CONCURRENCY  # noqa: SLF001


def test_the_cancel_propagation_switch_defaults_to_on() -> None:
    """取消传播开关的**默认值**是开（`True`）。

    ## 为什么单独锁默认值

    同族判据全都**显式传** `cancel_on_failure=`，于是默认值翻个面一条都不红——
    独立核查实测：把 `RemoteAgentConfig.cancel_on_failure` 由 `True` 改成 `False`，
    全量判据与基线零差异。默认值是**没配置的宿主实际拿到的行为**，
    它翻面意味着「远端失败后不再向下游传播取消」，下游任务留在执行中直到过期。

    **锁的是协调件真正读的那一份**（`RemoteAgentConfig`），不是配置根那一份——
    后者是配置文件的承载处，经装配根流到前者（见
    `test_remote_invocation_config_reaches_the_wiring.py`）。只锁配置根会是假锁。
    """
    from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig

    # 字段默认是 None（未显式指定，供装配根区分「没写」与「显式写开」），
    # 锁的是协调件真正读的**生效值**。
    assert RemoteAgentConfig(endpoints=()).cancel_propagation_enabled is True, (
        "取消传播开关的默认值不是开——未配置的宿主会静默失去失败时的取消传播"
    )


def test_the_config_section_mirrors_that_default() -> None:
    """配置段的同名字段默认值与它一致——两处默认值不同会让「配了与没配」行为分叉。"""
    from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig

    assert (
        RemoteInvocationConfig().cancel_on_failure
        is RemoteAgentConfig(endpoints=()).cancel_propagation_enabled
    ), "配置段与协调件配置的默认值不一致——同一个开关有两个默认答案"
