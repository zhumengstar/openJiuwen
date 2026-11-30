# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,redefined-outer-name


"""端侧工具待决集合的**守卫分支**（FEAT-009，多待决主路径判据的配套）。

主路径（两个调用一个等待点、逐个对号、对不上号在恢复前拒绝）由
`test_client_tool_multi_pending_e2e.py` 经真框架端到端判。本组补主路径走不到的分支，
每一条都判到该分支的**对外出口**：

- 入站执行器：本轮已失败或被取消时，收齐的端侧工具中断**不再**发等待事件
- 入站执行器：同一轮混有端侧工具中断与其他中断时，先发一个带全部交互项的等待点，续接时落失败终态
- 入站执行器：新任务首条消息就混用定向与不定向片段，照上游抛内部错误、一个事件都不入队
- 端侧工具轨：待决标识命中而工具名对不上时拒绝，不把结果交给另一个工具
- 待决项的解析：形态不合法一律拒绝（上游 `ClientToolRail.parsePending` 的四条）
- 找回待决集合：没有 `items` 的等待点退回单锚点形态；状态消息缺席时从历史里找回
- 框架中断的识别：只有带端侧工具类别标记的中断才算待决调用

期望值取自上游 `ClientToolRail` 的规则文本与本组自己构造的输入，不取自被测代码。
"""
from __future__ import annotations

import asyncio
import json
import re
from typing import Any, cast

import pytest

pytest.importorskip("openjiuwen")


from agent_runtime.application.active_streams import ActiveStreamRegistry  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.domain.interrupt_anchor import (  # noqa: E402
    PendingItemsMalformed,
    PendingToolCall,
    parse_pending_items,
    pending_calls_of,
)
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.tests.doubles import ConformingHandler, RecordingEventQueue  # noqa: E402


def _wait(call_id: str, tool_name: str) -> QueryChunk:
    """框架适配件产出的端侧工具中断帧：投影文本 + 锚点 + 待决调用。"""
    projection = json.dumps(
        {"tool_call_id": call_id, "tool_name": tool_name, "tool_args": "{}"}, sort_keys=True
    )
    return QueryChunk.of_interrupt(
        content=projection,
        interaction_id=call_id,
        pending_call=PendingToolCall(tool_call_id=call_id, tool_name=tool_name),
    )


def _item(call_id: str, tool_name: str) -> dict[str, Any]:
    """上游 `_interrupt.items[]` 的一项。"""
    return {"toolCallId": call_id, "toolName": tool_name, "context": {"_interrupt_kind": "client_tool"}}


# ── 入站执行器：已失败／被取消时不再挂起 ─────────────────────────────────────


@pytest.fixture
def anyio_backend():
    return "asyncio"


class _FakeRequestContext:
    """协议入口所需的最小请求上下文面；`message` 可为真实协议消息。"""

    def __init__(self, message: Any = None, current_task: Any = None) -> None:
        self.context_id = "ctx-guard"
        self.task_id = "task-guard"
        self.tenant = ""
        self.metadata: dict = {}
        self.current_task = current_task
        self.message = message

    def get_user_input(self, delimiter: str = "\n") -> str:
        if self.message is None:
            return "go"
        from a2a.helpers.proto_helpers import get_message_text

        return get_message_text(self.message, delimiter)


def test_a_cancel_while_client_tool_interrupts_are_held_does_not_reopen_the_wait():
    """本轮被取消时，收齐的端侧工具中断**不再**发等待事件。

    显式取消由取消端点先落取消态；此时再发等待事件会把它覆盖成「要求输入」——
    取消之后会话仍显示要求输入态，是此前修过的一类缺陷（执行器 `cancel` 的说明）。
    """
    from a2a.types.a2a_pb2 import TASK_STATE_INPUT_REQUIRED

    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    class _WaitsThenRunsOn(ConformingHandler):
        agent_id = "g"

        async def stream_query(self, request):
            yield _wait("call-A", "readFile")
            yield _wait("call-B", "getLocation")
            for i in range(1000):
                yield QueryChunk.of_event("thought", content=f"第{i}帧")
                await asyncio.sleep(0)

    registry = ActiveStreamRegistry()
    queue = RecordingEventQueue()

    async def go() -> None:
        executor = A2AAgentExecutor(
            ServeOrchestrator(_WaitsThenRunsOn(), streams=registry), agent_id="g"
        )
        task = asyncio.ensure_future(
            executor.execute(cast(Any, _FakeRequestContext()), cast(Any, queue))
        )
        for _ in range(50):
            await asyncio.sleep(0)
            if registry.active_count():
                break
        assert registry.active_count() == 1, "流没登记进在途表，取消打不到它"
        registry.cancel_all()
        await task

    asyncio.run(go())

    assert queue.events, "执行器一个事件都没发——本例是空转"
    states = [getattr(getattr(e, "status", None), "state", None) for e in queue.events]
    assert TASK_STATE_INPUT_REQUIRED not in states, f"取消之后仍发了等待事件：{states}"


