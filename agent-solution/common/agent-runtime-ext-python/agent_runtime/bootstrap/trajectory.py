# coding: utf-8

"""轨迹能力的装配入口（DFX-001 批一）。

## 职责

1. 从整份运行时配置取 `otel` 段（`openjiuwen.service.otel.*`），判定开关；
2. OTEL_* 标准环境变量回退——**配置树优先于 OTEL_*，OTEL_* 优先于内置默认**
   （version-scope DFX-001 的 MUST：与 OTel 生态及各端运维方式一致）；
3. 依赖判定：`openjiuwen.extensions.tracer_otel` 与 opentelemetry-sdk 不可导入时
   WARN 并保持关闭（默认关闭的故障隔离）；
4. 调 `adapters/outbound/trajectory/assembly.py` 完成装配；装配失败降级为
   「能力关闭 + WARN」，绝不影响服务启动。

## 不生效变量告警

**反向检测**：启动时扫描全部 `OTEL_*` 前缀变量，凡不在支持集（`_SUPPORTED_ENV`，
即 `_resolve` 与 provider 的真实读取面）内的，一律 WARN 指出替代项，
不静默失效（version-scope DFX-001 第 3 节的入口要求；DEFECT-DFX-D2 由枚举式
改为反向检测——枚举面永远追不上 OTel 生态的变量数）。
"""
from __future__ import annotations

import logging
import os
from typing import Any, Optional

_logger = logging.getLogger(__name__)

#: 当前版本**支持**的标准变量——`_resolve` 与 provider 的真实读取面并集
#: （一致性由守卫测试 test_otel_env_support_set_matches_code 锁死：
#: 新增读取点不补集合，测试即红）。
_SUPPORTED_ENV = frozenset({
    "OTEL_EXPORTER_OTLP_PROTOCOL",
    "OTEL_SERVICE_NAME",
    "OTEL_EXPORTER_OTLP_ENDPOINT",
    "OTEL_EXPORTER_OTLP_HEADERS",
    "OTEL_EXPORTER_OTLP_TIMEOUT",
    "OTEL_TRACES_SAMPLER_ARG",
    "OTEL_RESOURCE_ATTRIBUTES",
})

#: 不支持的常见变量 → 告警时指出的替代项（表外变量走 _GENERIC_HINT）。
_UNSUPPORTED_ENV = {
    "OTEL_TRACES_SAMPLER": "采样策略固定 parentBased，请用 OTEL_TRACES_SAMPLER_ARG 配采样率",
    "OTEL_SDK_DISABLED": "请用 openjiuwen.service.otel.enabled（配置树）",
    "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT": "请用 OTEL_EXPORTER_OTLP_ENDPOINT",
    "OTEL_TRACES_EXPORTER": "导出器固定 OTLP，请用 OTEL_EXPORTER_OTLP_ENDPOINT 配置 Collector 地址",
}

#: 表外不支持变量的通用替代提示。
_GENERIC_HINT = "本 runtime 轨迹装配不消费此变量，请用 openjiuwen.service.otel 配置树"


def maybe_assemble(config: Optional[Any]) -> Optional[Any]:
    """按配置条件装配轨迹能力；返回 TrajectoryAssembly 或 None（未启用/降级）。

    参数 config：整份运行时配置（含 `otel` 段的对象）；为 None 或
    `otel.enabled` 为假时返回 None——**默认关闭，零行为零开销**。
    """
    otel = _section(config, "otel")
    if not getattr(otel, "enabled", False):
        return None

    _warn_unsupported_env()

    try:
        import openjiuwen.extensions.tracer_otel  # noqa: F401
        import opentelemetry.sdk  # noqa: F401
    except ImportError as exc:
        _logger.warning(
            "OTel 依赖不可用（%s），轨迹能力保持关闭——"
            "需要 openjiuwen>=0.1.16 + observability extra（opentelemetry-sdk 与 OTLP exporter）",
            exc,
        )
        return None

    # **配置非法 = 启动期暴露（设计 §6.2 的口径：protocol/headers/采样率非法即启动失败），
    # 不吞成「能力关闭」**——部署方配错值后服务正常启动而轨迹静默缺失，正是要防的形态。
    # 装配错误（导出器构造等）才降级为能力关闭 + WARN（故障隔离）。
    from agent_runtime.adapters.outbound.trajectory.assembly import assemble

    params = _resolve(otel)  # ValueError 直接上抛
    try:
        return assemble(**params)
    except ValueError:
        raise  # 配置非法（采样率越界等，provider 的 ValueError）——同样启动期暴露
    except Exception:  # noqa: BLE001  ——装配失败降级为能力关闭，不影响服务启动
        _logger.warning("OTel 轨迹装配失败，能力关闭（服务照常）", exc_info=True)
        return None


