# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Run-fact record contract (schema v3) tests."""

from __future__ import annotations

import copy

import pytest
from integration.observability.facts import (
    ATTRS_WHITELIST,
    SCHEMA_VERSION,
    FactEvent,
    FactStatus,
    FailureCategory,
    sanitize_record,
)

TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
ITERATION_SPAN = "6e0c63257de34c92"


def _event(event: str, /, **overrides):
    record = {
        "schema_version": SCHEMA_VERSION,
        "record": "event",
        "event": event,
        "run_id": "run_9c2e1a",
        "session_id": "7f3a9b",
        "turn_id": 2,
        "workspace_id": "ws-alpha",
        "user_id": "user-a",
        "trace_id": TRACE_ID,
        "span_id": "00f067aa0ba902b7",
        "parent_span_id": ITERATION_SPAN,
        "iteration": 1,
        "start_ms": 1760000647820,
        "end_ms": 1760000649920,
        "duration_ms": 2100,
        "status": "success",
        "attrs": {},
    }
    record.update(overrides)
    return record


def _llm_event(**overrides):
    attrs = {
        "model": "gpt-4o",
        "model_provider": "openai",
        "caller": "main",
        "tokens_input": 1420,
        "tokens_output": 400,
        "tokens_cache_hit": 0,
        "finish_reason": "tool_calls",
    }
    return _event(FactEvent.LLM_ENDED, attrs=attrs, **overrides)


def _run_summary(**overrides):
    record = {
        "schema_version": SCHEMA_VERSION,
        "record": "run",
        "run_id": "run_9c2e1a",
        "session_id": "7f3a9b",
        "turn_id": 2,
        "workspace_id": "ws-alpha",
        "user_id": "user-a",
        "trace_id": TRACE_ID,
        "start_ms": 1760000647580,
        "end_ms": 1760000653640,
        "duration_ms": 6060,
        "status": "success",
        "model": "gpt-4o",
        "model_provider": "openai",
        "agent_mode": "thinking",
        "entry": "chat",
        "iterations": 2,
        "llm": {"calls": 2, "failures": 0, "tokens_input": 2400, "tokens_output": 660, "tokens_cache_hit": 0},
        "tools": {
            "calls": 2,
            "failures": 0,
            "by_name": {
                "web_search": {"calls": 1, "failures": 0, "sum_ms": 1800},
                "business_data_search": {"calls": 1, "failures": 0, "sum_ms": 1200},
            },
        },
        "breakdown": {"llm_ms": 3540, "tool_ms": 1800, "context_ms": 300, "other_ms": 420},
        "event_count": 11,
        "complete": True,
    }
    record.update(overrides)
    return record


def test_design_sample_records_are_accepted_unchanged():
    samples = [
        _event(
            FactEvent.CONTEXT_ENDED,
            span_id="53995c3f42cd8ad8",
            start_ms=1760000647640,
            end_ms=1760000647820,
            duration_ms=180,
            attrs={"message_count": 12, "input_chars": 18640},
        ),
        _llm_event(),
        _event(
            FactEvent.TOOL_ENDED,
            span_id="b7ad6b7169203331",
            start_ms=1760000649960,
            end_ms=1760000651760,
            duration_ms=1800,
            attrs={"tool_name": "web_search", "input_chars": 86, "output_chars": 2140},
        ),
        _run_summary(),
    ]

    for sample in samples:
        result = sanitize_record(sample)
        assert result.error is None, (sample.get("event") or sample["record"], result.error)
        assert result.record == sample
        assert result.dropped_fields == ()


def test_unknown_fields_and_content_are_dropped_and_reported():
    raw = _llm_event(prompt="secret question", unknown_label="x")
    raw["attrs"]["completion"] = "model answer"
    original = copy.deepcopy(raw)

    result = sanitize_record(raw)

    assert result.error is None
    assert "prompt" not in result.record
    assert "unknown_label" not in result.record
    assert "completion" not in result.record["attrs"]
    assert set(result.dropped_fields) == {"prompt", "unknown_label", "attrs.completion"}
    assert raw == original


def test_attrs_follow_the_per_event_whitelist():
    tool_attrs = {"tool_name": "web_search", "tokens_input": 10}
    result = sanitize_record(_event(FactEvent.TOOL_ENDED, attrs=tool_attrs))

    assert result.record["attrs"] == {"tool_name": "web_search"}
    assert result.dropped_fields == ("attrs.tokens_input",)
    assert set(ATTRS_WHITELIST) == FactEvent.ALL


