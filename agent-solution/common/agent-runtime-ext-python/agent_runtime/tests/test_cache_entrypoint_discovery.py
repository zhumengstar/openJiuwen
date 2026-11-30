# coding: utf-8
# 判据读发现器内部接缝（`_raw_entry_points`）验发现路径：形状判据必须读内部，按惯例在文件头禁用。
# pylint: disable=protected-access

"""FEAT-003-STRUCT 入口点发现的装配边界判据（Feat-Func-003b §12.1 判据十四/十八）。

发现经发现器接缝 `_raw_entry_points` 构造，不真装插件包（入口点发现是进程全局的，
真装会让之后所有真实装配类测试的第二档被接管）。
"""
from __future__ import annotations

import logging

import pytest

pytest.importorskip("redis")
fakeredis = pytest.importorskip("fakeredis")
import fakeredis.aioredis  # noqa: E402

from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore
from agent_runtime.adapters.outbound.cache_redis.factory import CacheConfig, build_cache_store
from agent_runtime.adapters.outbound.cache_redis.resilient import ResilientRuntimeRedisClient
from agent_runtime.bootstrap.cache_wiring import (
    build_a2a_stores_with_init,
    build_cache_if_configured,
    cache_section_configured,
)
from agent_runtime.bootstrap.config.loader import ConfigSource, SourceKind
from agent_runtime.bootstrap.discovery import ExtensionDiscoverer
from agent_runtime.bootstrap.errors import ExtensionLoadError
from agent_runtime.ports.cache import RuntimeRedisClient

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


def _sources(tmp_path, text: str):
    path = tmp_path / "runtime.yaml"
    path.write_text(text, encoding="utf-8")
    return (ConfigSource(kind=SourceKind.FILE, location=str(path)),)


class _RawEntry:
    """发现器接缝认的最小原始入口点：`name` + `load`（`priority` 为空取默认；
    `value` 为来源标识，同名同优先级条目的确定性排序键）。"""

    def __init__(self, name: str, load, value: str = "", priority=None) -> None:
        self.name = name
        self.load = load
        self.value = value
        self.priority = priority


class _FakeStore:
    """最小存储实现：装配层只做发现/采用，不校验命令面（校验在组合根的 `require`）。"""

    def __init__(self, tag: str = "") -> None:
        self.tag = tag
        self.written: list = []

    async def set(self, key, value, *, ttl_s):
        self.written.append((key, value, ttl_s))

    async def get(self, key):
        return self.written[-1][1] if self.written else None


def _patch_discovery(monkeypatch, entries: list[_RawEntry]) -> list:
    """把发现接缝替换为给定条目，返回每份条目的加载记录。"""
    loaded: list = []

    def _raw_entry_points(self, group: str) -> list:
        assert group == "openjiuwen.agent_runtime.redis_client"
        return entries

    for entry in entries:
        _orig = entry.load

        def _recording(*a, _entry=entry, _orig=_orig, **kw):
            loaded.append(_entry.name)
            return _orig(*a, **kw)

        entry.load = _recording
    monkeypatch.setattr(ExtensionDiscoverer, "_raw_entry_points", _raw_entry_points)
    return loaded


# ------------------------------------------------------------------- 采用顺序

def test_discovery_replaces_default_impl(tmp_path, monkeypatch, caplog) -> None:
    """判据十四：发现一个插件即直接采用（不裹韧性），TaskStore 与缓存共用它，日志列出实现名。"""
    plugin = _FakeStore("plugin")
    loaded = _patch_discovery(monkeypatch, [_RawEntry("aaa-first", lambda: plugin)])
    with caplog.at_level(logging.INFO):
        store, cache, _ = build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))
    assert loaded == ["aaa-first"]
    assert cache is plugin, "插件不被韧性层代包（DFX 由插件自己负责）"
    assert not isinstance(cache, ResilientRuntimeRedisClient)
    assert isinstance(store, RedisTaskStore)
    assert "aaa-first" in caplog.text, "启动日志须列出发现的实现名"