# ── 入站执行器：同一轮混有端侧工具中断与其他中断 ─────────────────────────────


def test_mixed_targeting_on_a_new_task_raises_the_upstream_internal_error_before_any_event():
    """新任务（无现存 Task）的首条消息就混用定向与不定向片段 → 执行器抛内部错误
    「Agent execution failed: REMOTE_TOOL_INPUT_TARGET_MIXED」，**一个事件都不入队**，业务处理器不启动。

    端到端主路径（等待中的任务上混用、首条即混用、经总线控制面桥）在
    `test_client_tool_multi_pending_e2e.py`；本条判执行器交给协议库的那一刻：抛什么、入队了什么。

    **期望照上游 Java**（用户 2026-09-24 裁定「照 Java 回 -32603」）：`A2AAgentExecutor.execute`
    第一步 `toServeRequest` → `A2AProtocolAdapter.extractText` 抛
    `IllegalArgumentException("REMOTE_TOOL_INPUT_TARGET_MIXED")`，早于 `emitter.submit()`，
    所以上游执行器此时什么都没发；a2a-java 1.0.0.Final `DefaultRequestHandler` 执行体把它包成
    `new InternalError("Agent execution failed: " + 原文)`。

    **此前本条钉的是「不抛、按提交／执行中／失败入队」**——那是为避开 Python 协议库
    缓存执行器异常而与上游有意偏离的形态，用户裁定不接受，改回上游形态。
    """
    from a2a.types import SendMessageRequest
    from a2a.utils.errors import JSON_RPC_ERROR_CODE_MAP, A2AError
    from google.protobuf.json_format import ParseDict

    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    message = ParseDict(
        {"message": {
            "messageId": "m2", "contextId": "ctx-guard", "role": "ROLE_USER",
            "parts": [{"text": "RA", "metadata": {"toolCallId": "call-A"}}, {"text": "不定向"}],
        }},
        SendMessageRequest(),
    ).message
    handler = ConformingHandler()
    executor = A2AAgentExecutor(ServeOrchestrator(handler), agent_id="g")
    queue = RecordingEventQueue()

    with pytest.raises(A2AError) as raised:
        asyncio.run(executor.execute(cast(Any, _FakeRequestContext(message)), cast(Any, queue)))

    assert JSON_RPC_ERROR_CODE_MAP.get(type(raised.value)) == -32603, type(raised.value)
    assert raised.value.message == "Agent execution failed: REMOTE_TOOL_INPUT_TARGET_MIXED"
    assert queue.events == [], f"上游在 submit 之前就抛，本侧却入队了事件：{queue.events}"
    assert "stream_query" not in handler.calls, "混用片段仍启动了业务处理器"


# ── 端侧工具轨：待决标识命中而工具名对不上 ───────────────────────────────────


