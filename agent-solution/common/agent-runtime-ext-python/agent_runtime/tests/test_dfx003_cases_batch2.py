# coding: utf-8

"""Feat-DFX-003b 第 12 章用例补齐（第二批）：T06、T63、T76、T90、T99、T100 中既有判据没有判到的格。

## 范围

详设第 12 章把 T03、T04、T06、T44、T63、T66、T85、T90、T99、T100、T101 标「待建」，但其中多数在子树里
已有真判据（见报告的对照表），本文件**只补既有判据没有判到的格**，不重复既有判据：

- **T06**（§12.2.1，§4.2.3）：每种原因形态经真 A2A 执行器都「信号均生效」且日志取对文本——既有判据
  只在领域对象上逐形态判提取规则，执行器上只跑了长字符串一种。
- **T63**（§12.2.5，§4.6.2）：总线入口「同 T56 的矩阵」里既有判据缺的格——挂起的是端侧工具类、问询类
  （无种类标记）、动作词未知、调用标识为空或全空白、请求不含确认片段；逐格断言是否受理、剥除、记警告、
  不抛错、按普通中断恢复。
- **T76**（§12.2.6，§4.8.1，§2.3.1 入站适配层）：护栏启用时 A2A、REST、总线三个入口绑定五字段；护栏未启用
  时不构造身份。既有 `test_register_then_read_by_conversation` 只判了登记表的读写。
- **T90**（§12.2.7，§2.2）：端侧工具被配为请求确认的真循环测量。
- **T99**（§12.2.7，§4.6.5，§11.3）：取消那一轮（取消接力格、处理器自产取消帧格）的响应元数据不回调，
  对照正常收尾回调一次；加 A2A 真往返。
- **T100**（§12.2.7，§11.3）：续接入口 `resume_query` 带两个回调的语义——回调恰一次且不继承首轮、协作式
  取消只报告不回调、并发调用各一份收集盒。

期望值取详设用例表「预期」列与所引节的原文，不由实现反推。真件优先：真 `create_a2a_app`／`create_rest_app`／
总线桥接、真 `ServeOrchestrator`、真受理件、真 `A2AAgentExecutor`、真 `ReActAgent` 与真端侧工具 Rail；
替身只替换智能体输出（处理器桩）与模型（脚本化）。
"""

from __future__ import annotations

import asyncio
import json
import logging
from typing import Any, cast

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")
pytest.importorskip("openjiuwen")

from a2a.types import TaskStatusUpdateEvent  # noqa: E402
from a2a.types.a2a_pb2 import TASK_STATE_CANCELED, TASK_STATE_COMPLETED  # noqa: E402

from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor  # noqa: E402
from agent_runtime.application.guardrail_confirmation import CONFIRM_KEY  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.interrupt_anchor import (  # noqa: E402
    CLIENT_TOOL_INTERRUPT_KIND,
    INTERRUPT_KIND_TOOL_PERMISSION_ASK,
)
from agent_runtime.domain.result import CANCEL_REASON_LOG, QueryChunk  # noqa: E402
from agent_runtime.domain.waiting.continuation import ResumeInput  # noqa: E402
from agent_runtime.ports.interrupt import InterruptReason  # noqa: E402
from agent_runtime.tests.doubles import (  # noqa: E402
    ConformingHandler,
    FakeRequestContext,
    RecordingEventQueue,
)
from agent_runtime.tests.test_dfx003_review_fixes import (  # noqa: E402
    CALL_ID,
    CANCEL_REASON,
    ScriptedTurnHandler,
    confirm_request,
    drain,
    guarded_handoff,
)

# ═══════════════════════════ T06 每种原因形态：信号均生效、日志取对文本 ═══════════════════════════


_LONG = "原" * 600


