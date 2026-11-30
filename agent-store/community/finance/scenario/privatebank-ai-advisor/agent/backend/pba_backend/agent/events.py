# -*- coding: utf-8 -*-
"""AG-UI 事件映射与持久化（REQ-0008/0071/0074）。

openjiuwen OutputSchema chunk → AG-UI 事件：
- llm_output (增量 content)        → TEXT_MESSAGE_CONTENT
- answer (最终 output)             → TEXT_MESSAGE_CONTENT + RUN_FINISHED
- llm_reasoning (增量 reasoning)   → CUSTOM pb.llm.reasoning.v1（delta）——严格与 TEXT_MESSAGE_* 分离
- tool_call / tool_result          → TOOL_CALL_*（参数发送完毕≠执行成功）
- message / stage_result           → STEP_STARTED/FINISHED（子Agent阶段）
- llm_usage                        → RUN_FINISHED metadata

每个事件带稳定 event_id、单调 seq、task_id、server_time；run_id/agent 关联。
重放：按 task_id + after=seq 查询，去重由 event_id 保证；重放不重执行工具。
"""
from __future__ import annotations

import json
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timezone

REASONING_CUSTOM_NAME = "pb.llm.reasoning.v1"

# 官方 TextMessageRole：TEXT_MESSAGE_START.role 只允许这四个值（tool 由
# TOOL_CALL_RESULT 承载，不能作为流式文本角色）。
_TEXT_MESSAGE_ROLES = ("developer", "system", "assistant", "user")


def _now_ms() -> int:
    """G08：AG-UI 官方模型要求 timestamp 为整数（epoch 毫秒）。"""
    return int(datetime.now(timezone.utc).timestamp() * 1000)


def _eid() -> str:
    return "evt_" + uuid.uuid4().hex


