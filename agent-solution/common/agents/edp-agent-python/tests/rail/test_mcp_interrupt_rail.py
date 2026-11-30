"""Unit tests for MCPInterruptRail（call_mcp 沙箱中断通道）.

回归重点：
  - scripts_config 为 None（构造参数允许 Optional[ScriptsConfig]=None）时，
    沙箱失败路径不得抛 AttributeError（'NoneType' object has attribute
    'get_response_template'），应优雅降级：返回带 mcp_error 的 error_result，
    不写 response_template。
  - scripts_config 提供且 empty_result_template_key 命中模板时，正常写入
    response_template（修复后的正常路径不受影响）。
"""
from __future__ import annotations

import json
from unittest.mock import AsyncMock, patch

import pytest

from openjiuwen.harness.rails.interrupt.interrupt_base import RejectResult

from EDPAgent.rail.mcp_interrupt_rail import MCPInterruptRail


class MockSession:
    """Mock session for testing."""

    def __init__(self):
        self._state = {}

    def get_state(self, key):
        return self._state.get(key)

    def update_state(self, state_dict):
        self._state.update(state_dict)

    def snapshot(self):
        """Return a copy of the session state for assertions."""
        return dict(self._state)


class MockInputs:
    """Mock inputs for testing."""

    def __init__(self, tool_args):
        self.tool_name = "call_mcp"
        self.tool_call_id = "call_test_1"
        self.tool_args = tool_args


class MockContext:
    """Mock context for testing."""

    def __init__(self, tool_args):
        self.session = MockSession()
        self.inputs = MockInputs(tool_args)


class MockToolCall:
    """Mock tool call for testing."""

    name = "call_mcp"
    id = "call_test_1"


class MockScriptsConfig:
    """Mock scripts config for testing."""

    @staticmethod
    def get_response_template(key, default=""):
        templates = {
            "empty_key": "没有查到相关结果",
        }
        return templates.get(key, default)


def _make_ctx(script_params: str = "") -> MockContext:
    tool_args = {
        "script_command": "python skills/query_products.py",
        "script_params": script_params,
    }
    return MockContext(tool_args)


@pytest.mark.asyncio
async def test_sandbox_failure_degrades_without_scripts_config():
    """scripts_config=None 且沙箱失败：不抛 AttributeError，返回 error_result。

    回归背景：resolve_interrupt 的沙箱失败路径曾直接调用
    self._scripts_config.get_response_template(tip_key)，配置缺省时把本应
    优雅降级的失败变成 AttributeError 中断。
    """
    rail = MCPInterruptRail(sys_operation_id="test_op_id", scripts_config=None)
    ctx = _make_ctx()

    with patch.object(
        MCPInterruptRail, "_execute_sandbox", new_callable=AsyncMock, return_value=None
    ):
        result = await rail.resolve_interrupt(ctx, MockToolCall(), "")

    assert isinstance(result, RejectResult)
    assert result.tool_result["mcp_error"] == "sandbox execution failed"
    assert result.tool_result["total"] == 0
    # 优雅降级：不写话术模板，持久化状态已被清空
    assert "response_template" not in ctx.session.snapshot()
    assert ctx.session.snapshot()["history_info"] == []
    assert ctx.session.snapshot()["history_params"] == {}


@pytest.mark.asyncio
async def test_empty_result_tip_written_when_config_present():
    """scripts_config 提供且 empty_result_template_key 命中模板：正常写入话术。"""
    rail = MCPInterruptRail(
        sys_operation_id="test_op_id",
        scripts_config=MockScriptsConfig(),
    )
    script_params = json.dumps({"empty_result_template_key": "empty_key"})
    ctx = _make_ctx(script_params=script_params)

    # 沙箱成功但结果为空（total=0）→ 走 no_result_tip 路径
    with patch.object(
        MCPInterruptRail, "_execute_sandbox", new_callable=AsyncMock,
        return_value={"total": 0, "products": []},
    ):
        result = await rail.resolve_interrupt(ctx, MockToolCall(), "")

    assert isinstance(result, RejectResult)
    assert ctx.session.snapshot()["response_template"] == "没有查到相关结果"


@pytest.mark.asyncio
async def test_empty_result_tip_skipped_when_config_none():
    """scripts_config=None 且结果为空：跳过话术取值，返回原始空结果。"""
    rail = MCPInterruptRail(sys_operation_id="test_op_id", scripts_config=None)
    script_params = json.dumps({"empty_result_template_key": "empty_key"})
    ctx = _make_ctx(script_params=script_params)

    with patch.object(
        MCPInterruptRail, "_execute_sandbox", new_callable=AsyncMock,
        return_value={"total": 0, "products": []},
    ):
        result = await rail.resolve_interrupt(ctx, MockToolCall(), "")

    assert isinstance(result, RejectResult)
    assert result.tool_result == {"total": 0, "products": []}
    assert "response_template" not in ctx.session.snapshot()
