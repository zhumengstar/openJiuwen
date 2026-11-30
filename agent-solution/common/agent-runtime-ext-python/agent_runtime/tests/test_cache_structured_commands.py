# coding: utf-8
# 判据读实现内部（`_client`、脚本文本、wire 形态）与按回环读回的值元组：
# 形状判据必须读内部；返回值元组用具名重构会改判据读法，故按惯例在文件头禁用。
# pylint: disable=protected-access,too-many-return-values

"""FEAT-003-STRUCT 结构化命令本体判据（Feat-Func-003b §12.1 判据一/十二/十三/十六/十七）。

覆盖：Hash/Set 生命周期与键级过期、原子单元（单键脚本）、分批、`eval` 单键、
入参校验在发出之前、端口默认体显式失败、集群继承、装配期契约校验对新端口面的接受。
"""
from __future__ import annotations

import asyncio
import inspect
from typing import Any, cast

import pytest

pytest.importorskip("redis")
fakeredis = pytest.importorskip("fakeredis")
import fakeredis.aioredis  # noqa: E402

from agent_runtime.adapters.outbound.cache_redis.cluster import ClusterRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.customer import CustomerRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.resilient import (
    ResilientRuntimeRedisClient,
    RetryPolicy,
)
from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient
from agent_runtime.bootstrap.contract_check import require
from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.ports.contract import ContractViolation
from agent_runtime.tests.fault_injection import FaultInjectingRedis

_STRUCTURED = ("hset", "hget", "hdel", "hgetall", "sadd", "sismember", "srem", "hincrby", "eval")


def _standalone(counting: bool = False):
    """单机实现；`counting` 为真时返回 (客户端, 故障注入包装)——包装的 `.calls` 是发往
    存储层的命令计数，用于断言「校验失败在发出之前」。"""
    if not counting:
        return StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis())
    inner = FaultInjectingRedis(fakeredis.aioredis.FakeRedis())
    return StandaloneRuntimeRedisClient(inner), inner


# ------------------------------------------------------------------- Hash 生命周期

def test_hset_hget_hgetall_hdel_roundtrip_with_key_ttl() -> None:
    """判据十二：写读删与返回形态，键级过期随写设置、重写重设。"""
    s = _standalone()

    async def run():
        created = await s.hset("t:h", "f1", b"v1", ttl_s=120)
        dup = await s.hset("t:h", "f1", b"v2", ttl_s=120)
        await s.hset("t:h", "f2", b"v", ttl_s=120)
        got = await s.hget("t:h", "f1")
        allf = await s.hgetall("t:h")
        missing = await s.hgetall("t:none")
        ttl = await s._client.ttl("t:h")
        await s.hset("t:h", "f2", b"v", ttl_s=5000)
        rettl = await s._client.ttl("t:h")
        removed = await s.hdel("t:h", "f1", "nope")
        return created, dup, got, allf, missing, ttl, rettl, removed

    created, dup, got, allf, missing, ttl, rettl, removed = asyncio.run(run())
    assert created == 1, "新建字段返回 1"
    assert dup == 0, "覆盖字段返回 0"
    assert got == b"v2"
    assert allf == {"f1": b"v2", "f2": b"v"}, "字段名为字符串、值为字节"
    assert missing == {}, "键不存在返回空字典"
    assert 0 < ttl <= 120, f"过期须为正且不超配置值：{ttl}"
    assert 100 < rettl <= 5000, f"重写须重设整个键的过期：{rettl}"
    assert removed == 1, "删不存在的字段不计数、不视为错误"


def test_ttl_zero_or_negative_raises_without_write() -> None:
    """判据十六：`ttl_s` 非正抛 `ValueError`，不发往 Redis，原键不被删。"""
    s, inner = _standalone(counting=True)

    async def run():
        await s.set("t:h", b"old", ttl_s=600)
        for bad in (0, -5):
            with pytest.raises(ValueError):
                await s.hset("t:hh", "f", b"x", ttl_s=bad)
            with pytest.raises(ValueError):
                await s.sadd("t:ss", "m", ttl_s=bad)
            with pytest.raises(ValueError):
                await s.hincrby("t:cc", "n", 1, ttl_s=bad)
        return await s.hgetall("t:hh"), await s._client.ttl("t:h")

    allf, ttl = asyncio.run(run())
    assert allf == {}, "非法 ttl 不得留下字段写入"
    assert 0 < ttl <= 600, "脚本里 EXPIRE 收到非正值会删掉刚写的键——原键必须仍在且原过期不变"
    # set、hgetall、ttl 三次断言性调用；6 次非法写入必须一个都没有发出去
    assert inner.calls == 3, f"校验失败不得发往 Redis（应只有 3 次断言性调用）：{inner.calls}"


def test_varargs_empty_raises_before_redis() -> None:
    """判据十六：`sadd`/`hdel`/`srem` 变参为空抛 `ValueError`，不发往 Redis。"""
    s, inner = _standalone(counting=True)

    async def run():
        for call in (
            lambda: s.sadd("t:s", ttl_s=60),
            lambda: s.hdel("t:h"),
            lambda: s.srem("t:s"),
        ):
            with pytest.raises(ValueError):
                await call()

    asyncio.run(run())
    assert inner.calls == 0


def test_hgetall_non_utf8_field_raises_no_partial_result() -> None:
    """判据十六：字段名非合法 UTF-8 抛 `ValueError`、不返回部分结果、不用替换字符。"""
    s = _standalone()

    async def run():
        await s._client.execute_command("HSET", "t:h", b"good", b"1", b"\xff\xfe", b"2")
        try:
            await s.hgetall("t:h")
            return "no-error"
        except ValueError:
            return "value-error"

    assert asyncio.run(run()) == "value-error"


# ------------------------------------------------------------------- Set 生命周期

