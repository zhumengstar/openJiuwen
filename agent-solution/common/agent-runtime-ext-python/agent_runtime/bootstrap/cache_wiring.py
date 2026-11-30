# coding: utf-8

"""状态缓存的装配：把配置接到 A2A 组合根，**让配置文件真的生效**。

## 它补的是哪一段

`RuntimeRedisClient` 的工厂、`RedisTaskStore`、推送回调缓存三件都早已在位，
断的是把它们接起来的那一节——工厂在仓内**零生产调用方**，于是按详设 §6「配置模型」
写一份 `openjiuwen.service.middleware.*` 的 YAML **不会让 Redis 接入生效**：
配置模型在代码里是死配置，启用 Redis 完全依赖宿主自己把
「加载配置 → 建客户端 → 包成 TaskStore → 注入组合根」这条链拼对。

上游没有这个缺口，因为 Spring 用条件装配替宿主拼好了——
`RedisMiddlewareAutoConfiguration` 上挂着
`@ConditionalOnProperty(prefix = "openjiuwen.service.middleware.checkpointer",
name = "type", havingValue = "redis")`，配置里写了就自动建 Bean。
本模块是它在无框架 Python 侧的对等物。

## 装配开关：配置里出现该段即启用

不新增开关字段。**判据是「配置来源里有没有 `middleware` 这一段」**——
出现即按它建客户端，缺席即返回空、不建、不连。

为什么不用「配了 host 就算配了」：扁平兼容形态的连接参数都有默认值
（扁平 `StandaloneConfig` 的 `host` 默认 `localhost`），分不出「部署方写了 localhost」
与「部署方什么都没写」。而按段存在性判，两种情形泾渭分明，且与详设示例逐字对应——
示例里有这一段，宿主抄了就生效。

注：映射形态的命名端点 `_Endpoint.host` **不默认 `localhost`**（默认空串），
standalone 端点缺 host 即装配失败，对齐上游 `RedisConnectionAssembler.resolveEndpoint`；
段存在性判据只依赖扁平 `StandaloneConfig` 的默认值，与端点默认值无关。

**存量 `.env` 也算开启**：配置来源里没有这一段、而存量 `REDIS_HOST` 给了时，按存量
`REDIS_*` 归一成扁平形态装配（`_legacy_middleware`）。v0.1.1 按这组变量建 Task 存储，
升级方原样搬 `.env` 时不认它，组合根就静默退回进程内存储、续接跨重启丢失。

## 未配置时不构造、不连接

与 `state_store_wiring` 同一条纪律：配置没开却建了连接，等于在一个不该用 Redis
的部署里占着连接数；而缓存缺席时组合根本来就会退回 a2a-sdk 的进程内 TaskStore。
"""
from __future__ import annotations

import asyncio
import dataclasses
import inspect
import logging
import sys
from typing import Any, Dict, List, Optional, Sequence, Tuple

from agent_runtime.adapters.outbound.cache_redis.factory import (
    CacheConfig,
    CheckpointerConfig,
    ClusterConfig,
    RetryPolicy,
    StandaloneConfig,
    build_cache_store,
)
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, _canonical_key
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.bootstrap.errors import ExtensionLoadError
from agent_runtime.bootstrap.extension_wiring import resolve_credential_decryptor
from agent_runtime.bootstrap.legacy_compat import env_bridge
from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.ports.secret import SecretValue

_logger = logging.getLogger(__name__)

#: 配置里承载状态缓存的段名。剥掉根前缀之后的路径即 `middleware`，
#: 与详设 §6.1 的 `openjiuwen.service.middleware.*` 逐字对应
#: （根前缀由 `ConfigLoader` 统一剥离，见其 `_FILE_ROOT_PATH`）。
SECTION = "middleware"


@dataclasses.dataclass(frozen=True)
class _Endpoint:
    """`middleware.redis.<ref>` 命名端点的一项（权威 §3.2 的扁平端点定义）。
    连接参数在端点内扁平同级，由 `type` 决定哪些生效；键的横杠写法由加载器归一
    （`timeout-ms`→`timeout_ms`、`encrypted-password`→`encrypted_password`）。"""

    type: str = ""  # standalone | cluster；空=未配 type，按 standalone 兼容解析
    # **不默认 localhost**（对齐 Java resolveEndpoint：standalone 缺 host 即拒绝）；
    # 空串在归一化时判为「未配 host」而报错，不静默连到本机。
    host: str = ""
    port: int = 6379
    database: int = 0
    # 参数化为 List[str]：加载器对声明为 List 的字段，遇字符串值即报「应为列表」（loader `_coerce`），
    # 挡住「环境变量把集群节点写成逗号串」被逐字符展开的误配（集群节点须写进配置文件的 YAML 列表）。
    nodes: List[str] = dataclasses.field(default_factory=list)
    timeout_ms: int = 3000
    # 与 StandaloneConfig 同：类型是 SecretValue，字符串化恒为掩码。
    encrypted_password: SecretValue = dataclasses.field(default_factory=SecretValue)

    def __post_init__(self) -> None:
        object.__setattr__(self, "encrypted_password", SecretValue.of(self.encrypted_password))


