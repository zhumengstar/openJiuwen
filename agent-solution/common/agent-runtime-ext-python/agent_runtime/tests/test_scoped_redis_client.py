# coding: utf-8

"""Feat-Func-037b 作用域 Redis 客户端：键面隔离与生命周期（§12 用例 T11–T22）。

期望值取自详设 §2.3/§4.3 的字面契约：命名空间形态（手工算例 T11）、构造校验
文案（T12、T13）、加前缀委托（T14、T15、T20、T21）、剥前缀产出与越界失败
（T16、T17）、aclose 不关底层（T18）、11 方法面与端口同形（T19）。
"""
from __future__ import annotations

import inspect
from typing import AsyncIterator

import pytest

from agent_runtime.adapters.outbound.cache_redis.scoped import (
    ScopedRuntimeRedisClient,
    hosted_namespace,
)
from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.tests.doubles import ConformingCache


def _scope_a() -> tuple[ConformingCache, ScopedRuntimeRedisClient, str]:
    """应用 `应用:1`、实例 a 的作用域（T11 手工算例的前缀）。"""
    delegate = ConformingCache()
    prefix = hosted_namespace("应用:1", "a")
    return delegate, ScopedRuntimeRedisClient(delegate, prefix), prefix


def test_t11_namespace_matches_hand_calculated_values() -> None:
    """T11：`runtime:hosted:v1:` + URL 安全 Base64（无填充）+ 注册 ID 段。

    期望值取自详设 T11 的手工算例，不由实现推出。
    """
    ns = hosted_namespace("应用:1", "a")
    assert ns.startswith("runtime:hosted:v1:5bqU55SoOjE:")
    assert ns.endswith(":YQ:")
    assert hosted_namespace("multi-agent-example", "code-assistant") == (
        "runtime:hosted:v1:bXVsdGktYWdlbnQtZXhhbXBsZQ:Y29kZS1hc3Npc3RhbnQ:"
    )


def test_t12_namespace_input_validation() -> None:
    """T12：应用名空白 → 应用名错误；注册 ID 非法 → ID 错误。"""
    with pytest.raises(ValueError, match="Hosted runtime application name is required"):
        hosted_namespace("  ", "a")
    with pytest.raises(ValueError, match="Invalid hosted agent ID"):
        hosted_namespace("app", "bad/id")


@pytest.mark.parametrize(
    "bad_prefix",
    ["", "   ", "p*q", "p?x", "p[x", "p]x", "p\\x"],
    ids=["empty", "blank", "star", "question", "open-bracket", "close-bracket", "backslash"],
)
def test_t13_prefix_must_be_nonempty_literal(bad_prefix: str) -> None:
    """T13：空、空白、含 glob 元字符或反斜杠的前缀 → 前缀错误。"""
    with pytest.raises(ValueError, match="Redis scope requires a nonempty literal prefix"):
        ScopedRuntimeRedisClient(ConformingCache(), bad_prefix)


def test_t13_nested_scope_rejected() -> None:
    """T13：委托对象已是作用域客户端 → 嵌套错误。"""
    _, scope, _ = _scope_a()
    with pytest.raises(ValueError, match="Nested hosted Redis scopes are not supported"):
        ScopedRuntimeRedisClient(scope, "other:")


async def test_t14_single_key_ops_prefix_the_key() -> None:
    """T14：get/set/setex/setnx/delete/exists 作用于「前缀+逻辑键」。"""
    delegate, scope, prefix = _scope_a()
    await scope.set("k", b"v", ttl_s=60)
    assert delegate.data == {prefix + "k": b"v"}
    assert await scope.get("k") == b"v"
    assert await scope.exists("k") is True

    await scope.setex("k", 30, b"v2")
    assert delegate.data[prefix + "k"] == b"v2"
    assert delegate.ttls[prefix + "k"] == 30

    assert await scope.setnx("k", b"x", ttl_s=10) is False
    assert await scope.setnx("k2", b"x", ttl_s=10) is True
    assert delegate.data[prefix + "k2"] == b"x"

    await scope.delete("k")
    assert prefix + "k" not in delegate.data
    assert await scope.exists("k") is False


