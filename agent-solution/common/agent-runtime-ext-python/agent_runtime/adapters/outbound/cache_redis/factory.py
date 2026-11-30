# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""RuntimeRedisClient 装配工厂（FEAT-003 §4.1）。

按 endpoint_type 选实现（默认 standalone；未配 type 按 standalone——此处"单机兼容"指
standalone↔cluster 默认，非"无 Redis→单机 Redis"）。**未配 Redis 根本不调本 factory**
（in-memory 走 a2a-sdk，Feat-Func-003b §4.1）。装配失败不静默退回错误数据源。
"""
from __future__ import annotations

import logging
from dataclasses import dataclass, field
from typing import Any, Optional

from agent_runtime.adapters.outbound.cache_redis.resilient import (
    ResilientRuntimeRedisClient,
    RetryPolicy,
)
from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient
from agent_runtime.ports.secret import SecretValue

_logger = logging.getLogger(__name__)


#: 解密场景标识，传给注入的解密器供其按场景选密钥。对标 Java `CredentialSceneType.REDIS_PASSWORD`
#: （详设 §4.4 场景表「存储口令」）。字符串取值与 skillhub 的 `skill_hub` 同为 snake_case。
_REDIS_PASSWORD_SCENE = "redis_password"


#: Python `str.isspace()` 认作空白、而 Java `Character.isWhitespace` **不**认的**全部**四个码点
#: （逐码点枚举 U+0000–U+10FFFF 求差集得到，非抽样）：U+0085 换行符 NEL（Cc 控制字符、非分隔符）、
#: U+00A0/U+2007/U+202F 三个不间断空格（Zs 但 no-break）。上游 `RedisConnectionAssembler.buildRedisUrl`
#: 用 `String.isBlank`（逐字符 `Character.isWhitespace`）判空——以这些字符为口令的连接 Java 会照发，
#: 本侧若用 `str.strip()`/`isspace` 会误当空口令丢弃，故在此排除、逐字对齐上游判空集。
_JAVA_NON_WS = frozenset(map(chr, (0x85, 0xA0, 0x2007, 0x202F)))


def _blank_to_none(pwd: Optional[str]) -> Optional[str]:
    """对齐上游 `isBlank`（`Character.isWhitespace`）：空串、或全部字符都是 Java 空白，视同无口令返回
    None；否则**原样返回、不裁剪**（Java 判空用 isBlank、发送用原值）。Python `isspace()` 比 Java
    多认 `_JAVA_NON_WS` 三个不间断空格，故在此排除，逐字对齐上游判空集。"""
    if not pwd or all(c.isspace() and c not in _JAVA_NON_WS for c in pwd):
        return None
    return pwd


def _connection_password(secret: SecretValue, decryptor: Optional[Any]) -> Optional[str]:
    """把配置里的密文口令解成连接用明文。

    ``secret`` 承载**配置里写的值**（密文，或透传形态下就是明文）；空即未配口令，返回 ``None``
    （不带口令连接，与存量一致）。``decryptor`` 为空即透传（宿主写的就是明文，对齐 `PassthroughDecryptor`
    的语义，也是本 runtime「不自持解密能力」的默认路径，详设 §13）；非空则调它按 `REDIS_PASSWORD`
    场景解密。**解出的明文只在此处经 reveal 取出交给传输层，不落任何字段、不入日志。**

    **解密失败抛出，且消息不含密文、不含解密器自己的消息**：解密器的异常消息很可能把密文
    原样带出来，转出去等于把密文写进启动日志（详设 Feat-Func-000b §4.4.1「凭据解密错误只带字段路径
    与场景标识、不带密文」，DS-3af8783354e7）。姊妹消费点 skillhub `_decrypt` 同此防法。
    """
    cipher = secret.reveal()
    if not cipher:
        return None
    if decryptor is None:
        return _blank_to_none(cipher)
    try:
        plaintext = decryptor.decrypt(cipher, scene=_REDIS_PASSWORD_SCENE)
    except Exception as exc:  # noqa: BLE001  见文档字符串：断开因果链避免密文入日志
        raise ValueError(
            f"状态缓存口令解密失败（解密器抛出 {type(exc).__name__}，场景 {_REDIS_PASSWORD_SCENE}）。"
            f"配了密文却解不开等同于凭据配置态无效，不降级为不带口令"
        ) from None
    # 解密后明文经同一个 `_blank_to_none` 归一：空串或纯空白不发 AUTH、非空白原样发送。
    # 透传分支（上面 decryptor is None）走的是同一道闸，两条出口一致对齐上游 isBlank。
    return _blank_to_none(plaintext)


@dataclass(frozen=True)
class StandaloneConfig:
    host: str = "localhost"
    port: int = 6379
    database: int = 0
    timeout_ms: int = 3000
    # 配置里写的连接口令**密文**（透传形态下即明文）；连接时经注入的 CredentialDecryptor 解成明文。
    # 属性名与配置文档、环境桥（`REDIS_PASSWORD`）、上游 `RedisConnectionAssembler` 三方一致。
    # 类型是 SecretValue 而非 str——字符串化恒为掩码，使「口令不入日志」成为机制而非注释约定（判据 V10）。
    encrypted_password: SecretValue = field(default_factory=SecretValue)

    def __post_init__(self) -> None:
        # 类型标注拦不住运行时传进来的裸 str（配置加载器最可能这么干），在此归一。
        # 少了这一步，SecretValue 只是「调用方配合才生效」的约定，不是机制。
        object.__setattr__(self, "encrypted_password", SecretValue.of(self.encrypted_password))


@dataclass(frozen=True)
class ClusterConfig:
    nodes: list = field(default_factory=list)  # ["host1:6379", ...]；至少一个；database 忽略
    timeout_ms: int = 3000
    encrypted_password: SecretValue = field(default_factory=SecretValue)  # 同 StandaloneConfig

    def __post_init__(self) -> None:
        object.__setattr__(self, "encrypted_password", SecretValue.of(self.encrypted_password))


@dataclass(frozen=True)
class CheckpointerConfig:
    """统一过期时间：属性名对齐上游 `openjiuwen.service.middleware.checkpointer.ttl-seconds`。

    即 `MiddlewareProperties` 的 `checkpointer.ttlSeconds`，
    上游以同一属性驱动 Task 存储与 checkpointer。

    `redis_ref` 对齐上游 `openjiuwen.service.middleware.checkpointer.redis-ref`
    （`MiddlewareProperties` 的 `Checkpointer.redisRef`）：指向 `middleware.redis.<ref>`
    命名端点映射里的某个端点，默认 `default`。装配层（`cache_wiring`）按它解析端点；
    本工厂只消费解析后的 `endpoint_type`/`standalone`/`cluster`，不读 `redis_ref`。
    沿革见台账 NAR-0272。
    """

    ttl_seconds: int = 604800
    #: 空串=未显式配置（装配层据此区分「显式写了 redis-ref: default」与「没写」，
    #: 前者要求命名端点映射存在，后者走扁平兼容）；装配层归一时空串按 `default` 查端点。
    redis_ref: str = ""


@dataclass(frozen=True)
class CacheConfig:
    endpoint_type: str = "standalone"  # standalone | cluster；未配=standalone
    checkpointer: CheckpointerConfig = field(default_factory=CheckpointerConfig)
    standalone: StandaloneConfig = field(default_factory=StandaloneConfig)
    cluster: ClusterConfig = field(default_factory=ClusterConfig)
    retry: RetryPolicy = field(default_factory=RetryPolicy)  # Redis DFX：有界重试+退避（§3）


def _legacy_cluster_retry_off() -> dict:
    """redis-py 5.x 的集群命令外层另按 `cluster_error_retry_attempts`（默认 3）重试，不看 `retry`。

    6.0 起该参数废弃、外层改读 `retry` 的次数（再传会告警），故只在 5.x 上一并清零。依赖下限是 5.0，
    不清零时非幂等命令（`hincrby`、`eval`）在连接错误后会被库重发至多 3 次（独立检视 2026-10-26 在 5.0.0 上实测进执行层 4 次）。
    """
    import redis  # redis 绑定隔离在本 adapter

    return {"cluster_error_retry_attempts": 0} if int(redis.__version__.split(".")[0]) < 6 else {}


def build_cache_store(
    config: CacheConfig,
    *,
    client: Optional[Any] = None,
    store: Optional[Any] = None,
    decryptor: Optional[Any] = None,
):
    """构造 RuntimeRedisClient。

    优先级：``store`` 注入（集成方封装组件经 bootstrap SPI Bean 装配替换，§4.1；不新增
    endpoint_type）> ``client`` 注入（包装为 standalone，测试/自定义客户端）> 按配置建
    redis.asyncio 客户端。装配失败给可诊断错误，不静默退回错误数据源。

    ``decryptor``：注入的凭据解密器（有 ``decrypt(ciphertext, *, scene)``）。仅在**本工厂自建**
    客户端时用来把 ``encrypted_password`` 解成连接明文；不传即透传（宿主写的就是明文，详设 §13）。
    注入 ``client``／``store`` 时连接参数不由本工厂决定，解密器也不参与。

    原生实现一律裹上 `ResilientRuntimeRedisClient`（数据视图 §3 DFX：有界重试+退避+
    fail-fast、不静默降级）。注入的 ``store`` 是客户自带 Bean，其 DFX 由客户负责，不代包。
    """
    if store is not None:
        # 启动策略日志：只记实现类型，不记任何连接参数（客户 Bean 的配置不属 runtime）。
        _logger.info("RuntimeRedisClient 采用注入的客户 Bean：%s", type(store).__name__)
        return store  # 集成方封装/自定义 RuntimeRedisClient 直接采用（bootstrap 注入的 Bean）
    # **注入了客户端时，连接参数不是我们建的，就不能照配置念一遍。**
    #
    # 这一支没有生产调用方（生产走 `bootstrap/cache_wiring.py`，不传 `client`），
    # 但它是个埋着的坑：日志会照 `config` 打出 host／port／db／timeout，
    # 而客户端是别处按别的参数建的——**读日志的人会拿它当生效值**。
    # 注入 `store` 那一支早就守着同一条规矩（「只记实现类型，不记任何连接参数」），
    # 这两支照同一条办。
    injected_client = client is not None
    endpoint_type = config.endpoint_type or "standalone"
    if endpoint_type == "standalone":
        if client is None:
            import redis.asyncio as aioredis  # redis 绑定隔离在本 adapter
            from redis.asyncio.retry import Retry
            from redis.backoff import NoBackoff

            standalone = config.standalone
            client = aioredis.Redis(
                host=standalone.host or "localhost",
                port=standalone.port,
                db=standalone.database,
                password=_connection_password(standalone.encrypted_password, decryptor),
                socket_timeout=standalone.timeout_ms / 1000.0,
                # **客户端库自带重试清零**（CL-d594f9dd3008：框架不自动重试）：redis-py 默认
                # 对连接/超时错误自带 10 次重试，不显式归零时，非幂等命令（`hincrby`/`eval`）
                # 在「发出后、应答前」断连会被库重发——而库这一层对命令是否幂等无从区分，
                # 所以直接全部清零；重试只由 `ResilientRuntimeRedisClient` 那层做（且默认不重试）。
                retry=Retry(NoBackoff(), 0),
            )
        # 启动策略日志（§3.4）：endpoint type + 适配实现 + **非敏感**配置摘要。
        # host/port/db 是排障必需；password 永不出现——脱敏基线先于一切便利。
        #
        # **超时也在权威点名的清单里**：`CL-d661dc35f6f3` 逐项列出「endpoint type、连接引用、
        # host/port 或集群节点摘要、database、**timeout**、适配实现标识」。
        # 超时值是排查「连不上还是连上了很慢」时第一个要看的数。沿革见台账 NAR-0273。
        if injected_client:
            _logger.info(
                "RuntimeRedisClient 装配：endpoint_type=standalone 实现=%s "
                "客户端由调用方注入（连接参数不由本工厂决定，故不记）"
                " 重试策略=%d次/退避%.3fs起",
                StandaloneRuntimeRedisClient.__name__,
                config.retry.max_attempts, config.retry.base_delay_s,
            )
        else:
            _logger.info(
                "RuntimeRedisClient 装配：endpoint_type=standalone 实现=%s host=%s port=%d db=%d "
                "timeout_ms=%d 重试策略=%d次/退避%.3fs起",
                StandaloneRuntimeRedisClient.__name__, config.standalone.host,
                config.standalone.port, config.standalone.database,
                config.standalone.timeout_ms,
                config.retry.max_attempts, config.retry.base_delay_s,
            )
        return ResilientRuntimeRedisClient(
            StandaloneRuntimeRedisClient(client), policy=config.retry
        )
    if endpoint_type == "cluster":
        from agent_runtime.adapters.outbound.cache_redis.cluster import ClusterRuntimeRedisClient

        if client is None:
            from redis.asyncio.cluster import (
                ClusterNode,
                RedisCluster,  # redis 绑定隔离在本 adapter
            )
            from redis.asyncio.retry import Retry
            from redis.backoff import NoBackoff

            cluster = config.cluster
            if not cluster.nodes:
                raise ValueError("cache.cluster.nodes 为空：集群模式至少需一个节点")
            nodes = []
            for node in cluster.nodes:  # "host:port"；按**最后一个**冒号分割，兼容 IPv6（对齐 Java lastIndexOf）
                host, _, port = node.rpartition(":")
                host = host.strip("[]")  # IPv6 字面量 `[::1]` 去方括号，socket 才解析得了
                nodes.append(ClusterNode(host, int(port or 6379)))
            client = RedisCluster(
                startup_nodes=nodes,
                password=_connection_password(cluster.encrypted_password, decryptor),
                socket_timeout=cluster.timeout_ms / 1000.0,
                # 同 standalone：客户端库自带重试清零（CL-d594f9dd3008），理由见单机支注释。
                retry=Retry(NoBackoff(), 0),
                **_legacy_cluster_retry_off(),
            )
        # **集群形态下 database 被忽略，这件事要说出来**（权威
        # `Technical-AF/docs/develop/02-features/`CL-7ed153ceb4c6``
        #「database 仅作为单机模式兼容配置：单机模式继续生效，集群模式忽略且不作为
        # 启动失败条件；**集群模式下非 0 database 应产生非敏感 ignored 诊断提示**」；
        # 同文的 `CL-d661dc35f6f3` 在启动日志清单里重申一次，`CL-656ccf72b06d` 要求测试覆盖「不失败**且有 ignored
        # 诊断提示**」）。
        #
        # **为什么必须提示而不是静默忽略**：配了非 0 库编号的部署方，其意图是把数据放进
        # 那个库。集群下这个意图不成立，而静默忽略时读数与「配了 0」完全一样——
        # 部署方会以为自己配的生效了，直到去那个库里找数据才发现空的。
        # 我方详设 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-003b-agent-task-state-cache.md` 的 `§2.3.2`
        # 把权威那一行的三点读成了两点（生效、不失败），漏的正是这第三点。
        #
        # 取值来自单机段——集群配置本身没有库编号字段（`ClusterConfig`），
        # 非零库编号只可能残留在那里。
        ignored_database = config.standalone.database
        if ignored_database:
            _logger.info(
                "RuntimeRedisClient 装配：endpoint_type=cluster 下 database=%d 被忽略"
                "（database 仅单机形态生效，集群形态不参与客户端创建，也不作为启动失败条件）",
                ignored_database,
            )
        # **集群摘要只记节点数，不记节点地址**。
        #
        # 权威点名的是「host/port 或**集群节点摘要**」，散文两可；上游实现给了答案——
        # 其 `RedisConnectionAssembler.safeSummary` 的集群分支只输出 `nodes=<数量>`，
        # 单机分支才输出 `host`/`port`。本仓详设同样两处写明「节点摘要只记数量不记地址
        # ——地址属部署拓扑，记进日志会随日志外流」。
        #
        # 排障要节点清单时看配置文件——它本来就是配置的原文。沿革见台账 NAR-0274。
        if injected_client:
            _logger.info(
                "RuntimeRedisClient 装配：endpoint_type=cluster 实现=%s "
                "客户端由调用方注入（连接参数不由本工厂决定，故不记）"
                " 重试策略=%d次/退避%.3fs起",
                ClusterRuntimeRedisClient.__name__,
                config.retry.max_attempts, config.retry.base_delay_s,
            )
        else:
            _logger.info(
                "RuntimeRedisClient 装配：endpoint_type=cluster 实现=%s 节点数=%d "
                "timeout_ms=%d 重试策略=%d次/退避%.3fs起",
                ClusterRuntimeRedisClient.__name__, len(config.cluster.nodes),
                config.cluster.timeout_ms,
                config.retry.max_attempts, config.retry.base_delay_s,
            )
        return ResilientRuntimeRedisClient(
            ClusterRuntimeRedisClient(client), policy=config.retry
        )
    # 装配失败给可诊断错误，不静默退回（§4.1）
    _logger.error("RuntimeRedisClient 装配失败：未知 endpoint_type=%r", endpoint_type)
    raise ValueError(f"未知 cache.endpoint_type: {endpoint_type!r}")