def test_injection_beats_discovery(tmp_path, monkeypatch) -> None:
    """判据十四：宿主注入的 `store` 优先于入口点发现；插件加载入口不被触碰。"""
    injected, plugin = _FakeStore(), _FakeStore()
    loaded = _patch_discovery(monkeypatch, [_RawEntry("aaa-first", lambda: plugin)])
    store, cache, _ = build_a2a_stores_with_init(
        _sources(tmp_path, _MIDDLEWARE), store=injected
    )
    assert cache is injected and loaded == []


def test_direct_build_cache_store_path_does_not_discover(tmp_path, monkeypatch) -> None:
    """判据十八（四）：直接 `build_cache_store(client=…)` 的路径不发现——显式构造的客户端不被插件顶替。"""
    plugin = _FakeStore()
    loaded = _patch_discovery(monkeypatch, [_RawEntry("aaa-first", lambda: plugin)])
    result = build_cache_store(CacheConfig(), client=fakeredis.aioredis.FakeRedis())
    assert loaded == [], "工厂直建路径不经装配层，不得发现"
    assert not isinstance(result, _FakeStore)


def test_store_skips_endpoint_resolution(tmp_path, monkeypatch) -> None:
    """判据十八（四）：宿主注入 `store` 时不解析 `redis.<ref>` 端点——绑定期校验也不发生
    （`nodes` 写成字符串本应报错，注入路径必须不报）。
    """
    bad = _MIDDLEWARE.replace("type: standalone", "type: cluster").replace(
        "host: 127.0.0.1", "nodes: 127.0.0.1:6379"
    )
    store = _FakeStore()
    assert cache_section_configured(_sources(tmp_path, bad)) is True
    result = build_cache_if_configured(_sources(tmp_path, bad), store=store)
    assert result is store
    # 对照：不注入时同一配置在端点解析处必须失败（证明上面确实跳过了解析）
    with pytest.raises(ValueError):
        build_cache_if_configured(_sources(tmp_path, bad))


def test_empty_middleware_section_does_not_discover(tmp_path, monkeypatch) -> None:
    """判据十八（二）：段写成空值、没有子项时视同未配置——不发现、不采用插件、无日志。"""
    monkeypatch.delenv("REDIS_HOST", raising=False)
    plugin = _FakeStore()
    loaded = _patch_discovery(monkeypatch, [_RawEntry("aaa-first", lambda: plugin)])
    store, cache, hook = build_a2a_stores_with_init(
        _sources(tmp_path, "openjiuwen:\n  service:\n    middleware: {}\n")
    )
    assert (store, cache, hook) == (None, None, None)
    assert loaded == []


# ------------------------------------------------------------------- 失败形态

def test_discovered_impl_load_failure_fails_startup_with_identifier(tmp_path, monkeypatch) -> None:
    """判据十八（六）：发现到的实现加载抛出 → 启动失败，信息带原因与实现标识；不回退默认。

    原因以插件异常的类型名给出，正文不转发：正文是第三方文字，可能含任意写法的口令（详设 §8）。
    """
    _patch_discovery(
        monkeypatch, [_RawEntry("bad-plugin", lambda: (_ for _ in ()).throw(RuntimeError("boom")))]
    )
    with pytest.raises(ExtensionLoadError) as exc:
        build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))
    assert "bad-plugin" in str(exc.value) and "RuntimeError" in str(exc.value)
    assert "boom" not in str(exc.value), "插件异常正文不转发"


def test_discovered_impl_empty_result_fails_startup(tmp_path, monkeypatch) -> None:
    """判据十八（六）：入口点解析到空值 → 启动失败、信息带实现标识；不回退默认。"""
    _patch_discovery(monkeypatch, [_RawEntry("empty-plugin", lambda: None)])
    with pytest.raises(ValueError) as exc:
        build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))
    assert "empty-plugin" in str(exc.value)