@pytest.mark.parametrize(
    ("payload", "expected_reason"),
    [
        pytest.param("裸字符串原因", "裸字符串原因", id="string"),
        pytest.param({"reason": "映射原因"}, "映射原因", id="mapping-nonempty"),
        pytest.param({"reason": ""}, "", id="mapping-empty-string"),
        pytest.param({"reason": None}, "", id="mapping-none"),
        pytest.param({}, "", id="mapping-missing-key"),
        pytest.param(["reason"], "", id="neither-string-nor-mapping"),
        pytest.param(_LONG, _LONG, id="long-string-not-truncated"),
    ],
)
def test_t06_every_reason_form_still_cancels_and_logs_its_text(caplog, payload: Any, expected_reason: str) -> None:
    """§12.2.1 T06：「字符串与映射的非空 `reason` 取其文本进日志；空串原样；`None`、缺键、其它类型记空串；
    长字符串原样进日志、不截断；日志含会话标识；……信号均生效」。

    经真 `A2AAgentExecutor` + 真 `ServeOrchestrator`（处理器桩产出该形态的取消帧）：每格 Task 都恰落一条取消终态、
    不补完成态，且恰一行信息级日志含会话标识、其「原因=」之后的文本逐字等于期望原因（不截断、空串原样）。
    日志整行的前后缀不作契约，只判详设点名的两项（会话标识与原因）。
    """
    caplog.set_level(logging.INFO, logger="agent_runtime")
    handler = ScriptedTurnHandler([QueryChunk(type=QueryChunk.TYPE_CANCEL, data=payload)])
    queue = RecordingEventQueue()

    context = FakeRequestContext(user_input="跑一下", task_id="task-t06", context_id="conv-t06")
    asyncio.run(A2AAgentExecutor(ServeOrchestrator(handler)).execute(cast(Any, context), cast(Any, queue)))

    states = [e.status.state for e in queue.events if isinstance(e, TaskStatusUpdateEvent)]
    assert states.count(TASK_STATE_CANCELED) == 1, f"取消信号没有生效（恰一条取消终态）：{states}"
    assert TASK_STATE_COMPLETED not in states, f"取消之后补了完成态：{states}"
    prefix = CANCEL_REASON_LOG.split("：", 1)[0]
    lines = [r.getMessage() for r in caplog.records if r.levelno == logging.INFO and prefix in r.getMessage()]
    assert len(lines) == 1, f"应恰记一条取消原因日志：{lines}"
    assert "conv-t06" in lines[0], f"日志里没有会话标识：{lines[0][:120]}"
    assert lines[0].rsplit("原因=", 1)[1] == expected_reason, lines[0][:200]


# ═══════════════════════════ T89 两类待决同轮：经处理器真入口拒收 ═══════════════════════════


class _RecordingRunner:
    """执行后端替身：记下交给框架的载荷，产一帧终答（真实 `OutputSchema` 形态）。"""

    def __init__(self) -> None:
        self.calls: list[Any] = []

    def run_agent_streaming(self, agent_id: str, inputs: Any, **_kwargs: Any) -> Any:
        from openjiuwen.core.session.stream.base import OutputSchema

        self.calls.append(inputs)

        async def _gen() -> Any:
            yield OutputSchema(type="answer", index=0, payload={"output": "续答", "result_type": "answer"})

        return _gen()

    def run_workflow_streaming(self, workflow_id: str, inputs: Any, **kwargs: Any) -> Any:
        return self.run_agent_streaming(workflow_id, inputs, **kwargs)

    async def start(self) -> None:
        return None


def _handler_resume(**resume_fields: Any) -> tuple[_RecordingRunner, list[QueryChunk]]:
    """续接请求经处理器公开入口 `AgentCoreHandler.stream_query` 走一遍；返回（执行后端替身，产出的帧）。"""
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler

    runner = _RecordingRunner()
    handler = AgentCoreHandler("agent-t89-b2", runner)
    request = ServeRequest(conversation_id="c-t89").for_resume(user_supplement="", **resume_fields)

    async def _drain() -> list[QueryChunk]:
        return [chunk async for chunk in handler.stream_query(request)]

    return runner, asyncio.run(_drain())