@dataclasses.dataclass(frozen=True)
class _Mw:
    """`middleware` 段的完整绑定。**一个绑定类含全部键**——映射形态（`redis` 映射 +
    `checkpointer.redis-ref`，权威 §3.2）与扁平兼容形态（`endpoint_type`/`standalone`/
    `cluster`）同处一类，避免两个绑定类互相把对方的键报成「未声明的键」。
    **必须定义在模块级**（`get_type_hints` 在模块 globals 里解注解）。"""

    # 映射形态（权威 §3.2，本体为主）
    redis: Dict[str, _Endpoint] = dataclasses.field(default_factory=dict)
    checkpointer: CheckpointerConfig = dataclasses.field(default_factory=CheckpointerConfig)
    # 扁平兼容形态（本体兼容读取，Feat-Func-003b §6.2、§13）。沿革见台账 NAR-0551。
    endpoint_type: str = ""  # 空=未给扁平形态
    standalone: StandaloneConfig = dataclasses.field(default_factory=StandaloneConfig)
    cluster: ClusterConfig = dataclasses.field(default_factory=ClusterConfig)
    retry: RetryPolicy = dataclasses.field(default_factory=RetryPolicy)


@dataclasses.dataclass(frozen=True)
class _Section:
    """真绑用。**必须定义在模块级**——见 `_Mw`。"""

    middleware: _Mw = dataclasses.field(default_factory=_Mw)


# 对齐上游 RedisConnectionAssembler 的默认与类型常量（同名同值）。
_DEFAULT_PORT = 6379
_DEFAULT_TIMEOUT_MS = 3000
_TYPE_STANDALONE = "standalone"
_TYPE_CLUSTER = "cluster"


def _normalized_ref(ref: str) -> str:
    """对齐上游 `RedisConnectionAssembler.normalizedRef`：空白裁成 `default`，否则去首尾空白。

    宿主写 `redis-ref: " primary "` 与 `redis-ref: primary` 必须解析到同一端点。
    """
    trimmed = (ref or "").strip()
    return trimmed or "default"


def _resolve_endpoint_type(raw_type: str, ref: str) -> str:
    """对齐上游 `RedisConnectionAssembler.resolveEndpointType`：空白按 standalone，
    否则去空白后必须是 standalone/cluster，其余显式报错（不静默当 standalone）。"""
    normalized = (raw_type or "").strip()
    if not normalized:
        return _TYPE_STANDALONE
    if normalized in (_TYPE_STANDALONE, _TYPE_CLUSTER):
        return normalized
    raise ValueError(
        f"middleware.redis.{ref}.type 不支持：{normalized}（支持 standalone、cluster）"
    )


def _resolve_nodes(endpoint: "_Endpoint", ref: str) -> List[str]:
    """对齐上游 `RedisConnectionAssembler.clusterNodes`/`validateClusterNode`/`parseNode`：
    逐项去空白、跳过空白项，并**校验 host:port 格式**（host 非空、port 为正整数）。

    上游按最后一个冒号分割（`lastIndexOf(':')`，兼容 IPv6 如 `[::1]:6379`），要求冒号位置
    大于 0（host 非空）、不在末位（port 非空），且 port 解析为正整数；否则抛「须 host:port 格式」。
    不校验格式时下游工厂 `node.rpartition(":")` + `int(port or 6379)` 会把 `"c1"` 静默补成
    port=6379、把 `"c1:0"` 收成 0，与上游行为不一致（DP-5）。

    再挡一道手构 `_Endpoint(nodes="...")`（绕过加载器列表校验）的误用：nodes 为字符串
    时报错，避免落到逐字符展开。加载器路径已在绑定期把字符串值拒成「应为列表」。
    """
    raw = endpoint.nodes
    if isinstance(raw, str):
        raise ValueError(
            f"middleware.redis.{ref}.nodes 必须是列表；环境变量表达不了集群节点，请写进配置文件的 YAML 列表"
        )
    out: List[str] = []
    for node in raw:
        text = str(node).strip()
        if not text:
            continue
        # 对齐 Java parseNode：按最后一个冒号分割，host 非空、port 为正整数
        colon = text.rfind(":")
        port_text = text[colon + 1:] if 0 < colon < len(text) - 1 else ""
        if colon <= 0 or not port_text.isdigit() or int(port_text) <= 0:
            raise ValueError(
                f"middleware.redis.{ref}.nodes 的节点须为 host:port 格式"
                f"（host 非空、port 为正整数）：{text!r}"
            )
        out.append(text)
    return out


