# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Tool batch execution: parallel and sequential dispatch over ToolOutcome."""

from __future__ import annotations

import asyncio
import dataclasses
import json
import threading
import time
import weakref
from builtins import BaseExceptionGroup
from collections.abc import Mapping, Sequence
from contextvars import copy_context
from dataclasses import dataclass, field
from typing import Any, Callable, Dict, Iterable, List, Optional

from agent.core.shared.authoritative_answers import (
    AUTHORITATIVE_ANSWERS_STATE_KEY,
    CONTINUE_AFTER_AUTHORITATIVE_NOTE,
    answer_text,
)
from agent.core.shared.evidence_receipts import sanitize_receipts
from agent.core.shared.tool_outcome_status import content_indicates_failure
from agent.exceptions import WorkflowCancelledError
from agent.runtime.async_utils import (
    call_async_or_thread,
    find_group_exception,
    is_async_callable,
)
from utils.logging import get_logger
from utils.streaming import try_get_stream_writer
from agent.runtime.event_types import AUTHORITATIVE_RESULT_EVENT
from agent.runtime.offload import OffloadPoolSaturated
from agent.tools.base import (
    BaseTool,
    ToolBatchResult,
    ToolCapacityExhausted,
    ToolContext,
    ToolInvocation,
    ToolOutcome,
)
from agent.tools.events import (
    emit_protocol_event,
    emit_tool_cancelled_observation,
    emit_tool_finished,
    emit_tool_started,
    tool_observability_fields,
)
from agent.tools.execution_policy import (
    ToolPermit,
    acquire_tool_permit,
    executor_failure_outcome,
    release_permit_on_completion,
    resolve_tool_execution_policy,
)
from agent.tools.scheduling import plan_barriered_tool_batches

logger = get_logger("tools.executor")


_MAX_BACKGROUND_SYNC_TOOL_TASKS = 32
_MAX_CHECKPOINT_QUERY_EVIDENCE_BYTES = 64 * 1024
_MAX_CHECKPOINT_QUERY_EVIDENCE_RECORDS = 128


@dataclass
class _BackgroundSyncToolState:
    """Bound and observable ownership for sync workers past a tool deadline."""

    tasks: set[asyncio.Task[Any]] = field(default_factory=set)


_BACKGROUND_SYNC_TOOL_STATES: weakref.WeakKeyDictionary[asyncio.AbstractEventLoop, _BackgroundSyncToolState] = (
    weakref.WeakKeyDictionary()
)
_BACKGROUND_SYNC_TOOL_STATES_LOCK = threading.Lock()


def _background_sync_tool_state() -> _BackgroundSyncToolState:
    loop = asyncio.get_running_loop()
    with _BACKGROUND_SYNC_TOOL_STATES_LOCK:
        state = _BACKGROUND_SYNC_TOOL_STATES.get(loop)
        if state is None:
            state = _BackgroundSyncToolState()
            _BACKGROUND_SYNC_TOOL_STATES[loop] = state
        return state


_SAFE_SCRIPT_EXECUTION_ERROR = "Error: Script execution failed due to an internal error."

_ONTOLOGY_SCOPED_TOOLS = frozenset(
    {
        "ontology_context",
        "business_data_search",
        "execute_script",
    }
)


def _business_operation_call(
    *, name: str, args: Mapping[str, Any], context: ToolContext
) -> tuple[str, str] | None:
    if name != "business_data_search":
        return None
    action = str(args.get("action") or "query").strip().lower()
    operation = "business_data_search.{}".format(action)
    bindings = context.preflight_ontology_operation_bindings
    binding = bindings.get(operation) if isinstance(bindings, Mapping) else None
    if not isinstance(binding, Mapping):
        return None
    if binding.get("kind") != "tool" or binding.get("tool_name") != name or binding.get("action") != action:
        return None
    return operation, "tool:{}:{}".format(name, action)


def _confirmed_business_operation_error(
    *, operation: str | None, context: ToolContext
) -> str | None:
    recorder = context.argument_continuation
    if recorder is None:
        return None
    snapshot = recorder.snapshot()
    required = set(snapshot.get("required_operations") or [])
    expected = sorted(item for item in required if str(item).startswith("business_data_search."))
    if expected and operation not in required:
        return (
            "Error: CONFIRMED_OPERATION_MISMATCH: this continuation requires {}. "
            "Call the confirmed business_data_search action instead."
        ).format(json.dumps(expected, ensure_ascii=False))
    return None


def _successful_business_operation_payload(content: Any) -> Any:
    from agent.tools.execute_script_evidence import _successful_structured_tool_output

    payload = _successful_structured_tool_output(content)
    if isinstance(payload, Mapping) and str(payload.get("status") or "").strip().casefold() == "partial":
        return None
    return payload


