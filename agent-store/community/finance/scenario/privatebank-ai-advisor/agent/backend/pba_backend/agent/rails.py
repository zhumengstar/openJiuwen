# -*- coding: utf-8 -*-
"""FEAT-20261025-33：主子 Agent 工具事件桥接（T4a）。

背景：openjiuwen TaskTool（harness/tools/subagent/task_tool.py
_run_subagent_with_observable_stream）消费子代理流时只保留 llm_output/answer
两类 chunk，子代理内部的 tool_call/tool_result 写进子 session 流后被丢弃——
子代理引擎结构化结果（如 run_liquidity 的 max_gap_amount）无法成为父任务
的 TOOL_RESULT 事件，评分链 engine_value_match 提不到 actual。

方案：两条 PBA 自有 rail + ContextVar 桥（TaskTool 同步 await 子代理 stream，
同一 asyncio task，ContextVar 可从主 Agent 的 before_tool_call 传播到子代理 rail）：

- ParentBridgeRail（挂主 Agent）：before_tool_call(task_tool) 时把父 session
  绑定到 ContextVar（重入安全），task_tool 执行完自动解绑；同时把主 Agent
  自身的工具生命周期按同一 payload 合同写父流（替代 native _ObservationRail）。
- SubagentBridgeRail（挂 9 个子代理 spec）：before/after_tool_call 时从
  ContextVar 取父 session，把子工具事件带 subagent 前缀 id 写回父流。

payload 合同（对齐 events.map_chunk 与评分链 _extract_actual_from_evidence）：
- tool_call: {tool_call_id, tool_name, arguments}   —— map_chunk 取 arguments
- tool_result: {tool_call_id, tool_name, result, success}
  —— map_chunk 取 result；评分链从 result 提取 engine_value_match 的 actual
  （工具层 data.result 已含结构化数值，见 agent/tools.py _ok 合同）。
"""
from __future__ import annotations

import contextvars
import json
from typing import Any

from openjiuwen.core.foundation.llm.schema.message import ToolMessage
from openjiuwen.core.foundation.tool.schema import ToolOutput
from openjiuwen.core.session.stream.base import OutputSchema
from openjiuwen.core.single_agent.interrupt.state import RESUME_USER_INPUT_KEY
from openjiuwen.core.single_agent.rail.base import AgentCallbackContext, AgentRail, ToolCallInputs

TASK_TOOL_NAME = "task_tool"
HUMAN_REVIEW_TOOL_NAME = "request_human_review"
FINAL_RESULT_TOOL_NAME = "submit_final_result"


def _chunk(chunk_type: str, payload: dict) -> OutputSchema:
    """父流 chunk：OutputSchema 形态（dict 缺 index 会被归一为 message 类型）。"""
    return OutputSchema(type=chunk_type, index=0, payload=payload)


# 父 session 桥：主 Agent task_tool 执行期间绑定（重入安全：计数栈）
_PARENT_SESSION: contextvars.ContextVar[Any] = contextvars.ContextVar("pba_parent_session", default=None)


def _tool_call_id(inputs: ToolCallInputs, prefix: str = "") -> str:
    call_id = getattr(getattr(inputs, "tool_call", None), "id", None)
    if isinstance(call_id, str) and call_id:
        return f"{prefix}{call_id}"
    return f"{prefix}{inputs.tool_name}:{inputs.react_iteration}:{id(inputs):x}"


def _parse_args(value: Any) -> Any:
    if isinstance(value, str):
        try:
            return json.loads(value)
        except (json.JSONDecodeError, TypeError):
            return value
    return value


def _result_payload(output: Any) -> Any:
    """ToolOutput → JSON 安全 payload（评分链可提取的 result 形态）。

    工具层统一返回 ToolOutput{success, data, error}，data.result 为引擎结构化
    数值、data.content 为模型可见文本。评分链 _extract_actual_from_evidence
    只查 ep["result"] 一层，故引擎数值 dict 提升合并到顶层（保留 data 全部
    元数据键：tool/engine_version/tools_version 等，引擎结果键不与之冲突）。
    """
    try:
        from openjiuwen.harness.tools.base_tool import ToolOutput as _framework_output_cls
    except Exception:  # pragma: no cover - 兼容框架结构变化
        _framework_output_cls = ()  # type: ignore[assignment]

    def _safe(item: Any) -> Any:
        try:
            json.dumps(item, ensure_ascii=False)
            return item
        except (TypeError, ValueError):
            return str(item)

    if isinstance(output, _framework_output_cls):
        data = dict(output.data or {})
        data["success"] = bool(output.success)
        if output.error:
            data["error"] = str(output.error)
        engine = data.get("result")
        if isinstance(engine, dict):
            data = {**data, **engine}
        return _safe(data)
    # 框架层失败结果（如 ToolTimeoutResult：schema 校验失败/重试超限）不是
    # ToolOutput 实例，但携带同构 success/data/error 字段——按鸭子类型识别，
    # 结构化透出失败回执（不退化为 str repr，评分链/Episode 才能断言失败）。
    if isinstance(output, dict):
        return _safe(output)
    if hasattr(output, "success") and hasattr(output, "error") and hasattr(output, "data"):
        data = dict(output.data or {}) if isinstance(output.data, dict) else (
            {"payload": output.data} if output.data is not None else {})
        data["success"] = bool(output.success)
        if output.error:
            data["error"] = str(output.error)
        return _safe(data)
    return _safe(output)