async def test_t15_mget_preserves_positions_and_empty_values() -> None:
    """T15：mget 逐键加前缀、位置保持、不存在为 None。"""
    delegate, scope, prefix = _scope_a()
    delegate.data[prefix + "a"] = b"1"
    results = await scope.mget(["a", "missing", "b"])
    assert results == [b"1", None, None]
    assert delegate.ops[-1] == f"mget:{prefix}a,{prefix}missing,{prefix}b"


async def test_t16_scan_strips_prefix_and_rejects_out_of_scope() -> None:
    """T16：scan 只产出本作用域且已剥前缀的键，可直接再 get；越界键 → RuntimeError。"""
    delegate, scope, prefix = _scope_a()
    delegate.data[prefix + "task/1"] = b"x"
    delegate.data[prefix + "task/2"] = b"y"
    delegate.data["other:scope:task/1"] = b"z"

    keys = [key async for key in scope.scan("*")]
    assert keys == [b"task/1", b"task/2"]
    # 剥前缀后直接再 get，不会二次加前缀
    assert await scope.get(keys[0].decode()) == b"x"

    class _Leaky(ConformingCache):
        """底层误产出越界键（部署错误的模拟）：不管传什么模式，都产出不带前缀的键。"""

        def scan(self, match: str, *, count: int = 100) -> AsyncIterator[bytes]:  # type: ignore[override]
            async def _leak() -> AsyncIterator[bytes]:
                yield b"completely:other:scope:key"

            return _leak()

    leak = ScopedRuntimeRedisClient(_Leaky(), "p:")
    with pytest.raises(RuntimeError, match="Redis scan returned a key outside its hosted scope"):
        _ = [key async for key in leak.scan("*")]


async def test_t17_scan_output_is_bytes_and_excludes_foreign_scope() -> None:
    """T17：产出类型 bytes、已剥前缀；别的作用域的键不产出。"""
    delegate, scope, prefix = _scope_a()
    other_prefix = hosted_namespace("应用:1", "b")
    delegate.data[prefix + "sess/1"] = b"1"
    delegate.data[other_prefix + "sess/1"] = b"2"

    keys = [key async for key in scope.scan("*")]
    assert all(isinstance(key, bytes) for key in keys)
    assert keys == [b"sess/1"]


async def test_t18_aclose_does_not_close_delegate() -> None:
    """T18：作用域客户端不拥有连接——aclose 后底层客户端照常可用。"""
    delegate, scope, _ = _scope_a()
    await scope.aclose()
    await delegate.set("still-open", b"1", ttl_s=10)
    assert await delegate.get("still-open") == b"1"
    assert "aclose" not in delegate.ops, "作用域视图不得转交关闭动作给底层"


def test_t19_port_surface_fully_implemented() -> None:
    """T19：端口的全部方法（含 Feat-Func-003b 新增的 9 个结构化命令）都实现、签名一致、isinstance 通过。"""
    scope = ScopedRuntimeRedisClient(ConformingCache(), "p:")
    assert isinstance(scope, RuntimeRedisClient)
    for name in (
        "get", "set", "setex", "setnx", "delete", "delete_if_equals",
        "exists", "write_externally_governed", "mget", "scan", "aclose",
    ):
        port_method = getattr(RuntimeRedisClient, name)
        impl_method = getattr(ScopedRuntimeRedisClient, name)
        assert inspect.iscoroutinefunction(impl_method) or inspect.isasyncgenfunction(impl_method), name
        assert inspect.signature(port_method).parameters == inspect.signature(
            impl_method
        ).parameters, name


async def test_t20_delete_if_equals_and_externally_governed_use_prefixed_key() -> None:
    """T20：delete_if_equals 的比较与 write_externally_governed 的写入都在前缀键上。"""
    delegate, scope, prefix = _scope_a()
    await scope.set("k", b"mine", ttl_s=60)
    assert await scope.delete_if_equals("k", b"someone-else") is False
    assert delegate.data.get(prefix + "k") == b"mine"
    assert await scope.delete_if_equals("k", b"mine") is True
    assert prefix + "k" not in delegate.data

    await scope.write_externally_governed("todolist/1", b"x")
    assert delegate.data[prefix + "todolist/1"] == b"x"
    assert delegate.ttls[prefix + "todolist/1"] is None


