# coding: utf-8

"""FEAT-003 ClusterRuntimeRedisClient：bytes 面（继承单机）+ Lua 原子 cas（venv，fakeredis[lua]）。

注入 fakeredis 验 store 逻辑（RedisCluster 多节点路由归 redis-py，非本层职责）。cas 走 Lua
EVAL——需 fakeredis 的 lua 扩展（lupa），缺则跳。验 None(期望不存在) 与 b""(期望空值) 不歧义。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("redis")
fakeredis = pytest.importorskip("fakeredis")
pytest.importorskip("lupa")  # fakeredis EVAL 需 lua 扩展
import fakeredis.aioredis  # noqa: E402

from agent_runtime.adapters.outbound.cache_redis.cluster import (
    ClusterRuntimeRedisClient,  # noqa: E402
)
from agent_runtime.adapters.outbound.cache_redis.factory import (  # noqa: E402
    CacheConfig,
    build_cache_store,
)
from agent_runtime.adapters.outbound.cache_redis.resilient import (
    ResilientRuntimeRedisClient,  # noqa: E402
)
from agent_runtime.adapters.outbound.cache_redis.standalone import (  # noqa: E402
    StandaloneRuntimeRedisClient,
)


def _run(coro):
    return asyncio.run(coro)


def _store():
    return ClusterRuntimeRedisClient(fakeredis.aioredis.FakeRedis())


def test_bytes_surface_inherited():
    """集群实现继承同一字节面——同一段调用码换个拓扑仍成立。

    权威 `FEAT-003:42` MUST：不同 Redis endpoint 拓扑与适配实现对上层暴露的操作接口
    **必须保持一致**，切换接入方式不得要求业务代码变化。
    """
    async def run():
        s = _store()
        await s.set("k", b"v", ttl_s=50)
        got = await s.get("k")
        exists = await s.exists("k")
        vals = await s.mget(["k", "missing"])
        return got, exists, vals

    got, exists, vals = _run(run())
    assert got == b"v"
    assert exists is True
    assert vals == [b"v", None]


def test_factory_cluster_returns_cluster_store():
    """集群拓扑经同一工厂装出集群实现（权威 `FEAT-003:40`、`FEAT-003:38`）。

    `:40` MUST：须以**同一操作接口**接入集群版，路由与故障处理由对应数据源实现承接；
    `:38` MUST：须支持配置指定拓扑，取值至少含单机与集群。本判据断言配置为集群时
    工厂产出的是集群实现且外层裹着韧性层——拓扑选择与操作接口的分离正是这两条的要求。
    """
    injected = fakeredis.aioredis.FakeRedis()
    got = build_cache_store(CacheConfig(endpoint_type="cluster"), client=injected)
    # 工厂裹 DFX 层（数据视图 §3）：外层 Resilient，内层才是具体实现
    assert isinstance(got, ResilientRuntimeRedisClient)
    assert isinstance(got.delegate, ClusterRuntimeRedisClient)


class _ClusterLikeFake:
    """替身：照真实集群客户端的行为做多键命令，不照单机的。

    **既有判据注入的是单机 `FakeRedis`**，它的 `mget` 对任意键都成功——
    于是「集群下多键读取会不会被 `CROSSSLOT` 拒」这件事，在那条判据里
    根本没有被问过。这就是特性审计把 `FEAT-003` 那条 MUST 记成假绿的原因：
    端口签名一致被当成了运行契约一致。

    本替身用**键名首字母**冒充 hash slot，够用来分组：
    - `mget` 只在全部键同 slot 时返回，否则抛 —— 与真实集群一致；
    - `mget_nonatomic` 按 slot 分组逐组读，再按调用方给的键序重排。
    """

    def __init__(self, data: dict[str, bytes]):
        self._data = data

    @staticmethod
    def _slot(key: str) -> str:
        return key[:1]

    async def mget(self, keys):
        slots = {self._slot(k) for k in keys}
        if len(slots) > 1:
            raise RuntimeError(
                "CROSSSLOT Keys in request don't hash to the same slot")
        return [self._data.get(k) for k in keys]

    async def mget_nonatomic(self, keys):
        by_slot: dict[str, list[str]] = {}
        for k in keys:
            by_slot.setdefault(self._slot(k), []).append(k)
        fetched: dict[str, bytes | None] = {}
        for group in by_slot.values():
            # `strict=True`：`mget()` 按 keys 逐个取，两边必然等长。
            # 真不等长说明这个仿真件自己坏了，该当场炸而不是静默截断——
            # 截断的话缺的那几个键会被读成 None，与「Redis 里没有」不可分辨。
            for k, v in zip(group, await self.mget(group), strict=True):
                fetched[k] = v
        return [fetched.get(k) for k in keys]


def test_mget_across_slots_goes_through_the_nonatomic_path():
    """跨 slot 的多键读取必须读得回来，且键序与调用方给的一致。

    权威 `FEAT-003` 那条 MUST 要的是「切换 Redis 接入方式不得要求业务代码变化」。
    任务快照键不带 hash tag，批量读必然跨 slot——**基类那条单条 `MGET` 的路
    在集群下必抛**，同一份业务代码于是单机跑通、集群不通。

    怎样才会失败：把集群实现的 `mget` 覆写删掉即红（下一条判据把这件事钉死）。
    """
    fake = _ClusterLikeFake({"a1": b"va", "b1": b"vb"})
    store = ClusterRuntimeRedisClient(fake)
    got = _run(store.mget(["a1", "b1", "a-missing"]))
    assert got == [b"va", b"vb", None]


def test_the_base_class_path_really_would_fail_on_a_cluster_client():
    """把上一条判据钉住：基类那条路在同一个替身上确实抛。

    **没有这一条，上一条判据无法区分「覆写生效了」与「替身太宽容」。**
    """
    fake = _ClusterLikeFake({"a1": b"va", "b1": b"vb"})
    base = StandaloneRuntimeRedisClient(fake)
    with pytest.raises(RuntimeError, match="CROSSSLOT"):
        _run(base.mget(["a1", "b1"]))


def test_mget_falls_back_to_the_base_path_without_a_cluster_client():
    """注入的不是集群客户端时回落基类——工厂降级与单机替身都走这一支。"""
    store = ClusterRuntimeRedisClient(fakeredis.aioredis.FakeRedis())

    async def run():
        await store.set("k", b"v", ttl_s=50)
        return await store.mget(["k", "missing"])

    assert _run(run()) == [b"v", None]


class _RecordingFake:
    """替身：把被碰过的多键读取入口记下来。

    **空入参那一支的契约有两半**：返回空列表，以及**不产生任何往返**。
    后半句用 `FakeRedis` 判不出来——实现即便把空键列表照发给 Redis，
    拿回来的也是空列表，判据一样绿。让替身记账，「碰没碰客户端」
    就从要靠抛异常才问得出的事，变成一条可直接读的事实。
    """

    def __init__(self) -> None:
        self.calls: list[str] = []

    async def mget(self, keys):
        self.calls.append("mget")
        return []

    async def mget_nonatomic(self, keys):
        self.calls.append("mget_nonatomic")
        return []


def test_mget_with_no_keys_returns_empty_without_touching_the_client():
    """空入参直接回空列表，且一次往返都不产生。

    调用方拿到的键列表为空是常态（批量读之前先按条件筛过，筛空了就是空），
    这一支若不短路，等于为一次注定读不到东西的调用付一趟网络往返；
    在集群下还会走进按 slot 分组那段，对空输入分出零个组。

    怎样才会失败：删掉 `mget` 开头的空入参守卫，实现转而去问
    `mget_nonatomic`，账本里就会多出那一笔，下面第二条断言当场转红。
    """
    fake = _RecordingFake()
    store = ClusterRuntimeRedisClient(fake)
    assert _run(store.mget([])) == []
    assert fake.calls == []
