# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Local run observability.

Business code and API routes import only from this package root (and its
``query`` read models); every other module is internal, which the
architecture tests enforce. Exported here: the trace facades and
``RuntimeObserver`` for runtime events, the run-lifecycle and model-call
facades, trace identity and ``traceparent`` helpers, request performance,
the application lifecycle, and the configuration behind the observability
endpoints. See README.md in this package for the responsibility map.
"""

# The light helpers are bound first: loading ``query`` imports ``workspace`` and
# ``config`` modules whose cache helpers import ``record_cache_access`` from
# this package; binding it first keeps such an import valid even if one runs
# while the package is still loading.
from integration.observability.identity import clear_runtime_trace_identity, resolve_runtime_identity
from integration.observability.otel import initialize_open_telemetry
from integration.observability.performance import (
    REQUEST_PHASE,
    get_server_timing_header,
    record_cache_access,
    record_timing,
    request_performance_context,
)
from integration.observability.trace_context import (
    TraceParentValidationError,
    bind_otel_traceparent,
    normalize_traceparent,
    parse_traceparent,
)

from integration.observability import query
from integration.observability.config import ObservabilityConfigError, current_config, save_config
from integration.observability.context import (
    ObservabilityContext,
    bind_observability_context,
    get_observability_context,
)
from integration.observability.events import RuntimeEvent, RuntimeEventType, RuntimeRequestLabel, RuntimeStatus
from integration.observability.facts.runtime import (
    abandon_run_facts,
    compose_run_observer,
    observe_routed_llm_call,
    record_run_ended,
    record_run_queued,
    record_run_started,
)
from integration.observability.lifecycle import shutdown_observability, start_observability, storage_usage
from integration.observability.observer import NOOP_OBSERVER, NoopObserver, RuntimeObserver
from integration.observability.traces import (
    AgentRuntimeTrace,
    DirectExecutionRuntimeTrace,
    LLMRuntimeTrace,
    ToolRuntimeTrace,
    ToolSpanKeys,
)

__all__ = [
    "AgentRuntimeTrace",
    "DirectExecutionRuntimeTrace",
    "LLMRuntimeTrace",
    "NOOP_OBSERVER",
    "NoopObserver",
    "ObservabilityConfigError",
    "ObservabilityContext",
    "REQUEST_PHASE",
    "RuntimeEvent",
    "RuntimeEventType",
    "RuntimeObserver",
    "RuntimeRequestLabel",
    "RuntimeStatus",
    "ToolRuntimeTrace",
    "ToolSpanKeys",
    "TraceParentValidationError",
    "abandon_run_facts",
    "bind_observability_context",
    "bind_otel_traceparent",
    "clear_runtime_trace_identity",
    "compose_run_observer",
    "current_config",
    "get_observability_context",
    "get_server_timing_header",
    "initialize_open_telemetry",
    "normalize_traceparent",
    "observe_routed_llm_call",
    "parse_traceparent",
    "query",
    "record_cache_access",
    "record_run_ended",
    "record_run_queued",
    "record_run_started",
    "record_timing",
    "request_performance_context",
    "resolve_runtime_identity",
    "save_config",
    "shutdown_observability",
    "start_observability",
    "storage_usage",
]
