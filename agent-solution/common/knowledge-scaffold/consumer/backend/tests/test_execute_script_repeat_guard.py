# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import json
from types import SimpleNamespace

import pytest

from agent.tools.base import ToolContext
from agent.tools.execute_script import (
    MAX_SUCCESSFUL_EXECUTIONS_PER_OPERATION,
    ExecuteScriptTool,
    _is_successful_script_output,
    _prior_successful_operation_calls,
)
from agent.tools.execute_script_evidence import _validate_structured_result_consistency


def _tool_call(call_id, arguments):
    return {
        "role": "assistant",
        "content": "",
        "tool_calls": [
            {
                "id": call_id,
                "function": {
                    "name": "execute_script",
                    "arguments": json.dumps(arguments, ensure_ascii=False),
                },
            }
        ],
    }


def _context(messages):
    return ToolContext(
        memory_manager=None,
        messages=messages,
        run_id="run-repeat",
        session_id="session-repeat",
        turn_id=1,
        agent_config=SimpleNamespace(execute_script_timeout=30),
        caller="main",
    )


def test_structured_unit_load_result_rejects_unexplained_monthly_difference():
    payload = {
        "operation_key": "synthetic_unit_load_check",
        "batches": [
            {"unit_b_raw_feed_tons": 120, "unit_loads": {"unit_b": {"input_tons": 130}}},
            {"unit_b_raw_feed_tons": 80, "unit_loads": {"unit_b": {"input_tons": 90}}},
        ],
        "monthly_unit_load": {"units": {"unit_b": {
            "monthly_input_tons": 190, "batch_basis_field": "unit_b_raw_feed_tons",
        }}},
    }

    error = _validate_structured_result_consistency(json.dumps(payload, ensure_ascii=False))

    assert error == "Error: BUSINESS_SUMMARY_INCONSISTENT"


def test_structured_unit_load_result_skips_entry_when_declared_basis_is_not_returned():
    payload = {
        "operation_key": "synthetic_unit_load_check",
        "batches": [
            {"unit_loads": {"unit_b": {"input_tons": 120}}},
            {"unit_loads": {"unit_b": {"input_tons": 80}}},
        ],
        "monthly_unit_load": {"units": {"unit_b": {
            "monthly_input_tons": 190, "batch_basis_field": "unit_b_raw_feed_tons",
        }}},
    }

    assert _validate_structured_result_consistency(json.dumps(payload, ensure_ascii=False)) is None


def test_structured_unit_load_result_accepts_matching_monthly_total():
    payload = {
        "operation_key": "synthetic_unit_load_check",
        "batches": [
            {"unit_a_load_tons": 120, "unit_loads": {"unit_a_line_2": {"input_tons": 120}}},
            {"unit_a_load_tons": 80, "unit_loads": {"unit_a_line_2": {"input_tons": 80}}},
        ],
        "monthly_unit_load": {"units": {"unit_a": {
            "monthly_input_tons": 200, "batch_basis_field": "unit_a_load_tons",
        }}},
    }

    assert _validate_structured_result_consistency(json.dumps(payload, ensure_ascii=False)) is None


def test_structured_unit_load_result_compares_only_the_declared_basis():
    payload = {
        "operation_key": "synthetic_unit_load_check",
        "batches": [
            {
                "input_weight_tons": 100,
                "unit_b_raw_feed_tons": 90,
                "unit_loads": {"unit_b": {"input_tons": 100}},
            },
            {
                "input_weight_tons": 100,
                "unit_b_raw_feed_tons": 90,
                "unit_loads": {"unit_b": {"input_tons": 100}},
            },
        ],
        "monthly_unit_load": {"units": {"unit_b": {
            "monthly_input_tons": 180, "batch_basis_field": "unit_b_raw_feed_tons",
        }}},
    }

    assert _validate_structured_result_consistency(json.dumps(payload, ensure_ascii=False)) is None


def test_structured_unit_load_result_never_compares_undeclared_summary_entries():
    payload = {
        "operation_key": "synthetic_unit_load_check",
        "batches": [
            {"unit_loads": {"unit_b": {"input_tons": 100}}},
            {"unit_loads": {"unit_b": {"input_tons": 100}}},
        ],
        "monthly_unit_load": {"units": {"unit_b": {"monthly_input_tons": 180}}},
    }

    assert _validate_structured_result_consistency(json.dumps(payload, ensure_ascii=False)) is None


def _declared_monthly(monthly_tons, batch_values, **extra):
    return json.dumps({
        "batches": [{"unit_b_feed_tons": value} for value in batch_values],
        "monthly_unit_load": {"units": {"unit_b": {
            "monthly_input_tons": monthly_tons, "batch_basis_field": "unit_b_feed_tons",
        }}},
        **extra,
    }, ensure_ascii=False)


