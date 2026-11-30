# coding: utf-8
# fixture 参数同名是 pytest 的注入约定；解密器替身按契约签名 decrypt(self, ...) 定义。
# pylint: disable=protected-access,redefined-outer-name

"""迭代3：状态缓存的命名端点配置（`middleware.redis.<ref>` + `checkpointer.redis-ref`）。

期望值取自权威 Feat-Func-003 §3.2 的配置形态（命名端点映射 + `redis-ref` 选择、默认 `default`），
不取自被测代码。对齐上游 `MiddlewareProperties.redis` / `Checkpointer.redisRef` /
`RedisConnectionAssembler.resolve(properties, redisRef)`。
"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.outbound.cache_redis.cluster import ClusterRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.factory import build_cache_store
from agent_runtime.adapters.outbound.cache_redis.resilient import ResilientRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient
from agent_runtime.bootstrap.cache_wiring import (
    _Endpoint,
    _resolve_cache_config,
    _resolve_nodes,
    _Section,
    build_cache_if_configured,
)
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind


def _sources(tmp_path, yaml_text):  # noqa: ANN001, ANN202
    path = tmp_path / "cfg.yaml"
    path.write_text(yaml_text, encoding="utf-8")
    return (ConfigSource(kind=SourceKind.FILE, location=str(path)),)


def _mw(tmp_path, yaml_text):  # noqa: ANN001, ANN202
    return ConfigLoader().load(_Section, sources=_sources(tmp_path, yaml_text)).middleware


_MAP_DEFAULT = """
openjiuwen:
  service:
    middleware:
      redis:
        default:
          type: standalone
          host: default.redis.host
          port: 6399
          database: 2
          timeout-ms: 4000
"""

_MAP_EXPLICIT_REF = """
openjiuwen:
  service:
    middleware:
      checkpointer:
        redis-ref: primary
      redis:
        primary:
          type: standalone
          host: primary.host
        backup:
          type: cluster
          nodes:
            - c1:7000
"""

_MAP_UNTYPED = """
openjiuwen:
  service:
    middleware:
      redis:
        default:
          host: only.host
          port: 6400
"""

_MAP_MISSING_REF = """
openjiuwen:
  service:
    middleware:
      checkpointer:
        redis-ref: missing
      redis:
        default:
          type: standalone
          host: d
        primary:
          type: standalone
          host: p
"""


def test_default_ref_resolves_standalone_endpoint(tmp_path) -> None:  # noqa: ANN001
    """未写 redis-ref 时取 default 端点，端点内字段逐项解进单机接入配置。"""
    config = _resolve_cache_config(_mw(tmp_path, _MAP_DEFAULT))
    assert config.endpoint_type == "standalone"
    assert config.standalone.host == "default.redis.host"
    assert config.standalone.port == 6399
    assert config.standalone.database == 2
    assert config.standalone.timeout_ms == 4000
    client = build_cache_if_configured(_sources(tmp_path, _MAP_DEFAULT))
    assert isinstance(client, ResilientRuntimeRedisClient)
    assert isinstance(client.delegate, StandaloneRuntimeRedisClient)


def test_explicit_ref_resolves_named_endpoint(tmp_path) -> None:  # noqa: ANN001
    """redis-ref 指向哪个 <ref> 就取哪个端点，不取字典里的第一个或 default。"""
    config = _resolve_cache_config(_mw(tmp_path, _MAP_EXPLICIT_REF))
    assert config.endpoint_type == "standalone"
    assert config.standalone.host == "primary.host"


def test_ref_without_type_falls_back_to_standalone(tmp_path) -> None:  # noqa: ANN001
    """端点未写 type 但给了 host/port，按 standalone 兼容解析（权威 §3.2）。"""
    config = _resolve_cache_config(_mw(tmp_path, _MAP_UNTYPED))
    assert config.endpoint_type == "standalone"
    assert config.standalone.host == "only.host"
    assert config.standalone.port == 6400


def test_missing_ref_fails_without_fallback(tmp_path) -> None:  # noqa: ANN001
    """redis-ref 指向不存在的端点即装配失败，不静默退回默认端点（映射里同时存在 default）。

    映射里必须带 `default`：只有 `primary` 时「退回 default」的变异找不到 default 仍会抛错，
    用例分辨不出退回行为；带 default 后退回变异才静默装出 default 端点。
    """
    with pytest.raises(ValueError) as excinfo:
        _resolve_cache_config(_mw(tmp_path, _MAP_MISSING_REF))
    message = str(excinfo.value)
    assert "missing" in message
    assert "primary" in message  # 报出已配置的端点，便于诊断


def test_missing_ref_does_not_fall_back_to_present_default(tmp_path) -> None:  # noqa: ANN001
    """§6.2/§6.3：`redis-ref` 指向缺失端点而 `default` 端点存在时，不得静默退回 `default`。"""
    from agent_runtime.bootstrap.cache_wiring import _resolve_cache_config as _r

    with pytest.raises(ValueError):
        _r(_mw(tmp_path, _MAP_MISSING_REF))


class _RecordingClient:
    calls: list = []

    def __init__(self, *args, **kwargs) -> None:  # noqa: ANN002, ANN003
        type(self).calls.append(kwargs)


class _RecordingDecryptor:
    def __init__(self) -> None:
        self.scenes: list = []

    def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
        self.scenes.append(scene)
        return "PLAIN::" + ciphertext


@pytest.fixture
def redis_password(monkeypatch: pytest.MonkeyPatch):  # noqa: ANN201
    import redis.asyncio  # noqa: PLC0415
    import redis.asyncio.cluster  # noqa: PLC0415

    calls: list = []
    recorder = type("_Rec", (_RecordingClient,), {"calls": calls})
    monkeypatch.setattr(redis.asyncio, "Redis", recorder)
    monkeypatch.setattr(redis.asyncio.cluster, "RedisCluster", recorder)
    return calls


_MAP_ENCRYPTED = """
openjiuwen:
  service:
    middleware:
      redis:
        default:
          type: standalone
          host: h
          encrypted-password: "CIPHER"
