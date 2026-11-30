# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Single execution pipeline shared by every script entry point.

The pipeline is intentionally small:

1. bind + validate catalog arguments (:mod:`agent.script_execution.binding`),
2. run the shared sandbox/local process core
   (:func:`agent.script_execution.process.execute_script_process`),
3. validate and classify the process result
   (:mod:`agent.script_execution.validation`).

Callers keep ownership of admission/preflight and observability, but they do
not re-implement binding, placeholder handling, CLI construction, process
execution, or result validation.
"""

from __future__ import annotations

from agent.script_execution import process as _process_module
from agent.script_execution.binding import ScriptCliBinding
from agent.script_execution.models import ScriptRunRequest, ScriptRunResult
from agent.script_execution.validation import (
    SCRIPT_ERROR_CODE_INVALID_ARGUMENTS,
    SCRIPT_ERROR_CODE_MISSING_ARGUMENTS,
    classify_script_output,
)


def _rejected_result(
    *,
    output: str,
    error_code: str,
) -> ScriptRunResult:
    """Return an explicit failure for a request the binder rejected."""
    classified = classify_script_output(output)
    return ScriptRunResult.failed(
        output=output,
        error_code=error_code,
        terminal=classified.terminal,
    )


def execute_script_pipeline(
    *,
    binding: ScriptCliBinding,
    request: ScriptRunRequest,
) -> ScriptRunResult:
    """Execute one already-bound request through the single process core."""
    run_request = request.with_cli_args(list(binding.cli_args))
    if binding.invalid:
        output = binding.invalid[0]
        return _rejected_result(
            output=output,
            error_code=SCRIPT_ERROR_CODE_INVALID_ARGUMENTS,
        )
    if binding.missing:
        output = "Error: Missing required script argument(s): {}.".format(
            ", ".join(binding.missing)
        )
        return _rejected_result(
            output=output,
            error_code=SCRIPT_ERROR_CODE_MISSING_ARGUMENTS,
        )

    return _process_module.execute_script_process(run_request)