def _bounded_business_operation_records(records: Sequence[Mapping[str, Any]]) -> list[dict[str, Any]]:
    """Keep checkpoint evidence bounded without changing the provider result."""

    bounded: list[dict[str, Any]] = []
    size = 2
    for record in records[:_MAX_CHECKPOINT_QUERY_EVIDENCE_RECORDS]:
        candidate = dict(record)
        encoded = json.dumps(
            candidate,
            ensure_ascii=False,
            separators=(",", ":"),
            allow_nan=False,
        ).encode("utf-8")
        if size + len(encoded) + (1 if bounded else 0) > _MAX_CHECKPOINT_QUERY_EVIDENCE_BYTES:
            break
        bounded.append(candidate)
        size += len(encoded) + (1 if len(bounded) > 1 else 0)
    return bounded


async def aexecute_tool_batch(
    tool_calls: Sequence[ToolInvocation],
    context: ToolContext,
) -> ToolBatchResult:
    """Execute normalized invocations without blocking the caller event loop.

    Provider-specific payloads, including OpenAI ``tool_calls`` dictionaries,
    must be converted by the owning adapter before reaching this boundary.
    Native async tools are awaited directly; synchronous tools are isolated by
    the lifespan-owned bounded tool pool in :func:`_ainvoke_tool`.
    """
    if not tool_calls:
        return ToolBatchResult()

    subagent_event_emitter = _make_subagent_event_emitter(context)
    tasks: List[Dict[str, Any]] = []
    early_outputs: List[Dict[str, Any]] = []

    for index, tool_call in enumerate(tool_calls):
        task = _build_tool_task(
            tool_call,
            index=index,
            context=context,
            subagent_event_emitter=subagent_event_emitter,
        )
        if "prebuilt_output" in task:
            early_outputs.append(task["prebuilt_output"])
            continue
        tasks.append(task)

    outputs = list(early_outputs)
    completed_tasks = 0
    batches = plan_barriered_tool_batches(
        tasks,
        is_concurrency_safe=lambda task: bool(task["spec"].concurrency_safe),
    )
    for batch in batches:
        batch_tasks = list(batch.items)
        if batch.parallel:
            batch_outputs = await _aexecute_parallel_batch(
                batch_tasks,
                context,
                subagent_event_emitter,
            )
        else:
            batch_outputs = [
                await _aexecute_single_task(
                    batch_tasks[0],
                    context,
                    subagent_event_emitter,
                )
            ]
        outputs.extend(batch_outputs)
        completed_tasks += len(batch_tasks)
        if any(output["outcome"].terminal for output in batch_outputs):
            outputs.extend(_build_skipped_outputs(tasks[completed_tasks:]))
            break

    outputs.sort(key=lambda item: item["index"])
    return _aggregate_outputs(outputs)


def _aggregate_outputs(outputs: List[Dict[str, Any]]) -> ToolBatchResult:
    messages: List[Dict[str, Any]] = []
    state_updates: Dict[str, Any] = {}
    tool_intervals_ms: List[Dict[str, int]] = []
    terminal = False
    terminal_tool_call_id: Optional[str] = None
    terminal_content: Optional[str] = None

    for output in outputs:
        outcome: ToolOutcome = output["outcome"]
        interval = output.get("tool_interval_ms")
        if isinstance(interval, dict):
            tool_intervals_ms.append(interval)
        if outcome.content is not None:
            messages.append(
                {
                    "role": "tool",
                    "content": outcome.content,
                    "tool_call_id": output["tool_call_id"],
                    "name": output["name"],
                }
            )
        if outcome.state_updates:
            for key, value in outcome.state_updates.items():
                if key in {
                    "read_document_records",
                    "evolution_recall_records",
                    AUTHORITATIVE_ANSWERS_STATE_KEY,
                } and isinstance(value, list):
                    existing = list(state_updates.get(key) or [])
                    existing.extend(value)
                    state_updates[key] = existing
                else:
                    state_updates[key] = value
        if outcome.terminal and not terminal:
            terminal_tool_call_id = output["tool_call_id"]
            terminal_content = outcome.content
        if outcome.terminal:
            terminal = True

    return ToolBatchResult(
        messages=messages,
        state_updates=state_updates,
        terminal=terminal,
        tool_intervals_ms=tool_intervals_ms,
        terminal_tool_call_id=terminal_tool_call_id,
        terminal_content=terminal_content,
    )


def _emit_authoritative_result(
    context: ToolContext,
    policy: Any,
    outcome: ToolOutcome,
    *,
    tool_name: str,
    tool_call_id: Optional[str],
) -> None:
    """Publish a verified result so protocol bridges need no tool knowledge."""

    if not policy.authoritative or outcome.outcome_class != "authoritative_terminal":
        return
    result = outcome.public_result
    if not isinstance(result, Mapping):
        return
    emit_protocol_event(
        context=context,
        event_type=AUTHORITATIVE_RESULT_EVENT,
        source={"node": "agent_loop", "component": "tool"},
        payload={"tool_call_id": tool_call_id, "tool_name": tool_name, "result": dict(result)},
    )
    record = getattr(getattr(context, "argument_continuation", None), "record_authoritative_result", None)
    if getattr(context, "caller", None) == "main" and callable(record):
        # Lets a later turn of this session anchor identity grounding to this turn's
        # own user request. The verified result is never withheld for this: if the
        # marker cannot be persisted, a later turn may anchor to an older request.
        try:
            record(tool_name=tool_name, tool_call_id=tool_call_id)
        except Exception:
            logger.warning("Failed to record authoritative result marker for %s", tool_name, exc_info=True)