async def test_t21_two_scopes_same_delegate_isolated() -> None:
    """T21：两作用域共用一个底层，同名逻辑键互不可见、各自 TTL、setnx 各自独立。"""
    delegate = ConformingCache()
    scope_a = ScopedRuntimeRedisClient(delegate, hosted_namespace("应用:1", "a"))
    scope_b = ScopedRuntimeRedisClient(delegate, hosted_namespace("应用:1", "b"))

    await scope_a.set("k", b"from-a", ttl_s=10)
    await scope_b.setex("k", 20, b"from-b")
    assert await scope_a.get("k") == b"from-a"
    assert await scope_b.get("k") == b"from-b"
    assert await scope_a.exists("k") is True
    assert await scope_b.exists("k") is True
    prefix_a = hosted_namespace("应用:1", "a")
    prefix_b = hosted_namespace("应用:1", "b")
    assert delegate.ttls[prefix_a + "k"] == 10
    assert delegate.ttls[prefix_b + "k"] == 20
    assert await scope_a.setnx("n", b"1", ttl_s=5) is True
    assert await scope_b.setnx("n", b"2", ttl_s=5) is True
    assert delegate.data[prefix_a + "n"] == b"1"
    assert delegate.data[prefix_b + "n"] == b"2"


async def test_t22_restart_readback_same_prefix() -> None:
    """T22：客户端对象销毁后用同前缀重建 → 回读 → 读回先前的值。

    作用域客户端是无状态的（前缀 + 委托），销毁后重建等于「重启」：
    键面不变，值仍在底层委托里。
    """
    delegate, client, prefix = _scope_a()
    await client.set("k1", b"v1", ttl_s=60)
    # 销毁客户端（模拟进程重启）
    del client
    # 用同前缀重建
    client2 = ScopedRuntimeRedisClient(delegate, prefix)
    value = await client2.get("k1")
    assert value == b"v1"


class _StructuredRecorder:
    """只记调用的底层替身：结构化命令（Feat-Func-003b）每个记下（方法名, 参数, 关键字参数）并回给定值。"""

    def __init__(self) -> None:
        self.calls: list[tuple[str, tuple, dict]] = []

    def __getattr__(self, name: str):
        async def _record(*args, **kwargs):
            self.calls.append((name, args, kwargs))
            return f"{name}-result"

        return _record


async def test_t14b_structured_commands_prefix_the_key_and_pass_the_rest_unchanged() -> None:
    """T14 延伸（Feat-Func-003b 新增的 9 个命令）：每个命令作用于「前缀+逻辑键」，字段、成员、增量、
    过期与脚本参数原样传，返回值原样回；脚本的键逐个加前缀（脚本只经 `KEYS` 取键才在作用域内）。

    期望值按端口签名手写，不由实现推出：漏了前缀的那个命令，实例私有数据就落到作用域外。
    """
    delegate = _StructuredRecorder()
    prefix = hosted_namespace("应用:1", "a")
    scope = ScopedRuntimeRedisClient(delegate, prefix)  # type: ignore[arg-type]

    results = [
        await scope.hset("h", "f", b"v", ttl_s=60),
        await scope.hget("h", "f"),
        await scope.hdel("h", "f1", "f2"),
        await scope.hgetall("h"),
        await scope.sadd("s", "m1", "m2", ttl_s=30),
        await scope.sismember("s", "m1"),
        await scope.srem("s", "m1"),
        await scope.hincrby("h", "n", 5, ttl_s=90),
        await scope.eval("return 1", ["lock"], "arg-1", 2),
    ]

    assert delegate.calls == [
        ("hset", (prefix + "h", "f", b"v"), {"ttl_s": 60}),
        ("hget", (prefix + "h", "f"), {}),
        ("hdel", (prefix + "h", "f1", "f2"), {}),
        ("hgetall", (prefix + "h",), {}),
        ("sadd", (prefix + "s", "m1", "m2"), {"ttl_s": 30}),
        ("sismember", (prefix + "s", "m1"), {}),
        ("srem", (prefix + "s", "m1"), {}),
        ("hincrby", (prefix + "h", "n", 5), {"ttl_s": 90}),
        ("eval", ("return 1", [prefix + "lock"], "arg-1", 2), {}),
    ]
    assert results == [f"{name}-result" for name, _a, _k in delegate.calls]
