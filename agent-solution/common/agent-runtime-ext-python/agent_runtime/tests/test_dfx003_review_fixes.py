# coding: utf-8

"""Feat-DFX-003b 检视修复的确定性判据：RD3-1、RD3-2（提交 469a864b5）与 RD3-4、RD3-5（提交 0f59b485b）。

## 每条判据钉住什么

- **RD3-1 取消接力与强制结束**（详设 §4.6.5、§4.5.8，§2.1 C11、C14）：用户在确认处选「取消」，
  受理结论为取消；这一轮正常收尾后编排器在流尾补发一帧取消（原因串取详设原文
  `cancelled at a guardrail confirmation`），非流式 `query` 聚合为
  `{"role": "assistant", "content": 终答, "_cancel": {"reason": ...}}`（照上游保留终答）；
  护栏子类对带取消标记的恢复输入在父类拒绝之后请求强制结束，结果逐字为
  `{"output": "已取消本次任务。", "result_type": "answer"}`。对照：纯拒绝既不补发也不强制结束；
  本轮已出现中断帧或错误帧时不补发（§4.6.5 的三项条件）。
- **RD3-2 文本通道封堵覆盖续接块**（§4.6.6，§2.1 C20，§4.10 H7）：护栏启用、续接轮文本恰为确认形
  JSON（`{"approved": true, "auto_confirm": true}`）时，续接块的 `user_supplement` 同样置空，交给
  框架的 `query` 为空，会话不记自动确认。对照：护栏未启用时不动（§4.6.6「未启用时不动」）。
- **RD3-4 工作区根进引擎**（§4.3.3、§2.3.1）：`build_guardrail_wiring` 装配出的引擎带
  `workspace_root`，`file-guard` 守护的路径被拒。
- **RD3-5 shell 名展开为引擎认得的全部名字**（§4.3.5，§2.1 C23）：`tools.bash: deny` 与
  `rules.*.tools: [bash]` 对 `execute_cmd`、`mcp_exec_command`、`create_terminal`、`exec_command`
  执行 `rm -rf` 都拒绝。

## 边界

能走真件的都走真件：真 `ServeOrchestrator` 与真受理件（`GuardrailConfirmationHandoff` +
`PermissionConfirmAcceptor`）、真 `build_guardrail_wiring`（经 `ConfigLoader` 读 YAML）、真
`GuardedPermissionRail` 走真父类 `PermissionInterruptRail.before_tool_call`、真框架
`AgentCallbackContext`；真循环格用真 `ReActAgent` + 脚本化模型 + 真 `AgentCoreHandler`。替身只替换
模型（脚本化）与编排层格里的处理器（不可控的智能体输出）。

期望值一律取自详设原文（节号见各函数文档串），不由实现反推。
"""

from __future__ import annotations

import asyncio
import json
import uuid
from pathlib import Path
from typing import Any

import pytest

pytest.importorskip("openjiuwen")

from openjiuwen.core.foundation.llm.schema.tool_call import ToolCall  # noqa: E402
from openjiuwen.core.single_agent.interrupt.state import RESUME_USER_INPUT_KEY  # noqa: E402
from openjiuwen.core.single_agent.rail.base import (  # noqa: E402
    AgentCallbackContext,
    ToolCallInputs,
)