@pytest.mark.anyio
async def test_a_pending_call_whose_tool_name_changed_is_rejected_not_answered():
    """待决的 `call-A` 登记的是 `getLocation`，续接时框架执行的却是 `readFile` → 拒绝。

    上游 `ClientToolRail.beforeToolCall`：`Pending client tool identity mismatch`。
    放行的话，客户端为 `getLocation` 交回的位置会被当作 `readFile` 的文件内容交给 Agent。
    出口是框架的终止入口（带失败结果）、工具结果位保持空——不是把那份结果填进去。
    """
    from openjiuwen.core.session.interaction.interactive_input import InteractiveInput

    from agent_runtime.adapters.outbound.agentcore.client_tool_rail import ClientToolRail
    from agent_runtime.domain.client_tool_view import parse_client_tool_view
    from agent_runtime.domain.context import ServeRequest

    submitted = InteractiveInput()
    submitted.update("call-A", "位置：深圳")

    class _ToolCall:
        id = "call-A"
        name = "readFile"

    class _Inputs:
        tool_name = "readFile"
        tool_call = _ToolCall()
        tool_args = "{}"
        tool_result = None
        tool_msg = None

    class _Session:
        @staticmethod
        def get_session_id() -> str:
            return "ctx-guard"

    class _Ctx:
        def __init__(self) -> None:
            self.finish: Any = None
            self.session = _Session()
            self.inputs = _Inputs()
            self.extra: dict = {"_resume_user_input": submitted}

        def request_force_finish(self, result: Any) -> None:
            self.finish = result

    view = parse_client_tool_view(
        ServeRequest(conversation_id="ctx-guard", metadata={"clientTools": [{"name": "readFile"}]})
    )
    rail = ClientToolRail(
        conversation_id="ctx-guard", view=view, pending_calls={"call-A": "getLocation"}
    )
    ctx = _Ctx()

    await rail.before_tool_call(ctx)

    assert ctx.finish is not None and ctx.finish.get("status") == "failed", ctx.finish
    # 框架把强制结束结果的 `output` 作失败正文写出：必须是上游原文，任务终态与文案另由
    # 端到端判据 `test_a_pending_call_whose_tool_name_changed_fails_the_task_with_the_upstream_text` 判。
    assert (ctx.finish.get("output"), ctx.finish.get("result_type")) == (
        "Pending client tool identity mismatch", "error",
    ), ctx.finish
    assert ctx.inputs.tool_result is None, "工具名对不上仍把结果交给了这次调用"
    assert "_skip_tool" not in ctx.extra


# ── 待决项的解析：上游 parsePending 的每一条拒绝分支 ────────────────────────
#
# 期望文案逐字取自上游扩展实现 `ClientToolRail`（agent-solution `origin/common` 9d7bdaea，
# `common/agent-runtime-ext-java/.../ext/external/ClientToolRail.java`）：`parsePending` 的
# `"_interrupt must be an object"`、`"_interrupt.items must not be empty"`、
# `"Mixed interrupt kinds are not supported"`，`addPending` 的 `"Duplicate pending toolCallId: " + toolCallId`，
# `requireText` 的 `field + " must not be blank"`（`addPending` 先判 `toolCallId` 再判 `toolName`）。
# 这些文案会原样进 A2A 失败状态消息，故逐字断言，不只断言异常类型。


def _bare(call_id: Any, tool_name: Any) -> dict[str, Any]:
    """一项端侧工具待决项，标识与工具名取值由调用方原样给（可为空白、非字符串）。"""
    return {"toolCallId": call_id, "toolName": tool_name, "context": {"_interrupt_kind": "client_tool"}}


@pytest.mark.parametrize(
    ("items", "upstream_text"),
    [
        ([], "_interrupt.items must not be empty"),
        (
            [_item("call-A", "readFile"), {"toolCallId": "n1", "context": {"_interrupt_kind": "ask_user"}}],
            "Mixed interrupt kinds are not supported",
        ),
        ([_item("call-A", "readFile"), _item("call-A", "getLocation")], "Duplicate pending toolCallId: call-A"),
        ([_bare("", "readFile")], "toolCallId must not be blank"),
        ([_bare(None, "readFile")], "toolCallId must not be blank"),
        ([_bare("call-A", " ")], "toolName must not be blank"),
        # 两者都空白：上游先判标识，报的是标识那一条
        ([_bare(" ", "\t")], "toolCallId must not be blank"),
        # Java `Character.isWhitespace` 认的控制符（U+001F 单元分隔符），`str.strip` 不认
        ([_bare("\u001f", "readFile")], "toolCallId must not be blank"),
    ],
    ids=["empty", "mixed-kinds", "duplicate-id", "blank-id", "absent-id", "blank-tool-name",
         "both-blank-reports-id", "java-control-whitespace-id"],
)
def test_malformed_pending_items_are_rejected_with_the_upstream_text(items, upstream_text):
    """形态不合法的待决项一律拒绝，异常文本**整句**为上游原文。猜一个会把结果交给错的调用。"""
    with pytest.raises(PendingItemsMalformed, match=f"^{re.escape(upstream_text)}$"):
        parse_pending_items(items)


