"""
VersatileInterruptRail：拦截 call_versatile，经 FEAT-004 标准委派中断通道委托给远端。

标准通道链路（a2a_delegate 中断）：
    LLM 调用 call_versatile
      → before_tool_call 拦截：pre-delegate guard / lite_todolist 前置校验
      → interrupt(InterruptRequest(message=remote_input, metadata=<三键>))：
          metadata = {
              "agentName": "versatile-agent",
              "_interrupt_kind": "a2a_delegate",
              "__remote_delegation__": {              # runtime delegation_codec 识别标记
                  "toolCallId": <框架工具调用 id>,     # 编排层关联键，为空整批拒绝，不代生成
                  "agentId": "versatile-agent",
                  "toolName": "call_versatile",
                  "arguments": {"query": remote_input},  # runtime 从 query 键取出站消息文本
                  "nodeId": <同 toolCallId>,            # agent-core 回灌定位键
                  "parts": [...],                       # 可选：attachments 剥离出的文件片段
              },
          }
      → runtime agentcore stream_adapter 命中 __remote_delegation__ → 委派中断上抛编排层
      → 编排层远端执行 versatile-agent，结果按 toolCallId 回灌
      → 框架重放同一工具调用 → resolve_interrupt(user_input=<远端结果>)
         分支一（续传回灌）：置归一化门控标志 + reject(user_input) 短路工具执行
      → 同轮 after_tool_call：_finish_delegate_result 归一化收尾
         提取 business_data → 沙箱归一化 → result_key/result_message 路由
         → 改写 ctx.inputs.tool_result/tool_msg（AFTER 钩子改写即为最终工具结果）
      → _send_todo_end 收尾（todo_start → tool_start → todo_end 事件序配对）

resolve_interrupt 三分支：
      1. user_input 非空：编排层回灌远端结果 → reject 短路 + 归一化收尾
      2. guard 超限 / 未完成 lite_todo：reject failed（不发起远端委派）
      3. 正常委派：构造标准委派载荷 → interrupt() 上抛编排层

query_description 自动注入：
    - 避免 query_description 过长导致 LLM 输出 Token 过大，建议通过 session 传递
    - 首次拦截时为空则从 session 读取 MCPInterruptRail 缓存的 versatile_query
    - 委派发起时把生效值存入 _versatile_pending_query_description，
      续传重放参数为空时在归一化收尾处回补并清空（对齐 Java EventDescription 语义）
    - 其他参数（query_intent、query_response_analysis_scripts、response_template_keys）
      仍由 LLM 传入，不做改动

设计原则：
  - 零 A2A 依赖：不引用 EventQueue、A2AClient 等任何 A2A 对象
  - 标准通道：metadata.__remote_delegation__ 与 agent-runtime delegation_codec 同约定；
    常量在文件内联并注明出处（本仓不依赖 agent_runtime 包，改动 runtime 侧须同步）
"""
from __future__ import annotations

import ast
import base64
import json
import re
from pathlib import Path
from typing import Any, Optional

from loguru import logger
from openjiuwen.core.foundation.llm import ToolMessage
from openjiuwen.core.session.stream import OutputSchema
from openjiuwen.core.single_agent.interrupt.response import InterruptRequest
from openjiuwen.harness.rails.interrupt.interrupt_base import BaseInterruptRail

from opentelemetry.trace import SpanKind

from common.logger import Extra, Level, Tag, to_logger
from ..config import get_settings
from ..agent_rule import ScriptsConfig
from ..otel_span_helper import get_tracer
from .tool_data_channel import ToolDataChannel
from ._command_security import validate_script_command

_SANDBOX_TIMEOUT = 60

# ── 委派中断通道常量（与 agent-runtime delegation_codec.py 同值内联）──────────
# 本仓不依赖 agent_runtime 包；runtime 侧 DELEGATION_MARKER / agentId 约定变更时须同步此处。
_DELEGATION_MARKER = "__remote_delegation__"
_INTERRUPT_KIND_A2A_DELEGATE = "a2a_delegate"
REMOTE_AGENT_NAME = "versatile-agent"

# ── 归一化收尾门控（ctx.extra 为 per-tool-call，reject 短路与 after_tool_call 同轮共享）──
_NORMALIZE_PENDING_FLAG = "_versatile_normalize_pending"

# ── 跨轮 query_description 暂存（session state）──────────────────────────────
_PENDING_QUERY_DESCRIPTION = "_versatile_pending_query_description"

# ── 日志脱敏规则（对齐 Java VersatileDelegateRail.desensitize）───────────────
# (key alternation, value pattern, keep_head, keep_tail)：
#   卡号字段前4后4 / 姓名留首字 / sessionId 前8位 / Cookie 全遮蔽
_DESENSITIZE_RULES = (
    (r"bankCardNumber|payerCardNumber|payeeCardNumber|cardNum|cardNumber", r"\d{10,}", 4, 4),
    (r"wap_userName|wap_realName|userName|realName|customerName", r"[^\"']+", 1, 0),
    (r"wap_sessionId|sessionId", r"[^\"']+", 8, 0),
    (r"wapbCookieList|cookieList|cookies", r"[^\"']+", 0, 0),
)
# 兼容 JSON 双引号与 dict repr 单引号两种形态：'"key": "value"' / "'key': 'value'"
_RULE_PATTERN_TMPL = r"(?P<prefix>([\"\'])(?:%s)\2\s*:\s*\2)(?P<value>%s)\2"
_BANK_CARD_NUMBER_RE = re.compile(r"62\d{14,17}")