from agent_runtime.adapters.outbound.agentcore.guardrail.acceptor import (  # noqa: E402
    PermissionConfirmAcceptor,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.engine import (  # noqa: E402
    CapturingPermissionEngine,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.rail import (  # noqa: E402
    GuardedPermissionRail,
)
from agent_runtime.adapters.outbound.agentcore.handler import (  # noqa: E402
    AgentCoreHandler,
    _interactive_input_type,
)
from agent_runtime.application.guardrail_confirmation import (  # noqa: E402
    GuardrailConfirmationHandoff,
)
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.bootstrap.config.guardrail_wiring import (  # noqa: E402
    build_guardrail_wiring,
)
from agent_runtime.bootstrap.config.loader import (  # noqa: E402
    ConfigLoader,
    ConfigSource,
    SourceKind,
)
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.message_part import KIND_DATA, MessagePart  # noqa: E402
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.domain.waiting.continuation import ResumeInput  # noqa: E402
from agent_runtime.tests.doubles import ConformingHandler  # noqa: E402

#: 详设 §4.6.5 原文：补发的取消帧原因。
CANCEL_REASON = "cancelled at a guardrail confirmation"
#: 详设 §4.5.8、§12.2 T49 原文：取消那一轮的强制结束结果。
FORCE_FINISH_RESULT = {"output": "已取消本次任务。", "result_type": "answer"}
#: 权限确认中断的种类标记（§4.5.7；待决清单里的值）。
PERMISSION_ASK = "tool_permission_ask"
CALL_ID = "call-1"
#: 确认形 JSON（§4.6.6 四个键里的两个；检视 RD3-2 的复现文本）。
CONFIRM_LIKE_TEXT = json.dumps({"approved": True, "auto_confirm": True})
#: 自动确认在框架会话里的状态键（框架常量，非 runtime 实现）。
_AUTO_CONFIRM_STATE_KEY = "__interrupt_auto_confirm__"


# ═══════════════════════════ 公用构件 ═══════════════════════════


def guarded_handoff() -> GuardrailConfirmationHandoff:
    """护栏启用时装配根给编排器的受理件形态（§4.6.4、§4.6.6：带受理实现、封堵文本通道）。"""
    return GuardrailConfirmationHandoff(acceptor=PermissionConfirmAcceptor(), close_text_channel=True)


class ScriptedTurnHandler(ConformingHandler):
    """编排层格的处理器替身：每次 `stream_query` 交出预设帧序列，并记下收到的请求。

    只替换「智能体这一轮产出什么」这一不可控面；编排层、受理件、聚合内核都是真件。
    """

    agent_id = "dfx003-stub"
    priority = 0

    def __init__(self, *turns: list[QueryChunk]) -> None:
        super().__init__()
        self._turns = [list(t) for t in turns]
        self.received: list[ServeRequest] = []

    async def stream_query(self, request: ServeRequest):  # noqa: ANN201
        self.received.append(request)
        frames = self._turns.pop(0) if self._turns else [QueryChunk.of_final_answer("ok")]
        for frame in frames:
            yield frame

    async def start(self) -> None:
        return None

    async def stop(self) -> None:
        return None


def confirm_parts(action: str, tool_call_id: str = CALL_ID) -> tuple[MessagePart, ...]:
    """真客户端形态：占位文本片段 + `guardrail_confirm` 数据片段（§4.6.3、T91）。"""
    return (
        MessagePart(text=action),
        MessagePart(
            kind=KIND_DATA,
            data={"guardrail_confirm": {"tool_call_id": tool_call_id, "action": action}},
        ),
    )


def confirm_request(action: str, *, conversation_id: str) -> tuple[ServeRequest, ResumeInput]:
    """续接请求与续接输入：待决清单里 `CALL_ID` 是权限确认（§4.6.2 三条来路全过）。"""
    parts = confirm_parts(action)
    ctx = ServeRequest.of_parts(action, parts=parts, conversation_id=conversation_id)
    resume = ResumeInput(
        user_supplement=action, parts=parts, permission_pending={CALL_ID: PERMISSION_ASK}
    )
    return ctx, resume


async def drain(stream: Any) -> list[QueryChunk]:
    return [chunk async for chunk in stream]


def load_config(tmp_path: Path, body: str) -> RuntimeConfig:
    """真加载器读真 YAML（文件根前缀 `openjiuwen.service` 由加载器剥除，§6.1）。"""
    path = tmp_path / f"runtime-{uuid.uuid4().hex[:6]}.yaml"
    path.write_text(body, encoding="utf-8")
    return ConfigLoader().load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, str(path)),))


