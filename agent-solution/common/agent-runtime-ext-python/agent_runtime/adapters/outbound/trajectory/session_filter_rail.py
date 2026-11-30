# coding: utf-8

"""SessionFilteredRail：会话过滤委托 rail（DFX-001 批一）。

## 为什么是这个形态

两处引擎事实决定的：

1. **回调注册表是 Runner 级全局**，隔离粒度只有 `{agent_id}_` 事件名前缀
   （`openjiuwen/core/single_agent/agent_callback_manager.py` 的注册表前缀段）——
   无内建按请求/按会话过滤；
2. 共享 agent 实例上多请求并发时，无过滤的 rail 会被**所有请求**的事件
   无差别触发——重复上报 + 轨迹树断裂。

故按仓内 `ClientToolRail` 先例：每请求注册一条绑定本请求 conversation_id 的
委托 rail，仅会话匹配时才把回调委托给该请求私有的 `OtelRail` 实例
（OtelRail 不独立注册，调用顺序由本 rail 内部自控）。

## 它还做一件事：usage / finish_reason 补齐

引擎 `OtelAgentHandler` 对 llm span **不写 token 用量与 finish_reason**
（`tracer_otel/handler.py` 全文零写入）——version-scope 的 llm 属性族
（`gen_ai.usage.input_tokens/output_tokens`、finish_reason）靠本 rail 在
`after_model_call` 从 `ModelCallInputs.response` 提取写入当前 llm span。
**写不到就不写（不虚报）**。

span 获取通道：本 rail 持有私有的 OtelRail 实例，`OtelRail._llm_spans`
（`otel_rail.py` 的 `_llm_spans.append`）给出当前 llm TraceAgentSpan；OTel span 经
装配时注入的 handler 的 `_span_manager` 按 `invoke_id` 取出。

## 零抛出硬要求

本 rail 的每个回调实现全 catch——rail 回调抛异常将直接逸出执行链路
（故障隔离承诺的落地条件；引擎 `OtelAgentHandler` 每方法自带兜底，
30 处 except，见 `handler.py` 各回调方法）。
"""
from __future__ import annotations

import logging
import re
import time
from typing import Any, Optional

from openjiuwen.core.single_agent.rail.base import AgentRail

_logger = logging.getLogger(__name__)


