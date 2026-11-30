# coding: utf-8

"""FEAT-003 独立检视（2026-10-26，镜像评审 ITER-4-SLIM）严重项的复现判据。

- 原子计数返回加完后的值，超过双精度能精确表示的范围也不失真（详设「原子地给 Hash 字段加 `delta`，
  返回加完后的值」；上游 `UnifiedJedisRuntimeRedisClient.hincrBy` 直接返回 `long`）；
- 写命令（结构化三项与既有 `set`／`setex`／`setnx`）的过期秒数只收 Redis 能表示的正整数，其余（小数、布尔、空值、
  空串、列表、超过上限的整数）一律 `ValueError`、不发往 Redis，也就不会写了值而过期没设上
  （详设「`ttl_s` 须为正整数……违反抛 `ValueError`，不发往 Redis」「通用写入必须带过期」）；
- 集群客户端在 redis-py 5.x 上把集群外层重试也清零（详设 §4.2.1「自建的单机与集群客户端都以重试次数为零构造」）。

单机、集群两个实现与示例插件同一口径；存储用 fakeredis，脚本按真实 Lua 语义执行。
"""
from __future__ import annotations

import asyncio
import gc
from typing import Any, Callable, cast

import fakeredis.aioredis
import pytest

from agent_runtime.adapters.outbound.cache_redis.cluster import ClusterRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient
from agent_runtime.tests.test_cache_entrypoint_discovery import _example_plugin_module

#: 双精度能精确表示的最大连续整数是 2**53；再加 1 若经双精度转换，读回仍是 2**53。
_BEYOND_DOUBLE = 2 ** 53

_IMPLS = ("cluster", "example", "standalone")


def _client(impl: str, raw, monkeypatch):
    """三种实现之一，底层客户端都是给定的 fakeredis。"""
    if impl == "standalone":
        return StandaloneRuntimeRedisClient(raw)
    if impl == "cluster":
        return ClusterRuntimeRedisClient(raw)
    _, mod = _example_plugin_module()

    def _build_client(host, port):  # 模块级接缝：测试不连真存储
        return raw

    monkeypatch.setattr(mod, "_build_client", _build_client)
    return mod.ExampleRedisStorage()


@pytest.mark.parametrize("impl", _IMPLS)
def test_hincrby_returns_the_exact_value_beyond_double_precision(impl: str, monkeypatch) -> None:
    raw = fakeredis.aioredis.FakeRedis()
    client = _client(impl, raw, monkeypatch)

    async def run():
        await raw.hset("t:n", "f", str(_BEYOND_DOUBLE))
        got = await client.hincrby("t:n", "f", 1, ttl_s=120)
        stored = await raw.hget("t:n", "f")
        return got, stored

    got, stored = asyncio.run(run())
    assert stored == str(_BEYOND_DOUBLE + 1).encode(), f"存储里的值本身就该是加完的：{stored!r}"
    assert got == _BEYOND_DOUBLE + 1, f"返回值要与存储里的值一致，实得 {got}"


#: 2**53 + 1：比上限（2 的 53 次方秒）多 1；更大的值（如 2**63）在 Redis 侧报「value is not an integer or out of range」。
_BAD_TTLS: list[Any] = [1.5, True, None, "", [], 2 ** 53 + 1]
_WRITES = {
    "hset": lambda c, ttl: c.hset("t:k", "f", b"v", ttl_s=ttl),
    "sadd": lambda c, ttl: c.sadd("t:k", "m", ttl_s=ttl),
    "hincrby": lambda c, ttl: c.hincrby("t:k", "f", 1, ttl_s=ttl),
    "set": lambda c, ttl: c.set("t:k", b"v", ttl_s=ttl),
    "setex": lambda c, ttl: c.setex("t:k", ttl, b"v"),
    "setnx": lambda c, ttl: c.setnx("t:k", b"v", ttl_s=ttl),
}


@pytest.mark.parametrize("impl", _IMPLS)
@pytest.mark.parametrize("command", sorted(_WRITES))
@pytest.mark.parametrize("ttl", _BAD_TTLS, ids=[repr(t) for t in _BAD_TTLS])
def test_structured_write_rejects_a_non_integer_ttl_before_writing(
    impl: str, command: str, ttl: object, monkeypatch
) -> None:
    raw = fakeredis.aioredis.FakeRedis()
    client = _client(impl, raw, monkeypatch)

    async def run():
        with pytest.raises(ValueError, match="ttl_s"):
            await _WRITES[command](client, ttl)
        return await raw.exists("t:k")

    assert asyncio.run(run()) == 0, "过期秒数不合法时一个字节都不该写进去（否则留下永不过期的键）"