@pytest.mark.parametrize(
    "call_id",
    [" call-A ", "\u00a0", "\u0085", "\u202f"],
    ids=["padded", "nbsp", "next-line", "narrow-nbsp"],
)
def test_a_call_id_that_java_does_not_call_blank_is_kept_as_given(call_id):
    """标识的空白判定照 Java `String.isBlank`、收进集合的是**原值**（上游 `requireText` 返回未修剪的值）。

    `str.strip` 把不换行空格（U+00A0、U+202F）与 U+0085 当空白，Java `Character.isWhitespace` 不认；
    带首尾空格的标识在上游就是那个带空格的键，修剪后会与客户端定向交回的键对不上。
    """
    assert parse_pending_items([_bare(call_id, "readFile")]) == {call_id: "readFile"}


def test_a_non_list_is_a_caller_contract_error_not_an_upstream_rejection():
    """上游 `parsePending` 没有「items 必须是列表」这一条拒绝：不是列表就落到顶层判断。

    故 `parse_pending_items` 收到非列表是调用方违约（`TypeError`），不以待决项拒绝的身份对外；
    经 `pending_calls_of` 走时，非列表的 `items` 照上游落到「顶层是不是端侧工具项」。
    """
    with pytest.raises(TypeError):
        parse_pending_items("not-a-list")
    assert pending_calls_of({"items": "not-a-list"}) == {}
    assert pending_calls_of({**_item("call-A", "readFile"), "items": "not-a-list"}) == {"call-A": "readFile"}


def test_an_interrupt_value_that_is_not_an_object_is_rejected_like_parse_pending():
    """中断值缺席 → 空集合；在场却不是对象 → 拒绝「_interrupt must be an object」（上游 `parsePending` 两支）。"""
    assert pending_calls_of(None) == {}
    for value in ("x", ["call-A"], 1.0):
        with pytest.raises(PendingItemsMalformed, match=r"^_interrupt must be an object$"):
            pending_calls_of(value)


def test_a_stored_interrupt_that_is_not_an_object_resumes_as_no_pending_calls():
    """存储里的中断值不是对象 → 从 Task 找回的待决集合为空，续接照常进行。

    上游 `A2AAgentExecutor.interruptFrom`（agent-runtime-java `origin/develop` 41e8543b）在
    `metadata.get("_interrupt") instanceof Map` 不成立时返回 `Optional.empty()`，请求里不放
    `_interrupt`，`parsePending(null)` 得空集合——经 A2A 走不到「must be an object」那一支。
    """
    from a2a.types.a2a_pb2 import ROLE_AGENT, TASK_STATE_INPUT_REQUIRED, Message, Task, TaskStatus

    from agent_runtime.adapters.inbound.a2a.chunk_mapper import pending_calls_from_task

    for value in ("x", ["call-A"]):
        message = Message(message_id="m", role=ROLE_AGENT)
        message.metadata.update({"_interrupt": value})
        task = Task(id="t", status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED, message=message))
        assert pending_calls_from_task(task) == {}, value


@pytest.mark.parametrize(
    ("key", "targeted"),
    [("\u00a0", True), ("\u2007", True), ("\u202f", True), ("\u0085", True), (" call-A ", True),
     (" ", False), ("\t\n", False), ("\u3000", False), ("", False)],
    ids=["nbsp", "figure-space", "narrow-nbsp", "next-line", "padded", "space", "tab-newline",
         "ideographic-space", "empty"],
)
def test_a_target_key_is_judged_blank_like_java_and_kept_as_given(key, targeted):
    """定向键空白照 Java `String.isBlank`、归组用原值（上游 `A2AProtocolAdapter.extractText`：
    `toolCallId instanceof String && !toolCallId.isBlank()`，`grouped.computeIfAbsent(toolCallId, ...)`）。

    U+3000（表意空格）属 Zs，Java 与 Python 都算空白；前四个 Java 不算、`str.strip` 算。
    """
    from agent_runtime.domain.interrupt_anchor import targeted_results
    from agent_runtime.domain.message_part import KIND_TEXT, MessagePart

    part = MessagePart(kind=KIND_TEXT, text="r", metadata={"toolCallId": key})
    assert targeted_results([part]) == ({key: "r"} if targeted else {})