def _turn_continues_after(context: ToolContext, policy: Any, outcome: ToolOutcome) -> bool:
    """Whether ``outcome`` is a main-agent verified result the turn is configured to go on after."""
    if not policy.authoritative or not outcome.terminal or outcome.outcome_class != "authoritative_terminal":
        return False
    return getattr(context, "caller", None) == "main" and bool(
        getattr(context.agent_config, "authoritative_result_continue_turn", False)
    )


def _continue_after_authoritative_result(
    context: ToolContext,
    policy: Any,
    outcome: ToolOutcome,
) -> ToolOutcome:
    """Pin a verified answer and let the main agent finish the rest of the request.

    Ending the turn on the verified result left any other part of the user's
    message unanswered.  The rendered answer is moved out of ``final_output``
    into the pinned list, so it still reaches the user verbatim ahead of
    whatever the model adds; only the model-facing tool message gains a note.
    """
    if not _turn_continues_after(context, policy, outcome):
        return outcome
    updates = dict(outcome.state_updates or {})
    answer = answer_text(updates.pop("final_output", None))
    if not answer:
        return outcome
    results = updates.get("results")
    if isinstance(results, Mapping):
        # The engine writes the composed answer here when the turn ends.
        updates["results"] = {key: value for key, value in results.items() if key != "output"}
    updates[AUTHORITATIVE_ANSWERS_STATE_KEY] = [answer]
    content = CONTINUE_AFTER_AUTHORITATIVE_NOTE
    if outcome.content:
        content = "{}\n\n{}".format(outcome.content, content)
    return dataclasses.replace(outcome, content=content, state_updates=updates, terminal=False)


def _build_tool_task(
    tool_call: ToolInvocation,
    *,
    index: int,
    context: ToolContext,
    subagent_event_emitter: Optional[Callable[[str, Dict[str, Any]], None]],
) -> Dict[str, Any]:
    from agent.tools.registry import get_tool_spec

    if not isinstance(tool_call, ToolInvocation):
        raise TypeError("execute_tool_batch expects ToolInvocation instances")

    name = tool_call.name
    args = dict(tool_call.arguments)
    tool_call_id = tool_call.id
    spec = get_tool_spec(
        name,
        selected_ontology_id=context.selected_ontology_id,
        selected_ontology_version=context.selected_ontology_version,
        workspace_id=context.workspace_id,
    )
    safe_name = name or "unknown_tool"

    progress_message = _build_tool_progress_message(name=name, args=args) or "调用工具: {}".format(safe_name)

    if not spec:
        raw_output = "Error: Tool '{}' not found.".format(safe_name)
        emit_tool_started(
            context=context,
            tool_name=safe_name,
            tool_call_id=tool_call_id,
            tool_input=args,
            message=progress_message,
        )
        emit_tool_finished(
            context=context,
            tool_name=safe_name,
            tool_call_id=tool_call_id,
            status="error",
            raw_output=raw_output,
            error=raw_output,
            elapsed_ms=0,
            evidence_receipts=(),
        )
        now_ms = _now_monotonic_ms()
        return {
            "index": index,
            "tool_call_id": tool_call_id,
            "name": safe_name,
            "prebuilt_output": {
                "index": index,
                "tool_call_id": tool_call_id,
                "name": safe_name,
                "outcome": ToolOutcome(content=raw_output),
                "tool_interval_ms": {
                    "started_at_ms": now_ms,
                    "finished_at_ms": now_ms,
                    "elapsed_ms": 0,
                },
            },
        }

    if context.caller not in spec.allowed_callers:
        raw_output = "Error: Tool '{}' is not available for {} agents.".format(
            safe_name,
            context.caller,
        )
        emit_tool_started(
            context=context,
            tool_name=safe_name,
            tool_call_id=tool_call_id,
            tool_input=args,
            message=progress_message,
        )
        emit_tool_finished(
            context=context,
            tool_name=safe_name,
            tool_call_id=tool_call_id,
            status="error",
            raw_output=raw_output,
            error=raw_output,
            elapsed_ms=0,
            evidence_receipts=(),
        )
        now_ms = _now_monotonic_ms()
        return {
            "index": index,
            "tool_call_id": tool_call_id,
            "name": safe_name,
            "prebuilt_output": {
                "index": index,
                "tool_call_id": tool_call_id,
                "name": safe_name,
                "outcome": ToolOutcome(content=raw_output),
                "tool_interval_ms": {
                    "started_at_ms": now_ms,
                    "finished_at_ms": now_ms,
                    "elapsed_ms": 0,
                },
            },
        }

    return {
        "index": index,
        "name": safe_name,
        "args": args,
        "tool_call_id": tool_call_id,
        "spec": spec,
        "subagent_event_emitter": subagent_event_emitter,
    }