# —— 客户存储实现装配失败：原因与实现标识记错误级日志、启动失败；口令不进日志与异常 ——

#: 复现用的模拟凭据：插件构造时把连接参数原文放进异常信息（真实插件常这么报错），常见写法各一
#: （连接串、键值、JSON 字段、字典表示、带引号含空格的值、令牌）。
_LEAKS = {
    "constructor-raises": "redis://:REVIEW_SECRET@cache.invalid:6379/0",
    "key-value": "password=REVIEW_SECRET host=cache.invalid",  # NOSONAR(S2068)
    "json-password": '{"password": "REVIEW_SECRET", "code": "AUTH_FAILED"}',
    "dict-token": "{'token': 'REVIEW_SECRET'}",
    "quoted-with-spaces": "password='two word REVIEW_SECRET'",
    "bearer": "Authorization: Bearer REVIEW_SECRET",
    "prefixed-keys": "connect failed: {'encrypted_password': 'REVIEW_SECRET', 'access_token': 'REVIEW_SECRET'}",
    "env-style": "REDIS_PASSWORD=REVIEW_SECRET",  # NOSONAR(S2068)
    "basic": "Authorization: Basic REVIEW_SECRET",
    #: 检视 2026-10-27 的两种写法：自然语言里的口令、嵌套的凭据对象。正文是第三方文字，写法穷举不尽，
    #: 装配层只带异常类型、不转发正文。
    "free-text": "authentication failed with password REVIEW_SECRET",
    "nested-credentials": '{"redis_credentials": {"password": "REVIEW_SECRET"}}',
}


def _broken(detail: str) -> type:
    class _Broken:
        """构造时按连接参数去连、连不上即抛，信息里带着参数原文。"""

        def __init__(self) -> None:
            self.detail = detail
            raise RuntimeError(f"连接存储失败：{self.detail}")

    return _Broken


_LOADS: "dict[str, Callable[[], Any]]" = {
    **{name: cast("Callable[[], Any]", lambda d=detail: _broken(d)) for name, detail in _LEAKS.items()},
    "returns-none": lambda: cast("Callable[[], Any]", lambda: None),
}


def _assemble_with(monkeypatch, tmp_path, load):
    from agent_runtime.bootstrap.cache_wiring import build_a2a_stores_with_init
    from agent_runtime.tests.test_cache_entrypoint_discovery import (
        _MIDDLEWARE,
        _patch_discovery,
        _RawEntry,
        _sources,
    )

    _patch_discovery(monkeypatch, [_RawEntry("review-plugin", load)])
    return build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))


@pytest.mark.parametrize("load", list(_LOADS.values()), ids=list(_LOADS))
def test_a_failing_customer_store_logs_an_error_and_fails_without_leaking(monkeypatch, tmp_path, caplog, load) -> None:
    import logging

    with caplog.at_level(logging.INFO), pytest.raises(Exception) as exc_info:
        _assemble_with(monkeypatch, tmp_path, load)
    errors = [r for r in caplog.records if r.levelno >= logging.ERROR]
    assert errors, "客户存储实现装配失败要有一条错误级日志"
    assert any("review-plugin" in r.getMessage() for r in errors), "错误日志要带实现标识"
    chain: list[str] = []
    exc: BaseException | None = exc_info.value
    while exc is not None:
        chain.append(f"{type(exc).__name__}: {exc}")
        exc = exc.__cause__ or exc.__context__
    text = "\n".join(chain) + "\n" + "\n".join(r.getMessage() for r in caplog.records)
    assert "REVIEW_SECRET" not in text, f"口令不得出现在异常（含原因链）与日志里：{text[:400]}"
    assert "review-plugin" in str(exc_info.value), "异常信息要带实现标识"


_TTL_WRITE_COMMANDS = ("hset", "sadd", "hincrby", "set", "setex", "setnx")


async def _write_with_ttl(client, command: str, key: str, ttl_s: int) -> None:
    if command == "hset":
        await client.hset(key, "f", b"v", ttl_s=ttl_s)
    elif command == "sadd":
        await client.sadd(key, "m", ttl_s=ttl_s)
    elif command == "hincrby":
        await client.hincrby(key, "n", 1, ttl_s=ttl_s)
    elif command == "set":
        await client.set(key, b"v", ttl_s=ttl_s)
    elif command == "setex":
        await client.setex(key, ttl_s, b"v")
    else:
        await client.setnx(key, b"v", ttl_s=ttl_s)