def test_entry_point_as_function_or_class_with_ctor_fails_startup(tmp_path, monkeypatch) -> None:
    """判据十八（六）：入口点指向函数、需构造参数的类 → 启动失败且信息带实现标识。

    无构造参数的类不属失败形态——加载器把类实例化后就是可用对象（设计 §12.2
    「类被采用」），单独一条正面判据见下。
    """

    def _a_function():
        return None

    class _NeedsArgs:
        def __init__(self, required) -> None:  # noqa: ANN001
            pass

    for name, payload in (
        ("fn-entry", lambda: _a_function),  # 入口点指向函数：loader 原样透传
        ("ctor-entry", lambda: _NeedsArgs),  # 需构造参数的类：实例化即失败
    ):
        _patch_discovery(monkeypatch, [_RawEntry(name, payload)])
        with pytest.raises((ValueError, ExtensionLoadError)) as exc:
            build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))
        assert name in str(exc.value), f"{name}：启动失败信息须带实现标识：{exc.value}"


def test_entry_point_as_plain_class_is_adopted(tmp_path, monkeypatch) -> None:
    """判据十八（六）正面：无构造参数的类被加载器实例化后采用（设计 §12.2「类被采用」）。"""

    class _Ready:
        async def set(self, key, value, *, ttl_s):
            pass

        async def get(self, key):
            return None

    _patch_discovery(monkeypatch, [_RawEntry("ready-class", lambda: _Ready)])
    _, cache, _ = build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))
    assert isinstance(cache, _Ready), "无参类应被实例化后采用"


def test_multiple_implementations_takes_first_by_name_and_warns(tmp_path, monkeypatch, caplog) -> None:
    """判据十八（五）：多个插件取名字排在最前者并告警、列出全部；不失败。"""
    first, other = _FakeStore(), _FakeStore()
    loaded = _patch_discovery(
        monkeypatch,
        [_RawEntry("zzz-last", lambda: other), _RawEntry("aaa-first", lambda: first)],
    )
    with caplog.at_level(logging.WARNING):
        _, cache, _ = build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))
    assert cache is first
    assert loaded == ["aaa-first"], "只加载采用的那份，其余不加载"
    assert "aaa-first" in caplog.text and "zzz-last" in caplog.text, "告警须列出全部实现名"


def test_runtime_extensions_redis_client_impl_is_not_read(tmp_path, monkeypatch) -> None:
    """判据十八（七）：`runtime.extensions.redis_client.impl` 不读——按名配置指不到发现列表时
    也不报错（若读了它，这个配置会抛「未找到」）。
    """
    plugin = _FakeStore()
    text = _MIDDLEWARE + ("\n    extensions:\n"  # `openjiuwen.service` 直属（回环实测：`service.runtime.extensions`
        "      redis_client:\n"  # 缩进多一层绑定不上、判据恒真）
        "        impl: zzz-not-a-discovered-name\n"
    )
    _patch_discovery(monkeypatch, [_RawEntry("aaa-first", lambda: plugin)])
    _, cache, _ = build_a2a_stores_with_init(_sources(tmp_path, text))
    assert cache is plugin, "采用按发现列表（名字最前），不按配置指名"


# ------------------------------------------------------------------- 最小示例工程

def _example_plugin_module():
    """按文件位置加载示例工程的包并返回其模块（不真装包，也不改导入路径）。"""
    import importlib.util
    from pathlib import Path

    # 示例工程在子树内：`common/agent-runtime-ext-python/examples/redis-storage-plugin/`
    example_dir = Path(__file__).resolve().parents[2] / "examples" / "redis-storage-plugin"
    pkg = example_dir / "redis_storage_plugin"
    spec = importlib.util.spec_from_file_location(
        "redis_storage_plugin", pkg / "__init__.py", submodule_search_locations=[str(pkg)]
    )
    assert spec is not None and spec.loader is not None, f"示例包加载不了：{pkg}"
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return example_dir, mod


