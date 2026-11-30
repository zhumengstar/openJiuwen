# coding: utf-8

"""Feat-Func-003b 第 12 章用例表「待建」行的补写判据（第二批）。

只补既有判据没判到、或只判了一部分的那几项预期；既有判据已判全的行不在这里重写，
对照见交付的用例对照表。期望值一律取自详设字面或手算（不由实现推出）。

判据只打在公开入口上：被测实现由公开构造器接收本文件自己的客户端包装；
入口点经标准库 `importlib.metadata.entry_points` 这一公开接缝提供真实的 `EntryPoint`
（不真装插件包：入口点发现是进程全局的）；文档判据直接读交付的指南文件。
"""
from __future__ import annotations

import ast
import asyncio
import importlib.metadata
import importlib.util
import inspect
import logging
import re
import sys
import types
from pathlib import Path
from typing import Any, Callable

import pytest

pytest.importorskip("redis")
fakeredis = pytest.importorskip("fakeredis")
import fakeredis.aioredis
from redis.exceptions import ConnectionError as RedisConnectionError

from agent_runtime.adapters.outbound.cache_redis.cluster import ClusterRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.customer import CustomerRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.factory import (
    CacheConfig,
    ClusterConfig,
    StandaloneConfig,
    build_cache_store,
)
from agent_runtime.adapters.outbound.cache_redis.resilient import (
    RedisUnavailableError,
    ResilientRuntimeRedisClient,
    RetryPolicy,
)
from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient
from agent_runtime.bootstrap import a2a_app
from agent_runtime.bootstrap.cache_wiring import build_a2a_stores_with_init
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.bootstrap.contract_check import require
from agent_runtime.bootstrap.errors import ExtensionLoadError
from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.tests.doubles import ConformingCache
from agent_runtime.tests.fault_injection import FaultInjectingRedis

#: 子树根：`common/agent-runtime-ext-python/`。
_SUBTREE = Path(__file__).resolve().parents[2]

#: 详设 §2.3.1 新增的九项（判据一的「新增 9 项」）。
_NEW_COMMANDS = ("hset", "hget", "hdel", "hgetall", "sadd", "sismember", "srem", "hincrby", "eval")

#: 详设 §4.2.1 的非幂等命令。
_NON_IDEMPOTENT = ("hincrby", "eval")

#: 端口全部成员，**由端口反射取名**（不写死清单）。
_PORT_MEMBERS = tuple(sorted(
    name for name, _ in inspect.getmembers(RuntimeRedisClient, inspect.isfunction)
    if not name.startswith("_")
))

#: 逐成员调用参数。端口长出新成员而这里没有对应项时，用到它的判据显式失败（不静默跳过）。
_CALL_ARGS: dict[str, tuple[tuple, dict]] = {
    "get": (("t:k",), {}),
    "set": (("t:k", b"v"), {"ttl_s": 60}),
    "setex": (("t:k", 60, b"v"), {}),
    "setnx": (("t:k", b"v"), {"ttl_s": 60}),
    "delete": (("t:k",), {}),
    "delete_if_equals": (("t:k", b"v"), {}),
    "exists": (("t:k",), {}),
    "write_externally_governed": (("t:k", b"v"), {}),
    "mget": ((["t:k"],), {}),
    "scan": (("t:*",), {}),
    "aclose": ((), {}),
    "hset": (("t:h", "f", b"v"), {"ttl_s": 60}),
    "hget": (("t:h", "f"), {}),
    "hdel": (("t:h", "f"), {}),
    "hgetall": (("t:h",), {}),
    "sadd": (("t:s", "m"), {"ttl_s": 60}),
    "sismember": (("t:s", "m"), {}),
    "srem": (("t:s", "m"), {}),
    "hincrby": (("t:c", "n", 1), {"ttl_s": 60}),
    "eval": (("return 1", ["t:e"]), {}),
}

#: 入口点分组全名（详设 §4.1.1 分支条件表）。
_GROUP = "openjiuwen.agent_runtime.redis_client"

_MIDDLEWARE = """
openjiuwen:
  service:
    middleware:
      checkpointer:
        redis-ref: default
      redis:
        default:
          type: standalone
          host: 127.0.0.1
          port: 6379
"""


async def _invoke(client: object, name: str) -> object:
    """按 `_CALL_ARGS` 调一个端口成员；`scan` 迭代到底。"""
    entry = _CALL_ARGS.get(name)
    assert entry is not None, f"端口成员 {name} 没有调用参数——端口长出了新成员，判据须随之补上"
    args, kwargs = entry
    if name == "scan":
        return [key async for key in getattr(client, name)(*args, **kwargs)]
    return await getattr(client, name)(*args, **kwargs)


def _config_sources(tmp_path: Path, text: str) -> tuple:
    path = tmp_path / "runtime.yaml"
    path.write_text(text, encoding="utf-8")
    return (ConfigSource(kind=SourceKind.FILE, location=str(path)),)


def _install_entry_points(monkeypatch: pytest.MonkeyPatch, *pairs: tuple[str, str]) -> list:
    """把 `redis_client` 分组换成给定的真实入口点（名字, "模块:属性"），其余分组照读包元数据。

    返回该分组的读取记录（每读一次记一笔），供「只解析一次」与「未发现」两类断言。
    """
    real = importlib.metadata.entry_points
    entries = [importlib.metadata.EntryPoint(name=name, value=value, group=_GROUP)
               for name, value in pairs]
    reads: list = []

    def _entry_points(**params):
        if params.get("group") == _GROUP:
            reads.append(_GROUP)
            return importlib.metadata.EntryPoints(entries)
        return real(**params)

    monkeypatch.setattr(importlib.metadata, "entry_points", _entry_points)
    return reads


class _NoSleep:
    """退避时延桩：记录每次退避，测试不真等。"""

    def __init__(self) -> None:
        self.delays: list[float] = []

    async def __call__(self, delay: float) -> None:
        self.delays.append(delay)


