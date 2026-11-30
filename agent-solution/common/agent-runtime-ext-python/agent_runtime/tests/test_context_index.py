# coding: utf-8

"""会话索引：写序、生命周期、以及「按会话查询不再全量扫描」。

## 为什么要有这组

数据架构视图规定了会话索引项与就绪标志，含写序硬约束与三条生命周期，而实测整套机制
在代码里不存在、按会话列举走全量扫描。**既有判据一条都没红**——它们只验列举结果对不对，
而全量扫描的结果也是对的。结果正确掩盖了机制缺失。

本组按机制本身设判据：写序、就绪标志的三条生命周期、索引真的被用上。

## 用仓内的合规替身，不自造

`tests.doubles.ConformingCache` 已满足端口的全部方法面并记录每一次调用痕迹。
**「有没有走索引」只能从调用轨迹看出来**，从返回值看不出来——全量扫描的结果同样正确。

自造一个替身的代价实测过：它会缺端口里本该有的方法，而缺失只在静态检查时才现形；
更糟的是补齐它时容易顺手把断言也一起补掉。
"""
from __future__ import annotations

import base64

import pytest

pytest.importorskip("a2a")

from a2a.types.a2a_pb2 import ListTasksRequest, Task, TaskState  # noqa: E402

from agent_runtime.adapters.inbound.a2a.task_store import (  # noqa: E402
    RedisTaskStore,
    TaskStoreTTL,
)
from agent_runtime.tests.doubles import ConformingCache  # noqa: E402

_INDEX_PREFIX = "a2a:task-context:v2:"


def _index_key(context_id: str, task_id: str) -> str:
    """索引键的期望值——**判据自己按契约算，不引产品代码的函数**。

    会话标识段做 Base64-URL 无填充编码，对齐上游 `RedisTaskStore.java` 的
    `contextIndexPrefix`。引产品函数会让「编码被去掉」这种变异同步改变期望值，
    判据恒绿；照契约独立算一份，去掉编码即转红。
    """
    encoded = base64.urlsafe_b64encode(context_id.encode("utf-8")).decode("ascii").rstrip("=")
    return f"{_INDEX_PREFIX}{encoded}:{task_id}"
_READY_KEY = f"{_INDEX_PREFIX}ready"
_TASK_PREFIX = "a2a:task:"


def _task(task_id: str, context_id: str, state=TaskState.TASK_STATE_WORKING) -> Task:
    task = Task(id=task_id, context_id=context_id)
    task.status.state = state
    return task


def _written_keys(cache: ConformingCache) -> list:
    """按发生顺序取出写入过的键。"""
    return [op.split(":", 1)[1] for op in cache.ops if op.startswith("set:")]


def _scanned_patterns(cache: ConformingCache) -> list:
    return [op.split(":", 1)[1] for op in cache.ops if op.startswith("scan:")]


@pytest.mark.anyio
async def test_index_is_written_before_the_task() -> None:
    """**先写索引、后写 Task**（数据架构视图 §1.2 的硬约束）。

    两种写序在失败时的残留物不同：先索引后 Task 最坏留下悬挂索引（查询时跳过、随过期
    自愈）；先 Task 后索引最坏留下缺失索引——**Task 在而查不到**，续接、取消、重置
    全都会漏掉它，且不自愈。该写序让失败只朝无害方向偏。

    **这条判据能失败**：两次写入换个顺序即转红。
    """
    cache = ConformingCache()
    store = RedisTaskStore(cache)
    await store.save(_task("t1", "c1"), None)

    written = _written_keys(cache)
    index_key = _index_key("c1", "t1")
    assert index_key in written, f"索引项没写：{written}"
    assert f"{_TASK_PREFIX}t1" in written, f"任务快照没写：{written}"
    assert written.index(index_key) < written.index(f"{_TASK_PREFIX}t1"), (
        f"写序颠倒了（实际顺序 {written}）——先写 Task 会在索引写失败时留下缺失索引，"
        "那种残留有害且不自愈"
    )


