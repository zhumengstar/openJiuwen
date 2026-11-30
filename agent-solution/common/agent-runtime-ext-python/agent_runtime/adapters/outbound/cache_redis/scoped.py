# coding: utf-8

"""作用域 Redis 客户端（Feat-Func-037b §2.3、§4.3，出站适配层）。

把一个共享的 `RuntimeRedisClient` 变成**固定前缀的只读视图**：托管模式下每个
实例的私有存储（Task 快照、会话快照、推送配置、活跃任务槽位、轨迹审计键）都
挂在 `runtime:hosted:v1:<E(应用名)>:<E(注册 ID)>:` 之下，两个实例的同名逻辑键
互为不可见（T21、T63）。对照上游 `spec.hosting.ScopedRuntimeRedisClient`。

**与 `ResilientRuntimeRedisClient` 同形的装饰器**：不拥有连接，`aclose` 是空
操作——底层客户端归进程外壳所有，实例关停不关借来的连接（T18）。

**键操作逐字委托**：`get`/`set`/`setex`/`setnx`/`delete`/`delete_if_equals`/
`exists`/`write_externally_governed` 对键加前缀后原样委托；`mget` 逐键加前缀、
保位置保空值。端口的键类型是文本，没有字节键。

**`scan` 是唯一需要自己判的入口**：模式与键都在存储里，前缀必须拼进模式
（`前缀 + 模式`），产出在返回前**剥掉前缀**——调用方拿到的键可以直接再
`get`/`delete`，不会二次加前缀。底层产出的键若不以前缀的字节形态开头，说明
这个 Redis 里混入了不属于本作用域的数据（部署错误），此时**抛
`RuntimeError`** 而不是静默跳过——静默跳过等于谎称「本作用域只有所见」。

**前缀是逐字量，不做通配**：构造时拒绝空、空白与前缀含 glob 元字符（`*`、`?`、
`[`、`]`）或反斜杠的情况（`ValueError("Redis scope requires a nonempty literal
prefix")`），也拒绝把已经是作用域客户端的对象再包一层（`ValueError("Nested
hosted Redis scopes are not supported")`）——嵌套会把前缀拼进前缀，剥掉一层后
仍带另一层，隔离键面从此无法与逻辑键面对账。
"""
from __future__ import annotations

import base64
from typing import AsyncIterator, Optional

from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.ports.hosting import is_valid_agent_id

#: 命名空间版本段。键面是对外承诺（跨重启、跨版本共享 Redis 里实例数据要能
#: 找到），改前缀形态必须连版本号一起改。
_NAMESPACE_ROOT = "runtime:hosted:v1:"

#: 前缀里不允许出现的字符：glob 元字符与转义字符。`scan` 把前缀拼进模式串，
#: 这些字符会让「逐字前缀」变成「模式」，隔离键面从此不可精确界定。
_FORBIDDEN_PREFIX_CHARS = frozenset("*?[]\\")


def _encode_segment(value: str) -> str:
    """URL 安全 Base64（无填充）——与上游 `Base64.getUrlEncoder().withoutPadding()` 同值。

    应用名与注册 ID 允许任意非空文本（应用名含非 ASCII 是常态），原样进键面
    会与 Redis 键的其他结构段混淆；编码后只留字母数字与 `-_`，逐字可逆。
    """
    return base64.urlsafe_b64encode(value.encode("utf-8")).rstrip(b"=").decode("ascii")


def hosted_namespace(application_name: str, agent_id: str) -> str:
    """托管实例的 Redis 键前缀（§4.3 数据表）。

    应用名空白 → `ValueError("Hosted runtime application name is required")`；
    注册 ID 非法 → `ValueError("Invalid hosted agent ID")`；
    返回 `runtime:hosted:v1:` + E(应用名) + `:` + E(注册 ID) + `:`。
    """
    if not isinstance(application_name, str) or not application_name.strip():
        raise ValueError("Hosted runtime application name is required")
    if not is_valid_agent_id(agent_id):
        raise ValueError("Invalid hosted agent ID")
    return (
        _NAMESPACE_ROOT
        + _encode_segment(application_name)
        + ":"
        + _encode_segment(agent_id)
        + ":"
    )