class _CallRecorder:
    """包在 fakeredis 之外：记下每次方法调用的名字与位置参数，原样转发（不改同步／异步形态）。"""

    def __init__(self, inner: object) -> None:
        self.inner = inner
        self.calls: list[tuple[str, tuple]] = []

    def __getattr__(self, name: str):
        attr = getattr(self.inner, name)
        if not callable(attr) or inspect.isasyncgenfunction(attr):
            return attr

        def _forward(*args, **kwargs):
            self.calls.append((name, args))
            return attr(*args, **kwargs)

        return _forward


class _YieldEveryCall:
    """让出点包在 redis 客户端之下：每次客户端调用前 `await asyncio.sleep(0)`（判据十一）。"""

    def __init__(self, inner: object) -> None:
        self.inner = inner
        self.yields = 0

    def __getattr__(self, name: str):
        attr = getattr(self.inner, name)
        if not callable(attr) or inspect.isasyncgenfunction(attr):
            return attr

        async def _yield_then_call(*args, **kwargs):
            self.yields += 1
            await asyncio.sleep(0)
            return await attr(*args, **kwargs)

        return _yield_then_call


class _DownAfterFirstCall:
    """第一次客户端调用照常转发，之后每次调用都抛连接错误——在「值写入」与「过期设置」之间注入中断。

    不按命令名挑注入点：实现若把写入与过期拆成两次往返，不论第二次走哪个方法都会落空。
    """

    def __init__(self, inner: object) -> None:
        self.inner = inner
        self.calls = 0

    def __getattr__(self, name: str):
        attr = getattr(self.inner, name)
        if not callable(attr):
            return attr

        def _gate(*args, **kwargs):
            self.calls += 1
            if self.calls > 1:
                raise RedisConnectionError(f"injected: down after first round trip ({name})")
            return attr(*args, **kwargs)

        return _gate


class _ReadThenWriteCounter:
    """读后写的变异版 `hincrby`：先读字段、再写回加和、再设过期，三次独立命令。"""

    def __init__(self, client: Any) -> None:
        self.client = client

    async def hincrby(self, key: str, field: str, delta: int, *, ttl_s: int) -> int:
        raw = await self.client.hget(key, field)
        value = int(raw or 0) + delta
        await self.client.hset(key, field, value)
        await self.client.expire(key, ttl_s)
        return value


class _MixedComponent:
    """集成方组件：有 `hset`、`hget`、`sadd`、`hincrby`、`eval`，缺 `hdel`、`hgetall`、`sismember`、`srem`。

    每个方法记下收到的位置参数与关键字参数，返回一个独有的哨兵对象（验「原样返回」）。
    """

    def __init__(self) -> None:
        self.calls: list[tuple[str, tuple, dict]] = []
        self.returns: dict[str, object] = {}

    def _record(self, name: str, args: tuple, kwargs: dict) -> object:
        self.calls.append((name, args, kwargs))
        sentinel = object()
        self.returns[name] = sentinel
        return sentinel

    async def hset(self, key, field, value, *, ttl_s):
        return self._record("hset", (key, field, value), {"ttl_s": ttl_s})

    async def hget(self, key, field):
        return self._record("hget", (key, field), {})

    async def sadd(self, key, *members, ttl_s):
        return self._record("sadd", (key, *members), {"ttl_s": ttl_s})

    async def hincrby(self, key, field, delta, *, ttl_s):
        return self._record("hincrby", (key, field, delta), {"ttl_s": ttl_s})

    async def eval(self, script, keys, *args):
        return self._record("eval", (script, keys, *args), {})


class _PartialOverride(RuntimeRedisClient):
    """显式继承端口、只覆盖部分新命令（`hset`、`hget`）的实现（判据十七第二类注入物）。"""

    def __init__(self) -> None:
        self.ops: list[str] = []

    async def get(self, key: str):
        self.ops.append("get")
        return None

    async def set(self, key: str, value: bytes, *, ttl_s: int) -> None:
        self.ops.append("set")

    async def setex(self, key: str, ttl_s: int, value: bytes) -> None:
        self.ops.append("setex")

    async def setnx(self, key: str, value: bytes, *, ttl_s: int) -> bool:
        self.ops.append("setnx")
        return True

    async def delete(self, key: str) -> None:
        self.ops.append("delete")

    async def delete_if_equals(self, key: str, expected: bytes) -> bool:
        self.ops.append("delete_if_equals")
        return True

    async def exists(self, key: str) -> bool:
        self.ops.append("exists")
        return False

    async def write_externally_governed(self, key: str, value: bytes) -> None:
        self.ops.append("write_externally_governed")

    async def mget(self, keys: list[str]):
        self.ops.append("mget")
        return [None for _ in keys]

    async def scan(self, match: str, *, count: int = 100):
        self.ops.append("scan")
        keys: tuple[str, ...] = ()
        for key in keys:
            yield key

    async def aclose(self) -> None:
        self.ops.append("aclose")

    async def hset(self, key: str, field: str, value: bytes, *, ttl_s: int) -> int:
        self.ops.append("hset")
        return 1

    async def hget(self, key: str, field: str):
        self.ops.append("hget")
        return None


class _PluginCtorRaises:
    """入口点指向的插件类：构造即抛出（「插件构造抛出」）。"""

    def __init__(self) -> None:
        self.ready = False
        raise RuntimeError("plugin-ctor-boom")


#: 入口点解析到空值（「另一例返回空」）。
_PLUGIN_NONE = None


class _PluginReady:
    """入口点指向的无参插件类：加载器实例化后可用。"""

    def __init__(self) -> None:
        self.ops: list[str] = []

    async def get(self, key: str):
        self.ops.append(f"get:{key}")
        return None


# ---------------------------------------------------------------- `eval` 单键脚本

