# coding: utf-8
# 模块级 fixture 与判据形参同名是 pytest 的注入约定；替身模型挂到智能体的私有字段上是框架唯一的注入口。
# pylint: disable=redefined-outer-name,protected-access

"""端侧工具的定向续接不走远端委派批次：装了远端批次执行器，本地智能体照样被续上（FEAT-009 × FEAT-004）。

## 判什么

本地智能体自己挂起一次端侧工具调用；客户端执行完工具，照上游约定在续接消息的文本片段上用
`metadata.toolCallId` 指明这是哪一次调用的结果。部署同时装了远端批次执行器时，这条续接必须
交给本地智能体、Task 走到完成——**不得**被当成回应远端成员的定向输入，因为没有远端批次而被拒为
`REMOTE_BATCH_PARENT_MISMATCH`。判据读最终出口：对外 Task 的终态与状态消息正文、本地智能体
续接时拿到的结果、远端有没有被调用。

对照：本地智能体自己的中断**不是**端侧工具（例如等用户确认）时，同一条定向续接仍照上游拒为
`REMOTE_BATCH_PARENT_MISMATCH`——分流只认原 Task 上的中断类别，不凭定向输入猜。

## 期望值从哪来（不由被测代码推出）

- 上游核心实现 `openJiuwen/agent-runtime-java` `origin/develop` 4642486e：
  `A2AEnabledServeOrchestrator.tryResumePending`（流式）与 `syncResumePending`（非流式）第一步都是
  `isClientToolResume`——执行器从原 Task 恢复出的 `_interrupt` 为单项或 `items[]`、且类别标记
  `context._interrupt_kind` 全部为 `client_tool` 时直接把请求交给本地处理器，否则才调
  `RemoteInvocationBatchCoordinator.resume`；后者没有影子而带定向输入即
  `IllegalArgumentException("REMOTE_BATCH_PARENT_MISMATCH")`，原文就是失败状态消息的正文。
- 上游详设 `Feat-Func-009`（调用端侧工具响应）第 4.5.2 节与验收表「remote resume 回归」一行：
  只有全量 `client_tool` 的 `_interrupt` 旁路远端批次；缺失 `_interrupt` 时照旧探测，
  没有可信 `_interrupt` 却提交定向输入仍返回 `REMOTE_BATCH_PARENT_MISMATCH`。
- 等待点中断键的形态逐字取自上游：单个待决时中断键就是交互项本身（核心实现
  `JiuwenCoreAgentHandler.toInterruptData` 与 `normalizeInterrupts`：`type=__interaction__`、`index`、
  `payload`、`message`，框架从工具调用上提的 `toolCallId`、`toolName`），`message` 与 `context`
  取自扩展实现 `ClientToolRail.resolveInterrupt`（说明文字 `"Client tool invocation required: " + toolName`，
  `context` 为类别标记 `_interrupt_kind=client_tool` 与已解析的参数 `arguments`），不另写锚点；
  工具回复内容是本判据自己交回的文本。

## 装配

两组判据的本地侧都是本 runtime 装配出来的真 A2A 服务端（`create_a2a_app`），装了真的远端批次
执行器（`build_remote_batch_runner`，远端是另一个真 A2A 服务端，经真 a2a-sdk 客户端相连），
任务存储是真的 `InMemoryTaskStore`，定向输入由入站适配层从文本片段解析，与生产同一条路。

- 第一组的本地智能体是替身，直接产出「端侧工具调用的中断帧」，锁的是入站写锚点、执行器找回、
  编排层分流这三段；
- 第二组的本地智能体是**真的** agent-core `ReActAgent`，端侧工具由真的端侧工具轨拦下挂起，
  只有模型是脚本——锁的是类别标记从轨一路带到 Task 上这件事：轨不写标记、翻译件不认标记，
  第一组全绿而这一组照样红。

## 每条怎样会失败

- 编排层不先分流端侧工具的续接 → 两组的正向判据都红（失败、正文 `REMOTE_BATCH_PARENT_MISMATCH`）；
- 入站不把待决项写进中断键、或执行器不找回 → 同上，且第一组的锚点形态断言红；
- 轨不写类别标记、或翻译件不认 → 第二组红；
- 把分流扩大到非端侧工具的中断（例如凭「带了定向输入、本地有锚点」判）→ 对照红。
"""
from __future__ import annotations

from typing import Any

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")
pytest.importorskip("sse_starlette", reason="裸环境无 sse-starlette")


from agent_runtime.domain.interrupt_anchor import PendingToolCall  # noqa: E402
from agent_runtime.domain.result import QueryChunk  # noqa: E402

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend():
    return "asyncio"


#: 本地智能体挂起的那次端侧工具调用。
CALL_ID = "call-client-tool-1"
TOOL_NAME = "open_file"


# ── 翻译件：只凭类别标记认端侧工具的中断 ────────────────────────────────────


def _framework_interaction(metadata: dict) -> Any:
    """框架承接工具中断后产出的交互帧。

    形态为 `OutputSchema(type=__interaction__, payload=InteractionOutput(value=ToolCallInterruptRequest))`。
    """
    pytest.importorskip("openjiuwen")
    from openjiuwen.core.session.interaction.interaction import InteractionOutput  # noqa: PLC0415
    from openjiuwen.core.session.stream.base import OutputSchema  # noqa: PLC0415
    from openjiuwen.core.single_agent.interrupt.response import (  # noqa: PLC0415
        InterruptRequest,
        ToolCallInterruptRequest,
    )

    class _ToolCall:
        id = CALL_ID
        name = TOOL_NAME
        arguments = '{"path": "/bill"}'

    value = ToolCallInterruptRequest.from_tool_call(
        request=InterruptRequest(message="等待", metadata=metadata), tool_call=_ToolCall()
    )
    return OutputSchema(type="__interaction__", index=0, payload=InteractionOutput(id=CALL_ID, value=value))


