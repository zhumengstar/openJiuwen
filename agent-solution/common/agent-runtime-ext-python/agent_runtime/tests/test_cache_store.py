# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""FEAT-003 RuntimeRedisClient：StandaloneRuntimeRedisClient bytes 面 + cas 语义 + factory 装配。

依赖 redis-py + fakeredis（venv），裸环境 importorskip 自动跳。用 fakeredis 验真实 Redis
语义（get/set/TTL/delete/exists/mget/scan/WATCH-MULTI cas），免真 Redis 服务。
"""
from __future__ import annotations

import asyncio
import dataclasses
import logging

import pytest

pytest.importorskip("redis")
fakeredis = pytest.importorskip("fakeredis")
import fakeredis.aioredis  # noqa: E402

from agent_runtime.adapters.outbound.cache_redis.factory import (  # noqa: E402
    CacheConfig,
    ClusterConfig,
    StandaloneConfig,
    build_cache_store,
)
from agent_runtime.adapters.outbound.cache_redis.resilient import (
    ResilientRuntimeRedisClient,  # noqa: E402
)
from agent_runtime.adapters.outbound.cache_redis.standalone import (
    StandaloneRuntimeRedisClient,  # noqa: E402
)
from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.tests._dev_local_marker import TEST_SENSITIVE_MARKER
from agent_runtime.tests._test_net_fixtures import TEST_NET_IP_1, TEST_NET_IP_2


def _run(coro):
    return asyncio.run(coro)


def _store():
    return StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis())


def test_set_get_roundtrip_bytes():
    async def run():
        s = _store()
        await s.set("k", b"value-\x00\x01", ttl_s=604800)
        return await s.get("k")

    assert _run(run()) == b"value-\x00\x01"


def test_get_absent_returns_none():
    assert _run(_store().get("missing")) is None


def test_set_with_ttl_applies_expiry():
    """写入带生存期即真的落到过期设置上（权威 `FEAT-003:174`）。

    权威 MUST：须为任务快照与检查点提供简单统一的可配置生存期，
    并在**默认配置下避免无生存期写入**。生存期若没落到底层命令上，
    键会永久驻留——那正是该条要防的形态。
    """
    async def run():
        client = fakeredis.aioredis.FakeRedis()
        s = StandaloneRuntimeRedisClient(client)
        await s.set("k", b"v", ttl_s=100)
        return await client.pttl("k")

    pttl = _run(run())
    assert 0 < pttl <= 100_000  # TTL 已施加（毫秒）


def test_delete_and_exists():
    async def run():
        s = _store()
        await s.set("k", b"v", ttl_s=604800)
        before = await s.exists("k")
        await s.delete("k")
        after = await s.exists("k")
        return before, after

    before, after = _run(run())
    assert before is True and after is False


def test_mget_mixed_present_absent():
    async def run():
        s = _store()
        await s.set("a", b"1", ttl_s=604800)
        await s.set("c", b"3", ttl_s=604800)
        return await s.mget(["a", "b", "c"])

    assert _run(run()) == [b"1", None, b"3"]


def test_mget_empty_keys():
    assert _run(_store().mget([])) == []


def test_scan_yields_matching_keys():
    async def run():
        s = _store()
        await s.set("a2a:task:1", b"x", ttl_s=604800)
        await s.set("a2a:task:2", b"y", ttl_s=604800)
        await s.set("other:1", b"z", ttl_s=604800)
        return sorted([k async for k in s.scan("a2a:task:*")])

    assert _run(run()) == [b"a2a:task:1", b"a2a:task:2"]


def test_factory_builds_standalone_with_injected_client():
    """单机拓扑经同一工厂装出单机实现（权威 `FEAT-003:39`、`FEAT-003:103`）。

    `:39` MUST：须支持接入原生单机版并完成读写；`:103` 规定集群模式须配置节点、
    而单机的主机端口项不用于建集群客户端——两种拓扑的配置项互不串用。
    本判据断言单机配置产出单机委派件，且同样裹韧性层。
    """
    store = build_cache_store(CacheConfig(endpoint_type="standalone"), client=object())
    assert isinstance(store, ResilientRuntimeRedisClient)
    assert isinstance(store.delegate, StandaloneRuntimeRedisClient)


@pytest.mark.parametrize(
    "config, why",
    [
        (CacheConfig(), "整项缺省——配置文件里根本没写 endpoint_type"),
        (CacheConfig(endpoint_type=""), "键在值空——配置文件写了 endpoint_type: 而没给值"),
        # 声明类型是 str，None 只可能由运行期来源（环境变量映射、YAML 空值）塞进来，
        # 故用 dataclasses.replace 绕过静态检查而非改声明——**要测的正是这种运行期取值**。
        (dataclasses.replace(CacheConfig(), endpoint_type=None),  # type: ignore[arg-type]
         "显式空值——环境变量未设时映射成 None"),
    ],
)
def test_unconfigured_endpoint_type_falls_back_to_standalone(config, why):
    """未配置拓扑类型时按单机兼容处理。

    期望值来源：权威 `FEAT-003` 的 MUST「系统必须支持通过配置文件指定 Redis endpoint
    拓扑，取值至少包括原生单机和原生集群；**未配置拓扑类型时按单机兼容处理**」。
    这是一条 MUST 级行为，而它此前**零判据**——由外部缺口评估报告扫出。

    **三种「未配置」的取值都要覆盖**：整项缺省、空串、None——配置来源不同，
    映射出的空值形态就不同（配置文件不写该键、写了键不给值、环境变量未设）。

    **两条实现路径是冗余的，本判据锁的是行为不是路径**（实测，不是推断）：
    数据类默认值 `endpoint_type: str = "standalone"` 与工厂里的 `or "standalone"`
    各自都能单独兜住这条 MUST。变异读数——去掉工厂的 `or` 兜底，空串与 None 两个取值转红；
    把数据类默认值改成空串，三个取值**全绿**（工厂兜住了）。
    要让三条同时红，得把两处一起去掉。

    **为什么这条 MUST 值得单独锁**：它是升级路径上的兼容承诺——存量部署的配置文件里
    没有这个键，升上来必须照旧按单机跑通。回退一旦失效，现象是启动期抛未知拓扑，
    而运维手上的配置文件从头到尾没提过拓扑，无从对照。

    **这条判据能失败**：把工厂的回退去掉（或把数据类默认值改成空），三个取值全部转红。
    """
    store = build_cache_store(config, client=object())
    assert isinstance(store, ResilientRuntimeRedisClient), why
    assert isinstance(store.delegate, StandaloneRuntimeRedisClient), why


def test_factory_rejects_unknown_endpoint_type():
    with pytest.raises(ValueError):
        build_cache_store(CacheConfig(endpoint_type="bogus"), client=object())


def test_cluster_ignores_database_and_does_not_fail():
    """集群形态下非零库编号被忽略，**且不作为启动失败条件**。

    期望值来源：上位规格 §5.1.1「database 仅作为单机模式兼容配置：单机模式继续生效，
    集群模式忽略且不作为启动失败条件」——**不由被测代码推出**。

    **为什么这条边界要单独判**：沿用单机配置切换到集群是最常见的升级路径，
    那份配置里几乎一定带着 database。若把它判为失败，这些部署一个都起不来，
    而失败信息会指向一个与真实原因无关的字段。

    **这条判据能失败**：在集群分支加一句「库编号非零则抛错」立刻转红。
    """
    config = CacheConfig(
        endpoint_type="cluster",
        # 单机形态的库编号原样带过来——这正是从单机切换到集群时的真实配置形态
        standalone=StandaloneConfig(database=7),
        cluster=ClusterConfig(nodes=[f"{TEST_NET_IP_1}:6379"]),
    )
    # **不注入 client**：库编号的处置发生在建客户端那条分支里，注入客户端会绕过它。
    # 建客户端只是构造对象、不发起连接，故无需真实 Redis。
    store = build_cache_store(config)

    assert store is not None, "集群形态下非零库编号导致装配失败——该值应被忽略而非判错"


def test_cluster_emits_an_ignored_diagnostic_for_a_non_zero_database(caplog):
    """集群形态下非零库编号**要在启动日志里说出来被忽略了**。

    期望值来源：上位规格 §5.1.1「database 仅作为单机模式兼容配置：单机模式继续生效，
    集群模式忽略且不作为启动失败条件；**集群模式下非 0 database 应产生非敏感 ignored
    诊断提示**」；同规格的启动日志一节在「必须输出」清单里重申一次；测试覆盖一节
    逐字要求「集群模式 database 非 0 不失败**且有 ignored 诊断提示**」——**不由被测代码推出**。

    **上一条判据只锁了三点中的两点**（生效、不失败），我方详设当时也把这一行读成了两条，
    第三点无人承接。**静默忽略与「配了 0」在读数上完全一样**——部署方会以为自己配的
    库编号生效了，直到去那个库里找不到数据才发现。

    **这条判据能失败**：把提示那几行删掉、或只在日志里写个库编号而不说明它被忽略，
    立刻转红。
    """
    config = CacheConfig(
        endpoint_type="cluster",
        standalone=StandaloneConfig(database=7),
        cluster=ClusterConfig(nodes=[f"{TEST_NET_IP_1}:6379"]),
    )

    with caplog.at_level(logging.INFO, logger="agent_runtime.adapters.outbound.cache_redis.factory"):
        build_cache_store(config)

    ignored = [record for record in caplog.records if "忽略" in record.getMessage()]
    assert ignored, "集群形态下非零库编号被静默忽略，启动日志里没有任何提示"
    message = ignored[0].getMessage()
    assert "database=7" in message, f"提示里没说清是哪个值被忽略了：{message}"


def test_cluster_ignored_diagnostic_is_absent_when_database_is_zero(caplog):
    """库编号为 0 时**不发**这条提示。

    **没有这一条，上一条可以靠无条件打印一句话买绿**——而那样每个集群部署的启动日志里
    都会多一行与自己无关的告警，噪声反过来削弱提示的作用。
    """
    config = CacheConfig(
        endpoint_type="cluster",
        standalone=StandaloneConfig(database=0),
        cluster=ClusterConfig(nodes=[f"{TEST_NET_IP_1}:6379"]),
    )

    with caplog.at_level(logging.INFO, logger="agent_runtime.adapters.outbound.cache_redis.factory"):
        build_cache_store(config)

    assert not [r for r in caplog.records if "忽略" in r.getMessage()], (
        "库编号为 0 时仍发了 ignored 提示"
    )


def test_startup_log_carries_every_item_the_spec_names(caplog):
    """启动日志逐项覆盖上位规格点名的清单。

    期望值来源：上位规格的启动日志一行——「必须输出当前 endpoint type、连接引用、
    host/port 或**集群节点摘要**、database、**timeout**、适配实现标识等非敏感信息……
    不得输出明文密码或加密密码原文」。

    **此前两个分支都漏了 timeout，集群分支还只报节点数、不报节点摘要**——
    只报个数时，连错集群与连对集群的读数一样。

    **这条判据能失败**：从任一分支的日志里去掉任一项立刻转红。
    """
    with caplog.at_level(logging.INFO, logger="agent_runtime.adapters.outbound.cache_redis.factory"):
        build_cache_store(
            CacheConfig(
                endpoint_type="standalone",
                standalone=StandaloneConfig(
                    host="redis.internal", port=6380, database=3, timeout_ms=2500,
                    encrypted_password=TEST_SENSITIVE_MARKER,
                ),
            )
        )
    standalone_log = " ".join(r.getMessage() for r in caplog.records)
    for item in ("endpoint_type=standalone", "host=redis.internal", "port=6380",
                 "db=3", "timeout_ms=2500", "StandaloneRuntimeRedisClient"):
        assert item in standalone_log, f"单机启动日志缺少 {item}：{standalone_log}"
    assert TEST_SENSITIVE_MARKER not in standalone_log, "口令进了启动日志"

    caplog.clear()
    with caplog.at_level(logging.INFO, logger="agent_runtime.adapters.outbound.cache_redis.factory"):
        build_cache_store(
            CacheConfig(
                endpoint_type="cluster",
                cluster=ClusterConfig(
                    nodes=[f"{TEST_NET_IP_1}:6379", f"{TEST_NET_IP_2}:6379"], timeout_ms=2500,
                    encrypted_password=TEST_SENSITIVE_MARKER,
                ),
            )
        )
    cluster_log = " ".join(r.getMessage() for r in caplog.records)
    for item in ("endpoint_type=cluster", "节点数=2",
                 "timeout_ms=2500", "ClusterRuntimeRedisClient"):
        assert item in cluster_log, f"集群启动日志缺少 {item}：{cluster_log}"
    assert TEST_SENSITIVE_MARKER not in cluster_log, "口令进了启动日志"
    # **节点地址不得入日志**：地址属部署拓扑，日志会外流。
    # 上一版这里把「地址必须出现」钉成断言，与本仓详设两处「只记数量不记地址」
    # 直接对立，也与上游实现相反（其集群分支只输出节点数量）。
    # 三方打架由外部缺陷报告扫出，处置是改实现与本断言，文档不动。
    for leaked in (f"{TEST_NET_IP_1}:6379", f"{TEST_NET_IP_2}:6379", TEST_NET_IP_1, TEST_NET_IP_2):
        assert leaked not in cluster_log, f"集群节点地址 {leaked} 进了启动日志：{cluster_log}"


def test_injected_client_makes_the_log_stop_claiming_connection_parameters(caplog):
    """注入客户端时，启动日志不得照配置念 host／port／db／timeout。

    **那些值不是本工厂决定的**——客户端由调用方在别处按别的参数建好，
    工厂手里的 `config` 只是个默认值对象。照它念一遍，读日志的人会拿去当生效值，
    而**「打印了一份字段清单」与「体现当前生效的配置」是两回事**，规格要的是后者。

    注入 `store` 那一支早就守着同一条规矩（只记实现类型、不记任何连接参数），
    这一支此前没守。生产路径不走这里（`bootstrap` 那条不传 client），
    所以它不是现网故障，是个埋着的坑——**判据要在它变成故障之前先站住**。

    怎样才会失败：把注入分支的日志改回照 `config` 打，四个字段任一出现即红。
    """
    with caplog.at_level(logging.INFO, logger="agent_runtime.adapters.outbound.cache_redis.factory"):
        build_cache_store(
            CacheConfig(
                endpoint_type="standalone",
                standalone=StandaloneConfig(
                    host="never-connected.internal", port=6399, database=7, timeout_ms=1234,
                ),
            ),
            client=fakeredis.aioredis.FakeRedis(),
        )
    log = " ".join(r.getMessage() for r in caplog.records)
    for claimed in ("host=never-connected.internal", "port=6399", "db=7", "timeout_ms=1234"):
        assert claimed not in log, f"注入客户端时日志仍照配置念了 {claimed}：{log}"
    assert "StandaloneRuntimeRedisClient" in log, f"实现标识仍要记：{log}"
    assert "注入" in log, f"日志要说清连接参数为什么不记：{log}"


def test_cluster_without_nodes_fails_with_diagnosable_error():
    """集群形态未配种子节点则装配失败，错误指明该项必填。

    期望值来源：上位规格 §5.1.1「集群模式必须配置至少一个 host:port 形式的 nodes」。

    **与上一条的对照**：库编号缺失或非零**不该**失败，节点缺失**必须**失败。
    两条边界方向相反，混淆任一条都会让部署在错误的地方受阻。
    """
    with pytest.raises(ValueError) as excinfo:
        build_cache_store(
            CacheConfig(endpoint_type="cluster", cluster=ClusterConfig(nodes=[]))
        )
    assert "nodes" in str(excinfo.value), "错误信息未指明缺失的是种子节点"


# ── 端口无 cas；一次性领取用 setnx，TTL 用 setex/expire ──────────────
def test_setnx_writes_only_when_absent():
    """setnx：键不存在才写（对齐 java）；单写者+亲和下用于一次性领取。"""
    async def run():
        s = _store()
        first = await s.setnx("k", b"v1", ttl_s=604800)
        second = await s.setnx("k", b"v2", ttl_s=604800)  # 已存在 → 拒
        return first, second, await s.get("k")

    first, second, value = asyncio.run(run())
    assert first is True and second is False
    assert value == b"v1"


def test_setex_applies_ttl():
    """setex：带过期写入（对齐 java）。"""
    async def run():
        s = _store()
        await s.setex("k", 100, b"v")
        return await s.get("k"), await s._client.ttl("k")

    value, ttl = asyncio.run(run())
    assert value == b"v"
    assert 0 < ttl <= 100


def test_externally_governed_write_leaves_no_expiry():
    """具名的外部治理写入**不设过期**——键的回收由外部统一管理。

    期望值来源：权威 `FEAT-003` §5.1.4「Todolist 存储不自行设置 Redis key TTL，
    不调用 `setex` 或 `expire`」。**不由被测代码推出**。

    **这条判据能失败**：把该方法改成带过期写入立刻转红（`ttl` 会从 -1 变成正数）。
    """
    async def run():
        s = _store()
        await s.write_externally_governed("todo:t1", b"payload")
        return await s._client.ttl("todo:t1")

    # -1 = 键存在但无过期；-2 = 键不存在
    assert asyncio.run(run()) == -1


# ---------------------------------------------- 判据一 · 命令面恰好十一项

#: 端口收窄后的完整命令面。**逐个列出而不是数个数**——数量相等而成员不同时，
#: 只比数量的断言照样绿。
_PORT_SURFACE = {
    "get", "set", "setex", "setnx", "delete", "exists",
    "delete_if_equals", "write_externally_governed", "mget", "scan", "aclose",
    # FEAT-003-STRUCT：九项带默认体的结构化命令与脚本执行（详设 §2.3.1）——
    # 闭集扩为 20 项；带默认体不等于「可选扩口」，清单照样锁死。
    "hset", "hget", "hdel", "hgetall", "sadd", "sismember", "srem",
    "hincrby", "eval",
}


def test_port_command_surface_is_exactly_the_narrowed_list():
    """端口暴露的方法集合与收窄后的清单**完全相等**，多一个少一个都红。

    期望值来源：上位规格「具体方法面由 L2 设计约束」与本仓总体设计的三项收窄条款
    ——**不由实现推出**，所以清单写死在上面而不是从端口反射出来再自比。

    **这条判据此前不存在**。详设 §12.1「判据一」逐字声称它在，实际全仓
    grep 不到任何锁方法集合的断言——于是端口从九项长到十项（加了 `aclose`）
    没有任何东西转红，文档口径一路停在「九项」，由外部缺口评估报告扫出。
    **声称有判据而实际没有，比没有判据更危险**：它让人以为这一面被守着。

    收窄的三条来由，去掉任一条都会让清单变样：
      - 不提供 CAS——端口层拿不到原子原语，对齐上游
      - 不提供「单独设过期」——过期必须与写入同命令，否则两步之间崩溃会留下永不过期的键
      - 具名的外部治理写入是**唯一**的无过期出口

    **这条判据能失败**：给端口加一个方法、删一个方法、或改一个方法名，立刻转红。
    """
    actual = {n for n in vars(RuntimeRedisClient) if not n.startswith("_")}
    assert actual == _PORT_SURFACE, (
        f"端口命令面与收窄清单不符——多出 {sorted(actual - _PORT_SURFACE)}，"
        f"缺少 {sorted(_PORT_SURFACE - actual)}"
    )
