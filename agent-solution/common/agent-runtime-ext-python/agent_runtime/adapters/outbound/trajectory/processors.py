# coding: utf-8

"""SessionIdSpanProcessor：每个 span 注入 `session.id`（DFX-001 契约硬条款）。

version-scope DFX-001：每个 span 的 attributes 必须包含 `session.id`
（含全部工具 span 与子 Agent span，不得遗漏），取值在单一 Agent 的整条会话内一致。

## 会话标识来源

引擎的会话上下文是 **ContextVar**（`openjiuwen/core/session/__init__.py` 的
`_current_session` 与 `get_current_session()`）：rail 回调、回调框架的自动注入
（`core/runner/callback/framework.py` 的会话自动注入段）都在其上取值。OTel 的 span
on_start 同步触发于创建线程的上下文，协程链上 ContextVar 天然可读。

## http 根 span 的写入

`http.request` 根 span 在请求中间件里创建，那里引擎会话 ContextVar 还没有值
（会话是 handler 建的）——该 span 的 `session.id` 由中间件自写（conversation_id
从请求体解析可得），本 processor 对它读到空则跳过（不覆盖已写入的值）。

**承诺范围限 ReAct/DeepAgent 执行路径**（与 Java 批一同口径）：其它路径
（ControllerAgent/Workflow）无该 ContextVar 来源，span 缺 `session.id` 属已知边界。
"""
from __future__ import annotations

from opentelemetry.context import Context
from opentelemetry.sdk.trace import ReadableSpan, Span, SpanProcessor


class SessionIdSpanProcessor(SpanProcessor):
    """on_start 时把当前会话标识写进 span attributes（不覆盖已写入的值）。"""

    def on_start(self, span: Span, parent_context: "Context | None" = None) -> None:
        try:
            existing = getattr(span, "attributes", None) or {}
            if existing.get("session.id"):
                return
            session_id = _current_session_id()
            if session_id:
                span.set_attribute("session.id", session_id)
        except Exception:  # noqa: BLE001  ——轨迹采集失败绝不影响执行
            return

    def on_end(self, span: ReadableSpan) -> None:
        return


def _current_session_id() -> str:
    """从引擎会话 ContextVar 取会话标识；取不到返回空串。

    **会话标识是方法不是属性**：引擎内层会话 `core/session/internal/agent.py`
    的取值入口是 `session_id()` 方法；`client_tool_rail.py` 的绑定段记载过这个坑——
    把 bound method 直接 str 化写进 `session.id` 就是契约属性被垃圾值污染。
    """
    try:
        from openjiuwen.core.session import get_current_session

        session = get_current_session()
        if session is None:
            return ""
        value = getattr(session, "get_session_id", None)
        if callable(value):
            value = value()
        else:
            value = getattr(session, "session_id", "")
            if callable(value):  # 属性位也是方法的形态（内层会话）
                value = value()
        return str(value or "")
    except Exception:  # noqa: BLE001  ——引擎未安装/形态变化时静默降级为空
        return ""


class TurnIndexSpanProcessor(SpanProcessor):
    """chain span 启动时写入 `cascade.turn_index`（DFX-001 批二，version-scope 注3）。

    数据源是执行树开轮点写入的轮次序号（`trajectory_context.set_current_round`）；
    读不到（批二未启用/非执行链路上的 span）则不写该属性——**不虚报**。

    仅 chain span（`chain.*` 命名）携带轮次序号：轮次是「一次执行」的属性，
    llm/tool/出站 span 经父子关系挂在该轮 chain 下，不重复携带（与 Java 侧
    `TurnIndexSpanProcessor` 同口径）。

    **注册条件**：仅批一+批二同开时由装配层挂到自建 provider（两批独立启停，
    批二关闭时该 processor 不注册、属性缺省）。
    """

    def on_start(self, span: Span, parent_context: "Context | None" = None) -> None:
        try:
            name = getattr(span, "name", "") or ""
            if not name.startswith("chain."):
                return
            existing = getattr(span, "attributes", None) or {}
            if existing.get("cascade.turn_index") is not None:
                return
            from agent_runtime.adapters.trajectory_context import (  # noqa: PLC0415
                get_current_round,
            )

            round_seq = get_current_round()
            if round_seq > 0:
                span.set_attribute("cascade.turn_index", round_seq)
        except Exception:  # noqa: BLE001  ——轨迹采集失败绝不影响执行
            return

    def on_end(self, span: ReadableSpan) -> None:
        return