@pytest.mark.parametrize(
    ("number", "expected"),
    [(0, "0.0"), (1e23, "9.999999999999999E22"), (3.5302079177782963e25, "3.5302079177782962E25")],
)
def test_the_anchor_reads_a_numeric_call_id_the_same_way_as_the_pending_set(number, expected):
    """调用标识不是字符串时，锚点与待决集合取文本同一写法（上游 `stringValue` → `String.valueOf`，
    元数据经 Gson 解析数字为双精度，`0` 得 "0.0"）。此前锚点按 `str(... or "")` 把 `0` 读成空串。
    """
    from agent_runtime.domain.interrupt_anchor import recovery_point_of

    for interrupt in (_bare(number, "readFile"), {"items": [_bare(number, "readFile")]}):
        assert recovery_point_of(interrupt) == expected, interrupt
        assert list(pending_calls_of(interrupt)) == [expected], interrupt


def test_items_of_another_interrupt_kind_are_not_a_client_tool_wait():
    """全部是别的类别（用户交互、远端委派）→ 空集合：那不是端侧工具的等待，不归本特性管。"""
    assert parse_pending_items([{"toolCallId": "n1", "context": {"_interrupt_kind": "a2a_delegate"}}]) == {}


# ── 从 Task 找回待决集合 ───────────────────────────────────────────────────


def _agent_message(interrupt: dict[str, Any]) -> Any:
    from a2a.types.a2a_pb2 import ROLE_AGENT, Message

    message = Message(message_id="m", role=ROLE_AGENT)
    message.metadata.update({"_interrupt": interrupt})
    return message


def test_a_wait_point_without_items_yields_no_pending_set():
    """中断键里只有锚点（此前写入的 Task、非端侧工具的等待点）→ 空集合，调用方退回单锚点形态。"""
    from a2a.types.a2a_pb2 import TASK_STATE_INPUT_REQUIRED, Task, TaskStatus

    from agent_runtime.adapters.inbound.a2a.chunk_mapper import pending_calls_from_task

    task = Task(
        id="t",
        status=TaskStatus(
            state=TASK_STATE_INPUT_REQUIRED, message=_agent_message({"recovery_point_id": "call-A"})
        ),
    )

    assert pending_calls_from_task(task) == {}


def test_the_pending_set_is_found_in_history_when_the_status_carries_no_message():
    """状态消息缺席时从历史里倒序找最后一条带中断键的智能体消息——与找回锚点同一顺序。"""
    from a2a.types.a2a_pb2 import ROLE_USER, TASK_STATE_INPUT_REQUIRED, Message, Task, TaskStatus

    from agent_runtime.adapters.inbound.a2a.chunk_mapper import pending_calls_from_task

    older = _agent_message({"recovery_point_id": "call-OLD", "items": [_item("call-OLD", "readFile")]})
    newer = _agent_message({
        "recovery_point_id": "call-B",
        "items": [_item("call-A", "readFile"), _item("call-B", "getLocation")],
    })
    client = Message(message_id="u", role=ROLE_USER)
    client.metadata.update({"_interrupt": {"items": [_item("call-FORGED", "readFile")]}})
    task = Task(
        id="t",
        status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED),
        history=[older, newer, client],
    )

    assert pending_calls_from_task(task) == {"call-A": "readFile", "call-B": "getLocation"}