"""


def test_named_endpoint_password_is_decrypted(tmp_path, redis_password) -> None:  # noqa: ANN001
    """命名端点的 encrypted-password 经注入的解密器按 REDIS_PASSWORD 场景解成连接明文。"""
    config = _resolve_cache_config(_mw(tmp_path, _MAP_ENCRYPTED))
    decryptor = _RecordingDecryptor()
    build_cache_store(config, decryptor=decryptor)
    assert redis_password[-1]["password"] == "PLAIN::CIPHER"
    assert decryptor.scenes == ["redis_password"]


_MAP_CLUSTER_REF = """
openjiuwen:
  service:
    middleware:
      checkpointer:
        redis-ref: shard
      redis:
        shard:
          type: cluster
          nodes:
            - c1:7000
            - c2:7000
            - c3:7000
"""


def test_cluster_endpoint_via_ref_populates_nodes(tmp_path) -> None:  # noqa: ANN001
    """redis-ref 选中的 cluster 端点，其 nodes 正确解进集群接入配置、装出集群实现。

    补全命名端点映射的 cluster 路径覆盖：此前只有 standalone 经 ref 选中被断言过。
    """
    config = _resolve_cache_config(_mw(tmp_path, _MAP_CLUSTER_REF))
    assert config.endpoint_type == "cluster"
    assert list(config.cluster.nodes) == ["c1:7000", "c2:7000", "c3:7000"]
    client = build_cache_if_configured(_sources(tmp_path, _MAP_CLUSTER_REF))
    assert isinstance(client, ResilientRuntimeRedisClient)
    assert isinstance(client.delegate, ClusterRuntimeRedisClient)


# ── 命名端点归一化：逐条对齐上游 RedisConnectionAssembler.resolveEndpoint（镜像评审严重项）──
# 期望值取自上游 Java 源码（normalizedRef/resolveEndpointType/resolveEndpoint），不取自被测代码。

_MAP_STANDALONE_NO_HOST = """
openjiuwen:
  service:
    middleware:
      redis:
        default:
          type: standalone
          port: 6400
"""

_MAP_BAD_TYPE = """
openjiuwen:
  service:
    middleware:
      redis:
        default:
          type: sentinel
          host: h
"""

_MAP_NONPOSITIVE = """
openjiuwen:
  service:
    middleware:
      redis:
        default:
          type: standalone
          host: h
          port: 0
          database: -1
          timeout-ms: 0
"""

_MAP_REF_WHITESPACE = """
openjiuwen:
  service:
    middleware:
      checkpointer:
        redis-ref: "  primary  "
      redis:
        primary:
          type: standalone
          host: p.host
