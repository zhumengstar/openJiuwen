"""Orchestrator A2A 编排通信层（FEAT-003）。

对决策层（FEAT-004）暴露的结构化调用接口：目标 Agent + 工作目标 + 材料引用 +
会话关联 → 结构化结果/反问/进度事件；不做下一步决策。
"""

from orchestrator.a2a.artifacts import (
    ArtifactHandoverError,
    HandoverBundle,
    extract_handover,
)
from orchestrator.a2a.clarify import (
    ClarifyRoutingError,
    build_pending_questions,
    forward_clarification,
    resolve_answer_route,
)
from orchestrator.a2a.client import (
    SPECIALIST_AGENT_ATTRS,
    DownstreamCallFailedError,
    DownstreamError,
    DownstreamEvent,
    DownstreamNotReadyError,
    DownstreamState,
    DownstreamTechnicalError,
    IncompleteMaterialsError,
    IncompleteResultError,
    SpecialistA2AClient,
    map_task_state,
    require_structured_result,
    validate_material_refs,
)
from orchestrator.a2a.progress import (
    ProgressEvent,
    to_query_chunk,
    wrap_downstream_event,
)
from orchestrator.a2a.run_control import (
    LaunchOutcome,
    RunControlBridge,
    RunControlLaunchError,
)

__all__ = [
    "SPECIALIST_AGENT_ATTRS",
    "ArtifactHandoverError",
    "ClarifyRoutingError",
    "DownstreamCallFailedError",
    "DownstreamError",
    "DownstreamEvent",
    "DownstreamNotReadyError",
    "DownstreamState",
    "DownstreamTechnicalError",
    "HandoverBundle",
    "IncompleteMaterialsError",
    "IncompleteResultError",
    "LaunchOutcome",
    "ProgressEvent",
    "RunControlBridge",
    "RunControlLaunchError",
    "SpecialistA2AClient",
    "build_pending_questions",
    "extract_handover",
    "forward_clarification",
    "map_task_state",
    "require_structured_result",
    "resolve_answer_route",
    "to_query_chunk",
    "validate_material_refs",
    "wrap_downstream_event",
]