def test_example_plugin_assembles_and_runs(tmp_path, monkeypatch, caplog) -> None:
    """判据十四（示例可运行）：示例工程的入口点经发现器接缝提供 → 装配采用 → 一次读写成功；
    示例对 `eval` 显式抛不支持（接入指南「无法保证原子语义须显式声明不提供」的范例）。
    """
    import asyncio

    example_dir, mod = _example_plugin_module()
    assert (example_dir / "pyproject.toml").exists()
    assert (example_dir / "README.md").exists()

    client = fakeredis.aioredis.FakeRedis()

    def _build_client(host, port):  # 模块级接缝：测试不连真存储
        return client

    monkeypatch.setattr(mod, "_build_client", _build_client)
    loaded = _patch_discovery(
        monkeypatch,
        [_RawEntry("example_redis_storage", lambda: mod.ExampleRedisStorage())],
    )
    with caplog.at_level(logging.INFO):
        _, cache, _ = build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))

    assert loaded == ["example_redis_storage"]
    assert isinstance(cache, mod.ExampleRedisStorage)
    assert isinstance(cache, RuntimeRedisClient)

    async def run():
        await cache.set("t:example", b"v", ttl_s=60)
        value = await cache.get("t:example")
        try:
            await cache.eval("return 1", ["t:example"])
            return value, "eval-accepted"
        except NotImplementedError:
            return value, "eval-rejected"

    value, eval_verdict = asyncio.run(run())
    assert value == b"v", "示例实现被采用后读写成功"
    assert eval_verdict == "eval-rejected", "示例对 eval 显式声明不提供（信息含命令名）"
    assert "example_redis_storage" in caplog.text


def test_discovery_resolves_once_per_build(tmp_path, monkeypatch) -> None:
    """判据十八（一）「组合根解析一次」：`build_a2a_stores_with_init` 内发现只发生一次
    （再解析一次会重复加载/实例化客户插件）。
    """
    plugin = _FakeStore("plugin")
    _patch_discovery(monkeypatch, [_RawEntry("aaa-first", lambda: plugin)])
    calls = {"n": 0}
    orig = ExtensionDiscoverer._raw_entry_points

    def counting(self, group):
        calls["n"] += 1
        return orig(self, group)

    monkeypatch.setattr(ExtensionDiscoverer, "_raw_entry_points", counting)
    store, cache, _ = build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))
    assert cache is plugin
    assert calls["n"] == 1, f"发现须恰解析一次，实得 {calls['n']} 次"


def test_cache_redis_adapters_do_not_import_bootstrap() -> None:
    """判据十八（装配边界）：`cache_redis` 适配件不 import 组合根（`bootstrap`）——
    发现只发生在装配层，适配件反向 import 会把分层拧反。
    """
    import ast
    from pathlib import Path

    root = Path(__file__).resolve().parents[1] / "adapters" / "outbound" / "cache_redis"
    offenders: list[str] = []
    scanned = 0
    for path in sorted(root.rglob("*.py")):
        scanned += 1
        tree = ast.parse(path.read_text(encoding="utf-8"))
        for node in ast.walk(tree):
            if isinstance(node, ast.ImportFrom) and node.module:
                # `from agent_runtime import bootstrap` 导入的是子包本身，导入名拼回限定名一并判
                targets = (node.module, *(f"{node.module}.{a.name}" for a in node.names))
            elif isinstance(node, ast.Import):
                # `import agent_runtime.bootstrap` 一类写法同样把分层拧反
                targets = tuple(a.name for a in node.names)
            else:
                continue
            for target in targets:
                top, _, rest = target.partition(".")
                if top == "agent_runtime" and rest.split(".")[0] == "bootstrap":
                    offenders.append(f"{path.name}: {target}")
    assert scanned >= 4, f"扫描面异常（分母 {scanned}）"
    assert not offenders, f"适配件 import 了组合根：{offenders}"