async def _aexecute_parallel_batch(
    batch: List[Dict[str, Any]],
    context: ToolContext,
    subagent_event_emitter: Optional[Callable[[str, Dict[str, Any]], None]],
) -> List[Dict[str, Any]]:
    global_limit = max(1, int(context.agent_config.parallel_default_max_workers or 1))
    global_semaphore = asyncio.Semaphore(global_limit)
    tool_limits = {
        task["name"]: asyncio.Semaphore(max(1, int(task["spec"].max_parallelism or global_limit))) for task in batch
    }
    outputs_by_index: Dict[int, Dict[str, Any]] = {}

    async def run_task(task: Dict[str, Any]) -> None:
        async with global_semaphore:
            async with tool_limits[task["name"]]:
                outputs_by_index[task["index"]] = await _aexecute_single_task(
                    task,
                    context,
                    subagent_event_emitter,
                )

    try:
        async with asyncio.TaskGroup() as task_group:
            for task in batch:
                task_group.create_task(
                    run_task(task),
                    name="tool-{}-{}".format(task["name"], task["index"]),
                )
    except BaseExceptionGroup as exc_group:
        cancellation = find_group_exception(exc_group, WorkflowCancelledError)
        if cancellation is not None:
            raise cancellation from exc_group
        raise

    return [outputs_by_index[task["index"]] for task in batch]