def _answered_review_row(task_id: str, tool_call_id: str) -> Any:
    """R42/P1-B：查与当前复核工具调用 id 对应、已答复的持久化交互行。

    身份口径与 persist_interaction 幂等标记同源（context 尾部
    `tool_call_id=<id>` 整段匹配，不做前缀匹配——避免 call_review1 命中
    call_review11）。读失败或无匹配 → None（放行让工具真实中断）。
    """
    if not task_id or not tool_call_id:
        return None
    from ..db import HumanInteractionRow, db_session

    marker = f"tool_call_id={tool_call_id}"
    try:
        with db_session() as session:
            rows = (
                session.query(HumanInteractionRow)
                .filter(
                    HumanInteractionRow.tenant_id == "demo-tenant",
                    HumanInteractionRow.task_id == task_id,
                    HumanInteractionRow.state == "answered",
                )
                .all()
            )
    except Exception:  # noqa: BLE001 - 读失败按无佐证处理（不伪造答复）
        return None
    for row in rows:
        parts = [p.strip() for p in (row.context or "").split(" | ")]
        if marker in parts:
            return row
    return None


def _apply_persisted_answer(ctx: AgentCallbackContext) -> bool:
    """续接重放：用已持久化受权答复跳过本次复核，避免二次等待。

    仅在 SDK 恢复重放期间生效（ctx.extra 带 _resume_user_input 键）。
    命中条件全部为真才复用：任务内存在 answered 交互行 + 该行 marker
    指向当前 tool_call_id。未命中返回 False → 工具照常抛中断（新问题
    仍需人工答复，不白名单放行）。
    """
    if RESUME_USER_INPUT_KEY not in (ctx.extra or {}):
        return False
    inputs = ctx.inputs
    try:
        from .execution_context import get_execution_context

        task_id = str(getattr(get_execution_context(), "task_id", "") or "")
    except Exception:  # noqa: BLE001
        return False
    tool_call_id = _tool_call_id(inputs)
    row = _answered_review_row(task_id, tool_call_id)
    if row is None:
        return False
    content = json.dumps(
        {
            "tool": HUMAN_REVIEW_TOOL_NAME,
            "human_review_required": True,
            "answered": True,
            "interaction_id": row.interaction_id,
            "question": row.question or "",
            "options": json.loads(row.options_json or "[]"),
            "answer": str(row.answer or ""),
            "note": "人工复核已获受权答复；本次为重放，不再二次等待",
        },
        ensure_ascii=False,
        default=str,
    )
    ctx.extra["_skip_tool"] = True
    ctx.inputs.tool_result = ToolOutput(
        success=True,
        data={
            "tool": HUMAN_REVIEW_TOOL_NAME,
            "human_review_required": True,
            "answered": True,
            "interaction_id": row.interaction_id,
            "answer": str(row.answer or ""),
            "content": content,
        },
    )
    ctx.inputs.tool_msg = ToolMessage(content=content, tool_call_id=tool_call_id)
    return True