@pytest.mark.parametrize("impl", _IMPLS)
@pytest.mark.parametrize("command", _TTL_WRITE_COMMANDS)
def test_ttl_upper_bound_itself_is_accepted(command: str, impl: str, monkeypatch) -> None:
    """上限本身照收、多 1 即拒，**判的是存储里的结果**：上限取 2 的 53 次方秒，乘 1000 加当前毫秒时刻
    仍在 Redis 的 64 位范围内。六个写命令、三种实现逐个真写，再经底层客户端读回键与过期；
    多 1 的那次要先校验后转发，键一个字节都不该落进存储。

    镜像检视 2026-10-28：原判据只调私有的 `_require_positive_ttl`，不落存储；
    把 `set` 换成抛错的实现后它照样 PASS（`write_calls=0`）——期望值与被测对象同源，写路径坏了它看不出来。
    """
    raw = fakeredis.aioredis.FakeRedis()
    client = _client(impl, raw, monkeypatch)
    key = f"t:ttl:{impl}:{command}"
    rejected = f"{key}:rejected"

    async def run() -> tuple:
        await _write_with_ttl(client, command, key, _BEYOND_DOUBLE)
        exists = await raw.exists(key)
        ttl = await raw.ttl(key)
        with pytest.raises(ValueError, match="超出"):
            await _write_with_ttl(client, command, rejected, _BEYOND_DOUBLE + 1)
        return exists, ttl, await raw.exists(rejected)

    exists, ttl, rejected_exists = asyncio.run(run())
    assert exists == 1, f"{impl} 的 {command}：上限本身应照常写入存储"
    assert 0 < ttl <= _BEYOND_DOUBLE, f"{impl} 的 {command}：写入要带过期，实读 ttl={ttl}"
    assert rejected_exists == 0, f"{impl} 的 {command}：超上限的写入要先校验后转发，不该落进存储"


@pytest.mark.parametrize("command", ("set", "setex", "setnx"))
def test_customer_wrapper_validates_set_family_before_forwarding(command: str) -> None:
    """集成方封装层对既有三项写命令同样先校验后转发：过期秒数不合法时组件一次都没被调用。"""
    from agent_runtime.adapters.outbound.cache_redis.customer import CustomerRuntimeRedisClient

    calls: list = []

    class _Component:
        async def set(self, key, value, *, ttl_s):
            calls.append("set")

        async def setex(self, key, ttl_s, value):
            calls.append("setex")

        async def setnx(self, key, value, *, ttl_s):
            calls.append("setnx")
            return True

        async def delete_if_equals(self, key, expected):
            return False

    client = CustomerRuntimeRedisClient(_Component())
    with pytest.raises(ValueError, match="ttl_s"):
        asyncio.run(_WRITES[command](client, None))
    assert calls == [], f"不合法的过期秒数不得转发给组件：{calls}"


@pytest.mark.parametrize(("version", "legacy"), (("5.3.0", True), ("6.0.0", False), ("8.1.0", False)))
def test_cluster_client_zeroes_library_retries_on_both_redis_py_lines(monkeypatch, version: str, legacy: bool) -> None:
    """redis-py 5.x 的集群外层重试只看 `cluster_error_retry_attempts`（默认 3），6.0 起改看 `retry`：
    工厂在 5.x 上两者都清零，6 及以上只给 `retry`（再传那个废弃参数会告警）。
    """
    import redis
    import redis.asyncio.cluster as redis_cluster

    from agent_runtime.adapters.outbound.cache_redis.factory import (
        CacheConfig,
        ClusterConfig,
        build_cache_store,
    )

    seen: dict = {}

    def _capture(**kwargs):
        seen.update(kwargs)
        return object()

    monkeypatch.setattr(redis, "__version__", version)
    monkeypatch.setattr(redis_cluster, "RedisCluster", _capture)
    build_cache_store(CacheConfig(endpoint_type="cluster", cluster=ClusterConfig(nodes=["127.0.0.1:7000"])))
    assert seen["retry"].get_retries() == 0, "客户端库自带重试应为零"
    if legacy:
        assert seen.get("cluster_error_retry_attempts") == 0, f"5.x 上集群外层重试也要清零：{seen}"
    else:
        assert "cluster_error_retry_attempts" not in seen, f"6 及以上不传已废弃的参数：{sorted(seen)}"



