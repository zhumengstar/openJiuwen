# coding: utf-8
# 判据读适配器的内部构造函数：它们是入参形状的唯一落点，从外面验不到形状本身。
# pylint: disable=protected-access

"""FEAT-036 R-RT-1 续接轮与 R-RT-2 透传到业务 Agent（2026-09-14 实现核验后补齐）。

## 补的是哪两处

提交前的实现核验（端到端探针加静态核查）读出两处与权威不符：

1. **续接轮消息自带的 Part 丢失**。`ServeRequest.for_resume` 追加的是纯文本消息，
   而三个投影共用的选择器选中的正是这条追加消息——续接轮的 Part 在选择器那一步被挡住。
   探针实测派生前 `['c.pdf']`、派生后 `[]`。权威 R-RT-1「不得将非文本 Part 丢弃」
   不区分首轮与续接轮。
2. **Part 停在 `ServeRequest` 上，业务 Agent 取不到**。`last_user_parts()` 在生产代码里
   零调用方；agent-core 与 AgentScope 两个进程内框架适配器只把文本交给框架。
   权威 FEAT-036 第 6 节要求「agent-core 必须通过 ServeRequest/inputs Map 保持文件信息
   与结构化参数完整透传到业务 Agent」。

## 两条禁止项在这里有了判据

权威第 5.1.5 节「raw 解码后不得直接进入 LLM 上下文」与第 5.2 节「data 不序列化为文本」
此前零代码、无从违反，也就没有判据——透传一落地，违反的路径就有了。本文件第四节为它们
各写一条：一条用框架**真实的**系统提示词渲染函数，一条核交给框架的文本。

## 不在本文件范围的两个适配器

- `adapters/outbound/versatile/handler.py`：出站到远端工作流的 HTTP 请求体，
  属权威 R-RT-3 出站 Part 构造（批 2）。
- `adapters/outbound/hostagent/dict_event_handler.py`：事件流工厂的签名由存量宿主定义，
  加参数会打破既有宿主。
"""

from __future__ import annotations

import asyncio
from types import SimpleNamespace

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")

from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.message_part import (  # noqa: E402
    KIND_DATA,
    KIND_RAW,
    KIND_TEXT,
    MessagePart,
)
from agent_runtime.tests.doubles import RecordingEventQueue

PDF = b"%PDF-1.7 passthrough \x00\x01\xff"


def _raw_part() -> MessagePart:
    return MessagePart(kind=KIND_RAW, raw=PDF, filename="c.pdf", media_type="application/pdf")


def _data_part() -> MessagePart:
    return MessagePart(kind=KIND_DATA, data={"amount": 12.0, "tags": ["x"]})


def _collect(agen):
    async def run():
        return [item async for item in agen]

    return asyncio.run(run())


# ── 一 · 续接派生：续接轮的 Part 跟着追加的那条消息走 ───────────────────


def test_the_resume_request_keeps_the_resume_turn_parts():
    """**这条能失败**：`for_resume` 不把 `parts` 写进追加消息即转红。"""
    base = ServeRequest.of_text("第一轮", conversation_id="c1")

    resumed = base.for_resume(user_supplement="补充材料", parts=[_raw_part()])

    assert resumed.is_resume is True
    assert resumed.last_user_query() == "补充材料"
    got = resumed.last_user_parts()
    assert [p.filename for p in got] == ["c.pdf"]
    assert got[0].raw == PDF


def test_a_file_only_resume_still_carries_its_parts():
    """只带文件、没有补充文本的续接：此前连消息都不追加，Part 随之丢失。"""
    base = ServeRequest.of_text("第一轮", conversation_id="c1")

    resumed = base.for_resume(user_supplement="", parts=[_raw_part()])

    assert [p.filename for p in resumed.last_user_parts()] == ["c.pdf"]
    assert resumed.last_user_query() == ""


def test_a_plain_text_resume_still_appends_a_two_key_message():
    """纯文本续接追加的消息形状不变——不带非文本 Part 时连 `parts` 键都不出现（`FEAT-036:33`）。"""
    base = ServeRequest.of_text("第一轮", conversation_id="c1")

    resumed = base.for_resume(
        user_supplement="验证码 8888", parts=[MessagePart(kind=KIND_TEXT, text="验证码 8888")]
    )

    assert resumed.messages[-1] == {"role": "user", "content": "验证码 8888"}
    assert resumed.last_user_parts() == []