def test_eval_cas_script_returns_result_and_carries_script_text_every_call() -> None:
    """`eval` 单键脚本：返回脚本结果；每次都携带脚本文本执行，不走脚本缓存（§2.2 排除 `EVALSHA`）。"""
    fake = fakeredis.aioredis.FakeRedis()
    recorder = _CallRecorder(fake)
    client = StandaloneRuntimeRedisClient(recorder)
    script = (
        "if redis.call('GET', KEYS[1]) == ARGV[1] then "
        "redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3]) return 1 else return 0 end"
    )

    async def run() -> dict:
        await fake.set("t:cas", b"a")
        return {
            "swapped": await client.eval(script, ["t:cas"], "a", "b", "60"),
            "refused": await client.eval(script, ["t:cas"], "zz", "c", "60"),
            "value": await fake.get("t:cas"),
        }

    got = asyncio.run(run())
    assert got.get("swapped") == 1 and got.get("refused") == 0, f"CAS 脚本返回值不符：{got}"
    assert got.get("value") == b"b"
    carrying = [name for name, args in recorder.calls if script in args]
    assert len(carrying) == 2, f"两次 eval 须各自携带脚本文本发出，实得 {carrying}（全部调用 {recorder.calls}）"
    sha_path = [name for name, _ in recorder.calls
                if name in ("evalsha", "evalsha_ro", "script_load", "register_script")]
    assert not sha_path, f"不得走脚本缓存执行：{sha_path}"


# ---------------------------------------------------------------- 集成方封装转发与缺方法

def test_customer_mixed_component_forwards_verbatim_fails_missing_rejects_invalid() -> None:
    """集成方封装转发与缺方法：有的以关键字原样转发、原样返回；缺的抛 `NotImplementedError`（含命令名）；
    违规入参抛 `ValueError` 且组件未被调用。
    """
    component = _MixedComponent()
    client = CustomerRuntimeRedisClient(component)

    async def forwarded() -> dict:
        return {
            "hset": await client.hset("k", "f", b"v", ttl_s=60),
            "hget": await client.hget("k", "f"),
            "sadd": await client.sadd("sk", "m1", "m2", ttl_s=60),
            "hincrby": await client.hincrby("k", "n", 2, ttl_s=60),
            "eval": await client.eval("return 1", ["k"], b"a", 1, "s"),
        }

    results = asyncio.run(forwarded())
    assert component.calls == [
        ("hset", ("k", "f", b"v"), {"ttl_s": 60}),
        ("hget", ("k", "f"), {}),
        ("sadd", ("sk", "m1", "m2"), {"ttl_s": 60}),
        ("hincrby", ("k", "n", 2), {"ttl_s": 60}),
        ("eval", ("return 1", ["k"], b"a", 1, "s"), {}),
    ], f"转发参数须原样、`ttl_s` 以关键字传：{component.calls}"
    for name, value in results.items():
        assert value is component.returns.get(name), f"{name} 须原样返回组件的返回值"

    for name in ("hdel", "hgetall", "sismember", "srem"):
        with pytest.raises(NotImplementedError) as exc:
            asyncio.run(_invoke(client, name))
        assert name in str(exc.value), f"{name}：缺方法的显式失败信息须含命令名：{exc.value}"

    before = len(component.calls)
    invalid = (
        lambda: client.hset("k", "f", b"v", ttl_s=0),
        lambda: client.sadd("sk", "m", ttl_s=-5),
        lambda: client.hincrby("k", "n", 1, ttl_s=0),
        lambda: client.sadd("sk", ttl_s=60),
        lambda: client.hdel("k"),
        lambda: client.srem("sk"),
        lambda: client.eval("return 1", []),
        lambda: client.eval("return 1", ["a", "b"]),
    )
    for call in invalid:
        with pytest.raises(ValueError):
            asyncio.run(call())
    assert len(component.calls) == before, f"违规入参不得转发给组件：{component.calls[before:]}"


# ---------------------------------------------------------------- 韧性对非幂等命令不重试

@pytest.mark.parametrize("name", _NON_IDEMPOTENT)
def test_non_idempotent_command_tries_once_under_three_attempts_two_failures(name: str) -> None:
    """韧性对非幂等命令不重试：`max_attempts=3`、注入两次连接失败，`hincrby`／`eval` 只尝试一次，
    抛不可用异常（`retryable` 为假、`outcome_unknown` 为真）。
    """
    injector = FaultInjectingRedis(fakeredis.aioredis.FakeRedis(), fail_times=2)
    client = ResilientRuntimeRedisClient(
        StandaloneRuntimeRedisClient(injector),
        policy=RetryPolicy(max_attempts=3, base_delay_s=0),
        sleep=_NoSleep(),
    )
    with pytest.raises(RedisUnavailableError) as exc:
        asyncio.run(_invoke(client, name))
    assert exc.value.attempts == 1, f"{name} 不得重试，实得 {exc.value.attempts} 次尝试"
    assert exc.value.retryable is False
    assert exc.value.outcome_unknown is True
    assert injector.calls == 1, f"{name}：存储层只应收到一次调用，实得 {injector.calls}"


def test_get_recovers_within_retry_under_three_attempts_two_failures() -> None:
    """同一配置（`max_attempts=3`、两次连接失败）下 `get` 在重试内恢复（第三次成功）。"""
    fake = fakeredis.aioredis.FakeRedis()
    injector = FaultInjectingRedis(fake, fail_times=2)
    client = ResilientRuntimeRedisClient(
        StandaloneRuntimeRedisClient(injector),
        policy=RetryPolicy(max_attempts=3, base_delay_s=0),
        sleep=_NoSleep(),
    )

    async def run() -> object:
        await fake.set("t:g", b"v")
        return await client.get("t:g")

    assert asyncio.run(run()) == b"v"
    assert injector.injected == 2 and injector.calls == 3, (
        f"两次失败后第三次成功：injected={injector.injected} calls={injector.calls}"
    )


# ---------------------------------------------------------------- 默认策略不重试

@pytest.mark.parametrize("name", [n for n in _PORT_MEMBERS if n != "aclose"])
def test_default_policy_fails_on_first_connection_failure_for_every_command(name: str) -> None:
    """默认策略不重试：默认 `RetryPolicy`、注入一次连接失败，任一命令首次失败即抛不可用异常，尝试次数为 1。"""
    injector = FaultInjectingRedis(fakeredis.aioredis.FakeRedis(), fail_times=1)
    client = ResilientRuntimeRedisClient(StandaloneRuntimeRedisClient(injector), sleep=_NoSleep())
    with pytest.raises(RedisUnavailableError) as exc:
        asyncio.run(_invoke(client, name))
    assert exc.value.attempts == 1, f"{name}：默认不重试，实得 {exc.value.attempts} 次尝试"
    assert injector.calls == 1, f"{name}：存储层只应收到一次调用，实得 {injector.calls}"


