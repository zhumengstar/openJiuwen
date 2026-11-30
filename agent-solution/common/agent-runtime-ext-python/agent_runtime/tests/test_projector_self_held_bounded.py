# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""投影器的两张自持映射必须有界。

它们的键随任务增长，且投影器是装配期单例、活到进程结束，
又没有终态清理点——不设上限就是内存无界增长。
同包的准入存储早有这套范式（容量 + 最久未用逐出），此处沿用。
"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.outbound.bus.task_projector import (
    DEFAULT_SELF_HELD_CAPACITY,
    TaskStateProjector,
)


def _projector(capacity: int) -> TaskStateProjector:
    return TaskStateProjector(
        admission=None, publisher=None, projections=None, capacity=capacity
    )


def test_tenant_map_stops_growing_at_the_capacity() -> None:
    """归属映射写满上限后不再增长。"""
    projector = _projector(8)
    for i in range(200):
        projector.remember_tenant(f"task-{i}", f"tenant-{i}")
    assert len(projector._task_tenants) == 8, "归属映射越过了容量上限"


def test_revision_map_stops_growing_at_the_capacity() -> None:
    """修订号回落表写满上限后不再增长。"""
    projector = _projector(8)
    for i in range(200):
        projector._revision_of(object(), f"task-{i}")
    assert len(projector._fallback_revisions) == 8, "修订号回落表越过了容量上限"


def test_reading_a_tenant_keeps_it_from_being_evicted_first() -> None:
    """读也算使用——否则长任务会因为「久未写入」先被逐出。

    **这条挡的是逐出顺序错**：只按写入时间排序时，一个反复被读取的长任务
    会排在最前面被逐出，而它恰恰是最该留着的。
    """
    projector = _projector(3)
    for name in ("a", "b", "c"):
        projector.remember_tenant(name, f"t-{name}")
    projector.tenant_of_task("a")  # a 变成最近使用
    projector.remember_tenant("d", "t-d")  # 挤掉最久未用的，应当是 b
    assert projector.tenant_of_task("a") == "t-a", "被读过的那条不该先被逐出"
    assert projector.tenant_of_task("b") == "", "最久未用的那条应当已被逐出"


def test_eviction_is_logged_not_silent(caplog: pytest.LogCaptureFixture) -> None:
    """逐出必须留声音。

    静默逐出会让两处行为悄悄改变：归属核验从「拦下」变「放行」、
    修订号从「递增」变「重号」。两者都不报错、都不留痕。
    """
    projector = _projector(2)
    with caplog.at_level("WARNING"):
        for i in range(5):
            projector.remember_tenant(f"task-{i}", "tenant")
    assert any("逐出" in r.message for r in caplog.records), "逐出没有留下任何记录"


def test_the_default_capacity_matches_the_dedup_store() -> None:
    """默认容量与同包判重存储同源。

    两者的键都随任务增长、保留窗口应当同量级；不一致时先满的那个先失效，
    而两者的失效方式不同——修订号重号会被判重误丢，归属丢失会放行越权读取。
    """
    from agent_runtime.adapters.outbound.bus.memory_store import DEFAULT_CAPACITY

    assert DEFAULT_SELF_HELD_CAPACITY == DEFAULT_CAPACITY