class SessionFilteredRail(AgentRail):
    """会话过滤委托 rail：仅会话匹配时委托给私有 OtelRail。

    构造参数：
      conversation_id: 本请求的会话标识（归属校验用；空=不启用轨迹）。
      otel_rail: 本请求私有的 OtelRail 实例（不独立注册）。
      span_accessor: 按 invoke_id 取 OTel span 的可调用（来自装配时的 handler）。
      tool_observer: 批二审计上报面（DFX-001 审计五类决策的不可逆工具一类），
        签名 `record_tool_call(conversation_id=?, task_id=?, tool_name=?, args_summary=?,
        elapsed_ms=?, success=?, error=?)`；不注入则不上报（未启用批二时零行为）。
      task_id: 本请求的任务标识（ServeRequest metadata 的关联事实）——审计的
        轮次归属判据：同会话多 Task 并发在途时，按会话反查「最近开轮」会把
        较早开轮 Task 的工具调用错记到较晚开轮 Task 名下（复核轮实证）。
    """

    #: 与 OtelRail 原生一致（最低）——中断类业务 rail 先于它执行。
    priority: int = 0

    def __init__(self, conversation_id: str, otel_rail: Any, span_accessor: Any = None,
                 tool_observer: Any = None, task_id: str = "") -> None:
        self._conversation_id = conversation_id
        self._otel_rail = otel_rail
        self._span_accessor = span_accessor
        self._tool_observer = tool_observer
        self._task_id = task_id
        # 工具调用起始时刻（call_id → monotonic）——after/exception 结算耗时。
        # 引擎为并行工具调用各建隔离 tool_ctx（ability_manager.py:655-669），
        # extra 字典在并行调用间共享，不能拿它当计时表；本表按 call_id 键控。
        self._tool_starts: dict[str, float] = {}

    # ── 归属校验（ClientToolRail 同款三态的超集——全等 + 派生子会话）──
    def _belongs(self, ctx: Any) -> bool:
        session = getattr(ctx, "session", None)
        if session is None:
            return False
        getter = getattr(session, "get_session_id", None)
        sid = getter() if callable(getter) else getattr(session, "session_id", None)
        if not sid:
            return False
        if sid == self._conversation_id:
            return True
        return bool(re.fullmatch(re.escape(self._conversation_id) + r"_[0-9]+", str(sid)))

    # ── 五个钩子（OtelRail 的方法面）──
    async def before_invoke(self, ctx) -> None:
        try:
            if self._belongs(ctx):
                await self._otel_rail.before_invoke(ctx)
                self._write_business_trace_id(ctx)
        except Exception:  # noqa: BLE001
            _logger.warning("轨迹 rail before_invoke 失败（忽略）", exc_info=True)

    def _write_business_trace_id(self, ctx) -> None:
        """把引擎会话级业务 trace_id 回写到 http 根 span（`openjiuwen.trace.id`）。

        version-scope：该标识与 OTel `trace_id` **相互独立、非投影关系**——
        OTel trace_id 由 SDK 生成承载 span 树，业务 trace_id 由引擎会话级 Tracer
        构造时生成（UUID），用于与既有业务追踪/日志关联。http 根 span 在入口层
        创建时引擎会话还不存在，只能在这里（chain 根创建后）经载体回写。
        读不到则缺省不冒充（不得拿 OTel hex traceId 顶替——两值会不一致）。
        """
        try:
            from opentelemetry import trace as ot_trace

            from agent_runtime.adapters.trajectory_context import get_carrier

            carrier = get_carrier()
            if carrier is None or carrier.otel_context is None:
                return
            session = getattr(ctx, "session", None)
            if session is None:
                return
            tracer = session.tracer()
            value = getattr(tracer, "_trace_id", "") or ""
            if not value:
                return
            root_span = ot_trace.get_current_span(carrier.otel_context)
            if root_span is None:
                return
            # **write-once**：`_belongs` 放行派生子会话（`<cid>_<n>`），而引擎每个
            # AgentSession 各自持有 Tracer/_trace_id——后到的子会话不得顶掉
            # 主会话已写入的标识（根 span 是这一条请求共享的）。
            existing = getattr(root_span, "attributes", None) or {}
            if existing.get("openjiuwen.trace.id"):
                return
            root_span.set_attribute("openjiuwen.trace.id", str(value))
        except Exception:  # noqa: BLE001  ——回写失败不影响轨迹本体
            _logger.warning("openjiuwen.trace.id 回写失败（缺省）", exc_info=True)

    async def after_invoke(self, ctx) -> None:
        try:
            if self._belongs(ctx):
                await self._otel_rail.after_invoke(ctx)
        except Exception:  # noqa: BLE001
            _logger.warning("轨迹 rail after_invoke 失败（忽略）", exc_info=True)

    async def before_model_call(self, ctx) -> None:
        try:
            if self._belongs(ctx):
                await self._otel_rail.before_model_call(ctx)
        except Exception:  # noqa: BLE001
            _logger.warning("轨迹 rail before_model_call 失败（忽略）", exc_info=True)

    async def after_model_call(self, ctx) -> None:
        try:
            if self._belongs(ctx):
                # 先补写 usage/finish_reason（OtelRail.after_model_call 会 pop 掉 llm span）
                self._backfill_usage(ctx)
                await self._otel_rail.after_model_call(ctx)
        except Exception:  # noqa: BLE001
            _logger.warning("轨迹 rail after_model_call 失败（忽略）", exc_info=True)

    async def on_model_exception(self, ctx) -> None:
        try:
            if self._belongs(ctx):
                await self._otel_rail.on_model_exception(ctx)
        except Exception:  # noqa: BLE001
            _logger.warning("轨迹 rail on_model_exception 失败（忽略）", exc_info=True)

    # ── 工具调用审计（批二：审计五类决策的不可逆工具一类）──
    async def before_tool_call(self, ctx) -> None:
        try:
            if self._belongs(ctx) and self._tool_observer is not None:
                key = self._tool_call_key(ctx)
                if key:
                    self._tool_starts[key] = time.monotonic()
        except Exception:  # noqa: BLE001
            _logger.warning("轨迹 rail before_tool_call 失败（忽略）", exc_info=True)

    async def after_tool_call(self, ctx) -> None:
        try:
            if self._belongs(ctx):
                self._record_tool(ctx, success=True, error="")
        except Exception:  # noqa: BLE001
            _logger.warning("轨迹 rail after_tool_call 失败（忽略）", exc_info=True)

    async def on_tool_exception(self, ctx) -> None:
        try:
            if self._belongs(ctx):
                exc = getattr(ctx, "exception", None)
                self._record_tool(ctx, success=False,
                                  error=f"{type(exc).__name__}: {exc}" if exc else "tool exception")
        except Exception:  # noqa: BLE001
            _logger.warning("轨迹 rail on_tool_exception 失败（忽略）", exc_info=True)

    def _tool_call_key(self, ctx) -> str:
        """工具调用的计时键：协议 call id 优先，缺省退对象标识。"""
        inputs = getattr(ctx, "inputs", None)
        tool_call = getattr(inputs, "tool_call", None)
        call_id = getattr(tool_call, "id", None) if tool_call is not None else None
        if call_id:
            return str(call_id)
        return f"obj:{id(tool_call)}" if tool_call is not None else ""

    def _record_tool(self, ctx, *, success: bool, error: str) -> None:
        """向审计收集器上报一次工具调用。

        **start 键弹出即去重**：引擎 `@rail` 装饰器异常路径只点 on_exception、
        正常路径只点 after（base.py:603 的 wrapper），但两侧都以「弹出不到
        start 键即不再上报」兜底——即使引擎某版本两个钩子都点，同一调用也
        只记一条。before 未记时（rail 中途绑定等）start 缺失，耗时如实报 0。
        """
        observer = self._tool_observer
        if observer is None:
            return
        key = self._tool_call_key(ctx)
        started = self._tool_starts.pop(key, None) if key else None
        if started is None:
            return
        elapsed_ms = int((time.monotonic() - started) * 1000)
        inputs = getattr(ctx, "inputs", None)
        observer(
            conversation_id=self._conversation_id,
            task_id=self._task_id,
            tool_name=str(getattr(inputs, "tool_name", "") or ""),
            args_summary=str(getattr(inputs, "tool_args", "") or ""),
            elapsed_ms=elapsed_ms,
            success=success,
            error=error,
        )

    # ── usage / finish_reason 补写 ──
    def _backfill_usage(self, ctx) -> None:
        """从响应对象提取 token 用量与 finish_reason，写入当前 llm span。

        **写不到就不写**——响应形态随模型客户端而变，取不到对应字段时跳过，
        绝不编值（version-scope「扩展用量维度以框架上报字段为限」同款纪律）。
        """
        try:
            response = getattr(getattr(ctx, "inputs", None), "response", None)
            if response is None or self._span_accessor is None:
                return
            usage = _extract_usage(response)
            finish_reason = _extract_finish_reason(response)
            if not usage and not finish_reason:
                return
            otel_span = self._current_llm_otel_span()
            if otel_span is None:
                return
            # **零值守卫（不虚报）**：部分客户端的流式 usage 只带 output_tokens、
            # 缺失侧被引擎补 0（Anthropic message_delta 形态）——照写会把
            # 「真实输入数千 token」报成 0。0 在用量语义上无信息量，按缺省跳过。
            if usage.get("input_tokens"):
                otel_span.set_attribute("gen_ai.usage.input_tokens", usage["input_tokens"])
            if usage.get("output_tokens"):
                otel_span.set_attribute("gen_ai.usage.output_tokens", usage["output_tokens"])
            if finish_reason:
                otel_span.set_attribute("openjiuwen.llm.finish_reason", finish_reason)
        except Exception:  # noqa: BLE001  ——补写失败不影响 llm span 本体
            return

    def _current_llm_otel_span(self) -> Optional[Any]:
        """经私有 OtelRail 的 llm 轨迹 span → handler 的 span manager 取 OTel span。"""
        spans = getattr(self._otel_rail, "_llm_spans", None)
        if not spans:
            return None
        invoke_id = getattr(spans[-1], "invoke_id", None)
        if not invoke_id:
            return None
        state = self._span_accessor(invoke_id)
        return getattr(state, "span", None) if state is not None else None


