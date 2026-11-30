# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Live run-fact recording: the single entry point of the v3 write chain.

``FactRecorder`` is a ``RuntimeObserver`` (it receives the runtime events the
trace facades already emit) plus three run-lifecycle calls made by the run
manager: queued (before admission), started (context prepared) and ended.
Every record is whitelisted, folded into the run's accumulator *before* it is
queued, then handed to the bounded writer. Nothing here ever raises into
business code.
"""

from __future__ import annotations

from collections import OrderedDict
from dataclasses import dataclass, field
from pathlib import Path
import threading
import time
from typing import Any, Callable, Optional

from integration.observability.events import RuntimeEvent, RuntimeEventType
from integration.observability.facts.accumulator import RunAccumulator
from integration.observability.facts.failure import is_cancellation, normalize_status, run_failure_category
from integration.observability.facts.projector import RunProjector
from integration.observability.facts.schema import (
    SCHEMA_VERSION,
    Entry,
    FactEvent,
    FactStatus,
    FailureCategory,
    RecordKind,
    sanitize_record,
)
from integration.observability.facts.writer import FactWriter
from integration.observability.identity import resolve_runtime_identity
from integration.observability.metrics import METRICS
from utils.logging import get_logger

logger = get_logger("observability.facts.recorder")

# Bounds the model calls remembered as still running when their run ended.
_MAX_LATE_MODEL_CALLS = 1024


def _now_ms() -> int:
    return int(time.time() * 1000)


@dataclass
class _RunState:
    log_dir: Path
    base: dict[str, Any]
    root_span_id: str
    projector: RunProjector
    accumulator: RunAccumulator
    start_attrs: dict[str, Any]
    started_written: bool = False
    # Set once run.ended is written: a late event from another thread is dropped.
    closed: bool = False
    lock: threading.Lock = field(default_factory=threading.Lock)


class FactRecorder:
    """Records the runs opened while observability was on; others cost one dict lookup."""

    def __init__(
        self,
        *,
        writer: FactWriter,
        log_dir_for: Callable[[str], Optional[Path]],
    ) -> None:
        self._writer = writer
        self._log_dir_for = log_dir_for
        self._runs: dict[str, _RunState] = {}
        # Ended runs whose summary is still queued: crash recovery in another
        # process reads the disk, so they stay leased until the summary lands.
        self._unflushed: set[str] = set()
        # Model calls a run left running when it ended normally, e.g. the last
        # round's reasoning summary, which is not awaited: (run, span) -> start.
        self._late_model_calls: OrderedDict[tuple[str, str], int] = OrderedDict()
        self._lock = threading.Lock()
        self.created_ms = _now_ms()

    @property
    def writer(self) -> FactWriter:
        return self._writer

    def is_recording(self, run_id: str) -> bool:
        with self._lock:
            return run_id in self._runs

    def live_run_ids(self) -> frozenset[str]:
        with self._lock:
            return frozenset(self._runs) | frozenset(self._unflushed)

    def emit(self, event: RuntimeEvent) -> bool:
        with self._lock:
            state = self._runs.get(event.run_id)
        if state is None:
            self._record_late_model_call(event)
            return False
        with state.lock:
            closed = state.closed
            if not closed:
                self._ensure_started(state)
                for record in state.projector.project(event):
                    self._accept(state, record)
        if closed:
            self._record_late_model_call(event)
        return not closed

    def run_queued(
        self,
        *,
        run_id: str,
        session_id: str,
        turn_id: int,
        workspace_id: str,
        user_id: Optional[str],
        entry: str,
        agent_mode: Optional[str] = None,
        model: Optional[str] = None,
        model_provider: Optional[str] = None,
        queued_ms: Optional[int] = None,
    ) -> None:
        """Open a run's account before admission; nothing is written yet.

        Runs that end while queued (admission timeout, early cancel) still get
        a summary, while executed runs take their turn and start time from
        ``run_started`` once the context is prepared.
        """
        log_dir = self._log_dir_for(workspace_id)
        if log_dir is None:
            return
        self._open_run(
            run_id=run_id,
            session_id=session_id,
            turn_id=turn_id,
            workspace_id=workspace_id,
            user_id=user_id,
            start_ms=queued_ms if queued_ms is not None else _now_ms(),
            log_dir=log_dir,
            start_attrs={
                "model": model,
                "model_provider": model_provider,
                "agent_mode": agent_mode,
                "entry": entry if entry in Entry.ALL else Entry.CHAT,
            },
        )

    def run_started(
        self,
        *,
        run_id: str,
        turn_id: Optional[int] = None,
        agent_mode: Optional[str] = None,
        model_provider: Optional[str] = None,
        start_ms: Optional[int] = None,
    ) -> None:
        """Adopt the prepared context's values and write ``run.started``."""
        with self._lock:
            state = self._runs.get(run_id)
        if state is None:
            return
        with state.lock:
            if not state.started_written:
                if turn_id is not None:
                    state.base["turn_id"] = int(turn_id)
                    state.projector = RunProjector(state.base, state.root_span_id)
                for key, value in (("agent_mode", agent_mode), ("model_provider", model_provider)):
                    if value:
                        state.start_attrs[key] = value
                state.accumulator.start_ms = start_ms if start_ms is not None else _now_ms()
            self._ensure_started(state)

    def run_ended(
        self,
        *,
        run_id: str,
        status: str,
        cancel_reason: Optional[str] = None,
        error_code: Optional[str] = None,
        end_ms: Optional[int] = None,
    ) -> None:
        state = self._take_for_closing(run_id)
        if state is None:
            return
        try:
            self._close_run(
                state,
                status=normalize_status(status),
                cancel_reason=cancel_reason,
                error_code=error_code,
                end_ms=end_ms if end_ms is not None else _now_ms(),
            )
        finally:
            self._release_after_flush(run_id)

    def abandon_run(self, run_id: str) -> None:
        """Close a run that never reported its end, so it still gets a summary."""
        state = self._take_for_closing(run_id)
        if state is None:
            return
        try:
            self._interrupt(state)
        finally:
            self._release_after_flush(run_id)

    def close(self, timeout: float = 5.0) -> bool:
        with self._lock:
            states = list(self._runs.values())
            self._runs.clear()
            # Still leased until their summaries land, as for any ended run.
            self._unflushed.update(str(state.base["run_id"]) for state in states)
        for state in states:
            try:
                self._interrupt(state)
            finally:
                self._release_after_flush(str(state.base["run_id"]))
        return self._writer.close(timeout)

    def _take_for_closing(self, run_id: str) -> Optional[_RunState]:
        with self._lock:
            state = self._runs.pop(run_id, None)
            if state is not None:
                self._unflushed.add(run_id)
            return state

    def _release_after_flush(self, run_id: str) -> None:
        def release() -> None:
            with self._lock:
                self._unflushed.discard(run_id)

        # Queued tasks run after the records submitted before them.
        if not self._writer.submit_task(release):
            release()

    def _open_run(
        self,
        *,
        run_id: str,
        session_id: str,
        turn_id: int,
        workspace_id: str,
        user_id: Optional[str],
        start_ms: int,
        log_dir: Path,
        start_attrs: dict[str, Any],
    ) -> _RunState:
        # The run's trace was bound before recording was decided, so facts and
        # the event stream share it whether or not the run is recorded.
        trace_id, root_span_id, _ = resolve_runtime_identity(
            run_id,
            span_key="run:{}".format(run_id),
            event_type=FactEvent.RUN_STARTED,
        )
        base = {
            "run_id": run_id,
            "session_id": session_id,
            "turn_id": int(turn_id),
            "workspace_id": workspace_id,
            "user_id": user_id or None,
            "trace_id": trace_id,
        }
        state = _RunState(
            log_dir=log_dir,
            base=base,
            root_span_id=root_span_id,
            projector=RunProjector(base, root_span_id),
            accumulator=RunAccumulator(base=base, start_ms=start_ms),
            start_attrs=start_attrs,
        )
        with self._lock:
            self._runs[run_id] = state
        return state

    def _ensure_started(self, state: _RunState) -> None:
        """Write ``run.started`` once, before any other record of the run."""
        if state.started_written:
            return
        state.started_written = True
        self._accept(
            state,
            self._run_event(
                state,
                FactEvent.RUN_STARTED,
                end_ms=state.accumulator.start_ms,
                status=FactStatus.SUCCESS,
                attrs=state.start_attrs,
            ),
        )

    @staticmethod
    def _run_event(
        state: _RunState,
        event_name: str,
        *,
        end_ms: int,
        status: str,
        attrs: Optional[dict[str, Any]] = None,
        failure_category: Optional[str] = None,
    ) -> dict[str, Any]:
        start_ms = state.accumulator.start_ms
        end_ms = max(end_ms, start_ms) if event_name == FactEvent.RUN_ENDED else start_ms
        record: dict[str, Any] = {
            "schema_version": SCHEMA_VERSION,
            "record": RecordKind.EVENT,
            "event": event_name,
            **state.base,
            "span_id": state.root_span_id,
            "parent_span_id": None,
            "start_ms": start_ms,
            "end_ms": end_ms,
            "duration_ms": end_ms - start_ms,
            "status": status,
            "attrs": {key: value for key, value in (attrs or {}).items() if value is not None},
        }
        if failure_category:
            record["failure_category"] = failure_category
        return record

    def _accept(self, state: _RunState, record: dict[str, Any]) -> None:
        result = sanitize_record(record)
        if result.dropped_fields:
            METRICS.add("agent.observability.fields.dropped", len(result.dropped_fields))
        if result.record is None:
            METRICS.add("agent.observability.events.dropped", reason="invalid")
            logger.debug("Dropped invalid observability fact: %s", result.error)
            return
        state.accumulator.add(result.record)
        if result.record.get("event") == FactEvent.LLM_ENDED:
            record_llm_metrics(result.record, scope="run")
        if not self._writer.submit(state.log_dir, result.record, summary=False):
            state.accumulator.mark_incomplete()

    def _close_run(
        self,
        state: _RunState,
        *,
        status: str,
        cancel_reason: Optional[str],
        error_code: Optional[str],
        end_ms: int,
        interrupted: bool = False,
    ) -> None:
        with state.lock:
            category = (
                FailureCategory.INTERRUPTED
                if interrupted
                else run_failure_category(
                    status=status,
                    cancel_reason=cancel_reason,
                    error_code=error_code,
                    last_failed_unit_category=state.accumulator.last_failed_unit_category,
                )
            )
            if interrupted:
                state.accumulator.mark_incomplete()
            self._ensure_started(state)
            for record in state.projector.close_open_units(end_ms=end_ms, run_status=status):
                self._accept(state, record)
            # A cut run's calls were just closed as cancelled; what is still
            # open belongs to a run that ended normally and may end later.
            self._remember_late_model_calls(str(state.base["run_id"]), state.projector.open_model_calls())
            run_ended = self._run_event(
                state,
                FactEvent.RUN_ENDED,
                end_ms=end_ms,
                status=status,
                failure_category=category,
            )
            self._accept(state, run_ended)
            summary = sanitize_record(
                state.accumulator.build_summary(end_ms=end_ms, status=status, failure_category=category)
            )
            state.closed = True
        if summary.record is None:
            logger.warning("Run summary failed validation: run_id=%s error=%s", state.base["run_id"], summary.error)
            return
        _record_run_metrics(summary.record, state.accumulator)
        if not self._writer.submit(state.log_dir, summary.record, summary=True):
            logger.warning("Run summary dropped: run_id=%s", state.base["run_id"])

    def _remember_late_model_calls(self, run_id: str, calls: dict[str, int]) -> None:
        if not calls:
            return
        with self._lock:
            for span_id, start_ms in calls.items():
                self._late_model_calls[(run_id, span_id)] = start_ms
            while len(self._late_model_calls) > _MAX_LATE_MODEL_CALLS:
                self._late_model_calls.popitem(last=False)

    def _record_late_model_call(self, event: RuntimeEvent) -> None:
        """A call that ends after its run counts toward the process metrics only."""
        if event.type not in (RuntimeEventType.LLM_FINISHED, RuntimeEventType.LLM_FAILED):
            return
        with self._lock:
            start_ms = self._late_model_calls.pop((event.run_id, event.span_id), None)
        if start_ms is None:
            return
        try:
            payload = event.payload or {}
            usage = payload.get("usage") if isinstance(payload.get("usage"), dict) else {}
            failed = event.type == RuntimeEventType.LLM_FAILED
            status = normalize_status(payload.get("status") or ("error" if failed else ""))
            if is_cancellation(payload.get("error_type")):
                status = FactStatus.CANCELLED
            record_llm_metrics(
                {
                    "status": status,
                    "duration_ms": max(0, int(event.timestamp_ms) - start_ms),
                    "attrs": {
                        "model_provider": payload.get("model_provider"),
                        "tokens_input": usage.get("prompt_tokens"),
                        "tokens_output": usage.get("completion_tokens"),
                        "tokens_cache_hit": usage.get("cache_hit_tokens"),
                    },
                },
                scope="background",
            )
        except Exception:
            logger.debug("Failed to record a late model call", exc_info=True)

    def _interrupt(self, state: _RunState) -> None:
        self._close_run(
            state,
            status=FactStatus.ERROR,
            cancel_reason=None,
            error_code=None,
            end_ms=_now_ms(),
            interrupted=True,
        )