@dataclass
class AguiEvent:
    """SSE 事件：AG-UI 类型 + PBA 扩展元数据（event_id/seq/task_id）。

    G08：对齐 AG-UI 官方协议——
    - timestamp：整数 epoch 毫秒（官方 ag_ui.core 模型要求）
    - 顶层 threadId/runId/messageId/toolCallId/stepId 等驼峰标准字段
    - PBA 扩展（event_id/seq/task_id/agent/model_mode）统一放 rawEvent，不污染标准合同
    """

    type: str
    event_id: str = field(default_factory=_eid)
    seq: int = 0
    task_id: str = ""
    run_id: str | None = None
    agent: str | None = None
    parent_event_id: str | None = None
    timestamp: int = field(default_factory=_now_ms)
    # AG-UI 标准字段（按类型取用）
    thread_id: str | None = None
    message_id: str | None = None
    delta: str | None = None
    role: str = "assistant"
    text_message: str | None = None
    tool_call_id: str | None = None
    tool_call_name: str | None = None
    args: dict | None = None
    result: dict | str | None = None
    step_id: str | None = None
    step_name: str | None = None
    value: dict | None = None  # CUSTOM 事件负载
    # G08/R43-AGUI：官方必填字段（CUSTOM.name / RUN_ERROR.message /
    # TOOL_CALL_RESULT.content / RUN_FINISHED.outcome）
    name: str | None = None
    message: str | None = None
    content: str | None = None
    outcome: dict | None = None
    final: bool | None = None
    reason: str | None = None
    model_mode: str = "mock_llm"

    def to_sse(self) -> str:
        """按 AG-UI 1.0.0 官方 schema 逐类型装配 wire 帧（R44/P2）。

        官方每个事件都是 ``unevaluatedProperties: false``，所以顶层只能出现该
        事件声明的字段；PBA 历史消费者依赖的扩展（``final``/``reason``/
        ``result``/``args``/``toolCallName``/``stepId``/``textMessage``）一律
        收进 ``metadata.pba``（``Metadata.additionalProperties: true``）。
        """
        t = self.type
        d: dict = {
            "type": t,
            "timestamp": self.timestamp,
            "rawEvent": {
                "event_id": self.event_id,
                "seq": self.seq,
                "task_id": self.task_id,
                "run_id": self.run_id,
                "agent": self.agent,
                "parent_event_id": self.parent_event_id,
                "model_mode": self.model_mode,
            },
        }
        ext: dict = {}

        if t in ("RUN_STARTED", "RUN_FINISHED"):
            d["threadId"] = self.thread_id or f"task-{self.task_id}"
            d["runId"] = self.run_id or f"run-{self.task_id}"

        if t == "RUN_FINISHED":
            if self.outcome is not None:
                d["outcome"] = self.outcome
            if self.final is not None:
                ext["final"] = self.final
        elif t == "RUN_ERROR":
            # 官方 RunErrorEvent 只允许 type/message/code/usage（无 threadId/runId）。
            d["message"] = self.message or self.reason or "run_error"
            if self.reason is not None:
                ext["reason"] = self.reason
            if self.final is not None:
                ext["final"] = self.final
        elif t == "TEXT_MESSAGE_START":
            d["messageId"] = self.message_id
            if self.role in _TEXT_MESSAGE_ROLES:
                d["role"] = self.role
            if self.name is not None:
                d["name"] = self.name
        elif t == "TEXT_MESSAGE_CONTENT":
            d["messageId"] = self.message_id
            d["delta"] = self.delta or ""
        elif t == "TEXT_MESSAGE_END":
            d["messageId"] = self.message_id
        elif t == "TOOL_CALL_START":
            d["toolCallId"] = self.tool_call_id
            d["toolCallName"] = self.tool_call_name or "tool"
            if self.args is not None:
                ext["args"] = self.args
        elif t == "TOOL_CALL_ARGS":
            d["toolCallId"] = self.tool_call_id
            d["delta"] = self.delta or ""
        elif t == "TOOL_CALL_END":
            # 官方只允许 type/toolCallId：结果与工具名走 metadata.pba。
            d["toolCallId"] = self.tool_call_id
            if self.result is not None:
                ext["result"] = self.result
            if self.tool_call_name is not None:
                ext["toolCallName"] = self.tool_call_name
        elif t == "TOOL_CALL_RESULT":
            d["messageId"] = self.message_id
            d["toolCallId"] = self.tool_call_id
            d["content"] = self.content or ""
            d["role"] = "tool"  # 官方 const
            if self.tool_call_name is not None:
                ext["toolCallName"] = self.tool_call_name
        elif t in ("STEP_STARTED", "STEP_FINISHED"):
            d["stepName"] = self.step_name or ""
            if self.step_id is not None:
                ext["stepId"] = self.step_id
        elif t == "CUSTOM":
            d["value"] = self.value if self.value is not None else {}
            d["name"] = self.name or (self.value.get("name") if isinstance(self.value, dict) else None) or "pb.custom"
        else:
            # 未登记类型：只保留 type/rawEvent，标准字段不外溢，避免污染官方合同。
            pass

        if self.text_message is not None:
            ext["textMessage"] = self.text_message
        if ext:
            d["metadata"] = {"pba": ext}
        return "data: " + json.dumps(d, ensure_ascii=False, default=str) + "\n\n"