class ParentBridgeRail(AgentRail):
    """主 Agent 侧桥接：task_tool 执行期间绑定父 session + 自身工具事件写父流。

    - before_tool_call：所有工具调用（含 task_tool）写父流（tool_call 块）；
      task_tool 时额外绑定 _PARENT_SESSION（深一层的子代理 rail 需要它）。
    - after_tool_call：tool_result 块写父流；task_tool 完成时解绑。
    """

    priority = 5

    async def before_tool_call(self, ctx: AgentCallbackContext) -> None:
        session = ctx.session
        inputs = ctx.inputs
        if session is None or not isinstance(inputs, ToolCallInputs):
            return
        # R42/P1-B：人工交接不再由 rail 伪造事件——工具在执行端抛
        # ToolInterruptException，SDK commit_interrupt 持久化后写
        # `__interaction__`（先落检查点、后写流，消费者不会跑在生产者前面）。
        # 续接重放命中已持久化答复时用 _skip_tool 复用回执：本工具不再中断，
        # 也不产生第二次等待；未命中则正常执行并再次中断（新问题仍需答复）。
        # 判定须在写 tool_call 之前——首次 run 已为同一 tool_call_id 记过
        # TOOL_CALL_START，重放再写一条会让工具在权威事件链中出现两次。
        if inputs.tool_name == HUMAN_REVIEW_TOOL_NAME and _apply_persisted_answer(ctx):
            return
        if inputs.tool_name == TASK_TOOL_NAME:
            _PARENT_SESSION.set(session)
        await session.write_stream(
            _chunk(
                "tool_call",
                {
                    "tool_call_id": _tool_call_id(inputs),
                    "tool_name": inputs.tool_name,
                    "arguments": _parse_args(inputs.tool_args),
                },
            )
        )
        # FEAT-39 S3（R27/EVAL-FINAL-RESULT-BINDING）：最终采用声明工具 →
        # __final_result__ chunk（stream.py 消费为 CUSTOM pb.final_result.v1
        # 持久化；评分链以此结构化声明优先于文本/单结果回退）。
        if inputs.tool_name == FINAL_RESULT_TOOL_NAME:
            args = _parse_args(inputs.tool_args) or {}
            await session.write_stream(
                _chunk(
                    "__final_result__",
                    {
                        "tool_call_id": _tool_call_id(inputs),
                        "tool": inputs.tool_name,
                        "field": str(args.get("field") or ""),
                        "value": args.get("value"),
                        "status": str(args.get("status") or ""),
                        "source_tool_call_id": str(args.get("tool_call_id") or ""),
                        "engine_version": str(args.get("engine_version") or ""),
                        "note": str(args.get("note") or ""),
                    },
                )
            )

    async def after_tool_call(self, ctx: AgentCallbackContext) -> None:
        session = ctx.session
        inputs = ctx.inputs
        if session is None or not isinstance(inputs, ToolCallInputs):
            return
        # R42/P1-B：工具中断（ToolInterruptException）仍会 fire AFTER_TOOL_CALL，
        # 此时 SDK/异常侧给的是占位失败结果（success=False、data 为空），
        # 不得把它当成真实回执写成 TOOL_CALL_END——否则权威 manifest 里会多出
        # 一条"复核工具已失败返回"的伪造回执，续接对账即出现无 SDK 回执对应
        # 的产物。真实交接由 __interaction__ + 交互行留痕；复核工具只有在
        # 续接重放命中已答复交接（_apply_persisted_answer 注入 answered=True
        # 的回执）时才产生 TOOL_CALL_END。
        if inputs.tool_result is None:
            return
        if inputs.tool_name == HUMAN_REVIEW_TOOL_NAME:
            data = getattr(inputs.tool_result, "data", None)
            if not (isinstance(data, dict) and data.get("answered") is True):
                return
        await session.write_stream(
            _chunk(
                "tool_result",
                {
                    "tool_call_id": _tool_call_id(inputs),
                    "tool_name": inputs.tool_name,
                    "result": _result_payload(inputs.tool_result),
                    "success": inputs.tool_result is not None and not getattr(inputs.tool_result, "error", None),
                },
            )
        )
        if inputs.tool_name == TASK_TOOL_NAME:
            _PARENT_SESSION.set(None)


class SubagentBridgeRail(AgentRail):
    """子代理侧桥接：把子代理工具生命周期事件写回父 session 流。

    TaskTool 同步 await 子代理 stream（同一 asyncio task），ContextVar 中的
    父 session 可达；id 加 "sub:" 前缀与主 Agent 事件区分（防 call_1 撞名）。
    父 session 不可达（子代理独立调用/测试）时静默跳过，不影响子代理执行。
    """

    priority = 5

    async def before_tool_call(self, ctx: AgentCallbackContext) -> None:
        inputs = ctx.inputs
        if not isinstance(inputs, ToolCallInputs):
            return
        parent = _PARENT_SESSION.get()
        if parent is None:
            return
        await parent.write_stream(
            _chunk(
                "tool_call",
                {
                    "tool_call_id": _tool_call_id(inputs, prefix="sub:"),
                    "tool_name": inputs.tool_name,
                    "arguments": _parse_args(inputs.tool_args),
                    "subagent": _agent_name(ctx),
                },
            )
        )

    async def after_tool_call(self, ctx: AgentCallbackContext) -> None:
        inputs = ctx.inputs
        if not isinstance(inputs, ToolCallInputs):
            return
        parent = _PARENT_SESSION.get()
        if parent is None:
            return
        await parent.write_stream(
            _chunk(
                "tool_result",
                {
                    "tool_call_id": _tool_call_id(inputs, prefix="sub:"),
                    "tool_name": inputs.tool_name,
                    "result": _result_payload(inputs.tool_result),
                    "success": inputs.tool_result is not None and not getattr(inputs.tool_result, "error", None),
                    "subagent": _agent_name(ctx),
                },
            )
        )


def _agent_name(ctx: AgentCallbackContext) -> str:
    card = getattr(ctx.agent, "card", None)
    return str(getattr(card, "name", "") or "")