def guardrail_yaml(fragment: str) -> str:
    """把护栏段正文（已按 6 格缩进）包进完整配置文件。"""
    return "openjiuwen:\n  service:\n    guardrail:\n      enabled: true\n" + fragment


def real_tool_ctx(tool_name: str, arguments: dict[str, Any], *, resume_input: Any = None) -> AgentCallbackContext:
    """真框架回调上下文（`AgentCallbackContext` + `ToolCallInputs`），可带按调用定向的恢复输入。"""
    call = ToolCall(id=CALL_ID, type="function", name=tool_name, arguments=json.dumps(arguments), index=0)
    extra: dict[str, Any] = {}
    if resume_input is not None:
        interactive = _interactive_input_type()()
        interactive.update(CALL_ID, resume_input)
        extra[RESUME_USER_INPUT_KEY] = interactive
    return AgentCallbackContext(
        agent=None,
        inputs=ToolCallInputs(tool_call=call, tool_name=tool_name, tool_args=arguments),
        extra=extra,
    )


def was_rejected(ctx: AgentCallbackContext) -> bool:
    """父类 `_skip_tool` 的可观测结果：工具被跳过且结果是拒绝文本。"""
    return bool(ctx.extra.get("_skip_tool")) and str(ctx.inputs.tool_result).startswith("[PERMISSION_")


# ═══════════════════════════ RD3-1 取消接力（编排层） ═══════════════════════════


def test_rd3_1_a_cancel_confirmation_appends_one_cancel_frame_at_the_end_of_the_stream() -> None:
    """§4.6.5：受理为取消、本轮正常收尾 → 流尾补发恰一帧取消，原因为详设原文。

    处理器替身模拟强制结束后的那一轮：只交出终答 `已取消本次任务。`（§4.6.5「取消那一轮的帧序」）。
    怎样才会失败：取消接力删去（检视 RD3-1 实测帧类型只有 `['chunk']`）。
    """
    handler = ScriptedTurnHandler([QueryChunk.of_final_answer("已取消本次任务。")])
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    ctx, resume = confirm_request("cancel", conversation_id="conv-rd31-a")

    frames = asyncio.run(drain(orchestrator.resume_query(ctx, resume)))

    types = [f.type for f in frames]
    assert types[-1] == QueryChunk.TYPE_CANCEL, f"流尾不是取消帧：{types}"
    assert types.count(QueryChunk.TYPE_CANCEL) == 1, f"取消帧不止一帧：{types}"
    assert frames[-1].data.get("reason") == CANCEL_REASON, frames[-1].data
    # 终答先于取消帧（§4.6.5 帧序）：产物事件照常产出。
    assert types[0] == QueryChunk.TYPE_CHUNK and frames[0].data.get("content") == "已取消本次任务。"
    # 受理件确实把确认受理为取消、交给了处理器（不是受理件之外的另一条路补的帧）。
    assert handler.received[0].resume_confirmations[CALL_ID]["cancel"] is True


def test_rd3_1_a_cancel_confirmation_makes_the_non_streaming_query_return_the_cancel_key() -> None:
    """§4.6.5 末句非流式聚合同理带取消键；§4.2.4 保留键映射，取消那一轮的终答照上游保留在 `content`。

    怎样才会失败：取消接力删去（检视 RD3-1 实测 `query().result = '好的，已停止。'`）。
    """
    handler = ScriptedTurnHandler([QueryChunk.of_final_answer("已取消本次任务。")])
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    ctx, resume = confirm_request("cancel", conversation_id="conv-rd31-b")
    request = ctx.for_resume(
        user_supplement=resume.user_supplement,
        parts=resume.parts,
        permission_pending=dict(resume.permission_pending),
    )

    response = asyncio.run(orchestrator.query(request))

    assert response.result == {
        "role": "assistant", "content": "已取消本次任务。", "_cancel": {"reason": CANCEL_REASON},
    }, response.result


