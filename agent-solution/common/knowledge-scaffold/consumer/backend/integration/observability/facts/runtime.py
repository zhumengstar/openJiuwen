# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Process-wide fact recording facade used by the runtime and run manager.

Business code touches the v3 write chain only through these functions. Each
one swallows its own failures: observability may lose data, but it never
changes a run's outcome.
"""

from __future__ import annotations

from pathlib import Path
import threading
import time
from typing import Any, Callable, Optional, TypeVar
import uuid

from integration.observability.config import current_config
from integration.observability.context import enter_observability_context, get_observability_context
from integration.observability.events import RuntimeEvent, RuntimeEventType, RuntimeStatus
from integration.observability.facts.recorder import FactRecorder, record_llm_metrics
from integration.observability.facts.schema import FactStatus, LlmCaller
from integration.observability.facts.writer import FactWriter
from integration.observability.metrics import METRICS
from integration.observability.identity import bind_runtime_trace_identity
from integration.observability.paths import log_dir_workspace_exists, workspace_log_dir
from integration.observability.trace_context import parse_traceparent
from workspace.workspaces import workspace_exists
from utils.logging import get_logger

logger = get_logger("observability.facts.runtime")

_SUMMARY_CAPACITY_RATIO = 10
# Router purposes whose model calls belong to a tool rather than to the run.
_TOOL_LLM_PURPOSES = frozenset({"memory"})
_T = TypeVar("_T")
_lock = threading.Lock()
_recorder: Optional[FactRecorder] = None
# Set by shutdown so late facade calls do not build a new, never-closed recorder.
_closed = False


_created_log_dirs: set[Path] = set()


def _recording_log_dir(workspace_id: str) -> Optional[Path]:
    """Return where to record a workspace's runs, or ``None`` while observability is off.

    The directory is created here, while the workspace is known to exist; the
    writer never creates directories, so a workspace deleted mid-run is not
    recreated by its queued facts.
    """
    try:
        if not current_config().enabled or not workspace_exists(workspace_id):
            return None
        log_dir = workspace_log_dir(workspace_id)
        # Runs start on the event loop: create each directory once, not per run.
        if log_dir not in _created_log_dirs or not log_dir.is_dir():
            log_dir.mkdir(parents=True, exist_ok=True)
            _created_log_dirs.add(log_dir)
        return log_dir
    except Exception:
        logger.warning("Observability log directory unavailable for workspace %s", workspace_id, exc_info=True)
        return None


def _build_recorder() -> FactRecorder:
    config = current_config()
    writer = FactWriter(
        detail_capacity=config.queue_max_events,
        summary_capacity=max(100, config.queue_max_events // _SUMMARY_CAPACITY_RATIO),
        target_exists=log_dir_workspace_exists,
    )
    return FactRecorder(writer=writer, log_dir_for=_recording_log_dir)


def get_fact_recorder() -> Optional[FactRecorder]:
    """The process recorder, built on first use; ``None`` after shutdown."""
    global _recorder
    with _lock:
        if _recorder is None and not _closed:
            _recorder = _build_recorder()
        return _recorder


def current_fact_recorder() -> Optional[FactRecorder]:
    """The recorder if one was built, without building it."""
    with _lock:
        return _recorder


def open_fact_recording() -> FactRecorder:
    """Application startup: (re)open recording after a previous shutdown."""
    global _recorder, _closed
    with _lock:
        _closed = False
        if _recorder is None:
            _recorder = _build_recorder()
        return _recorder


class _RecordingObserver:
    """Feeds each runtime event to fact recording, then to ``primary`` as is.

    ``primary`` (the stream bridge) raises on a full buffer to stop the run,
    so its return values and exceptions pass through unchanged: wrapping
    never alters a run.
    """

    def __init__(self, primary: Any, recorder: FactRecorder) -> None:
        self._primary = primary
        self._recorder = recorder

    @property
    def enabled(self) -> bool:
        return True

    def emit(self, event: Any) -> bool:
        recorded = False
        try:
            recorded = self._recorder.emit(event)
        except Exception:
            logger.warning("Fact recording failed for a runtime event", exc_info=True)
        primary = self._primary
        if primary is None or not getattr(primary, "enabled", True):
            return recorded
        return primary.emit(event)

    def __getattr__(self, name: str) -> Any:
        primary = self.__dict__.get("_primary")
        if primary is None:
            raise AttributeError(name)
        return getattr(primary, name)


def compose_run_observer(primary: Any, run_id: str) -> Any:
    """Return ``primary`` plus fact recording when ``run_id`` is being recorded.

    Runs that are not recorded get ``primary`` back untouched (possibly
    ``None``), so a disabled switch adds no wrapper and no payload building.
    """
    try:
        recorder = current_fact_recorder()
        if recorder is None or not recorder.is_recording(run_id):
            return primary
    except Exception:
        logger.warning("Fact recorder unavailable; runtime events go to the primary observer only", exc_info=True)
        return primary
    return _RecordingObserver(primary, recorder)


def _bind_run_trace(run_id: str, traceparent: Any) -> None:
    """Make the run's trace the inbound W3C trace, recorded or not.

    Facts and the event stream read the same identity registry, so binding
    here (rather than only for recorded runs) keeps stream trace ids
    independent of the observability switch.
    """
    try:
        parent = parse_traceparent(traceparent or None)
    except ValueError:
        return
    if parent is not None:
        bind_runtime_trace_identity(run_id, trace_id=parent.trace_id, parent_span_id=parent.parent_id)


def record_run_queued(context: Any) -> None:
    """Bind the run's trace and open its facts before admission."""
    try:
        _bind_run_trace(str(context.run_id), getattr(context, "traceparent", None))
    except Exception:
        logger.warning("Failed to bind the run trace", exc_info=True)
    try:
        recorder = get_fact_recorder()
        if recorder is None:
            return
        recorder.run_queued(
            run_id=str(context.run_id),
            session_id=str(context.session_id),
            turn_id=int(context.turn_id),
            workspace_id=str(context.workspace_id),
            user_id=getattr(context, "username", None),
            entry=str(getattr(context, "entry", "") or "chat"),
            agent_mode=getattr(context, "agent_mode", None),
            model_provider=getattr(context, "model_provider", None),
        )
    except Exception:
        logger.warning("Failed to record queued run", exc_info=True)


