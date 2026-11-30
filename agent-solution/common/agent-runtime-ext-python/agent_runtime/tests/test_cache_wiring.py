# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,redefined-outer-name

"""按详设写的一份 YAML，**真的能让 Redis 状态缓存生效**。

来源：2026-08-24 的缺口评估报告（`internal/archive/2026-08/gap-report-Feat-Func-003b.md` 缺口 1）——
「`build_cache_store` 在仓内零生产调用方；按文档 §6.1 写一份
`openjiuwen.service.middleware.*` 的 yaml **不会**让 Redis 接入生效，
配置模型在仓内是死配置」。

**期望值不取自被测代码**：配置的形状逐字取自详设 §6.1 的完整配置示例
（宿主照着抄的就是那一份），断言的是「抄完之后组合根拿到的是 Redis 支持的实现」。

上游没有这个缺口，因为 Spring 的条件装配替宿主拼好了这条链；本模块是它在
无框架 Python 侧的对等物，所以判据也照着「配了就生效／没配就不建」两面锁。
"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore
from agent_runtime.adapters.outbound.cache_redis.cluster import ClusterRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.resilient import ResilientRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient
from agent_runtime.bootstrap.cache_wiring import (
    build_a2a_stores,
    build_cache_if_configured,
    cache_section_configured,
)
from agent_runtime.bootstrap.config.loader import ConfigSource, SourceKind

#: 逐字取自详设 §6.1 的配置示例（略去口令占位与注释）。
_DESIGN_DOC_EXAMPLE = """
openjiuwen:
  service:
    middleware:
      endpoint_type: standalone
      standalone:
        host: 127.0.0.1
        port: 6379
        database: 0
        timeout_ms: 3000
      retry:
        max_attempts: 3
        base_delay_s: 0.05
        max_delay_s: 1.0
"""

_CLUSTER_EXAMPLE = """
openjiuwen:
  service:
    middleware:
      endpoint_type: cluster
      cluster:
        nodes:
          - 192.0.2.11:6379
          - 192.0.2.12:6379
        timeout_ms: 3000
"""

_NO_CACHE_SECTION = """
openjiuwen:
  service:
    lifecycle:
      shutdown_timeout_s: 45