def test_rd3_1_a_plain_reject_appends_no_cancel_frame() -> None:
    """对照（§2.1 C11）：拒绝不终止 Task——同一帧序列下纯拒绝不补发取消帧，聚合给正文。"""
    handler = ScriptedTurnHandler(
        [QueryChunk.of_final_answer("好的，不执行。")], [QueryChunk.of_final_answer("好的，不执行。")]
    )
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    ctx, resume = confirm_request("reject", conversation_id="conv-rd31-c")

    frames = asyncio.run(drain(orchestrator.resume_query(ctx, resume)))
    request = ctx.for_resume(
        user_supplement=resume.user_supplement, parts=resume.parts,
        permission_pending=dict(resume.permission_pending),
    )
    response = asyncio.run(orchestrator.query(request))

    assert QueryChunk.TYPE_CANCEL not in [f.type for f in frames], [f.type for f in frames]
    assert handler.received[0].resume_confirmations[CALL_ID]["cancel"] is False
    assert response.result == "好的，不执行。", response.result


@pytest.mark.parametrize(
    "turn",
    [
        pytest.param([QueryChunk.of_interrupt(content="又要确认", interaction_id="call-2")], id="interrupt"),
        pytest.param([QueryChunk.of_error("炸了")], id="error"),
    ],
)
def test_rd3_1_no_cancel_frame_when_the_turn_already_decided_the_task(turn: list[QueryChunk]) -> None:
    """§4.6.5 补发条件之一：本轮出现过中断帧或错误帧时 Task 去向已定，取消不覆盖它，不补发。"""
    handler = ScriptedTurnHandler(turn)
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    ctx, resume = confirm_request("cancel", conversation_id=f"conv-rd31-{turn[0].type}")

    frames = asyncio.run(drain(orchestrator.resume_query(ctx, resume)))

    assert [f.type for f in frames] == [turn[0].type], [f.type for f in frames]


# ═══════════════════════════ RD3-1 强制结束（适配子类） ═══════════════════════════


def _cancel_input() -> dict[str, Any]:
    """受理件对 `action: cancel` 的真实产出（§4.6.3），不手写三键。"""
    accepted = PermissionConfirmAcceptor().accept({"tool_call_id": CALL_ID, "action": "cancel"})
    assert accepted is not None
    from dataclasses import asdict  # noqa: PLC0415

    return asdict(accepted[CALL_ID])


def _ask_rail() -> GuardedPermissionRail:
    config = {"enabled": True, "schema": "tiered_policy", "permission_mode": "normal",
              "approval_overrides": [], "tools": {"bash": "ask"}}
    return GuardedPermissionRail(config=dict(config), engine=CapturingPermissionEngine(dict(config)))


@pytest.mark.parametrize("form", ["mapping", "json_string"])
def test_rd3_1_the_rail_requests_force_finish_on_a_cancel_resume_input(form: str) -> None:
    """§4.5.8：恢复输入带取消标记（映射与 JSON 字符串两形态，§12.2 T49）→ 父类拒绝之后请求强制结束，
    结果逐字为 `{"output": "已取消本次任务。", "result_type": "answer"}`；工具被跳过。

    走真父类 `PermissionInterruptRail.before_tool_call` 与真 `AgentCallbackContext`。
    怎样才会失败：子类不调 `request_force_finish`（检视 RD3-1 实测 0 次）；结果类型写 `canceled`。
    """
    value: Any = _cancel_input()
    assert value["cancel"] is True
    if form == "json_string":
        value = json.dumps(value)
    ctx = real_tool_ctx("bash", {"command": "ls -la /"}, resume_input=value)

    asyncio.run(_ask_rail().before_tool_call(ctx))

    assert was_rejected(ctx), (ctx.extra, ctx.inputs.tool_result)
    assert ctx.has_force_finish_request, "带取消标记的恢复输入没有请求强制结束"
    assert ctx.consume_force_finish().result == FORCE_FINISH_RESULT