def test_a_plugin_is_closed_when_the_task_store_assembly_after_it_fails(monkeypatch, tmp_path) -> None:
    """入口点发现的插件建好后，Task 存储装配失败（存量数据库档开启而类型非法）时插件当场收回，原错误照旧抛出。

    镜像检视 2026-10-26 起各轮实测：插件的关闭计数为 0，连接池挂到进程退出。
    """
    from agent_runtime.bootstrap.cache_wiring import build_a2a_stores_with_init
    from agent_runtime.tests.test_cache_entrypoint_discovery import (
        _MIDDLEWARE,
        _patch_discovery,
        _RawEntry,
        _sources,
    )

    closed: list = []

    from agent_runtime.tests.doubles import ConformingCache

    class _Plugin(ConformingCache):
        async def aclose(self) -> None:
            closed.append(True)

    monkeypatch.setenv("RUNTIME_DB_ENABLED", "true")
    monkeypatch.setenv("RUNTIME_DB_TYPE", "nonsense")
    _patch_discovery(monkeypatch, [_RawEntry("leaky-plugin", lambda: _Plugin)])
    with pytest.raises(ValueError, match="nonsense"):
        build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))
    assert closed == [True], f"Task 存储装配失败后插件应被收回一次，实为 {len(closed)} 次"


def _leaky_plugin_assembly(monkeypatch, tmp_path, plugin_cls):  # noqa: ANN001, ANN202
    from agent_runtime.bootstrap.cache_wiring import build_a2a_stores_with_init
    from agent_runtime.tests.test_cache_entrypoint_discovery import (
        _MIDDLEWARE,
        _patch_discovery,
        _RawEntry,
        _sources,
    )

    monkeypatch.setenv("RUNTIME_DB_ENABLED", "true")
    monkeypatch.setenv("RUNTIME_DB_TYPE", "nonsense")
    _patch_discovery(monkeypatch, [_RawEntry("leaky-plugin", lambda: plugin_cls)])

    def _assemble(pending_closes=None):  # noqa: ANN001, ANN202
        extra = {} if pending_closes is None else {"pending_closes": pending_closes}
        return build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE), **extra)

    return _assemble


def test_the_plugin_is_closed_even_inside_a_running_event_loop(monkeypatch, tmp_path) -> None:
    """宿主在协程里调用装配时同样收回：不用挂起的关闭，Python 3.12 起在装配抛出之前就已关完（关闭任务立即开跑）；
    3.11 在宿主让出一次后关完。

    镜像检视 2026-10-27 实测：此前只交出一个排队的关闭任务，启动异常退出后任务被取消，资源仍未释放。
    """
    import sys

    from agent_runtime.tests.doubles import ConformingCache

    closed: list = []

    class _Plugin(ConformingCache):
        async def aclose(self) -> None:
            closed.append(True)

    assemble = _leaky_plugin_assembly(monkeypatch, tmp_path, _Plugin)

    async def _inside_loop() -> tuple:
        with pytest.raises(ValueError, match="nonsense"):
            assemble()
        at_return = list(closed)
        await asyncio.sleep(0)
        return at_return, list(closed)

    at_return, after_yield = asyncio.run(_inside_loop())
    assert after_yield == [True], "宿主让出后插件应已关完"
    if sys.version_info >= (3, 12):
        assert at_return == [True], "3.12 起关闭任务立即开跑，装配抛出时插件应已关完"


