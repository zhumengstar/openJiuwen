# coding: utf-8

"""集成方封装 Redis 组件适配（FEAT-003 §4.1，SPI Bean 注入点）。

部分集成方已有自封装的 Redis 组件、要求纳入统一治理。本类是**具名注入点/透传适配**：
集成方经 bootstrap 注入一个满足 RuntimeRedisClient bytes 面的组件（对齐 Java：提供自有
`RuntimeRedisClient` @Bean 替换默认实现）——**不新增 endpoint_type**，经 Bean 装配替换。

组件 API 与 RuntimeRedisClient 面一致时直接透传；不一致时集成方继承本类改写映射（业务代码零改动、
只在装配层适配）。runtime 侧命令面共二十项（Func-003b §12.1 判据一）：既有十一项 get / set / setex / setnx / delete /
delete_if_equals / exists / write_externally_governed / mget / scan / aclose，与新增九项结构化命令 hset / hget /
hdel / hgetall / sadd / sismember / srem / hincrby / eval（`RuntimeRedisClient` 端口逐项定义）。
"""
from __future__ import annotations

import logging
from typing import Any, AsyncIterator, Optional

from agent_runtime.adapters.outbound.cache_redis.standalone import (
    _require_nonempty_varargs,
    _require_positive_ttl,
)
from agent_runtime.ports.cache import RuntimeRedisClient

_logger = logging.getLogger(__name__)