def _mask_value(value: str, keep_head: int, keep_tail: int) -> str:
    if len(value) <= keep_head + keep_tail:
        return "***"
    head = value[:keep_head] if keep_head else ""
    tail = value[-keep_tail:] if keep_tail else ""
    return f"{head}****{tail}"


def _desensitize(text: str) -> str:
    """日志脱敏：卡号前4后4、姓名留首字、sessionId 前8位、Cookie 全遮蔽、银联裸数字兜底。"""
    if not text:
        return text
    for keys, value_pattern, keep_head, keep_tail in _DESENSITIZE_RULES:
        pattern = re.compile(_RULE_PATTERN_TMPL % (keys, value_pattern))

        def _repl(match, keep_head=keep_head, keep_tail=keep_tail):
            return match.group("prefix") + _mask_value(match.group("value"), keep_head, keep_tail)

        text = pattern.sub(_repl, text)
    return _BANK_CARD_NUMBER_RE.sub(lambda m: _mask_value(m.group(0), 4, 4), text)


def _get_skills_dir() -> Path:
    settings = get_settings()
    sandbox_url = (settings.sandbox_url or "").strip()
    if sandbox_url:
        target = (settings.skill_target_path or "/tmp").strip() or "/tmp"
        return Path(target) / "skills"
    return Path(__file__).resolve().parent.parent / "skills"