def test_a_pending_close_survives_gc_until_it_finishes(monkeypatch, tmp_path) -> None:
    """挂起中的关闭在 `gc.collect()` 之后仍关完：调用方经公开装配入口把待关集合交给 SDK，集合留强引用，
    回收不掉它，关完即从集合移出。

    镜像检视 2026-10-27 复现（`probe_lifecycle.py` 第一场景）：关闭还挂在插件自己的事件上时装配抛出，关闭任务没有
    别的引用，`gc.collect()` 即把它回收——插件一直没关完，循环的异常处理器收到「Task was destroyed but it is
    pending」。期望值手写：装配失败、`gc.collect()`、放行关闭事件、让出循环之后，关完一次、异常处理器零条消息、
    集合回空（第 13 轮：集合由调用方持有，基座不再持模块级集合）。

    插件只以弱引用持有：判据若强引用它，事件就经判据自己的引用链可达，挂起的关闭任务连带被保活——旧代码上
    这条也会绿（2026-10-27 实测）。任务活着才放行事件（同探针）；任务已被回收时无事可放行，两条断言自然转红。
    """
    from weakref import ref

    from agent_runtime.tests.doubles import ConformingCache

    refs: list = []
    state: dict = {"closed": 0}
    errors: list = []

    class _Plugin(ConformingCache):
        def __init__(self) -> None:
            super().__init__()
            self.gate = asyncio.Event()
            refs.append(ref(self))

        async def aclose(self) -> None:
            await self.gate.wait()
            state["closed"] += 1

    assemble = _leaky_plugin_assembly(monkeypatch, tmp_path, _Plugin)
    pending: set = set()

    async def _host() -> tuple:
        def _capture(_loop: Any, context: dict) -> None:
            errors.append(context.get("message"))

        asyncio.get_running_loop().set_exception_handler(_capture)
        with pytest.raises(ValueError, match="nonsense"):
            assemble(pending_closes=pending)
        held_at_raise = len(pending)
        await asyncio.sleep(0)
        gc.collect()
        alive = refs[0]()
        if alive is not None:
            alive.gate.set()
        for _ in range(3):
            await asyncio.sleep(0)
        return state["closed"], list(errors), alive is not None, held_at_raise, len(pending)

    closed, loop_errors, task_alive, held_at_raise, left_after = asyncio.run(_host())
    assert closed == 1, f"挂起中的关闭应在 gc 之后仍关完，实关 {closed} 次"
    assert loop_errors == [], f"循环异常处理器不该收到消息：{loop_errors}"
    assert task_alive, "关闭任务应由调用方集合留引用，插件不该在 gc 中析构"
    assert held_at_raise == 1, f"装配抛出时关闭任务应在调用方集合里，实为 {held_at_raise} 个"
    assert left_after == 0, f"关完后关闭任务应从集合移出，仍剩 {left_after} 个"


def test_close_now_warns_when_no_one_holds_the_pending_close(monkeypatch, tmp_path, caplog) -> None:
    """调用方不传待关集合、关闭又仍挂起时记一条告警：只记插件类型，不带插件异常正文（正文可能含口令）。

    第 13 轮：集合从基座移到调用方手里（基座不持模块级可变状态），漏传集合是调用方的错，基座只尽力关并提醒。
    期望值手写：装配抛出时恰有一条 `WARNING`、含插件类型名、不含插件异常正文。
    """
    import logging

    from agent_runtime.tests.doubles import ConformingCache

    state: dict = {"closed": 0}
    instances: list = []

    class _Plugin(ConformingCache):
        def __init__(self) -> None:
            super().__init__()
            self.gate = asyncio.Event()
            instances.append(self)

        async def aclose(self) -> None:
            await self.gate.wait()
            state["closed"] += 1
            raise RuntimeError("close failed: password=REVIEW_SECRET")  # NOSONAR(S2068)

    assemble = _leaky_plugin_assembly(monkeypatch, tmp_path, _Plugin)

    async def _host() -> None:
        with caplog.at_level(logging.WARNING):
            with pytest.raises(ValueError, match="nonsense"):
                assemble()
        instances[0].gate.set()
        for _ in range(3):
            await asyncio.sleep(0)

    asyncio.run(_host())
    warnings = [r.getMessage() for r in caplog.records if r.levelno == logging.WARNING]
    assert any("_Plugin" in message for message in warnings), f"要记一条带插件类型的告警：{warnings}"
    assert "REVIEW_SECRET" not in caplog.text, f"插件关闭异常的正文进了日志：{caplog.text[-300:]}"
    assert state["closed"] == 1, "放行后关闭仍要关完（尽力而为）"