def _resolve_cache_config(mw: _Mw) -> CacheConfig:
    """把 `middleware` 段解析成工厂消费的内部接入配置 `CacheConfig`。

    **映射形态优先**（权威 §3.2）：`redis` 映射非空时，按 `checkpointer.redis-ref`
    （空白归一为 `default`）取命名端点，端点内 `type`/`host`/`port`/`database`/`nodes`/
    `timeout-ms`/`encrypted-password` 经与上游 `RedisConnectionAssembler.resolveEndpoint`
    一致的归一化解进 `CacheConfig`：引用/类型去空白、非正端口与超时恢复默认、负 database 归零、
    standalone 缺 host 即报错、standalone 不消费 nodes、cluster 不消费 host。引用不存在即
    **装配失败**、不静默退回默认端点。

    **扁平兼容形态**（本体兼容读取，Feat-Func-003b §13；补丁机制够不到配置来源，故在本体）：
    `redis` 映射为空时读旧的 `endpoint_type`/`standalone`/`cluster`——已 shipped 的宿主
    照旧模板配的键仍生效。两形态同时出现时映射优先（`redis` 非空即走映射，扁平被忽略）。

    **空映射 + 显式 redis-ref**：宿主写了 `redis-ref`（哪怕显式写 `default`）却没写 `redis`
    映射，意图的端点根本不存在——不能静默退回扁平 localhost，报错（对齐上游 resolve 找不到即抛）。
    「显式写了」按原始值是否为空判：`redis_ref` 绑定默认空串，空串=未显式配置、走扁平；
    非空（含 `default`）=显式选了命名端点，必须有映射。只判 `ref != "default"` 分不出
    「显式写 default」与「没写」，会把显式 default 静默当成扁平 localhost（镜像评审严重项）。

    `checkpointer`（含 `ttl_seconds`）与 `retry` 在 `middleware` 级共享，两形态同取。
    """
    raw_ref = mw.checkpointer.redis_ref or ""
    ref_explicit = bool(raw_ref.strip())
    ref = _normalized_ref(raw_ref)
    if mw.redis:
        if mw.endpoint_type:
            # 两形态并存：映射优先、扁平被忽略。静默丢弃会表现为「配了没生效、不报错」，
            # 故明确告警。沿革见台账 NAR-0552。
            _logger.warning(
                "同时配置了命名端点映射 middleware.redis.<ref> 与扁平 middleware.endpoint_type=%s；"
                "映射形态优先，扁平的 endpoint_type/standalone/cluster 被忽略",
                mw.endpoint_type,
            )
        endpoint = mw.redis.get(ref)
        if endpoint is None:
            raise ValueError(
                f"middleware.checkpointer.redis-ref={ref!r} 指向不存在的命名端点；"
                f"已配置的端点：{sorted(mw.redis)}"
            )
        return _endpoint_to_cache_config(endpoint, ref, mw)
    if ref_explicit:
        # 空映射但显式配了 redis-ref（含显式 default）：意图的命名端点缺失，不静默退回扁平默认
        raise ValueError(
            f"middleware.checkpointer.redis-ref={ref!r} 指向的命名端点未配置（redis 映射为空）"
        )
    return CacheConfig(
        endpoint_type=mw.endpoint_type or _TYPE_STANDALONE,
        checkpointer=mw.checkpointer,
        standalone=mw.standalone,
        cluster=mw.cluster,
        retry=mw.retry,
    )


def _endpoint_to_cache_config(endpoint: "_Endpoint", ref: str, mw: _Mw) -> CacheConfig:
    """单个命名端点 → `CacheConfig`，归一化逐项对齐上游 `resolveEndpoint`。

    standalone 分支只填 `standalone`（cluster 留默认空，不消费 nodes）；cluster 分支只填
    `cluster`（standalone 留默认，不消费 host）——与上游单机/集群互斥的装配一致。
    """
    etype = _resolve_endpoint_type(endpoint.type, ref)
    port = endpoint.port if endpoint.port > 0 else _DEFAULT_PORT
    database = endpoint.database if endpoint.database >= 0 else 0
    timeout_ms = endpoint.timeout_ms if endpoint.timeout_ms > 0 else _DEFAULT_TIMEOUT_MS
    if etype == _TYPE_CLUSTER:
        return CacheConfig(
            endpoint_type=_TYPE_CLUSTER,
            checkpointer=mw.checkpointer,
            # 集群不消费 host/port，但**保留归一后的 database** 供工厂产出「集群下 database 被忽略」
            # 的诊断（`ClusterConfig` 无 database 字段，工厂从 `config.standalone.database` 读该诊断值；
            # 权威 CL-7ed153ceb4c6/CL-d661dc35f6f3/CL-656ccf72b06d 要求非零 database 有 ignored 提示）。
            # 丢成默认 0 则部署方配的非零库号静默消失、诊断不触发（镜像评审严重项）。
            standalone=StandaloneConfig(database=database),
            cluster=ClusterConfig(
                nodes=_resolve_nodes(endpoint, ref),
                timeout_ms=timeout_ms,
                encrypted_password=endpoint.encrypted_password,
            ),
            retry=mw.retry,
        )
    host = (endpoint.host or "").strip()
    if not host:
        raise ValueError(
            f"middleware.redis.{ref}.host 在 type=standalone 时必填（对齐上游 "
            f"RedisConnectionAssembler.resolveEndpoint：缺失或空白 host 即拒绝）"
        )
    return CacheConfig(
        endpoint_type=_TYPE_STANDALONE,
        checkpointer=mw.checkpointer,
        standalone=StandaloneConfig(
            host=host,
            port=port,
            database=database,
            timeout_ms=timeout_ms,
            encrypted_password=endpoint.encrypted_password,
        ),
        cluster=ClusterConfig(),
        retry=mw.retry,
    )