# ---------------------------------------------------------------- 韧性覆盖端口全部成员

def test_decorator_routes_every_reflected_port_member_to_delegate() -> None:
    """韧性覆盖端口全部成员：反射端口全部成员、逐个经装饰器调用，无一落到端口默认体；
    装饰器自己定义每一个成员。
    """
    assert len(_PORT_MEMBERS) == 20, f"端口成员读数异常（{len(_PORT_MEMBERS)}）：{_PORT_MEMBERS}"
    not_own = [n for n in _PORT_MEMBERS if n not in vars(ResilientRuntimeRedisClient)]
    assert not not_own, f"装饰器未自行定义这些成员（会落到端口默认体）：{not_own}"

    delegate = ConformingCache()
    client = ResilientRuntimeRedisClient(delegate)
    unreached = []
    for name in _PORT_MEMBERS:
        before = len(delegate.ops)
        asyncio.run(_invoke(client, name))
        reached = [op.split(":", 1)[0] for op in delegate.ops[before:]]
        if reached != [name]:
            unreached.append((name, reached))
    assert not unreached, f"这些成员经装饰器调用后没有落到被包装件（落到端口默认体）：{unreached}"


# ---------------------------------------------------------------- 原子计数带让出点

def test_hincrby_with_yield_under_client_is_200_and_read_then_write_mutant_is_not() -> None:
    """原子计数带让出点：让出点包在 redis 客户端之下；正确实现 200 次并发 `+1` 恰为 200，
    同一让出点下读后写的变异版远小于 200（判据十一：没有让出点的判据对读后写不转红）。
    """
    # 连接池须容得下 200 个同时在途的命令：redis-py 默认上限 100，Python 3.11 上 200 并发会先报连接耗尽、判不到原子性
    real_fake = fakeredis.aioredis.FakeRedis(max_connections=256)
    real_wrap = _YieldEveryCall(real_fake)
    real = StandaloneRuntimeRedisClient(real_wrap)
    mutant_fake = fakeredis.aioredis.FakeRedis(max_connections=256)
    mutant = _ReadThenWriteCounter(_YieldEveryCall(mutant_fake))

    async def run() -> dict:
        await asyncio.gather(*(real.hincrby("t:c", "n", 1, ttl_s=120) for _ in range(200)))
        await asyncio.gather(*(mutant.hincrby("t:c", "n", 1, ttl_s=120) for _ in range(200)))
        return {
            "real": int(await real_fake.hget("t:c", "n")),
            "real_ttl": await real_fake.ttl("t:c"),
            "mutant": int(await mutant_fake.hget("t:c", "n")),
        }

    got = asyncio.run(run())
    assert real_wrap.yields >= 200, f"让出点未生效（{real_wrap.yields} 次）"
    assert got.get("real") == 200, f"200 次并发 +1 须恰为 200，实得 {got}"
    real_ttl = got.get("real_ttl")
    mutant_value = got.get("mutant")
    assert real_ttl is not None and 0 < real_ttl <= 120, f"键须带过期：{got}"
    assert mutant_value is not None and mutant_value < 200, f"读后写变异版在让出点下须丢增量（远小于 200），实得 {got}"


# ---------------------------------------------------------------- 写入与过期同一原子单元

@pytest.mark.parametrize("name", ("hset", "sadd", "hincrby"))
def test_interrupt_between_value_and_expiry_leaves_no_key_without_ttl(name: str) -> None:
    """写入与过期同一原子单元：第一次往返之后一律中断，结构化写命令不得留下无过期的键（判据十二）。"""
    fake = fakeredis.aioredis.FakeRedis()
    gate = _DownAfterFirstCall(fake)
    client = StandaloneRuntimeRedisClient(gate)
    calls = {
        "hset": lambda: client.hset("t:atomic", "f", b"v", ttl_s=120),
        "sadd": lambda: client.sadd("t:atomic", "m1", "m2", ttl_s=120),
        "hincrby": lambda: client.hincrby("t:atomic", "n", 1, ttl_s=120),
    }

    async def run() -> dict:
        outcome = "ok"
        call = calls.get(name)
        assert call is not None
        try:
            await call()
        except RedisConnectionError as exc:
            outcome = f"interrupted: {exc}"
        return {"outcome": outcome, "exists": await fake.exists("t:atomic"), "ttl": await fake.ttl("t:atomic")}

    got = asyncio.run(run())
    assert got.get("exists") == 1, f"{name}：第一次往返应已写入值：{got}"
    ttl = got.get("ttl")
    assert ttl is not None and 0 < ttl <= 120, f"{name}：键留下了但没有过期——写入与过期不是同一原子单元：{got}"


# ---------------------------------------------------------------- 入参校验

