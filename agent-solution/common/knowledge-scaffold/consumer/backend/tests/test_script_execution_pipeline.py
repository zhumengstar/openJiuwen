# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Focused contract tests for the shared script execution core."""

from __future__ import annotations

import json

import agent.script_execution.process as process_module
from agent.direct_execution.models import RuntimeContext
from agent.script_execution.binding import ScriptCliBinding, bind_script_cli_args
from agent.script_execution.models import ScriptRunRequest, ScriptRunResult
from agent.script_execution.pipeline import execute_script_pipeline
from agent.script_execution.validation import (
    SCRIPT_ERROR_CODE_ERROR,
    SCRIPT_ERROR_CODE_FAILED,
    SCRIPT_ERROR_CODE_INVALID_ARGUMENTS,
    SCRIPT_ERROR_CODE_MISSING_ARGUMENTS,
    SCRIPT_ERROR_CODE_SANDBOX_UNAVAILABLE,
    classify_script_output,
)


def build_direct_cli_args(*, script_args=(), script_parameters=(), business_arguments=None,
                          runtime_context=None, canonicalize_structured=False):
    binding = bind_script_cli_args(
        script_args=script_args,
        script_parameters=script_parameters,
        arguments=business_arguments,
        runtime_context=runtime_context,
        canonicalize_structured=canonicalize_structured,
    )
    if binding.invalid:
        return [], [], binding.invalid[0]
    return list(binding.cli_args), list(binding.missing), None


def build_tool_cli_args(*, script_args=(), script_parameters=(), arguments=None,
                        runtime_context=None):
    binding = bind_script_cli_args(
        script_args=script_args,
        script_parameters=script_parameters,
        arguments=arguments,
        runtime_context=runtime_context,
    )
    return list(binding.cli_args), list(binding.missing), list(binding.invalid)


def test_tool_and_direct_entries_share_binding_and_cli_construction():
    parameters = [
        {
            "name": "session_id",
            "flag": "--session-id",
            "runtime": True,
            "required": True,
        },
        {
            "name": "payload",
            "flag": "--payload",
            "type": "object",
            "required": True,
        },
        {
            "name": "limit",
            "flag": "--limit",
            "type": "integer",
            "required": False,
            "default": 10,
        },
    ]
    arguments = {"payload": {"records": [1, 2]}}
    runtime_context = RuntimeContext(
        session_id="session-1",
        run_id="run-1",
        turn_id=1,
        user_id="user-1",
        workspace_id="workspace-1",
        selected_ontology_id="demo",
    )

    tool_args, tool_missing, tool_invalid = build_tool_cli_args(
        script_args=(),
        script_parameters=parameters,
        arguments=arguments,
        runtime_context=runtime_context,
    )
    direct_args, direct_missing, direct_error = build_direct_cli_args(
        script_parameters=parameters,
        business_arguments=arguments,
        runtime_context=runtime_context,
    )

    assert tool_missing == []
    assert tool_invalid == []
    assert direct_missing == []
    assert direct_error is None
    assert tool_args == direct_args
    assert tool_args[0:2] == ["--session-id", "session-1"]
    assert tool_args[2] == "--payload"
    assert json.loads(tool_args[3]) == {"records": [1, 2]}
    assert tool_args[4:6] == ["--limit", "10"]


def test_legacy_entries_preserve_fixed_literal_values():
    script_args = ["--mode", "standard"]

    tool_args, tool_missing, tool_invalid = build_tool_cli_args(
        script_args=script_args,
        script_parameters=(),
        arguments={},
    )
    direct_args, direct_missing, direct_error = build_direct_cli_args(
        script_args=script_args,
        business_arguments={},
    )

    assert (tool_args, tool_missing, tool_invalid) == (
        ["--mode", "standard"],
        [],
        [],
    )
    assert (direct_args, direct_missing, direct_error) == (
        ["--mode", "standard"],
        [],
        None,
    )


def test_legacy_entries_ignore_unconsumed_business_arguments_after_a_match():
    script_args = ["--payload", "<payload>"]
    arguments = {"payload": "value", "extra": "ignored"}

    tool_args, tool_missing, tool_invalid = build_tool_cli_args(
        script_args=script_args,
        script_parameters=(),
        arguments=arguments,
    )
    direct_args, direct_missing, direct_error = build_direct_cli_args(
        script_args=script_args,
        business_arguments=arguments,
    )

    assert (tool_args, tool_missing, tool_invalid) == (
        ["--payload", "value"],
        [],
        [],
    )
    assert (direct_args, direct_missing, direct_error) == (
        ["--payload", "value"],
        [],
        None,
    )


