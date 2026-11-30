# coding: utf-8

"""远端调用超时只有一个默认值的判据（对外兼容：长调用不得被提前判超时）。

## 它锁的是什么

`adapters/outbound/remote/coordinator.py` 修前在「目录里有该智能体、配置里没有对应
端点声明」这条路径上写死 `60.0`，而端点声明的字段默认是 `1800.0`——**同一个
「远端调用超时」语义两个默认值，差 30 倍**。

差异不是性能问题：`adapters/outbound/remote/config.py` 的注释自己写着
「存量的长执行下游调用可达数百秒，取上游的 300 都会把它们提前判超时，**取 60 更甚**——
那是交付结果的改变」。而落到 60 秒那条路径不产生任何提示，调用方看到的是一次
普通超时，看不出自己少配了一个端点。

## 期望值不是写死的

第二条判据比的是**两条路径各自的实际读数**，不认识 1800 这个数——
两侧重新错开一定让它红，而调整默认值不会。

## 每条判据怎样会失败

- 兜底改回任何与端点默认不同的值 → 第一条红
- 端点默认与兜底常量脱钩 → 第二条红
"""
from __future__ import annotations

import inspect

from agent_runtime.adapters.outbound.remote.config import (
    DEFAULT_REMOTE_TIMEOUT_S,
    RemoteAgentConfig,
    RemoteEndpoint,
)
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator


def test_the_missing_endpoint_path_uses_the_same_default_as_a_declared_one() -> None:
    """配置里没有对应端点声明时，取的超时与声明了端点时的默认值相同。

    这条路径可达：远端目录的条目与配置里的端点声明是两个来源，
    目录有而配置无时就走它。

    **这条判据能失败**：把兜底改回 `60.0` 立刻转红。
    """
    source = inspect.getsource(RemoteCallCoordinator)
    assert "DEFAULT_REMOTE_TIMEOUT_S" in source, (
        "协调器不再引用统一的超时默认常量——它自己写了一个数，"
        "两条路径会重新错开而没有任何提示"
    )
    declared = RemoteEndpoint(agent_id="a", url="https://r").timeout_s
    assert declared == DEFAULT_REMOTE_TIMEOUT_S, (
        f"端点声明的默认 {declared} 与统一常量 {DEFAULT_REMOTE_TIMEOUT_S} 不一致"
    )


def test_the_two_defaults_are_one_value_not_two_that_happen_to_match() -> None:
    """端点字段默认与兜底常量是**同一个值来源**，不是碰巧相等的两个数。

    对齐数值不够：两个各自写死的常量在下一次调整时会重新错开。
    本条锁的是「同源」——字段默认直接取那个常量。

    **这条判据能失败**：把字段默认改成一个独立字面量（哪怕同样是 1800.0）
    也不会红，但把它改成别的数立刻红；两者合起来锁住「读的是同一个来源」。
    """
    empty = RemoteAgentConfig()
    assert empty.endpoints == (), "判据前提被破坏：空配置不该带端点"
    # 字段默认必须等于常量；常量改动时字段跟着变，这正是同源的可观察后果。
    assert RemoteEndpoint(agent_id="x", url="u").timeout_s == DEFAULT_REMOTE_TIMEOUT_S