def test_invalid_input_on_existing_keys_raises_and_leaves_keys_intact() -> None:
    """入参校验：在**已有的同一个键**上，`ttl_s` 取 0、-5，变参为空，均抛 `ValueError`、不发往 Redis、
    原键与原过期不变；另一客户端写入非 UTF-8 字段名后 `hgetall` 抛 `ValueError`，原键仍在。
    """
    fake = fakeredis.aioredis.FakeRedis()
    counter = FaultInjectingRedis(fake)
    client = StandaloneRuntimeRedisClient(counter)

    async def seed() -> None:
        await fake.hset("t:h", "f", b"old")
        await fake.expire("t:h", 600)
        await fake.sadd("t:s", "m")
        await fake.expire("t:s", 600)
        await fake.hset("t:c", "n", 5)
        await fake.expire("t:c", 600)
        await fake.hset("t:bin", mapping={b"good": b"1", b"\xff\xfe": b"2"})

    asyncio.run(seed())

    def _ttl_invalid_calls(ttl: int) -> "list[Callable[[], Any]]":
        return [
            lambda: client.hset("t:h", "f", b"new", ttl_s=ttl),
            lambda: client.sadd("t:s", "m2", ttl_s=ttl),
            lambda: client.hincrby("t:c", "n", 1, ttl_s=ttl),
        ]

    invalid: list[Callable[[], Any]] = []
    for bad in (0, -5):
        invalid.extend(_ttl_invalid_calls(bad))
    invalid.extend([
        lambda: client.sadd("t:s", ttl_s=60),
        lambda: client.hdel("t:h"),
        lambda: client.srem("t:s"),
        lambda: client.hgetall("t:bin"),
    ])
    for call in invalid:
        with pytest.raises(ValueError):
            asyncio.run(call())
    # 前 9 次在发出之前被拦；`hgetall` 是读，发出一次后在解码处拒绝
    assert counter.calls == 1, f"写类违规入参不得发往 Redis：存储层收到 {counter.calls} 次调用"

    async def read_back() -> dict:
        return {
            "hash": await fake.hgetall("t:h"),
            "hash_ttl": await fake.ttl("t:h"),
            "set": await fake.smembers("t:s"),
            "set_ttl": await fake.ttl("t:s"),
            "counter": await fake.hget("t:c", "n"),
            "counter_ttl": await fake.ttl("t:c"),
            "bin_fields": await fake.hlen("t:bin"),
        }

    got = asyncio.run(read_back())
    hash_ttl = got.get("hash_ttl")
    set_ttl = got.get("set_ttl")
    counter_ttl = got.get("counter_ttl")
    assert got.get("hash") == {b"f": b"old"} and hash_ttl is not None and 500 < hash_ttl <= 600, f"原 Hash 键被改动：{got}"
    assert got.get("set") == {b"m"} and set_ttl is not None and 500 < set_ttl <= 600, f"原 Set 键被改动：{got}"
    assert got.get("counter") == b"5" and counter_ttl is not None and 500 < counter_ttl <= 600, f"原计数键被改动：{got}"
    assert got.get("bin_fields") == 2, f"非 UTF-8 字段名的键不得被删改：{got}"


# ---------------------------------------------------------------- 大批量成员

def test_twenty_thousand_members_sadd_and_hdel_succeed_with_exact_counts() -> None:
    """大批量成员：20000 个成员的 `sadd` 与 `hdel` 成功、返回个数正确；`sadd` 按每批 500 个下发
    （20000 / 500 = 40 次脚本调用，手算），不依赖 Lua `unpack` 上限。
    """
    fake = fakeredis.aioredis.FakeRedis()
    recorder = _CallRecorder(fake)
    client = StandaloneRuntimeRedisClient(recorder)
    members = [f"m{i}" for i in range(20000)]

    async def run() -> dict:
        added = await client.sadd("t:big-set", *members, ttl_s=300)
        sadd_calls = len(recorder.calls)
        await fake.hset("t:big-hash", mapping={m: b"1" for m in members})
        removed = await client.hdel("t:big-hash", *members)
        return {
            "added": added,
            "sadd_calls": sadd_calls,
            "card": await fake.scard("t:big-set"),
            "ttl": await fake.ttl("t:big-set"),
            "removed": removed,
            "hash_left": await fake.exists("t:big-hash"),
        }

    got = asyncio.run(run())
    assert got.get("added") == 20000 and got.get("card") == 20000, f"sadd 个数不符：{got}"
    ttl = got.get("ttl")
    assert ttl is not None and 0 < ttl <= 300, f"sadd 后键须带过期：{got}"
    assert got.get("sadd_calls") == 40, f"20000 个成员按每批 500 须恰 40 次下发：{got}"
    assert got.get("removed") == 20000 and got.get("hash_left") == 0, f"hdel 个数不符：{got}"


# ---------------------------------------------------------------- 命令面三形态一致 / `eval` 参数与返回形态

def _three_forms() -> dict:
    """三种接入形态：单机、集群（继承单机）、集成方封装（组件为以 fakeredis 为底的端口实现）。"""
    return {
        "standalone": StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis()),
        "cluster": ClusterRuntimeRedisClient(fakeredis.aioredis.FakeRedis()),
        "customer": CustomerRuntimeRedisClient(
            StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis())
        ),
    }


async def _structured_sequence(client: RuntimeRedisClient) -> dict:
    return {
        "hset_new": await client.hset("t:h", "f", b"v1", ttl_s=60),
        "hset_overwrite": await client.hset("t:h", "f", b"v2", ttl_s=60),
        "hget": await client.hget("t:h", "f"),
        "hget_missing": await client.hget("t:h", "nope"),
        "hgetall": await client.hgetall("t:h"),
        "hgetall_missing": await client.hgetall("t:none"),
        "hincrby": await client.hincrby("t:c", "n", 3, ttl_s=60),
        "sadd": await client.sadd("t:s", "a", "b", "a", ttl_s=60),
        "sismember": await client.sismember("t:s", "a"),
        "sismember_absent": await client.sismember("t:s", "zz"),
        "srem": await client.srem("t:s", "a", "zz"),
        "hdel": await client.hdel("t:h", "f", "nope"),
        "eval": await client.eval("return ARGV[1]", ["t:e"], "x"),
    }


def test_three_access_forms_give_identical_structured_results() -> None:
    """命令面三形态一致：单机、集群、集成方封装对同一组新命令的可观察结果相同；
    集群类继承单机类、不重写新命令。
    """
    expected = {  # 手算：新建 1、覆盖 0、重复成员不计、删不存在的不计
        "hset_new": 1, "hset_overwrite": 0, "hget": b"v2", "hget_missing": None,
        "hgetall": {"f": b"v2"}, "hgetall_missing": {}, "hincrby": 3, "sadd": 2,
        "sismember": True, "sismember_absent": False, "srem": 1, "hdel": 1, "eval": b"x",
    }
    observed = {form: asyncio.run(_structured_sequence(client)) for form, client in _three_forms().items()}
    for form, got in observed.items():
        assert got == expected, f"{form} 的可观察结果与手算不符：{got}"
    assert issubclass(ClusterRuntimeRedisClient, StandaloneRuntimeRedisClient)
    overridden = [n for n in _NEW_COMMANDS if n in vars(ClusterRuntimeRedisClient)]
    assert not overridden, f"集群类不应重写新命令：{overridden}"


_EVAL_SHAPES: "tuple[tuple[str, Any, type], ...]" = (
    ("return ARGV[1]", b"x", bytes),
    ("return tonumber(ARGV[2]) + 1", 8, int),
    ("return {ARGV[1], ARGV[3]}", [b"x", b"s"], list),
    ("return nil", None, type(None)),
    ("return false", None, type(None)),
)