class ScopedRuntimeRedisClient:
    """实现 `RuntimeRedisClient` 全部 20 个方法的作用域视图（§2.3 约束表；含 Feat-Func-003b 新增的
    Hash、Set、计数与脚本 9 个命令）。

    显式实现端口全方法面：方法缺一个，实例私有存储就会有一条命令漏到前缀外面
    （静态检查对 `isinstance` 判据兜不住「实现全了」这件事，T19 专测方法面）。
    """

    def __init__(self, delegate: RuntimeRedisClient, prefix: str) -> None:
        if isinstance(delegate, ScopedRuntimeRedisClient):
            raise ValueError("Nested hosted Redis scopes are not supported")
        if not isinstance(prefix, str) or not prefix.strip() or any(
            ch in _FORBIDDEN_PREFIX_CHARS for ch in prefix
        ):
            raise ValueError("Redis scope requires a nonempty literal prefix")
        self._delegate = delegate
        self._prefix = prefix
        self._prefix_bytes = prefix.encode("utf-8")

    # —— 单键命令：加前缀后原样委托 ——

    async def get(self, key: str) -> Optional[bytes]:
        return await self._delegate.get(self._prefix + key)

    async def set(self, key: str, value: bytes, *, ttl_s: int) -> None:
        await self._delegate.set(self._prefix + key, value, ttl_s=ttl_s)

    async def setex(self, key: str, ttl_s: int, value: bytes) -> None:
        await self._delegate.setex(self._prefix + key, ttl_s, value)

    async def setnx(self, key: str, value: bytes, *, ttl_s: int) -> bool:
        return await self._delegate.setnx(self._prefix + key, value, ttl_s=ttl_s)

    async def delete(self, key: str) -> None:
        await self._delegate.delete(self._prefix + key)

    async def delete_if_equals(self, key: str, expected: bytes) -> bool:
        return await self._delegate.delete_if_equals(self._prefix + key, expected)

    async def exists(self, key: str) -> bool:
        return await self._delegate.exists(self._prefix + key)

    async def write_externally_governed(self, key: str, value: bytes) -> None:
        await self._delegate.write_externally_governed(self._prefix + key, value)

    # —— 结构化命令（Feat-Func-003b）：加前缀后原样委托；入参校验、原子性与过期由底层实现负责 ——

    async def hset(self, key: str, field: str, value: bytes, *, ttl_s: int) -> int:
        return await self._delegate.hset(self._prefix + key, field, value, ttl_s=ttl_s)

    async def hget(self, key: str, field: str) -> Optional[bytes]:
        return await self._delegate.hget(self._prefix + key, field)

    async def hdel(self, key: str, *fields: str) -> int:
        return await self._delegate.hdel(self._prefix + key, *fields)

    async def hgetall(self, key: str) -> dict[str, bytes]:
        return await self._delegate.hgetall(self._prefix + key)

    async def sadd(self, key: str, *members: str, ttl_s: int) -> int:
        return await self._delegate.sadd(self._prefix + key, *members, ttl_s=ttl_s)

    async def sismember(self, key: str, member: str) -> bool:
        return await self._delegate.sismember(self._prefix + key, member)

    async def srem(self, key: str, *members: str) -> int:
        return await self._delegate.srem(self._prefix + key, *members)

    async def hincrby(self, key: str, field: str, delta: int, *, ttl_s: int) -> int:
        return await self._delegate.hincrby(self._prefix + key, field, delta, ttl_s=ttl_s)

    async def eval(self, script: str, keys: list[str], *args: object) -> object:
        """脚本的键逐个加前缀后委托；脚本参数原样传。

        脚本只能经 `KEYS` 访问键才在作用域内——脚本若用参数自行拼出键名，那个键不带前缀，
        会落到作用域外。端口要求恰好一个键（`keys` 个数由底层校验），接入指南写明脚本只经 `KEYS` 取键。
        """
        return await self._delegate.eval(script, [self._prefix + key for key in keys], *args)

    # —— 批量与遍历 ——

    async def mget(self, keys: list[str]) -> list[Optional[bytes]]:
        """逐键加前缀、保位置保空值：位置 i 的结果对应入参第 i 个逻辑键。"""
        return await self._delegate.mget([self._prefix + key for key in keys])

    async def scan(self, match: str, *, count: int = 100) -> AsyncIterator[bytes]:
        """对 `前缀 + 模式` 扫描，产出剥掉前缀的键（类型仍为 `bytes`）。

        端口声明 `async def` 且体内带 `yield`，实现照同一形态（工厂函数形态会被
        静态检查判「签名不符」，见端口 `scan` 的注）。底层产出的键不以前缀的字节
        形态开头 → `RuntimeError("Redis scan returned a key outside its hosted scope")`。
        """
        async for raw_key in self._delegate.scan(self._prefix + match, count=count):
            if not raw_key.startswith(self._prefix_bytes):
                raise RuntimeError("Redis scan returned a key outside its hosted scope")
            yield raw_key[len(self._prefix_bytes):]

    # —— 生命周期 ——

    async def aclose(self) -> None:
        """空操作：**不关闭**借用的底层客户端（连接归进程外壳，T18）。"""

    def __repr__(self) -> str:  # noqa: D105 — 日志可读性，非契约
        return f"ScopedRuntimeRedisClient(prefix={self._prefix!r})"


__all__ = ["ScopedRuntimeRedisClient", "hosted_namespace"]