def test_store_injection_logs_adoption(tmp_path, caplog) -> None:
    """§9.1：宿主注入 `store` 经 `build_a2a_stores_with_init` 采用时记「采用」日志
    （与 `build_cache_if_configured(store=…)` 同口径；只含实现类型，不含连接参数）。
    """
    injected = _FakeStore("injected")
    with caplog.at_level(logging.INFO):
        build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE), store=injected)
    assert any(
        "采用宿主注入的存储实现" in r.getMessage() and "_FakeStore" in r.getMessage()
        for r in caplog.records
    ), "store 注入路径缺「采用」日志（设计 §9.1 点名的载体之一）"


def test_same_name_entries_adoption_is_deterministic(tmp_path, monkeypatch) -> None:
    """同名同优先级的两个入口点：谁被采用不随安装顺序变化——按来源标识（`value`）
    确定性排序，两种发现顺序下都采用来源排最前的一份。
    """
    first, other = _FakeStore("a"), _FakeStore("b")
    entry_a = _RawEntry("same", lambda: first, value="a_plugin.impl")
    entry_b = _RawEntry("same", lambda: other, value="b_plugin.impl")

    for entries in ([entry_a, entry_b], [entry_b, entry_a]):
        _patch_discovery(monkeypatch, list(entries))
        _, cache, _ = build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))
        assert cache is first, "同名条目须按来源标识确定性取 a_plugin.impl，不随发现顺序"


# ── 取过期时间不重绑整段端点（第 19 轮，全量镜像严重一） ──────────────────────

_BAD_ENDPOINT = _MIDDLEWARE.replace("type: standalone", "type: cluster").replace(
    "host: 127.0.0.1", "nodes: 127.0.0.1:6379"
)


def test_a_plugin_store_assembles_when_the_endpoint_is_malformed(tmp_path, monkeypatch) -> None:
    """采用插件时端点写错（集群节点写成字符串）照样装配成功：端点参数对插件无意义（003b §4.1.1），
    取过期时间这一路不许把它重新绑一遍再校验。过期时间仍取配置里的缺省。

    此前 `build_task_store_ttl` 经 `_middleware(sources)` 重绑整段端点，无关的端点错误会让客户存储装配失败
    （全量镜像检视 2026-10-28 实测）。
    """
    from agent_runtime.bootstrap.cache_wiring import build_task_store_ttl

    plugin = _FakeStore()
    _patch_discovery(monkeypatch, [_RawEntry("plug", lambda: plugin)])
    sources = _sources(tmp_path, _BAD_ENDPOINT)
    _store, cache, _init = build_a2a_stores_with_init(sources)
    assert cache is plugin, "采用插件时不该因端点写错而装配失败"
    assert build_task_store_ttl(sources).ttl_s == 604800, "过期时间取配置缺省"


def test_a_default_client_still_fails_on_a_malformed_endpoint(tmp_path, monkeypatch) -> None:
    """不采用插件（按配置建缺省客户端）时，同一份写错的端点仍然装配失败——端点校验只对用不上端点配置的路径免掉。"""
    _patch_discovery(monkeypatch, [])
    with pytest.raises(ValueError):
        build_a2a_stores_with_init(_sources(tmp_path, _BAD_ENDPOINT))


def test_reading_the_ttl_does_not_warn_about_unknown_keys(tmp_path, caplog) -> None:
    """合法配置下取过期时间不新增「未声明的键」这类告警（`_TtlSection` 与 `_Mw` 的键一一对应）。"""
    from agent_runtime.bootstrap.cache_wiring import build_task_store_ttl

    with caplog.at_level(logging.WARNING):
        ttl_value = build_task_store_ttl(_sources(tmp_path, _MIDDLEWARE))
    assert ttl_value.ttl_s == 604800
    noise = [r.getMessage() for r in caplog.records if "未声明" in r.getMessage()]
    assert noise == [], f"取过期时间不该报未声明的键：{noise}"