def test_pipeline_stops_after_binding_rejection_without_calling_process(monkeypatch):
    calls = []
    monkeypatch.setattr(
        process_module,
        "execute_script_process",
        lambda request: calls.append(request),
    )

    result = execute_script_pipeline(
        binding=ScriptCliBinding(invalid=["Unknown argument 'forged'"]),
        request=ScriptRunRequest(script_path="handler.py"),
    )

    assert calls == []
    assert result.is_error is True
    assert result.output == "Unknown argument 'forged'"
    assert result.error_code == SCRIPT_ERROR_CODE_INVALID_ARGUMENTS


def test_pipeline_passes_bound_cli_to_the_single_execution_core(monkeypatch):
    captured = []

    def execute(request):
        captured.append(request)
        return ScriptRunResult.failed(
            "Error: Script execution timed out.",
            error_code=SCRIPT_ERROR_CODE_FAILED,
            terminal=True,
        )

    monkeypatch.setattr(process_module, "execute_script_process", execute)

    binding = ScriptCliBinding(cli_args=["--payload", '{"records":[1,2]}'])
    result = execute_script_pipeline(
        binding=binding,
        request=ScriptRunRequest(script_path="handler.py", cli_args=["--must-be-replaced"]),
    )

    assert captured[0].cli_args == ["--payload", '{"records":[1,2]}']
    assert captured[0].script_path == "handler.py"
    assert result.terminal is True
    assert result.error_code == SCRIPT_ERROR_CODE_FAILED
    assert result.output == "Error: Script execution timed out."


def test_pipeline_reports_explicit_error_codes_for_rejected_bindings():
    invalid = execute_script_pipeline(
        binding=ScriptCliBinding(invalid=["Unknown argument 'forged'"]),
        request=ScriptRunRequest(script_path="handler.py"),
    )
    missing = execute_script_pipeline(
        binding=ScriptCliBinding(missing=["payload"]),
        request=ScriptRunRequest(script_path="handler.py"),
    )

    assert invalid.is_error is True
    assert invalid.error_code == SCRIPT_ERROR_CODE_INVALID_ARGUMENTS
    assert missing.is_error is True
    assert missing.error_code == SCRIPT_ERROR_CODE_MISSING_ARGUMENTS


def test_pipeline_trusts_the_result_verdict_instead_of_reclassifying_output(monkeypatch):
    scripts = []

    def execute(request):
        scripts.append(request)
        # A run that succeeded although its own stdout starts with "error:".
        return ScriptRunResult.succeeded("error: this is script output")

    monkeypatch.setattr(process_module, "execute_script_process", execute)

    result = execute_script_pipeline(
        binding=ScriptCliBinding(cli_args=[]),
        request=ScriptRunRequest(script_path="handler.py"),
    )

    assert scripts
    assert result.is_error is False
    assert result.terminal is False
    assert result.error_code is None
    assert result.output == "error: this is script output"


def test_run_result_derives_is_error_from_its_code_only():
    succeeded = ScriptRunResult.succeeded("Error: script printed this text")
    failed = ScriptRunResult.failed(
        "Error: Script exited with code 1.",
        error_code=SCRIPT_ERROR_CODE_FAILED,
        terminal=True,
    )

    assert succeeded.is_error is False
    assert succeeded.terminal is False
    assert succeeded.error_code is None
    assert succeeded.status.is_error is False
    assert succeeded.status.terminal is False
    assert succeeded.status.error_code is None
    assert failed.is_error is True
    assert failed.terminal is True
    assert failed.status.is_error is True
    assert failed.status.terminal is True
    assert failed.status.error_code == SCRIPT_ERROR_CODE_FAILED


def test_classified_errors_always_carry_an_error_code():
    non_terminal = classify_script_output("Error: something the agent may retry")
    sandbox = classify_script_output("Error: Sandbox unavailable: synthetic")
    success = classify_script_output("script output")

    assert non_terminal.is_error is True
    assert non_terminal.error_code == SCRIPT_ERROR_CODE_ERROR
    assert sandbox.error_code == SCRIPT_ERROR_CODE_SANDBOX_UNAVAILABLE
    assert sandbox.terminal is True
    assert success.error_code is None
    assert success.is_error is False