def test_sadd_sismember_srem_roundtrip_with_ttl() -> None:
    s = _standalone()

    async def run():
        added = await s.sadd("t:s", "a", "b", "a", ttl_s=120)
        member = await s.sismember("t:s", "a")
        absent = await s.sismember("t:s", "zz")
        missing = await s.sismember("t:none", "a")
        ttl = await s._client.ttl("t:s")
        removed = await s.srem("t:s", "a", "nope")
        return added, member, absent, missing, ttl, removed

    added, member, absent, missing, ttl, removed = asyncio.run(run())
    assert added == 2, "重复成员不重复计数"
    assert member is True and absent is False and missing is False
    assert 0 < ttl <= 120
    assert removed == 1


def test_sadd_batches_members_over_one_script_limit() -> None:
    """判据十二：成员很多时按批下发（不依赖 Lua `unpack` 数量上限），分批后全集与过期都在。"""
    s = _standalone()

    class _CountingEval:
        """包一层数 `eval` 调用次数：分批与否在这里可读。"""

        def __init__(self, inner) -> None:
            self._inner = inner
            self.eval_calls = 0

        async def eval(self, *a, **kw):
            self.eval_calls += 1
            return await self._inner.eval(*a, **kw)

        def __getattr__(self, name):
            return getattr(self._inner, name)

    async def run():
        counter = _CountingEval(s._client)
        s._client = counter
        added = await s.sadd("t:s", *[f"m{i}" for i in range(1200)], ttl_s=120)
        count = await s._client.scard("t:s")
        ttl = await s._client.ttl("t:s")
        probe = await s.sismember("t:s", "m1199")
        return added, count, ttl, probe, counter.eval_calls

    added, count, ttl, probe, eval_calls = asyncio.run(run())
    assert added == 1200 and count == 1200 and probe
    assert 0 < ttl <= 120
    assert eval_calls == 3, f"1200 成员按每批 500 下发须恰 3 次脚本调用，实得 {eval_calls}"


# ------------------------------------------------------------------- 原子性

def test_hincrby_returns_new_value_and_sets_ttl() -> None:
    s = _standalone()

    async def run():
        v1 = await s.hincrby("t:c", "n", 5, ttl_s=120)
        v2 = await s.hincrby("t:c", "n", -2, ttl_s=120)
        ttl = await s._client.ttl("t:c")
        return v1, v2, ttl

    v1, v2, ttl = asyncio.run(run())
    assert v1 == 5, "字段不存在按 0 起算"
    assert v2 == 3
    assert 0 < ttl <= 120


class _Yielding:
    """在每次脚本执行前让出一次事件循环——200 个并发调用因此真实交错。"""

    def __init__(self, inner) -> None:
        self._inner = inner

    async def eval(self, script, numkeys, *args):
        await asyncio.sleep(0)
        return await self._inner.eval(script, numkeys, *args)

    def __getattr__(self, name):
        return getattr(self._inner, name)


def test_hincrby_200_concurrent_increments_not_lost() -> None:
    """判据十二：并发原子计数器（实现里设了让出点）——200 并发增量一个不丢。

    **这条判据能失败**：`hincrby` 退化为读后写（两次独立命令、中间让出）时，
    并发下丢更新，最终值小于 200。单键脚本一次完成则恒为 200。
    """
    # 连接池须容得下 200 个同时在途的命令：redis-py 默认上限 100，Python 3.11 上 200 并发会先报连接耗尽、判不到原子性
    s = StandaloneRuntimeRedisClient(_Yielding(fakeredis.aioredis.FakeRedis(max_connections=256)))

    async def run():
        await asyncio.gather(*(s.hincrby("t:c", "n", 1, ttl_s=120) for _ in range(200)))
        return await s.hget("t:c", "n"), await s._client.ttl("t:c")

    raw, ttl = asyncio.run(run())
    assert int(raw) == 200, f"200 个并发增量丢了 {200 - int(raw)} 个——增量不是单命令原子"
    assert 0 < ttl <= 120


# ------------------------------------------------------------------- eval

def test_eval_single_key_script_runs_and_returns_script_value() -> None:
    """判据十三：单键脚本执行 CAS 类语义；脚本自己负责过期；返回脚本原值（int）。"""
    s = _standalone()
    script = (
        "if redis.call('GET', KEYS[1]) == ARGV[1] then "
        "redis.call('SET', KEYS[1], ARGV[2]) "
        "redis.call('EXPIRE', KEYS[1], ARGV[3]) "
        "return 1 else return 0 end"
    )

    async def run():
        await s._client.set("t:e", b"a")
        ok = await s.eval(script, ["t:e"], "a", "b", "60")
        no = await s.eval(script, ["t:e"], "zz", "c", "60")
        return ok, no, await s._client.get("t:e"), await s._client.ttl("t:e")

    ok, no, val, ttl = asyncio.run(run())
    assert ok == 1 and no == 0, "CAS 语义：期望值匹配才换"
    assert val == b"b"
    assert 0 < ttl <= 60, "端口不替脚本设过期——脚本里自设的那份必须在"


def test_eval_rejects_wrong_key_counts_before_redis() -> None:
    """判据十六：`keys` 为空或为二抛 `ValueError`，不发往 Redis（集群按槽路由，跨槽脚本不成立）。"""
    s, inner = _standalone(counting=True)

    async def run():
        with pytest.raises(ValueError):
            await s.eval("return 1", [])
        with pytest.raises(ValueError):
            await s.eval("return 1", ["a", "b"])

    asyncio.run(run())
    assert inner.calls == 0


# ------------------------------------------------------------------- 端口默认体

class _PortWithNoOverrides(RuntimeRedisClient):
    """显式继承端口、一个方法都不实现——9 项新命令落到端口默认体。"""


def _default_call_args(name: str):
    """端口默认体测试的调用参数：(位置参数元组, 关键字参数字典)。"""
    return {
        "hset": (("k", "f", b"v"), {"ttl_s": 60}),
        "hget": (("k", "f"), {}),
        "hdel": (("k", "f"), {}),
        "hgetall": (("k",), {}),
        "sadd": (("k", "m"), {"ttl_s": 60}),
        "sismember": (("k", "m"), {}),
        "srem": (("k", "m"), {}),
        "hincrby": (("k", "f", 1), {"ttl_s": 60}),
        "eval": (("return 1", ["k"]), {}),
    }[name]


