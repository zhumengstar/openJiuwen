# coding: utf-8

"""批一装配件（DFX-001）：provider + handler 注册 + rail 工厂。

## 职责边界

本模块只做「按给定配置把轨迹能力装起来」：
1. 建 `TrajectoryProvider`（自建 TracerProvider 管线）；
2. 建引擎侧的 `OtelTracerConfig`（redaction 关闭、max_attr_length 置 0——
   截断与脱敏都会破坏 JSON 合法性，客户决策不脱敏）；
3. 把 `OtelJsonAgentHandler` 注册进引擎的 `TracerHandlerRegistry`
   （重名先注销——注册表对重名抛 ValueError）；
4. 产出 `rail_factory(conversation_id)` 供按请求绑定（`bind_trajectory_rail`）。

**配置解析（OTEL_* 回退、enabled 判定、依赖判定）在 `bootstrap/trajectory.py`**，
本模块不读环境变量、不判定开关。
"""
from __future__ import annotations

import logging
from typing import Any, Optional

from agent_runtime.adapters.outbound.trajectory.json_handler import OtelJsonAgentHandler
from agent_runtime.adapters.outbound.trajectory.provider import TrajectoryProvider
from agent_runtime.adapters.outbound.trajectory.rail_binding import bind_trajectory_rail
from agent_runtime.adapters.outbound.trajectory.session_filter_rail import SessionFilteredRail

_logger = logging.getLogger(__name__)


class TrajectoryAssembly:
    """批一装配产物：provider、handler、rail 工厂与停机收尾。"""

    def __init__(self, *, provider: TrajectoryProvider, handler: OtelJsonAgentHandler) -> None:
        self._provider = provider
        self._handler = handler
        #: 批二审计上报面（`AuditEventCollector.record_tool_call`）——装配期为 None，
        #: 由 bootstrap 在批二装配完成后注入（两批可独立启停，批二缺席即零行为）。
        self.tool_observer: Optional[Any] = None
        #: `TurnIndexSpanProcessor` 是否已追加到共享 provider（只加一次，§4.9）。
        self._turn_index_added = False

    @property
    def provider(self) -> TrajectoryProvider:
        return self._provider

    @property
    def tracer(self):
        return self._provider.tracer

    def make_rail(
        self, conversation_id: str, task_id: str, observer: Optional[Any]
    ) -> Optional[SessionFilteredRail]:
        """按请求构造绑定本会话的委托 rail（每请求一个新 OtelRail）。

        OtelRail 的 `_llm_spans` 是实例字段——**跨请求共享一个 OtelRail 实例
        会让并发请求的 llm span 互相错 pop**（与 Java 侧 `OtelRail.rootSpan`
        实例字段并发事故同构），故每请求新建。

        task_id：本请求的任务标识——审计的轮次归属判据（同会话多 Task
        并发在途时按会话反查会错账，复核轮实证）。
        """
        from openjiuwen.extensions.tracer_otel.otel_rail import OtelRail

        # L3：引擎私有 `_span_manager` 的取值包一层——引擎形态变化时这里
        # AttributeError 会逸出到请求路径（装配在请求期按请求调用）。
        # 取不到即退回空 accessor（usage 补写跳过，轨迹本体不受影响）。
        span_manager = getattr(self._handler, "_span_manager", None)
        span_accessor = span_manager.get if span_manager is not None else (lambda _id: None)
        return SessionFilteredRail(
            conversation_id,
            OtelRail(),
            span_accessor=span_accessor,
            tool_observer=observer,
            task_id=task_id,
        )

    def rail_factory(self, conversation_id: str, task_id: str = "") -> Optional[SessionFilteredRail]:
        """单实例入口：用本装配的 `tool_observer` 建 rail。"""
        return self.make_rail(conversation_id, task_id, self.tool_observer)

    def ensure_turn_index_processor(self) -> None:
        """向共享 provider 追加 `TurnIndexSpanProcessor`（只一次，§4.9）。

        `cascade.turn_index`（version-scope 注3）：chain span 启动时写轮次序号。
        仅两批同开才注册——由「批二装配完成后建实例视图」触发，托管下 N 个
        实例共用一份 provider，故必须只加一次。
        """
        if self._turn_index_added:
            return
        from agent_runtime.adapters.outbound.trajectory.processors import (  # noqa: PLC0415
            TurnIndexSpanProcessor,
        )

        self._provider.add_span_processor(TurnIndexSpanProcessor())
        self._turn_index_added = True

    def instance_view(self, tool_observer: Optional[Any]) -> "TrajectoryInstanceView":
        """建一份按实例的轻量视图（托管，§4.9）。

        共享 provider 与 handler（类级注册表只注册一次、provider 一份），各持
        自己的 `tool_observer`——批二审计上报面指向本实例存储，审计不串。同时
        确保 `TurnIndexSpanProcessor` 已加到共享 provider（只一次）。
        """
        self.ensure_turn_index_processor()
        return TrajectoryInstanceView(self, tool_observer)

    async def bind(self, target: Any, *, conversation_id: str, task_id: str = ""):
        """按请求把轨迹 rail 绑到框架 agent 实例上（关闭即注销）。"""
        return await bind_trajectory_rail(
            target,
            conversation_id=conversation_id,
            rail_factory=lambda cid: self.rail_factory(cid, task_id),
        )

    def shutdown(self) -> None:
        """停机收尾：forceFlush → shutdown（挂 lifespan 的 shutdown_hooks）。"""
        self._provider.shutdown()