"""


def _sources(tmp_path, text: str):
    path = tmp_path / "runtime.yaml"
    path.write_text(text, encoding="utf-8")
    return (ConfigSource(kind=SourceKind.FILE, location=str(path)),)


def test_the_design_doc_example_actually_wires_redis(tmp_path) -> None:
    """照详设 §6.1 抄一份 yaml，组合根就拿到 Redis 支持的 TaskStore。

    **这条判据锁的是「配置不是死配置」**。缺口报告的原话是「按文档写一份 yaml
    不会让 Redis 接入生效」——那时工厂在仓内零生产调用方，配置与实现之间没有桥。

    **这条判据能失败**：把装配函数改成恒返回空、或去掉配置文件的根前缀剥离
    （那样这份嵌套 yaml 一个字段都读不到，段存在性判定随之为假），立刻转红。
    """
    task_store, cache = build_a2a_stores(_sources(tmp_path, _DESIGN_DOC_EXAMPLE))
    assert isinstance(task_store, RedisTaskStore), "组合根拿到的不是 Redis 支持的 TaskStore"
    assert isinstance(cache, ResilientRuntimeRedisClient), "缓存客户端没裹韧性层"
    assert isinstance(cache.delegate, StandaloneRuntimeRedisClient)


def test_switching_to_cluster_only_takes_the_two_documented_keys(tmp_path) -> None:
    """切集群只改 `endpoint_type` 与 `cluster.nodes` 两处——这是配置切换那条 MUST 的可验形态。

    **这条判据能失败**：装配层若忽略 `endpoint_type`（例如恒建单机），本条转红。
    """
    _, cache = build_a2a_stores(_sources(tmp_path, _CLUSTER_EXAMPLE))
    assert isinstance(cache, ResilientRuntimeRedisClient), "集群配置没装出缓存客户端"
    assert isinstance(cache.delegate, ClusterRuntimeRedisClient)


def test_absent_section_builds_nothing(tmp_path, monkeypatch) -> None:
    """配置里没有那一段就不建、不连——返回空，由组合根退回进程内实现。

    **这一面同样重要**：装配层若在缺席时也建一个默认单机客户端，
    一个本不该用 Redis 的部署会在启动时去连 `localhost:6379`，
    连不上则整个进程起不来——而部署方的配置文件里从头到尾没提过 Redis。

    **这条判据能失败**：把段存在性判定去掉（直接绑默认配置就建），本条转红。
    """
    monkeypatch.delenv("REDIS_HOST", raising=False)  # 存量 REDIS_HOST 也会开启缓存（见 test_cache_legacy_env）
    sources = _sources(tmp_path, _NO_CACHE_SECTION)
    assert cache_section_configured(sources) is False
    assert build_cache_if_configured(sources) is None
    assert build_a2a_stores(sources) == (None, None)


def test_default_values_are_not_mistaken_for_configuration(tmp_path, monkeypatch) -> None:
    """**「配成默认值」与「没配」必须分得开**。

    连接参数项项有默认值（主机默认 `localhost`），所以「按字段值判是否配过」
    这条路走不通——部署方显式写 `host: localhost` 与什么都不写，绑完一模一样。
    装配开关按**段存在且非空**判定（FEAT-003-STRUCT 详设 §4.1.1）：段写成空值、
    没有任何子项时按未配置处理——不建客户端、不发现插件、不产生装配日志
    （误配空段连 `localhost:6379` 的行为随之被一并堵住）。

    **这条判据能失败**：把空段当已配置，本条转红。
    """
    monkeypatch.delenv("REDIS_HOST", raising=False)
    sources = _sources(tmp_path, "openjiuwen:\n  service:\n    middleware: {}\n")
    assert cache_section_configured(sources) is False
    assert build_cache_if_configured(sources) is None
    assert build_a2a_stores(sources) == (None, None)


def test_section_with_subitems_stays_configured(tmp_path) -> None:
    """段里有子项（哪怕全部写成默认值）仍是已配置：空段判据只咬空值。

    显式写 `host: localhost` 与什么都不写分不开（默认值陷阱），但「有没有子项」
    分得开：写了子项就是部署方动了配置，按它建。
    """
    sources = _sources(
        tmp_path,
        "openjiuwen:\n  service:\n    middleware:\n      checkpointer:\n        ttl-seconds: 604800\n",
    )
    assert cache_section_configured(sources) is True
    task_store, cache = build_a2a_stores(sources)
    assert isinstance(task_store, RedisTaskStore), "有子项的缓存段应按配置装配，而不是当作未配置"
    assert isinstance(cache, ResilientRuntimeRedisClient), "缓存客户端没裹韧性层"
    assert isinstance(cache.delegate, StandaloneRuntimeRedisClient)


def test_both_stores_share_one_client(tmp_path) -> None:
    """TaskStore 与推送回调缓存共用同一个客户端实例。

    它们是同一个 Redis 接入的两种用法；分别建会开出两套连接池，
    而配置里只描述了一套——连接数会悄悄翻倍，且两套的健康状态可能不一致。

    **这条判据能失败**：装配层各建一个实例即转红。
    """
    task_store, cache = build_a2a_stores(_sources(tmp_path, _DESIGN_DOC_EXAMPLE))
    assert isinstance(task_store, RedisTaskStore), "没装出 Redis 支持的 TaskStore"
    assert task_store._cache is cache, "两个注入参数不是同一个客户端实例"


@pytest.mark.parametrize("shape", [_DESIGN_DOC_EXAMPLE, _CLUSTER_EXAMPLE])
def test_wiring_reads_the_nested_namespace_the_guard_prescribes(tmp_path, shape: str) -> None:
    """装配只认命名空间门禁定死的嵌套形态（`openjiuwen.service.middleware.*`）。

    配置命名空间由 `tools/config_namespace_guard.py` 定死，依据是权威接口表与
    上游九个配置属性类的挂载点。**装配层必须读同一个路径**，否则文档与实现
    各说各话——那正是本缺口的成因。

    **这条判据能失败**：把段名改成别的，两个形态一起转红。
    """
    assert cache_section_configured(_sources(tmp_path, shape)) is True