@pytest.mark.parametrize("name", _STRUCTURED)
def test_port_default_bodies_fail_explicitly_with_command_name(name: str) -> None:
    """判据一（默认体形态）：显式继承端口的实现未覆盖新命令时，调用抛
    `NotImplementedError` 且信息含命令名——不是静默空实现。
    """
    s = _PortWithNoOverrides()  # type: ignore[abstract]
    args, kwargs = _default_call_args(name)
    with pytest.raises(NotImplementedError) as exc:
        asyncio.run(getattr(s, name)(*args, **kwargs))
    assert name in str(exc.value)


def test_cluster_inherits_structured_commands_without_overriding() -> None:
    """判据十二：集群形态 9 项新命令全部继承单机实现（单键路由，无跨槽问题），不重写。"""
    overridden = [n for n in _STRUCTURED if n in vars(ClusterRuntimeRedisClient)]
    assert not overridden, f"集群实现不应重写单键结构化命令：{overridden}"


# ------------------------------------------------------------------- 集成方封装

class _Component:
    """集成方 Redis 组件：实现 9 项新命令（含调用记录），其余命令缺失。"""

    def __init__(self) -> None:
        self.calls: list[tuple] = []

    async def hset(self, key, field, value, *, ttl_s):
        self.calls.append(("hset", key, field, value, ttl_s))
        return 1

    async def hget(self, key, field):
        self.calls.append(("hget", key, field))
        return b"v"

    async def hdel(self, key, *fields):
        self.calls.append(("hdel", key, *fields))
        return len(fields)

    async def hgetall(self, key):
        self.calls.append(("hgetall", key))
        return {"f": b"v"}

    async def sadd(self, key, *members, ttl_s):
        self.calls.append(("sadd", key, members, ttl_s))
        return len(members)

    async def sismember(self, key, member):
        self.calls.append(("sismember", key, member))
        return True

    async def srem(self, key, *members):
        self.calls.append(("srem", key, *members))
        return len(members)

    async def hincrby(self, key, field, delta, *, ttl_s):
        self.calls.append(("hincrby", key, field, delta, ttl_s))
        return delta

    async def eval(self, script, keys, *args):
        self.calls.append(("eval", script, tuple(keys), args))
        return 1


def test_customer_forwards_structured_commands_with_ttl_as_keyword() -> None:
    """判据十四（封装形态）：`ttl_s` 以关键字透传；组件被逐调用。"""
    comp = _Component()
    s = CustomerRuntimeRedisClient(comp)

    async def run():
        await s.hset("k", "f", b"v", ttl_s=60)
        await s.hincrby("k", "f", 1, ttl_s=60)
        await s.sadd("sk", "m1", "m2", ttl_s=60)
        await s.eval("return 1", ["k"], "a")
        return await s.hget("k", "f")

    assert asyncio.run(run()) == b"v"
    forwarded = [c for c in comp.calls if c[0] in _STRUCTURED]
    assert len(forwarded) == 5, "调了 hset/hincrby/sadd/eval/hget 五次，组件应逐次收到"
    by_name = {c[0]: c for c in forwarded}
    assert by_name["hset"][4] == 60 and by_name["hincrby"][4] == 60
    assert by_name["sadd"][3] == 60, "ttl_s 以关键字透传"


def test_customer_validates_before_forwarding() -> None:
    """判据十六：`ttl_s` 非正、`keys` 个数不为一——本类先校验，组件未被调用。"""
    comp = _Component()
    s = CustomerRuntimeRedisClient(comp)

    async def run():
        for call in (
            lambda: s.hset("k", "f", b"v", ttl_s=0),
            lambda: s.hincrby("k", "f", 1, ttl_s=-1),
            lambda: s.sadd("sk", "m", ttl_s=0),
            lambda: s.eval("return 1", []),
            lambda: s.eval("return 1", ["a", "b"]),
            lambda: s.hdel("k"),
            lambda: s.srem("sk"),
        ):
            with pytest.raises(ValueError):
                await call()

    asyncio.run(run())
    assert comp.calls == [], "校验失败必须发生在转发之前"


def test_customer_missing_component_method_fails_with_command_name() -> None:
    """判据一（封装形态）：组件缺方法抛 `NotImplementedError`、信息含命令名，不拼近似语义。"""
    s = CustomerRuntimeRedisClient(object())
    for name in _STRUCTURED:
        args, kwargs = _default_call_args(name)
        with pytest.raises(NotImplementedError) as exc:
            asyncio.run(getattr(s, name)(*args, **kwargs))
        assert name in str(exc.value)


# ------------------------------------------------------------------- 装配期契约校验

class _ElevenOnly:
    """扩端口前的实现形态：只提供既有 11 项、不继承端口——按新契约必须被接受。"""

    async def get(self, key):
        return b"v"

    async def set(self, key, value, *, ttl_s):
        return None

    async def setex(self, key, ttl_s, value):
        return None

    async def setnx(self, key, value, *, ttl_s):
        return True

    async def delete(self, key):
        return None

    async def delete_if_equals(self, key, expected):
        return True

    async def exists(self, key):
        return True

    async def write_externally_governed(self, key, value):
        return None

    async def mget(self, keys):
        return [b"v"] * len(keys)

    async def scan(self, match, *, count=100):
        yield b"k"

    async def aclose(self):
        return None


def test_require_accepts_eleven_only_legacy_object() -> None:
    """判据十七：只 11 项的存量实现经 `require` 放行——9 项新命令带默认体、对实现方可选。"""
    require(_ElevenOnly(), RuntimeRedisClient, param="push_callback_cache")


