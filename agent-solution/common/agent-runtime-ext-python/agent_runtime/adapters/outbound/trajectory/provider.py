# coding: utf-8

"""自建 TracerProvider（DFX-001 批一）。

## 为什么不直接用引擎的 `init_otel_tracer`

引擎扩展的 `init_otel_tracer`（`openjiuwen/extensions/tracer_otel/setup.py` 的 `init_otel_tracer`）
返回的是 `trace.Tracer`——provider、processor、exporter 全部封在函数局部
（`setup.py` 的 `init_otel_tracer` 函数体），而本特性需要：

- 在管线上插 `SessionIdSpanProcessor`（session.id 注入）；
- 在 exporter 前插 `CompatSpanExporter`（时间属性 ISO 重写）；
- Resource 里加 `service.instance.id`（引擎只写 name/version）；
- 停机时 `forceFlush` 再 `shutdown`（provider 句柄必须在自己手里）。

故 runtime 自建等价 provider——与 Java 批一 `OtelSdkFactory` 同一结论。
引擎扩展仅作参数语义参照（BatchSpanProcessor 5s/512/30s、parentBased 采样）。

## 全局 provider 纪律

沿用引擎扩展的刻意裁定：**不调 `trace.set_tracer_provider()`**（避免与
`agent_teams.observability` 的全局 provider 冲突——`setup.py` 的刻意裁定注释）。
本 provider 为独立实例；自建 span 一律从这里取 tracer。

## 故障隔离

装配期的任何失败（依赖缺失、端点非法、协议非法）由调用方（装配入口）
捕获并降级为「能力关闭 + WARN」——本模块不兜底，让失败在装配期显形。
"""
from __future__ import annotations

import logging
import uuid
from typing import Any, Optional
from urllib.parse import urljoin

from opentelemetry import trace
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor
from opentelemetry.sdk.trace.sampling import ParentBasedTraceIdRatio

from agent_runtime.adapters.outbound.trajectory.compat_exporter import CompatSpanExporter
from agent_runtime.adapters.outbound.trajectory.processors import SessionIdSpanProcessor

_logger = logging.getLogger(__name__)

#: 与引擎扩展一致的批导参数（`tracer_otel/config.py` 的默认值）。
_SCHEDULE_DELAY_MILLIS = 5000
_MAX_EXPORT_BATCH_SIZE = 512
_EXPORT_TIMEOUT_MS = 30000

#: scope.name 固定值（version-scope 契约：下游按埋点来源筛选）。
#: 与引擎扩展 `tracer_otel/config.py` 的 `tracer_name` 默认值逐字一致。
TRACER_NAME = "openjiuwen.tracer.otel"


def _env_instance_id() -> str:
    """从 `OTEL_RESOURCE_ATTRIBUTES`（`k=v,k2=v2`）取 `service.instance.id`；取不到空串。"""
    import os  # noqa: PLC0415

    raw = os.environ.get("OTEL_RESOURCE_ATTRIBUTES", "")
    for item in raw.split(","):
        key, sep, value = item.partition("=")
        if sep and key.strip() == "service.instance.id" and value.strip():
            return value.strip()
    return ""


def _otlp_exporter(protocol: str, endpoint: str, headers: dict, timeout_s: float):
    """按协议建 OTLP exporter；协议非法即抛（装配期暴露，不静默退回）。

    **HTTP 端点路径由本侧补齐**：SDK 只在它自己读环境变量时才补 `/v1/traces`，
    显式传入的 `endpoint` 按原样使用（`otlp.proto.http.trace_exporter` 的
    `__init__` 源码实证）——不补则全部导出打到 `POST {endpoint}/` 得 404，
    http 协议整条上报路径静默失效。
    """
    if protocol == "grpc":
        from opentelemetry.exporter.otlp.proto.grpc.trace_exporter import (
            OTLPSpanExporter as GrpcExporter,
        )

        return GrpcExporter(endpoint=endpoint, headers=headers or None, timeout=timeout_s)
    if protocol == "http":
        from opentelemetry.exporter.otlp.proto.http.trace_exporter import (
            OTLPSpanExporter as HttpExporter,
        )

        trimmed = endpoint.rstrip("/")
        if not trimmed.endswith("/v1/traces"):
            # 门禁 G.FIO.05：这是 URL 不是文件系统路径，os.path 语义不适用——
            # 用 urljoin 拼路径段（先补尾斜杠，保住端点里既有的路径前缀）。
            endpoint = urljoin(f"{trimmed}/", "v1/traces")
        return HttpExporter(endpoint=endpoint, headers=headers or None, timeout=timeout_s)
    raise ValueError(f"非法 OTLP 协议：{protocol!r}（可选 grpc / http）")