@dataclasses.dataclass(frozen=True)
class _Presence:
    """只判段存在性。**取 `Optional[dict]` 而不是配置类**——
    配置类带默认值，绑完之后「没配」与「配成默认值」长得一模一样。"""

    middleware: Optional[dict] = None


@dataclasses.dataclass(frozen=True)
class _TtlMw:
    """只为取过期时间绑 `middleware`：`checkpointer` 真绑，其余键声明为 `object`、加载器原样放行不转换不校验（声明成
    `dict` 时加载器仍会判「应为对象」，第 19 轮全量检视实测）——采用插件或宿主注入的存储时
    端点参数对它们无意义（详设 003b §4.1.1「采用插件时不解析 `redis.<ref>` 端点」），取过期时间不能因为端点写错而让装配失败
    （全量镜像检视 2026-10-28 实测）。键与 `_Mw` 一一对应，免得把它认得的键报成「未声明的键」。"""

    checkpointer: CheckpointerConfig = dataclasses.field(default_factory=CheckpointerConfig)
    redis: Optional[object] = None
    endpoint_type: Optional[object] = None
    standalone: Optional[object] = None
    cluster: Optional[object] = None
    retry: Optional[object] = None


@dataclasses.dataclass(frozen=True)
class _TtlSection:
    """取过期时间用。**必须定义在模块级**——见 `_Mw`。"""

    middleware: _TtlMw = dataclasses.field(default_factory=_TtlMw)


def _section_given(sources: Sequence[ConfigSource]) -> bool:
    return bool(ConfigLoader().load(_Presence, sources=tuple(sources)).middleware)


def _legacy_middleware() -> Optional[_Mw]:
    """存量 `.env` 的 `REDIS_*`（经 `env_bridge.cache_settings`）归一成的扁平段；没给 `REDIS_HOST` 即空。

    v0.1.1 按 `REDIS_HOST`／`REDIS_PORT`／`REDIS_DB`／`REDIS_PASSWORD` 连 Redis，按 `REDIS_SESSION_TTL`
    定 Task 存储的过期时间（Feat-Func-003b 附录 A 对外兼容行）。配置来源没有非空的 `middleware` 段
    （缺席、写成空值都算没有）时采用，不与配置来源逐项混合。
    """
    bridged = env_bridge.cache_settings()
    standalone = dict(bridged.get("standalone") or {})
    if not standalone.get("host"):
        return None
    standalone["encrypted_password"] = SecretValue(standalone.get("encrypted_password") or "")
    return _Mw(
        standalone=StandaloneConfig(**standalone),
        checkpointer=CheckpointerConfig(**(bridged.get("checkpointer") or {})),
    )


def _middleware(sources: Sequence[ConfigSource]) -> Tuple[_Mw, str]:
    """`middleware` 段与它的形态名：配置来源给了就用配置来源，否则取存量 `.env`，都没有即默认值。"""
    if _section_given(sources):
        mw = ConfigLoader().load(_Section, sources=tuple(sources)).middleware
        form = f"命名端点(redis-ref={mw.checkpointer.redis_ref or 'default'})" if mw.redis else "扁平兼容"
        return mw, form
    return _legacy_middleware() or _Mw(), "存量环境变量 REDIS_*"


def cache_section_configured(sources: Sequence[ConfigSource] = ()) -> bool:
    """配置来源里是否出现了**非空**的状态缓存段；没有时，存量 `REDIS_HOST` 给了也算。

    段写成空值且无子项（`middleware:` / `middleware: {}`）视同未配置：不建客户端、
    不发现插件、不产生装配日志（接入指南据此提示至少写 `checkpointer.redis-ref`）。视同未配置的段与缺席同口径：
    存量 `REDIS_HOST` 给了时按存量装配。
    """
    return _section_given(sources) or _legacy_middleware() is not None


