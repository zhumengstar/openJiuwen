# coding: utf-8

"""原生单机 Redis RuntimeRedisClient（redis.asyncio，bytes 面，FEAT-003）。

对标 Java `JedisPooledRuntimeRedisClient`。redis client 注入（factory 构造真实客户端，
测试注入 fakeredis）。**无 cas**（总体设计 §8.2「不做 CAS」）——并发正确性由 a2a-sdk 单写者 per Task + 部署
实例亲和保证，不做乐观锁（overview §9.2）。

**`delete_if_equals` 与上面这条"无 CAS"的边界**：
§8.2 说的不做 CAS，指的是**不对共享任务状态做"读-改-写 + 版本冲突重试"的乐观锁**——
那条结论依赖"单写者 per Task + 实例亲和"，至今成立，本文件也没有引入那类循环。
`delete_if_equals` 不是乐观锁，是**释放时确认"这一次占用还是不是我的"**：
它服务的槽位池场景里键名是**确定性且被反复复用**的（`slot:0`…`slot:N-1`），
单写者假设在那里不成立——同一个键会被不同请求先后占用。不带比对地按键删除，
会删掉别人的占用。这是正确性缺口，不是乐观锁偏好，故只补这一个原语，
不放开 §8.2 的通用结论。沿革见台账 NAR-0275。
"""
from __future__ import annotations

import logging
from typing import Any, AsyncIterator, Optional

from agent_runtime.ports.cache import RuntimeRedisClient

_logger = logging.getLogger(__name__)

#: 变参命令的分批大小（每批一个单键脚本，键级过期随批重设）。
#: 不依赖 Lua `unpack` 的数量上限（约 8000）：大批量调用分批后不触及上限。
#: **每批原子、整个调用不原子**：中途失败留下部分写入，过期仍在，重试后收敛到同一状态。
#: 沿革见台账 NAR-0276。
_STRUCTURED_CMD_BATCH = 500

#: 「当前值等于期望值才删除」的服务端脚本。**整段单次求值，中途不会插入别的命令**——
#: 这正是原子性的来源；拆成 `get` + `delete` 两条命令就没有这个保证了。
#: 返回删除条数（1 = 删掉了，0 = 值已不同或键已不存在）。
_DELETE_IF_EQUALS_LUA = (
    "if redis.call('get', KEYS[1]) == ARGV[1] then "
    "return redis.call('del', KEYS[1]) else return 0 end"
)

#: 结构化写命令的服务端脚本：值与过期是**同一个原子单元**（单键脚本，Feat-Func-003b §2.3.1）。
#: `EXPIRE` 是键级的，每次写入重设整个键。**Redis 脚本出错不回滚已执行的写入**：不留无过期的键，
#: 靠的是过期秒数在发出前就校验成 Redis 能表示的正整数（`_require_positive_ttl`），脚本里的 `EXPIRE` 不会因参数非法而失败。
_HSET_WITH_TTL_LUA = (
    "local created = redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])\n"
    "redis.call('EXPIRE', KEYS[1], ARGV[3])\n"
    "return created"
)
#: 返回加完后的值取 `HGET` 的十进制字符串，不取 `HINCRBY` 的数值返回：脚本里的数是双精度，
#: 超过 2**53 就失真（独立检视 2026-10-26 实测 2**53 加 1 读回不变）；同一脚本里执行，原子性不变。
_HINCRBY_WITH_TTL_LUA = (
    "redis.call('HINCRBY', KEYS[1], ARGV[1], ARGV[2])\n"
    "redis.call('EXPIRE', KEYS[1], ARGV[3])\n"
    "return redis.call('HGET', KEYS[1], ARGV[1])"
)


def _set_batch_script(operation: str, *, with_ttl: bool) -> str:
    """Set 变参命令的分批脚本：`operation` 为 `SADD` 或 `SREM`。

    `with_ttl` 为真时（`sadd`）：`ARGV[1..n-1]` 是成员、`ARGV[n]` 是过期秒数，键级过期随批重设；
    为假时（`srem`）：全部参数是成员，不设过期——删成员不改键的生存期。
    """
    member_last = "#ARGV - 1" if with_ttl else "#ARGV"
    expire = "redis.call('EXPIRE', KEYS[1], ARGV[#ARGV])\n" if with_ttl else ""
    return (
        f"local changed = 0\n"
        f"for i = 1, {member_last} do changed = changed + redis.call('{operation}', KEYS[1], ARGV[i]) end\n"
        f"{expire}return changed"
    )