def test_require_accepts_all_in_repo_implementations() -> None:
    """判据十七：仓内四份实现（单机、集群、集成方封装、韧性层）全部通过。"""
    from agent_runtime.adapters.outbound.cache_redis.standalone import (
        StandaloneRuntimeRedisClient as _S,
    )

    client = fakeredis.aioredis.FakeRedis()
    require(_S(client), RuntimeRedisClient, param="cache")
    require(ClusterRuntimeRedisClient(client), RuntimeRedisClient, param="cache")
    require(CustomerRuntimeRedisClient(_Component()), RuntimeRedisClient, param="cache")
    require(ResilientRuntimeRedisClient(_S(client)), RuntimeRedisClient, param="cache")


def test_require_still_rejects_missing_mandatory_member() -> None:
    """判据十七（反向）：缺既有 11 项之一仍被拒绝——放宽只作用于带默认体的 9 项。"""

    # 直接构造一个少 `mget` 的对象：既有 11 项里少一个，仍须被拒
    class _NoMget:
        async def get(self, key):
            return b"v"

        async def set(self, key, value, *, ttl_s):
            return None

        async def setex(self, key, ttl_s, value):
            return None

        async def setnx(self, key, value, *, ttl_s):
            return True

        async def delete(self, key):
            return None

        async def delete_if_equals(self, key, expected):
            return True

        async def exists(self, key):
            return True

        async def write_externally_governed(self, key, value):
            return None

        async def scan(self, match, *, count=100):
            yield b"k"

        async def aclose(self):
            return None

    with pytest.raises(ContractViolation):
        require(_NoMget(), RuntimeRedisClient, param="push_callback_cache")

    # 对既有 11 项逐项造一个「只缺这一项」的对象：任何一项被误标成带默认体
    # （@default_method）即装配期校验放行 → 此处转红。
    class _Eleven:  # 全量 11 项的正确实现
        async def get(self, key):
            return b"v"

        async def set(self, key, value, *, ttl_s):
            return None

        async def setex(self, key, ttl_s, value):
            return None

        async def setnx(self, key, value, *, ttl_s):
            return True

        async def delete(self, key):
            return None

        async def delete_if_equals(self, key, expected):
            return True

        async def exists(self, key):
            return True

        async def write_externally_governed(self, key, value):
            return None

        async def mget(self, keys):
            return [b"v"] * len(keys)

        async def scan(self, match, *, count=100):
            yield b"k"

        async def aclose(self):
            return None

    for missing in ("get", "set", "setex", "setnx", "delete", "delete_if_equals",
                    "exists", "mget", "scan", "aclose", "write_externally_governed"):
        ns = {name: member for name, member in vars(_Eleven).items()
              if name != missing and not name.startswith("_")}
        obj = type(f"_Missing{missing}", (), ns)()
        with pytest.raises(ContractViolation):
            require(obj, RuntimeRedisClient, param="push_callback_cache")


def test_require_still_rejects_wrong_signature_on_provided_member() -> None:
    """判据十七（反向）：实现方**写了**新成员但签名不符，仍被签名核对拒绝。"""

    class _BadHget(_ElevenOnly):
        async def hget(self, key):  # 少 field
            return b"v"

    with pytest.raises(ContractViolation):
        require(_BadHget(), RuntimeRedisClient, param="push_callback_cache")


class _HdelWithoutVarargs(_ElevenOnly):
    async def hdel(self, key):  # 去掉了变参 *fields
        return 0


class _SaddWithoutVarargs(_ElevenOnly):
    async def sadd(self, key, *, ttl_s):  # 去掉了变参 *members
        return 0


class _SremWithoutVarargs(_ElevenOnly):
    async def srem(self, key):  # 去掉了变参 *members
        return 0


class _EvalWithoutVarargs(_ElevenOnly):
    async def eval(self, script, keys):  # 去掉了变参 *args
        return None


class _HdelWithTwoFixedFields(_ElevenOnly):
    async def hdel(self, key, field1, field2):  # 变参写成了恰好两个固定字段
        return 0


class _SaddWithTtlBeforeVarargs(_ElevenOnly):
    async def sadd(self, key, ttl_s, *members):  # 关键字参数站在变参前面：一传成员就与 ttl_s 冲突
        return 0


class _EvalWithRequiredArgsBeforeVarargs(_ElevenOnly):
    async def eval(self, script, keys, arg1, arg2, *args):  # 变参前多要两个必填：只传脚本与键就缺参
        return None


class _HdelWithRequiredFieldsBeforeVarargs(_ElevenOnly):
    async def hdel(self, key, field1, field2, *fields):  # 变参前多要两个必填：只删一个字段就缺参
        return 0


class _SaddWithOptionalBeforeVarargs(_ElevenOnly):
    async def sadd(self, key, member1=None, member2=None, ttl_s=None, *members):  # 第三个成员起与 ttl_s 冲突
        return 0


class _EvalWithTwoFixedArgs(_ElevenOnly):
    async def eval(self, script, keys, arg1, arg2):  # 变参写成了恰好两个固定参数
        return None


@pytest.mark.parametrize(
    "impl",
    (_HdelWithoutVarargs, _SaddWithoutVarargs, _SremWithoutVarargs, _EvalWithoutVarargs,
     _HdelWithTwoFixedFields, _EvalWithTwoFixedArgs, _SaddWithTtlBeforeVarargs,
     _EvalWithRequiredArgsBeforeVarargs, _HdelWithRequiredFieldsBeforeVarargs, _SaddWithOptionalBeforeVarargs),
    ids=("hdel", "sadd", "srem", "eval", "hdel-two-fixed", "eval-two-fixed", "sadd-ttl-before-varargs",
         "eval-required-before-varargs", "hdel-required-before-varargs", "sadd-optional-before-varargs"),
)
def test_require_rejects_a_provided_variadic_member_without_varargs(impl: type) -> None:
    """判据十七（反向，变参）：端口的 `hdel`／`sadd`／`srem`／`eval` 带变参（上游 `hdel(String key, String... fields)`），
    实现方写了却去掉变参时，一传字段就抛——装配期契约校验要拒绝，不能只按固定参数核对。
    变参写成恰好 N 个固定参数同样拒绝：端口允许任意个，传一个或三个就对不上（镜像检视 2026-10-27 实测
    「多给两个实参试绑」的判法放行了固定两个字段的实现）。
    """
    with pytest.raises(ContractViolation):
        require(impl(), RuntimeRedisClient, param="push_callback_cache")