def build_cache_if_configured(
    sources: Sequence[ConfigSource] = (),
    *,
    decryptor: Optional[Any] = None,
    store: Optional[Any] = None,
) -> Optional[RuntimeRedisClient]:
    """按配置建缓存客户端；没有非空的 `middleware` 段、存量 `REDIS_HOST` 也没给时返回空。

    **顶层导入配置类与工厂不会拉进 redis**：三个适配件（单机／集群／韧性层）
    顶部只依赖端口与标准库，`redis.asyncio` 由工厂在函数内惰性导入。
    所以缺 redis 依赖的部署只要不配这一段，仍然连导入都不会发生。

    参数 ``decryptor``：调用方已解析好的共享凭据解密器。给了就用同一个实例（对齐上游把
    **同一个** `CredentialDecryptor` Bean 注入各适配件的语义）；未给（默认 `None`）时本函数
    按同一份配置解析一次，供单独调用本入口的宿主使用。

    参数 ``store``：宿主直接注入的存储实现（须实现 `RuntimeRedisClient`）。给了就
    **原样采用，不解析 `redis.<ref>` 端点**（连接参数对插件无意义，段存在性只用来
    表示「启用缓存」）；缺席才按配置建。
    """
    if not cache_section_configured(sources):
        _logger.debug("未配置 %s 段，状态缓存不装配", SECTION)
        return None

    if store is not None:
        # 宿主注入：只记实现类型，不记任何连接参数（与工厂 `build_cache_store` 注入支同口径）。
        _logger.info("RuntimeRedisClient 采用宿主注入的存储实现：%s", type(store).__name__)
        return store

    mw, form = _middleware(sources)
    config = _resolve_cache_config(mw)
    # 凭据解密器按同一份配置解析（对齐上游 Spring 把共享 CredentialDecryptor Bean 注入
    # RedisConnectionAssembler 的自动装配）：宿主未配解密器即透传，encrypted_password 当明文用。
    if decryptor is None:
        decryptor = resolve_credential_decryptor(ConfigLoader().load(RuntimeConfig, sources=tuple(sources)))
    _logger.info("状态缓存按配置装配：endpoint_type=%s 配置形态=%s", config.endpoint_type, form)
    return build_cache_store(config, decryptor=decryptor)


def _discover_customer_redis_client() -> Optional[Any]:
    """解析一次入口点发现：有客户存储实现即按名字取第一个直接采用（同名再按来源标识；本扩展点读不到优先级、一律缺省值，
    详设 003b §4.1.1），无则返回空。

    **不用 `resolve_extension`**（那是读 `runtime.extensions.<扩展点>.impl` 的配置驱动
    解析）：本扩展点不读那份配置，只认包元数据。多个实现时按名字取第一个（同名再按来源标识）并
    告警、列出全部（不判不唯一：单一部署单一实现由接入指南约定，部署方自检）。
    采用插件时不解析 `redis.<ref>` 端点——连接参数对插件无意义。

    **不裹韧性层**：插件自带 DFX，由插件作者负责（与 `build_cache_store` 对注入
    `store` 的同一条约定）。加载失败、返回空实例、指向函数或类对象本身，均在此抛
    `AssemblyError` 语义的装配错误，启动失败，不退回默认实现（CL-765762cd73e4）。
    """
    from agent_runtime.bootstrap.registry import ExtensionRegistry  # 惰性：避免无插件部署多出导入链

    registry = ExtensionRegistry()
    #: **本扩展点不用优先级**（详设 003b §4.1.1、§12.1 判据十四）：按名字、同名再按来源标识排。通用发现件按
    #: （优先级、名字、来源）排，真实入口点不带优先级、一律缺省值时两者相同；条目带了优先级时不同（第 19 轮全量检视实测）。
    entries = sorted(registry.discover("redis_client"), key=lambda e: (e.name, e.source))
    if not entries:
        return None
    if len(entries) > 1:
        _logger.warning(
            "发现多个客户存储实现，按名取第一个 %s（全部名称：%s）；"
            "单一部署单一实现由接入指南约定，代码侧不判不唯一",
            entries[0].name, [e.name for e in entries],
        )
    else:
        _logger.info("入口点发现客户存储实现：%s", entries[0].name)
    name = entries[0].name
    load_error: Optional[ExtensionLoadError] = None
    failure: Optional[str] = None
    try:
        #: 加载**已按名字排好、取第一个**的那一条，不再按名字回 `resolve`：后者经 `select` 在同名条目里又按优先级选，
        #: 本扩展点「不用优先级、同名按来源标识」的规则会被它推翻（第 21 轮镜像检视实测）。
        instance = registry.load(entries[0])
    except ExtensionLoadError as exc:
        #: **只带异常类型，不转发插件异常的正文**：正文是第三方文字，口令可以任意写法出现在里面（连接串、
        #: 键值、JSON、嵌套对象、自然语言），遮蔽规则穷举不尽，而详设「口令、密文、令牌不出现在任何日志与
        #: 异常信息中」是绝对承诺。失败原因由异常类型名承担（`CL-765762cd73e4`「报错带失败原因与实现标识」）；
        #: 没有原因链时正文是加载件自己写的，照常带出。重新抛出放在 except 之外，不留原因链——宿主打印异常时，
        #: 链上的原文同样会出来。
        cause = exc.__cause__
        failure = str(exc) if cause is None else (
            f"入口点 {name!r} 加载或实例化失败：{type(cause).__name__}（插件异常正文可能含凭据，不转发；排障看插件自身日志）"
        )
        load_error, instance = exc, None
    if failure is None and instance is None:
        failure = f"入口点 {name!r} 解析出的客户存储实现为空实例"
    if failure is None and (isinstance(instance, type) or inspect.isfunction(instance)):
        failure = f"入口点 {name!r} 指向函数或类对象本身（实得 {type(instance).__name__}），不是可用的存储实例"
    if failure is not None:
        _logger.error("客户存储实现装配失败（实现标识 %s）：%s；启动失败、不退回默认实现", name, failure)
        if load_error is not None:
            raise ExtensionLoadError(f"{failure}（实现标识 {name!r}）；启动失败、不退回默认实现")
        raise ValueError(f"{failure}，启动失败、不退回默认实现")
    _logger.info(
        "RuntimeRedisClient 采用入口点发现的实现：%s（实现标识：%s）",
        type(instance).__name__, entries[0].name,
    )
    return instance