def test_rd3_1_the_rail_does_not_force_finish_on_a_plain_reject() -> None:
    """对照（§4.5.8 只对取消标记；C11 拒绝不终止 Task）：纯拒绝跳过工具但不请求强制结束。"""
    accepted = PermissionConfirmAcceptor().accept({"tool_call_id": CALL_ID, "action": "reject"})
    from dataclasses import asdict  # noqa: PLC0415

    ctx = real_tool_ctx("bash", {"command": "ls -la /"}, resume_input=asdict(accepted[CALL_ID]))

    asyncio.run(_ask_rail().before_tool_call(ctx))

    assert was_rejected(ctx)
    assert not ctx.has_force_finish_request, "纯拒绝被当成取消、请求了强制结束"


# ═══════════════════════════ RD3-2 文本通道封堵（续接块） ═══════════════════════════


class _PayloadRecordingRunner:
    """执行后端替身：记下处理器交给框架的载荷，产一帧终答（真实 `OutputSchema` 形态）。"""

    def __init__(self) -> None:
        self.calls: list[Any] = []

    def run_agent_streaming(self, agent_id: str, inputs: Any, **_kwargs: Any) -> Any:  # noqa: ARG002
        from openjiuwen.core.session.stream.base import OutputSchema  # noqa: PLC0415

        self.calls.append(inputs)

        async def _gen() -> Any:
            yield OutputSchema(type="answer", index=0, payload={"output": "ok", "result_type": "answer"})

        return _gen()

    def run_workflow_streaming(self, workflow_id: str, inputs: Any, **kwargs: Any) -> Any:
        return self.run_agent_streaming(workflow_id, inputs, **kwargs)

    @staticmethod
    async def start() -> None:
        return None


def _resume_payload_of(request: ServeRequest) -> dict[str, Any]:
    """处理器续接分支交给框架的载荷：经处理器的公开入口 `stream_query` 跑一遍这个续接请求，
    读执行后端替身收到的那份（续接输入由处理器自己从请求构造，不在测试里手拼）。
    """
    runner = _PayloadRecordingRunner()
    handler = AgentCoreHandler("agent-rd3-2", runner)

    async def _drain() -> list[QueryChunk]:
        return [chunk async for chunk in handler.stream_query(request)]

    chunks = asyncio.run(_drain())
    assert len(runner.calls) == 1, [(c.type, c.data) for c in chunks]
    return runner.calls[0]


def test_rd3_2_a_confirm_like_json_in_the_resume_supplement_is_sealed() -> None:
    """§4.6.6：护栏启用时最后一条消息正文与 `_resume.user_supplement` 中整段恰为确认形 JSON 的内容都置空；
    交给框架的 `query` 为空。

    怎样才会失败：只清正文不清续接块（检视 RD3-2 实测 `resume_user_supplement` 与交框架的 `query`
    都是原文）。
    """
    handler = ScriptedTurnHandler([QueryChunk.of_final_answer("ok")])
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    ctx = ServeRequest.of_text(CONFIRM_LIKE_TEXT, conversation_id="conv-rd32-a")
    resume = ResumeInput(user_supplement=CONFIRM_LIKE_TEXT, permission_pending={CALL_ID: PERMISSION_ASK})

    asyncio.run(drain(orchestrator.resume_query(ctx, resume)))

    got = handler.received[0]
    assert got.last_user_query() == "", got.last_user_query()
    assert got.resume_user_supplement == "", got.resume_user_supplement
    assert _resume_payload_of(got)["query"] == "", _resume_payload_of(got)