#: 过期秒数上限：Redis 把过期时刻按毫秒存进 64 位有符号整数，秒数乘 1000 再加当前毫秒时刻溢出即报错。
#: 取 2 的 53 次方秒（约 2.85 亿年）：乘 1000 约为 9.007×10^18，加上当前毫秒时刻（约 1.8×10^12）仍小于上限 9.223×10^18。
_MAX_TTL_S = 2 ** 53


def _require_positive_ttl(command: str, ttl_s: int) -> None:
    """`ttl_s` 必须为不超过 `_MAX_TTL_S` 的正整数，否则抛 `ValueError` 且不发往 Redis。

    脚本里 `EXPIRE` 收到零或负数会把刚写的键删掉并仍返回成功——那是静默丢数据；
    收到小数、布尔或超出可表示范围的整数则报错，而此时值已经写进去、过期没设上，留下永不过期的键。
    布尔在 Python 里是整数的子类，单独排除。`set`、`setex`、`setnx` 同一道校验：客户端库对空值的过期秒数
    是省掉过期参数，那是一条永不过期的写入。
    """
    if isinstance(ttl_s, bool) or not isinstance(ttl_s, int) or ttl_s <= 0:
        raise ValueError(f"{command} 的过期秒数 ttl_s 必须为正整数，实得 {ttl_s!r}")
    if ttl_s > _MAX_TTL_S:
        raise ValueError(f"{command} 的过期秒数 ttl_s 超出 Redis 可表示的范围（上限 {_MAX_TTL_S}），实得 {ttl_s}")


def _require_nonempty_varargs(command: str, count: int) -> None:
    """变参命令的变参不得为空（空变参在 Redis 侧是用法错误，在发出之前拦下）。"""
    if count == 0:
        raise ValueError(f"{command} 的变参不得为空")