def close_now(target: Any, *, keep: Optional[set] = None) -> None:
    """装配半途失败时在**同步**上下文里收回一个已建的异步资源（`aclose` 是协程，装配是同步的）。

    `target` 是带 `aclose` 的资源，没有即无事可做；不收可调用对象（基座公开方法不含可调用对象参数，Func-000b §12.1
    V4），宿主手里只有关闭协程函数时自己包成带 `aclose` 的对象再交来。缓存装配与参考宿主共用这一份
    （两处各写一份时，参考宿主那份漏了下面的脱敏与防盖住，镜像检视 2026-10-27 实测）。

    - 没有在跑的事件循环（应用工厂在启动前被同步调用，这是常态）：起一个循环关掉它并等完；
    - 已有在跑的事件循环（宿主在协程里调用装配）：本线程不能阻塞等那个循环，关闭交给**这个循环**——插件资源多半绑在
      它上面（构造时在它上面起了任务或连接），换一个循环关会把资源弄坏，之后在哪个循环重试都关不掉（两路检视
      2026-10-27 实测）。Python 3.12 起关闭任务立即开跑：不用挂起的关闭在装配抛出之前就已关完，要等资源的在宿主拿回
      控制权后接着关完；3.11 没有立即开跑，宿主让出一次后关完。宿主随即拆掉循环、且关闭协程经不起取消时仍可能关不完
      （详设 §13）。

    收回出错只记**异常类型**（被取消也算），不记正文与原因链（插件异常正文可能含口令，同装配失败的口径），也不盖住
    调用方正要重新抛出的装配错误。

    参数 keep：交给运行中事件循环的关闭任务放进这个集合、完成即移出。循环只弱引用任务，挂起中的关闭没有别的引用时
    会在关完之前被回收（「Task was destroyed but it is pending」，镜像检视 2026-10-27 实测）。集合由调用方持有：
    基座不持模块级可变状态（Func-000b §4.0 的 D7 禁区二），参考宿主传它自己的待关集合。不传且关闭挂起时只尽力关，
    记一条告警。
    """
    closer = getattr(target, "aclose", None)
    if closer is None:
        return
    try:
        loop = asyncio.get_running_loop()
    except RuntimeError:
        with asyncio.Runner() as runner:
            #: 本函数自起的循环：关停时插件自己的后台任务若带异常结束，循环会把异常原文交给异常处理器；只记类型。
            runner.get_loop().set_exception_handler(_log_loop_error_type)
            runner.run(_close_quietly(closer))
        return
    if sys.version_info >= (3, 12):
        task = asyncio.Task(_close_quietly(closer), loop=loop, eager_start=True)
    else:
        task = loop.create_task(_close_quietly(closer))
    if keep is not None:
        keep.add(task)
        task.add_done_callback(keep.discard)
    elif not task.done():
        _logger.warning("装配失败收回的关闭仍在挂起、调用方没给持有集合，可能在关完之前被回收（%s）", type(target).__name__)


async def _close_quietly(closer: Any) -> None:
    """跑完插件的关闭；出错或被取消只记类型，不让异常成为任务的结果。

    任务以异常结束时，宿主的循环关停（`asyncio.run` 退出时取消剩余任务）会把异常原文交给异常处理器、连同堆栈记进
    日志（全量检视 2026-10-27 复现），故在任务内部接住。
    """
    try:
        await closer()
    except (Exception, asyncio.CancelledError) as exc:  # noqa: BLE001  见 `close_now`：只记类型，不盖住原装配错误
        _logger.warning("装配失败后收回已建的客户端时出错：%s（异常正文可能含凭据，不记录）", type(exc).__name__)