def test_eval_argument_and_return_shapes_are_identical_across_forms() -> None:
    """`eval` 参数与返回形态：参数含 `bytes`、`int`、`str`；脚本返回字符串、数字、表、nil（及假），
    三种接入形态分别得 `bytes`、`int`、`list`、`None`，三形态相同（§2.3.1 `eval` 文档串）。
    """
    async def run(client: RuntimeRedisClient) -> list:
        return [await client.eval(script, ["t:e"], b"x", 7, "s") for script, _, _ in _EVAL_SHAPES]

    for form, client in _three_forms().items():
        got = asyncio.run(run(client))
        for (script, want, want_type), value in zip(_EVAL_SHAPES, got, strict=True):
            assert isinstance(value, want_type) and value == want, (
                f"{form}：脚本 {script!r} 应得 {want!r}（{want_type.__name__}），实得 {value!r}"
            )


# ---------------------------------------------------------------- 重写重设过期

def test_hset_rewrite_resets_key_ttl_from_100_to_about_5000() -> None:
    """重写重设过期：`hset` 先以 100 秒、再以 5000 秒写同一键，过期约 5000、不是 100（判据十二）。"""
    fake = fakeredis.aioredis.FakeRedis()
    client = StandaloneRuntimeRedisClient(fake)

    async def run() -> dict:
        await client.hset("t:rw", "f", b"v", ttl_s=100)
        first = await fake.ttl("t:rw")
        await client.hset("t:rw", "f", b"v", ttl_s=5000)
        return {"first": first, "second": await fake.ttl("t:rw")}

    got = asyncio.run(run())
    first_ttl = got.get("first")
    second_ttl = got.get("second")
    assert first_ttl is not None and 90 < first_ttl <= 100, f"首次写入过期须约 100 秒：{got}"
    assert second_ttl is not None and 4990 < second_ttl <= 5000, f"第二次写入须把过期重设为约 5000 秒：{got}"


# ---------------------------------------------------------------- 客户端库自带重试已关闭（到达次数）

_HANDSHAKE = (b"HELLO", b"CLIENT", b"PING", b"INFO", b"READONLY", b"CLUSTER", b"COMMAND")


async def _read_resp_array(reader: asyncio.StreamReader):
    """读一条 RESP 数组命令；连接关闭或格式不符返回 None。"""
    header = await reader.readline()
    if not header.startswith(b"*"):
        return None
    parts = []
    for _ in range(int(header[1:-2])):
        size_line = await reader.readline()
        if not size_line.startswith(b"$"):
            return None
        payload = await reader.readexactly(int(size_line[1:-2]) + 2)
        parts.append(payload[:-2])
    return parts


