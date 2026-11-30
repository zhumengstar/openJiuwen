# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Read-only inspection of authorized prior script executions."""

import json
from dataclasses import dataclass

from agent.script_execution_references import ExecutionReferenceError
from agent.tools.base import ToolOutcome
from agent.tools.rerun_script import execution_references


SCRIPT_EXECUTION_CONTEXT_TOOL_SCHEMA = {
    "type": "function", "function": {
        "name": "script_execution_context",
        "description": (
            "Read retained execution references or a previous script result without executing a script or querying "
            "the business database. list returns recent-first candidates; inspect returns bounded original inputs "
            "and old results. Use to view/explain previous results or identify a rerun source. These outputs do not "
            "authorize copying historical inputs into execute_script. Never rerun merely to view a result."
        ),
        "parameters": {"type": "object", "additionalProperties": False,
                       "properties": {"action": {"type": "string", "enum": ["list", "inspect"]},
                                      "offset": {"type": "integer", "minimum": 0},
                                      "execution_ref": {"type": "string", "minLength": 1, "maxLength": 100}},
                       "required": ["action"]},
    },
}


@dataclass
class ScriptExecutionContextTool:
    name: str = "script_execution_context"
    schema: dict = None
    allowed_callers: set = None
    concurrency_safe: bool = False
    max_parallelism: int = 1
    category: str = "script_reference"

    def __post_init__(self):
        self.schema = SCRIPT_EXECUTION_CONTEXT_TOOL_SCHEMA
        self.allowed_callers = {"main"}

    @staticmethod
    def execute(*, args, context, tool_call_id=None, event_emitter=None):
        try:
            refs = execution_references(context)
            if args.get("action") == "list" and not set(args) - {"action", "offset"}:
                result = refs.list(args.get("offset", 0))
            elif args.get("action") == "inspect" and set(args) == {"action", "execution_ref"}:
                result = refs.inspect(args["execution_ref"])
            else:
                raise ExecutionReferenceError("continuation_reference_invalid")
        except ExecutionReferenceError as exc:
            result = {"ok": False, "new_execution": False, "error": {"code": str(exc)}}
        return ToolOutcome(content=json.dumps(result, ensure_ascii=False))