def _log_loop_error_type(loop: Any, context: Dict[str, Any]) -> None:
    """收回用的事件循环的异常处理器：只记异常类型，不记异常正文与上下文里的对象表示。"""
    exc = context.get("exception")
    _logger.warning("装配失败后收回已建的客户端时事件循环报错：%s（异常正文可能含凭据，不记录）",
                    type(exc).__name__ if exc is not None else "未附异常")


def build_a2a_stores_with_init(
    sources: Sequence[ConfigSource] = (),
    *,
    store: Optional[Any] = None,
    pending_closes: Optional[set] = None,
) -> Tuple[Optional[Any], Optional[RuntimeRedisClient], Optional[Any]]:
    """组合根要的三样：`(task_store, push_callback_cache, task_store_init_hook)`。

    前两者共用同一个客户端实例——它们是同一个 Redis 接入的两种用法，
    分别建会开出两套连接池，而配置里只描述了一套。

    存储实现的采用顺序：**宿主注入的 `store` 参数 > 入口点发现的客户实现 > 按配置建
    默认实现**（§4.1.1）。宿主注入时不解析 `redis.<ref>` 端点（含绑定期校验）。

    第三样是 Task 存储的初始化钩子，**只在存量的数据库档开启时非空**
    （配置 `runtime_db.runtime_db_enabled` 为真）。默认关，此时钩子是 `None`、
    存储仍是纯 Redis 那一个，既有部署的行为逐字不变。开启时宿主必须把钩子
    挂进组合根的 `init_hooks`——没挂就用会当场报可诊断的错，不会静默退化。

    缓存未配置时返回 `(None, None, None)`：调用方原样传给组合根即可，
    组合根对空值的既有语义是退回进程内实现。

    参数 pending_closes：Task 存储装配失败、本函数当场收回自建的缓存客户端时，在运行中的事件循环里交出去的关闭任务
    放进这个集合（见 `close_now` 的 keep）。宿主在协程里装配时传它自己持有的集合；同步上下文里装配不需要。
    """
    if not cache_section_configured(sources):
        return None, None, None

    # 凭据解密器在装配根解析一次，同一实例既给状态缓存也给 DB 口令——对齐上游把同一个
    # 共享 `CredentialDecryptor` Bean 注入各适配件，也避免重复实例化与纯 Redis 部署下的
    # 多余解析。沿革见台账 NAR-0553。
    decryptor = resolve_credential_decryptor(ConfigLoader().load(RuntimeConfig, sources=tuple(sources)))
    injected = store
    if store is not None:
        # 宿主注入：原样采用，跳过端点解析（段存在性已在上面判过）。
        # 与 `build_cache_if_configured(store=…)` 同口径的「采用」日志（详设 §9.1 点名的两个
        # 载体都要有；设计点名本函数时此处曾缺——只记实现类型，不记任何连接参数）。
        _logger.info("RuntimeRedisClient 采用宿主注入的存储实现：%s", type(store).__name__)
        cache = store
    else:
        discovered = _discover_customer_redis_client()
        if discovered is not None:
            cache = discovered
        else:
            cache = build_cache_if_configured(sources, decryptor=decryptor)
    if cache is None:  # 段已确认存在，理论上不会为空；保守返回，不装配
        return None, None, None

    from agent_runtime.bootstrap.task_store_wiring import (  # noqa: PLC0415
        build_a2a_task_store,
    )

    # 过期时间从配置到达存储（G-02）：推送回调配置存储与快照同源，宿主用
    # `build_task_store_ttl` 取同一份。
    #
    # 档由配置选：`build_a2a_task_store` 读 `runtime_db` 段决定纯 Redis 档还是数据库档，
    # 本函数不重复那个判断——两处各判一次，早晚会判出两个不同的结论。沿革见台账 NAR-0554。
    # DB 口令解密器复用上面那一个共享实例：数据库档开启且配了密文 DB 口令时，
    # `build_db_handler` 按空串场景解密；未注入真实解密器即透传（含存量 URL 转义还原）。
    #: **本函数建的（发现到的插件或按配置建的默认实现）由本函数在装配失败时收回**；宿主注入的归宿主。
    #: 读 `runtime_db` 段也在保护之内：它会再读一遍配置，读取或解析失败时已建的缓存同样要收回。
    owned = cache is not injected
    try:
        runtime_db = _runtime_db_section(sources)
        store, init_hook = build_a2a_task_store(
            cache, ttl=build_task_store_ttl(sources), runtime_db=runtime_db, decryptor=decryptor
        )
    except BaseException:
        if owned:
            close_now(cache, keep=pending_closes)
        raise
    return store, cache, init_hook