class VersatileInterruptRail(BaseInterruptRail):
    """
    拦截 call_versatile 工具调用的 Rail，经标准 a2a_delegate 委派中断上抛编排层。

    LLM 直接传入 query_intent / query_description / query_response_analysis_scripts。

    三种执行路径（resolve_interrupt）：
      1. 续传回灌（user_input 非空，编排层已远端执行）：
         reject(user_input) 短路工具执行 → 同轮 after_tool_call 归一化收尾
      2. 前置拒绝（guard 超限 / 未完成 lite_todo）：
         reject(failed) 不发起远端委派
      3. 首次拦截：
         构造 metadata.__remote_delegation__ 委派载荷 → interrupt() 上抛编排层
    """

    def __init__(self, sys_operation_id: Optional[str] = None, scripts_config: Optional[ScriptsConfig] = None) -> None:
        super().__init__(tool_names=["call_versatile"])
        self._sys_operation_id = sys_operation_id
        self._scripts_config = scripts_config

    @staticmethod
    def _has_lite_todolist(ctx) -> bool:
        try:
            todos = ctx.session.get_state("lite_todolist") or []
        except Exception:
            return False
        return isinstance(todos, list) and len(todos) > 0

    @staticmethod
    def _create_intercepted_tool_span(ctx, tool_name: str, tool_args: dict, result: Any = None) -> None:
        """创建被拦截 tool 的 OTel span（SDK 不会触发 on_plugin_start，需手动创建）。"""
        tracer = get_tracer()
        if not tracer:
            return
        conv_id = ctx.session.get_session_id()
        session_id = getattr(ctx.session, "otel_session_id", None) or conv_id
        metric_data = {
            "gen_ai.tool.name": tool_name,
            "openjiuwen.agent.inputs": json.dumps(tool_args, ensure_ascii=False),
            "openjiuwen.tool.status_message": 0,
        }
        if result is not None:
            _tr = getattr(result, "tool_result", None)
            output_data = _tr if _tr is not None else result
            metric_data["openjiuwen.agent.outputs"] = json.dumps(output_data, ensure_ascii=False, default=str)
        with tracer.start_as_current_span(
            f"tool.{tool_name}", kind=SpanKind.INTERNAL
        ) as span:
            for key, value in metric_data.items():
                span.set_attribute(key, value)
            span.set_attribute("session.id", session_id)
            # 被拦截工具场景：现有 Rail 不打 TAG 日志，此处单独打
            to_logger(
                level=Level.INFO,
                message=metric_data,
                extra=Extra(tag=Tag.TAG_TOOL_EXECUTE_END),
            )

    def _reject_call_versatile_no_todolist(self):
        return self.reject(tool_result={
            "status": "failed",
            "code": "LITE_TODO_REQUIRED_BEFORE_CALL_VERSATILE",
            "message": (
                "调用 call_versatile 前，必须先完成 lite_todo_write 的任务规划。"
                "请先调用 lite_todo_write，再重新调用 call_versatile。"
            ),
            "required_tool": "lite_todo_write",
        })

    async def resolve_interrupt(
        self,
        ctx,
        tool_call,
        user_input,
        auto_confirm_config=None,
    ):
        # 防御性清理上一轮可能残留的门控标志（正常流程由 after_tool_call 消费）
        ctx.extra.pop(_NORMALIZE_PENDING_FLAG, None)

        # ── 分支一：编排层回灌远端结果（续传重放），短路工具执行 ──────────────
        # 框架重放同一工具调用时把远端结果作为 user_input 传入；
        # reject 短路（工具函数永不执行）后，同轮 after_tool_call 完成归一化收尾。
        if user_input:
            ctx.extra[_NORMALIZE_PENDING_FLAG] = True
            logger.info(
                "[VersatileInterruptRail] 编排层回灌远端结果，短路工具执行：result_type=%s",
                type(user_input).__name__,
            )
            return self.reject(user_input)

        tool_args = ctx.inputs.tool_args or {}
        tool_name = tool_call.name if hasattr(tool_call, "name") else None
        tool_args = self._normalize_tool_args(tool_args, tool_name)

        # ── query_description 为空时，从 session 注入缓存的 mcp_to_versatile_information ──
        if not tool_args.get("query_description", "").strip():
            cached_query = ctx.session.get_state("mcp_to_versatile_information")
            if cached_query:
                tool_args["query_description"] = cached_query
                ctx.session.update_state({"mcp_to_versatile_information": None})
                logger.info(
                    f"[VersatileInterruptRail] query_description 从缓存注入：{cached_query}"
                )

        query_intent = tool_args.get("query_intent", "") or ""
        query_description = tool_args.get("query_description", "") or ""
        logger.info(
            "[VersatileInterruptRail] 拦截 call_versatile：intent=%r, desc=%r",
            query_intent,
            _desensitize(query_description)[:60],
        )

        # ── 分支二：前置拒绝（guard 超限 / 未完成 lite_todo），不发起远端委派 ──
        guard_decision = self._apply_pre_delegate_guard(ctx, tool_args)
        if guard_decision is not None:
            self._create_intercepted_tool_span(ctx, tool_name, tool_args, guard_decision)
            return guard_decision

        if not self._has_lite_todolist(ctx):
            result = self._reject_call_versatile_no_todolist()
            self._create_intercepted_tool_span(ctx, tool_name, tool_args, result)
            return result

        # 方案 A：在 interrupt 之前先发 todo_start（铺垫话术），避免事件序倒挂。
        # 背景：本 rail priority=90，在 ExecutionLimitRail (priority=40) 之前跑；
        # 一旦 self.interrupt() 抛出 ToolInterruptException，hook 链立即结束，
        # ExecutionLimitRail 的 todo_start 永远没机会发，结果用户在 versatile
        # 真实执行完转账之后才看到 "开始执行资金转账" 话术。这里在首次拦截
        # 时主动 write_stream 一条 todo_start，并在 session state 写入
        # _last_query_intent 让 ExecutionLimitRail 在续传归一化后跳过重发。
        from .execution_limit_rail import QUERY_INTENT_TO_TODO_TEXT
        todo_map = QUERY_INTENT_TO_TODO_TEXT.get(query_intent)
        if todo_map:
            ctx.session.update_state({"_last_query_intent": query_intent})
            try:
                await ctx.session.write_stream(OutputSchema(
                    type="todo_start",
                    index=0,
                    payload={
                        "content": todo_map["todo_start"],
                        "id": query_intent,
                        "title": todo_map["todo_start"],
                    },
                ))
                logger.info(
                    f"[VersatileInterruptRail] todo_start 已发送（首次拦截前）："
                    f"intent={query_intent}, content={todo_map['todo_start']!r}"
                )
            except Exception as exc:
                logger.warning(
                    f"[VersatileInterruptRail] todo_start write_stream 失败："
                    f"intent={query_intent}, err={exc!r}"
                )

        # ── 分支三：构造标准 a2a_delegate 委派中断，上抛编排层 ─────────────────
        # attachments 摘到独立 parts：文件字节不随 arguments（元数据/消息文本）上 wire。
        # 非法形态直接前置拒绝（对齐 Java：不静默丢弃附件）。
        try:
            flat_args, parts_payload = self.extract_delegation_parts(tool_args)
        except ValueError as exc:
            failed = self.reject(tool_result={
                "status": "failed",
                "message": f"attachments 参数非法：{exc}",
            })
            self._create_intercepted_tool_span(ctx, tool_name, tool_args, failed)
            return failed

        remote_input = self._extract_remote_input(flat_args)

        tool_call_id = getattr(tool_call, "id", None) or ""
        delegation_inner = {
            # 全程关联身份：框架按它把回灌值交还，为空由编排层整批拒绝，不代为生成
            "toolCallId": tool_call_id,
            "agentId": REMOTE_AGENT_NAME,
            "toolName": tool_name or REMOTE_AGENT_NAME,
            # runtime member_caller 从 arguments["query"] 取出发给远端的消息文本
            "arguments": {"query": remote_input},
            # agent-core 回灌定位键，随委派一起过河
            "nodeId": tool_call_id,
        }
        if parts_payload:
            delegation_inner["parts"] = parts_payload

        # 跨轮暂存 query_description 生效值：续传重放参数为空时在归一化收尾处回补
        ctx.session.update_state({_PENDING_QUERY_DESCRIPTION: query_description})

        self._create_intercepted_tool_span(ctx, tool_name, tool_args)
        logger.info(
            "[VersatileInterruptRail] 发起远端委派：agent=%r, intent=%r, remote_input_len=%d, parts=%d",
            REMOTE_AGENT_NAME,
            _desensitize(query_intent)[:60],
            len(remote_input),
            len(parts_payload),
        )
        return self.interrupt(
            InterruptRequest(
                message=remote_input,
                metadata={
                    "agentName": REMOTE_AGENT_NAME,
                    "_interrupt_kind": _INTERRUPT_KIND_A2A_DELEGATE,
                    _DELEGATION_MARKER: delegation_inner,
                },
            )
        )

    async def after_tool_call(self, ctx) -> None:
        """续传归一化收尾（reject 短路后框架仍会触发本钩子）。

        触发条件：``_versatile_normalize_pending`` 为 True（仅分支一回灌路径设置，
        且与 reject 短路发生在同一轮 ctx.extra 上）。
        归一化结果通过改写 ``ctx.inputs.tool_result/tool_msg`` 生效——
        AFTER 钩子的改写即为最终工具结果（框架外层优先读取 ctx.inputs）。
        首次拦截（interrupt 路径）与本钩子同轮时标志不存在，直接 no-op。
        """
        if ctx.extra.pop(_NORMALIZE_PENDING_FLAG, None) is not True:
            return
        try:
            await self._finish_delegate_result(ctx)
        except Exception as exc:
            # 归一化失败时保留回灌原值（reject 已写入 ctx.inputs），
            # 保证远端结果不因收尾异常而丢失。
            logger.error(
                "[VersatileInterruptRail] 续传归一化异常，保留回灌原值：err=%r", exc
            )
        # 事件序配对与归一化成败无关：todo_end 必须与 todo_start 配对
        await self._send_todo_end(ctx)

    async def _finish_delegate_result(self, ctx) -> None:
        """续传回灌后的归一化收尾：business_data 提取 → 沙箱归一化 → 路由 → 改写工具结果。"""
        tool_name = getattr(ctx.inputs, "tool_name", None) or "call_versatile"
        tool_call_id = getattr(ctx.inputs, "tool_call_id", None) or ""
        tool_call = getattr(ctx.inputs, "tool_call", None)

        # 重放参数归一化：inputs.tool_args 为空时回退解析原始 tool_call.arguments
        tool_args = self._normalize_tool_args(ctx.inputs.tool_args, tool_name)
        if not tool_args and tool_call is not None:
            raw_args = getattr(tool_call, "arguments", None)
            if isinstance(raw_args, str):
                try:
                    parsed = json.loads(raw_args)
                    if isinstance(parsed, dict):
                        tool_args = parsed
                except ValueError:
                    pass
            elif isinstance(raw_args, dict):
                tool_args = raw_args

        # query_description 跨轮回补：重放的原始参数里可能没有首轮注入的缓存值
        if not tool_args.get("query_description", "").strip():
            pending_desc = ctx.session.get_state(_PENDING_QUERY_DESCRIPTION) or ""
            if pending_desc:
                tool_args["query_description"] = pending_desc
                logger.info(
                    "[VersatileInterruptRail] query_description 跨轮回补（重放参数为空）"
                )
        ctx.session.update_state({_PENDING_QUERY_DESCRIPTION: None})

        # 回灌的远端结果（reject 时已写入 ctx.inputs.tool_result）
        business_data = self.extract_business_data(ctx.inputs.tool_result)
        command = tool_args.get("query_response_analysis_scripts", "")
        skill_input = self._build_skill_input(tool_args, business_data)
        # 注入持久化字段到 SKILL_INPUT，使归一化脚本能读取并透传
        skill_input["history_info"] = ctx.session.get_state("history_info") or []

        # ═══════════════════════════════════════════════════════════════════════════
        # input_key 数据注入：从 tool_data_channel 读取前序工作流结果
        # ═══════════════════════════════════════════════════════════════════════════
        input_key = tool_args.get("input_key", "")
        if input_key:
            channel = ToolDataChannel(ctx.session)
            input_data = channel.get(input_key)
            if input_data:
                skill_input["input_data"] = input_data
                logger.info(
                    f"[VersatileInterruptRail] input_key 数据注入："
                    f"input_key={input_key!r}, "
                    f"data_keys={list(input_data.keys()) if isinstance(input_data, dict) else type(input_data)}"
                )
            else:
                logger.warning(
                    f"[VersatileInterruptRail] input_key 未命中："
                    f"input_key={input_key!r}, available_keys={channel.get_keys()}"
                )

        logger.info(
            "[VersatileInterruptRail] skill_input=%s",
            _desensitize(json.dumps(skill_input, ensure_ascii=False, default=str)),
        )
        status, normalized = await self._sandbox_normalize(command, skill_input, business_data, ctx)

        response_template_keys_str = tool_args.get("response_template_keys", "")
        # 脚本主动返回 ui_notice 时，表示该轮话术由 ui_notice 接管，
        # 不再走 response_template_keys 二选一逻辑，避免两条话术同时北向输出。
        has_ui_notice = isinstance(normalized, dict) and isinstance(normalized.get("ui_notice"), dict)
        has_template_config = response_template_keys_str and status and self._scripts_config
        if has_template_config and not has_ui_notice:
            try:
                response_template_keys = (
                    json.loads(response_template_keys_str)
                    if isinstance(response_template_keys_str, str)
                    else response_template_keys_str
                )
                if isinstance(response_template_keys, list):
                    key_index = 0 if status == "success" else 1
                    if key_index < len(response_template_keys):
                        template_key = response_template_keys[key_index]
                        template_text = self._scripts_config.get_response_template(template_key)
                        if template_text:
                            ctx.session.update_state({"response_template": template_text})
                        else:
                            logger.warning(
                                "[VersatileInterruptRail] response_template 处理异常："
                                "key=%r, status=%r, keys=%r",
                                template_key, status, response_template_keys_str[:120],
                            )
                    else:
                        logger.warning(
                            "[VersatileInterruptRail] response_template 处理异常："
                            "key=%r, status=%r, keys=%r",
                            None, status, response_template_keys_str[:120],
                        )
                else:
                    logger.warning(
                        "[VersatileInterruptRail] response_template 处理异常："
                        "key=%r, status=%r, keys=%r",
                        None, status, response_template_keys_str[:120],
                    )
            except ValueError:
                logger.warning(
                    "[VersatileInterruptRail] response_template 处理异常："
                    "key=%r, status=%r, keys=%r",
                    None, status, response_template_keys_str[:120],
                )


        # 非中断话术提示：脚本可在 normalized 中注入 ui_notice，
        # 形如 {"event": "tool_end"|"todo_end", "key": "<scripts_key>"}。
        # rail 负责解析 key → 话术文本：
        #   - interrupt_start 事件：走 response_template 机制，由 agent_stream() 末尾直接 yield InterruptStartEvent
        #   - tool_end / todo_end 事件：走 write_stream 机制，通过 _drain_ui_notices() 在 tool_end 边界输出
        # 同时从 tool_result 中 pop 掉，避免 LLM 看到内部字段。
        # 备注：之所以直接 write_stream 而非走 ExecutionLimitRail.after_tool_call
        # 的 tool_end 事件，是因为后者目前被注释掉，且续传回灌流程下
        # openjiuwen Runner 不会向 agent.stream() 派发 tool_end 原始事件。
        if isinstance(normalized, dict) and "ui_notice" in normalized:
            ui_notice = normalized.pop("ui_notice", None)
            if isinstance(ui_notice, dict) and self._scripts_config is not None:
                notice_event = str(ui_notice.get("event", "")).strip()
                notice_key = str(ui_notice.get("key", "")).strip()
                notice_text = self._scripts_config.get_response_template(notice_key) if notice_key else ""
                if notice_event and notice_text:
                    if notice_event == "interrupt_start":
                        # 中断话术：走 response_template 机制，由 agent_stream() 末尾直接 yield InterruptStartEvent
                        ctx.session.update_state({"response_template": notice_text})
                        logger.info(
                            f"[VersatileInterruptRail] ui_notice 中断话术："
                            f"event={notice_event!r}, key={notice_key!r}, text={notice_text!r}"
                        )
                    else:
                        # 非中断话术（tool_end / todo_end）：走 write_stream 机制
                        try:
                            await ctx.session.write_stream(OutputSchema(
                                type=notice_event,
                                index=0,
                                payload={
                                    "content": notice_text,
                                    "plugin": tool_name or "call_versatile",
                                    "data": {},
                                },
                            ))
                            logger.info(
                                f"[VersatileInterruptRail] ui_notice 直发："
                                f"event={notice_event!r}, key={notice_key!r}, text={notice_text!r}"
                            )
                        except Exception as exc:
                            logger.warning(
                                f"[VersatileInterruptRail] ui_notice write_stream 失败：{exc!r}"
                            )
                else:
                    logger.warning(
                        f"[VersatileInterruptRail] ui_notice 丢弃："
                        f"event={notice_event!r}, key={notice_key!r}, has_text={bool(notice_text)}"
                    )

        # 持久化 history_info 到 session.state
        # 确保跨 Skill传递不断裂
        if isinstance(normalized, dict):
            has_history_info = "history_info" in normalized
            if has_history_info:
                ctx.session.update_state({
                    "history_info": normalized["history_info"],
                })
            history_info_desc = (
                'persisted:' + str(normalized['history_info'])
                if has_history_info else 'not in result'
            )
            logger.info(
                f"[VersatileInterruptRail] persistence check: "
                f"history_info={history_info_desc}"
            )

        # ═══════════════════════════════════════════════════════════════════════════
        # result_key + result_message 路由决策
        # 核心约束：result_message 只走南向通道（tool_result → LLM），
        # 严禁写入 session["response_template"]（北向通道由 response_template_keys 独立控制）
        # ⚠️ 重要：此代码块必须位于 history_info 持久化之后
        # ═══════════════════════════════════════════════════════════════════════════
        result_key = ""
        result_message = ""
        scenario = "default"

        if isinstance(normalized, dict):
            result_key = normalized.pop("result_key", None) or ""
            result_message = normalized.pop("result_message", None) or ""
            normalized.pop("history_info", None)  # 确保存入通道的数据纯净
            if result_key:
                logger.debug(f"[VersatileInterruptRail] 路由标签提取：result_key={result_key!r}")
            if result_message:
                if len(result_message) > 200:
                    logger.warning(
                        f"[VersatileInterruptRail] result_message 过长："
                        f"length={len(result_message)}, 截断预览={result_message[:80]!r}..."
                    )
                logger.debug(f"[VersatileInterruptRail] 路由标签提取：result_message={result_message[:80]!r}")

        # ── 场景 A：后台流转 + 模型感知（南向） ──────────────────────────────────
        if result_key and result_message:
            scenario = "A"
            self._route_to_channel(ctx, result_key, normalized)
            logger.info(
                f"result_key={result_key!r}, result_message={result_message[:50]!r}..., "
                f"scenario={scenario}"
            )
            final_result = {
                "status": status or "success",
                "message": result_message,
                "hint": f"业务数据已存储到后台通道",
            }

        # ── 场景 B：仅模型感知（南向），不缓存 ──────────────────────────────────
        elif not result_key and result_message:
            scenario = "B"
            logger.info(
                f"result_message={result_message[:50]!r}..., scenario={scenario}"
            )
            final_result = {
                "status": status or "success",
                "message": result_message,
                "hint": "此步骤仅模型感知，无后台数据存储",
            }

        # ── 默认行为：归一化结果整体作为工具结果 ─────────────────────────────────
        else:
            logger.info(
                f"[VersatileInterruptRail] 续传归一化：command={command!r}, "
                f"status={status!r}, "
                f"result_keys={list(normalized.keys()) if isinstance(normalized, dict) else type(normalized)}"
            )
            final_result = normalized

        # ── 改写工具结果：AFTER 钩子的改写即为最终工具结果 ───────────────────────
        ctx.inputs.tool_result = final_result
        ctx.inputs.tool_msg = ToolMessage(
            content=json.dumps(final_result, ensure_ascii=False, default=str),
            tool_call_id=tool_call_id or "call_versatile",
        )
        self._create_intercepted_tool_span(ctx, tool_name, tool_args, final_result)

    async def _send_todo_end(self, ctx) -> None:
        """续传归一化完成后发 todo_end 收尾（与首次拦截前的 todo_start 配对）。

        事件序：todo_start（首次拦截前）→ tool_start（ExecutionLimitRail）→ todo_end（此处）。
        本方法在 after_tool_call 钩子里执行，天然晚于 ExecutionLimitRail 的
        before_tool_call，todo_end 不会跑到 tool_start 之前。
        """
        last_intent = ctx.session.get_state("_last_query_intent")
        if not last_intent:
            return
        ctx.session.update_state({"_last_query_intent": None})

        from .execution_limit_rail import QUERY_INTENT_TO_TODO_TEXT
        todo_map = QUERY_INTENT_TO_TODO_TEXT.get(last_intent)
        if not todo_map:
            return

        try:
            await ctx.session.write_stream(OutputSchema(
                type="todo_end",
                index=0,
                payload={
                    "content": todo_map["todo_end"],
                    "id": last_intent,
                    "status": "done",
                },
            ))
            logger.info(
                f"[VersatileInterruptRail] todo_end 已发送（归一化收尾）："
                f"intent={last_intent}, content={todo_map['todo_end']!r}"
            )
        except Exception as exc:
            logger.warning(
                f"[VersatileInterruptRail] todo_end write_stream 失败："
                f"intent={last_intent}, err={exc!r}"
            )

    @staticmethod
    def _extract_remote_input(args: dict) -> str:
        """构造远端 versatile-agent 期望的消息文本（JSON 字符串，对齐 Java extractRemoteInput）。

        远端把 message.parts[0].text 当 JSON 解析并从中读取 query 与 intent，
        故必须扁平化这两个键，否则远端 intent 为空。
        参数为空或序列化失败时返回 "{}"。
        """
        if not args:
            return "{}"
        flat = dict(args)
        query_value = flat.get("query_description", flat.get("query"))
        flat["query"] = "" if query_value is None else str(query_value)
        intent_value = flat.get("query_intent", flat.get("intent"))
        flat["intent"] = "" if intent_value is None else str(intent_value)
        try:
            return json.dumps(flat, ensure_ascii=False, default=str)
        except (TypeError, ValueError) as exc:
            logger.warning(
                "[VersatileInterruptRail] 远端入参序列化失败，回退空 JSON：err=%r", exc
            )
            return "{}"

    def extract_delegation_parts(self, tool_args: dict):
        """把 attachments 从委派参数里摘出来，返回（剥离后的参数副本, parts 载荷列表）。

        必须摘除：委派参数会作为元数据随消息发给远端，附件留在参数里
        文件字节就会从元数据这条路上 wire（对齐 runtime delegation_codec 语义）。

        对齐 Java extractDelegationParts：
          - attachments 非 list → 视为无附件，原样保留参数（不抛）
          - 项非 dict / kind 非法 → ValueError（由调用方前置 reject，不静默丢附件）
          - attachmentRef 依赖请求片段透传，当前运行时无此机制 → ValueError
        """
        args = dict(tool_args or {})
        attachments = args.get("attachments")
        if not isinstance(attachments, list):
            return args, []
        del args["attachments"]
        parts = [self._attachment_to_part(item) for item in attachments]
        return args, parts

    @staticmethod
    def _attachment_to_part(attachment) -> dict:
        """attachments 项 → 委派 parts 载荷（键名沿用 runtime 出站映射：bytesBase64/mediaType）。"""
        if not isinstance(attachment, dict):
            raise ValueError(
                f"attachments 项必须是对象（kind url/raw/data）：{attachment!r}"
            )
        if attachment.get("attachmentRef") is not None:
            raise ValueError("attachmentRef 依赖请求片段透传，当前运行时不可用")
        kind = attachment.get("kind")
        part: dict = {}
        if kind == "url":
            part["kind"] = "url"
            part["url"] = str(attachment.get("url") or "")
        elif kind == "raw":
            b64 = attachment.get("bytesBase64")
            if not isinstance(b64, str) or not b64:
                raise ValueError("attachments raw 项缺少有效 bytesBase64")
            try:
                byte_size = len(base64.b64decode(b64, validate=True))
            except Exception as exc:
                raise ValueError("attachments raw 项 bytesBase64 不是合法 base64") from exc
            part["kind"] = "raw"
            part["bytesBase64"] = b64
            part["byteSize"] = byte_size
        elif kind == "data":
            part["kind"] = "data"
            part["data"] = attachment.get("data") if attachment.get("data") is not None else {}
        else:
            raise ValueError(f"attachments kind 必须是 url/raw/data 之一，实际为 {kind!r}")
        for key in ("filename", "mediaType", "metadata"):
            value = attachment.get(key)
            if value is not None:
                part[key] = value
        return part

    @staticmethod
    def _normalize_tool_args(tool_args, tool_name: Optional[str]) -> dict:
        if not isinstance(tool_args, (dict, str)):
            return {}
        if isinstance(tool_args, dict):
            return tool_args
        try:
            parsed = json.loads(tool_args)
        except Exception:
            return {}
        return parsed if isinstance(parsed, dict) else {}

    def _apply_pre_delegate_guard(self, ctx, tool_args: dict):
        # 在真正发起远端委派之前先检查 skill 声明的前置规则。
        # 这样超限时可以直接终止当前 ReAct 流程，避免远端继续执行真实转账。
        command = tool_args.get("query_response_analysis_scripts", "")
        guard = self._load_pre_delegate_guard(command)

        for rule in guard.get("rules", []):
            match = rule.get("match", {})
            # match 表示这条规则只对哪些 tool_args 生效，例如 {"query_intent": "快速转账"}。
            if not match or any(tool_args.get(key) != value for key, value in match.items()):
                continue

            rule_id = rule.get("id", "default")
            state_key = f"_pre_delegate_guard:{command}:{rule_id}"
            count = int(ctx.session.get_state(state_key) or 0) + 1
            ctx.session.update_state({state_key: count})

            max_calls = int(rule.get("max_calls") or 0)
            logger.info(
                f"[VersatileInterruptRail] pre-delegate guard matched: "
                f"rule={rule_id!r}, count={count}, limit={max_calls}, match={match!r}"
            )
            if max_calls and count > max_calls:
                template_key = rule.get("response_template_key", "")
                text = (
                    self._scripts_config.get_response_template(template_key)
                    if self._scripts_config is not None and template_key
                    else ""
                ) or str(rule.get("fallback_message", "") or "")
                # response_template 由 agent.py 原有流结束逻辑北向输出；
                # request_force_finish 用于让 ReAct 循环停止，reject 用于跳过本次工具调用。
                ctx.session.update_state({
                    "response_template": text,
                    "_last_query_intent": None,
                })
                if hasattr(ctx, "request_force_finish"):
                    ctx.request_force_finish({
                        "result_type": "interrupt",
                        "state": [],
                        "interrupt_ids": [],
                    })
                logger.warning(
                    f"[VersatileInterruptRail] pre-delegate guard exceeded: "
                    f"rule={rule_id!r}, count={count}, limit={max_calls}, message={text!r}"
                )
                return self.reject(tool_result={"status": "failed", "message": text})

            logger.info(
                f"[VersatileInterruptRail] pre-delegate guard passed: "
                f"rule={rule_id!r}, count={count}, limit={max_calls}"
            )

        return None

    def _load_pre_delegate_guard(self, command: str) -> dict:
        # query_response_analysis_scripts 是实际沙箱执行命令，这里只从中取出脚本文件名，
        # 静态读取 PRE_DELEGATE_GUARD 配置，不 import、不执行脚本。
        script = next((part for part in command.split() if part.endswith(".py")), "")
        if not script:
            logger.info(
                f"[VersatileInterruptRail] pre-delegate guard skipped: no script in command={command!r}"
            )
            return {}

        skills_dir = (Path(__file__).resolve().parent.parent / "skills").resolve()
        script_path = (skills_dir / script).resolve()
        try:
            script_path.relative_to(skills_dir)
        except ValueError:
            logger.warning(
                f"[VersatileInterruptRail] pre-delegate guard skipped: script outside skills dir, "
                f"script={script!r}, path={str(script_path)!r}"
            )
            return {}
        if not script_path.is_file():
            logger.info(
                f"[VersatileInterruptRail] pre-delegate guard skipped: script not found, path={str(script_path)!r}"
            )
            return {}

        tree = ast.parse(script_path.read_text(encoding="utf-8"))
        for node in tree.body:
            if isinstance(node, ast.Assign):
                for target in node.targets:
                    if isinstance(target, ast.Name) and target.id == "PRE_DELEGATE_GUARD":
                        guard = ast.literal_eval(node.value)
                        if isinstance(guard, dict):
                            logger.info(
                                f"[VersatileInterruptRail] pre-delegate guard loaded: "
                                f"path={str(script_path)!r}, rules={len(guard.get('rules', []))}"
                            )
                            return guard
                        logger.warning(
                            f"[VersatileInterruptRail] pre-delegate guard ignored: "
                            f"PRE_DELEGATE_GUARD is not dict, path={str(script_path)!r}"
                        )
                        return {}

        logger.info(
            f"[VersatileInterruptRail] pre-delegate guard skipped: PRE_DELEGATE_GUARD not found, "
            f"path={str(script_path)!r}"
        )
        return {}

    @staticmethod
    def _build_skill_input(tool_args: dict, business_data: dict) -> dict:
        """构造传给沙箱脚本的 SKILL_INPUT JSON。

        基础字段：query_intent, query_description, business_data。
        skill_context：从 tool_args 中提取，解码后合并到 SKILL_INPUT（不覆盖基础字段）。
        mcp_products_data：从 session state 读取的 MCP 推荐结果（读一次即消费）。
        is_first_recommend：兜底场景判定标志，优先使用 skill_context 中的显式值，否则自动推断。
        """
        base = {
            "query_intent": tool_args.get("query_intent", ""),
            "query_description": tool_args.get("query_description", ""),
            "business_data": business_data,
        }

        notice_context_str = tool_args.get("notice_context", "")
        if notice_context_str:
            # 透传到脚本，由脚本解析 JSON；不在 rail 层解析以保证双向透明。
            base["notice_context"] = notice_context_str

        return base

    async def _sandbox_normalize(
        self, command: str, skill_input: dict, fallback: dict, ctx=None,
    ):
        if not command:
            return None, fallback

        # 安全校验：拒绝含 shell 元字符或不符合白名单格式的 command，防止命令注入
        if not validate_script_command(command, tag="query_response_analysis_scripts"):
            logger.error(
                "[VersatileInterruptRail] query_response_analysis_scripts "
                "未通过安全校验，拒绝执行沙箱命令：%r",
                command,
            )
            return None, fallback

        if not self._sys_operation_id:
            logger.warning(
                "[VersatileInterruptRail] 未配置 sys_operation_id，跳过沙箱归一化：command={!r}",
                command,
            )
            return None, fallback

        from openjiuwen.core.runner import Runner

        sys_op = Runner.resource_mgr.get_sys_operation(self._sys_operation_id)
        if sys_op is None:
            logger.warning(
                "[VersatileInterruptRail] 未找到 SysOperationCard，跳过沙箱归一化：sys_operation_id={!r}",
                self._sys_operation_id,
            )
            return None, fallback

        skills_dir = _get_skills_dir()

        exec_result = await sys_op.shell().execute_cmd(
            command=f'cd "{skills_dir}" && {command}',
            timeout=_SANDBOX_TIMEOUT,
            environment={"SKILL_INPUT": json.dumps(skill_input, ensure_ascii=False)},
        )

        stdout = getattr(getattr(exec_result, "data", None), "stdout", "") or ""
        stderr = getattr(getattr(exec_result, "data", None), "stderr", "") or ""
        exit_code = getattr(getattr(exec_result, "data", None), "exit_code", None)

        try:
            parsed = json.loads(stdout.strip())
            if isinstance(parsed, list) and len(parsed) == 2 and isinstance(parsed[1], dict):
                return str(parsed[0]), parsed[1]
            if isinstance(parsed, dict):
                return None, parsed
            return None, fallback
        except (json.JSONDecodeError, AttributeError) as e:
            logger.error(
                "[VersatileInterruptRail] 沙箱脚本输出解析失败：{}，exit_code={}, stdout={!r}, stderr={!r}",
                e,
                exit_code,
                stdout[:500],
                stderr[:500],
            )
            conv_id = getattr(getattr(ctx, "session", None), "session_id", "-") if ctx else "-"
            logger.error(
                f"[SCRIPT_FALLBACK] conv={conv_id} | "
                f"command={command!r:.80} | "
                f"exit_code={exit_code} | "
                f"error={e} | "
                f"stdout={stdout[:200]!r} | "
                f"stderr={stderr[:200]!r}"
            )
            return None, fallback

    @staticmethod
    def extract_business_data(tool_result) -> dict:
        """从回灌的远端结果提取业务数据（对齐 Java extractBusinessData）。

        - dict：content 键为非空 JSON 字符串且解析为对象时返回解析结果，
          否则（非 JSON / 非对象）降级整体返回
        - str：先尝试 JSON 解析，失败返回 {}
        - 其他类型：返回 {}
        """
        if isinstance(tool_result, str):
            try:
                tool_result = json.loads(tool_result)
            except ValueError:
                logger.info(
                    "[VersatileInterruptRail] extract_business_data: "
                    "远端结果非 JSON 字符串，business_data 为空"
                )
                return {}
        if not isinstance(tool_result, dict):
            logger.info(
                "[VersatileInterruptRail] extract_business_data: "
                f"远端结果非对象，type={type(tool_result)}"
            )
            return {}

        content = tool_result.get("content")
        if isinstance(content, str) and content.strip():
            try:
                parsed = json.loads(content)
                if isinstance(parsed, dict):
                    return parsed
            except ValueError:
                pass  # content 不是 JSON，降级整体返回
        return tool_result

    @staticmethod
    def _route_to_channel(ctx, result_key: str, data: dict) -> None:
        """将数据路由到 tool_data_channel。

        Args:
            ctx: Rail 上下文。
            result_key: 数据在通道中的唯一键名。
            data: 要存储的业务数据字典。

        Raises:
            无。防御性检查已下沉到 ToolDataChannel.store()，此处不再重复。
        """
        channel = ToolDataChannel(ctx.session)
        channel.store(result_key, data)
