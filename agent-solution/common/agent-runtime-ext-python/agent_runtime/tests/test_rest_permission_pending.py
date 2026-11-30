# coding: utf-8

"""REST 路径护栏权限确认测试（Feat-DFX-003b B5）。

T82：权限确认挂起（REST 路径）
T83：真实框架 + 端侧工具 Rail 并行（需真实框架，Phase2_hot）
T84：扫描 runtime 自带 Rail（需真实框架，Phase2_hot）
"""

from __future__ import annotations

import pytest

from agent_runtime.adapters.inbound.a2a.chunk_mapper import (
    permission_pending_from_task,
)


class TestT82RestPermissionPending:
    """T82：权限确认挂起（REST 路径）。"""

    @staticmethod
    def test_permission_pending_from_task_rest() -> None:
        """REST 路径从 Task 提取权限待决。"""

        class _FakeMessage:
            role = 2
            metadata = {
                "_interrupt": {
                    "toolCallId": "call-rest-1",
                    "_interrupt_kind": "tool_permission_ask",
                }
            }

        class _FakeStatus:
            @staticmethod
            def has_field(name: str) -> bool:
                return name == "message"

            HasField = has_field  # 协议库消息对象的方法名（protobuf 规定），被测代码按它调用
            message = _FakeMessage()

        class _FakeTask:
            status = _FakeStatus()
            history = ()

        result = permission_pending_from_task(_FakeTask())
        assert result == {"call-rest-1": "tool_permission_ask"}

    @staticmethod
    def test_no_permission_pending_rest() -> None:
        """REST 路径无权限待决。"""

        class _FakeMessage:
            role = 2
            metadata = {}

        class _FakeStatus:
            @staticmethod
            def has_field(name: str) -> bool:
                return name == "message"

            HasField = has_field  # 协议库消息对象的方法名（protobuf 规定），被测代码按它调用
            message = _FakeMessage()

        class _FakeTask:
            status = _FakeStatus()
            history = ()

        result = permission_pending_from_task(_FakeTask())
        assert result == {}


class TestT83RealFramework:
    """T83：真实框架 + 端侧工具 Rail 并行。

    需真实框架环境，归 Phase2_hot。
    """

    @staticmethod
    def test_deferred() -> None:
        pytest.skip("真实框架集成测试归 Phase2_hot")


class TestT84ScanBuiltInRail:
    """T84：扫描 runtime 自带 Rail。

    需真实框架环境，归 Phase2_hot。
    """

    @staticmethod
    def test_deferred() -> None:
        pytest.skip("真实框架扫描归 Phase2_hot")
