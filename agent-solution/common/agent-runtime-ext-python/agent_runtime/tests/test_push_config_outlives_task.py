# coding: utf-8

"""回调配置的存活期不短于 Task 快照的判据（对外兼容：终态通知不得永久丢失）。

## 它锁的是什么

权威 `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:43`
逐字要求「同步创建并关联**本次 Task** 的 callback 配置」——配置是那个 Task 的附属物。
修前配置写死 1800 秒、Task 快照 604800 秒，差 336 倍：任务挂起超过 30 分钟后到达终态时，
`get_info` 返回空、投递路径直接返回，**客户端永远等不到通知**，且全程无任何日志。

## 期望值不是写死的

两侧的存活期都从**同一个假缓存的实际写入参数**读出来，再互相比较——
判据不认识 604800 这个数，改配置不会让它失效，而两侧重新错开一定让它红。
用被测代码的常量做期望值，等于判据永远同意代码。

## 每条判据怎样会失败

- 配置存活期改回独立常量 → 第一条红（两个读数不再相等）
- 配置存活期短于 Task → 第一条红
- 构造参数不再接受共用的存活期配置 → 第二条红（宿主调整时两侧会重新错开）
"""
from __future__ import annotations

import asyncio

from a2a.types.a2a_pb2 import Task, TaskPushNotificationConfig

from agent_runtime.adapters.call_context import system_call_context
from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore, TaskStoreTTL
from agent_runtime.adapters.inbound.a2a.webhook import (
    RedisPushNotificationConfigStore,
    WebhookSettings,
)
from agent_runtime.tests.doubles import ConformingCache

# `ConformingCache` 是**全仓共享的合规替身，不自建第二份**：各写一份会让口径漂移，
# 且每份都可能宽松得不一样（`tools/harness_coverage_guard.py` 守这条）。
# 它按键记录每次写入携带的存活期，正是本判据要读的东西。


def _trusting_settings() -> WebhookSettings:
    return WebhookSettings(enabled=True, allowed_hosts=["cb.example"], allowed_schemes=["https"])


def _config(url: str = "https://cb.example/hook") -> TaskPushNotificationConfig:
    config = TaskPushNotificationConfig()
    config.url = url
    return config


def test_the_callback_config_lives_at_least_as_long_as_the_task_snapshot() -> None:
    """同一部署下，配置的存活期不短于 Task 快照的存活期。

    两个读数都取自假缓存记录的**实际写入参数**，判据不认识任何具体秒数。

    **这条判据能失败**：把配置存活期改回独立常量 1800 立刻转红。
    """
    task_cache = ConformingCache()
    config_cache = ConformingCache()
    context = system_call_context()

    task_store = RedisTaskStore(task_cache)
    config_store = RedisPushNotificationConfigStore(
        config_cache, settings=_trusting_settings()
    )

    async def _drive() -> None:
        task = Task()
        task.id = "t-1"
        task.context_id = "c-1"
        await task_store.save(task, context)
        await config_store.set_info("t-1", _config(), context)

    asyncio.run(_drive())

    task_ttls = [v for v in task_cache.ttls.values() if v is not None]
    config_ttls = [v for v in config_cache.ttls.values() if v is not None]
    assert task_ttls, "Task 保存路径没写入任何存活期，判据前提被破坏"
    assert config_ttls, "配置注册路径没写入任何存活期，判据前提被破坏"
    task_ttl = min(task_ttls)
    config_ttl = min(config_ttls)
    assert config_ttl >= task_ttl, (
        f"回调配置只活 {config_ttl} 秒而 Task 快照活 {task_ttl} 秒——"
        f"挂起超过 {config_ttl} 秒的任务到达终态时配置已过期，通知永久丢失且无信号"
    )


def test_both_sides_can_be_driven_by_one_shared_ttl_setting() -> None:
    """宿主给两侧传同一个存活期配置时，两侧跟着一起变。

    **对齐常量不够**：`TaskStoreTTL` 是可配置的，两个各自写死的常量在宿主调整时
    会重新错开。本条锁的是「同源」而非「相等」。

    **这条判据能失败**：让配置存储不再接受存活期参数（退回内部常量）立刻转红。
    """
    shared = TaskStoreTTL(ttl_s=99)
    task_cache = ConformingCache()
    config_cache = ConformingCache()
    context = system_call_context()

    task_store = RedisTaskStore(task_cache, ttl=shared)
    config_store = RedisPushNotificationConfigStore(
        config_cache, settings=_trusting_settings(), ttl=shared
    )

    async def _drive() -> None:
        task = Task()
        task.id = "t-2"
        task.context_id = "c-2"
        await task_store.save(task, context)
        await config_store.set_info("t-2", _config(), context)

    asyncio.run(_drive())

    assert set(config_cache.ttls.values()) == {99}, f"配置侧没跟随共用配置：{config_cache.ttls}"
    assert set(task_cache.ttls.values()) == {99}, f"Task 侧没跟随共用配置：{task_cache.ttls}"
