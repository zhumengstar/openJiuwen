"""活跃任务查询判据（§4.7.3；用例 T64、T85–T89）。

用替身驱动 `HostedActiveTaskAggregator` 与 `handle_active_task_query`，锁定：
无参聚合读闸一次／无闸取列表和、带参只读目标、重复与空白 400、未登记 404、
未配置特性无参 200 降级带参 404、字段顺序、两实例同名 Task 并存。
"""

from __future__ import annotations

from starlette.datastructures import QueryParams

from agent_runtime.adapters.outbound.concurrency.task_quota import (
    HostedActiveTaskAggregator,
)
from agent_runtime.bootstrap.hosted_task_query import handle_active_task_query
from agent_runtime.ports.task_admission import (
    ActiveTaskInfo,
    ConcurrencyLoadSnapshot,
)


class _Gate:
    def __init__(self, limit: int, count: int):
        self._limit = limit
        self._count = count
        self.reads = 0

    @property
    def max_concurrent_tasks(self) -> int:
        return self._limit

    async def current_count(self) -> int:
        self.reads += 1
        return self._count


class _Tracker:
    def __init__(self, tasks, limit: int):
        self.tasks = list(tasks)
        self._limit = limit

    async def snapshot(self) -> ConcurrencyLoadSnapshot:
        infos = [
            ActiveTaskInfo(t, c, s, st) for t, c, s, st in self.tasks
        ]
        return ConcurrencyLoadSnapshot(self._limit, len(infos), infos)


class _Catalog:
    def __init__(self, published: bool, ids):
        self._published = published
        self._ids = list(ids)

    @property
    def is_published(self) -> bool:
        return self._published

    def instances(self) -> list[str]:
        if not self._published:
            raise RuntimeError("not ready")
        return list(self._ids)


class _Req:
    def __init__(self, qs: str = ""):
        self.query_params = QueryParams(qs)


async def _run(catalog, aggregator, qs=""):
    return await handle_active_task_query(
        _Req(qs), catalog=catalog, aggregator=aggregator
    )


def _t(task_id, conv, status="RUNNING", started="2026-01-01T00:00:00Z"):
    return (task_id, conv, status, started)


# —— T85：不限制（-1），无闸；无参查询取两实例列表条数之和 ——


async def test_t85_unlimited_no_gate_sum_of_lists():
    gate = None
    aggregator = HostedActiveTaskAggregator(
        gate, [("a", _Tracker([_t("ta", "ca")], -1)), ("b", _Tracker([_t("tb", "cb")], -1))]
    )
    catalog = _Catalog(True, ["a", "b"])
    r = await _run(catalog, aggregator)
    assert r.status_code == 200
    data = r.body.decode()
    assert '"maxConcurrentTasks":-1' in data
    assert '"currentActiveTasks":2' in data


# —— T86：有闸，无参查询读闸一次、tasks 拼接、字段顺序 ——


async def test_t86_gate_aggregate_reads_gate_once():
    gate = _Gate(limit=5, count=2)
    aggregator = HostedActiveTaskAggregator(
        gate, [("a", _Tracker([_t("ta", "ca")], 5)), ("b", _Tracker([_t("tb", "cb")], 5))]
    )
    catalog = _Catalog(True, ["a", "b"])
    r = await _run(catalog, aggregator)
    data = r.body.decode()
    assert gate.reads == 1  # 只读一次
    assert '"maxConcurrentTasks":5' in data
    assert '"currentActiveTasks":2' in data
    # 字段顺序
    assert data.index("maxConcurrentTasks") < data.index("currentActiveTasks") < data.index("tasks")


# —— T87：带参只读目标；空白 400；未知 404 无体；关闭后 404 ——


async def test_t87_single_reads_target_only():
    gate = _Gate(limit=5, count=9)
    aggregator = HostedActiveTaskAggregator(
        gate, [("a", _Tracker([_t("ta", "ca")], 5)), ("b", _Tracker([_t("tb", "cb")], 5))]
    )
    catalog = _Catalog(True, ["a", "b"])
    r = await _run(catalog, aggregator, "agentId=a")
    assert r.status_code == 200
    data = r.body.decode()
    # 只含 a 的任务，计数取条数（1），maxConcurrentTasks 为进程上限（5）
    assert '"currentActiveTasks":1' in data
    assert '"maxConcurrentTasks":5' in data
    assert "ta" in data and "tb" not in data