class TrajectoryInstanceView:
    """托管按实例的批一轻量视图（Feat-Func-037b §4.9）。

    共享批一装配的 provider 与 handler（框架类级注册表只注册一次、provider 一份、
    `service.instance.id` 一个），但各持自己的 `tool_observer`——批二审计上报面指向
    本实例存储，审计不串（T60）。`TurnIndexSpanProcessor` 只向共享 provider 追加一次
    （由 `instance_view` 触发，非每实例）。视图的 `shutdown` 为空——共享 provider 的
    收尾由进程级关停钩子统一做一次。
    """

    def __init__(self, shared: TrajectoryAssembly, tool_observer: Optional[Any]) -> None:
        self._shared = shared
        self.tool_observer = tool_observer

    @property
    def provider(self) -> TrajectoryProvider:
        return self._shared.provider

    @property
    def tracer(self):
        return self._shared.tracer

    def rail_factory(self, conversation_id: str, task_id: str = "") -> Optional[SessionFilteredRail]:
        return self._shared.make_rail(conversation_id, task_id, self.tool_observer)

    async def bind(self, target: Any, *, conversation_id: str, task_id: str = ""):
        return await bind_trajectory_rail(
            target,
            conversation_id=conversation_id,
            rail_factory=lambda cid: self.rail_factory(cid, task_id),
        )

    @staticmethod
    def shutdown() -> None:
        """空——共享 provider 的收尾由进程级关停钩子统一做一次。"""
        return None


def assemble(
    *,
    service_name: str,
    service_version: str = "",
    service_instance_id: str = "",
    protocol: str = "grpc",
    endpoint: str = "",
    headers: Optional[dict] = None,
    timeout_s: float = 10.0,
    sample_rate: float = 1.0,
) -> TrajectoryAssembly:
    """按给定参数完成批一装配。失败直接抛（由调用方捕获降级）。"""
    from openjiuwen.core.session.tracer.tracer import TracerHandlerRegistry
    from openjiuwen.extensions.tracer_otel.config import OtelTracerConfig

    provider = TrajectoryProvider(
        service_name=service_name,
        service_version=service_version,
        service_instance_id=service_instance_id,
        protocol=protocol,
        endpoint=endpoint,
        headers=headers,
        timeout_s=timeout_s,
        sample_rate=sample_rate,
    )
    engine_config = OtelTracerConfig(
        exporter_type="otlp",
        redaction_enabled=False,   # 客户决策：不脱敏
        max_attr_length=0,         # 关截断——截断追加省略号会破坏 JSON 合法性
        sample_rate=sample_rate,
    )
    handler = OtelJsonAgentHandler(provider.tracer, engine_config)

    # 注册进引擎 handler 注册表；重名先注销（注册表对重名抛 ValueError）。
    try:
        TracerHandlerRegistry.unregister_handler("otel_agent")
    except Exception:  # noqa: BLE001  ——未注册过时忽略
        pass
    TracerHandlerRegistry.register_handler("otel_agent", handler)
    _logger.info("OTel handler 已注册到 TracerHandlerRegistry（otel_agent）")

    return TrajectoryAssembly(provider=provider, handler=handler)