@pytest.mark.parametrize(
    ("event", "attrs", "error"),
    [
        (FactEvent.TOOL_ENDED, {"input_chars": 3}, "attrs.tool_name"),
        (FactEvent.LLM_ENDED, {"model": "gpt-4o"}, "attrs.caller"),
        (FactEvent.LLM_ENDED, {"caller": "robot"}, "attrs.caller"),
        (FactEvent.TOOL_ENDED, {"tool_name": "bad name with spaces"}, "attrs.tool_name"),
        (FactEvent.RUN_STARTED, {"entry": "openai"}, "attrs.entry"),
        (FactEvent.RUN_STARTED, {"model": "gpt-4o"}, "attrs.entry"),
    ],
)
def test_invalid_required_attrs_reject_the_record(event, attrs, error):
    result = sanitize_record(_event(event, attrs=attrs))

    assert result.record is None
    assert result.error == error


@pytest.mark.parametrize(
    ("event", "attrs", "dropped"),
    [
        (FactEvent.LLM_ENDED, {"caller": "main", "tokens_input": True}, "attrs.tokens_input"),
        (FactEvent.LLM_ENDED, {"caller": "main", "tokens_input": -1}, "attrs.tokens_input"),
        (FactEvent.RUN_STARTED, {"entry": "chat", "model": "m" * 200}, "attrs.model"),
        (FactEvent.TOOL_ENDED, {"tool_name": "solve", "operation": "o" * 200}, "attrs.operation"),
    ],
)
def test_invalid_optional_attrs_cost_only_themselves(event, attrs, dropped):
    result = sanitize_record(_event(event, attrs=attrs))

    assert result.record is not None
    assert dropped not in ["attrs." + key for key in result.record["attrs"]]
    assert dropped in result.dropped_fields


def test_solver_operation_keeps_the_original_operation_key():
    attrs = {"tool_name": "solve", "operation": "排产优化"}

    result = sanitize_record(_event(FactEvent.TOOL_ENDED, attrs=attrs))

    assert result.error is None
    assert result.record["attrs"]["operation"] == "排产优化"


def test_failure_category_is_required_exactly_when_the_unit_failed():
    failed = sanitize_record(_llm_event(status="error", failure_category=FailureCategory.LLM_TIMEOUT))
    missing = sanitize_record(_llm_event(status="error"))
    unknown = sanitize_record(_llm_event(status="error", failure_category="Timeout"))
    stray = sanitize_record(_llm_event(failure_category=FailureCategory.LLM_ERROR))

    assert failed.error is None
    assert missing.error == "failure_category"
    assert unknown.error == "failure_category"
    assert stray.error == "failure_category"


def test_only_run_level_cancellations_must_carry_a_category():
    tool_attrs = {"tool_name": "web_search"}
    cancelled_unit = _event(FactEvent.TOOL_ENDED, attrs=tool_attrs, status=FactStatus.CANCELLED)
    cancelled_run = _run_summary(status=FactStatus.CANCELLED)

    assert sanitize_record(cancelled_unit).error is None
    assert sanitize_record(cancelled_run).error == "failure_category"
    assert sanitize_record(_run_summary(status=FactStatus.CANCELLED, failure_category="UserCancel")).error is None


def test_awaiting_input_is_a_run_level_status_only():
    run_ended = _event(FactEvent.RUN_ENDED, parent_span_id=None, iteration=None, status=FactStatus.AWAITING_INPUT)

    assert sanitize_record(_run_summary(status=FactStatus.AWAITING_INPUT)).error is None
    assert sanitize_record(run_ended).error is None
    assert sanitize_record(_llm_event(status=FactStatus.AWAITING_INPUT)).error == "status"


@pytest.mark.parametrize(
    ("overrides", "error"),
    [
        ({"schema_version": 2}, "schema_version"),
        ({"duration_ms": 2000}, "duration_ms"),
        ({"trace_id": "not-a-trace"}, "trace_id"),
        ({"span_id": "ABCDEF0123456789"}, "span_id"),
        ({"iteration": 0}, "iteration"),
        ({"session_id": None}, "session_id"),
        ({"event": "llm.finished"}, "event"),
    ],
)
def test_invalid_common_fields_reject_events(overrides, error):
    assert sanitize_record(_llm_event(**overrides)).error == error


@pytest.mark.parametrize(
    ("overrides", "error"),
    [
        ({"entry": "openai"}, "entry"),
        ({"breakdown": {"llm_ms": 3540, "tool_ms": 1800, "context_ms": 300, "other_ms": 0}}, "breakdown"),
        ({"llm": {"calls": 2}}, "llm"),
        ({"complete": "yes"}, "complete"),
        ({"agent_mode": "Thinking Mode"}, "agent_mode"),
    ],
)
def test_invalid_run_summaries_are_rejected(overrides, error):
    assert sanitize_record(_run_summary(**overrides)).error == error


def test_records_without_a_known_kind_are_rejected():
    assert sanitize_record({"record": "span"}).error == "record"
    assert sanitize_record({}).error == "record"
