# coding: utf-8
# pylint: disable=protected-access

"""迭代3：旧扁平配置形态的本体兼容读取（Feat-Func-003b §6.2、§13）。

本体以权威 §3.2 的命名端点映射为主；已 shipped 的宿主照旧模板（`middleware.endpoint_type`/
`standalone`/`cluster`）配的扁平键仍由本体兼容读取器归一到 `redis.default`、映射优先。
补丁机制是纯 ASGI 中间件、够不到配置来源，故兼容读取落在本体（用户 2026-09-30「取稳」）。

期望值：扁平形态装出的接入配置与直接写 `redis.default` 映射形态**逐字段相等**。
"""
from __future__ import annotations

from agent_runtime.bootstrap.cache_wiring import _resolve_cache_config, _Section
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind


def _mw(tmp_path, yaml_text):  # noqa: ANN001, ANN202
    path = tmp_path / "cfg.yaml"
    path.write_text(yaml_text, encoding="utf-8")
    src = (ConfigSource(kind=SourceKind.FILE, location=str(path)),)
    return ConfigLoader().load(_Section, sources=src).middleware


_FLAT = """
openjiuwen:
  service:
    middleware:
      endpoint_type: standalone
      standalone:
        host: flat.host
        port: 6388
        database: 5
        timeout_ms: 4500
"""

_EQUIVALENT_MAP = """
openjiuwen:
  service:
    middleware:
      redis:
        default:
          type: standalone
          host: flat.host
          port: 6388
          database: 5
          timeout-ms: 4500
"""

_BOTH_FORMS = """
openjiuwen:
  service:
    middleware:
      endpoint_type: cluster
      cluster:
        nodes:
          - flatnode:7000
      redis:
        default:
          type: standalone
          host: map.wins
          port: 6399
"""


def test_flat_keys_normalize_to_default_endpoint(tmp_path) -> None:  # noqa: ANN001
    """只写扁平键时，装出的接入配置与直接写 redis.default 映射逐字段相等。"""
    from_flat = _resolve_cache_config(_mw(tmp_path, _FLAT))
    from_map = _resolve_cache_config(_mw(tmp_path, _EQUIVALENT_MAP))
    assert from_flat.endpoint_type == from_map.endpoint_type == "standalone"
    assert from_flat.standalone.host == from_map.standalone.host == "flat.host"
    assert from_flat.standalone.port == from_map.standalone.port == 6388
    assert from_flat.standalone.database == from_map.standalone.database == 5
    assert from_flat.standalone.timeout_ms == from_map.standalone.timeout_ms == 4500


def test_mapping_form_takes_precedence_over_flat(tmp_path) -> None:  # noqa: ANN001
    """两形态同时出现时映射优先，扁平被忽略、兼容读取器不覆盖映射。"""
    config = _resolve_cache_config(_mw(tmp_path, _BOTH_FORMS))
    assert config.endpoint_type == "standalone", "扁平的 cluster 盖过了映射"
    assert config.standalone.host == "map.wins"
    assert config.standalone.port == 6399