#: 只取原始键值、判哪些项在配置来源里显式给出：与 `RuntimeConfig` 同一组根字段，每项取 `Optional[Any]`
#: （不绑定、不转换，未出现即 `None`）。不用 `RuntimeConfig` 的理由同 `_Presence`：配置类带默认值，
#: 绑完之后「没写」与「写成默认值」长得一模一样。根字段与 `RuntimeConfig` 逐一对应，是为了不把
#: `RuntimeConfig` 认得的其余各段报成「未声明的键」；`RuntimeConfig` 也不认的根键（例如 `middleware`）
#: 在这里会与 `RuntimeConfig` 加载时各报一次同样的告警。只在存量环境变量给了这一档时才多加载这一次。
_RuntimeDbPresence = dataclasses.make_dataclass(
    "_RuntimeDbPresence",
    [(f.name, Optional[Any], dataclasses.field(default=None)) for f in dataclasses.fields(RuntimeConfig)],
    frozen=True,
)


def _runtime_db_section(sources: Sequence[ConfigSource]):  # noqa: ANN202
    """取 `runtime_db` 段，并让存量 `RUNTIME_DB_*` 环境变量补齐文件里没写的项。

    **两条来源都要认**：本版的宿主写配置文件；从存量升上来的宿主把 `.env` 原样迁过来，
    那份文件里这一档是靠环境变量开的。只认前者，平滑替换的第一步就断了——
    宿主照搬 `.env`，这一档静默不生效，且不报错。

    **配置来源里显式给出的项优先**：环境桥只填配置来源（文件、机密目录、新前缀环境变量）
    里没出现的那些项。判定按「有没有给」，不按「是不是默认值」：绑定后的数据类分不出
    「显式写了默认值」与「没写」，以默认值为界时，文件里显式写成默认值的项（例如
    `runtime_db_enabled: false`）会被存量环境变量静默盖掉（待修清单 N120）。
    「有没有给」从未经绑定的原始段读（`_RuntimeDbPresence`），键按加载器的宽松绑定规则归一。
    """
    section = ConfigLoader().load(RuntimeConfig, sources=tuple(sources)).runtime_db
    bridged = env_bridge.runtime_db_settings()
    if not bridged:
        return section

    raw: dict[str, Any] = ConfigLoader().load(_RuntimeDbPresence, sources=tuple(sources)).runtime_db or {}
    given = {_canonical_key(name) for name in raw}
    fill = {
        key: value
        for key, value in bridged.items()
        if hasattr(section, key) and _canonical_key(key) not in given
    }
    if not fill:
        return section
    _logger.info("Task 快照数据库档：存量环境变量补齐了 %s", ", ".join(sorted(fill)))
    return dataclasses.replace(section, **fill)


def build_a2a_stores(
    sources: Sequence[ConfigSource] = (),
) -> Tuple[Optional[Any], Optional[RuntimeRedisClient]]:
    """`build_a2a_stores_with_init` 的两元组形态，供不需要钩子的调用方使用。

    **开启数据库档的宿主不能用这个入口**：它把初始化钩子丢掉，而数据库档要靠钩子
    连库建表。丢的时候这里会告警，且存储本身在第一次使用时报可诊断的错——
    两道提示都指向 `build_a2a_stores_with_init`。
    """
    store, cache, init_hook = build_a2a_stores_with_init(sources)
    if init_hook is not None:
        _logger.warning(
            "配置开启了 Task 快照的数据库档，而本入口不返回初始化钩子；"
            "宿主须改用 `build_a2a_stores_with_init` 并把钩子挂进 `init_hooks`"
        )
    return store, cache


def build_task_store_ttl(sources: Sequence[ConfigSource] = ()):  # noqa: ANN201
    """从 `middleware.checkpointer.ttl_seconds` 取统一过期时间对象。

    Task 快照与回调配置取**同一份配置算出的过期时间**（Feat-Func-001b §5.1；各调一次本函数，值相同）：宿主调低快照存活期时，
    回调配置随之，不会出现「快照先过期、配置还在」的错位。未配置该段时取存量 `REDIS_SESSION_TTL`
    （仅当存量 `REDIS_HOST` 也给了，同 `_legacy_middleware`），再没有取默认 604800 秒。
    """
    from agent_runtime.adapters.inbound.a2a.task_store import TaskStoreTTL  # noqa: PLC0415

    #: 只绑 `checkpointer`，不经 `_middleware` 绑整段：后者连端点一起转换与校验（见 `_TtlMw`）。
    if _section_given(sources):
        checkpointer = ConfigLoader().load(_TtlSection, sources=tuple(sources)).middleware.checkpointer
    else:
        checkpointer = (_legacy_middleware() or _Mw()).checkpointer
    return TaskStoreTTL(ttl_s=int(checkpointer.ttl_seconds))


__all__ = [
    "build_task_store_ttl",
    "SECTION",
    "build_a2a_stores",
    "build_a2a_stores_with_init",
    "build_cache_if_configured",
    "cache_section_configured",
]