@pytest.mark.anyio
async def test_saving_does_not_create_the_ready_flag() -> None:
    """保存**不创建**就绪标志，只在它已存在时续期。

    创建它意味着「全量索引已建立」，而保存只写了一个 Task 的索引项。在这里创建，
    后续查询会跳过重建——把「只有这一条有索引」当成「全都有索引」，
    其余既有任务从此查不到。

    **这条判据能失败**：把条件续期改成无条件写入即转红。
    """
    cache = ConformingCache()
    store = RedisTaskStore(cache)
    await store.save(_task("t1", "c1"), None)
    assert _READY_KEY not in cache.data, "保存创建了就绪标志，会让重建被永久跳过"


@pytest.mark.anyio
async def test_saving_renews_an_existing_ready_flag() -> None:
    """就绪标志**已存在时**随每次保存续期。

    不续期的话，索引项因持续写入而不断续命，而就绪标志会先到期——之后每次按会话查询
    都触发一次全量重建，重建又把它立回来，形成周期性的全量扫描。

    **这条判据能失败**：去掉续期即转红。
    """
    cache = ConformingCache()
    cache.data[_READY_KEY] = b"1"
    store = RedisTaskStore(cache, ttl=TaskStoreTTL(ttl_s=123))
    await store.save(_task("t1", "c1"), None)
    assert _READY_KEY in _written_keys(cache), (
        "就绪标志已存在却未被续期，之后会周期性触发全量重建"
    )
    assert cache.ttls[_READY_KEY] == 123, (
        f"续期用的过期时间不是配置值：{cache.ttls[_READY_KEY]}"
    )


@pytest.mark.anyio
async def test_context_query_uses_the_index_not_a_full_scan() -> None:
    """按会话查询**扫索引前缀，不扫任务前缀**。

    这是索引存在的全部理由。判的是扫描模式——从返回值看不出走没走索引，
    全量扫描的结果同样正确。

    **这条判据能失败**：把按会话查询改回全量扫描即转红。
    """
    cache = ConformingCache()
    store = RedisTaskStore(cache)
    await store.save(_task("t1", "c1"), None)
    await store.save(_task("t2", "c2"), None)
    cache.data[_READY_KEY] = b"1"          # 已建过索引，不触发重建
    cache.ops.clear()

    result = await store.list(ListTasksRequest(context_id="c1"), None)

    assert [t.id for t in result.tasks] == ["t1"], f"查错了：{[t.id for t in result.tasks]}"
    scans = _scanned_patterns(cache)
    assert scans, "一次扫描都没有，判据没测到查询路径"
    assert all(s.startswith(_INDEX_PREFIX) for s in scans), (
        f"按会话查询仍在扫任务前缀：{scans}——索引没被用上，代价随任务总数增长"
    )


@pytest.mark.anyio
async def test_missing_ready_flag_triggers_a_rebuild_then_sets_the_flag() -> None:
    """就绪标志缺失时**全量重建索引，然后立标志**。

    重建是兜底：覆盖索引机制刚启用（既有任务尚无索引项）或索引项异常缺失。
    不立标志的话每次查询都要重建一遍。

    **这条判据能失败**：去掉重建或去掉立标志，任一即转红。
    """
    cache = ConformingCache()
    # 既有任务直接塞进存储，模拟「索引机制启用前就存在的任务」——它们没有索引项。
    for tid, cid in (("old1", "cA"), ("old2", "cA"), ("old3", "cB")):
        cache.data[f"{_TASK_PREFIX}{tid}"] = _task(tid, cid).SerializeToString()

    store = RedisTaskStore(cache)
    result = await store.list(ListTasksRequest(context_id="cA"), None)

    assert sorted(t.id for t in result.tasks) == ["old1", "old2"], (
        f"重建后按会话查不全：{[t.id for t in result.tasks]}"
    )
    assert _index_key("cA", "old1") in cache.data, "重建没有为既有任务写索引项"
    assert _index_key("cB", "old3") in cache.data, "重建只建了被查的那个会话，不是全量"
    assert _READY_KEY in cache.data, "重建后没立就绪标志，每次查询都会重建一遍"


@pytest.mark.anyio
async def test_second_query_does_not_rebuild() -> None:
    """标志已立之后，再查**不重建**。

    **反面判据**：只测「缺失时重建」不能证明标志有用——一个每次都重建的实现同样通过。
    """
    cache = ConformingCache()
    cache.data[f"{_TASK_PREFIX}t1"] = _task("t1", "c1").SerializeToString()
    store = RedisTaskStore(cache)
    await store.list(ListTasksRequest(context_id="c1"), None)   # 第一次：重建
    cache.ops.clear()
    await store.list(ListTasksRequest(context_id="c1"), None)   # 第二次

    scans = _scanned_patterns(cache)
    assert all(s.startswith(_INDEX_PREFIX) for s in scans), (
        f"第二次查询又扫了任务前缀：{scans}——就绪标志没起到跳过重建的作用"
    )