@pytest.mark.parametrize("style", ["cancels-its-task", "signals-its-task-and-waits"])
def test_a_plugin_bound_to_the_hosts_loop_is_closed_once_the_host_yields(monkeypatch, tmp_path, style: str) -> None:
    """插件资源绑在宿主的事件循环上（构造时在那个循环上起了任务）：关闭只在宿主循环上做，宿主一拿回控制权就关完。

    两路检视 2026-10-27 复现：先在别的循环里关会把资源弄坏——取消写法抛「attached to a different loop」、通知写法之后
    再在宿主循环重试也报「await wasn't used with future」，插件一直开着。期望值手写：装配抛出后宿主让出几次，插件已关、
    后台任务已结束。
    """
    from agent_runtime.tests.doubles import ConformingCache

    built: list = []

    class _LoopBound(ConformingCache):
        def __init__(self) -> None:
            super().__init__()
            self.closed = False
            self.stop = asyncio.Event()
            self.task = asyncio.get_running_loop().create_task(self._serve())
            built.append(self)

        async def _serve(self) -> None:
            await self.stop.wait()

        async def aclose(self) -> None:
            if style == "cancels-its-task":
                self.task.cancel()
            else:
                self.stop.set()
            try:
                await self.task
            except asyncio.CancelledError:
                pass
            self.closed = True

    assemble = _leaky_plugin_assembly(monkeypatch, tmp_path, _LoopBound)

    async def _host() -> tuple:
        with pytest.raises(ValueError, match="nonsense"):
            assemble()
        for _ in range(5):
            await asyncio.sleep(0)
        return built[0].closed, built[0].task.done()

    assert asyncio.run(_host()) == (True, True), "绑在宿主循环上的插件在装配失败后没有关掉"


@pytest.mark.parametrize("inside_loop", [False, True], ids=["sync-host", "async-host"])
def test_a_cancelled_close_neither_masks_the_assembly_error_nor_leaks_its_text(monkeypatch, tmp_path, caplog,
                                                                               capsys, inside_loop: bool) -> None:
    """插件的 `aclose` 被取消（抛 `CancelledError`）：调用方拿到的仍是原装配错误，日志只记类型，正文不进日志也不进 stderr。

    镜像检视 2026-10-27 复现：同步装配时取消盖掉了原来的数据库类型错误；已有事件循环时工作线程把带正文的异常打到 stderr。
    """
    import logging

    from agent_runtime.tests.doubles import ConformingCache

    class _Plugin(ConformingCache):
        async def aclose(self) -> None:
            raise asyncio.CancelledError("SIMULATED_CLOSE_SECRET")

    assemble = _leaky_plugin_assembly(monkeypatch, tmp_path, _Plugin)

    async def _host() -> None:
        with pytest.raises(ValueError, match="nonsense"):
            assemble()
        await asyncio.sleep(0)

    with caplog.at_level(logging.DEBUG):
        if inside_loop:
            asyncio.run(_host())
        else:
            with pytest.raises(ValueError, match="nonsense"):
                assemble()
    out = capsys.readouterr()
    text = caplog.text + out.err + out.out + "".join(str(r.exc_info) for r in caplog.records if r.exc_info)
    assert "SIMULATED_CLOSE_SECRET" not in text, "被取消的关闭把正文带进了日志或 stderr"
    assert "CancelledError" in caplog.text, "收回出错应记下异常类型"


_MARKER = "example-close-text-that-must-not-be-logged"


async def _close_shape(shape: str, state: dict) -> None:
    """插件 `aclose` 的几种写法：照常关、当场抛、被取消、挂起后关或抛、等着被取消时在收尾里抛、留下一个被取消时抛的任务。"""
    if shape == "returns":
        state["closed"] = True
    elif shape == "raises":
        raise RuntimeError(_MARKER)
    elif shape == "cancelled":
        raise asyncio.CancelledError(_MARKER)
    elif shape == "suspends-then-returns":
        await asyncio.sleep(0)
        state["closed"] = True
    elif shape == "suspends-then-raises":
        await asyncio.sleep(0)
        raise RuntimeError(_MARKER)
    elif shape == "raises-when-cancelled":
        try:
            await asyncio.get_running_loop().create_future()
        finally:
            raise RuntimeError(_MARKER)
    elif shape == "leaves-a-task-raising-when-cancelled":
        async def _background() -> None:
            try:
                await asyncio.get_running_loop().create_future()
            finally:
                raise RuntimeError(_MARKER)

        state["task"] = asyncio.get_running_loop().create_task(_background())
        state["closed"] = True


_SHAPES = ("returns", "raises", "cancelled", "suspends-then-returns", "suspends-then-raises", "raises-when-cancelled",
           "leaves-a-task-raising-when-cancelled")
_HOSTS = ("sync", "async-host-keeps-running", "async-host-exits-at-once")


def _should_be_closed(shape: str, host: str) -> bool:
    """这一格是否应已关完：照常关与挂起后关在同步宿主与继续运行的宿主下关完；照常关在随即退出的宿主下也关完——
    关闭任务的第一步排在循环停下的回调之前，不用挂起的关闭在关停取消之前已跑完。"""
    if shape not in ("returns", "suspends-then-returns", "leaves-a-task-raising-when-cancelled"):
        return False
    return host != "async-host-exits-at-once" or shape == "returns"