def test_the_ttl_falls_back_to_the_legacy_env(monkeypatch) -> None:
    """未给配置段、给了存量 `REDIS_HOST` 与 `REDIS_SESSION_TTL`：过期时间取存量值（K2，与改前同）。"""
    from agent_runtime.bootstrap.cache_wiring import build_task_store_ttl

    monkeypatch.setenv("REDIS_HOST", "127.0.0.1")
    monkeypatch.setenv("REDIS_SESSION_TTL", "180")
    assert build_task_store_ttl().ttl_s == 180


def test_the_ttl_defaults_when_nothing_is_configured(monkeypatch) -> None:
    """什么都没给：取缺省 604800（K3，与改前同）。"""
    from agent_runtime.bootstrap.cache_wiring import build_task_store_ttl

    for key in ("REDIS_HOST", "REDIS_PORT", "REDIS_DB", "REDIS_PASSWORD", "REDIS_SESSION_TTL"):
        monkeypatch.delenv(key, raising=False)
    assert build_task_store_ttl().ttl_s == 604800


# ── 取过期时间：其余键按原始值放行、选取按名字（第 20 轮） ────────────────────

_REDIS_BLOCK = ("      redis:\n        default:\n          type: standalone\n"
                "          host: 127.0.0.1\n          port: 6379\n")


def _with_middleware_key(key: str, value: str) -> str:
    """把 `middleware.<key>` 换成给定的值。

    `redis` 要替换**整段映射**而不是插一个同名键：插在后面时 YAML 取后一个，错误值会被后面的合法映射盖掉，
    那几格等于没测到（第 20 轮镜像评审建议一）。
    """
    if key == "redis":
        return _MIDDLEWARE.replace(_REDIS_BLOCK, f"      redis: {value}\n")
    return _MIDDLEWARE.replace("    middleware:\n      checkpointer:",
                               f"    middleware:\n      {key}: {value}\n      checkpointer:")


_BAD_CONTAINERS = [
    ("redis-string", "redis", '"oops"'),
    ("redis-list", "redis", "[1, 2]"),
    ("standalone-string", "standalone", '"oops"'),
    ("retry-number", "retry", "5"),
]


@pytest.mark.parametrize("key,value", [(k, v) for _, k, v in _BAD_CONTAINERS], ids=[i for i, _, _ in _BAD_CONTAINERS])
def test_a_plugin_store_assembles_when_a_container_is_not_a_mapping(tmp_path, monkeypatch, key, value) -> None:
    """`middleware.redis`/`standalone`/`retry` 写成非映射：采用插件时照样装配成功、过期时间取配置缺省。

    第 19 轮全量检视：`_TtlMw` 把这几项声明成 `dict`／`str` 时加载器仍会校验，容器写错照样让装配失败。
    """
    from agent_runtime.bootstrap.cache_wiring import build_task_store_ttl

    plugin = _FakeStore()
    _patch_discovery(monkeypatch, [_RawEntry("plug", lambda: plugin)])
    sources = _sources(tmp_path, _with_middleware_key(key, value))
    _store, cache, _init = build_a2a_stores_with_init(sources)
    assert cache is plugin
    assert build_task_store_ttl(sources).ttl_s == 604800


@pytest.mark.parametrize("key,value", [("standalone", '"oops"'), ("retry", "5")],
                         ids=["standalone-string", "retry-number"])
def test_a_default_client_still_fails_when_a_container_is_not_a_mapping(tmp_path, monkeypatch, key, value) -> None:
    """不采用插件时同样的写错仍然报错——放行只对用不上端点配置的路径。

    `redis` 段本身写错不在这一列：缺省客户端按 `middleware.redis.<ref>` 解析端点，写错时报的是端点解析错误，
    与本条判的 `standalone`／`retry` 容器形状不是同一处（第 20 轮镜像评审建议二）。
    """
    _patch_discovery(monkeypatch, [])
    with pytest.raises(ValueError):
        build_a2a_stores_with_init(_sources(tmp_path, _with_middleware_key(key, value)))


