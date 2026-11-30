# coding: utf-8

"""存量 `.env` 的 `REDIS_*` 经环境桥落到状态缓存装配（Feat-Func-003b 附录 A 对外兼容行、§13）。

v0.1.1 按 `REDIS_HOST`／`REDIS_PORT`／`REDIS_DB`／`REDIS_PASSWORD` 连 Redis 建 Task 存储、按
`REDIS_SESSION_TTL` 定过期时间。升级方原样搬 `.env` 时这组变量要生效：配置来源里没有 `middleware`
段时按它们归一成扁平形态装配；配置来源给了该段就以配置为准，存量变量一项都不采用。

期望值手写：主机、端口、库号、口令、过期秒数都是本文件给的字面量。
"""
from __future__ import annotations

import logging
import secrets

import pytest

from agent_runtime.bootstrap import cache_wiring
from agent_runtime.bootstrap.cache_wiring import (
    build_a2a_stores_with_init,
    build_task_store_ttl,
    cache_section_configured,
)
from agent_runtime.bootstrap.config.loader import ConfigSource, SourceKind

_LEGACY_PASSWORD = secrets.token_hex(8)
_SPACED_PASSWORD = f"  {secrets.token_hex(4)} with spaces  "  # NOSONAR(S2068)

_LEGACY = ("REDIS_HOST", "REDIS_PORT", "REDIS_DB", "REDIS_PASSWORD", "REDIS_SESSION_TTL")

_MAPPING = """
openjiuwen:
  service:
    middleware:
      redis:
        default:
          type: standalone
          host: map.wins
          port: 6399
"""


@pytest.fixture
def legacy_env(monkeypatch: pytest.MonkeyPatch):
    """先清空五项存量变量，再按用例给值。"""
    for name in _LEGACY:
        monkeypatch.delenv(name, raising=False)

    def _set(**values: str) -> None:
        for name, value in values.items():
            monkeypatch.setenv(name, value)

    return _set


@pytest.fixture
def captured(monkeypatch: pytest.MonkeyPatch) -> list:
    """接住交给工厂的内部接入配置（工厂本身不连 Redis，这里也不让它建真客户端）。"""
    seen: list = []
    real = cache_wiring.build_cache_store

    def _capture(config, **kwargs):  # noqa: ANN001, ANN202
        seen.append(config)
        return real(config, **kwargs)

    monkeypatch.setattr(cache_wiring, "build_cache_store", _capture)
    return seen


def _file(tmp_path, text: str):  # noqa: ANN001, ANN202
    path = tmp_path / "cfg.yaml"
    path.write_text(text, encoding="utf-8")
    return (ConfigSource(kind=SourceKind.FILE, location=str(path)),)


def test_legacy_redis_env_alone_assembles_the_task_store(legacy_env, captured, caplog) -> None:
    """检视复现原样：只设 `REDIS_HOST`／`REDIS_PORT`、不给任何配置来源，装出 Redis 档的 Task 存储。"""
    legacy_env(REDIS_HOST="legacy-host", REDIS_PORT="6388", REDIS_DB="3", REDIS_PASSWORD=_LEGACY_PASSWORD)
    with caplog.at_level(logging.DEBUG):
        store, cache, _ = build_a2a_stores_with_init()
    assert store is not None and cache is not None, "存量 .env 原样搬过来，Task 存储要落到 Redis"
    assert len(captured) == 1
    standalone = captured[0].standalone
    assert (captured[0].endpoint_type, standalone.host, standalone.port, standalone.database) == (
        "standalone", "legacy-host", 6388, 3,
    )
    assert standalone.encrypted_password.reveal() == _LEGACY_PASSWORD, "口令作可分离字段交工厂，随解密器解密"
    assert _LEGACY_PASSWORD not in caplog.text, "口令不得进装配日志"


def test_legacy_session_ttl_reaches_the_task_store(legacy_env) -> None:
    """存量 `REDIS_SESSION_TTL` 落到快照与回调配置共用的那个过期时间上。"""
    legacy_env(REDIS_HOST="legacy-host", REDIS_SESSION_TTL="180")
    assert build_task_store_ttl().ttl_s == 180


