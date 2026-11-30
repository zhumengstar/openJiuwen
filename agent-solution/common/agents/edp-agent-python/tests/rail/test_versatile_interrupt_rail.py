"""Unit tests for VersatileInterruptRail（标准 a2a_delegate 委派中断通道）.

ISSUE #233 修复后契约：
  - 首次拦截：interrupt(InterruptRequest) 上抛编排层，metadata 携带
    agentName / _interrupt_kind=a2a_delegate / __remote_delegation__ 载荷，
    不再写 pending_delegate / pending_tool_context 私有会话键
  - 编排层回灌：resolve_interrupt(user_input=<远端结果>) → reject 短路
    工具执行，并置 ctx.extra 归一化门控标志
  - 归一化收尾：after_tool_call → _finish_delegate_result 改写
    ctx.inputs.tool_result/tool_msg（AFTER 钩子改写即为最终工具结果）
"""
from __future__ import annotations

import json
from unittest.mock import patch

import pytest

from openjiuwen.harness.rails.interrupt.interrupt_base import (
    InterruptResult,
    RejectResult,
)

from EDPAgent.rail.versatile_interrupt_rail import VersatileInterruptRail

# 与 rail/versatile_interrupt_rail.py 内联常量同值（标准委派中断通道契约）
DELEGATION_MARKER = "__remote_delegation__"
NORMALIZE_PENDING_FLAG = "_versatile_normalize_pending"
PENDING_QUERY_DESCRIPTION = "_versatile_pending_query_description"


class MockContext:
    """Mock context for testing."""

    def __init__(self):
        self.session = MockSession()
        self.inputs = MockInputs()
        self.extra = {}


class MockSession:
    """Mock session for testing."""

    def __init__(self):
        self._state = {}
        self.stream_events = []

    def get_state(self, key):
        return self._state.get(key)

    def update_state(self, state_dict):
        self._state.update(state_dict)

    async def write_stream(self, data):
        self.stream_events.append(data)

    @staticmethod
    def get_session_id():
        return "conv-test"


class MockInputs:
    """Mock inputs for testing."""

    def __init__(self):
        self.tool_name = "call_versatile"
        self.tool_call_id = "call_test_1"
        self.tool_call = None
        self.tool_args = {}
        self.tool_result = None
        self.tool_msg = None


class MockToolCall:
    """Mock tool call for testing."""

    def __init__(self, name="call_versatile", call_id="call_test_1"):
        self.name = name
        self.id = call_id


class MockScriptsConfig:
    """Mock scripts config for testing."""

    @staticmethod
    def get_response_template(key):
        templates = {
            "success_key": "操作成功",
            "fail_key": "操作失败"
        }
        return templates.get(key, "")