def record_run_started(context: Any) -> None:
    """Mark the run started with its prepared context (allocated turn, model).

    A recorded run also becomes the observability scope of the calling task,
    so helper model calls made outside the agent loop (such as language
    detection while building prompts) count toward it. The run manager
    executes every run in its own task, which bounds the scope to that run.
    """
    recorder = current_fact_recorder()
    if recorder is None:
        return
    try:
        run_id = str(context.run_id)
        recorder.run_started(
            run_id=run_id,
            turn_id=int(context.turn_id),
            agent_mode=getattr(context, "agent_mode", None),
            model_provider=getattr(context, "model_provider", None),
        )
        if recorder.is_recording(run_id):
            enter_observability_context(
                run_id=run_id,
                session_id=str(context.session_id),
                turn_id=int(context.turn_id),
                parent_key="run:{}".format(run_id),
            )
    except Exception:
        logger.warning("Failed to record run start", exc_info=True)


def record_run_ended(run_id: str, *, status: str, cancel_reason: Optional[str] = None, error: Any = None) -> None:
    """Close a run's facts; ``error`` is the terminal ``RuntimeErrorInfo``, if any."""
    recorder = current_fact_recorder()
    if recorder is None:
        return
    try:
        recorder.run_ended(
            run_id=run_id,
            status=status,
            cancel_reason=cancel_reason,
            error_code=getattr(error, "error_code", None),
        )
    except Exception:
        logger.warning("Failed to record run end", exc_info=True)


def abandon_run_facts(run_id: str) -> None:
    """Give a run that never reported its end an ``Interrupted`` summary."""
    recorder = current_fact_recorder()
    if recorder is None:
        return
    try:
        recorder.abandon_run(run_id)
    except Exception:
        logger.warning("Failed to close abandoned run facts: %s", run_id, exc_info=True)


