# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Cross-entrypoint trace context and shutdown contract tests."""

from __future__ import annotations


import pytest
from agent.core.jiuwen.tools import CurrentRuntimeToolAdapter, _SharedInvocationIndex
from integration.mcp.scope import resolve_mcp_scope_from_token
from integration.mcp.token_service import MCPTokenAuthError
from integration.observability.trace_context import (
    TraceParentValidationError,
    normalize_traceparent,
    parse_traceparent,
)
from internal_access import internal

VALID_TRACEPARENT = "00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-bbbbbbbbbbbbbbbb-01"


def test_jiuwen_tool_batches_share_one_stable_invocation_index():
    counter = _SharedInvocationIndex()
    first = CurrentRuntimeToolAdapter(
        tool_name="tool_a",
        state={},
        context_factory=lambda: None,
        invocation_index_provider=counter.next,
    )
    second = CurrentRuntimeToolAdapter(
        tool_name="tool_b",
        state={},
        context_factory=lambda: None,
        invocation_index_provider=counter.next,
    )

    assert internal(first).next_invocation_index() == 1
    assert internal(second).next_invocation_index() == 2
    assert internal(first).next_invocation_index() == 3


def test_traceparent_parser_normalizes_valid_w3c_context():
    parsed = parse_traceparent(VALID_TRACEPARENT.upper())

    assert parsed is not None
    assert parsed.value == VALID_TRACEPARENT
    assert parsed.trace_id == "a" * 32
    assert parsed.parent_id == "b" * 16
    assert normalize_traceparent("") == ""


@pytest.mark.parametrize(
    "value,error",
    [
        ("00-short", "55 characters"),
        ("01-{}-{}-01".format("a" * 32, "b" * 16), "version"),
        ("00-{}-{}-01".format("0" * 32, "b" * 16), "trace-id"),
        ("00-{}-{}-01".format("a" * 32, "0" * 16), "parent-id"),
        ("00-{}-{}-zz".format("a" * 32, "b" * 16), "hexadecimal"),
    ],
)
def test_traceparent_parser_rejects_malformed_or_zero_ids(value, error):
    with pytest.raises(TraceParentValidationError, match=error):
        parse_traceparent(value)


def test_mcp_scope_rejects_invalid_traceparent_before_token_resolution():
    with pytest.raises(MCPTokenAuthError) as exc_info:
        resolve_mcp_scope_from_token(
            "mcp_token",
            required_scope="mcp:chat",
            traceparent="00-invalid",
        )

    assert exc_info.value.code == "INVALID_TRACEPARENT"