class StandaloneRuntimeRedisClient(RuntimeRedisClient):
    """RuntimeRedisClient 的原生单机实现（显式继承 Protocol → mypy 编译期校验符合性）。"""

    def __init__(self, client: Any) -> None:
        self._client = client  # redis.asyncio.Redis（decode_responses=False，返回 bytes）

    async def aclose(self) -> None:
        """释放底层连接（Feat-Func-003b §13 的显式释放）。

        **不释放的后果不是泄漏而是不优雅**：进程退出时连接由操作系统回收，
        但服务端会看到一批未走关闭握手的连接——在连接数受限或有连接审计的部署里，
        那既占用配额也污染监控。

        **不抛出**：关停路径上的异常会掩盖真正的关停原因。
        底层客户端不提供关闭方法时静默跳过——那是它的生命周期由别处管。
        """
        closer = getattr(self._client, "aclose", None) or getattr(self._client, "close", None)
        if closer is None:
            return
        try:
            result = closer()
            if hasattr(result, "__await__"):
                await result
        except Exception:  # noqa: BLE001  见方法文档：关停路径不抛出
            _logger.warning("释放 Redis 连接失败，连接将由进程退出回收", exc_info=True)

    async def get(self, key: str) -> Optional[bytes]:
        return await self._client.get(key)

    async def set(self, key: str, value: bytes, *, ttl_s: int) -> None:
        _require_positive_ttl("set", ttl_s)
        await self._client.set(key, value, ex=ttl_s)

    async def delete(self, key: str) -> None:
        await self._client.delete(key)

    async def delete_if_equals(self, key: str, expected: bytes) -> bool:
        """当前值等于 `expected` 才删（**服务端脚本单次求值，原子**）。

        原子性是必需的，不是优化：`get` 再 `delete` 两步之间键可能到期并被
        别人重新占用，那一删删掉的是别人的占用——槽位池场景下直接表现为
        并发上限被凭空放大。
        """
        deleted = await self._client.eval(_DELETE_IF_EQUALS_LUA, 1, key, expected)
        return bool(deleted)

    async def exists(self, key: str) -> bool:
        return bool(await self._client.exists(key))

    async def mget(self, keys: list[str]) -> list[Optional[bytes]]:
        if not keys:
            return []
        return list(await self._client.mget(keys))

    async def scan(self, match: str, *, count: int = 100) -> AsyncIterator[bytes]:
        async for key in self._client.scan_iter(match=match, count=count):
            yield key

    async def setex(self, key: str, ttl_s: int, value: bytes) -> None:
        _require_positive_ttl("setex", ttl_s)
        await self._client.set(key, value, ex=ttl_s)

    async def setnx(self, key: str, value: bytes, *, ttl_s: int) -> bool:
        """键不存在才写（`SET NX EX` **单命令原子**）。

        原子性是必需的，不是优化：`setnx` + `expire` 两步之间崩溃会留下永不过期的领取键，
        使该资源永久无法再被领取。沿革见台账 NAR-0277。
        """
        _require_positive_ttl("setnx", ttl_s)
        return bool(await self._client.set(key, value, nx=True, ex=ttl_s))

    async def write_externally_governed(self, key: str, value: bytes) -> None:
        """不带过期写入。仅供注入给 agent-core 的存储对象使用——见端口该方法的说明。"""
        await self._client.set(key, value)

    # —— 结构化命令与脚本执行（Feat-Func-003b §2.3.1；集群实现全部继承，不重写）——

    async def hset(self, key: str, field: str, value: bytes, *, ttl_s: int) -> int:
        """写 Hash 字段与键级过期，**单键脚本一次完成**（原子单元）。"""
        _require_positive_ttl("hset", ttl_s)
        created = await self._client.eval(_HSET_WITH_TTL_LUA, 1, key, field, value, str(ttl_s))
        return int(created)

    async def hget(self, key: str, field: str) -> Optional[bytes]:
        return await self._client.hget(key, field)

    async def hdel(self, key: str, *fields: str) -> int:
        _require_nonempty_varargs("hdel", len(fields))
        return int(await self._client.hdel(key, *fields))

    async def hgetall(self, key: str) -> dict[str, bytes]:
        """读 Hash 全部字段：字段名严格 UTF-8 解码，值保持字节。

        字段名不是合法 UTF-8 时抛 `ValueError`、不返回部分结果——不用替换字符：不同字段名
        替换后会撞成同一个键。
        """
        pairs = await self._client.hgetall(key)
        decoded: dict[str, bytes] = {}
        for raw_field, value in pairs.items():
            try:
                decoded[raw_field.decode("utf-8")] = value
            except UnicodeDecodeError as exc:
                raise ValueError(
                    f"Hash 字段名不是合法 UTF-8（{exc}）；本实现不用替换字符，不返回部分结果"
                ) from exc
        return decoded

    async def sadd(self, key: str, *members: str, ttl_s: int) -> int:
        """向 Set 加成员，每批 `_STRUCTURED_CMD_BATCH` 个、单键脚本（每批原子、整个调用不原子）。"""
        _require_nonempty_varargs("sadd", len(members))
        _require_positive_ttl("sadd", ttl_s)
        script = _set_batch_script("SADD", with_ttl=True)
        added = 0
        for start in range(0, len(members), _STRUCTURED_CMD_BATCH):
            batch = [m.encode("utf-8") for m in members[start:start + _STRUCTURED_CMD_BATCH]]
            added += int(await self._client.eval(script, 1, key, *batch, str(ttl_s)))
        return added

    async def sismember(self, key: str, member: str) -> bool:
        return bool(await self._client.sismember(key, member))

    async def srem(self, key: str, *members: str) -> int:
        """从 Set 删成员，分批与 `sadd` 同形。"""
        _require_nonempty_varargs("srem", len(members))
        script = _set_batch_script("SREM", with_ttl=False)
        removed = 0
        for start in range(0, len(members), _STRUCTURED_CMD_BATCH):
            batch = [m.encode("utf-8") for m in members[start:start + _STRUCTURED_CMD_BATCH]]
            removed += int(await self._client.eval(script, 1, key, *batch))
        return removed

    async def hincrby(self, key: str, field: str, delta: int, *, ttl_s: int) -> int:
        """原子增量加键级过期，单键脚本一次完成。**非幂等**：韧性层与客户端库都不重试它。"""
        _require_positive_ttl("hincrby", ttl_s)
        return int(await self._client.eval(_HINCRBY_WITH_TTL_LUA, 1, key, field, str(delta), str(ttl_s)))

    async def eval(self, script: str, keys: list[str], *args: object) -> object:
        """单键脚本执行：`keys` 恰好一个（集群按槽路由，跨槽脚本不成立），在发出之前拦下。

        **非幂等**：任何配置下都不重试（韧性层与客户端库自带重试都关，见 §4.2.1）。
        """
        if len(keys) != 1:
            raise ValueError(f"eval 只支持单键（集群按槽路由）：keys 长度须为 1，实得 {len(keys)}")
        return await self._client.eval(script, len(keys), keys[0], *args)