def test_a_rest_form_resume_keeps_its_text_only_parts():
    """自定义 REST 入口的续接轮只带文本表单字段时，文本片段随追加的消息走（FEAT-036 R-RT-4）。

    本轮请求在构造期就把文本片段当内容带着（`of_parts` 的 `text_parts_are_content`），
    续接轮不能再按「有没有非文本片段」把它丢掉；上一条的 A2A 纯文本续接形状不受影响。
    """
    note = MessagePart(kind=KIND_TEXT, text="附注")
    current = ServeRequest.of_parts("第二轮", [note], conversation_id="c1", text_parts_are_content=True)

    resumed = current.for_resume(user_supplement="第二轮", parts=[note])

    assert [part.text for part in resumed.last_user_parts()] == ["附注"]


# ── 二 · 执行器端到端：等待输入的任务收到带文件的续接消息 ───────────────


def _message(parts):
    from a2a.types import SendMessageRequest
    from google.protobuf.json_format import ParseDict

    return ParseDict(
        {"message": {"messageId": "m2", "contextId": "conv-1", "role": "ROLE_USER", "parts": parts}},
        SendMessageRequest(),
    ).message


class _ResumeContext:
    """协议库请求上下文的最小替身：本轮消息来自真实的协议对象，任务处于等待输入。"""

    def __init__(self, parts):
        from a2a.types.a2a_pb2 import TASK_STATE_INPUT_REQUIRED, Task, TaskStatus

        self.message = _message(parts)
        self.context_id = "conv-1"
        self.task_id = "task-1"
        self.tenant = ""
        self.metadata = None
        self.current_task = Task(id="task-1", status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED))

    def get_user_input(self, delimiter="\n"):
        from a2a.helpers.proto_helpers import get_message_text

        return get_message_text(self.message, delimiter)


def test_the_executor_hands_the_resume_turn_parts_to_the_handler():
    """真实执行器与编排器：续接轮消息自带的文件到达处理器手里的续接请求。

    **这条能失败**：执行器构造续接输入时不带 `parts`、或编排器不往 `for_resume` 传，均转红。
    """
    import base64

    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor
    from agent_runtime.application.serve import ServeOrchestrator
    from agent_runtime.domain.result import QueryChunk
    from agent_runtime.tests.doubles import ConformingHandler

    class _Capturing(ConformingHandler):
        agent_id = "agent-x"
        priority = 0

        def __init__(self):
            super().__init__()
            self.resumed = None

        async def stream_query(self, request):
            if request.is_resume:
                self.resumed = request
            yield QueryChunk.of_final_answer("ok")

    handler = _Capturing()
    context = _ResumeContext(
        [
            {"text": "补充材料"},
            {"raw": base64.b64encode(PDF).decode(), "filename": "c.pdf", "mediaType": "application/pdf"},
        ]
    )
    asyncio.run(A2AAgentExecutor(ServeOrchestrator(handler)).execute(context, RecordingEventQueue()))

    assert handler.resumed is not None, "等待输入的任务没有走续接路径"
    assert handler.resumed.resume_user_supplement == "补充材料"
    # 入站解析保留的是**完整、保序**的片段集合（`FEAT-036:64`），文本片段也在里面。
    got = handler.resumed.last_user_parts()
    assert [(p.kind, p.filename, p.media_type) for p in got] == [
        (KIND_TEXT, "", ""),
        (KIND_RAW, "c.pdf", "application/pdf"),
    ]
    assert got[1].raw == PDF


# ── 三 · agent-core 执行入参：Part 进 inputs Map ───────────────────────


def test_first_turn_inputs_carry_the_parts_as_a_list():
    """**这条能失败**：删掉写 `parts` 键的那一步即转红。"""
    from agent_runtime.adapters.outbound.agentcore.handler import (
        PARTS_INPUT_KEY,
        ReActAgentHandler,
    )

    request = ServeRequest.of_parts("看附件", [_raw_part(), _data_part()], conversation_id="c1")

    inputs = ReActAgentHandler._build_inputs(request)

    parts = inputs.get(PARTS_INPUT_KEY)
    assert isinstance(parts, list)
    assert [p.kind for p in parts] == [KIND_RAW, KIND_DATA]
    assert parts[0].raw == PDF and parts[1].data == {"amount": 12.0, "tags": ["x"]}


def test_plain_text_inputs_are_byte_for_byte_unchanged():
    """纯文本请求的入参与此前逐字节相同——`parts` 键不出现（`FEAT-036:33`）。"""
    from agent_runtime.adapters.outbound.agentcore.handler import ReActAgentHandler

    inputs = ReActAgentHandler._build_inputs(ServeRequest.of_text("查余额", conversation_id="c1"))

    assert inputs == {"query": "查余额", "conversation_id": "c1"}