class _ForwardingHdel(_ElevenOnly):
    async def hdel(self, *args, **kwargs):  # 转发实现：固定参数一并收进变参
        return 0


class _ForwardingSadd(_ElevenOnly):
    async def sadd(self, *args, ttl_s):  # 转发实现：键与成员都在变参里，过期仍是关键字参数
        return 0


class _SaddWithPositionalOnlyTtlName(_ElevenOnly):
    async def sadd(self, ttl_s, /, *members, **options):  # 仅位置的 ttl_s 接键，关键字的 ttl_s 进 options
        return 0


class _HdelWithOptionalFirstField(_ElevenOnly):
    async def hdel(self, key, first=None, *fields):  # 第一个字段单独接、再与其余字段一起转发
        return 0


@pytest.mark.parametrize("impl", (_ForwardingHdel, _ForwardingSadd, _HdelWithOptionalFirstField,
                                  _SaddWithPositionalOnlyTtlName),
                         ids=("hdel-forwarding", "sadd-forwarding", "hdel-optional-first-field",
                              "sadd-positional-only-ttl-name"))
def test_require_accepts_a_variadic_member_that_takes_its_fixed_arguments_through_varargs(impl: type) -> None:
    """判据十七（正向，变参）：协议允许的每种调用都接得住的实现，装配期照收——把固定参数收进变参的转发
    （`hdel(self, *args, **kwargs)`，两路检视 2026-10-27：要求个数相等误拒了它），与变参前多一个可选参数的
    （`hdel(self, key, first=None, *fields)`，镜像检视 2026-10-27：要求不多于协议误拒了它）。
    """
    require(impl(), RuntimeRedisClient, param="push_callback_cache")


def _parameter(spec: str, kind: Any) -> inspect.Parameter:
    """`name`、`name=None`；带 `/` 结尾（`name/`）的是仅位置参数。"""
    if spec.endswith("/"):
        spec, kind = spec[:-1], inspect.Parameter.POSITIONAL_ONLY
    name, _, default = spec.lstrip("*").partition("=")
    return inspect.Parameter(name, kind, default=None if default else inspect.Parameter.empty)


def _render_source(params: list) -> str:
    """把 `inspect.Parameter` 序列拼回等价的源码参数表（含 `self`）：仅位置参数在前并补 `/`，
    变参、仅关键字参数、关键字变参依次在后。期望值要由真调用的解释器规则给出，被挂 `__signature__` 的
    壳函数真调用永远成功，所以同一族写法还要合成源码。
    """
    def _fmt(parameter: inspect.Parameter) -> str:
        if parameter.default is inspect.Parameter.empty:
            return parameter.name
        return f"{parameter.name}=None"

    positional_only = [p for p in params if p.kind is inspect.Parameter.POSITIONAL_ONLY]
    positional_or_keyword = [p for p in params if p.kind is inspect.Parameter.POSITIONAL_OR_KEYWORD]
    var_positional = [p for p in params if p.kind is inspect.Parameter.VAR_POSITIONAL]
    keyword_only = [p for p in params if p.kind is inspect.Parameter.KEYWORD_ONLY]
    var_keyword = [p for p in params if p.kind is inspect.Parameter.VAR_KEYWORD]
    parts = [_fmt(p) for p in positional_only]
    if positional_only:
        parts.append("/")
    parts += [_fmt(p) for p in positional_or_keyword]
    if var_positional:
        parts.append(f"*{var_positional[0].name}")
    elif keyword_only:
        parts.append("*")
    parts += [_fmt(p) for p in keyword_only]
    parts += [f"**{p.name}" for p in var_keyword]
    return ", ".join(parts)


def _variadic_impls(method: str, fixed_options: list, var_options: list, kw_options: list) -> list:
    """按签名片段拼出一族实现：`fixed_options` 变参前的参数、`var_options` 变参、`kw_options` 变参后的参数。

    签名挂在方法的 `__signature__` 上（契约核对与试绑都经 `inspect.signature` 读它）；同一份参数表另拼一份
    **真函数**（源码 `exec` 出来），供真调用求期望值。
    """
    import itertools

    impls = []
    for fixed, var, kw in itertools.product(fixed_options, var_options, kw_options):
        names = [p.split("=")[0].rstrip("/").lstrip("*") for p in fixed + var + kw]
        positional_only = [p.endswith("/") for p in fixed]
        if positional_only != sorted(positional_only, reverse=True):
            continue  # 仅位置参数必须排在最前
        if len(names) != len(set(names)):
            continue
        params = [inspect.Parameter("self", inspect.Parameter.POSITIONAL_ONLY)]
        params += [_parameter(p, inspect.Parameter.POSITIONAL_OR_KEYWORD) for p in fixed]
        params += [_parameter(p, inspect.Parameter.VAR_POSITIONAL) for p in var]
        params += [
            _parameter(p, inspect.Parameter.VAR_KEYWORD if p.startswith("**") else inspect.Parameter.KEYWORD_ONLY)
            for p in kw
        ]

        async def _member(self, *args, **kwargs):  # noqa: ANN001, ANN002, ANN003, ANN202  签名由 __signature__ 给
            return 0

        cast(Any, _member).__signature__ = inspect.Signature(params)
        namespace: dict = {}
        exec(f"def {method}({_render_source(params)}):\n    return 0\n", namespace)  # noqa: S102
        real = namespace[method]
        assert inspect.signature(real) == inspect.Signature(params), "合成源码与参数表不等价，期望值不作数"
        impls.append((str(inspect.Signature(params)), type("_Impl", (_ElevenOnly,), {method: _member}), real))
    return impls