async def test_t87_blank_400():
    gate = _Gate(limit=5, count=9)
    aggregator = HostedActiveTaskAggregator(gate, [("a", _Tracker([], 5))])
    catalog = _Catalog(True, ["a"])
    r = await _run(catalog, aggregator, "agentId=")
    assert r.status_code == 400
    assert "agentId must not be blank" in r.body.decode()


async def test_t87_unknown_404_no_body():
    gate = _Gate(limit=5, count=9)
    aggregator = HostedActiveTaskAggregator(gate, [("a", _Tracker([], 5))])
    catalog = _Catalog(True, ["a"])
    r = await _run(catalog, aggregator, "agentId=zz")
    assert r.status_code == 404
    assert r.body == b""


async def test_t87_duplicate_400():
    gate = _Gate(limit=5, count=9)
    aggregator = HostedActiveTaskAggregator(gate, [("a", _Tracker([], 5))])
    catalog = _Catalog(True, ["a"])
    r = await _run(catalog, aggregator, "agentId=a&agentId=a")
    assert r.status_code == 400
    assert "agentId must be a single value" in r.body.decode()


async def test_t87_closed_instance_404():
    gate = _Gate(limit=5, count=9)
    aggregator = HostedActiveTaskAggregator(
        gate, [("a", _Tracker([_t("ta", "ca")], 5)), ("b", _Tracker([_t("tb", "cb")], 5))]
    )
    # 目录关闭后 a 不再登记
    catalog = _Catalog(False, ["a", "b"])
    r = await _run(catalog, aggregator, "agentId=a")
    assert r.status_code == 404


# —— T88：两实例同名 Task 并存，互不覆盖 ——


async def test_t88_same_task_id_coexist():
    gate = _Gate(limit=5, count=2)
    aggregator = HostedActiveTaskAggregator(
        gate,
        [("a", _Tracker([_t("t1", "ca")], 5)), ("b", _Tracker([_t("t1", "cb")], 5))],
    )
    catalog = _Catalog(True, ["a", "b"])
    r = await _run(catalog, aggregator)
    data = r.body.decode()
    assert data.count('"taskId":"t1"') == 2


# —— T89：并发特性未配置，无参 200 降级、带参 404 ——


async def test_t89_unconfigured_no_param_200_degraded():
    aggregator = HostedActiveTaskAggregator(None, [("a", None), ("b", None)])
    catalog = _Catalog(True, ["a", "b"])
    r = await _run(catalog, aggregator)
    assert r.status_code == 200
    assert '"maxConcurrentTasks":-1' in r.body.decode()
    assert '"currentActiveTasks":0' in r.body.decode()
    assert '"tasks":[]' in r.body.decode()


async def test_t89_unconfigured_with_param_404():
    aggregator = HostedActiveTaskAggregator(None, [("a", None), ("b", None)])
    catalog = _Catalog(True, ["a", "b"])
    r = await _run(catalog, aggregator, "agentId=a")
    assert r.status_code == 404
    assert r.body == b""


# —— T64：取消 a 的会话后，b 的活跃数不变（各实例跟踪器独立） ——


async def test_t64_cancel_a_does_not_affect_b():
    tracker_a = _Tracker([_t("ta", "ca")], 5)
    tracker_b = _Tracker([_t("tb", "cb")], 5)
    aggregator = HostedActiveTaskAggregator(
        _Gate(limit=5, count=2), [("a", tracker_a), ("b", tracker_b)]
    )
    catalog = _Catalog(True, ["a", "b"])
    # a 的会话被取消：a 的跟踪器列表清空
    tracker_a.tasks = []
    r = await _run(catalog, aggregator, "agentId=b")
    assert r.status_code == 200
    assert '"currentActiveTasks":1' in r.body.decode()