class _RoutedLlmCall:
    """One helper model call (task / summary / memory) inside a recorded run."""

    def __init__(self, recorder: FactRecorder, *, purpose: str, model: Optional[str], provider: Optional[str]) -> None:
        context = get_observability_context()
        self._recorder = recorder
        self._context = context
        self._span_key = "llm:routed:{}:{}".format(purpose, uuid.uuid4().hex[:12])
        self._model = model
        self._provider = provider
        self._emit(
            RuntimeEventType.LLM_STARTED,
            {
                "caller": LlmCaller.TOOL if purpose in _TOOL_LLM_PURPOSES else LlmCaller.AUXILIARY,
                "request_label": purpose,
                "model": model,
            },
        )

    def succeeded(self, response: Any) -> None:
        usage = getattr(response, "usage", None)
        self._emit(
            RuntimeEventType.LLM_FINISHED,
            {
                "status": RuntimeStatus.SUCCESS,
                "model": getattr(response, "model", None) or self._model,
                "model_provider": self._provider,
                "usage": usage if isinstance(usage, dict) else {},
                "finish_reason": getattr(response, "finish_reason", None),
            },
        )

    def failed(self, exc: BaseException) -> None:
        self._emit(
            RuntimeEventType.LLM_FAILED,
            {
                "status": RuntimeStatus.ERROR,
                "error_type": type(exc).__name__,
                "model": self._model,
                "model_provider": self._provider,
            },
        )

    def _emit(self, event_type: str, payload: dict[str, Any]) -> None:
        try:
            self._recorder.emit(
                RuntimeEvent(
                    type=event_type,
                    run_id=self._context.run_id,
                    session_id=self._context.session_id,
                    turn_id=self._context.turn_id,
                    span_key=self._span_key,
                    parent_key=self._context.parent_key,
                    payload=payload,
                )
            )
        except Exception:
            logger.debug("Failed to record routed model call", exc_info=True)


def _start_routed_llm_call(purpose: str, model: Optional[str], provider: Optional[str]) -> Optional[_RoutedLlmCall]:
    try:
        run_id = get_observability_context().run_id
        with _lock:
            recorder = _recorder
        if not run_id or recorder is None or not recorder.is_recording(run_id):
            return None
        return _RoutedLlmCall(recorder, purpose=purpose, model=model, provider=provider)
    except Exception:
        logger.debug("Failed to start routed model call record", exc_info=True)
        return None


def observe_routed_llm_call(
    call: Callable[[], _T],
    *,
    purpose: str,
    model: Optional[str] = None,
    model_provider: Optional[str] = None,
) -> _T:
    """Run ``call`` and record it as a model call of the current run, if any.

    The events go to the fact recorder only, never to the stream bridge, so
    helper calls do not show up as model nodes in the chat. ``call``'s result
    and exceptions pass through unchanged.
    """
    observation = _start_routed_llm_call(purpose, model, model_provider)
    if observation is None:
        return _observe_background_llm_call(call, model_provider)
    try:
        response = call()
    except BaseException as exc:
        observation.failed(exc)
        raise
    observation.succeeded(response)
    return response


def _observe_background_llm_call(call: Callable[[], _T], model_provider: Optional[str]) -> _T:
    """Model calls outside any recorded run only count toward process metrics."""
    started = time.monotonic()
    status = FactStatus.ERROR
    usage: Any = None
    try:
        response = call()
        status, usage = FactStatus.SUCCESS, getattr(response, "usage", None)
        return response
    finally:
        _record_background_llm_metrics(status, started, usage, model_provider)


def _record_background_llm_metrics(status: str, started: float, usage: Any, model_provider: Optional[str]) -> None:
    try:
        usage = usage if isinstance(usage, dict) else {}
        record_llm_metrics(
            {
                "status": status,
                "duration_ms": int((time.monotonic() - started) * 1000),
                "attrs": {
                    "model_provider": model_provider,
                    "tokens_input": usage.get("prompt_tokens"),
                    "tokens_output": usage.get("completion_tokens"),
                    "tokens_cache_hit": usage.get("cache_hit_tokens"),
                },
            },
            scope="background",
        )
    except Exception:
        logger.debug("Failed to record background model call metrics", exc_info=True)


def shutdown_fact_recorder(timeout: float = 5.0) -> bool:
    global _recorder, _closed
    with _lock:
        recorder, _recorder, _closed = _recorder, None, True
    if recorder is None:
        return True
    try:
        flushed = recorder.close(timeout)
    except Exception:
        logger.warning("Failed to shut down fact recorder", exc_info=True)
        return False
    if not flushed:
        METRICS.add("agent.observability.shutdown.drain_timeout")
        logger.warning("Run facts were still queued at shutdown; the next start backfills unfinished runs")
    return flushed