class _RecordingRunner:
    def __init__(self):
        self.calls = []

    def run_agent_streaming(self, agent_id, inputs, *, session=None, envs=None):
        self.calls.append({"agent_id": agent_id, "inputs": inputs})

        async def _gen():
            from openjiuwen.core.session.stream.base import OutputSchema

            yield OutputSchema(type="answer", index=0, payload={"output": "ok", "result_type": "answer"})

        return _gen()

    def run_workflow_streaming(self, workflow_id, inputs, *, session=None, envs=None):
        return self.run_agent_streaming(workflow_id, inputs, session=session)

    async def start(self):
        pass


def test_resume_inputs_carry_the_resume_turn_parts():
    """续接轮经真实适配器走到框架入参：文件与首轮同一个键、同一种形状。

    **这条能失败**：续接载荷构造漏写 `parts` 即转红。
    """
    pytest.importorskip("openjiuwen")
    from agent_runtime.adapters.outbound.agentcore.handler import (
        PARTS_INPUT_KEY,
        ReActAgentHandler,
    )

    runner = _RecordingRunner()
    handler = ReActAgentHandler("agent-x", runner)
    request = ServeRequest.of_text("", conversation_id="conv-1").for_resume(
        user_supplement="补充", parts=[_raw_part()]
    )

    _collect(handler.stream_query(request))

    inputs = runner.calls[0].get("inputs") or {}
    assert inputs.get("query") == "补充"
    assert [p.filename for p in inputs.get(PARTS_INPUT_KEY) or []] == ["c.pdf"]


# ── 四 · 权威禁止项：raw 不进 LLM 上下文、data 不序列化为文本 ─────────────


def test_parts_are_never_rendered_into_the_system_prompt():
    """用框架**真实的**系统提示词渲染函数核：入参里的 Part 不被渲染进占位符。

    该函数把入参里**所有字符串值**渲染进同名占位符。第一条消息只含 `{{query}}`，证明渲染
    确实发生；第二条只含 `{{parts}}`，必须原样留着——无论框架对缺失键是报错后跳过还是忽略。

    **这条能失败**：把 `parts` 的值改成序列化后的字符串，第二条消息即被渲染、转红。
    """
    pytest.importorskip("openjiuwen")
    from openjiuwen.core.single_agent import ReActAgent

    from agent_runtime.adapters.outbound.agentcore.handler import ReActAgentHandler

    inputs = ReActAgentHandler._build_inputs(
        ServeRequest.of_parts("看附件", [_raw_part(), _data_part()], conversation_id="c1")
    )
    query_msg = SimpleNamespace(content="问题：{{query}}")
    parts_msg = SimpleNamespace(content="附件：{{parts}}")

    ReActAgent._render_system_messages([query_msg, parts_msg], inputs)

    assert query_msg.content == "问题：看附件", "渲染本身没有发生，本判据不成立"
    assert parts_msg.content == "附件：{{parts}}"


def test_data_parts_are_not_serialized_into_the_text_handed_to_frameworks():
    """data 不拼进交给框架的文本：agent-core 的 query 与 AgentScope 的文本块都只有文本片段。"""
    from agent_runtime.adapters.outbound.agentcore.handler import ReActAgentHandler

    request = ServeRequest.of_parts("看附件", [_data_part()], conversation_id="c1")

    assert ReActAgentHandler._build_inputs(request).get("query") == "看附件"


# ── 五 · AgentScope：Part 进 `Msg.metadata`，不进 `content` ────────────────


def test_agentscope_message_carries_parts_in_metadata_not_in_content():
    """**这条能失败**：把 Part 改成 `DataBlock` 放进 `content`，或删掉写 metadata 那一步，均转红。"""
    pytest.importorskip("agentscope", reason="未装 AgentScope，本维未查成")
    from agent_runtime.adapters.outbound.framework.agentscope import (
        PARTS_METADATA_KEY,
        _to_native_input,
    )

    msg = _to_native_input(
        ServeRequest.of_parts("看附件", [_raw_part(), _data_part()], conversation_id="c1")
    )

    types = [getattr(block, "type", None) or block.get("type") for block in msg.content]
    assert types == ["text"]
    assert msg.content[0].text == "看附件"
    assert [p.kind for p in msg.metadata.get(PARTS_METADATA_KEY) or []] == [KIND_RAW, KIND_DATA]


def test_agentscope_plain_text_message_has_no_parts_key():
    pytest.importorskip("agentscope", reason="未装 AgentScope，本维未查成")
    from agent_runtime.adapters.outbound.framework.agentscope import (
        PARTS_METADATA_KEY,
        _to_native_input,
    )

    msg = _to_native_input(ServeRequest.of_text("查余额", conversation_id="c1"))

    assert PARTS_METADATA_KEY not in msg.metadata