def default_endpoint(protocol: str) -> str:
    """未显式配置端点时按协议推导。"""
    return "http://localhost:4317" if protocol == "grpc" else "http://localhost:4318"


class TrajectoryProvider:
    """自建 TracerProvider 的持有面：tracer 取用 + 停机收尾。

    管线：`SessionIdSpanProcessor → BatchSpanProcessor → CompatSpanExporter → OTLP exporter`。
    """

    def __init__(
        self,
        *,
        service_name: str,
        service_version: str = "",
        service_instance_id: str = "",
        protocol: str = "grpc",
        endpoint: str = "",
        headers: Optional[dict] = None,
        timeout_s: float = 10.0,
        sample_rate: float = 1.0,
    ) -> None:
        if not 0.0 <= sample_rate <= 1.0:
            raise ValueError(f"sample_rate 越界：{sample_rate}（应在 [0.0, 1.0]）")
        # service.instance.id 三级取值：配置树 → OTEL_RESOURCE_ATTRIBUTES 标准变量
        # （L2：显式传入的 generated UUID 会在 Resource.create 合并时压掉环境变量，
        # 让标准通道不可达）→ 生成 UUID。
        instance_id = service_instance_id or _env_instance_id() or uuid.uuid4().hex
        resource = Resource.create(
            {
                "service.name": service_name,
                **({"service.version": service_version} if service_version else {}),
                "service.instance.id": instance_id,
            }
        )
        exporter = _otlp_exporter(protocol, endpoint or default_endpoint(protocol), headers or {}, timeout_s)
        compat = CompatSpanExporter(exporter)
        batch = BatchSpanProcessor(
            compat,
            schedule_delay_millis=_SCHEDULE_DELAY_MILLIS,
            max_export_batch_size=_MAX_EXPORT_BATCH_SIZE,
            export_timeout_millis=_EXPORT_TIMEOUT_MS,
        )
        self._provider = TracerProvider(
            resource=resource,
            sampler=ParentBasedTraceIdRatio(sample_rate),
        )
        self._provider.add_span_processor(SessionIdSpanProcessor())
        self._provider.add_span_processor(batch)
        self._tracer = self._provider.get_tracer(TRACER_NAME)
        _logger.info(
            "OTel provider 已装配：service=%s instance=%s endpoint=%s protocol=%s sample=%s",
            service_name, instance_id, endpoint or default_endpoint(protocol), protocol, sample_rate,
        )

    @property
    def tracer(self) -> trace.Tracer:
        """本特性的 tracer（scope.name 固定）。引擎 handler 与自建 span 共用。"""
        return self._tracer

    def add_span_processor(self, processor: Any) -> None:
        """追加 span processor（批二的 TurnIndexSpanProcessor 经此挂入——
        装配层持有两批装配件，provider 是批一的挂点）。
        """
        self._provider.add_span_processor(processor)

    def shutdown(self) -> None:
        """停机收尾：先 forceFlush 再 shutdown——异步批导下不丢最后一批 span。"""
        try:
            self._provider.force_flush()
        except Exception:  # noqa: BLE001  ——关停路径上的失败不得掩盖关停本身
            _logger.warning("OTel forceFlush 失败（忽略）", exc_info=True)
        try:
            self._provider.shutdown()
        except Exception:  # noqa: BLE001
            _logger.warning("OTel provider shutdown 失败（忽略）", exc_info=True)