def test_multiple_plugins_pick_by_name_not_by_priority(monkeypatch) -> None:
    """多实现选取按名字取第一个，**不看优先级**（详设 003b §4.1.1、§12.1 判据十四）。

    `aaa` 的优先级 200 比 `zzz` 的 1 低，按优先级会取 `zzz`；按名字应取 `aaa`。真实入口点不带优先级，
    两者相同，故只有带优先级的替身能分辨（第 19 轮全量检视实测）。
    """
    from types import SimpleNamespace

    from agent_runtime.bootstrap import cache_wiring

    first, second = _FakeStore("aaa"), _FakeStore("zzz")

    def _discover(_self, _point):
        return [SimpleNamespace(name="aaa", priority=200, source="x", load=lambda: first),
                SimpleNamespace(name="zzz", priority=1, source="y", load=lambda: second)]

    from agent_runtime.bootstrap.registry import ExtensionRegistry

    monkeypatch.setattr(ExtensionRegistry, "discover", _discover)
    #: 选型后直接 `load(entry)`：替身按条目名给出实例（真实实现的 `loader` 在这里不需要）。
    monkeypatch.setattr(ExtensionRegistry, "load",
                        lambda _self, entry: {"aaa": first, "zzz": second}[entry.name])
    assert cache_wiring._discover_customer_redis_client() is first


def test_same_name_plugins_pick_by_source_through_the_real_registry(tmp_path, monkeypatch) -> None:
    """同名条目经**真实注册表**与完整装配入口也按来源标识取第一个、不看优先级（第 23 轮镜像检视的复现）。

    只换最底层的入口点枚举接缝，发现、排序、加载都走真实实现：来源 `a_plugin.impl` 优先级 200、
    `b_plugin.impl` 优先级 1，按优先级会采用 b，按详设「同名时再按来源标识排」应采用 a。
    """
    a_store, b_store = _FakeStore("a-source"), _FakeStore("b-source")
    first = _RawEntry("same", lambda: a_store, value="a_plugin.impl", priority=200)
    second = _RawEntry("same", lambda: b_store, value="b_plugin.impl", priority=1)
    loaded = _patch_discovery(monkeypatch, [second, first])
    _, cache, _ = build_a2a_stores_with_init(_sources(tmp_path, _MIDDLEWARE))
    assert cache is a_store, f"同名时应按来源标识采用 a-source，实得 {getattr(cache, 'tag', cache)}"
    assert loaded == ["same"], f"只加载选中的那一条，实得 {loaded}"


def test_same_name_plugins_pick_by_source_not_by_priority(monkeypatch) -> None:
    """同名条目按来源标识取第一个，**不看优先级**：`load` 直接加载排好的那一条，不再回 `resolve`
    （后者经 `select` 在同名里又按优先级重选，第 21 轮镜像检视实测）。

    两个条目都叫 `dup`，来源 `aaa` 的优先级 200、来源 `zzz` 的 1：按优先级会取 `zzz`，按来源应取 `aaa`。
    """
    from types import SimpleNamespace

    from agent_runtime.bootstrap import cache_wiring
    from agent_runtime.bootstrap.registry import ExtensionRegistry

    first, second = _FakeStore("aaa"), _FakeStore("zzz")
    by_source = {"aaa": first, "zzz": second}

    def _discover(_self, _point):
        return [SimpleNamespace(name="dup", priority=200, source="aaa", load=lambda: first),
                SimpleNamespace(name="dup", priority=1, source="zzz", load=lambda: second)]

    monkeypatch.setattr(ExtensionRegistry, "discover", _discover)
    monkeypatch.setattr(ExtensionRegistry, "load", lambda _self, entry: by_source[entry.source])
    assert cache_wiring._discover_customer_redis_client() is first