class EventRecorder:
    """任务级事件记录器：分配单调 seq，落库 AgentEventRow。"""

    def __init__(self, task_id: str, run_id: str, model_mode: str = "mock_llm", sink=None):
        self.task_id = task_id
        self.run_id = run_id
        self.model_mode = model_mode
        self._seq = 0
        self._events: list[AguiEvent] = []
        self._sink = sink  # 可选：异步/批量持久化回调（测试注入用）

    def next_seq(self) -> int:
        self._seq += 1
        return self._seq

    def resume_from(self, last_seq: int) -> None:
        """G14：task 级持久游标续接——重跑/恢复时 seq 从既有最大值之后继续。

        首次失败流留下 seq=1,2,3 → resume 后新事件从 4 开始，
        /api/tasks/{id}/events?after=3 增量补齐不丢事件、不重号。
        """
        if last_seq > self._seq:
            self._seq = last_seq

    @property
    def events(self) -> list[AguiEvent]:
        return list(self._events)

    def emit(self, ev: AguiEvent) -> AguiEvent:
        ev.seq = self.next_seq()
        ev.task_id = self.task_id
        ev.run_id = self.run_id
        ev.model_mode = self.model_mode
        self._events.append(ev)
        if self._sink:
            self._sink(ev)
        return ev

    # ---- 便捷构造 ----

    def run_started(self, agent: str = "main") -> AguiEvent:
        return self.emit(AguiEvent(type="RUN_STARTED", agent=agent, thread_id=f"task-{self.task_id}"))

    def text_start(self, message_id: str, agent: str = "main") -> AguiEvent:
        return self.emit(AguiEvent(type="TEXT_MESSAGE_START", message_id=message_id, role="assistant", agent=agent))

    def text_delta(self, message_id: str, delta: str, agent: str = "main") -> AguiEvent:
        return self.emit(AguiEvent(type="TEXT_MESSAGE_CONTENT", message_id=message_id, delta=delta, agent=agent))

    def text_end(self, message_id: str, agent: str = "main") -> AguiEvent:
        return self.emit(AguiEvent(type="TEXT_MESSAGE_END", message_id=message_id, agent=agent))

    def reasoning_delta(self, delta: str, agent: str = "main") -> AguiEvent:
        """CUSTOM pb.llm.reasoning.v1：reasoning 严格与 TEXT_MESSAGE_* 分离。"""
        return self.emit(
            AguiEvent(type="CUSTOM", agent=agent, value={"name": REASONING_CUSTOM_NAME, "delta": delta})
        )

    def tool_call_start(self, tool_call_id: str, name: str, args: dict, agent: str = "main") -> list[AguiEvent]:
        """TOOL_CALL_START（身份）+ TOOL_CALL_ARGS（官方 delta 字符串）。

        官方协议用 TOOL_CALL_ARGS 传送参数片段；args 扩展字段保留给历史前端。
        返回**两帧**：SSE 下游与持久事件链必须逐帧同源（少发一帧会让
        ``len(持久行) != len(SSE 帧)``，R44 事件链对账随之失真）。
        """
        start = self.emit(
            AguiEvent(type="TOOL_CALL_START", tool_call_id=tool_call_id, tool_call_name=name, args=args, agent=agent)
        )
        args_ev = self.emit(
            AguiEvent(
                type="TOOL_CALL_ARGS",
                tool_call_id=tool_call_id,
                delta=json.dumps(args if args is not None else {}, ensure_ascii=False, default=str),
                agent=agent,
            )
        )
        return [start, args_ev]

    def tool_call_end(
        self, tool_call_id: str, result, agent: str = "main", name: str | None = None
    ) -> list[AguiEvent]:
        """TOOL_CALL_END（含 result 扩展字段）+ TOOL_CALL_RESULT（官方回执）。

        官方协议用 TOOL_CALL_RESULT 铸一条 tool 消息（messageId/toolCallId/content）；
        result 扩展字段保留给评分链与历史前端。同样返回**两帧**（见
        ``tool_call_start`` 的同源要求）。
        """
        end = self.emit(
            AguiEvent(type="TOOL_CALL_END", tool_call_id=tool_call_id, result=result, agent=agent, tool_call_name=name)
        )
        content = result if isinstance(result, str) else json.dumps(result, ensure_ascii=False, default=str)
        result_ev = self.emit(
            AguiEvent(
                type="TOOL_CALL_RESULT",
                message_id="toolmsg_" + uuid.uuid4().hex[:12],
                tool_call_id=tool_call_id,
                tool_call_name=name,
                content=content,
                role="tool",
                agent=agent,
            )
        )
        return [end, result_ev]

    def step_started(self, step_id: str, name: str, agent: str = "main") -> AguiEvent:
        return self.emit(AguiEvent(type="STEP_STARTED", step_id=step_id, step_name=name, agent=agent))

    def step_finished(self, step_id: str, name: str, agent: str = "main") -> AguiEvent:
        return self.emit(AguiEvent(type="STEP_FINISHED", step_id=step_id, step_name=name, agent=agent))

    def run_finished(
        self,
        final: bool = True,
        agent: str = "main",
        interrupt_reason: str | None = None,
    ) -> AguiEvent:
        """RUN_FINISHED：补官方 outcome（success / interrupt）。

        final=True → success；final=False（等待人工）→ interrupt（至少一条
        带 id/reason 的 interrupt）。final 扩展字段保留给历史前端。
        """
        if final:
            outcome: dict = {"type": "success", "pendingToolCallIds": []}
        else:
            outcome = {
                "type": "interrupt",
                "interrupts": [
                    {
                        "id": "int_" + uuid.uuid4().hex[:12],
                        "reason": interrupt_reason or "human_wait",
                    }
                ],
            }
        return self.emit(AguiEvent(type="RUN_FINISHED", agent=agent, final=final, outcome=outcome))

    def run_error(self, reason: str, agent: str = "main") -> AguiEvent:
        return self.emit(AguiEvent(type="RUN_ERROR", agent=agent, reason=reason, final=True))

    def snapshot_progress(self, stage: str, agent: str = "main") -> AguiEvent:
        """业务进度（REQ-0072 meaningful progress）：阶段+序号+服务端时间。"""
        return self.emit(
            AguiEvent(type="CUSTOM", agent=agent, value={"name": "pb.progress.v1", "stage": stage, "seq": self._seq})
        )


