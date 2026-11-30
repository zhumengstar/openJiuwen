# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Rerun a server-recorded script input through the ordinary execution service."""

from __future__ import annotations

import json
from dataclasses import dataclass, replace

from agent.argument_continuation import canonical, step_identity
from agent.script_argument_errors import script_argument_error_content
from agent.script_execution_references import ExecutionReferenceError
from agent.tools.base import ToolContext, ToolOutcome
from agent.tools.execute_script import ExecuteScriptTool


RERUN_SCRIPT_TOOL_SCHEMA = {
    "type": "function", "function": {
        "name": "rerun_script",
        "description": (
            "Run a previously successful script AGAIN with the same business inputs, using a server execution_ref. "
            "Use when the current user asks to recalculate/rerun with unchanged inputs, including paraphrases. "
            "The server restores the inputs and reads the current data source. Do not reconstruct historical "
            "arguments in execute_script. Do not use for viewing, explaining, negated requests, changed inputs "
            "or recovery. Ask when the intended source is ambiguous. Respect required business approvals."
        ),
        "parameters": {"type": "object", "additionalProperties": False,
                       "properties": {"execution_ref": {"type": "string", "minLength": 1, "maxLength": 100}},
                       "required": ["execution_ref"]},
    },
}


def _script_result(content):
    if isinstance(content, str):
        try:
            return json.loads(content)
        except ValueError:
            pass
    return content


def execution_references(context: ToolContext):
    recorder = context.argument_continuation
    refs = getattr(recorder, "execution_references", None)
    if context.caller != "main" or refs is None or not refs.enabled:
        raise ExecutionReferenceError("continuation_feature_unavailable")
    if not recorder.matches_scope(workspace_id=context.workspace_id, user_id=context.user_id,
                                  session_id=context.session_id, ontology_id=context.selected_ontology_id,
                                  ontology_version=context.selected_ontology_version):
        raise ExecutionReferenceError("continuation_source_changed")
    return refs


@dataclass
class RerunScriptTool:
    name: str = "rerun_script"
    schema: dict = None
    allowed_callers: set = None
    concurrency_safe: bool = False
    max_parallelism: int = 1
    category: str = "script_reference"

    def __post_init__(self):
        self.schema = RERUN_SCRIPT_TOOL_SCHEMA
        self.allowed_callers = {"main"}

    @staticmethod
    def execute(*, args: dict, context: ToolContext, tool_call_id=None, event_emitter=None) -> ToolOutcome:
        recorder = context.argument_continuation
        call_id = str(tool_call_id or "")
        ref = args.get("execution_ref")
        try:
            refs = execution_references(context)
            valid_ref = isinstance(ref, str) and bool(ref)
            if set(args) != {"execution_ref"} or not valid_ref or not call_id:
                raise ExecutionReferenceError("continuation_reference_invalid")
            binding = refs.bind(ref, call_id)
            scope = recorder.snapshot()["scope"]
            prior_call_ids = {c["tool_call_id"] for c in recorder.snapshot()["calls"]}
            outcome = ExecuteScriptTool().execute(
                args={"ontology_id": scope["ontology_id"], "operation_key": binding.binding["operation_key"],
                      "arguments": binding.binding["arguments"]},
                context=replace(context, argument_continuation=binding),
                tool_call_id=call_id, event_emitter=event_emitter,
            )
            calls = recorder.snapshot()["calls"]
            matching = [call for call in calls if step_identity(call) == step_identity(binding.binding)]
            call = next((c for c in calls if c["tool_call_id"] == call_id), None)
            if call is None:
                call = next((c for c in reversed(matching) if c["state"] == "succeeded"), None)
            success = call is not None and call["state"] == "succeeded"
            recorder.finish_rerun_action(call_id, success=success,
                                         result_call_id=call["tool_call_id"] if success else None)
            execution = {
                "kind": "rerun",
                "source_execution_ref": ref,
                "tool_call_id": call_id,
                "operation_key": binding.binding["operation_key"],
                "new_execution": bool(call and call["tool_call_id"] == call_id and call_id not in prior_call_ids),
                "state": call["state"] if call else "not_started",
            }
            if len(canonical(binding.binding["arguments"]).encode("utf-8")) <= 16384:
                execution["resolved_arguments"] = binding.binding["arguments"]
            else:
                execution["resolved_arguments_omitted"] = True
            payload = {
                "ok": success,
                "execution": execution,
                "result": (
                    _script_result(call.get("result", outcome.content)) if success else _script_result(outcome.content)
                ),
            }
            return ToolOutcome(content=json.dumps(payload, ensure_ascii=False),
                               terminal=outcome.terminal, state_updates=outcome.state_updates)
        except ExecutionReferenceError as exc:
            available = getattr(recorder, "execution_references", None)
            if recorder is not None:
                safe_ref = ref if isinstance(ref, str) and available is not None and ref in available.catalog else ""
                recorder.rerun_action(call_id, safe_ref, state="failed")
            payload = json.loads(script_argument_error_content([{"code": str(exc), "path": "arguments"}]))
            missing_ref = str(exc) in {"continuation_reference_invalid", "continuation_source_missing"}
            can_inspect = available is not None and context.caller == "main" and isinstance(ref, str)
            if missing_ref and can_inspect and ref not in available.catalog:
                if available.enabled:
                    payload["retained_candidates"] = available.list()["items"][:3]
                    payload["guidance"] = (
                        "The selected reference is no longer available; this call did not run. "
                        "Historical tool messages may contain a reference removed by retention. "
                        "For an unchanged-input rerun, examine the current retained candidates below, "
                        "or use script_execution_context list/inspect. Select a successful unambiguous "
                        "source matching the user's intended operation and original inputs, then call "
                        "rerun_script with that current reference. Do not retry the unavailable reference. "
                        "If no matching source remains or the choice is ambiguous, ask for clarification."
                    )
            return ToolOutcome(content=json.dumps(payload, ensure_ascii=False))
        except Exception:
            if recorder is not None:
                recorder.finish_rerun_action(call_id, success=False)
            # The shared executor may have started. Never label this as a
            # validation rejection or suggest replaying an uncertain execution.
            return ToolOutcome(content=json.dumps({"ok": False, "error": {
                "code": "SCRIPT_RERUN_EXECUTION_FAILED",
                "message": "Rerun did not complete with a verified result. Inspect execution state before retrying.",
            }}))