def test_the_translator_marks_a_client_tool_interrupt_as_pending() -> None:
    """带类别标记（上游 `context._interrupt_kind=client_tool`）的工具中断 → 中断帧带待决调用。

    元数据取端侧工具轨写的形态（上游 `ClientToolRail.resolveInterrupt` 的 `context`：类别标记与参数）；
    待决调用一并带出写交互项所需的参数、说明文字与框架流输出序号。
    """
    from agent_runtime.adapters.outbound.agentcore.stream_adapter import (  # noqa: PLC0415
        OutputSchemaToChunk,
    )

    chunk = OutputSchemaToChunk().map_one(
        _framework_interaction({"_interrupt_kind": "client_tool", "arguments": {"path": "/bill"}})
    )

    assert chunk is not None and chunk.type == QueryChunk.TYPE_INTERRUPT
    pending = chunk.pending_call
    assert pending == PendingToolCall(tool_call_id=CALL_ID, tool_name=TOOL_NAME)
    assert (dict(pending.arguments), pending.message, pending.index) == ({"path": "/bill"}, "等待", 0), pending


def test_the_translator_does_not_mark_another_tool_interrupt_as_pending() -> None:
    """对照：同样带调用标识与工具名、但没有类别标记的工具中断（例如执行前确认）不是端侧工具。

    按字段面认会把它也记成端侧工具，续接时它就绕过了远端委派批次的判定。
    """
    from agent_runtime.adapters.outbound.agentcore.stream_adapter import (  # noqa: PLC0415
        OutputSchemaToChunk,
    )

    chunk = OutputSchemaToChunk().map_one(_framework_interaction({"call_id": CALL_ID, "tool_name": TOOL_NAME}))

    assert chunk is not None and chunk.type == QueryChunk.TYPE_INTERRUPT
    assert chunk.pending_call is None


# ── 读回：存储里各种写入形态的中断键都认 ─────────────────────────────────


#: 上游单个待决的端侧工具交互项（`JiuwenCoreAgentHandler.toInterruptData` 的键，`message` 与 `context`
#: 取自 `ClientToolRail.resolveInterrupt`）。
_ITEM_A = {
    "type": "__interaction__", "index": 0, "payload": None,
    "message": "Client tool invocation required: readFile",
    "context": {"_interrupt_kind": "client_tool", "arguments": {"path": "/a"}},
    "toolCallId": "call-A", "toolName": "readFile",
}
_ITEM_B = {
    "type": "__interaction__", "index": 1, "payload": None,
    "message": "Client tool invocation required: getLocation",
    "context": {"_interrupt_kind": "client_tool", "arguments": {}},
    "toolCallId": "call-B", "toolName": "getLocation",
}


@pytest.mark.parametrize(
    ("interrupt", "pending", "anchor"),
    [
        pytest.param(_ITEM_A, {"call-A": "readFile"}, "call-A", id="单个待决的交互项"),
        pytest.param(
            {"type": "__interaction__", "message": "interaction batch", "items": [_ITEM_A, _ITEM_B]},
            {"call-A": "readFile", "call-B": "getLocation"}, "call-B", id="多个待决的批量信封",
        ),
        pytest.param(
            {"recovery_point_id": "call-A", "items": [
                {"toolCallId": "call-A", "toolName": "readFile", "context": {"_interrupt_kind": "client_tool"}},
            ]},
            {"call-A": "readFile"}, "call-A", id="此前写入的锚点加待决项",
        ),
        pytest.param({"recovery_point_id": "local-confirm"}, {}, "local-confirm", id="一般等待点只有锚点"),
    ],
)
def test_a_stored_wait_point_is_read_back_in_every_written_shape(
    interrupt: dict, pending: dict, anchor: str
) -> None:
    """执行器从存储里的 Task 找回待决集合与续跑锚点（`pending_calls_from_task`／`recovery_point_from_task`）。

    期望值来源：上游 `ClientToolRail.parsePending`——带 `items` 列表按列表取（顺序即调用顺序），
    否则顶层是端侧工具项即单个待决，都不是即空集合；锚点有 `recovery_point_id` 取它，端侧工具等待点
    取调用标识、多个取最后一项（框架以工具调用标识作交互标识）。此前写入的 `{recovery_point_id, items}`
    仍在存储里的 Task 照常续接。待决集合非空即编排层交本地智能体的分流条件。
    """
    from a2a.types.a2a_pb2 import (  # noqa: PLC0415
        TASK_STATE_INPUT_REQUIRED,
        Message,
        Part,
        Role,
        Task,
        TaskStatus,
    )

    from agent_runtime.adapters.inbound.a2a.chunk_mapper import (  # noqa: PLC0415
        pending_calls_from_task,
        recovery_point_from_task,
    )

    message = Message(message_id="m-1", role=Role.ROLE_AGENT, parts=[Part(text="等待")])
    message.metadata.update({"_interrupt": interrupt})
    task = Task(id="t-1", context_id="ctx", status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED, message=message))

    found = pending_calls_from_task(task)
    assert list(found.items()) == list(pending.items()), found
    assert recovery_point_from_task(task) == anchor