async def _aexecute_single_task(
    task: Dict[str, Any],
    context: ToolContext,
    subagent_event_emitter: Optional[Callable[[str, Dict[str, Any]], None]],
) -> Dict[str, Any]:
    from agent.tools.registry import get_tool_schema_for_context, validate_tool_arguments

    name = task["name"]
    spec: BaseTool = task["spec"]
    args = task["args"]
    tool_call_id = task.get("tool_call_id")
    started_at_ms = _now_monotonic_ms()
    error_message: Optional[str] = None
    error_code: Optional[str] = None
    timeout_seconds: Optional[float] = None
    bound_operation_started = False
    bound_operation_reused = False
    bound_operation_uncertain = False
    business_operation = _business_operation_call(name=name, args=args, context=context)
    policy = resolve_tool_execution_policy(spec)
    cancel_token: Optional[threading.Event] = None
    observability_fields = tool_observability_fields(spec, args)

    emit_tool_started(
        context=context,
        tool_name=name,
        tool_call_id=tool_call_id,
        tool_input=args,
        message=_build_tool_progress_message(name=name, args=args) or "调用工具: {}".format(name),
    )

    request_schema = get_tool_schema_for_context(
        spec,
        selected_ontology_id=context.selected_ontology_id,
        selected_ontology_version=context.selected_ontology_version,
        workspace_id=context.workspace_id,
    )
    validation_error = validate_tool_arguments(spec.name, args, tool_schema=request_schema)
    if validation_error:
        if name == "rerun_script" and context.argument_continuation is not None:
            refs = getattr(context.argument_continuation, "execution_references", None)
            ref = args.get("execution_ref")
            safe_ref = ref if isinstance(ref, str) and refs is not None and ref in refs.catalog else ""
            context.argument_continuation.rerun_action(str(tool_call_id), safe_ref, state="failed")
        logger.warning("Skipping tool %s due to invalid arguments: %s", name, validation_error)
        outcome = ToolOutcome(
            content=validation_error,
            outcome_class="model_recoverable" if policy.authoritative else "plain",
        )
        terminal_status = "error"
        error_message = validation_error
    else:
        prerequisite_error = _validate_tool_prerequisites(name=name, args=args, context=context)
        operation_error = (
            _confirmed_business_operation_error(
                operation=business_operation[0] if business_operation else None,
                context=context,
            )
            if name == "business_data_search"
            else None
        )
        prerequisite_error = prerequisite_error or operation_error
        if prerequisite_error:
            logger.warning("Skipping tool %s due to unmet prerequisites: %s", name, prerequisite_error)
            outcome = ToolOutcome(
                content=prerequisite_error,
                outcome_class="model_recoverable" if policy.authoritative else "plain",
            )
            terminal_status = "error"
            error_message = prerequisite_error
        else:
            event_emitter = subagent_event_emitter
            if name == "business_data_search":
                event_emitter = _build_business_data_search_event_emitter(
                    stream_event_emitter=subagent_event_emitter,
                    tool_call_id=tool_call_id,
                    entity=str(args.get("entity") or "").strip(),
                    query=str(args.get("query") or "").strip(),
                    action=str(args.get("action") or "query").strip().lower(),
                )
            elif name == "web_search":
                event_emitter = _build_web_search_event_emitter(
                    stream_event_emitter=subagent_event_emitter,
                    tool_call_id=tool_call_id,
                    query=str(args.get("query") or "").strip(),
                )

            invocation_context = context
            if policy.authoritative:
                # A per-call token: one card timing out must not cancel its
                # siblings, while the worker thread can still observe it.
                cancel_token = threading.Event()
                invocation_context = dataclasses.replace(context, cancel_token=cancel_token)
            permit: Optional[ToolPermit] = None
            try:
                if business_operation is not None and context.argument_continuation is not None:
                    bound_operation_started, replay_content = (
                        context.argument_continuation.begin_bound_tool_operation(
                            call_id=str(tool_call_id or ""),
                            operation=business_operation[0],
                            arguments=dict(args),
                            binding=business_operation[1],
                        )
                    )
                    bound_operation_reused = replay_content is not None
                timeout_seconds = policy.timeout_seconds or _resolve_tool_timeout_seconds(context)
                if bound_operation_reused:
                    outcome = ToolOutcome(content=replay_content)
                else:
                    permit = acquire_tool_permit(policy)
                    outcome = await _ainvoke_tool(
                        spec,
                        args=args,
                        context=invocation_context,
                        tool_call_id=tool_call_id,
                        event_emitter=event_emitter,
                        timeout_seconds=timeout_seconds,
                        offload_kind=policy.sync_offload_kind,
                        permit=permit,
                    )
                terminal_status = _resolve_outcome_status(outcome)
                if terminal_status == "error":
                    error_message = outcome.content if outcome.content is not None else "tool error"
            except (WorkflowCancelledError, asyncio.CancelledError):
                _signal_cancel(cancel_token, permit)
                if bound_operation_started and context.argument_continuation is not None:
                    context.argument_continuation.mark_unknown(str(tool_call_id or ""))
                logger.info("Tool execution cancelled for %s", name)
                emit_tool_cancelled_observation(
                    context=context,
                    tool_name=name,
                    tool_call_id=tool_call_id,
                    elapsed_ms=max(0, _now_monotonic_ms() - started_at_ms),
                    observability_fields=observability_fields,
                )
                raise
            except (ToolCapacityExhausted, OffloadPoolSaturated) as exc:
                _signal_cancel(cancel_token, permit)
                logger.warning("Tool capacity exhausted tool=%s", name)
                if policy.authoritative:
                    error_code = "TOOL_CAPACITY_EXHAUSTED"
                    error_message = "工具当前并发已满 {}".format(name)
                    outcome = executor_failure_outcome(policy, tool_name=name, reason="capacity_exhausted")
                elif isinstance(exc, TimeoutError):
                    # Plain tools keep reporting background-capacity exhaustion as a timeout.
                    error_code = "TOOL_TIMEOUT"
                    error_message = "工具执行超时 {}（{} 秒）".format(
                        name,
                        _format_timeout_seconds(timeout_seconds),
                    )
                    outcome = ToolOutcome(content=error_message)
                else:
                    error_message = (
                        _SAFE_SCRIPT_EXECUTION_ERROR
                        if name == "execute_script"
                        else "工具执行失败 {}: {}".format(name, str(exc))
                    )
                    outcome = ToolOutcome(content=error_message)
                terminal_status = "error"
            except TimeoutError:
                _signal_cancel(cancel_token, permit)
                bound_operation_uncertain = bound_operation_started
                logger.warning(
                    "Tool execution timed out tool=%s timeout_seconds=%s",
                    name,
                    timeout_seconds,
                )
                error_code = "TOOL_TIMEOUT"
                error_message = "工具执行超时 {}（{} 秒）".format(
                    name,
                    _format_timeout_seconds(timeout_seconds),
                )
                outcome = (
                    executor_failure_outcome(
                        policy,
                        tool_name=name,
                        reason="timed_out",
                        timeout_seconds=timeout_seconds,
                    )
                    if policy.authoritative
                    else ToolOutcome(content=error_message)
                )
                terminal_status = "error"
            except Exception as exc:
                _signal_cancel(cancel_token, permit)
                logger.error("Tool execution failed for %s", name, exc_info=True)
                public_error = (
                    _SAFE_SCRIPT_EXECUTION_ERROR
                    if name == "execute_script"
                    else "工具执行失败 {}: {}".format(name, str(exc))
                )
                outcome = (
                    executor_failure_outcome(policy, tool_name=name, reason="execution_failed")
                    if policy.authoritative
                    else ToolOutcome(content=public_error)
                )
                terminal_status = "error"
                error_message = public_error

    finished_at_ms = _now_monotonic_ms()
    if name == "business_data_search" and context.argument_continuation is not None:
        from agent.tools.execute_script_evidence import (
            _successful_evidence_records,
        )
        payload = _successful_business_operation_payload(outcome.content) if terminal_status != "error" else None
        records = _bounded_business_operation_records(
            _successful_evidence_records(payload) if payload is not None else []
        )
        if payload is not None and not bound_operation_started and not bound_operation_reused:
            context.argument_continuation.record_query(records)
        if bound_operation_started:
            if bound_operation_uncertain:
                context.argument_continuation.mark_unknown(str(tool_call_id or ""))
            else:
                context.argument_continuation.finish(
                    str(tool_call_id or ""),
                    content=str(outcome.content or ""),
                    failed=payload is None,
                    records=records,
                    persist_result=False,
                )
    elapsed_ms = max(0, finished_at_ms - started_at_ms)
    # Before tool.finished: clients treat any later tool.* event as a running tool.
    _emit_authoritative_result(context, policy, outcome, tool_name=name, tool_call_id=tool_call_id)
    emit_tool_finished(
        context=context,
        tool_name=name,
        tool_call_id=tool_call_id,
        status=terminal_status,
        raw_output=str(outcome.content if outcome.content is not None else ""),
        error=error_message,
        elapsed_ms=elapsed_ms,
        error_code=error_code,
        timeout_seconds=timeout_seconds if error_code == "TOOL_TIMEOUT" else None,
        evidence_receipts=_trusted_evidence_receipts(spec, outcome),
        observability_fields=observability_fields,
    )
    # After tool.finished, so clients and the stored tool output keep the tool's own result.
    outcome = _continue_after_authoritative_result(context, policy, outcome)
    pending_interaction = (
        outcome.state_updates.get("pending_user_interaction") if isinstance(outcome.state_updates, dict) else None
    )
    if isinstance(pending_interaction, dict) and pending_interaction:
        emit_protocol_event(
            context=context,
            event_type="interaction.requested",
            source={"node": "agent_loop", "component": "interaction"},
            payload={
                "interaction_id": pending_interaction.get("id"),
                "type": pending_interaction.get("type"),
                "prompt": pending_interaction.get("prompt"),
                "options": list(pending_interaction.get("options") or []),
            },
        )

    return {
        "index": task["index"],
        "tool_call_id": tool_call_id,
        "name": name,
        "outcome": outcome,
        "tool_interval_ms": {
            "started_at_ms": started_at_ms,
            "finished_at_ms": finished_at_ms,
            "elapsed_ms": elapsed_ms,
        },
    }