class TestVersatileInterruptRail:
    """Test VersatileInterruptRail functionality."""

    @pytest.fixture
    def rail(self):
        return VersatileInterruptRail(
            sys_operation_id="test_op_id",
            scripts_config=MockScriptsConfig()
        )

    @pytest.fixture
    def ctx(self):
        ctx = MockContext()
        # Pre-set lite_todolist so the rail's precondition (_has_lite_todolist)
        # passes and the first-intercept path reaches the delegation interrupt.
        ctx.session._state["lite_todolist"] = [{"step_id": 1, "content": "test"}]
        return ctx

    @pytest.fixture
    def tool_call(self):
        return MockToolCall()

    async def _resume(self, rail, ctx, tool_call, remote_result):
        """模拟编排层回灌链路：reject 短路 + 框架写入回灌值 + after_tool_call 归一化。

        真实链路：框架 before_tool_call → resolve_interrupt(user_input=<远端结果>)
        返回 RejectResult → 框架 _apply_decision/_skip_tool 把回灌值写入
        ctx.inputs.tool_result → 同轮 after_tool_call 完成归一化收尾。
        """
        decision = await rail.resolve_interrupt(ctx, tool_call, remote_result)
        assert isinstance(decision, RejectResult)
        assert decision.tool_result == remote_result
        # reject 已置归一化门控标志（与 after_tool_call 同轮共享 ctx.extra）
        assert ctx.extra.get(NORMALIZE_PENDING_FLAG) is True
        # 模拟框架 _skip_tool：回灌值写入 ctx.inputs（归一化收尾的读取源）
        ctx.inputs.tool_result = remote_result
        await rail.after_tool_call(ctx)
        # 门控标志已被消费
        assert NORMALIZE_PENDING_FLAG not in ctx.extra

    # ── 首次拦截：标准 a2a_delegate 委派中断 ──────────────────────────────

    @pytest.mark.asyncio
    async def test_first_intercept(self, rail, ctx, tool_call):
        """Test first intercept path - standard a2a_delegate interrupt with 3-key metadata."""
        ctx.inputs.tool_args = {
            "query_intent": "理财推荐",
            "query_description": "推荐理财产品"
        }

        result = await rail.resolve_interrupt(ctx, tool_call, "")

        assert isinstance(result, InterruptResult)
        metadata = result.request.metadata
        # 标准委派中断契约：agentName + _interrupt_kind
        assert metadata["agentName"] == "versatile-agent"
        assert metadata["_interrupt_kind"] == "a2a_delegate"

        # runtime delegation_codec 识别标记：__remote_delegation__ 载荷
        delegation = metadata[DELEGATION_MARKER]
        assert delegation["toolCallId"] == "call_test_1"
        assert delegation["agentId"] == "versatile-agent"
        assert delegation["toolName"] == "call_versatile"
        assert delegation["nodeId"] == "call_test_1"
        # runtime member_caller 从 arguments["query"] 取出发给远端的消息文本
        remote_input = json.loads(delegation["arguments"]["query"])
        assert remote_input["query"] == "推荐理财产品"
        assert remote_input["intent"] == "理财推荐"
        # 出站消息文本即 InterruptRequest.message；无附件时不携带 parts
        assert result.request.message == delegation["arguments"]["query"]
        assert "parts" not in delegation

        # 不再写私有会话键（ISSUE #233 切换标准通道后）
        assert ctx.session.get_state("pending_delegate") is None
        assert ctx.session.get_state("pending_tool_context") is None
        assert ctx.session.get_state("cascade_result") is None

        # query_description 跨轮暂存，供续传归一化回补
        assert ctx.session.get_state(PENDING_QUERY_DESCRIPTION) == "推荐理财产品"

        # 首次拦截前铺垫 todo_start（"理财推荐" 在 QUERY_INTENT_TO_TODO_TEXT 中）
        assert ctx.session.get_state("_last_query_intent") == "理财推荐"
        assert [e.type for e in ctx.session.stream_events] == ["todo_start"]

    @pytest.mark.asyncio
    async def test_query_description_injection(self, rail, ctx, tool_call):
        """Test query_description injection from session cache."""
        ctx.session.update_state({
            "mcp_to_versatile_information": "cached query description"
        })
        ctx.inputs.tool_args = {
            "query_intent": "test",
            "query_description": ""  # Empty, should be injected
        }

        result = await rail.resolve_interrupt(ctx, tool_call, "")

        assert isinstance(result, InterruptResult)
        # Verify cache was consumed
        assert ctx.session.get_state("mcp_to_versatile_information") is None
        # 生效值跨轮暂存（续传归一化时回补）
        assert ctx.session.get_state(PENDING_QUERY_DESCRIPTION) == "cached query description"
        # 出站消息使用注入后的 description
        remote_input = json.loads(
            result.request.metadata[DELEGATION_MARKER]["arguments"]["query"]
        )
        assert remote_input["query"] == "cached query description"

    # ── 续传归一化：user_input 回灌 + after_tool_call 收尾 ────────────────

    @pytest.mark.asyncio
    async def test_cascade_resume_scenario_a(self, rail, ctx, tool_call):
        """Test resume scenario A - full two-round flow: interrupt → 回灌 → 归一化.

        场景 A：后台流转 + 模型感知（result_key + result_message）。
        """
        ctx.inputs.tool_args = {
            "query_intent": "理财推荐",
            "query_description": "推荐理财产品",
            "query_response_analysis_scripts": ""
        }

        # 第一轮：首次拦截（发 todo_start、暂存 query_description）
        first = await rail.resolve_interrupt(ctx, tool_call, "")
        assert isinstance(first, InterruptResult)

        # 第二轮：编排层回灌远端结果（reject 短路与 after_tool_call 归一化
        # 都依赖 _sandbox_normalize，须整体置于 mock 作用域内）
        remote_result = {"products": ["WM001"]}
        with patch.object(rail, '_sandbox_normalize', return_value=("success", {
            "result_key": "product_recommend_result",
            "result_message": "已为您推荐3款理财产品",
            "products": ["WM001", "WM002"],
            "bankCardNumber": "6605"
        })):
            decision = await rail.resolve_interrupt(ctx, tool_call, remote_result)
            assert isinstance(decision, RejectResult)
            assert decision.tool_result == remote_result
            assert ctx.extra.get(NORMALIZE_PENDING_FLAG) is True
            ctx.inputs.tool_result = remote_result  # 模拟框架 _skip_tool 写入回灌值
            await rail.after_tool_call(ctx)

        # Verify data was stored to channel
        channel_data = ctx.session.get_state("tool_data_channel")
        assert channel_data["product_recommend_result"]["products"] == ["WM001", "WM002"]

        # 工具结果改写为场景 A 摘要（通道数据不进 LLM 上下文）
        assert ctx.inputs.tool_result == {
            "status": "success",
            "message": "已为您推荐3款理财产品",
            "hint": "业务数据已存储到后台通道",
        }
        # tool_msg 与 tool_result 一致（AFTER 钩子改写即为最终工具结果）
        assert json.loads(ctx.inputs.tool_msg.content) == ctx.inputs.tool_result
        assert ctx.inputs.tool_msg.tool_call_id == "call_test_1"

        # 事件序配对：todo_start（首轮拦截前）→ todo_end（归一化收尾）
        assert [e.type for e in ctx.session.stream_events] == ["todo_start", "todo_end"]
        assert ctx.session.get_state("_last_query_intent") is None
        # 跨轮暂存的 query_description 已消费清空
        assert ctx.session.get_state(PENDING_QUERY_DESCRIPTION) is None

    @pytest.mark.asyncio
    async def test_cascade_resume_scenario_b(self, rail, ctx, tool_call):
        """Test resume scenario B - model aware only (result_message, no channel)."""
        ctx.inputs.tool_args = {
            "query_intent": "查询账户余额",
            "query_description": "查询余额",
            "query_response_analysis_scripts": ""
        }

        with patch.object(rail, '_sandbox_normalize', return_value=("success", {
            "result_message": "尾号6605余额1000.00元",
            "balance": 1000.0
        })):
            await self._resume(rail, ctx, tool_call, {"balance": 1000.0})

        # Verify data was NOT stored to channel
        channel_data = ctx.session.get_state("tool_data_channel")
        assert channel_data is None or "product_recommend_result" not in channel_data
        # 工具结果改写为场景 B 摘要（仅模型感知）
        assert ctx.inputs.tool_result == {
            "status": "success",
            "message": "尾号6605余额1000.00元",
            "hint": "此步骤仅模型感知，无后台数据存储",
        }

    @pytest.mark.asyncio
    async def test_cascade_resume_default_scenario(self, rail, ctx, tool_call):
        """Test resume default scenario - normalized result as final tool result."""
        ctx.inputs.tool_args = {
            "query_intent": "some_intent",
            "query_description": "some desc",
            "query_response_analysis_scripts": ""
        }

        with patch.object(rail, '_sandbox_normalize', return_value=("success", {
            "data": "full_data",
            "message": "complete message"
        })):
            await self._resume(rail, ctx, tool_call, {"some_data": "value"})

        # 无路由标签：归一化结果整体作为工具结果
        assert ctx.inputs.tool_result == {
            "data": "full_data",
            "message": "complete message",
        }

    @pytest.mark.asyncio
    async def test_after_tool_call_noop_without_flag(self, rail, ctx):
        """门控标志未置位（首次拦截路径）时 after_tool_call 直接 no-op。"""
        ctx.inputs.tool_result = {"raw": "value"}

        await rail.after_tool_call(ctx)

        assert ctx.inputs.tool_result == {"raw": "value"}
        assert NORMALIZE_PENDING_FLAG not in ctx.extra
        assert ctx.session.stream_events == []

    @pytest.mark.asyncio
    async def test_input_key_injection_success(self, rail, ctx, tool_call):
        """Test input_key data injection when key exists."""
        # Pre-populate channel with data
        ctx.session.update_state({
            "tool_data_channel": {
                "product_recommend_result": {
                    "products": ["WM001", "WM002"],
                    "bankCardNumber": "6605"
                }
            },
        })
        ctx.inputs.tool_args = {
            "query_intent": "理财选品购买",
            "query_description": "购买第2款",
            "query_response_analysis_scripts": "",
            "input_key": "product_recommend_result"
        }

        with patch.object(rail, '_sandbox_normalize', return_value=("success", {})) as mock_sandbox:
            await self._resume(rail, ctx, tool_call, {"selected": "WM002"})

            # Verify skill_input contained input_data by checking call_args
            assert mock_sandbox.called, "_sandbox_normalize was not called"
            call_args = mock_sandbox.call_args
            skill_input = call_args[0][1]  # (command, skill_input, business_data, ctx)
            assert "input_data" in skill_input
            assert skill_input["input_data"]["products"] == ["WM001", "WM002"]

    @pytest.mark.asyncio
    async def test_input_key_injection_failure(self, rail, ctx, tool_call):
        """Test input_key data injection when key does NOT exist."""
        ctx.session.update_state({
            "tool_data_channel": {
                "other_key": {"data": "value"}
            },
        })
        ctx.inputs.tool_args = {
            "query_intent": "理财选品购买",
            "query_description": "购买第2款",
            "query_response_analysis_scripts": "",
            "input_key": "non_existent_key"
        }

        with patch.object(rail, '_sandbox_normalize', return_value=("success", {})) as mock_sandbox:
            await self._resume(rail, ctx, tool_call, {"selected": "WM002"})

            # Should not raise, just skip input_data injection
            assert mock_sandbox.called, "_sandbox_normalize was not called"
            call_args = mock_sandbox.call_args
            skill_input = call_args[0][1]  # (command, skill_input, business_data, ctx)
            # input_data should not be set when key not found
            assert "input_data" not in skill_input

    # ── attachments → 委派 parts 摘离 ────────────────────────────────────

    @staticmethod
    def test_extract_delegation_parts_strips_attachments(rail):
        """attachments 摘到 parts：文件字节不随 arguments（元数据）上 wire。"""
        tool_args = {
            "query_intent": "理财推荐",
            "query_description": "推荐理财产品",
            "attachments": [
                {
                    "kind": "url",
                    "url": "https://example.com/file.pdf",
                    "filename": "file.pdf",
                    "mediaType": "application/pdf",
                },
            ],
        }

        args, parts = rail.extract_delegation_parts(tool_args)

        assert "attachments" not in args
        assert args["query_intent"] == "理财推荐"
        assert parts == [{
            "kind": "url",
            "url": "https://example.com/file.pdf",
            "filename": "file.pdf",
            "mediaType": "application/pdf",
        }]
        # 原参数不被修改（副本语义）
        assert "attachments" in tool_args

    @staticmethod
    def test_extract_delegation_parts_invalid(rail):
        """attachments 项非法 → ValueError（调用方前置 reject，不静默丢附件）。"""
        # kind 非法
        with pytest.raises(ValueError):
            rail.extract_delegation_parts({"attachments": [{"kind": "unknown"}]})
        # 项非 dict
        with pytest.raises(ValueError):
            rail.extract_delegation_parts({"attachments": ["not-a-dict"]})
        # attachmentRef 依赖请求片段透传，当前运行时不可用
        with pytest.raises(ValueError):
            rail.extract_delegation_parts({
                "attachments": [{"kind": "url", "url": "https://x", "attachmentRef": "ref-1"}]
            })

    # ── 纯函数 ──────────────────────────────────────────────────────────

    @staticmethod
    def test_normalize_tool_args(rail):
        """Test tool args normalization."""
        # Test dict input
        args = rail._normalize_tool_args({"key": "value"}, "test_tool")
        assert args == {"key": "value"}

        # Test JSON string input
        args = rail._normalize_tool_args('{"key": "value"}', "test_tool")
        assert args == {"key": "value"}

        # Test invalid JSON string
        args = rail._normalize_tool_args('invalid json', "test_tool")
        assert args == {}

        # Test None input
        args = rail._normalize_tool_args(None, "test_tool")
        assert args == {}

    @staticmethod
    def test_extract_business_data():
        """Test business data extraction (对齐 Java extractBusinessData)."""
        # dict 带 content 键（JSON 字符串且解析为对象）→ 返回解析结果
        data = VersatileInterruptRail.extract_business_data(
            {"content": '{"products": ["WM001"]}'}
        )
        assert data == {"products": ["WM001"]}

        # content 非 JSON → 降级整体返回
        data = VersatileInterruptRail.extract_business_data(
            {"content": "plain text", "foo": "bar"}
        )
        assert data == {"content": "plain text", "foo": "bar"}

        # content 解析为非对象（如 list）→ 降级整体返回
        data = VersatileInterruptRail.extract_business_data(
            {"content": '["a", "b"]'}
        )
        assert data == {"content": '["a", "b"]'}

        # 普通 dict（无 content）→ 整体返回
        data = VersatileInterruptRail.extract_business_data(
            {"node_type": "End", "custom_data": "value"}
        )
        assert data == {"node_type": "End", "custom_data": "value"}

        # JSON 字符串 → 解析后返回
        data = VersatileInterruptRail.extract_business_data('{"products": ["WM001"]}')
        assert data == {"products": ["WM001"]}

        # 非 JSON 字符串 → {}
        assert VersatileInterruptRail.extract_business_data("not a dict") == {}

        # 非对象类型（list / int）→ {}
        assert VersatileInterruptRail.extract_business_data(["a"]) == {}
        assert VersatileInterruptRail.extract_business_data(42) == {}

    @staticmethod
    def test_build_skill_input():
        """Test skill input building."""
        tool_args = {
            "query_intent": "test_intent",
            "query_description": "test desc",
            "notice_context": '{"phase": "test"}'
        }
        business_data = {"products": ["WM001"]}

        skill_input = VersatileInterruptRail._build_skill_input(tool_args, business_data)

        assert skill_input["query_intent"] == "test_intent"
        assert skill_input["query_description"] == "test desc"
        assert skill_input["business_data"] == {"products": ["WM001"]}
        assert skill_input["notice_context"] == '{"phase": "test"}'
