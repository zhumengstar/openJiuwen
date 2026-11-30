# coding: utf-8

"""原生集群 Redis RuntimeRedisClient（redis.asyncio.RedisCluster，FEAT-003）。

对标 Java `JedisClusterRuntimeRedisClient`。bytes 命令面**只有多键读取一处与单机不同**
（其余继承 `StandaloneRuntimeRedisClient`）；client 由 factory 注入
（构造 `RedisCluster`，测试注入 fakeredis）。

**单键操作确实无须补偿**：它们在集群下天然落单 slot，路由由 redis-py 的集群客户端自理。
**多键读取不是单键操作**——见下方 `mget` 的说明：不补偿时**同一段业务代码单机跑通、集群必抛异常**。

本模块不提供 CAS（总体设计 §8.2「不做 CAS，对齐上游 Java」）。沿革见台账 NAR-0270。
"""
from __future__ import annotations

from typing import Optional

from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient


class ClusterRuntimeRedisClient(StandaloneRuntimeRedisClient):
    """原生集群实现：bytes 面同单机（redis-py cluster 客户端自理路由）。

    **无 cas**（总体设计 §8.2「不做 CAS，对齐上游 Java」）——并发正确性靠单写者+亲和；`setnx` 由基类的 SET NX 承担，
    集群下单键操作天然落单 slot、安全。
    """

    async def mget(self, keys: list[str]) -> list[Optional[bytes]]:
        """多键读取：集群下必须按 slot 拆开发。

        **这是集群与单机唯一一处不能共用的命令。** 基类走的是单条 `MGET`，
        而 `MGET` 是多键命令——集群客户端按第一个键的 slot 选节点、把整条发过去，
        键跨 slot 时由服务端回 `CROSSSLOT` 拒绝。本仓的任务快照键不带 hash tag，
        批量读必然跨 slot，于是**同一段业务代码单机跑通、集群必抛异常**，
        与权威 `FEAT-003` 那条 MUST「切换 Redis 接入方式不得要求业务代码变化」
        直接相悖——端口签名一致，运行契约不一致。

        `redis-py` 为此专门提供 `mget_nonatomic`：按 slot 分组、逐组发 `MGET`、
        再**按调用方给的键序重排**结果。它不保证跨 slot 的原子性——
        而本端口从来没承诺过多键读的原子性（读的是各自独立的快照键），
        故语义不受影响，少的只是一个本就没许诺过的保证。

        取不到该方法时回落基类：那说明注入的不是集群客户端（工厂降级，
        或判据注入的单机替身），基类那条路在单机上本来就是对的。
        """
        if not keys:
            return []
        nonatomic = getattr(self._client, "mget_nonatomic", None)
        if nonatomic is None:
            return await super().mget(keys)
        return list(await nonatomic(keys))