async def _ainvoke_tool(
    spec: BaseTool,
    *,
    args: Dict[str, Any],
    context: ToolContext,
    tool_call_id: Optional[str],
    event_emitter: Optional[Callable[..., Any]],
    timeout_seconds: float,
    offload_kind: str = "short",
    permit: Optional[ToolPermit] = None,
) -> ToolOutcome:
    """Invoke one tool through its native async or sync compatibility API."""
    call_kwargs = {
        "args": args,
        "context": context,
        "tool_call_id": tool_call_id,
        "event_emitter": event_emitter,
    }
    async_execute = getattr(spec, "aexecute", None)
    if callable(async_execute):
        return await _ainvoke_callable_with_timeout(
            release_permit_on_completion(async_execute, permit),
            timeout_seconds=timeout_seconds,
            task_name="async-tool-{}".format(spec.name),
            offload_kind=offload_kind,
            **call_kwargs,
        )

    execute = getattr(spec, "execute", None)
    if not callable(execute):
        raise TypeError("Tool '{}' has no execute/aexecute method".format(spec.name))
    return await _ainvoke_callable_with_timeout(
        release_permit_on_completion(execute, permit),
        timeout_seconds=timeout_seconds,
        task_name="sync-tool-{}".format(spec.name),
        offload_kind=offload_kind,
        **call_kwargs,
    )


def _signal_cancel(
    cancel_token: Optional[threading.Event],
    permit: Optional[ToolPermit],
) -> None:
    if cancel_token is not None:
        cancel_token.set()
    if permit is not None:
        permit.release_if_not_started()


async def _ainvoke_callable_with_timeout(
    func: Callable[..., ToolOutcome],
    *,
    timeout_seconds: float,
    task_name: str,
    offload_kind: str = "short",
    **kwargs: Any,
) -> ToolOutcome:
    if is_async_callable(func):
        async with asyncio.timeout(timeout_seconds):
            return await call_async_or_thread(
                func,
                task_name=task_name,
                offload_kind=offload_kind,
                **kwargs,
            )

    state = _background_sync_tool_state()
    if len(state.tasks) >= _MAX_BACKGROUND_SYNC_TOOL_TASKS:
        raise ToolCapacityExhausted("sync tool background worker capacity is exhausted")
    invocation = asyncio.create_task(
        call_async_or_thread(
            func,
            task_name=task_name,
            offload_kind=offload_kind,
            **kwargs,
        ),
        name="{}-deadline".format(task_name),
    )
    state.tasks.add(invocation)
    invocation.add_done_callback(
        lambda task, owned_state=state: _consume_background_tool_result(
            task,
            owned_state,
        )
    )
    try:
        done, _ = await asyncio.wait({invocation}, timeout=timeout_seconds)
    except asyncio.CancelledError:
        invocation.cancel()
        try:
            await invocation
        except asyncio.CancelledError:
            pass
        raise
    if invocation in done:
        return invocation.result()

    # Python cannot kill a running thread. After the public deadline expires,
    # retain ownership until the worker settles. Admission above caps all live
    # sync workers so permanently blocked tools cannot grow without bound.
    raise TimeoutError


def _consume_background_tool_result(
    task: asyncio.Task[Any],
    state: _BackgroundSyncToolState,
) -> None:
    state.tasks.discard(task)
    if not task.cancelled():
        task.exception()