def _accepts_every_legal_call(member: Any, keywords: dict) -> bool:
    """按协议调用形态逐个**真调用**真函数：0 至 6 个变参、协议的关键字参数按关键字传，抛 `TypeError` 即不兼容。

    参照物是解释器对真函数的调用规则，不是 `inspect.Signature.bind`——契约核对以内核试绑实现，拿同一个
    库函数求期望值就成了自证（第 13 轮：3.12 的 `bind` 与真调用在「仅位置参数带默认值 + `**options`」上不一致）。
    """
    for count in range(7):
        try:
            result = member(None, "k", *(["v"] * count), **keywords)
        except TypeError:
            return False
        closer = getattr(result, "close", None)  # 异步实现的返回值：只判调得通，协程不跑
        if closer is not None:
            closer()
    return True


@pytest.mark.parametrize(
    ("method", "fixed_options", "var_options", "kw_options", "keywords"),
    [
        ("sadd", [["key"], ["key", "first=None"], ["key", "ttl_s"], ["key", "ttl_s=None"],
                  ["key", "m1=None", "ttl_s=None"], ["key", "m1"], [], ["key", "m1=None", "m2=None"],
                  ["ttl_s/"], ["key/", "ttl_s/"], ["key/", "ttl_s=None/"], ["key/"], ["key/", "ttl_s"]],
         [["*members"], []], [["ttl_s"], ["ttl_s=None"], [], ["**kwargs"]], {"ttl_s": 1}),
        ("hdel", [["key"], ["key", "first=None"], ["key", "f1"], [], ["key", "f1=None", "f2=None"], ["key/"],
                  ["key/", "first=None/"]],
         [["*fields"], []], [[], ["**kwargs"]], {}),
    ],
    ids=["sadd", "hdel"],
)
def test_variadic_contract_check_agrees_with_binding_every_legal_call(method: str, fixed_options: list,
                                                                      var_options: list, kw_options: list,
                                                                      keywords: dict) -> None:
    """装配期契约核对的判定与「协议允许的调用逐个真调用」逐写法一致：0 至 6 个变参、协议的关键字参数按关键字传，
    一次都不抛 `TypeError` 才算兼容。期望值由真调用的解释器规则给出，不由被测判定推出；两侧分母都不为空
    （兼容与不兼容的写法都有）。
    """
    impls = _variadic_impls(method, fixed_options, var_options, kw_options)
    wrong, verdicts = [], []
    for params, impl, real in impls:
        expected = _accepts_every_legal_call(real, keywords)
        try:
            require(impl(), RuntimeRedisClient, param="push_callback_cache")
            accepted = True
        except ContractViolation:
            accepted = False
        verdicts.append(expected)
        if accepted != expected:
            wrong.append(f"{method}({params})：真调用{'兼容' if expected else '不兼容'}，核对却{'放行' if accepted else '拒绝'}")
    assert True in verdicts and False in verdicts, f"分母不全：{len(impls)} 种写法"
    assert not wrong, "\n".join(wrong)


async def _sadd_with_options(self, key, ttl_s=None, /, *members, **options):  # noqa: ANN001, ANN002, ANN003, ANN202
    return 0


async def _sadd_without_options(self, key, ttl_s=None, /, *members):  # noqa: ANN001, ANN002, ANN202
    return 0


def _positional_only_ttl_impl(*, with_options: bool) -> type:
    """`sadd(self, key, ttl_s=None, /, *members, **options)`（或去掉 `**options`）的真实现。"""
    member = _sadd_with_options if with_options else _sadd_without_options
    return type("_Impl", (_ElevenOnly,), {"sadd": member})


def test_require_accepts_a_defaulted_positional_only_ttl_backed_by_var_keyword() -> None:
    """带默认值的同名仅位置参数、实现方又有 `**options`：真实调用把关键字的 `ttl_s` 收进 `**options`，装配期
    照收（全量检视 2026-10-27 较重项：此处被误拒）。期望值由真调用给出：`sadd(None, "k", "v", ttl_s=1)` 不抛。
    """
    impl = _positional_only_ttl_impl(with_options=True)
    member = impl().sadd
    assert _accepts_every_legal_call(cast(Any, member.__func__), {"ttl_s": 1}) is True, "真调用本身应兼容"
    require(impl(), RuntimeRedisClient, param="push_callback_cache")


def test_require_rejects_a_defaulted_positional_only_ttl_without_var_keyword() -> None:
    """同一签名去掉 `**options`：真实调用在只位置参数已按位置填上后再给同名关键字即 `TypeError`，装配期应拒。"""
    impl = _positional_only_ttl_impl(with_options=False)
    member = impl().sadd
    assert _accepts_every_legal_call(cast(Any, member.__func__), {"ttl_s": 1}) is False, "真调用本身应不兼容"
    with pytest.raises(ContractViolation):
        require(impl(), RuntimeRedisClient, param="push_callback_cache")


# ------------------------------------------------------------------- 原子单元中断注入

@pytest.mark.parametrize("op", ("hset", "sadd", "hincrby"))
def test_write_and_expire_are_one_atomic_unit_expire_fault_injected(op: str) -> None:
    """判据十二：写入与过期是同一个原子单元——独立 `expire` 调用存在时，在其上注入故障，
    命令必失败（正确实现里没有独立 `expire` 调用，注入无处可落，命令成功且过期在）。

    拆成两条命令（先写后设过期）时：注入命中 `expire`，命令抛错，键已写入而 TTL 为 -1
    （永不过期）——正是本判据要防的形态。
    """
    fake = fakeredis.aioredis.FakeRedis()
    inner = FaultInjectingRedis(fake, fail_times=99, target_ops={"expire"})
    s = StandaloneRuntimeRedisClient(inner)
    key = f"t:atomic:{op}"

    async def attempt():
        if op == "hset":
            return await s.hset(key, "f", b"v", ttl_s=120)
        if op == "sadd":
            return await s.sadd(key, "m1", "m2", ttl_s=120)
        return await s.hincrby(key, "n", 1, ttl_s=120)

    asyncio.run(asyncio.wait_for(attempt(), timeout=30))
    ttl = asyncio.run(fake.ttl(key))
    assert 0 < ttl <= 120, (
        f"{op}：过期缺失（ttl={ttl}）——写入与过期不是同一原子单元"
        "（拆成两条命令时独立 expire 上的注入会让键留下而永不过期）"
    )