def test_rd3_2_the_sealed_query_does_not_record_auto_confirm_in_the_session() -> None:
    """§4.10 H7「关闭：`auto_confirm` 与 `persist_allow` 恒假」：交框架的 query 经真 `GuardedPermissionRail`
    恢复分支判定后不放行，且会话里不记自动确认；同会话再调同名工具仍请求确认。

    怎样才会失败：续接块不封堵时，原文被框架当确认消费——放行并把 `auto_confirm` 写进会话
    （检视 RD3-2 实测会话状态 `{'__interrupt_auto_confirm__': {'read_file': True}}`）。
    """
    from types import SimpleNamespace  # noqa: PLC0415

    from openjiuwen.harness.rails.interrupt.interrupt_base import ApproveResult  # noqa: PLC0415

    handler = ScriptedTurnHandler([QueryChunk.of_final_answer("ok")])
    orchestrator = ServeOrchestrator(handler, confirmation_handoff=guarded_handoff())
    ctx = ServeRequest.of_text(CONFIRM_LIKE_TEXT, conversation_id="conv-rd32-b")
    resume = ResumeInput(user_supplement=CONFIRM_LIKE_TEXT, permission_pending={CALL_ID: PERMISSION_ASK})
    asyncio.run(drain(orchestrator.resume_query(ctx, resume)))
    query = _resume_payload_of(handler.received[0])["query"]

    config = {"enabled": True, "schema": "tiered_policy", "permission_mode": "normal",
              "approval_overrides": [], "tools": {"read_file": "ask"}}
    rail = GuardedPermissionRail(config=dict(config), engine=CapturingPermissionEngine(dict(config)))
    state: dict[str, Any] = {}
    session = SimpleNamespace(get_state=state.get, update_state=state.update)
    framework_ctx = SimpleNamespace(session=session, extra={}, inputs=SimpleNamespace())
    call = SimpleNamespace(id=CALL_ID, name="read_file", arguments=json.dumps({"file_path": "/etc/hostname"}))

    decision = asyncio.run(rail.resolve_interrupt(ctx=framework_ctx, tool_call=call, user_input=query))

    assert not isinstance(decision, ApproveResult), f"封堵后的 query 仍被当确认放行：{type(decision).__name__}"
    assert _AUTO_CONFIRM_STATE_KEY not in state, f"会话记下了自动确认：{state}"
    call2 = SimpleNamespace(id="call-2", name="read_file", arguments=json.dumps({"file_path": "/etc/shadow"}))
    again = asyncio.run(
        rail.resolve_interrupt(ctx=framework_ctx, tool_call=call2, user_input=None, auto_confirm_config=None)
    )
    assert not isinstance(again, ApproveResult), "同会话后续同名工具被自动放行"


def test_rd3_2_a_disabled_guardrail_leaves_the_resume_supplement_untouched() -> None:
    """对照（§4.6.6「未启用时不动」；T62）：缺省「仅剥除」受理件下，同一文本逐字交到处理器。"""
    handler = ScriptedTurnHandler([QueryChunk.of_final_answer("ok")])
    orchestrator = ServeOrchestrator(handler)
    ctx = ServeRequest.of_text(CONFIRM_LIKE_TEXT, conversation_id="conv-rd32-c")
    resume = ResumeInput(user_supplement=CONFIRM_LIKE_TEXT, permission_pending={CALL_ID: PERMISSION_ASK})

    asyncio.run(drain(orchestrator.resume_query(ctx, resume)))

    assert handler.received[0].resume_user_supplement == CONFIRM_LIKE_TEXT
    assert _resume_payload_of(handler.received[0])["query"] == CONFIRM_LIKE_TEXT


# ═══════════════════════════ RD3-4 工作区根进引擎 ═══════════════════════════


def _file_guard_yaml(workspace: Path, secret: Path) -> str:
    return guardrail_yaml(
        "      defaults: allow\n"
        "      file-guard:\n"
        "        secret:\n"
        f"          path: {secret}\n"
        "          read: deny\n"
        "          write: deny\n"
        f"      workspace-root: {workspace}\n"
    )