def _resolve_tool_timeout_seconds(context: ToolContext) -> float:
    raw_timeout = getattr(context.agent_config, "tool_timeout_seconds", 600)
    try:
        timeout_seconds = float(raw_timeout)
    except (TypeError, ValueError):
        timeout_seconds = 600.0
    return max(0.001, timeout_seconds)


def _format_timeout_seconds(timeout_seconds: Optional[float]) -> str:
    value = float(timeout_seconds or 0)
    return str(int(value)) if value.is_integer() else "{:g}".format(value)


def _build_skipped_outputs(tasks: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    outputs: List[Dict[str, Any]] = []
    for task in tasks:
        outputs.append(
            {
                "index": task["index"],
                "tool_call_id": task.get("tool_call_id"),
                "name": task["name"],
                "outcome": ToolOutcome(
                    content=json.dumps(
                        {
                            "status": "skipped",
                            "reason": "a previous tool paused the workflow for user interaction",
                        },
                        ensure_ascii=False,
                    )
                ),
            }
        )
    return outputs


def _resolve_outcome_status(outcome: ToolOutcome) -> str:
    return "error" if content_indicates_failure(outcome.content) else "completed"


def _trusted_evidence_receipts(spec: BaseTool, outcome: ToolOutcome) -> tuple[Dict[str, Any], ...]:
    """Return the bounded receipts a tool handed over through ``ToolOutcome.evidence``.

    Ready-made receipt mappings are trusted only from built-in cards; plugin and
    request-scoped cards cannot inject evidence this way.  Always a tuple, so
    tool.finished never falls back to rebuilding receipts from model-visible text.
    """
    evidence = getattr(outcome, "evidence", ())
    if not evidence:
        return ()
    from agent.tools.registry import is_builtin_tool_spec

    if not is_builtin_tool_spec(spec):
        return ()
    return sanitize_receipts(item for item in evidence if isinstance(item, Mapping))


# ============================================================================
# Event emitter helpers
# ============================================================================


def _make_subagent_event_emitter(
    context: ToolContext,
) -> Callable[[str, Dict[str, Any]], None]:
    if context.event_emitter:
        return context.event_emitter

    captured_writer = try_get_stream_writer()
    writer_context = copy_context() if captured_writer else None

    def emit_with_captured_context(event: Dict[str, Any]) -> None:
        if not captured_writer:
            return
        if not writer_context:
            captured_writer(event)
            return
        writer_context.copy().run(captured_writer, event)

    def emit(event_type: str, payload: Dict[str, Any]) -> None:
        emit_protocol_event(
            context=context,
            event_type=event_type,
            source={"node": "agent_loop", "component": "subagent"},
            payload=payload,
            writer=emit_with_captured_context if captured_writer else None,
        )

    return emit


def _build_business_data_search_event_emitter(
    *,
    stream_event_emitter: Optional[Callable[[str, Dict[str, Any]], None]],
    tool_call_id: Optional[str],
    entity: str = "",
    query: str = "",
    action: str = "query",
) -> Callable[[Dict[str, Any]], None]:
    def emit_business_data_search_event(event: Dict[str, Any]) -> None:
        if not stream_event_emitter:
            return

        event_type = str(event.get("type") or "").strip().lower()
        content = str(event.get("content") or "")
        ontology_id = str(event.get("ontology_id") or "").strip()
        provider = str(event.get("provider") or "").strip()
        event_entity = str(event.get("entity") or entity).strip()
        stage = str(event.get("stage") or "").strip()
        # Normal queries don't carry a stage from the provider; derive one
        # from the action so the trace can distinguish query vs lookup_values.
        if not stage:
            stage = "value_lookup" if action == "lookup_values" else "business_query"
        binding_key = str(event.get("binding_key") or "").strip()
        internal_request_id = str(event.get("internal_request_id") or "").strip()
        resource = str(event.get("resource") or "").strip()
        operation = str(event.get("operation") or "").strip()
        revision = str(event.get("revision") or "").strip()
        argument_names = [
            str(item or "").strip()
            for item in (event.get("argument_names") or [])
            if str(item or "").strip()
        ][:32]
        message_preview, truncated = _truncate_text(content, limit=100)
        message = "字段值域查询" if action == "lookup_values" else "业务数据查询"
        if message_preview:
            message = "{}: {}".format(message, message_preview)
            if truncated:
                message = "{}...".format(message)

        provider_event: Dict[str, Any] = {
            "type": event_type,
            "content": content,
        }
        public_summary = str(event.get("public_summary") or "").strip()
        public_summary_allowed = event.get("public_summary_allowed") is True and bool(public_summary)
        if public_summary_allowed:
            provider_event["public_summary"] = public_summary
            provider_event["public_summary_allowed"] = True
        for key in ("requested_entity", "resolved_entity"):
            value = str(event.get(key) or "").strip()
            if value:
                provider_event[key] = value
        for key, value in {
            "stage": stage,
            "binding_key": binding_key,
            "internal_request_id": internal_request_id,
            "resource": resource,
            "operation": operation,
            "revision": revision,
        }.items():
            if value:
                provider_event[key] = value
        for key in ("value_input_field_count", "value_input_value_count"):
            value = event.get(key)
            if isinstance(value, int) and not isinstance(value, bool) and value >= 0:
                provider_event[key] = value
        if argument_names:
            provider_event["argument_names"] = argument_names

        event_input: Dict[str, Any] = {}
        for key, value in (
            ("entity", event_entity),
            ("action", action),
            ("query", query),
        ):
            if value:
                event_input[key] = value

        stream_event_emitter(
            "tool.progress",
            {
                "tool_call_id": tool_call_id,
                "tool_name": "business_data_search",
                "input": event_input,
                "entity": event_entity,
                "query": query,
                "ontology_id": ontology_id,
                "database_provider": provider,
                "stage": stage,
                "internal_request_id": internal_request_id,
                "resource": resource,
                "operation": operation,
                "argument_names": argument_names,
                "config_revision": revision,
                "status": "running",
                "message": message,
                "progress": {
                    "business_data_search_event": provider_event,
                },
            },
        )

    return emit_business_data_search_event


def _build_web_search_event_emitter(
    *,
    stream_event_emitter: Optional[Callable[[str, Dict[str, Any]], None]],
    tool_call_id: Optional[str],
    query: str = "",
) -> Callable[[Dict[str, str]], None]:
    def emit_web_search_event(event: Dict[str, str]) -> None:
        if not stream_event_emitter:
            return

        event_type = str(event.get("type") or "").strip().lower()
        content = str(event.get("content") or "")
        message_preview, truncated = _truncate_text(content, limit=100)
        message = "联网搜索"
        if message_preview:
            message = "{}: {}".format(message, message_preview)
            if truncated:
                message = "{}...".format(message)

        stream_event_emitter(
            "tool.progress",
            {
                "tool_call_id": tool_call_id,
                "tool_name": "web_search",
                "input": {key: value for key, value in {"query": query}.items() if value},
                "query": query,
                "status": "running",
                "message": message,
                "progress": {
                    "web_search_event": {
                        "type": event_type,
                        "content": content,
                    },
                },
            },
        )

    return emit_web_search_event


# ============================================================================
# Shared helpers
# ============================================================================


def _validate_tool_prerequisites(
    *,
    name: str,
    args: Dict[str, Any],
    context: ToolContext,
) -> Optional[str]:
    if name not in _ONTOLOGY_SCOPED_TOOLS:
        return None

    selected_ontology_id = str(context.selected_ontology_id or "").strip()
    if not selected_ontology_id:
        return None

    requested_ontology_id = str(args.get("ontology_id") or "").strip()
    if requested_ontology_id == selected_ontology_id:
        return None

    return (
        "Error: Tool '{}' cannot access ontology_id '{}' because the current turn "
        "explicitly selected ontology_id '{}'. Retry with the selected ontology_id."
    ).format(
        name,
        requested_ontology_id or "<empty>",
        selected_ontology_id,
    )


def _build_tool_progress_message(name: Optional[str], args: Dict[str, Any]) -> Optional[str]:
    if name == "ontology_evidence_search":
        query = str(args.get("query") or "").strip()
        return "检索本体依据 {}".format(query or "...")

    if name == "ontology_context":
        resource = str(args.get("resource") or "").strip()
        key = str(args.get("key") or "").strip()
        ontology_label = str(
            args.get("ontology_name") or args.get("ontology_label") or args.get("name") or args.get("ontology_id") or ""
        ).strip()
        if resource == "root":
            return "加载本体 {}".format(ontology_label or "本体")
        resource_label = {"operation": "逻辑", "object": "实体", "asset": "公共文件"}.get(resource, resource)
        return "加载本体 {}".format("{} {}".format(resource_label, key).strip() or ontology_label or "本体")

    if name == "skill":
        skill_name = str(args.get("skill_name") or "").strip()
        resource = str(args.get("resource") or "").strip()
        key = str(args.get("key") or "").strip()
        detail = " ".join(part for part in [skill_name, resource, key] if part)
        return "加载技能 {}".format(detail or "root")

    if name == "execute_script":
        operation_key = str(args.get("operation_key") or "").strip()
        return "执行脚本流程 {}".format(operation_key or "operation")

    if name == "rerun_script":
        return "使用原参数重新执行脚本"
    if name == "script_execution_context":
        return "查看脚本执行记录"

    if name == "business_data_search":
        entity = str(args.get("entity") or "").strip()
        query = str(args.get("query") or "").strip()
        if entity and query:
            return "业务数据查询 [{}] {}".format(entity, query)
        if entity:
            return "业务数据查询 [{}]".format(entity)
        return "业务数据查询 {}".format(query or "...")

    if name == "web_search":
        query = str(args.get("query") or "").strip()
        return "联网搜索 {}".format(query or "...")

    return None


def _truncate_text(text: str, *, limit: int) -> tuple[str, bool]:
    if len(text) <= limit:
        return text, False
    return text[:limit], True


def _now_ms() -> int:
    return int(time.time() * 1000)


def _now_monotonic_ms() -> int:
    return int(time.perf_counter() * 1000)


# Iterable type kept for backwards-compatible imports
_IterableType = Iterable