@pytest.mark.parametrize("combo", [f"{shape}/{host}" for shape in _SHAPES for host in _HOSTS])
def test_closing_the_plugin_never_masks_the_error_or_leaks_its_text(monkeypatch, tmp_path, caplog, capsys,
                                                                     combo: str) -> None:
    """收回插件的全部组合：关闭写法 × 宿主形态。每一格调用方都拿到原装配错误，异常正文不进日志、不进 stderr。

    能关完的格要关完：照常关与挂起后关两种写法，在同步宿主与继续运行的宿主下都关完；照常关在随即退出的宿主下也关完
    （见 `_should_be_closed`）。随即退出的宿主下挂起中的关闭被循环取消，属详设 §13 登记的限制，只断言不泄露。
    同步宿主下等着被取消的关闭会一直等（插件自己的关闭不返回，上游 Java 的同步关闭同样会等），不在此列；插件留下的后台
    任务只在同步宿主下判（那时循环是收回这一步自起的），在宿主循环上的由宿主的异常处理器报告。
    """
    import logging

    from agent_runtime.tests.doubles import ConformingCache

    shape, host = combo.split("/")
    if host == "sync" and shape == "raises-when-cancelled":
        pytest.skip("同步宿主下关闭协程永不返回即一直等，与上游同步关闭一致")
    if host != "sync" and shape == "leaves-a-task-raising-when-cancelled":
        pytest.skip("插件留在宿主循环上的后台任务由宿主的异常处理器报告，不经收回这一步")
    state: dict = {"closed": False}

    class _Plugin(ConformingCache):
        async def aclose(self) -> None:
            await _close_shape(shape, state)

    assemble = _leaky_plugin_assembly(monkeypatch, tmp_path, _Plugin)

    async def _host(keep_running: bool) -> None:
        with pytest.raises(ValueError, match="nonsense"):
            assemble()
        if keep_running:
            for _ in range(5):
                await asyncio.sleep(0)

    with caplog.at_level(logging.DEBUG):
        if host == "sync":
            with pytest.raises(ValueError, match="nonsense"):
                assemble()
        else:
            asyncio.run(_host(keep_running=host == "async-host-keeps-running"))
    out = capsys.readouterr()
    text = caplog.text + out.err + out.out + "".join(str(r.exc_info) for r in caplog.records if r.exc_info)
    assert _MARKER not in text, f"{shape}/{host}：异常正文进了日志或 stderr"
    if _should_be_closed(shape, host):
        assert state["closed"], f"{combo}：插件应已关完"


def test_a_failing_close_does_not_log_the_plugins_exception_text(monkeypatch, tmp_path, caplog) -> None:
    """收回插件时 `aclose` 抛出：日志只记异常类型，不记正文与原因链（正文可能含口令，同装配失败的口径）。

    两路检视 2026-10-27 同指：此前以 `exc_info=True` 记录，插件异常正文进了宿主日志。
    """
    import logging

    from agent_runtime.tests.doubles import ConformingCache

    class _Plugin(ConformingCache):
        async def aclose(self) -> None:
            raise RuntimeError("close failed: password=REVIEW_SECRET")  # NOSONAR(S2068)

    assemble = _leaky_plugin_assembly(monkeypatch, tmp_path, _Plugin)
    with caplog.at_level(logging.DEBUG):
        with pytest.raises(ValueError, match="nonsense"):
            assemble()
    text = caplog.text + "".join(str(r.exc_info) for r in caplog.records if r.exc_info)
    assert "REVIEW_SECRET" not in text, f"插件关闭异常的正文进了日志：{text[-300:]}"
    assert any("RuntimeError" in r.getMessage() for r in caplog.records), "要记一条带异常类型的告警"


class _AsyncResource:
    """带 `aclose` 的资源：关闭先是挂在 `gate` 上（判挂起），放行后计数。"""

    def __init__(self) -> None:
        self.gate = asyncio.Event()
        self.closed = 0

    async def aclose(self) -> None:
        await self.gate.wait()
        self.closed += 1


