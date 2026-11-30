"""统一过期时间从配置到达存储（Feat-Func-003b §6.2 `cache.checkpointer.ttl_seconds`，G-02）。

此前配置文档承诺 `middleware.ttl_s`，而配置模型里没有这个字段、装配根构造 `RedisTaskStore`
时也不传——宿主写进文件的过期时间一个字都不生效，Task 快照恒按默认 604800 秒写。
本组从**配置文件**进、看**存储对象**上的取值，不直接构造 `TaskStoreTTL`：
- 工厂不把配置里的值传给存储 → 「到达存储」那条转红
- 环境桥把存量 `REDIS_SESSION_TTL` 落到不存在的字段 → 「存量变量落到真字段」那条转红
"""
# pylint: disable=protected-access
from __future__ import annotations

import pathlib

from agent_runtime.bootstrap.cache_wiring import build_a2a_stores, build_task_store_ttl
from agent_runtime.bootstrap.config.loader import ConfigSource, SourceKind

_WITH_TTL = """
openjiuwen:
  service:
    middleware:
      endpoint_type: standalone
      checkpointer:
        ttl_seconds: 1234
      standalone:
        host: 127.0.0.1
        port: 6379
"""

_WITHOUT_TTL = """
openjiuwen:
  service:
    middleware:
      endpoint_type: standalone
      standalone:
        host: 127.0.0.1
        port: 6379
"""


def _sources(tmp_path: pathlib.Path, text: str):  # noqa: ANN202
    path = tmp_path / "runtime.yaml"
    path.write_text(text, encoding="utf-8")
    return (ConfigSource(kind=SourceKind.FILE, location=str(path)),)


def test_the_configured_ttl_reaches_the_task_store(tmp_path) -> None:  # noqa: ANN001
    """配置文件里的过期时间落到 Task 存储对象上，不是停在配置模型里。"""
    task_store, _cache = build_a2a_stores(_sources(tmp_path, _WITH_TTL))

    assert task_store is not None
    assert task_store._ttl.ttl_s == 1234, f"配置写 1234，存储上是 {task_store._ttl.ttl_s}"  # noqa: SLF001


def test_no_ttl_configured_keeps_the_default(tmp_path) -> None:  # noqa: ANN001
    """未配置时仍是 604800 秒——接通配置不改变既有部署的行为。"""
    task_store, _cache = build_a2a_stores(_sources(tmp_path, _WITHOUT_TTL))

    assert task_store is not None
    assert task_store._ttl.ttl_s == 604800  # noqa: SLF001


def test_the_host_helper_hands_out_the_same_ttl(tmp_path, monkeypatch) -> None:  # noqa: ANN001
    """宿主给回调配置存储用的取法与快照同源——同一份配置、同一个取值。"""
    assert build_task_store_ttl(_sources(tmp_path, _WITH_TTL)).ttl_s == 1234
    monkeypatch.delenv("REDIS_HOST", raising=False)
    assert build_task_store_ttl(()).ttl_s == 604800


def test_the_legacy_env_lands_on_a_real_field() -> None:
    """存量 `REDIS_SESSION_TTL` 经环境桥落到配置模型真有的字段上。

    此前落到 `ttl_s`——模型里没有它，`.env` 原样迁过来时该项静默失效。
    """
    from agent_runtime.adapters.outbound.cache_redis.factory import CacheConfig
    from agent_runtime.bootstrap.legacy_compat import env_bridge

    out = env_bridge.cache_settings({"REDIS_SESSION_TTL": "1800"})
    # 键路径必须是配置类真有的：逐级取属性，取不到即红
    node = CacheConfig()
    for key in out["checkpointer"]:
        assert hasattr(node.checkpointer, key), f"配置模型无字段 checkpointer.{key}"
    assert out["checkpointer"]["ttl_seconds"] == 1800