def test_first_write_to_new_key_sets_ttl_immediately() -> None:
    """判据十二（顺序）：新键首次写入后立即读 TTL——脚本里先过期后写时，新键上过期落空。"""
    s = _standalone()

    async def run():
        await s.hset("t:newh", "f", b"v", ttl_s=120)
        h_ttl = await s._client.ttl("t:newh")
        await s.hincrby("t:newc", "n", 1, ttl_s=120)
        c_ttl = await s._client.ttl("t:newc")
        return h_ttl, c_ttl

    h_ttl, c_ttl = asyncio.run(run())
    assert 0 < h_ttl <= 120, f"hset 新键首次写入后 TTL={h_ttl}（先过期后写时新键上落空）"
    assert 0 < c_ttl <= 120, f"hincrby 新键首次写入后 TTL={c_ttl}（先过期后增量时新键上落空）"


# ------------------------------------------------------------------- 分批边界与 srem 大批量

def _eval_counter(s):
    class _CountingEval:
        def __init__(self, inner) -> None:
            self._inner = inner
            self.eval_calls = 0

        async def eval(self, *a, **kw):
            self.eval_calls += 1
            return await self._inner.eval(*a, **kw)

        def __getattr__(self, name):
            return getattr(self._inner, name)

    counter = _CountingEval(s._client)
    s._client = counter
    return counter


def test_sadd_batch_size_boundary_script_calls() -> None:
    """判据十二（批大小）：499/500 成员一次脚本、501/1001 成员两次/三次——批大小恰 500。"""
    s = _standalone()

    async def run():
        results = {}
        for n in (499, 500, 501, 1001):
            counter = _eval_counter(s)
            await s.sadd(f"t:bb{n}", *[f"m{i}" for i in range(n)], ttl_s=120)
            results[n] = counter.eval_calls
        return results

    calls = asyncio.run(run())
    assert calls[499] == 1, f"499 成员须 1 次脚本调用，实得 {calls[499]}"
    assert calls[500] == 1, f"500 成员须 1 次脚本调用，实得 {calls[500]}"
    assert calls[501] == 2, f"501 成员须 2 次脚本调用，实得 {calls[501]}"
    assert calls[1001] == 3, f"1001 成员须 3 次脚本调用，实得 {calls[1001]}"


def test_srem_large_batch_removes_every_member() -> None:
    """判据十二（srem 分批同 sadd）：1200 成员 srem 删净——每批切片少取一个时残留成员。"""
    s = _standalone()

    async def run():
        await s.sadd("t:sbig", *[f"m{i}" for i in range(1200)], ttl_s=120)
        removed = await s.srem("t:sbig", *[f"m{i}" for i in range(1200)])
        count = await s._client.scard("t:sbig")
        return removed, count

    removed, count = asyncio.run(run())
    assert removed == 1200, f"srem 1200 成员须删 1200，实得 {removed}"
    assert count == 0, f"删后残留 {count} 个成员——每批切片少取一个会逐批漏删"


def test_sadd_and_hincrby_rewrite_reset_key_ttl() -> None:
    """判据十二（重写重设过期）：`sadd`/`hincrby` 第二次写入把键级过期重设为新值
    （只在 hset 上验过的「重设」对另两项同样必须成立）。
    """
    s = _standalone()

    async def run():
        await s.sadd("t:rw", "m1", ttl_s=100)
        await s.sadd("t:rw", "m2", ttl_s=5000)
        s_ttl = await s._client.ttl("t:rw")
        await s.hincrby("t:rw2", "n", 1, ttl_s=100)
        await s.hincrby("t:rw2", "n", 1, ttl_s=5000)
        c_ttl = await s._client.ttl("t:rw2")
        return s_ttl, c_ttl

    s_ttl, c_ttl = asyncio.run(run())
    assert 100 < s_ttl <= 5000, f"sadd 重写后须重设过期（旧值 100 残留），实得 {s_ttl}"
    assert 100 < c_ttl <= 5000, f"hincrby 重写后须重设过期（旧值 100 残留），实得 {c_ttl}"


# ------------------------------------------------------------------- 幂等结构化命令的重试矩阵

@pytest.mark.parametrize("op", ("hgetall", "srem"))
def test_idempotent_structured_commands_retry_and_recover(op: str) -> None:
    """§4.2.1 可重试命令表：只读/幂等写命令在 max_attempts>1 时两次瞬断后恢复。

    单次执行形态（把只读命令误标成非幂等）下首次即抛
    `RedisUnavailableError(retryable=False, outcome_unknown=True)`。
    """
    inner = FaultInjectingRedis(fakeredis.aioredis.FakeRedis(), fail_times=2,
                                target_ops={"eval" if op == "srem" else op})
    # seed 用另一个无注入的 store（同存储）：否则 seed 的写入会吃掉注入故障
    clean = ResilientRuntimeRedisClient(
        StandaloneRuntimeRedisClient(inner._inner),
        policy=RetryPolicy(max_attempts=3, base_delay_s=0),
        sleep=_NoSleep(),
    )
    s = ResilientRuntimeRedisClient(
        StandaloneRuntimeRedisClient(inner),
        policy=RetryPolicy(max_attempts=3, base_delay_s=0),
        sleep=_NoSleep(),
    )
    key = f"t:rt:{op}"

    async def seed():
        if op == "hgetall":
            await clean.hset(key, "f", b"v", ttl_s=60)
        else:
            await clean.sadd(key, "m1", "m2", ttl_s=60)

    asyncio.run(asyncio.wait_for(seed(), timeout=30))

    async def attempt():
        if op == "hgetall":
            return await s.hgetall(key)
        return await s.srem(key, "m1")

    result = asyncio.run(asyncio.wait_for(attempt(), timeout=30))
    assert inner.injected == 2, f"{op}：两次瞬断都应被注入，实得 {inner.injected}"
    assert inner.calls == 3, f"{op}：两次瞬断后第三次应成功，实得 {inner.calls} 次调用"
    if op == "hgetall":
        assert result == {"f": b"v"}
    else:
        assert result == 1


