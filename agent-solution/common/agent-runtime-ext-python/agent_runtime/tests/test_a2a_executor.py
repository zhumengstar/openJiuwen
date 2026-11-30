# coding: utf-8

"""FEAT-001 A2AAgentExecutor 桥接：RequestContext → orchestrator → A2A 事件（venv，a2a-sdk）。

用 fake RequestContext/EventQueue + stub Runner 驱动执行器，断言 OUTPUT→TaskArtifactUpdateEvent、
终态→TaskStatusUpdateEvent(COMPLETED/FAILED/INPUT_REQUIRED)。需 a2a-sdk，裸环境自动跳。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("a2a")

from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_COMPLETED,
    TASK_STATE_FAILED,
    TASK_STATE_INPUT_REQUIRED,
    TASK_STATE_SUBMITTED,
    TASK_STATE_WORKING,
    TaskArtifactUpdateEvent,
    TaskStatusUpdateEvent,
)
from google.protobuf.json_format import MessageToDict  # noqa: E402

from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor  # noqa: E402
from agent_runtime.adapters.outbound.agentcore.handler import ReActAgentHandler  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402


class _OutputSchema:
    #: 参数名不能叫 type/id——那是内置名，上游 CodeCheck 判 G.NAM.04。
    #: **属性名照旧**，它要与真实字段逐字一致。
    def __init__(self, type_, payload, index=0):
        self.type = type_
        self.index = index
        self.payload = payload


class _InteractionOutput:
    def __init__(self, id_, value):
        self.id = id_
        self.value = value


def _run(schemas):
    handler = ReActAgentHandler("agent-x", ScriptedRunner(schemas))
    executor = A2AAgentExecutor(ServeOrchestrator(handler))
    queue = RecordingEventQueue()
    asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), queue))
    return queue.events


def _statuses(events):
    return [e for e in events if isinstance(e, TaskStatusUpdateEvent)]


def _artifacts(events):
    return [e for e in events if isinstance(e, TaskArtifactUpdateEvent)]


def test_output_emits_artifact_then_completed_status():
    """输出先成产物、再落完成态。

    权威 `FEAT-001:139` MUST：须通过任务状态与产物／进展向调用方呈现执行过程；
    `FEAT-001:152` MUST：处理器输出完成时须形成完成态任务表面。
    两者的先后正是「过程」与「结果」的分野。

    另据 `FEAT-001:40` MUST（流式调用）：流式方法须作为 Agent 全流程流式调用入口，
    调用方通过 SSE 观察 Task 状态、artifact/progress 与最终终态。本判据核对一次执行里
    artifact 与终态状态各就各位、且终答随终态上线——三样缺一，观察面就是残的。
    """
    events = _run(
        [
            _OutputSchema("thought", {"content": "想一想"}),
            _OutputSchema("answer", {"output": "余额是 X", "result_type": "answer"}),
        ]
    )
    artifacts = _artifacts(events)
    # 002 §4.1：终答作为**内容 chunk** 投递 → 也出 artifact（thought + final_answer 共 2 个）；
    # 完成语义由「流正常结束」表达，executor 在流结束后补 COMPLETED 终态。
    assert len(artifacts) == 2
    assert artifacts[0].task_id == "task-1"
    assert artifacts[0].context_id == "conv-1"
    data = MessageToDict(artifacts[0].artifact.parts[0].data)
    assert data["type"] == "thought"
    assert data["content"] == "想一想"
    final = MessageToDict(artifacts[1].artifact.parts[0].data)
    assert final["content"] == "余额是 X"  # 终答内容不丢
    last = _statuses(events)[-1]
    assert last.status.state == TASK_STATE_COMPLETED
    assert last.status.message.parts[0].text == "余额是 X"  # 终答随终态上线


def test_tool_artifact_carries_plugin_in_data():
    events = _run(
        [
            _OutputSchema("tool_start", {"content": "调用", "plugin": "query_balance"}),
            _OutputSchema("answer", {"output": "ok", "result_type": "answer"}),
        ]
    )
    data = MessageToDict(_artifacts(events)[0].artifact.parts[0].data)
    assert data["plugin"] == "query_balance"


def test_failed_emits_failed_status():
    """失败落成失败态任务表面。

    权威 `FEAT-001:153` MUST：处理器输出失败或执行异常时须形成失败态表面，
    并携带可供调用方**程序化判断**的错误信息；`FEAT-001:55` 要求执行异常
    同样以协议错误表面呈现，而不是让调用方去解析自然语言。

    另据 `FEAT-001:81`：Agent 执行接入点须作为执行入口被 A2A 桥接层调用，
    **handler 产出的结果由 A2A 层转换为 Task / Message / SSE 表面**。本判据核对
    handler 侧的失败被转换成标准失败状态，而不是以别的形态穿出去。
    """
    events = _run([_OutputSchema("answer", {"output": "上游异常", "result_type": "error"})])
    assert _statuses(events)[-1].status.state == TASK_STATE_FAILED


def test_interrupt_emits_input_required_status():
    """本地交互式中断归一为等待客户端输入的任务状态。

    权威 `FEAT-008:34` MUST：本地智能体的执行结果经框架兼容特性归一为需要
    客户端参与的交互式中断时，须把任务推到等待输入态。

    另据 `FEAT-001:154` MUST：中断须进入等待输入类语义，**不得伪装成完成**——
    两条是同一件事的两侧，一侧要求进入，一侧禁止落错。

    另据 `FEAT-002:88`：adapter **不得**把框架的内部状态机直接暴露为 A2A Task 状态机。
    本判据核对框架侧的中断被投影成标准的等待输入态——投影发生了，才说明中间隔着一层，
    而不是把框架内部的那个状态原样端出去。
    """
    events = _run([_OutputSchema("__interaction__", _InteractionOutput("n1", "请输入验证码"))])
    assert _statuses(events)[-1].status.state == TASK_STATE_INPUT_REQUIRED


def test_stream_without_terminal_gets_completed():
    events = _run([_OutputSchema("llm_output", {"content": "只有增量无终态"})])
    assert _statuses(events)[-1].status.state == TASK_STATE_COMPLETED


# ── FEAT-008 续接路由：current_task 处 INPUT_REQUIRED → 走 handler.resume ──────────
from a2a.types.a2a_pb2 import Task, TaskStatus  # noqa: E402

from agent_runtime.domain.result import QueryChunk
from agent_runtime.domain.waiting.continuation import ResumeInput
from agent_runtime.tests.doubles import (
    ConformingHandler,
    FakeRequestContext,
    RecordingEventQueue,
    ScriptedRunner,
)


class _ResumeCapableHandler(ConformingHandler):
    """自有 seam handler：单入口 stream_query 内按 `is_resume` 分流，验路由（非 agent-core）。

    续接不新增 SPI 方法——executor 判 INPUT_REQUIRED 后经 orchestrator.resume_query
    构造续接 ServeRequest，handler 据 `request.is_resume` 走续接分支。
    """

    agent_id = "agent-x"
    priority = 0

    def __init__(self):
        # **必须调父类的**：`ConformingHandler.__init__` 建的是调用痕迹表，
        # 不调则该表缺失，「不该被调的没被调」这类断言会取到属性不存在而非空列表。
        super().__init__()
        self.executed = False
        self.resumed_with = None

    def is_healthy(self):
        return True

    async def stream_query(self, ctx):
        if ctx.is_resume:
            self.resumed_with = ResumeInput(
                user_supplement=ctx.resume_user_supplement,
                recovery_point_id=ctx.resume_recovery_point_id,
            )
            yield QueryChunk.of_final_answer(f"resume 路径:{ctx.resume_user_supplement}")
            return
        self.executed = True
        yield QueryChunk.of_final_answer("execute 路径")

    async def start(self):
        pass

    async def stop(self):
        pass


class _ContextWithTask(FakeRequestContext):
    def __init__(self, state):
        super().__init__(user_input="验证码 8888")
        self.current_task = Task(id="task-1", status=TaskStatus(state=state))


def _run_handler(handler, context):
    executor = A2AAgentExecutor(ServeOrchestrator(handler))
    queue = RecordingEventQueue()
    asyncio.run(executor.execute(context, queue))
    return queue.events


def test_input_required_task_routes_to_resume():
    """处于等待输入态的任务，同任务续接消息走恢复路径。

    权威 `FEAT-008:37` MUST：同一任务发来的合法消息须被视为续接；
    `FEAT-008:154` MUST：实现须保证它**恢复当前等待点**。
    本判据同时断言「走了恢复」与「没走新执行」——只断前者时，
    一个两条都走的实现也会绿。

    另据 `FEAT-002:76`（场景表·Agent 等待用户输入）：调用方收到 `INPUT_REQUIRED` 后
    用同一 task 与 context 续接。本判据核对处于该状态的任务确实被路由到续接路径，
    而不是被当作一次全新调用重新执行。
    """
    handler = _ResumeCapableHandler()
    _run_handler(handler, _ContextWithTask(TASK_STATE_INPUT_REQUIRED))
    assert handler.resumed_with is not None
    assert handler.resumed_with.user_supplement == "验证码 8888"
    assert handler.executed is False  # 未走 execute


def test_non_input_required_task_routes_to_execute():
    """非等待输入态的任务不被隐式续接。

    权威 `FEAT-008:38` MUST：不同任务或新建请求的消息**不得抢占或隐式续接**
    旧的等待点；`FEAT-008:101` 是同一禁令的正面表述。这是上一条的反面：
    两条一起成立，「续接」才是一个有边界的判定，而不是「凡有旧任务就接上」。
    """
    handler = _ResumeCapableHandler()
    _run_handler(handler, _ContextWithTask(TASK_STATE_COMPLETED))
    assert handler.executed is True
    assert handler.resumed_with is None  # 未走 resume


def test_no_current_task_routes_to_execute():
    handler = _ResumeCapableHandler()
    ctx = FakeRequestContext(user_input="查余额")  # current_task 为空
    _run_handler(handler, ctx)
    assert handler.executed is True


# ─────────────────────────────────────────────────────────────────────────────
# Task 生命周期必经 WORKING（权威状态机）
# ─────────────────────────────────────────────────────────────────────────────
def test_fresh_task_passes_through_working():
    """新轮：状态序列必须经过 `WORKING`，不得从 `SUBMITTED` 直落终态。

    权威三处：

    - `Technical-AF/docs/develop/03-architecture/L1-High-Level-Design/agent-runtime/logical.md:206`
      状态机 `SUBMITTED ──▶ WORKING ──▶ COMPLETED`
    - `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:151`
      「正常执行**至少应经过 submitted/working**」
    - `Technical-AF/docs/develop/02-features/FEAT-008-user-interaction-interrupt-and-response.md:41`
      MUST：多轮 `WORKING -> INPUT_REQUIRED -> WORKING`

    改前的真实 wire 序列是 `SUBMITTED → COMPLETED`——独立审计实测，
    产品代码里 `WORKING` 零产出点，而我方自己的转移守卫判
    `SUBMITTED -> INPUT_REQUIRED` **非法**，线上跑的却正是它。

    这条判据能失败：去掉 executor 里的 `working_status_event` 入队即转红。

    权威 `FEAT-001:150` MUST：须把一次智能体调用投射到任务生命周期。
    生命周期的第一段若缺失，调用方看到的是一个凭空出现在终态的任务。
    """
    events = _run([_OutputSchema("answer", {"output": "答", "result_type": "answer"})])
    states = [e.status.state for e in _statuses(events)]
    assert TASK_STATE_WORKING in states, f"状态序列缺 WORKING：{states}"
    assert states.index(TASK_STATE_WORKING) < states.index(TASK_STATE_COMPLETED), (
        f"WORKING 必须在终态之前：{states}"
    )


def test_resume_round_also_passes_through_working():
    """续接轮：**同样**要发 `WORKING`。

    这是多轮 MUST 的核心——`INPUT_REQUIRED` 之后必须回到 `WORKING`，
    否则那条 `WORKING -> INPUT_REQUIRED -> WORKING` 走不完。

    上游把它写在条件之外（`A2AAgentExecutor.java:98-102`）：

        if (task == null) { emitter.submit(); }
        emitter.startWork();

    **`startWork()` 不在 `if` 里**——新轮发 SUBMITTED + WORKING，续接轮只发 WORKING。

    这条判据能失败：把 `working_status_event` 挪进 `if not task_enqueued:` 即转红。
    """
    handler = _ResumeCapableHandler()
    events = _run_handler(handler, _ContextWithTask(TASK_STATE_INPUT_REQUIRED))
    states = [e.status.state for e in _statuses(events)]
    assert TASK_STATE_WORKING in states, f"续接轮缺 WORKING：{states}"
    assert TASK_STATE_SUBMITTED not in states, (
        f"续接轮不该重发 SUBMITTED（Task 已存在）：{states}"
    )


# ── 终态语义（Feat-Func-002b §4.4，施工台账 QCT 第 4 步）─────────────────────────


def test_terminal_artifact_carries_the_upstream_terminal_marker():
    """终答 artifact 带上游同名的终态标记 `_agentcore_terminal: true`，过程 artifact 不带。

    上游 `A2aPartContent.extractTaskResult` 靠这个键两级取结果（带标记的 artifact 优先、
    状态正文回落）；不打标记时 Java 侧读我方结果只能走回落那一级。
    """
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import (
        TERMINAL_RESULT_META_KEY,  # noqa: PLC0415
    )

    events = _run([
        _OutputSchema("thought", {"content": "想一想"}),
        _OutputSchema("answer", {"output": "余额是 X", "result_type": "answer"}),
    ])
    meta = [MessageToDict(a.artifact.metadata) for a in _artifacts(events)]
    assert len(meta) == 2
    assert TERMINAL_RESULT_META_KEY not in meta[0], "过程帧不该带终态标记"
    assert meta[1].get(TERMINAL_RESULT_META_KEY) is True, "终答 artifact 必须带终态标记"


class _HostChunksHandler(ConformingHandler):
    """直接产领域块的处理器：用来喂「完成信号」这种 agent-core 路径产不出的块。"""

    agent_id = "agent-x"
    priority = 0

    def __init__(self, chunks):
        super().__init__()
        self._chunks = list(chunks)

    async def stream_query(self, request):  # noqa: ANN001, ARG002
        for chunk in self._chunks:
            yield chunk


def _run_chunks(chunks):
    executor = A2AAgentExecutor(ServeOrchestrator(_HostChunksHandler(chunks)))
    queue = RecordingEventQueue()
    asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), queue))
    return queue.events


def _completed_text(events) -> str:
    last = _statuses(events)[-1]
    assert last.status.state == TASK_STATE_COMPLETED
    return last.status.message.parts[0].text if last.status.message.parts else ""


def test_completion_text_falls_back_when_there_is_no_answer():
    """只有带正文的完成信号、没有终答块 → COMPLETED 正文取完成信号的正文（回落）。

    用户 2026-08-25 批准「终答优先、完成正文回落」：存量在这个角落给空串，
    本版给正文，不违反对外兼容原则。
    """
    events = _run_chunks([
        QueryChunk.of_event("thought", content="想一想"),
        QueryChunk.of_final_answer("已受理", event_type=QueryChunk.EVENT_COMPLETED),
    ])
    assert _completed_text(events) == "已受理"


def test_the_same_executor_instance_keeps_terminal_texts_per_request():
    """同一执行器实例顺序处理两个请求，终答与完成正文都是每请求局部——第二次不得看到第一次的。

    终答 / 完成正文若挂在实例上，第二个请求只发完成信号时会拿到上一个请求的终答
    （状态外置原则：实例对外无状态；独立复核 2026-08-25 指出仓内无此判据）。
    """
    runs = [
        [QueryChunk.of_final_answer("第一次的答案", event_type=QueryChunk.EVENT_FINAL_ANSWER_CHUNK)],
        [QueryChunk.of_final_answer("第二次只有完成", event_type=QueryChunk.EVENT_COMPLETED)],
    ]

    class _PerRunHandler(_HostChunksHandler):
        async def stream_query(self, request):  # noqa: ANN001, ARG002
            for chunk in runs.pop(0):
                yield chunk

    executor = A2AAgentExecutor(ServeOrchestrator(_PerRunHandler([])))
    first, second = RecordingEventQueue(), RecordingEventQueue()
    asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), first))
    asyncio.run(executor.execute(FakeRequestContext(user_input="查余额"), second))
    assert _completed_text(first.events) == "第一次的答案"
    assert _completed_text(second.events) == "第二次只有完成"


def test_the_answer_wins_over_the_completion_text():
    """终答块与带正文的完成信号都在 → COMPLETED 正文取终答，与存量
    `final_answer_chunk or final_answer_end` 的优先序一致。
    """
    events = _run_chunks([
        QueryChunk.of_final_answer("最终答案", event_type=QueryChunk.EVENT_FINAL_ANSWER_CHUNK),
        QueryChunk.of_final_answer("已受理", event_type=QueryChunk.EVENT_COMPLETED),
    ])
    assert _completed_text(events) == "最终答案"