def test_rd3_4_the_assembled_rail_denies_a_guarded_path(tmp_path: Path) -> None:
    """§4.3.3：工作区根必须作为构造参数传给捕获型引擎；经 `build_guardrail_wiring` 装配出的护栏 Rail
    对 `file-guard` 守护路径的读取判拒绝。对照：同一工作区里未列出的路径按作者 `defaults: allow` 放行
    （§4.3.3「未列出的路径走作者的默认动作」）。

    怎样才会失败：装配时不传 `workspace_root`（检视 RD3-4 实测守护路径 `-> allow`）。
    """
    workspace = tmp_path / "ws"
    workspace.mkdir()
    secret = workspace / "secret.pem"
    wiring = build_guardrail_wiring(load_config(tmp_path, _file_guard_yaml(workspace, secret)))
    rail = wiring.installer.rail

    guarded = real_tool_ctx("read_file", {"file_path": str(secret)})
    asyncio.run(rail.before_tool_call(guarded))
    plain = real_tool_ctx("read_file", {"file_path": str(workspace / "notes.txt")})
    asyncio.run(rail.before_tool_call(plain))

    assert was_rejected(guarded), f"守护路径未被拒绝：{guarded.inputs.tool_result!r}"
    assert not plain.extra.get("_skip_tool"), f"未列出的路径被误拒：{plain.inputs.tool_result!r}"


# ═══════════════════════════ RD3-5 shell 名展开 ═══════════════════════════


_SHELL_NAMES = ("bash", "execute_cmd", "mcp_exec_command", "create_terminal", "exec_command")


@pytest.mark.parametrize("tool_name", _SHELL_NAMES)
def test_rd3_5_tools_bash_deny_covers_every_shell_name(tmp_path: Path, tool_name: str) -> None:
    """§4.3.5、C23：`tools.bash: deny` 展开为引擎认得的全部 shell 名，任一 shell 名执行 `rm -rf` 都拒绝。

    怎样才会失败：转换器只做一对一映射（检视 RD3-5 实测 `execute_cmd`、`mcp_exec_command`、
    `create_terminal`、`exec_command` 都 `-> allow`）。
    """
    yaml_body = guardrail_yaml("      defaults: allow\n      tools:\n        bash: deny\n")
    rail = build_guardrail_wiring(load_config(tmp_path, yaml_body)).installer.rail
    ctx = real_tool_ctx(tool_name, {"command": "rm -rf /x"})

    asyncio.run(rail.before_tool_call(ctx))

    assert was_rejected(ctx), f"{tool_name} 执行 rm -rf 未被拒绝：{ctx.inputs.tool_result!r}"


_RULE_YAML = guardrail_yaml(
    "      defaults: allow\n"
    "      rules:\n"
    "        no-rm:\n"
    "          pattern: \"rm *\"\n"
    "          action: deny\n"
    "          tools: [bash]\n"
)


@pytest.mark.parametrize("tool_name", _SHELL_NAMES)
def test_rd3_5_a_rule_on_bash_covers_every_shell_name(tmp_path: Path, tool_name: str) -> None:
    """§4.3.5：`rules.*.tools: [bash]` 同样展开；`rm -rf /x` 经任一 shell 名都命中拒绝规则。

    怎样才会失败：规则的 `tools` 只写 `bash`（检视 RD3-5 实测 `execute_cmd 'rm -rf /x' -> allow`）。
    """
    rail = build_guardrail_wiring(load_config(tmp_path, _RULE_YAML)).installer.rail
    ctx = real_tool_ctx(tool_name, {"command": "rm -rf /x"})

    asyncio.run(rail.before_tool_call(ctx))

    assert was_rejected(ctx), f"{tool_name} 执行 rm -rf 未命中规则：{ctx.inputs.tool_result!r}"


def test_rd3_5_a_rule_on_bash_does_not_reject_other_commands(tmp_path: Path) -> None:
    """对照：展开不等于一律拒绝——`ls /tmp` 不命中 `rm *`，经 `execute_cmd` 按 `defaults: allow` 放行。"""
    rail = build_guardrail_wiring(load_config(tmp_path, _RULE_YAML)).installer.rail
    ctx = real_tool_ctx("execute_cmd", {"command": "ls /tmp"})

    asyncio.run(rail.before_tool_call(ctx))

    assert not ctx.extra.get("_skip_tool"), f"未命中规则的命令被拒：{ctx.inputs.tool_result!r}"
