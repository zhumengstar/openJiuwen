"""AG-UI 协议事件编码：SSE/AG-UI 呈现 run 全生命周期）。

把内部 Runtime `RunEventData` 流编码为 AG-UI 标准事件：SCREAMING_SNAKE_CASE
`type` + 扁平顶层字段，SSE 每事件一行 `data: {json}`。

规范依据（docs.ag-ui.com/concepts/events，Agent User Interaction Protocol）：
- 16 核心事件；RUN_STARTED 必为首事件，run 以 RUN_FINISHED（成功）或
  RUN_ERROR（失败）终态，终态之后不再有事件。
- 文本消息三段式：TEXT_MESSAGE_START {messageId, role} →
  TEXT_MESSAGE_CONTENT {messageId, delta} → TEXT_MESSAGE_END {messageId}。
- 工具调用生命周期：TOOL_CALL_START {toolCallId, toolCallName} →
  TOOL_CALL_ARGS {toolCallId, delta} → TOOL_CALL_END {toolCallId} →
  TOOL_CALL_RESULT {messageId, toolCallId, content, role:"tool"}。
- BaseEvent 公共字段 type/timestamp(ms)/rawEvent/metadata；metadata 开放键值，
  实现细节（mode/status/tool_calls）放 metadata，不侵入标准字段。
- 无法映射的内部事件 → CUSTOM {name, value}（协议扩展点）。
"""

from __future__ import annotations

import json
import time
import uuid
from collections import deque

from app.services.agent_runtime import RunEventData

# AG-UI 标准事件类型（EventType 字符串枚举）
RUN_STARTED = "RUN_STARTED"
RUN_FINISHED = "RUN_FINISHED"
RUN_ERROR = "RUN_ERROR"
TEXT_MESSAGE_START = "TEXT_MESSAGE_START"
TEXT_MESSAGE_CONTENT = "TEXT_MESSAGE_CONTENT"
TEXT_MESSAGE_END = "TEXT_MESSAGE_END"
TOOL_CALL_START = "TOOL_CALL_START"
TOOL_CALL_ARGS = "TOOL_CALL_ARGS"
TOOL_CALL_END = "TOOL_CALL_END"
TOOL_CALL_RESULT = "TOOL_CALL_RESULT"
CUSTOM = "CUSTOM"

AGUI_EVENT_TYPES = frozenset(
    {
        RUN_STARTED,
        RUN_FINISHED,
        RUN_ERROR,
        TEXT_MESSAGE_START,
        TEXT_MESSAGE_CONTENT,
        TEXT_MESSAGE_END,
        TOOL_CALL_START,
        TOOL_CALL_ARGS,
        TOOL_CALL_END,
        TOOL_CALL_RESULT,
        "STATE_SNAPSHOT",
        "STATE_DELTA",
        "MESSAGES_SNAPSHOT",
        "STEP_STARTED",
        "STEP_FINISHED",
        "RAW",
        CUSTOM,
    }
)


def _now_ms() -> int:
    return int(time.time() * 1000)