def test_without_legacy_host_nothing_is_assembled(legacy_env) -> None:
    """没给 `REDIS_HOST`（只给端口、库号也一样）即不启用：不建客户端、退回进程内存储。"""
    legacy_env(REDIS_PORT="6388", REDIS_DB="3", REDIS_SESSION_TTL="180")
    assert cache_section_configured() is False
    assert build_a2a_stores_with_init() == (None, None, None)
    assert build_task_store_ttl().ttl_s == 604800


def test_a_configured_section_wins_over_the_legacy_env(tmp_path, legacy_env, captured) -> None:
    """配置来源给了 `middleware` 段即以它为准：存量主机与过期秒数都不采用、不逐项混合。"""
    legacy_env(REDIS_HOST="legacy-host", REDIS_PORT="6388", REDIS_SESSION_TTL="180")
    sources = _file(tmp_path, _MAPPING)
    store, _, _ = build_a2a_stores_with_init(sources)
    assert store is not None
    assert (captured[0].standalone.host, captured[0].standalone.port) == ("map.wins", 6399)
    assert build_task_store_ttl(sources).ttl_s == 604800, "配置来源没写过期秒数时取本版默认，不取存量"


def test_an_empty_section_counts_as_absent_for_the_legacy_env(tmp_path, legacy_env, captured) -> None:
    """写成空值的段视同未配置，与缺席同口径：存量 `REDIS_HOST` 给了就按存量装配。"""
    legacy_env(REDIS_HOST="legacy-host", REDIS_SESSION_TTL="180")
    sources = _file(tmp_path, "openjiuwen:\n  service:\n    middleware: {}\n")
    store, _, _ = build_a2a_stores_with_init(sources)
    assert store is not None
    assert captured[0].standalone.host == "legacy-host"
    assert build_task_store_ttl(sources).ttl_s == 180


def test_bridged_keys_are_real_config_fields(legacy_env) -> None:
    """环境桥给出的每个键都是配置模型真有的字段——名字不对即配了不生效。"""
    from agent_runtime.adapters.outbound.cache_redis.factory import StandaloneConfig
    from agent_runtime.bootstrap.legacy_compat import env_bridge

    out = env_bridge.cache_settings(
        {"REDIS_HOST": "h", "REDIS_PORT": "1", "REDIS_DB": "2", "REDIS_PASSWORD": "p"}  # NOSONAR(S2068)
    )
    assert sorted(out["standalone"]) == ["database", "encrypted_password", "host", "port"]
    for key in out["standalone"]:
        assert hasattr(StandaloneConfig(), key), f"配置模型无字段 standalone.{key}"


def test_legacy_password_is_taken_verbatim(legacy_env, captured) -> None:
    """存量口令原样交给工厂：首尾空白也是口令的一部分（v0.1.1 用 pydantic-settings 读，不去空白；
    上游 `RedisConnectionAssembler` 对口令只判空、用原值）；全为空白视同没给。
    """
    legacy_env(REDIS_HOST="legacy-host", REDIS_PASSWORD=_SPACED_PASSWORD)
    build_a2a_stores_with_init()
    assert captured[-1].standalone.encrypted_password.reveal() == _SPACED_PASSWORD
    legacy_env(REDIS_HOST="legacy-host", REDIS_PASSWORD=" " * 3)
    build_a2a_stores_with_init()
    assert captured[-1].standalone.encrypted_password.reveal() == "", "全为空白的口令视同没给"


def test_legacy_db_password_is_taken_verbatim() -> None:
    """同一类：存量数据库口令 `RUNTIME_DB_PASSWORD` 也原样取，不裁剪。"""
    from agent_runtime.bootstrap.legacy_compat import env_bridge

    padded = " x "
    assert env_bridge.runtime_db_settings({"RUNTIME_DB_PASSWORD": padded}) == {
        "runtime_db_password": padded
    }
    assert env_bridge.runtime_db_settings({"RUNTIME_DB_PASSWORD": "  "}) == {}  # NOSONAR(S2068)
    #: 空白照 Java `isBlank` 判：不换行空格、窄不换行空格在 Java 不算空白，由它组成的口令是有效口令（检视 2026-10-27）。
    for nbsp in ("\u00a0", "\u202f", "\u2007"):
        assert env_bridge.runtime_db_settings({"RUNTIME_DB_PASSWORD": nbsp}) == {"runtime_db_password": nbsp}
