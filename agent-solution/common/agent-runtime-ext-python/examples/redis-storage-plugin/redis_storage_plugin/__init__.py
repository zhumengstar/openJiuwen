# coding: utf-8
"""最小企业存储实现示例（FEAT-003-STRUCT 接入指南的配套示例）。

直接实现 `RuntimeRedisClient`（显式继承，拿到默认体的显式失败），经包元数据入口点
`openjiuwen.agent_runtime.redis_client` 声明；装配层发现后直接采用，不裹 runtime 的
韧性层——DFX 由本插件自己负责（这里对瞬断失败显式上抛，不自动重试）。

示例**不提供 `eval`**：无法保证脚本原子语义时须显式声明不提供（端口默认体即此形态），
业务侧改用能由本插件保证的原子命令（如 `hincrby` 的单键脚本）。
"""
from __future__ import annotations

import os
from typing import AsyncIterator, Optional

import redis.asyncio as aioredis

from agent_runtime.ports.cache import RuntimeRedisClient


#: 测试接缝：判据经它换成 fakeredis，不连真存储。
#: 生产形态即这里：构造客户端时把库自带重试清零（本插件不自动重试，
#: 与 runtime 的 CL-d594f9dd3008 同口径——非幂等命令不得被库重发）。
def _build_client(host: str, port: int):
    from redis.asyncio.retry import Retry
    from redis.backoff import NoBackoff

    return aioredis.Redis(host=host, port=port, retry=Retry(NoBackoff(), 0))


# 结构化写命令的单键脚本：值与过期是同一个原子单元（接入指南要求自设过期）。
_HSET_TTL = (
    "local created = redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])\n"
    "redis.call('EXPIRE', KEYS[1], ARGV[3])\n"
    "return created"
)
_SADD_TTL = (
    "local added = 0\n"
    "for i = 1, #ARGV - 1 do added = added + redis.call('SADD', KEYS[1], ARGV[i]) end\n"
    "redis.call('EXPIRE', KEYS[1], ARGV[#ARGV])\n"
    "return added"
)
#: 返回值取 `HGET` 的十进制字符串：脚本里的数是双精度，超过 2**53 会失真。
_HINCRBY_TTL = (
    "redis.call('HINCRBY', KEYS[1], ARGV[1], ARGV[2])\n"
    "redis.call('EXPIRE', KEYS[1], ARGV[3])\n"
    "return redis.call('HGET', KEYS[1], ARGV[1])"
)


#: 过期秒数上限：Redis 按毫秒把过期时刻存进 64 位有符号整数，取 2 的 53 次方秒仍在范围内（同 runtime 默认实现）。
_MAX_TTL_S = 2 ** 53


def _positive_ttl(command: str, ttl_s: int) -> None:
    """过期秒数只收不超过 `_MAX_TTL_S` 的正整数（布尔除外），在发出之前拦下。

    脚本出错不回滚已写入的值，会留下永不过期的键；`set` 系命令收到空值时客户端库省掉过期参数，同样是一条永不过期的写入。
    """
    if isinstance(ttl_s, bool) or not isinstance(ttl_s, int) or ttl_s <= 0:
        raise ValueError(f"{command} 的过期秒数 ttl_s 必须为正整数，实得 {ttl_s!r}")
    if ttl_s > _MAX_TTL_S:
        raise ValueError(f"{command} 的过期秒数 ttl_s 超出 Redis 可表示的范围（上限 {_MAX_TTL_S}），实得 {ttl_s}")


class ExampleRedisStorage(RuntimeRedisClient):
    """最小可用形态：连接参数走环境变量（无参可实例化，供 loader 装配）。"""

    def __init__(
        self,
        *,
        host: Optional[str] = None,
        port: Optional[int] = None,
    ) -> None:
        self._host = host or os.environ.get("EXAMPLE_REDIS_HOST", "localhost")
        self._port = int(port or os.environ.get("EXAMPLE_REDIS_PORT", "6379"))
        self._c = _build_client(self._host, self._port)

    # —— 既有 11 项 ——

    async def get(self, key: str) -> Optional[bytes]:
        return await self._c.get(key)

    async def set(self, key: str, value: bytes, *, ttl_s: int) -> None:
        _positive_ttl("set", ttl_s)
        await self._c.set(key, value, ex=ttl_s)

    async def setex(self, key: str, ttl_s: int, value: bytes) -> None:
        _positive_ttl("setex", ttl_s)
        await self._c.setex(key, ttl_s, value)

    async def setnx(self, key: str, value: bytes, *, ttl_s: int) -> bool:
        _positive_ttl("setnx", ttl_s)
        return bool(await self._c.set(key, value, ex=ttl_s, nx=True))

    async def delete(self, key: str) -> None:
        await self._c.delete(key)

    async def delete_if_equals(self, key: str, expected: bytes) -> bool:
        script = (
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
            "return redis.call('del', KEYS[1]) else return 0 end"
        )
        return int(await self._c.eval(script, 1, key, expected)) == 1

    async def exists(self, key: str) -> bool:
        return bool(await self._c.exists(key))

    async def write_externally_governed(self, key: str, value: bytes) -> None:
        await self._c.set(key, value)

    async def mget(self, keys: list[str]) -> list[Optional[bytes]]:
        return list(await self._c.mget(keys))

    async def scan(self, match: str, *, count: int = 100) -> AsyncIterator[bytes]:
        async for key in self._c.scan_iter(match=match, count=count):
            yield key

    async def aclose(self) -> None:
        await self._c.aclose()

    # —— 9 项结构化命令 ——

    async def hset(self, key: str, field: str, value: bytes, *, ttl_s: int) -> int:
        _positive_ttl("hset", ttl_s)
        return int(await self._c.eval(_HSET_TTL, 1, key, field, value, str(ttl_s)))

    async def hget(self, key: str, field: str) -> Optional[bytes]:
        return await self._c.hget(key, field)

    async def hdel(self, key: str, *fields: str) -> int:
        if not fields:
            raise ValueError("hdel 的变参不得为空")
        return int(await self._c.hdel(key, *fields))

    async def hgetall(self, key: str) -> dict[str, bytes]:
        pairs = await self._c.hgetall(key)
        return {f.decode("utf-8"): v for f, v in pairs.items()}

    async def sadd(self, key: str, *members: str, ttl_s: int) -> int:
        if not members:
            raise ValueError("sadd 需要至少一个成员")
        _positive_ttl("sadd", ttl_s)
        batch = [m.encode("utf-8") for m in members]
        return int(await self._c.eval(_SADD_TTL, 1, key, *batch, str(ttl_s)))

    async def sismember(self, key: str, member: str) -> bool:
        return bool(await self._c.sismember(key, member))

    async def srem(self, key: str, *members: str) -> int:
        if not members:
            raise ValueError("srem 的变参不得为空")
        return int(await self._c.srem(key, *[m.encode("utf-8") for m in members]))

    async def hincrby(self, key: str, field: str, delta: int, *, ttl_s: int) -> int:
        _positive_ttl("hincrby", ttl_s)
        return int(await self._c.eval(_HINCRBY_TTL, 1, key, field, str(delta), str(ttl_s)))

    async def eval(self, script: str, keys: list[str], *args: object) -> object:
        """本示例**显式不提供** `eval`：接入无法保证脚本原子语义的组件时，
        照此显式声明——端口默认体的 `NotImplementedError` 就是这条路的形态。
        """
        raise NotImplementedError(
            "eval not supported by this RuntimeRedisClient implementation"
            "（本插件无法保证脚本原子语义，显式声明不提供；接入指南示例）"
        )