class AgUiEventEncoder:
    """内部 RunEventData → AG-UI wire 事件（dict）序列。

    维护文本消息三段式与工具调用生命周期的跨事件状态；`terminal` 标记
    RUN_FINISHED/RUN_ERROR 已发出（之后编码器不再产出事件）。
    """

    def __init__(self, *, thread_id: str, run_id: str) -> None:
        self._thread_id = thread_id
        self._run_id = run_id
        self._message_id = ""
        self._open_tools: dict[str, deque[str]] = {}  # 工具名 → 待配对 toolCallId 队列
        self.terminal = False

    def encode(self, event: RunEventData) -> list[dict]:
        if self.terminal:
            return []
        handlers = {
            "run_started": self._on_run_started,
            "text_delta": self._on_text_delta,
            "tool_call": self._on_tool_call,
            "tool_result": self._on_tool_result,
            "error": self._on_error,
            "run_finished": self._on_run_finished,
        }
        handler = handlers.get(event.type)
        if handler is None:
            # 协议扩展点：未映射内部事件走 CUSTOM，不丢失也不伪造标准语义
            return [
                {
                    "type": CUSTOM,
                    "name": event.type,
                    "value": event.data,
                    "timestamp": _now_ms(),
                }
            ]
        return handler(event.data or {})

    def _on_run_started(self, data: dict) -> list[dict]:
        mode = str(data.get("mode") or "")
        payload: dict = {"type": RUN_STARTED, "threadId": self._thread_id, "runId": self._run_id}
        if mode:
            payload["metadata"] = {"mode": mode}
        payload["timestamp"] = _now_ms()
        return [payload]

    def _on_text_delta(self, data: dict) -> list[dict]:
        text = str(data.get("text") or "")
        if not text:
            return []
        out: list[dict] = []
        if not self._message_id:
            self._message_id = f"msg-{uuid.uuid4().hex[:12]}"
            out.append(
                {
                    "type": TEXT_MESSAGE_START,
                    "messageId": self._message_id,
                    "role": "assistant",
                    "timestamp": _now_ms(),
                }
            )
        out.append(
            {
                "type": TEXT_MESSAGE_CONTENT,
                "messageId": self._message_id,
                "delta": text,
                "timestamp": _now_ms(),
            }
        )
        return out

    def _on_tool_call(self, data: dict) -> list[dict]:
        tool = str(data.get("tool") or "")
        if not tool:
            return []
        tool_call_id = f"tc-{uuid.uuid4().hex[:12]}"
        self._open_tools.setdefault(tool, deque()).append(tool_call_id)
        arguments = data.get("arguments")
        out = [
            {
                "type": TOOL_CALL_START,
                "toolCallId": tool_call_id,
                "toolCallName": tool,
                "timestamp": _now_ms(),
            }
        ]
        if arguments is not None:
            out.append(
                {
                    "type": TOOL_CALL_ARGS,
                    "toolCallId": tool_call_id,
                    "delta": json.dumps(arguments, ensure_ascii=False, default=str),
                    "timestamp": _now_ms(),
                }
            )
        out.append({"type": TOOL_CALL_END, "toolCallId": tool_call_id, "timestamp": _now_ms()})
        return out

    def _on_tool_result(self, data: dict) -> list[dict]:
        tool = str(data.get("tool") or "")
        queue = self._open_tools.get(tool)
        tool_call_id = queue.popleft() if queue else f"tc-{uuid.uuid4().hex[:12]}"
        result = data.get("result")
        return [
            {
                "type": TOOL_CALL_RESULT,
                "messageId": f"msg-{uuid.uuid4().hex[:12]}",
                "toolCallId": tool_call_id,
                "content": json.dumps(result, ensure_ascii=False, default=str)[:4000],
                "role": "tool",
                "timestamp": _now_ms(),
            }
        ]

    def _on_error(self, data: dict) -> list[dict]:
        self.terminal = True
        return [
            {
                "type": RUN_ERROR,
                "message": str(data.get("message") or "agent_error:unknown")[:240],
                "timestamp": _now_ms(),
            }
        ]

    def _on_run_finished(self, data: dict) -> list[dict]:
        self.terminal = True
        out: list[dict] = []
        if self._message_id:
            out.append({"type": TEXT_MESSAGE_END, "messageId": self._message_id, "timestamp": _now_ms()})
        metadata = {k: v for k, v in data.items() if v is not None}
        finished: dict = {"type": RUN_FINISHED, "threadId": self._thread_id, "runId": self._run_id}
        if metadata:
            finished["metadata"] = metadata
        finished["timestamp"] = _now_ms()
        out.append(finished)
        return out


def sse_line(event: dict) -> str:
    """AG-UI SSE wire 行：每事件一个 data: 行。"""
    return f"data: {json.dumps(event, ensure_ascii=False)}\n\n"