def test_close_now_takes_a_resource_with_aclose_and_keeps_the_pending_task() -> None:
    """公开的 `close_now`（参考宿主与缓存装配共用）：`target` 是带 `aclose` 的资源；已有运行中的事件循环时，
    关闭交给那个循环并放进调用方给的集合——挂起中的关闭在 `gc.collect()` 之后仍在集合里、放行后关完即移出；
    没有事件循环时当场关完。期望值手写，只按行为判。

    资源只以弱引用经判据可见（在 `_host` 内创建后 `del` 掉局部名）：判据若留着强引用，任务就经资源的等待链
    连带被保活，旧代码上这条也会绿（2026-10-27 实测）。

    第 15 轮：`close_now` 不再收可调用对象（基座公开方法不含可调用对象参数，Func-000b §12.1 V4），
    关闭协程函数由宿主自己包成带 `aclose` 的对象。
    """
    from weakref import ref

    from agent_runtime.bootstrap.cache_wiring import close_now

    pending: set = set()
    held_after_gc: list = []
    closed: list = []
    refs: list = []

    async def _host() -> list:
        resource = _AsyncResource()
        resource_ref = ref(resource)
        refs.append(resource_ref)

        close_now(resource, keep=pending)
        await asyncio.sleep(0)  # 3.12 起关闭任务立即开跑，此时挂在 gate 上等不到放行
        del resource  # 关闭链此后只由任务与集合持有，gc 才分辨得出留不留引用
        gc.collect()
        held_after_gc.append(len(pending))
        alive = resource_ref()
        if alive is not None:
            alive.gate.set()
            closed.append("released")
        counts: list = []
        for _ in range(3):
            await asyncio.sleep(0)
            now = refs[0]()
            if now is not None:
                counts.append(now.closed)  #: 直接读资源自己的关闭计数
        return counts

    counts = asyncio.run(_host())
    assert closed == ["released"], "资源应在 gc.collect() 之后仍活着，能放行关闭"
    #: 直接看资源自己的关闭计数，而不是判据里另记的标记：标记只证明放行过，不证明 `aclose` 真的跑完。
    assert counts and max(counts) == 1, f"资源的 `aclose` 应恰好完成一次，实测 {counts}"
    assert held_after_gc == [1], f"gc 之后关闭任务应仍在调用方集合里，实为 {held_after_gc}"
    assert pending == set(), f"关完后关闭任务应从集合移出，仍剩 {len(pending)} 个"

    class _Immediate:
        def __init__(self) -> None:
            self.closed = 0

        async def aclose(self) -> None:
            self.closed += 1

    immediate = _Immediate()
    close_now(immediate)
    assert immediate.closed == 1, "没有事件循环时应当场关完"


def test_close_now_ignores_a_bare_coroutine_function() -> None:
    """`close_now` 收的是带 `aclose` 的资源，不是可调用对象：传零参关闭协程函数即无事可做，一次都不执行。

    Func-000b §12.1 V4「基座全部公开方法的签名中不含可调用对象参数」，附录 A 只对 lifespan 的
    init_hooks/shutdown_hooks 放行。镜像检视 2026-10-28 实测旧签名会直接把宿主回调跑掉。
    """
    from agent_runtime.bootstrap.cache_wiring import close_now

    called: list = []

    async def host_callback() -> None:
        called.append(True)

    close_now(host_callback)
    assert called == [], "可调用对象不该被 close_now 执行"


def test_a_failure_while_reading_the_runtime_db_section_still_closes_the_cache(monkeypatch, tmp_path) -> None:
    """建好缓存之后读 `runtime_db` 段失败：缓存照样收回（第 16 轮镜像检视的警告）。

    该处会再读一遍配置，读取或解析失败时若不收，插件与连接池就留在那儿；详设 §2.3.1 的
    「装配半途失败时同样关闭」对这条路径不成立。期望值手写：原错误照抛、插件恰被关一次。
    """
    from agent_runtime.bootstrap import cache_wiring
    from agent_runtime.tests.doubles import ConformingCache

    closed: list = []

    class _Plugin(ConformingCache):
        async def aclose(self) -> None:
            closed.append(True)

    assemble = _leaky_plugin_assembly(monkeypatch, tmp_path, _Plugin)

    def _boom(_sources):  # noqa: ANN001, ANN202
        raise ValueError("RUNTIME_DB_SECTION_BROKEN")

    monkeypatch.setattr(cache_wiring, "_runtime_db_section", _boom)
    with pytest.raises(ValueError, match="RUNTIME_DB_SECTION_BROKEN"):
        assemble()
    assert closed == [True], f"读段失败后缓存应被收回一次，实为 {len(closed)}"
