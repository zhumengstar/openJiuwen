"""总线装配片段；共享状态与 A2A 入口的创建顺序见 how-to/bus-events.md。"""
from typing import Any

from agent_runtime.adapters.inbound.bus.stream_reference import StreamReferenceService
from agent_runtime.bootstrap.bus_wiring import BusRuntime, BusSettings, build_bus_consumer
from agent_runtime.ports.bus import (
    AdmissionStore,
    BusDeliveryPort,
    BusResponsePublisher,
    ProjectionStore,
    TaskStateProjecting,
)


def create_bus_runtime(
    settings: BusSettings,
    *,
    request_handler: Any,
    delivery: BusDeliveryPort,
    publisher: BusResponsePublisher,
    admission: AdmissionStore,
    projections: ProjectionStore,
    projector: TaskStateProjecting,
    references: StreamReferenceService,
) -> BusRuntime | None:
    """使用宿主与 A2A 入口共享的状态；关闭开关时返回 None。"""
    return build_bus_consumer(
        settings,
        request_handler=request_handler,
        delivery=delivery,
        publisher=publisher,
        admission=admission,
        projections=projections,
        projector=projector,
        references=references,
    )


# 宿主在 A2A 入口就绪后 await runtime.lifecycle.start()，
# 关闭时 await runtime.lifecycle.stop()；runtime 为 None 时跳过。