class _DropAfterCommandServer:
    """回环 RESP 桩：握手与元数据命令照常应答；数据命令记一笔、随即断开且不应答。

    模拟「命令到了、响应丢了」。客户端库若自带重试，断连后会把同一条命令重发（到达次数大于 1）。
    """

    def __init__(self, *, cluster: bool) -> None:
        self.cluster = cluster
        self.received: list[bytes] = []
        self.writers: list[asyncio.StreamWriter] = []
        self.port = 0
        self.server: asyncio.AbstractServer | None = None

    async def start(self) -> None:
        self.server = await asyncio.start_server(self._serve, "127.0.0.1", 0)
        self.port = self.server.sockets[0].getsockname()[1]

    async def stop(self) -> None:
        for writer in self.writers:
            writer.close()
        assert self.server is not None
        self.server.close()
        await asyncio.sleep(0.1)

    def _reply(self, head: bytes) -> bytes:
        if head == b"COMMAND":
            return b"*0\r\n"
        if self.cluster and head == b"CLUSTER":
            host = b"127.0.0.1"
            return (
                b"*1\r\n*3\r\n:0\r\n:16383\r\n*3\r\n"
                + b"$" + str(len(host)).encode() + b"\r\n" + host + b"\r\n"
                + b":" + str(self.port).encode() + b"\r\n"
                + b"$8\r\n01234567\r\n"
            )
        return b"+OK\r\n"

    async def _serve(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        self.writers.append(writer)
        try:
            await self._dialogue(reader, writer)
        except (asyncio.IncompleteReadError, ConnectionError, TimeoutError):
            writer.close()

    async def _dialogue(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        while True:
            command = await asyncio.wait_for(_read_resp_array(reader), timeout=5)
            if not command:
                writer.close()
                return
            head = command[0].upper()
            if head in _HANDSHAKE:
                writer.write(self._reply(head))
                await writer.drain()
                continue
            self.received.append(head)
            writer.close()
            return


async def _arrivals_per_call(cluster: bool) -> dict:
    stub = _DropAfterCommandServer(cluster=cluster)
    await stub.start()
    if cluster:
        config = CacheConfig(endpoint_type="cluster", cluster=ClusterConfig(nodes=[f"127.0.0.1:{stub.port}"]))
    else:
        config = CacheConfig(standalone=StandaloneConfig(host="127.0.0.1", port=stub.port, timeout_ms=2000))
    store = build_cache_store(config)
    calls = {
        "get": lambda: store.get("t:p"),
        "hincrby": lambda: store.hincrby("t:p", "n", 1, ttl_s=60),
        "eval": lambda: store.eval("return 1", ["t:p"]),
    }
    arrivals: dict = {}
    for name, call in calls.items():
        before = len(stub.received)
        with pytest.raises(RedisUnavailableError):
            await call()
        arrivals[name] = stub.received[before:]
    await store.aclose()
    await stub.stop()
    return arrivals


@pytest.mark.parametrize("cluster", [False, True], ids=["standalone", "cluster"])
def test_self_built_clients_deliver_hincrby_eval_get_exactly_once(cluster: bool) -> None:
    """客户端库自带重试已关闭（到达次数）：runtime 自建的单机与集群客户端各调一次 `hincrby`、`eval`、`get`，
    服务端各收到一次（判据十五（三）：手工计数，一次调用一次到达）。
    """
    arrivals = asyncio.run(asyncio.wait_for(_arrivals_per_call(cluster), timeout=60))
    assert arrivals == {"get": [b"GET"], "hincrby": [b"EVAL"], "eval": [b"EVAL"]}, (
        f"每次调用服务端须恰收到一次：{arrivals}"
    )


# ---------------------------------------------------------------- 端口加宽后装配期校验放行

def test_require_accepts_port_subclass_overriding_only_some_new_commands() -> None:
    """端口加宽后装配期校验放行：显式继承端口、只覆盖部分新命令的实现经 `push_callback_cache` 注入点的
    `require` 放行；未覆盖的新命令调用显式失败（判据十七第二类注入物）。
    """
    impl = _PartialOverride()
    require(impl, RuntimeRedisClient, param="push_callback_cache")
    assert asyncio.run(impl.hset("k", "f", b"v", ttl_s=60)) == 1
    with pytest.raises(NotImplementedError) as exc:
        asyncio.run(impl.sadd("k", "m", ttl_s=60))
    assert "sadd" in str(exc.value)


def test_reference_host_fallback_cache_passes_require_at_push_callback_cache(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """端口加宽后装配期校验放行：参考宿主在未配置缓存时注入的进程内兜底缓存，在真实组合根的
    `push_callback_cache` 注入点经 `require` 放行（判据十七第一类注入物）。
    """
    for name in ("OPENJIUWEN__SERVICE__CONFIG_FILE", "RUNTIME_REDIS_URL", "RUNTIME_REDIS_NODES"):
        monkeypatch.delenv(name, raising=False)
    checked: list[tuple[str, str]] = []
    real_require = a2a_app.require

    def _recording_require(value, protocol, *, param):
        checked.append((param, type(value).__name__))
        return real_require(value, protocol, param=param)

    monkeypatch.setattr(a2a_app, "require", _recording_require)
    spec = importlib.util.spec_from_file_location(
        "f003_reference_host_probe", _SUBTREE / "deploy" / "host_app.py"
    )
    assert spec is not None and spec.loader is not None, "host_app.py 加载不了"
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)  # 模块导入即 `create_app()`，走真实组合根
    pushed = [kind for param, kind in checked if param == "push_callback_cache"]
    assert pushed == ["_InProcessCallbackCache"], (
        f"参考宿主的兜底缓存须经 push_callback_cache 注入点校验并放行，实得 {checked}"
    )
    assert module.app is not None


# ---------------------------------------------------------------- 发现的实现创建失败或返回空

@pytest.mark.parametrize(
    ("entry_name", "target", "reason"),
    [
        #: 构造抛出时原因是异常类型名：插件异常正文不转发（可能含任意写法的口令，详设 §8）。
        ("ctor-raises", "_PluginCtorRaises", "RuntimeError"),
        ("resolves-none", "_PLUGIN_NONE", "空"),
    ],
    ids=["ctor-raises", "resolves-none"],
)
def test_discovered_plugin_ctor_raising_or_none_fails_startup(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, entry_name: str, target: str, reason: str,
) -> None:
    """发现的实现创建失败或返回空：插件构造抛出、入口点解析为空，装配均启动失败，信息带原因与实现标识；
    不回退默认（不返回任何存储对象）。
    """
    _install_entry_points(monkeypatch, (entry_name, f"{__name__}:{target}"))
    with pytest.raises((ExtensionLoadError, ValueError)) as exc:
        build_a2a_stores_with_init(_config_sources(tmp_path, _MIDDLEWARE))
    message = str(exc.value)
    assert entry_name in message, f"启动失败信息须带实现标识：{message}"
    assert reason in message, f"启动失败信息须带原因：{message}"


# ---------------------------------------------------------------- 入口点发现的装配边界

def _dynamic_import_target(node: ast.Call) -> list[str]:
    """`importlib.import_module("…")` 与 `__import__("…")` 的字面量目标；其余调用返回空。"""
    func = node.func
    name = func.attr if isinstance(func, ast.Attribute) else getattr(func, "id", "")
    first = node.args[0] if node.args else None
    if name in ("import_module", "__import__") and isinstance(first, ast.Constant) and isinstance(first.value, str):
        return [first.value]
    return []


def test_adapter_layer_has_zero_import_edges_to_composition_root() -> None:
    """入口点发现的装配边界（一）：适配层不 import 组合根——对整个适配层做导入扫描（绝对导入、
    相对导入、`import_module`／`__import__` 字面量），边数为零，并给出分母。
    """
    root = _SUBTREE / "agent_runtime" / "adapters"
    files = sorted(root.rglob("*.py"))
    edges: list[str] = []
    for path in files:
        package = ".".join(path.relative_to(_SUBTREE).with_suffix("").parts[:-1])
        for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"))):
            targets: list[str] = []
            if isinstance(node, ast.Import):
                targets = [alias.name for alias in node.names]
            elif isinstance(node, ast.ImportFrom):
                base = package.split(".")[: len(package.split(".")) - node.level + 1] if node.level else []
                module = ".".join([*base, node.module or ""]).strip(".")
                # `from agent_runtime import bootstrap` 导入的是子包本身：导入名拼回限定名一并判
                targets = [module, *(f"{module}.{alias.name}" for alias in node.names)]
            elif isinstance(node, ast.Call):
                targets = _dynamic_import_target(node)
            edges.extend(
                f"{path.relative_to(root)}: {t}" for t in targets
                if t == "agent_runtime.bootstrap" or t.startswith("agent_runtime.bootstrap.")
            )
    assert len(files) >= 20, f"扫描面异常（分母 {len(files)} 个文件）"
    assert not edges, f"适配层到组合根的导入边（分母 {len(files)} 个文件）：{edges}"


def test_absent_middleware_section_reads_no_entry_points(monkeypatch: pytest.MonkeyPatch) -> None:
    """入口点发现的装配边界（二）：配置里没有 `middleware` 段时不发现、不采用插件、不装配缓存。"""
    monkeypatch.delenv("REDIS_HOST", raising=False)
    reads = _install_entry_points(monkeypatch, ("aaa-plugin", f"{__name__}:_PluginReady"))
    assert build_a2a_stores_with_init(()) == (None, None, None)
    assert not reads, f"无 middleware 段不得读入口点分组：{reads}"


def test_extensions_impl_is_bound_but_ignored_and_discovery_runs_once(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch,
) -> None:
    """入口点发现的装配边界（三）（七）：配置里写了 `extensions.redis_client.impl`（阳性对照：该值确实绑进
    运行时配置），装配仍按入口点采用名字最前的插件、不按配置指名；一次装配内入口点分组只读一次。
    """
    text = _MIDDLEWARE + (
        "    extensions:\n"
        "      redis_client:\n"
        "        impl: zzz-not-a-discovered-name\n"
    )
    sources = _config_sources(tmp_path, text)
    bound = ConfigLoader().load(RuntimeConfig, sources=sources).extensions.get("redis_client")
    assert bound is not None and bound.impl == "zzz-not-a-discovered-name", (
        f"阳性对照失败：配置未绑进 extensions.redis_client.impl（{bound!r}），本判据会恒真"
    )
    reads = _install_entry_points(monkeypatch, ("aaa-plugin", f"{__name__}:_PluginReady"))
    _, cache, _ = build_a2a_stores_with_init(sources)
    assert isinstance(cache, _PluginReady), f"须采用入口点发现的插件，实得 {type(cache).__name__}"
    assert reads == [_GROUP], f"一次装配内入口点分组须恰读一次，实得 {len(reads)} 次"


# ---------------------------------------------------------------- 最小示例工程可运行

def _load_example_module(monkeypatch: pytest.MonkeyPatch) -> types.ModuleType:
    """按文件位置载入示例工程的包（不改导入路径、不装包），登记进模块表供入口点按名解析。"""
    package_dir = _SUBTREE / "examples" / "redis-storage-plugin" / "redis_storage_plugin"
    spec = importlib.util.spec_from_file_location(
        "redis_storage_plugin", package_dir / "__init__.py",
        submodule_search_locations=[str(package_dir)],
    )
    assert spec is not None and spec.loader is not None, "示例插件包加载不了"
    module = importlib.util.module_from_spec(spec)
    monkeypatch.setitem(sys.modules, "redis_storage_plugin", module)
    spec.loader.exec_module(module)
    return module


def test_example_project_declared_entry_point_is_adopted_and_reads_writes(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture,
) -> None:
    """最小示例工程可运行：示例 `pyproject.toml` 声明的入口点经发现器接缝提供、装配采用示例实现、
    一次读写成功；示例对 `eval` 显式抛不支持（信息含命令名）。
    """
    # 函数内导入：社区 CodeCheck 的导入分组（isort 5.11.2 及以下的标准库表里没有 tomllib）把它归为第三方，
    # ruff 归为标准库，顶层怎么排都有一侧报导入顺序（G.FMT.07）。
    import tomllib

    project = tomllib.loads(
        (_SUBTREE / "examples" / "redis-storage-plugin" / "pyproject.toml").read_text(encoding="utf-8")
    )
    declared = project.get("project", {}).get("entry-points", {}).get(_GROUP, {})
    assert len(declared) == 1, f"示例须在 {_GROUP} 分组声明恰一个入口点：{declared}"
    module = _load_example_module(monkeypatch)
    fake = fakeredis.aioredis.FakeRedis()
    built: list[dict] = []

    def _redis(**kwargs):
        built.append(kwargs)
        return fake

    monkeypatch.setattr(module, "aioredis", types.SimpleNamespace(Redis=_redis))
    _install_entry_points(monkeypatch, *declared.items())
    with caplog.at_level(logging.INFO):
        _, cache, _ = build_a2a_stores_with_init(_config_sources(tmp_path, _MIDDLEWARE))

    assert isinstance(cache, module.ExampleRedisStorage), f"须采用示例实现，实得 {type(cache).__name__}"
    assert isinstance(cache, RuntimeRedisClient)
    assert len(built) == 1, f"示例实现须被无参实例化一次：{built}"

    async def run() -> dict:
        await cache.set("t:example", b"v", ttl_s=60)
        return {"value": await cache.get("t:example"), "ttl": await fake.ttl("t:example")}

    got = asyncio.run(run())
    ttl = got.get("ttl")
    assert got.get("value") == b"v" and ttl is not None and 0 < ttl <= 60, f"示例读写不符：{got}"
    with pytest.raises(NotImplementedError) as exc:
        asyncio.run(cache.eval("return 1", ["t:example"]))
    assert "eval" in str(exc.value)
    assert next(iter(declared)) in caplog.text, "启动日志须列出采用的实现名"


def _guide_text() -> str:
    """接入指南全文，去掉全部空白（指南按行折行，条目可能跨行）。"""
    text = (_SUBTREE / "doc" / "guides" / "redis-storage-integration.md").read_text(encoding="utf-8")
    return re.sub(r"\s+", "", text)


def test_guide_cites_example_as_paradigm_for_declaring_unsupported_atomic_semantics() -> None:
    """最小示例工程可运行（文档面）：接入指南以示例对 `eval` 的显式不提供为
    「无法保证原子语义须显式声明不提供」的范例。
    """
    guide = _guide_text()
    assert "examples/redis-storage-plugin" in guide, "指南须指向示例工程"
    assert "`eval`显式不提供" in guide, "指南须写明示例对 eval 显式不提供"
    assert re.search(r"无法保证.{0,10}原子语义", guide), (
        "指南须写明「无法保证原子语义须显式声明不提供」这条要求，并以示例为范例"
    )


# ---------------------------------------------------------------- 接入指南含回退清单

def test_guide_has_rollback_checklist_direct_impl_and_script_ttl_requirements() -> None:
    """接入指南含回退清单：含移除插件包、重新安装、恢复验证清单三项，与直接实现要求、脚本自设过期要求。"""
    guide = _guide_text()
    head = guide.find("回退清单")
    assert head >= 0, "指南须有回退清单一节"
    rollback = guide[head:]
    assert "卸载插件包" in rollback or "移除插件包" in rollback, "回退清单缺「移除插件包」一项"
    assert "重新安装" in rollback, "回退清单缺「重新安装」一项"
    assert "恢复验证" in rollback, "回退清单缺「恢复验证」一项"
    assert "直接实现" in guide and "显式继承`RuntimeRedisClient`" in guide, "指南缺直接实现要求"
    assert "脚本创建的键由脚本自己设过期" in guide, "指南缺脚本自设过期要求"