def _section(config: Any, name: str) -> Any:
    """从整份配置取一段；与 `bootstrap/a2a_app.py:_section` 同款语义。"""
    if config is None:
        return None
    return getattr(config, name, None)


def _resolve(otel: Any) -> dict:
    """逐字段解析：配置树 → OTEL_* 环境变量 → 内置默认。"""
    protocol = _value(getattr(otel, "protocol", ""), "OTEL_EXPORTER_OTLP_PROTOCOL", "grpc")
    if protocol not in ("grpc", "http"):
        raise ValueError(f"非法 OTLP 协议：{protocol!r}（可选 grpc / http）")
    default_endpoint = "http://localhost:4317" if protocol == "grpc" else "http://localhost:4318"
    return {
        "service_name": _value(getattr(otel, "service_name", ""), "OTEL_SERVICE_NAME", "agent-runtime"),
        "service_version": getattr(otel, "service_version", "") or "",
        "service_instance_id": getattr(otel, "service_instance_id", "") or "",
        "protocol": protocol,
        "endpoint": _value(getattr(otel, "endpoint", ""), "OTEL_EXPORTER_OTLP_ENDPOINT", default_endpoint),
        "headers": _headers_of(getattr(otel, "headers", None)),
        "timeout_s": _timeout_of(getattr(otel, "timeout_s", 0)),
        "sample_rate": _sample_of(getattr(otel, "sample_rate", None)),
    }


def _value(config_value: str, env_name: str, default: str) -> str:
    """配置树优先；为空才读 OTEL_*；再没有取默认。"""
    if config_value:
        return config_value
    return os.environ.get(env_name) or default


def _headers_of(config_headers: Any) -> dict:
    """headers：yaml map 优先；为空解析 OTEL_EXPORTER_OTLP_HEADERS（k1=v1,k2=v2）。"""
    if config_headers:
        return dict(config_headers)
    raw = os.environ.get("OTEL_EXPORTER_OTLP_HEADERS", "")
    if not raw.strip():
        return {}
    pairs: dict[str, str] = {}
    for item in raw.split(","):
        if "=" not in item:
            raise ValueError(f"OTEL_EXPORTER_OTLP_HEADERS 非法段：{item!r}（期望 k=v）")
        key, _, value = item.partition("=")
        pairs[key.strip()] = value.strip()
    return pairs


def _timeout_of(config_value: Any) -> float:
    """导出超时（返回秒——exporter `timeout` 参数的口径）。

    配置树 `timeout_s` 优先；为 0/空才读 OTEL_EXPORTER_OTLP_TIMEOUT。
    **该环境变量按 OTel 规范是毫秒**（规范默认 10000ms；本仓 Java 侧
    批一已按毫秒口径兼容），读回后 ÷1000 转秒。opentelemetry-python SDK
    自读该变量时按秒（其已知规范偏离，opentelemetry-python#4044）——
    本实现与规范及本仓 Java 侧对齐，不继承该偏离。
    """
    if config_value:
        return float(config_value)
    raw = os.environ.get("OTEL_EXPORTER_OTLP_TIMEOUT", "")
    if raw:
        try:
            return float(raw) / 1000.0
        except ValueError:
            raise ValueError(
                f"OTEL_EXPORTER_OTLP_TIMEOUT 非法值：{raw!r}（期望毫秒数）"
            ) from None
    return 10.0


def _sample_of(config_value: Any) -> float:
    """采样率：非负值=配置树（0.0 合法）；-1 哨兵才读 OTEL_TRACES_SAMPLER_ARG。"""
    if config_value is not None and float(config_value) >= 0:
        return float(config_value)
    raw = os.environ.get("OTEL_TRACES_SAMPLER_ARG", "")
    if raw:
        try:
            return float(raw)
        except ValueError:
            raise ValueError(f"OTEL_TRACES_SAMPLER_ARG 非法值：{raw!r}（期望 [0.0, 1.0] 数值）") from None
    return 1.0


def _warn_unsupported_env() -> None:
    """对一切「OTEL_* 前缀但不在支持集」的变量启动 WARN（反向检测，DEFECT-DFX-D2）。

    设计承诺（本模块 docstring）：不支持的 OTEL_* 变量**不静默失效**——
    触发面是全量前缀扫描，不是手工枚举（枚举式实现曾让 OTEL_TRACES_EXPORTER
    落进静默黑洞）。表内变量给精确替代项，表外给通用提示。
    `_SUPPORTED_ENV` 必须等于全仓真实读取面——漏列一个生效变量（如
    OTEL_RESOURCE_ATTRIBUTES），告警就从「提示」变成「指错路」；
    一致性由守卫测试锁死。
    """
    for name in sorted(os.environ):
        if not name.startswith("OTEL_") or name in _SUPPORTED_ENV:
            continue
        hint = _UNSUPPORTED_ENV.get(name, _GENERIC_HINT)
        _logger.warning("环境变量 %s 当前版本不支持——%s", name, hint)