def map_chunk(chunk, rec: EventRecorder, state: dict) -> list[AguiEvent]:
    """openjiuwen OutputSchema → AG-UI 事件序列（幂等合并由 message_id 承载）。"""
    out: list[AguiEvent] = []
    ctype = getattr(chunk, "type", None)
    payload = getattr(chunk, "payload", None) or {}
    agent = "main"

    if ctype == "llm_reasoning":
        delta = payload.get("reasoning_content") or payload.get("content") or ""
        if delta:
            out.append(rec.reasoning_delta(delta, agent=agent))
    elif ctype == "llm_output":
        content = payload.get("content") or ""
        if content:
            mid = state.setdefault("message_id", "msg_" + uuid.uuid4().hex[:12])
            if not state.get("text_open"):
                out.append(rec.text_start(mid, agent=agent))
                state["text_open"] = True
            out.append(rec.text_delta(mid, content, agent=agent))
    elif ctype == "answer":
        output = payload.get("output", "")
        mid = state.get("message_id", "msg_" + uuid.uuid4().hex[:12])
        if state.get("text_open"):
            out.append(rec.text_end(mid, agent=agent))
            state["text_open"] = False
        else:
            out.append(rec.text_start(mid, agent=agent))
            out.append(rec.text_delta(mid, output, agent=agent))
            out.append(rec.text_end(mid, agent=agent))
        state["final_output"] = output
    elif ctype == "tool_call":
        # 两帧（START + ARGS）全部进入 SSE：与持久事件链逐帧同源
        out.extend(
            rec.tool_call_start(
                payload.get("tool_call_id") or payload.get("id") or "tc_" + uuid.uuid4().hex[:10],
                payload.get("name") or payload.get("tool_name") or "tool",
                payload.get("arguments") or payload.get("args") or {},
                agent=agent,
            )
        )
    elif ctype == "tool_result":
        # 两帧（END + RESULT）全部进入 SSE：与持久事件链逐帧同源
        out.extend(
            rec.tool_call_end(
                payload.get("tool_call_id") or payload.get("id") or "tc_" + uuid.uuid4().hex[:10],
                payload.get("result") if payload.get("result") is not None else payload,
                agent=agent,
                name=payload.get("name") or payload.get("tool_name"),
            )
        )
    elif ctype == "message":
        # 子Agent/阶段消息 → STEP
        sid = "step_" + (payload.get("agent") or payload.get("name") or uuid.uuid4().hex[:8])
        out.append(rec.step_started(sid, payload.get("agent") or payload.get("name") or "subagent", agent=agent))
        out.append(rec.step_finished(sid, payload.get("agent") or payload.get("name") or "subagent", agent=agent))
    elif ctype == "stage_result":
        sid = "step_" + str(payload.get("stage") or uuid.uuid4().hex[:8])
        out.append(rec.step_started(sid, str(payload.get("stage", "stage")), agent=agent))
        out.append(rec.step_finished(sid, str(payload.get("stage", "stage")), agent=agent))
    # llm_usage / workflow_final / __interaction__ 等类型：暂不透出为独立事件（前端无消费方），计入 run_finished 元数据
    return out