class _NoSleep:
    async def __call__(self, _delay):
        return None


# ------------------------------------------------------------------- 经韧性装饰器的 eval 成功路径

def test_decorator_eval_forwards_script_args() -> None:
    """§4.2.1 生产装配一律裹韧性装饰器：装饰器的 `eval` 成功路径须原样转发脚本参数
    `*args`——丢掉参数时 `ARGV[1]` 为空，脚本返回值静默变 None。
    """
    s = ResilientRuntimeRedisClient(
        StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis())
    )

    async def run():
        return await s.eval("return ARGV[1]", ["t:ev"], "hello")

    value = asyncio.run(asyncio.wait_for(run(), timeout=30))
    assert value == b"hello", f"经装饰器的 eval 带参成功路径须返回脚本原值，实得 {value!r}"


# ------------------------------------------------------------------- ttl_s=1 边界

def test_ttl_one_second_is_accepted() -> None:
    """判据十六（边界 1）：`ttl_s=1` 合法——非正校验的下限只到 0。"""
    s = _standalone()

    async def run():
        await s.hset("t:t1", "f", b"v", ttl_s=1)
        return await s._client.ttl("t:t1")

    ttl = asyncio.run(run())
    assert 0 < ttl <= 1, f"ttl_s=1 须被接受且过期为 1 秒，实得 {ttl}"


# ------------------------------------------------------------------- 实现层命令面闭集

def test_implementation_public_surface_is_closed_set() -> None:
    """§2.2 显式排除单独设过期等：单机实现（集群继承）的公开方法面恰为端口的 20 项——
    实现上长出公开 `expire` 即破坏命令面闭集，端口不变也须被看见。
    """
    for cls in (StandaloneRuntimeRedisClient, ClusterRuntimeRedisClient):
        impl_public: set[str] = set()
        for klass in cls.__mro__:
            if klass in (object, RuntimeRedisClient):
                continue
            impl_public.update(
                name for name, obj in vars(klass).items()
                if not name.startswith("_") and callable(obj)
            )
        port_public = {
            name for name, obj in vars(RuntimeRedisClient).items()
            if not name.startswith("_") and callable(obj)
        }
        extra = sorted(impl_public - port_public)
        assert not extra, f"{cls.__name__} 多出端点外的公开方法（命令面开集）：{extra}"


# ------------------------------------------------------------------- 配置默认值与换算

def test_standalone_config_defaults_and_timeout_conversion() -> None:
    """§2.3.2/§6.2：单机缺省 host/port/timeout-ms 与毫秒→秒换算（除数 1000）。"""
    from agent_runtime.adapters.outbound.cache_redis.factory import (
        CacheConfig,
        StandaloneConfig,
        build_cache_store,
    )

    cfg = StandaloneConfig()
    assert cfg.host == "localhost", f"缺省 host 应为 localhost，实得 {cfg.host}"
    assert cfg.port == 6379, f"缺省 port 应为 6379，实得 {cfg.port}"
    assert cfg.timeout_ms == 3000, f"缺省 timeout_ms 应为 3000，实得 {cfg.timeout_ms}"

    store = build_cache_store(
        CacheConfig(standalone=StandaloneConfig(host="127.0.0.1", port=6399, timeout_ms=2500))
    )
    inner = store._delegate._client
    got = inner.connection_pool.connection_kwargs.get("socket_timeout")
    assert got == 2.5, f"timeout_ms=2500 换算成秒应为 2.5，实得 {got}"


def test_cluster_and_retry_policy_defaults() -> None:
    """§2.3.2/§6.2：集群缺省 timeout-ms=3000；重试策略缺省 max_attempts=1、
    base_delay_s=0.05、max_delay_s=1.0。
    """
    from agent_runtime.adapters.outbound.cache_redis.factory import ClusterConfig

    assert ClusterConfig().timeout_ms == 3000, "集群缺省 timeout_ms 应为 3000"
    p = RetryPolicy()
    assert p.max_attempts == 1, f"默认重试次数应为 1，实得 {p.max_attempts}"
    assert p.base_delay_s == 0.05, f"默认退避基数应为 0.05，实得 {p.base_delay_s}"
    assert p.max_delay_s == 1.0, f"默认退避上限应为 1.0，实得 {p.max_delay_s}"


# ------------------------------------------------------------------- 集成方封装原样返回

def test_customer_returns_component_values_verbatim() -> None:
    """§3.3：封装层返回值原样返回、不做归一（类型兜底在韧性层，不在封装层）。

    组件返回 `"5"`（str）、`True`（bool 当 int 用）、**同一字典对象**时，
    封装层必须原样出来——`int()`/`bool()`/重建字典的归一都是改型。
    """
    d = {"f": b"v"}

    class _RawReturning:
        async def hincrby(self, key, field, delta, *, ttl_s):
            return "5"

        async def hset(self, key, field, value, *, ttl_s):
            return True

        async def sismember(self, key, member):
            return 1

        async def hgetall(self, key):
            return d

    s = CustomerRuntimeRedisClient(_RawReturning())

    async def run():
        inc = await s.hincrby("k", "f", 1, ttl_s=60)
        created = await s.hset("k", "f", b"v", ttl_s=60)
        member = await s.sismember("sk", "m")
        allf = await s.hgetall("k")
        return inc, created, member, allf

    inc, created, member, allf = asyncio.run(run())
    assert inc == "5" and isinstance(inc, str), f"hincrby 须原样返回组件的 '5'，实得 {inc!r}"
    assert created is True, f"hset 须原样返回组件的 True，实得 {created!r}（{type(created).__name__}）"
    assert member == 1 and not isinstance(member, bool), f"sismember 须原样返回组件的 1，实得 {member!r}"
    assert allf is d, "hgetall 须原样返回组件的同一字典对象，不重建"