# ════════════════════════════════════════════════════════════════════════
# 批二：全链路与审计（trajectory.link.*）
# ════════════════════════════════════════════════════════════════════════


class TrajectoryLink:
    """批二装配产物：执行树/审计存储、异步写入、审计收集器、传播副索引。

    ## 装配顺序约束（违反则委托边静默采不到）

    影子 Task 的 save 由 `RemoteBatchExecutor` 经其自有存储完成
    （`batch_runner.py:611,685,769`），该存储由宿主在 `create_a2a_app` **之前**
    经 `build_remote_batch_runner(task_store=...)` 注入。故执行树装饰必须
    **先包装饰器、再把装饰后的同一实例同时喂给两条存储路径**——本类的
    `decorate_task_store` 是唯一的装饰入口；工厂侧对早建的批次执行器经其公开
    `replace_task_store` 对齐（`a2a_app.py` 的批二装配段，见该处注释）。

    ## 生命周期

    `start()`（启动后台刷写任务）挂 lifespan 的 init_hooks；
    `stop()`（刷空并退出）挂 shutdown_hooks。
    """

    def __init__(self, *, redis: Any, session_store: Any = None,
                 ttl_s: int = 604800, queue_capacity: int = 10000,
                 flush_interval_ms: int = 1000) -> None:
        from agent_runtime.adapters.outbound.trajectory.audit import AuditEventCollector
        from agent_runtime.adapters.outbound.trajectory.propagation import PropagationIndex
        from agent_runtime.adapters.outbound.trajectory.store import RedisTrajectoryStore
        from agent_runtime.adapters.outbound.trajectory.writer import AsyncTrajectoryWriter

        self._ttl_s = ttl_s
        self._session_store = session_store
        self.store = RedisTrajectoryStore(redis)
        self.writer = AsyncTrajectoryWriter(
            self.store, queue_capacity=queue_capacity, flush_interval_ms=flush_interval_ms
        )
        self.audit = AuditEventCollector(self.store, self.writer, ttl_s=ttl_s)
        self.index = PropagationIndex()

    # ── 生命周期 ──
    def start(self) -> None:
        self.writer.start()

    async def stop(self) -> None:
        await self.writer.stop()

    # ── 批二接线面 ──
    async def identity_lookup(self, context_id: str, task_id: str) -> str:
        """标识归一 ③ 级：会话快照复用 → run 节点读回兜底（快照 1800s TTL 过期场景）。"""
        if self._session_store is not None and context_id:
            try:
                snapshot = await self._session_store.get_request(context_id)
                value = (snapshot or {}).get("trace_id")
                if value:
                    return str(value)
            except Exception:  # noqa: BLE001  ——快照读取失败走 run 节点兜底
                _logger.warning("会话快照读取失败，走 run 节点读回兜底", exc_info=True)
        if task_id:
            node = await self.store.get_run_node(f"{task_id}#1")
            if node and node.get("traceId"):
                return str(node["traceId"])
        return ""

    def decorate_task_store(self, task_store: Any) -> Any:
        """唯一的执行树装饰入口（装配顺序约束见类 docstring）。"""
        from agent_runtime.adapters.outbound.trajectory.runtree import (
            RunTreeTaskStoreDecorator,
        )

        return RunTreeTaskStoreDecorator(
            task_store, store=self.store, writer=self.writer,
            ttl_s=self._ttl_s, audit=self.audit,
        )


def maybe_assemble_link(config: Optional[Any], *, redis: Any = None,
                        session_store: Any = None) -> Optional[TrajectoryLink]:
    """按配置条件装配批二；返回 TrajectoryLink 或 None（未启用/无 Redis 降级）。

    `enabled=true` 但 Redis 未配置时启动 WARN 并保持关闭——
    执行树/审计存储没有落点，开着也是假开启（配置语义表同款口径）。
    """
    trajectory = _section(config, "trajectory")
    link = getattr(trajectory, "link", None)
    if link is None or not getattr(link, "enabled", False):
        return None
    if redis is None:
        _logger.warning(
            "trajectory.link.enabled=true 但未配置 Redis——全链路与审计保持关闭。"
            "需要 RuntimeRedisClient（FEAT-003 的 Redis 装配）"
        )
        return None
    return TrajectoryLink(
        redis=redis,
        session_store=session_store,
        ttl_s=getattr(link, "ttl_seconds", 604800),
        queue_capacity=getattr(link, "queue_capacity", 10000),
        flush_interval_ms=getattr(link, "flush_interval_ms", 1000),
    )