def _extract_usage(response: Any) -> dict:
    """从响应提取 token 用量。兼容对象属性与字典两种形态、新旧两套键名。

    引擎 0.1.16 的 `AssistantMessage` 把用量放在 `usage_metadata`
    （`UsageMetadata.input_tokens/output_tokens`），不是 `usage`——只认
    `usage` 时真实框架下补写恒空（黑盒 E2E 抓到，替身测试的形状词表掩住了它）。
    """
    usage = _dig(response, "usage")
    if usage is None:
        usage = _dig(response, "usage_metadata")
    if usage is None:
        return {}
    return {
        "input_tokens": _first_present(usage, ("input_tokens", "prompt_tokens")),
        "output_tokens": _first_present(usage, ("output_tokens", "completion_tokens")),
    }


def _extract_finish_reason(response: Any) -> str:
    """从响应提取 finish_reason（对象属性/字典/choices 嵌套三种形态）。

    引擎 `AssistantMessage.finish_reason` 的**缺省值是字面串 `"null"`**——
    它不是取值，原样写进 span 等于虚报，按缺省处理。
    """
    value = _dig(response, "finish_reason")
    if value and str(value) != "null":
        return str(value)
    choices = _dig(response, "choices")
    if isinstance(choices, (list, tuple)) and choices:
        inner = _dig(choices[0], "finish_reason")
        if inner:
            return str(inner)
    return ""


def _dig(obj: Any, key: str) -> Any:
    """对象属性或字典键取值；取不到返回 None。"""
    if isinstance(obj, dict):
        return obj.get(key)
    return getattr(obj, key, None)


def _first_present(obj: Any, keys: tuple) -> Any:
    for key in keys:
        value = _dig(obj, key)
        if value is not None:
            return value
    return None