def record_llm_metrics(record: dict[str, Any], *, scope: str) -> None:
    """Process metrics for one finished model call (``scope``: run / background)."""
    attrs = record.get("attrs") or {}
    provider = attrs.get("model_provider")
    METRICS.add("agent.llm.call.count", model_provider=provider, status=record.get("status"), scope=scope)
    METRICS.observe("agent.llm.duration", int(record.get("duration_ms") or 0), model_provider=provider)
    for token_type, key in (("input", "tokens_input"), ("output", "tokens_output"), ("cache_hit", "tokens_cache_hit")):
        METRICS.add(
            "agent.llm.token.count",
            int(attrs.get(key) or 0),
            model_provider=provider,
            token_type=token_type,
            scope=scope,
        )


def _record_run_metrics(summary: dict[str, Any], accumulator: RunAccumulator) -> None:
    METRICS.add("agent.run.count", status=summary["status"], agent_mode=summary.get("agent_mode"))
    METRICS.observe("agent.run.duration", summary["duration_ms"], status=summary["status"])
    if not summary.get("complete", True):
        METRICS.add("agent.observability.runs.incomplete")
    for call in accumulator.direct_tool_calls():
        tool_name = METRICS.tool_label(call.name)
        METRICS.add("agent.tool.call.count", tool_name=tool_name, status=call.status)
        METRICS.observe("agent.tool.duration", call.interval[1] - call.interval[0], tool_name=tool_name)