@pytest.mark.parametrize(
    ("interrupt", "pending", "anchor"),
    [
        # 单个待决：中断键就是上游交互项（`normalizeInterrupts` 单个时原样返回）
        (
            {"type": "__interaction__", "toolCallId": "call-A", "toolName": "readFile",
             "context": {"_interrupt_kind": "client_tool", "arguments": {}}},
            {"call-A": "readFile"},
            "call-A",
        ),
        # 多个待决：上游批量信封，锚点取最后一项
        (
            {"type": "__interaction__", "message": "interaction batch",
             "items": [_item("call-A", "readFile"), _item("call-B", "getLocation")]},
            {"call-A": "readFile", "call-B": "getLocation"},
            "call-B",
        ),
        # 此前写入的形态：锚点键 + 只有标识、工具名、类别标记的待决项
        (
            {"recovery_point_id": "call-B", "items": [_item("call-A", "readFile"), _item("call-B", "getLocation")]},
            {"call-A": "readFile", "call-B": "getLocation"},
            "call-B",
        ),
        # 非端侧工具的等待点：只有锚点
        ({"recovery_point_id": "ia-1"}, {}, "ia-1"),
        # 顶层是别的类别的交互项：不是端侧工具的等待，也不是锚点
        ({"type": "__interaction__", "toolCallId": "n1", "context": {"_interrupt_kind": "a2a_delegate"}}, {}, ""),
    ],
    ids=["single-interaction", "batch", "previous-items-shape", "anchor-only", "other-kind"],
)
def test_the_pending_set_and_anchor_are_read_from_every_written_shape(interrupt, pending, anchor):
    """待决集合与锚点从哪种写入形态都读得回（上游 `ClientToolRail.parsePending` 的两支，外加此前写入的形态）。

    上游 `parsePending`：带列表形态的 `items` 按列表取；否则顶层本身是端侧工具项就当单个待决；
    否则不是端侧工具的等待。锚点：有锚点键取它，端侧工具等待点取调用标识（多个取最后一个）。
    """
    from a2a.types.a2a_pb2 import TASK_STATE_INPUT_REQUIRED, Task, TaskStatus

    from agent_runtime.adapters.inbound.a2a.chunk_mapper import (
        pending_calls_from_task,
        recovery_point_from_task,
    )

    task = Task(id="t", status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED, message=_agent_message(interrupt)))

    assert pending_calls_from_task(task) == pending
    assert list(pending_calls_from_task(task)) == list(pending), "待决集合的顺序不是调用顺序"
    assert recovery_point_from_task(task) == anchor


def test_a_single_interaction_without_a_tool_name_is_rejected():
    """单个待决的交互项缺工具名 → 拒绝，文案为上游 `addPending`／`requireText` 原文，不猜。"""
    from a2a.types.a2a_pb2 import TASK_STATE_INPUT_REQUIRED, Task, TaskStatus

    from agent_runtime.adapters.inbound.a2a.chunk_mapper import pending_calls_from_task

    interrupt = {"toolCallId": "call-A", "context": {"_interrupt_kind": "client_tool"}}
    task = Task(id="t", status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED, message=_agent_message(interrupt)))

    with pytest.raises(PendingItemsMalformed, match=r"^toolName must not be blank$"):
        pending_calls_from_task(task)


# ── 框架中断的识别：只认带类别标记的 ─────────────────────────────────────────


def test_only_interrupts_marked_as_client_tool_become_pending_calls():
    """框架承接任何工具中断后产出的载荷都带调用标识与工具名；**只有端侧工具轨写了类别标记**。

    按字段面认会把执行前确认一类的中断也记成「等客户端交回工具结果」——续接时要求客户端
    为一个它从未收到过的工具请求交结果。
    """
    from openjiuwen.core.session.interaction.interaction import InteractionOutput
    from openjiuwen.core.session.stream.base import OutputSchema
    from openjiuwen.core.single_agent.interrupt.response import (
        InterruptRequest,
        ToolCallInterruptRequest,
    )

    from agent_runtime.adapters.outbound.agentcore.stream_adapter import OutputSchemaToChunk

    class _ToolCall:
        id = "call-A"
        name = "readFile"
        arguments = "{}"
        index = None

    def _frame(metadata: dict[str, Any]) -> Any:
        request = ToolCallInterruptRequest.from_tool_call(
            request=InterruptRequest(message="请确认", metadata=metadata), tool_call=_ToolCall()
        )
        return OutputSchema(type="__interaction__", index=0, payload=InteractionOutput(id="call-A", value=request))

    marked = OutputSchemaToChunk().map_one(_frame({"_interrupt_kind": "client_tool"}))
    confirm = OutputSchemaToChunk().map_one(_frame({"call_id": "call-A", "tool_name": "readFile"}))

    assert marked is not None and marked.pending_call == PendingToolCall("call-A", "readFile")
    assert confirm is not None and confirm.type == QueryChunk.TYPE_INTERRUPT
    assert confirm.pending_call is None