class CustomerRuntimeRedisClient(RuntimeRedisClient):
    """集成方封装组件的 RuntimeRedisClient 适配（默认透传；surface 不同则子类改写）。"""

    def __init__(self, component: Any) -> None:
        self._c = component  # 集成方封装 Redis 组件（集成方保证满足或经子类适配 bytes 面）
        # **装配期就把话说在前面**：缺 `delete_if_equals` 只在释放准入槽位时才会抛，
        # 而那一抛发生在收尾路径上——`setnx` 已经成功、任务已经跑完，异常让槽位
        # 永远不被释放。**每来一个请求泄漏一个槽位**，攒满后整实例持续 503 直到
        # 槽位 TTL（默认 3600 秒）到期，且启动阶段一点信号都没有。
        # 这里只记一条 WARNING、不抛：没打算用任务级准入的集成方不该被拦下。
        if not hasattr(component, "delete_if_equals"):
            _logger.warning(
                "集成方 Redis 组件 %s 未提供 delete_if_equals（原子的「值相等才删」）。"
                "不使用任务级准入（runtime.concurrency 配置段）时不受影响；"
                "一旦启用，准入槽位将在释放时抛错并泄漏，实例会逐步退化为持续 503。",
                type(component).__name__,
            )

    async def get(self, key: str) -> Optional[bytes]:
        return await self._c.get(key)

    async def set(self, key: str, value: bytes, *, ttl_s: int) -> None:
        _require_positive_ttl("set", ttl_s)
        await self._c.set(key, value, ttl_s=ttl_s)

    async def delete(self, key: str) -> None:
        await self._c.delete(key)

    async def delete_if_equals(self, key: str, expected: bytes) -> bool:
        """透传给集成方封装组件；组件没有这个能力时**抛出，不降级**。

        **不能用 `get` + `delete` 兜底**——那两步之间键可能到期并被别人重新占用，
        兜底反而制造出「删掉别人的占用」这一缺陷，比直接报错更坏：报错会在装配
        阶段暴露，静默兜底要等到线上并发上限被放大才看得出来。

        集成方组件若要支持任务级准入（`Feat-DFX-002b` 一），必须提供一个
        **原子的**「值相等才删」原语。不打算用准入功能则不受影响——
        本方法只在释放准入槽位时被调用。
        """
        impl = getattr(self._c, "delete_if_equals", None)
        if impl is None:
            raise NotImplementedError(
                "集成方 Redis 组件未提供 delete_if_equals（原子的「值相等才删」）。"
                "任务级准入的槽位释放依赖它，且无法用 get+delete 安全模拟"
                "（两步之间槽位可能已被他人占用，删除会误伤）。"
                "请在该组件上实现 delete_if_equals(key: str, expected: bytes) -> bool，"
                "或不要启用 runtime.concurrency 配置段。"
            )
        return bool(await impl(key, expected))

    async def exists(self, key: str) -> bool:
        return bool(await self._c.exists(key))

    async def mget(self, keys: list[str]) -> list[Optional[bytes]]:
        return list(await self._c.mget(keys))

    async def scan(self, match: str, *, count: int = 100) -> AsyncIterator[bytes]:
        async for key in self._c.scan(match, count=count):
            yield key

    async def setex(self, key: str, ttl_s: int, value: bytes) -> None:
        _require_positive_ttl("setex", ttl_s)
        await self._c.setex(key, ttl_s, value)

    async def setnx(self, key: str, value: bytes, *, ttl_s: int) -> bool:
        # 与端口契约同签名。集成方组件若不支持过期参数，由子类改写本方法自行补
        # `expire`，而不是在此静默丢弃——丢弃会让领取键永不过期。
        _require_positive_ttl("setnx", ttl_s)
        return bool(await self._c.setnx(key, value, ttl_s=ttl_s))

    async def write_externally_governed(self, key: str, value: bytes) -> None:
        """透传给集成方封装组件。过期由外部治理，本方法不施加。"""
        await self._c.write_externally_governed(key, value)

    async def aclose(self) -> None:
        """释放透传给集成方封装组件；组件没有释放方法时什么也不做。

        **本类须自己定义这个方法**：只继承端口时继承到的是省略号方法体——释放调用落进去、返回空、
        不报错，**底层连接一次也不会被关，且零信号**。

        组件的释放方法名不固定（不同封装用 `aclose`/`close`/无），故按存在性透传——
        这不是「探测能力」，是「适配集成方的既有形态」，本类的职责正是这种适配。
        沿革见台账 NAR-0271。
        """
        for name in ("aclose", "close"):
            closer = getattr(self._c, name, None)
            if callable(closer):
                result = closer()
                if hasattr(result, "__await__"):
                    await result
                return

    # —— 结构化命令与脚本执行（本类自己定义全部成员：装配期契约校验只认实现方自己提供的）——

    def _require_component_method(self, name: str) -> Any:
        """组件缺该命令时抛 `NotImplementedError`（与端口默认体同文本形态），不静默替代。"""
        impl = getattr(self._c, name, None)
        if not callable(impl):
            raise NotImplementedError(
                f"{name} not supported by this RuntimeRedisClient implementation"
                f"（集成方 Redis 组件 {type(self._c).__name__} 未提供 {name}；"
                "本实现不用多条命令拼出近似语义）"
            )
        return impl

    async def hset(self, key: str, field: str, value: bytes, *, ttl_s: int) -> int:
        """先校验后转发：`ttl_s` 非正抛 `ValueError`、不转发（不得先转发再让组件抛）。

        返回值**原样透传、不做归一**（详设 §3.3）：类型兜底在韧性层，本层不代组件改写。
        """
        _require_positive_ttl("hset", ttl_s)
        return await self._require_component_method("hset")(key, field, value, ttl_s=ttl_s)

    async def hget(self, key: str, field: str) -> Optional[bytes]:
        return await self._require_component_method("hget")(key, field)

    async def hdel(self, key: str, *fields: str) -> int:
        _require_nonempty_varargs("hdel", len(fields))
        return await self._require_component_method("hdel")(key, *fields)

    async def hgetall(self, key: str) -> dict[str, bytes]:
        # 原样透传（含组件返回的同一字典对象），不重建——详设 §3.3「不做归一」。
        return await self._require_component_method("hgetall")(key)

    async def sadd(self, key: str, *members: str, ttl_s: int) -> int:
        """先校验后转发：空变参、非正过期均抛 `ValueError` 且组件未被调用；返回值原样透传。"""
        _require_nonempty_varargs("sadd", len(members))
        _require_positive_ttl("sadd", ttl_s)
        return await self._require_component_method("sadd")(key, *members, ttl_s=ttl_s)

    async def sismember(self, key: str, member: str) -> bool:
        return await self._require_component_method("sismember")(key, member)

    async def srem(self, key: str, *members: str) -> int:
        _require_nonempty_varargs("srem", len(members))
        return await self._require_component_method("srem")(key, *members)

    async def hincrby(self, key: str, field: str, delta: int, *, ttl_s: int) -> int:
        _require_positive_ttl("hincrby", ttl_s)
        return await self._require_component_method("hincrby")(key, field, delta, ttl_s=ttl_s)

    async def eval(self, script: str, keys: list[str], *args: object) -> object:
        """`keys` 个数校验在本类先做：不为 1 抛 `ValueError`、不转发（不得先转发再让组件抛）。"""
        if len(keys) != 1:
            raise ValueError(f"eval 只支持单键（集群按槽路由）：keys 长度须为 1，实得 {len(keys)}")
        return await self._require_component_method("eval")(script, keys, *args)