@pytest.mark.anyio
async def test_dangling_index_is_skipped_not_fatal() -> None:
    """悬挂索引（指向已删任务）在查询时**跳过**，不报错。

    这是写序刻意允许的无害残留。若它让查询失败，那个写序的全部前提就不成立了。

    **这条判据能失败**：把读不到的条目改成抛错即转红。
    """
    cache = ConformingCache()
    store = RedisTaskStore(cache)
    await store.save(_task("t1", "c1"), None)
    del cache.data[f"{_TASK_PREFIX}t1"]        # 任务没了，索引项还在
    cache.data[_READY_KEY] = b"1"

    result = await store.list(ListTasksRequest(context_id="c1"), None)
    assert list(result.tasks) == [], f"悬挂索引应被跳过，实得 {result.tasks}"


@pytest.mark.anyio
async def test_delete_removes_the_index_entry_too() -> None:
    """删除任务时**一并删索引项**。

    只删快照会留下悬挂索引——虽无害，但会让后续查询白读一次。

    **这条判据能失败**：删除时不删索引即转红。
    """
    cache = ConformingCache()
    store = RedisTaskStore(cache)
    await store.save(_task("t1", "c1"), None)
    await store.delete("t1", None)
    assert _index_key("c1", "t1") not in cache.data, "索引项没删掉"
    assert f"{_TASK_PREFIX}t1" not in cache.data, "任务快照没删掉"


@pytest.mark.anyio
async def test_batched_read_covers_more_than_one_batch() -> None:
    """任务数超过一批时**分批读完，不漏不重**。

    批量读的边界最容易错：少读最后一批不会报错，只是结果少几条——而调用方无从察觉。

    **这条判据能失败**：把批大小的切片写错即转红。
    """
    cache = ConformingCache()
    store = RedisTaskStore(cache)
    total = 250                              # 跨三批
    for i in range(total):
        await store.save(_task(f"t{i}", "c1"), None)
    cache.data[_READY_KEY] = b"1"

    result = await store.list(ListTasksRequest(context_id="c1"), None)
    assert len(result.tasks) == total, f"跨批读漏了：{len(result.tasks)}/{total}"
    assert result.total_size == total


@pytest.mark.anyio
async def test_a_colon_in_the_context_cannot_break_the_key_structure() -> None:
    """含冒号的会话标识不得劈开索引命名空间（G-05）。

    会话标识由上游平台给、runtime 按对外兼容原则不拒绝它。原样拼键时
    `a2a:task-context:v?:{会话}:{任务}` 的分段会错位——另一个会话可以构造出
    与本会话相同的前缀。编码后该段恒不含分隔符。

    **这条判据能失败**：去掉 `_context_index_prefix` 里的编码即转红。
    """
    cache = ConformingCache()
    store = RedisTaskStore(cache)
    await store.save(_task("t1", "victim"), None)
    # 攻击者的会话标识里带分隔符，试图伪装成 `victim` 会话下的一项
    await store.save(_task("t2", "victim:t1:x"), None)

    victim_prefix = _index_key("victim", "")
    hits = [k for k in cache.data if k.startswith(victim_prefix)]
    assert hits == [_index_key("victim", "t1")], f"命名空间被劈开：{hits}"


@pytest.mark.anyio
async def test_the_context_segment_is_encoded_like_upstream() -> None:
    """会话标识段的编码形态与上游逐字一致（Base64-URL 无填充）。

    对齐 `openJiuwen/agent-runtime-java` 的 `RedisTaskStore.java` 的 `contextIndexPrefix`。
    """
    cache = ConformingCache()
    store = RedisTaskStore(cache)
    await store.save(_task("t1", "conv-1"), None)

    expected = base64.urlsafe_b64encode(b"conv-1").decode("ascii").rstrip("=")
    assert f"{_INDEX_PREFIX}{expected}:t1" in cache.data, sorted(cache.data)
    assert f"{_INDEX_PREFIX}conv-1:t1" not in cache.data, "会话标识仍是原样拼入"
