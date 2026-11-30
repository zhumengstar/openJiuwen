# coding: utf-8

"""domain/interrupt_anchor.py 护栏权限中断测试（Feat-DFX-003b B1）。

INTERRUPT_KIND_TOOL_PERMISSION_ASK 常量 + permission_pending_of 纯函数。
"""

from __future__ import annotations

from agent_runtime.domain.interrupt_anchor import (
    INTERRUPT_KIND_FIELD,
    INTERRUPT_KIND_TOOL_PERMISSION_ASK,
    permission_pending_of,
)


class TestInterruptKindConstant:
    """INTERRUPT_KIND_TOOL_PERMISSION_ASK 常量。"""

    @staticmethod
    def test_value() -> None:
        assert INTERRUPT_KIND_TOOL_PERMISSION_ASK == "tool_permission_ask"


class TestPermissionPendingOf:
    """permission_pending_of 纯函数。"""

    @staticmethod
    def test_single_pending() -> None:
        """单个待决在顶层。"""
        interrupt = {
            "toolCallId": "call-123",
            INTERRUPT_KIND_FIELD: INTERRUPT_KIND_TOOL_PERMISSION_ASK,
        }
        result = permission_pending_of(interrupt)
        assert result == {"call-123": "tool_permission_ask"}

    @staticmethod
    def test_multiple_pending_items() -> None:
        """同轮多个在 items 列表下。"""
        interrupt = {
            "items": [
                {"toolCallId": "call-1", INTERRUPT_KIND_FIELD: "tool_permission_ask"},
                {"toolCallId": "call-2", INTERRUPT_KIND_FIELD: "tool_permission_ask"},
            ]
        }
        result = permission_pending_of(interrupt)
        assert result == {
            "call-1": "tool_permission_ask",
            "call-2": "tool_permission_ask",
        }

    @staticmethod
    def test_missing_tool_call_id_skipped() -> None:
        """项缺 toolCallId 则跳过。"""
        interrupt = {
            "items": [
                {"toolCallId": "call-1", INTERRUPT_KIND_FIELD: "tool_permission_ask"},
                {"other": "no-id"},
            ]
        }
        result = permission_pending_of(interrupt)
        assert result == {"call-1": "tool_permission_ask"}

    @staticmethod
    def test_missing_kind_defaults_empty() -> None:
        """项没有种类标记时种类取空串。"""
        interrupt = {
            "toolCallId": "call-1",
        }
        result = permission_pending_of(interrupt)
        assert result == {"call-1": ""}

    @staticmethod
    def test_non_mapping_returns_empty() -> None:
        """缺席或非映射返回空映射。"""
        assert permission_pending_of(None) == {}
        assert permission_pending_of("string") == {}
        assert permission_pending_of(42) == {}
        assert permission_pending_of([]) == {}

    @staticmethod
    def test_items_not_list() -> None:
        """items 不是列表时走顶层逻辑。"""
        interrupt = {
            "items": "not-a-list",
            "toolCallId": "call-1",
            INTERRUPT_KIND_FIELD: "tool_permission_ask",
        }
        # items 不是列表，走顶层：取 toolCallId
        result = permission_pending_of(interrupt)
        assert result == {"call-1": "tool_permission_ask"}

    @staticmethod
    def test_item_not_mapping_skipped() -> None:
        """items 里的项不是映射则跳过。"""
        interrupt = {
            "items": [
                "not-a-mapping",
                {"toolCallId": "call-1", INTERRUPT_KIND_FIELD: "tool_permission_ask"},
            ]
        }
        result = permission_pending_of(interrupt)
        assert result == {"call-1": "tool_permission_ask"}

    @staticmethod
    def test_kind_not_string_defaults_empty() -> None:
        """种类标记不是字符串时取空串。"""
        interrupt = {
            "toolCallId": "call-1",
            INTERRUPT_KIND_FIELD: 123,
        }
        result = permission_pending_of(interrupt)
        assert result == {"call-1": ""}