"""

_MAP_REF_NO_MAP = """
openjiuwen:
  service:
    middleware:
      checkpointer:
        redis-ref: primary
"""

_MAP_NODES_AS_STRING = """
openjiuwen:
  service:
    middleware:
      redis:
        shard:
          type: cluster
          nodes: "c1:7000,c2:7000"
      checkpointer:
        redis-ref: shard
"""


def test_standalone_without_host_fails(tmp_path) -> None:  # noqa: ANN001
    """standalone 端点缺 host 即装配失败（对齐 Java resolveEndpoint：缺失/空白 host 抛错），
    不静默默认为 localhost 把任务写到本机。
    """
    with pytest.raises(ValueError) as excinfo:
        _resolve_cache_config(_mw(tmp_path, _MAP_STANDALONE_NO_HOST))
    assert "host" in str(excinfo.value)


def test_unsupported_endpoint_type_fails(tmp_path) -> None:  # noqa: ANN001
    """type 非 standalone/cluster 即显式报错（对齐 Java resolveEndpointType），不静默当 standalone。"""
    with pytest.raises(ValueError) as excinfo:
        _resolve_cache_config(_mw(tmp_path, _MAP_BAD_TYPE))
    assert "sentinel" in str(excinfo.value)


def test_nonpositive_numeric_fields_restore_defaults(tmp_path) -> None:  # noqa: ANN001
    """非正端口/超时与负 database 恢复默认（对齐 Java：port>0 否则 6379、timeout>0 否则 3000、
    database>=0 否则 0）——同一份配置在两侧得到同一结果。
    """
    config = _resolve_cache_config(_mw(tmp_path, _MAP_NONPOSITIVE))
    assert config.standalone.port == 6379
    assert config.standalone.timeout_ms == 3000
    assert config.standalone.database == 0


def test_redis_ref_is_trimmed(tmp_path) -> None:  # noqa: ANN001
    """redis-ref 首尾空白被裁剪后再匹配端点（对齐 Java normalizedRef 的 trim）。"""
    config = _resolve_cache_config(_mw(tmp_path, _MAP_REF_WHITESPACE))
    assert config.endpoint_type == "standalone"
    assert config.standalone.host == "p.host"


def test_explicit_ref_without_map_fails(tmp_path) -> None:  # noqa: ANN001
    """写了非默认 redis-ref 却没写 redis 映射：意图端点不存在，装配失败，不静默退回扁平 localhost。"""
    with pytest.raises(ValueError) as excinfo:
        _resolve_cache_config(_mw(tmp_path, _MAP_REF_NO_MAP))
    assert "primary" in str(excinfo.value)


def test_nodes_as_string_is_rejected_by_loader(tmp_path) -> None:  # noqa: ANN001
    """集群 nodes 写成逗号字符串（环境变量式）在绑定期即被拒（List[str] 声明），
    不会被逐字符展开成错误的单字符节点。
    """
    with pytest.raises(ValueError) as excinfo:
        _mw(tmp_path, _MAP_NODES_AS_STRING)
    assert "列表" in str(excinfo.value)


def test_resolve_nodes_guard_rejects_string_endpoint() -> None:
    """手构 `_Endpoint(nodes="...")`（绕过加载器）时 `_resolve_nodes` 仍拒绝字符串，
    是加载器校验之外的第二道防线。
    """
    with pytest.raises(ValueError) as excinfo:
        _resolve_nodes(_Endpoint(type="cluster", nodes="c1:7000"), "shard")  # type: ignore[arg-type]
    assert "列表" in str(excinfo.value)


def test_cluster_node_without_port_is_rejected() -> None:
    """集群节点缺 port（无冒号）即拒（对齐 Java validateClusterNode/parseNode），
    不静默由下游工厂补默认端口 6379。
    """
    with pytest.raises(ValueError) as excinfo:
        _resolve_nodes(_Endpoint(type="cluster", nodes=["c1"]), "shard")
    assert "host:port" in str(excinfo.value)


def test_cluster_node_nonpositive_port_is_rejected() -> None:
    """集群节点 port 非正即拒（对齐 Java：port<=0 抛）。"""
    with pytest.raises(ValueError):
        _resolve_nodes(_Endpoint(type="cluster", nodes=["c1:0"]), "shard")


def test_ipv6_cluster_node_splits_on_last_colon(tmp_path, redis_password) -> None:  # noqa: ANN001
    """IPv6 节点按**最后一个**冒号分割：`_resolve_nodes` 接受，工厂 `rpartition(":")` 拆出
    host=`[::1]`、port=6379（`partition` 会在第一个冒号错拆成 host=`[`）。
    """
    yaml_text = (
        "openjiuwen:\n  service:\n    middleware:\n"
        "      checkpointer:\n        redis-ref: shard\n"
        "      redis:\n        shard:\n          type: cluster\n"
        '          nodes:\n            - "[::1]:6379"\n'
    )
    config = _resolve_cache_config(_mw(tmp_path, yaml_text))
    assert list(config.cluster.nodes) == ["[::1]:6379"]
    build_cache_if_configured(_sources(tmp_path, yaml_text))
    node = redis_password[-1]["startup_nodes"][0]
    assert node.host == "::1" and node.port == 6379


def test_explicit_default_ref_without_map_fails(tmp_path) -> None:  # noqa: ANN001
    """显式写 `redis-ref: default` 却没写 redis 映射：意图的命名端点缺失，装配失败，
    不静默把它当成未配置而退回扁平 localhost（只判 ref != 'default' 分不出显式 default 与未配置）。
    """
    yaml_text = (
        "openjiuwen:\n  service:\n    middleware:\n"
        "      checkpointer:\n        redis-ref: default\n"
    )
    with pytest.raises(ValueError) as excinfo:
        _resolve_cache_config(_mw(tmp_path, yaml_text))
    assert "default" in str(excinfo.value)


def test_unset_ref_without_map_uses_flat(tmp_path) -> None:  # noqa: ANN001
    """未写 redis-ref 且无 redis 映射：走扁平兼容形态（不报错）——与显式写 default 相区分。"""
    yaml_text = (
        "openjiuwen:\n  service:\n    middleware:\n"
        "      endpoint_type: standalone\n"
        "      standalone:\n        host: flat.host\n"
    )
    config = _resolve_cache_config(_mw(tmp_path, yaml_text))
    assert config.endpoint_type == "standalone"
    assert config.standalone.host == "flat.host"


def test_cluster_endpoint_nonzero_database_logs_ignored(tmp_path, redis_password, caplog) -> None:  # noqa: ANN001
    """命名集群端点的非零 database 归一后仍到达工厂，触发「集群下 database 被忽略」诊断
    （权威要求非零 database 有 ignored 提示，不静默丢成 0）。
    """
    import logging  # noqa: PLC0415

    yaml_text = (
        "openjiuwen:\n  service:\n    middleware:\n"
        "      checkpointer:\n        redis-ref: shard\n"
        "      redis:\n        shard:\n          type: cluster\n"
        "          database: 5\n"
        "          nodes:\n            - c1:7000\n"
    )
    config = _resolve_cache_config(_mw(tmp_path, yaml_text))
    assert config.standalone.database == 5  # 归一后经 standalone 段带到工厂供诊断读取
    with caplog.at_level(logging.INFO):
        build_cache_if_configured(_sources(tmp_path, yaml_text))
    assert any("database=5" in r.getMessage() and "忽略" in r.getMessage() for r in caplog.records), (
        "集群下非零 database 未产生 ignored 诊断"
    )


def test_retry_config_reaches_named_endpoint_standalone_branch(tmp_path) -> None:  # noqa: ANN001
    """§6.2：`middleware.retry` 经命名端点（映射形态）单机支到达 `CacheConfig.retry`——
    单机支丢掉 retry 配置时，配的重试策略被静默吞回默认 1 次。
    """
    yaml_text = (
        "openjiuwen:\n  service:\n    middleware:\n"
        "      retry:\n"
        "        max-attempts: 3\n"
        "        base-delay-s: 0.1\n"
        "        max-delay-s: 2.0\n"
        "      checkpointer:\n        redis-ref: shard\n"
        "      redis:\n        shard:\n          type: standalone\n          host: h\n"
    )
    config = _resolve_cache_config(_mw(tmp_path, yaml_text))
    assert config.retry.max_attempts == 3, (
        f"配置 max-attempts=3 须到达 CacheConfig.retry，实得 {config.retry.max_attempts}"
    )
    assert config.retry.base_delay_s == 0.1
    assert config.retry.max_delay_s == 2.0