def test_structured_unit_load_result_accepts_a_difference_explained_by_the_ledger():
    ledger = [{"unit": "unit_b", "tons": -10, "reason": "synthetic planned maintenance"}]

    assert _validate_structured_result_consistency(_declared_monthly(190, [120, 80], adjustment_ledger=ledger)) is None
    assert _validate_structured_result_consistency(
        _declared_monthly(190, [120, 80], adjustment_ledger=[{"unit": "unit_b", "tons": -10}])
    ) == "Error: BUSINESS_SUMMARY_INCONSISTENT"


@pytest.mark.parametrize("monthly, values", [
    (float("nan"), [1, 2]), (3, [True, 2]), (3, ["not-a-number", 2]), (5, []),
], ids=["nan-total", "bool-value", "text-value", "no-batches"])
def test_structured_unit_load_result_rejects_non_finite_or_missing_batch_totals(monthly, values):
    assert _validate_structured_result_consistency(_declared_monthly(monthly, values)) == (
        "Error: BUSINESS_SUMMARY_INCONSISTENT"
    )


def test_identical_replay_nudge_includes_previous_successful_result():
    arguments = {
        "ontology_id": "demo",
        "operation_key": "装置负荷校验",
        "arguments": {"monthlyFeedAndDays": [{"totalProcessingDays": 31}]},
    }
    context = _context(
        [
            _tool_call("call-1", arguments),
            {
                "role": "tool",
                "name": "execute_script",
                "tool_call_id": "call-1",
                "content": '{"monthlyLoadSummary":[]}',
            },
        ]
    )

    outcome = ExecuteScriptTool().execute(
        args=arguments,
        context=context,
        tool_call_id="call-2",
    )

    assert "already succeeded with exactly the same inputs" in outcome.content
    assert "Previous successful result (truncated):" in outcome.content
    assert '{"monthlyLoadSummary":[]}' in outcome.content


def test_identical_replay_nudge_recap_is_truncated():
    arguments = {
        "ontology_id": "demo",
        "operation_key": "装置负荷校验",
        "arguments": {"monthlyFeedAndDays": [{"totalProcessingDays": 31}]},
    }
    prior_content = '{"monthlyLoadSummary":[],"padding":"' + "x" * 2048 + '"}'
    context = _context(
        [
            _tool_call("call-1", arguments),
            {
                "role": "tool",
                "name": "execute_script",
                "tool_call_id": "call-1",
                "content": prior_content,
            },
        ]
    )

    outcome = ExecuteScriptTool().execute(
        args=arguments,
        context=context,
        tool_call_id="call-2",
    )

    marker = "Previous successful result (truncated):\n"
    assert marker in outcome.content
    recap = outcome.content.split(marker, 1)[1]
    assert len(recap) == 512
    assert outcome.content.endswith(prior_content[:512])


def test_identical_successful_script_call_is_reused_instead_of_executed_again():
    arguments = {
        "ontology_id": "demo",
        "operation_key": "装置负荷校验",
        "arguments": {"monthlyFeedAndDays": [{"totalProcessingDays": 31}]},
    }
    context = _context(
        [
            _tool_call("call-1", arguments),
            {
                "role": "tool",
                "name": "execute_script",
                "tool_call_id": "call-1",
                "content": '{"monthlyLoadSummary":[]}',
            },
        ]
    )

    outcome = ExecuteScriptTool().execute(
        args=arguments,
        context=context,
        tool_call_id="call-2",
    )

    assert "already succeeded with exactly the same inputs" in outcome.content


def test_distinct_successful_retries_are_capped_before_agent_loops_forever():
    messages = []
    for index in range(MAX_SUCCESSFUL_EXECUTIONS_PER_OPERATION):
        arguments = {
            "ontology_id": "demo",
            "operation_key": "装置负荷校验",
            "arguments": {"monthlyFeedAndDays": [{"totalProcessingDays": 27 + index}]},
        }
        call_id = f"call-{index}"
        messages.extend(
            [
                _tool_call(call_id, arguments),
                {
                    "role": "tool",
                    "name": "execute_script",
                    "tool_call_id": call_id,
                    "content": '{"monthlyLoadSummary":[]}',
                },
            ]
        )

    outcome = ExecuteScriptTool().execute(
        args={
            "ontology_id": "demo",
            "operation_key": "装置负荷校验",
            "arguments": {"monthlyFeedAndDays": [{"totalProcessingDays": 1000}]},
        },
        context=_context(messages),
        tool_call_id="call-next",
    )

    assert "already returned successful results multiple times" in outcome.content


def test_failed_script_call_does_not_consume_retry_budget():
    arguments = {
        "ontology_id": "demo",
        "operation_key": "装置负荷校验",
        "arguments": {},
    }
    messages = [
        _tool_call("call-error", arguments),
        {"role": "tool", "name": "execute_script", "tool_call_id": "call-error", "content": "Error: invalid arguments"},
    ]

    assert (
        _prior_successful_operation_calls(
            messages,
            ontology_id="demo",
            operation_key="装置负荷校验",
            current_tool_call_id="call-retry",
        )
        == []
    )


def test_operation_selection_redirect_does_not_consume_retry_budget():
    content = "Operation selection blocked: load the coordinating operation first. The script did not run."

    assert _is_successful_script_output(content) is False
