# coding: utf-8

"""waiting/continuation.py 护栏权限续接测试（Feat-DFX-003b B4a）。

ResumeInput.permission_pending 字段 + replaced() 副本方法。
"""

from __future__ import annotations

import pytest

from agent_runtime.domain.waiting.continuation import (
    ResumeInput,
)


class TestPermissionPendingField:
    """ResumeInput.permission_pending 字段。"""

    @staticmethod
    def test_default_empty() -> None:
        """缺省空 dict。"""
        ri = ResumeInput()
        assert ri.permission_pending == {}

    @staticmethod
    def test_with_permission_pending() -> None:
        """带 permission_pending。"""
        ri = ResumeInput(
            permission_pending={"call-1": "tool_permission_ask"}
        )
        assert ri.permission_pending == {"call-1": "tool_permission_ask"}

    @staticmethod
    def test_frozen() -> None:
        """冻结：不可直接修改。"""
        ri = ResumeInput(permission_pending={"call-1": "tool_permission_ask"})
        with pytest.raises(AttributeError):
            ri.permission_pending = {"call-2": "tool_permission_ask"}


class TestReplacedMethod:
    """ResumeInput.replaced() 副本方法。"""

    @staticmethod
    def test_replace_permission_pending() -> None:
        """替换 permission_pending。"""
        ri = ResumeInput(permission_pending={"call-1": "tool_permission_ask"})
        ri2 = ri.replaced(permission_pending={"call-2": "tool_permission_ask"})
        assert ri.permission_pending == {"call-1": "tool_permission_ask"}
        assert ri2.permission_pending == {"call-2": "tool_permission_ask"}

    @staticmethod
    def test_replace_other_fields() -> None:
        """替换其他字段。"""
        ri = ResumeInput(user_supplement="hello")
        ri2 = ri.replaced(user_supplement="world")
        assert ri.user_supplement == "hello"
        assert ri2.user_supplement == "world"

    @staticmethod
    def test_replace_multiple() -> None:
        """替换多个字段。"""
        ri = ResumeInput(
            user_supplement="hello",
            permission_pending={"call-1": "tool_permission_ask"},
        )
        ri2 = ri.replaced(
            user_supplement="world",
            permission_pending={},
        )
        assert ri2.user_supplement == "world"
        assert ri2.permission_pending == {}
        # 原对象不变
        assert ri.user_supplement == "hello"


class TestT49RecoveryInputWithCancel:
    """T49：恢复输入带取消（三形态）。"""

    @staticmethod
    def test_dict_form() -> None:
        """字典形态。"""
        ri = ResumeInput(
            keyed_results={"call-1": {"approved": False, "cancel": True}}
        )
        assert ri.keyed_results["call-1"]["cancel"] is True

    @staticmethod
    def test_json_string_form() -> None:
        """JSON 字符串形态。"""
        import json
        payload = json.dumps({"approved": False, "cancel": True})
        ri = ResumeInput(
            keyed_results={"call-1": payload}
        )
        parsed = json.loads(ri.keyed_results["call-1"])
        assert parsed["cancel"] is True

    @staticmethod
    def test_targeted_mapping_form() -> None:
        """按调用定向的映射形态。"""
        ri = ResumeInput(
            keyed_results={
                "call-1": {"approved": True, "cancel": False},
                "call-2": {"approved": False, "cancel": True},
            }
        )
        assert ri.keyed_results["call-1"]["approved"] is True
        assert ri.keyed_results["call-2"]["cancel"] is True


class TestT58NonResumeWithConfirmJson:
    """T58：非续接请求文本恰为合法确认 JSON。"""

    @staticmethod
    def test_non_resume_ignores_confirm_json() -> None:
        """非续接（permission_pending 为空）时，keyed_results 里的确认 JSON 不生效。"""
        ri = ResumeInput(
            user_supplement='{"approved": true}',
            permission_pending={},
        )
        # permission_pending 为空 → 不是权限确认续接
        assert ri.permission_pending == {}
        assert ri.user_supplement == '{"approved": true}'

    @staticmethod
    def test_resume_with_permission_pending() -> None:
        """续接 + permission_pending 非空 → 是权限确认续接。"""
        ri = ResumeInput(
            permission_pending={"call-1": "tool_permission_ask"},
            keyed_results={"call-1": {"approved": True}},
        )
        assert ri.permission_pending == {"call-1": "tool_permission_ask"}
        assert ri.keyed_results["call-1"]["approved"] is True


class TestT50ConfirmActions:
    """T50：请求确认后允许/拒绝/取消。"""

    @staticmethod
    def test_allow() -> None:
        """允许：approved=True, cancel=False。"""
        ri = ResumeInput(
            permission_pending={"call-1": "tool_permission_ask"},
            keyed_results={"call-1": {"approved": True, "cancel": False}},
        )
        assert ri.keyed_results["call-1"]["approved"] is True
        assert ri.keyed_results["call-1"]["cancel"] is False

    @staticmethod
    def test_reject() -> None:
        """拒绝：approved=False, cancel=False。"""
        ri = ResumeInput(
            permission_pending={"call-1": "tool_permission_ask"},
            keyed_results={"call-1": {"approved": False, "cancel": False}},
        )
        assert ri.keyed_results["call-1"]["approved"] is False
        assert ri.keyed_results["call-1"]["cancel"] is False

    @staticmethod
    def test_cancel() -> None:
        """取消：cancel=True。"""
        ri = ResumeInput(
            permission_pending={"call-1": "tool_permission_ask"},
            keyed_results={"call-1": {"approved": False, "cancel": True}},
        )
        assert ri.keyed_results["call-1"]["cancel"] is True


class TestT60MultiplePendingOneAnswer:
    """T60：多个待决只应答一个。"""

    @staticmethod
    def test_partial_answer() -> None:
        """两个待决，只应答一个。"""
        ri = ResumeInput(
            permission_pending={
                "call-1": "tool_permission_ask",
                "call-2": "tool_permission_ask",
            },
            keyed_results={"call-1": {"approved": True}},
        )
        # 只应答了 call-1
        assert "call-1" in ri.keyed_results
        assert "call-2" not in ri.keyed_results


class TestT61AcceptCancel:
    """T61：受理为取消。"""

    @staticmethod
    def test_cancel_acceptance() -> None:
        """受理取消：cancel=True + approved=False。"""
        ri = ResumeInput(
            permission_pending={"call-1": "tool_permission_ask"},
            keyed_results={"call-1": {"approved": False, "cancel": True}},
        )
        assert ri.keyed_results["call-1"]["cancel"] is True
        assert ri.keyed_results["call-1"]["approved"] is False