@pytest.mark.parametrize(
    "other_kind",
    [
        pytest.param(INTERRUPT_KIND_TOOL_PERMISSION_ASK, id="permission-ask"),
        # 没有种类标记的项照上游也算「不是端侧工具」（`ClientToolRail.parsePending`：
        # 有端侧工具项而并非全是端侧工具项 → `Mixed interrupt kinds are not supported`）。
        pytest.param("", id="unmarked"),
    ],
)
def test_t89_client_tool_result_while_a_permission_ask_is_pending_is_rejected(other_kind: str) -> None:
    """§4.6.4「待决项混杂（端侧工具项与权限确认项同轮）时，本篇在 `_build_resume_inputs` 新增的守卫使
    续接失败（`PendingItemsMalformed`），不做合并」；T89。

    端侧工具 `call-1` 待决并交回结果，同一等待点上权限确认 `call-2` 也待决、但这一轮**没给终局**
    （续接块没有 `confirmations`）。期望：错误帧正文为 `MIXED_PENDING_KINDS`，执行后端零调用。

    怎样才会失败：处理器构造续接输入时漏传 `permission_pending`，守卫看到的权限确认待决恒为空，
    混杂的续接被当成普通端侧工具续接交给框架。
    """
    from agent_runtime.domain.interrupt_anchor import MIXED_PENDING_KINDS

    runner, chunks = _handler_resume(
        keyed_results={"call-1": {"content": "done"}},
        pending_calls={"call-1": "some_tool"},
        permission_pending={"call-1": CLIENT_TOOL_INTERRUPT_KIND, "call-2": other_kind},
    )

    errors = [c.message for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert errors == [MIXED_PENDING_KINDS], f"混杂续接没有以拒收文案失败：{[(c.type, c.message) for c in chunks]}"
    assert runner.calls == [], f"拒收的续接仍交给了框架：{runner.calls}"


def test_t89_a_client_tool_resume_whose_wait_kinds_are_all_client_tool_still_resumes() -> None:
    """对照：真入口交来的待决种类映射是全种类的（`permission_pending_of` 不过滤），端侧工具等待点上
    它就是 `{调用标识: client_tool}`。只有端侧工具一类待决时守卫不得拒收，结果按调用标识定向交给框架。

    怎样才会失败：守卫只看「两张表都非空」，每一次端侧工具续接都被当成混杂拒掉。
    """
    runner, chunks = _handler_resume(
        keyed_results={"call-1": {"content": "done"}},
        pending_calls={"call-1": "some_tool"},
        permission_pending={"call-1": CLIENT_TOOL_INTERRUPT_KIND},
    )

    assert [c for c in chunks if c.type == QueryChunk.TYPE_ERROR] == [], chunks
    assert len(runner.calls) == 1, runner.calls
    assert "call-1" in getattr(runner.calls[0]["query"], "user_inputs", {}), runner.calls[0]


# ═══════════════════════════ T99 取消那一轮的响应元数据不回调 ═══════════════════════════

_META = {"resp_meta_sentinel": "S-99"}


def _cancel_turn_with_tail() -> list[QueryChunk]:
    """强制结束后的那一轮：终答 + 处理器交出的响应元数据尾帧（§4.6.5「若已注入响应元数据提供者，处理器
    照常交出尾帧」）。"""
    return [QueryChunk.of_final_answer("已取消本次任务。"), QueryChunk.of_response_metadata(dict(_META))]


def test_t99_the_relay_cancel_turn_does_not_call_back_response_metadata() -> None:
    """§12.2.7 T99 取消接力一格：尾帧不出现在输出里；取消帧在流尾；`on_response_metadata` 回调 0 次
    （§4.6.5「`_stream` 追加取消帧时盒记 `cancel_seen`，收尾处的 `_deliver_response_metadata` 因此不回调」）。
    """
    handler = ScriptedTurnHandler(_cancel_turn_with_tail())
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    ctx, resume = confirm_request("cancel", conversation_id="conv-t99-a")
    callbacks: list[dict] = []

    frames = asyncio.run(drain(orchestrator.resume_query(ctx, resume, on_response_metadata=callbacks.append)))

    assert not any(f.is_response_metadata for f in frames), "尾帧泄进了输出"
    assert frames[-1].type == QueryChunk.TYPE_CANCEL, [f.type for f in frames]
    assert callbacks == [], f"取消那一轮回调了响应元数据：{callbacks}"


def test_t99_a_handler_cancel_frame_turn_does_not_call_back_response_metadata() -> None:
    """T99 处理器自产取消帧一格：处理器流在取消帧之前交出尾帧 → 尾帧不出现、取消帧在流尾、回调 0 次。"""
    handler = ScriptedTurnHandler(
        [QueryChunk.of_final_answer("半截"), QueryChunk.of_response_metadata(dict(_META)),
         QueryChunk.of_cancel("执行方终止")]
    )
    orchestrator = ServeOrchestrator(handler)
    callbacks: list[dict] = []

    frames = asyncio.run(drain(orchestrator.stream_query(
        ServeRequest.of_text("跑", conversation_id="conv-t99-b"), on_response_metadata=callbacks.append)))

    assert not any(f.is_response_metadata for f in frames), "尾帧泄进了输出"
    assert frames[-1].type == QueryChunk.TYPE_CANCEL, [f.type for f in frames]
    assert callbacks == [], f"取消那一轮回调了响应元数据：{callbacks}"


def test_t99_the_non_streaming_cancel_turn_carries_no_response_metadata() -> None:
    """T99 非流式一面（§4.6.5「取消终态不携带响应元数据」；§4.2.4）：`query` 返回取消键与终答，`metadata` 为空。"""
    handler = ScriptedTurnHandler(_cancel_turn_with_tail())
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    ctx, resume = confirm_request("cancel", conversation_id="conv-t99-c")
    request = ctx.for_resume(user_supplement=resume.user_supplement, parts=resume.parts,
                             permission_pending=dict(resume.permission_pending))

    response = asyncio.run(orchestrator.query(request))

    assert response.result == {
        "role": "assistant", "content": "已取消本次任务。", "_cancel": {"reason": CANCEL_REASON},
    }, response.result
    assert response.metadata is None, f"取消那一轮的非流式响应带了响应元数据：{response.metadata}"


def test_t99_control_the_same_provider_calls_back_once_on_a_normal_turn() -> None:
    """T99 对照：同一提供者在正常收尾（受理为允许）的请求上回调 1 次。"""
    handler = ScriptedTurnHandler([QueryChunk.of_final_answer("执行完毕"), QueryChunk.of_response_metadata(dict(_META))])
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    ctx, resume = confirm_request("allow", conversation_id="conv-t99-d")
    callbacks: list[dict] = []

    frames = asyncio.run(drain(orchestrator.resume_query(ctx, resume, on_response_metadata=callbacks.append)))

    assert QueryChunk.TYPE_CANCEL not in [f.type for f in frames]
    assert callbacks == [_META], callbacks


# ═══════════════════════════ T100 续接入口带两个回调的语义 ═══════════════════════════


def test_t100_a_guarded_resume_calls_back_once_with_its_own_metadata() -> None:
    """§12.2.7 T100「续接轮回调恰一次且不继承首轮的元数据」：护栏启用、确认受理为允许的续接（`resume_query`
    转入同一条流）回调恰一次、值是续接轮自己的；再续接一轮不产尾帧时回调 0 次（不继承前面任何一轮）。
    """
    handler = ScriptedTurnHandler(
        [QueryChunk.of_final_answer("首轮"), QueryChunk.of_response_metadata({"turn": "first"})],
        [QueryChunk.of_final_answer("续接"), QueryChunk.of_response_metadata({"turn": "resume"})],
        [QueryChunk.of_final_answer("再续接")],
    )
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    first_cb: list[dict] = []
    resume_cb: list[dict] = []
    again_cb: list[dict] = []

    asyncio.run(drain(orchestrator.stream_query(ServeRequest.of_text("跑", conversation_id="conv-t100"),
                                                on_response_metadata=first_cb.append)))
    ctx, resume = confirm_request("allow", conversation_id="conv-t100")
    asyncio.run(drain(orchestrator.resume_query(ctx, resume, on_response_metadata=resume_cb.append)))
    asyncio.run(drain(orchestrator.resume_query(
        ServeRequest.of_text("再来", conversation_id="conv-t100"), ResumeInput(user_supplement="再来"),
        on_response_metadata=again_cb.append)))

    assert handler.received[1].resume_confirmations[CALL_ID]["approved"] is True, "确认没有被受理，格不成立"
    assert first_cb == [{"turn": "first"}], first_cb
    assert resume_cb == [{"turn": "resume"}], resume_cb
    assert again_cb == [], f"续接轮继承了前面轮次的元数据：{again_cb}"


def test_t100_a_cooperative_cancel_on_resume_reports_and_does_not_call_back() -> None:
    """T100「协作式取消时 `on_cooperative_cancel` 被报告、元数据不回调」（经 `resume_query`）：
    流在途时按会话取消（`cancel_active`，理由用户请求）。
    """
    entered = asyncio.Event()
    release = asyncio.Event()

    class _Blocking(ConformingHandler):
        async def stream_query(self, request):  # noqa: ANN001, ANN201
            yield QueryChunk.of_final_answer("一")
            entered.set()
            await release.wait()
            yield QueryChunk.of_response_metadata({"late": True})

    orchestrator = ServeOrchestrator(_Blocking(), confirmation_handoff=guarded_handoff())
    reported: list[Any] = []
    callbacks: list[dict] = []

    async def run() -> None:
        consumer = asyncio.create_task(drain(orchestrator.resume_query(
            ServeRequest.of_text("继续", conversation_id="conv-t100-c"), ResumeInput(user_supplement="继续"),
            on_cooperative_cancel=reported.append, on_response_metadata=callbacks.append)))
        await entered.wait()
        await orchestrator.cancel_active("conv-t100-c", reason=InterruptReason.USER_REQUEST)
        release.set()
        await consumer

    asyncio.run(run())

    assert reported and set(reported) == {InterruptReason.USER_REQUEST}, reported
    assert callbacks == [], f"协作式取消仍回调了元数据：{callbacks}"


def test_t100_concurrent_resume_queries_each_keep_their_own_box() -> None:
    """T100「盒每次入口调用一份，并发不串」（经 `resume_query`）：甲尾帧入盒后停住，乙整轮跑完，再放甲——
    各自的回调拿到各自的映射。
    """
    a_boxed = asyncio.Event()
    a_release = asyncio.Event()
    metas = {"conv-t100-a": {"who": "a"}, "conv-t100-b": {"who": "b"}}

    class _Interleaving(ConformingHandler):
        async def stream_query(self, request):  # noqa: ANN001, ANN201
            conv = request.conversation_id
            yield QueryChunk.of_final_answer(conv)
            yield QueryChunk.of_response_metadata(dict(metas.get(conv, {})))
            if conv == "conv-t100-a":
                a_boxed.set()
                await a_release.wait()

    orchestrator = ServeOrchestrator(_Interleaving(), confirmation_handoff=guarded_handoff())
    a_cb: list[dict] = []
    b_cb: list[dict] = []

    def resume(conv: str, sink: list) -> Any:
        return orchestrator.resume_query(ServeRequest.of_text("续", conversation_id=conv),
                                         ResumeInput(user_supplement="续"), on_response_metadata=sink.append)

    async def run() -> None:
        task_a = asyncio.create_task(drain(resume("conv-t100-a", a_cb)))
        await a_boxed.wait()
        await drain(resume("conv-t100-b", b_cb))
        assert a_cb == [] and not task_a.done(), "甲应停在尾帧入盒、尚未交出"
        a_release.set()
        await task_a

    asyncio.run(run())

    assert a_cb == [{"who": "a"}], a_cb
    assert b_cb == [{"who": "b"}], b_cb


# ═══════════════════════════ T57 续接时原请求那条用户消息同样剥除确认片段 ═══════════════════════════


def _confirm_fragments_in(request: ServeRequest) -> list:
    """请求里全部消息的片段中，数据带 `guardrail_confirm` 键的那些（任一条消息都算）。"""
    found = []
    for message in request.messages:
        for part in message.get(ServeRequest.MESSAGE_PARTS_KEY) or ():
            data = getattr(part, "data", None)
            if isinstance(data, dict) and CONFIRM_KEY in data:
                found.append(part)
    return found


@pytest.mark.parametrize("action", ["allow", "reject", "cancel"])
def test_t57_no_message_the_handler_receives_carries_a_confirm_part(action: str) -> None:
    """§4.6.3 清洗落点 ①：原请求最后一条用户消息里的 `guardrail_confirm` 片段同样剥除。

    续接请求由 `for_resume` 在原消息列表后追加一条，受理件只清追加的那条；原请求那条仍带
    确认片段时，处理器收到的消息列表里还读得到它，远端批次影子按 `_request_snapshot` 把全部
    消息存下时它也随之落存储。同一格断言受理成立（剥除发生在受理件读到确认之后），
    并断言调用方手里那份请求不被就地改动。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import _request_snapshot

    handler = ScriptedTurnHandler([QueryChunk.of_final_answer("ok")])
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    ctx, resume = confirm_request(action, conversation_id=f"conv-t57-{action}")

    asyncio.run(drain(orchestrator.resume_query(ctx, resume)))

    received = handler.received[0]
    assert len(received.messages) == 2, f"前置：续接请求在原消息后追加一条：{received.messages}"
    assert _confirm_fragments_in(received) == [], f"处理器收到的消息里仍有确认片段：{received.messages}"
    snapshot = json.dumps(_request_snapshot(received), ensure_ascii=False)
    assert CONFIRM_KEY not in snapshot, f"远端批次影子会存下确认载荷：{snapshot}"
    confirmations = received.metadata[ServeRequest.RESUME_META_KEY].get("confirmations") or {}
    assert CALL_ID in confirmations, f"受理不成立：{confirmations}"
    assert _confirm_fragments_in(ctx), "调用方手里那份请求被就地改动了"
