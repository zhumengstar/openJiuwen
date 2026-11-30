# coding: utf-8

"""远端经推送回调报来的结果写进批次快照，续轮补齐同批结果时带给本地智能体（Feat-Func-004b §4.8）。

## 判什么

同批两个远端成员首轮都要求输入，本地任务挂起。之后其中一个远端经**推送回调**报来它的新落态
（失败、完成或再次要求输入），另一个成员由客户端续接。判据读的是最终出口：

1. **批次快照**——影子任务元数据 `_remote_batch` 里该成员条目的 `state`、`result`、`inputPrompt`；
2. **交还本地智能体的回灌值**——续接那个成员落定后，编排层恢复本地智能体时 `resume_keyed_results`
   里被回调改写的那一项（从快照补齐）；
3. **对外中断**——还有成员在等输入时，编排层再次暴露它，中断正文就是它的提示。

回调从执行器的回灌端口 `claim_callback` 进来，这是推送接收端认领回调时调用的同一入口；
载荷是推送回调的线级形态 `{"jsonrpc": "2.0", "result": {"task": ...}}`，任务对象由协议库的
protobuf `Task` 经 `MessageToDict` 转出、再过一次 JSON 编解码，与接收端从请求体读到的相同。
其余链路是生产真件：远端客户端、远端调用协调件、单成员调用器、组合根装出的批次执行器、编排层，
任务存储用协议库的 `InMemoryTaskStore`，只有远端传输换成按脚本产事件的替身。

## 期望值从哪来（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop` 4642486e：

- `RemoteInvocationBatchCoordinator.recoverShadow`：按远端任务标识匹配成员，成员已完成即空操作，
  否则以 `batchMapper.callbackOutcome(task)` 调 `applyOutcome`，再 `saveShadow`。
- `RemoteInvocationBatchMapper.callbackOutcome`：要求输入时提示取状态消息文本；完成时结果取任务产物
  文本、空白时取状态消息文本；其余结果文本取状态消息文本、空白时取任务产物文本，远端失败描述由
  `A2aErrorMetadata.decode(status.message().metadata())` 解出。
- `applyOutcome`：要求输入写 `inputPrompt`；完成写 `result`；其余 `fail(FAILED, resultCategory, message)`，
  文本为空时 message 为 `Remote task did not complete`，再写 `remoteFailure`。
- `resultCategory`：FAILED 为 `REMOTE_BUSINESS_FAILURE`，其余非完成非中断态为 `REMOTE_` 加状态名。
- `snapshot`：非要求输入的成员写 `result`（完成为结果文本，否则 `toolResult`）；要求输入的成员不写
  `result`、写 `inputPrompt`。`toolResult` 对失败成员：`member.result` 已是映射就原样返回，否则给
  `{ok:false, code, message, remoteAgentId}`，`remoteFailure` 非空时另写 `remoteError`
  （`A2aErrorMetadata.encode`：`schemaVersion` 字符串 `"1"`、`code`、`numericCode` 非空才写、`retryable`）。
  `remoteAgentId` 不在本组判据范围内（本仓另有遗留登记）。
- `publicInterrupt`：再次暴露等输入成员时正文取它的 `inputPrompt`。

- `callbackOutcome` 的提升条件：`isResultBearingNonTerminalState(state)`（状态为空、`UNRECOGNIZED`、
  `SUBMITTED`、`WORKING` 四种，**不含 `TASK_STATE_UNSPECIFIED`**）且 `taskText` 或 `statusText` 非空白。
- `A2aPartContent.extractTaskResult`：元数据带 `agentEvent` 的产物跳过；`A2aPartContent.extract`：文本片段
  原样拼接，数据片段是智能体核心终答信封（`type` 为 `answer`／`workflow_final`）取信封里的业务值，是流式信封
  （`type`、`index`、映射形态的 `payload`）跳过，其余以 Gson（`disableHtmlEscaping`，默认不输出映射里的空值）
  序列化成 JSON。状态消息只取文本片段（私有 `extractText`）。
- `A2ARemoteAgentClient.completeTaskOutcome`：完成态的结果先取 `extractTaskResult(task)`，空白时取状态消息文本。

## 每条判据怎样会失败

- 回调认领不写成员结果 → 一、二红（续轮补齐时这个成员没有回灌值，本地智能体以半个批次恢复）；
- 回调路径不解码远端失败描述 → 一红、二绿；
- 回调改成等输入时不写它的提示 → 三红（再次暴露的是首轮的旧提示）；
- 失败成员已有结构化失败结果时迟到失败回调改写了它 → 四红；
- 结果类别不照上游 `resultCategory` → 五的对应参数红；
- 未指定状态带文本被提升为完成 → 六的「未指定」参数红；
- 结果文本不跳过投射产物、或判「带不带文本」与取结果文本用两套规则 → 七红；
- 任务产物只取文本片段、不序列化数据片段，或信封规则不照上游 → 八红；
- 同步客户端的终态查询不读任务产物 → 九红；
- 回调带来本 runtime 产出的任务时不认它的内容帧（整帧序列化、或终答帧不取正文只靠状态消息回落）
  → 十的两个本 runtime 参数红；认帧不看产物元数据的事件名 → 十的两个对照参数红。
"""
from __future__ import annotations

import asyncio
import json
from typing import Any, Optional

import pytest

pytest.importorskip("a2a", reason="裸环境无协议库")

from a2a.server.context import ServerCallContext  # noqa: E402
from a2a.server.tasks import InMemoryTaskStore  # noqa: E402
from a2a.types import Task  # noqa: E402
from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_CANCELED,
    TASK_STATE_COMPLETED,
    TASK_STATE_FAILED,
    TASK_STATE_INPUT_REQUIRED,
    TASK_STATE_REJECTED,
    TASK_STATE_WORKING,
    Artifact,
    Message,
    Part,
    Role,
    StreamResponse,
    TaskState,
    TaskStatus,
    TaskStatusUpdateEvent,
)
from google.protobuf.json_format import MessageToDict, ParseDict  # noqa: E402
from google.protobuf.struct_pb2 import Value  # noqa: E402

from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient  # noqa: E402
from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig  # noqa: E402
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator  # noqa: E402
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.remote.delegation import RemoteDelegation  # noqa: E402
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.domain.waiting.continuation import ResumeInput  # noqa: E402
from agent_runtime.tests.doubles import ConformingHandler  # noqa: E402

#: 上游 `A2aErrorMetadata.KEY`，逐字抄写，不从被测模块导入。
ERROR_KEY = "openjiuwen.error"
LOCAL_AGENT = "local-agent"
PARENT_TASK = "parent-1"
#: 上游 L2 `Feat-Func-004` §5.5：`shadow:<localAgentId>:<parentTaskId>`。
SHADOW_ID = f"shadow:{LOCAL_AGENT}:{PARENT_TASK}"
#: 两个远端：`CALLED_BACK` 之后经推送回调改写落态，`CONTINUED` 由客户端续接。
CALLED_BACK, CONTINUED = "billing", "ledger"
CALLED_BACK_TASK, CONTINUED_TASK = "rt-billing", "rt-ledger"
FIRST_PROMPT_BACK, FIRST_PROMPT_CONT = "请提供账号", "请提供卡号"
CONTINUED_TEXT = "余额 100 元"
FAILURE_TEXT = "下游账务服务超时"

#: 上游 `A2aErrorMetadata.encode` 对 `new AgentFailureDescriptor("REMOTE_TIMEOUT", 504, true)` 的输出，逐键手写。
JAVA_ENCODED = {"schemaVersion": "1", "code": "REMOTE_TIMEOUT", "numericCode": 504, "retryable": True}


# ── 远端传输替身：按调用次数给出脚本化的事件 ─────────────────────────


class _ScriptedA2A:
    """协议库客户端的替身：第 n 次 `send_message` 产出第 n 段脚本。"""

    def __init__(self, rounds: list) -> None:
        self._rounds = rounds
        self.calls = 0

    async def send_message(self, request):  # noqa: ANN001, ANN201, ARG002
        index = min(self.calls, len(self._rounds) - 1)
        self.calls += 1
        for resp in self._rounds[index]:
            yield resp

    async def cancel_task(self, request) -> None:  # noqa: ANN001, ARG002
        return None


def _status(state: TaskState, text: str, *, task_id: str) -> StreamResponse:
    message = Message(message_id=f"m-{task_id}", role=Role.ROLE_AGENT, parts=[Part(text=text)])
    resp = StreamResponse()
    resp.status_update.CopyFrom(
        TaskStatusUpdateEvent(task_id=task_id, context_id="ctx", status=TaskStatus(state=state, message=message))
    )
    return resp


def _coordinator(scripts: dict) -> RemoteCallCoordinator:
    directory = RemoteAgentDirectory()
    transports = {}
    for agent_id, rounds in scripts.items():
        url = f"https://{agent_id}/a2a/"
        directory.mark_available(agent_id, url, [{"id": "query"}])
        transports[url] = _ScriptedA2A(rounds)

    def factory(url: str, *, event_rail: Any = None) -> RemoteAgentClient:
        return RemoteAgentClient(transports[url], event_rail=event_rail)

    return RemoteCallCoordinator(RemoteAgentConfig(), directory, factory)


def _data_part(value: Any) -> Part:
    """数据片段：值经协议库的 `Value` 承载，与线上形态相同。"""
    return Part(data=ParseDict(value, Value()))


def _callback_body(
    state: TaskState,
    *,
    text: str = "",
    error_meta: Any = None,
    artifact_text: str = "",
    artifacts: Optional[list] = None,
) -> dict:
    """推送回调的线级载荷：协议库 `Task` 经 `MessageToDict` 转出，放进 `result.task`，再过一次 JSON。

    `artifacts` 给出时原样追加为任务产物（在 `artifact_text` 那一条之后）。
    """
    task = Task(id=CALLED_BACK_TASK, context_id="ctx")
    task.status.state = state
    if text or error_meta is not None:
        message = Message(message_id="m-callback", role=Role.ROLE_AGENT, parts=[Part(text=text)] if text else [])
        if error_meta is not None:
            message.metadata.update({ERROR_KEY: error_meta})
        task.status.message.CopyFrom(message)
    if artifact_text:
        task.artifacts.append(Artifact(artifact_id="a-1", parts=[Part(text=artifact_text)]))
    for artifact in artifacts or ():
        task.artifacts.append(artifact)
    body = {"jsonrpc": "2.0", "result": {"task": MessageToDict(task)}}
    return json.loads(json.dumps(body, ensure_ascii=False))


# ── 本地智能体替身：首轮产两个委派，续接轮记下回灌值 ────────────────────


class _LocalAgent(ConformingHandler):
    agent_id = LOCAL_AGENT

    def __init__(self) -> None:
        super().__init__()
        self.backfills: list[dict] = []

    async def stream_query(self, request):  # noqa: ANN001, ANN201
        if request.is_resume and request.resume_keyed_results:
            self.backfills.append(dict(request.resume_keyed_results))
            yield QueryChunk.of_final_answer("本地终答")
            return
        for target in (CALLED_BACK, CONTINUED):
            yield QueryChunk.of_interrupt(
                delegation=RemoteDelegation(
                    tool_call_id=f"call-{target}", agent_id=target, tool_name=target,
                    arguments={"query": "查账"}, node_id=f"node-{target}",
                )
            )


class _Rig:
    """一套装好的链路：本地智能体、组合根装出的批次执行器、编排层、任务存储。"""

    def __init__(self, called_back_rounds: list, continued_rounds: Optional[list] = None) -> None:
        self.store = InMemoryTaskStore()
        self.agent = _LocalAgent()
        scripts = {
            CALLED_BACK: called_back_rounds,
            CONTINUED: continued_rounds or [
                [_status(TASK_STATE_INPUT_REQUIRED, FIRST_PROMPT_CONT, task_id=CONTINUED_TASK)],
                [_status(TASK_STATE_COMPLETED, CONTINUED_TEXT, task_id=CONTINUED_TASK)],
            ],
        }
        self.runner = build_remote_batch_runner(_coordinator(scripts), task_store=self.store, task_factory=Task)
        self.orchestrator = ServeOrchestrator(self.agent, batch_runner=self.runner)
        self.request = ServeRequest.of_text("查账", conversation_id="conv-1").with_task_id(PARENT_TASK)

    async def first_round(self) -> list[QueryChunk]:
        return [chunk async for chunk in self.orchestrator.stream_query(self.request)]

    async def resume(self, supplement: str, targeted: Optional[dict[str, str]] = None) -> list[QueryChunk]:
        """客户端续接。定向输入由入站适配层写进请求元数据，这里照它写入的键构造。"""
        metadata = {ServeRequest.REMOTE_TOOL_INPUTS_META_KEY: dict(targeted)} if targeted else {}
        request = ServeRequest(conversation_id="conv-1", metadata=metadata).with_task_id(PARENT_TASK)
        return [
            chunk async for chunk in self.orchestrator.resume_query(request, ResumeInput(user_supplement=supplement))
        ]

    async def members(self) -> dict[str, dict]:
        """从任务存储读回影子任务的快照成员，按委托关联键索引。直接读落盘形态，不经执行器的读取件。"""
        shadow = await self.store.get(SHADOW_ID, ServerCallContext())
        assert shadow is not None, f"影子任务 {SHADOW_ID} 不在存储里"
        return {m["toolCallId"]: m for m in json.loads(shadow.metadata["_remote_batch"])["members"]}


def _waiting_first() -> list:
    return [[_status(TASK_STATE_INPUT_REQUIRED, FIRST_PROMPT_BACK, task_id=CALLED_BACK_TASK)]]


def _interrupt_ids(chunks: list[QueryChunk]) -> list[str]:
    """等输入成员的调用标识：一个批次一帧，成员在中断值的 `items` 里（上游 `publicInterrupt`）。"""
    return [item["toolCallId"] for item, _ in _waiting_items(chunks)]


def _waiting_items(chunks: list[QueryChunk]) -> list[tuple[dict, QueryChunk]]:
    found: list[tuple[dict, QueryChunk]] = []
    for c in chunks:
        if c.type != QueryChunk.TYPE_INTERRUPT:
            continue
        for item in (c.public_interrupt or {}).get("items", []):
            found.append((item, c))
    return found


# ── 一 · 回调报来的失败连同远端自报描述写进快照，续轮补齐时交给本地智能体 ─────────


def test_a_failure_reported_by_push_callback_reaches_the_snapshot_and_the_backfill() -> None:
    """首轮两个成员都要求输入；一个远端随后经推送回调报失败终态并带 Java 编码的失败描述。

    客户端续接另一个成员（此时只剩它在等，未定向即选中它）。它完成后本地智能体恢复一次，
    回灌值里被回调改写的那一项是上游 `toolResult` 的失败结构，带 `remoteError`；快照成员同值。
    """
    rig = _Rig(_waiting_first())
    expected_failure = {
        "ok": False,
        "code": "REMOTE_BUSINESS_FAILURE",
        "message": FAILURE_TEXT,
        "remoteAgentId": "billing",
        "remoteError": {"schemaVersion": "1", "code": "REMOTE_TIMEOUT", "numericCode": 504, "retryable": True},
    }

    async def go() -> tuple[list[QueryChunk], bool, dict, list[QueryChunk]]:
        first = await rig.first_round()
        claimed = await rig.runner.claim_callback(
            CALLED_BACK_TASK, _callback_body(TASK_STATE_FAILED, text=FAILURE_TEXT, error_meta=JAVA_ENCODED)
        )
        after_callback = await rig.members()
        return first, claimed, after_callback, await rig.resume("6222")

    first, claimed, members, resumed = asyncio.run(go())
    assert sorted(_interrupt_ids(first)) == [f"call-{CALLED_BACK}", f"call-{CONTINUED}"], first
    assert claimed is True, "回调应被认领"

    member = members[f"call-{CALLED_BACK}"]
    assert member["state"] == "FAILED", member
    assert member.get("result") == expected_failure, f"快照里回调报来的失败结果不对：{member}"
    assert list(member["result"]["remoteError"]) == ["schemaVersion", "code", "numericCode", "retryable"], member

    assert not [c for c in resumed if c.type == QueryChunk.TYPE_ERROR], resumed
    assert rig.agent.backfills == [
        {f"node-{CALLED_BACK}": expected_failure, f"node-{CONTINUED}": CONTINUED_TEXT}
    ], f"本地智能体没有拿到整个批次：{rig.agent.backfills}"


# ── 二 · 回调报来的完成结果同样补齐 ─────────────────────────────────


def test_a_completion_reported_by_push_callback_is_backfilled_from_the_snapshot() -> None:
    """回调报完成终态、任务产物带结果文本：快照成员的 `result` 是这段文本，续轮补齐时原样交给本地智能体。"""
    rig = _Rig(_waiting_first())

    async def go() -> dict:
        await rig.first_round()
        assert await rig.runner.claim_callback(
            CALLED_BACK_TASK, _callback_body(TASK_STATE_COMPLETED, text="处理完成", artifact_text="对账单已生成")
        )
        members = await rig.members()
        await rig.resume("6222")
        return members

    members = asyncio.run(go())
    member = members[f"call-{CALLED_BACK}"]
    assert (member["state"], member.get("result")) == ("COMPLETED", "对账单已生成"), member
    assert rig.agent.backfills == [
        {f"node-{CALLED_BACK}": "对账单已生成", f"node-{CONTINUED}": CONTINUED_TEXT}
    ], rig.agent.backfills


# ── 三 · 回调改成等输入：再次暴露时用回调给的新提示 ─────────────────────────


def test_an_input_request_reported_by_push_callback_is_exposed_with_its_own_prompt() -> None:
    """回调报要求输入并给了新提示；客户端只定向续接另一个成员。它完成后这个成员仍在等，

    父任务再次挂起，对外中断正文是回调给的新提示，不是首轮的旧提示；快照里它没有 `result`。
    """
    rig = _Rig(_waiting_first())
    new_prompt = "请改为提供身份证号"

    async def go() -> tuple[dict, list[QueryChunk]]:
        await rig.first_round()
        assert await rig.runner.claim_callback(
            CALLED_BACK_TASK, _callback_body(TASK_STATE_INPUT_REQUIRED, text=new_prompt)
        )
        members = await rig.members()
        return members, await rig.resume("6222", targeted={f"call-{CONTINUED}": "6222"})

    members, resumed = asyncio.run(go())
    member = members[f"call-{CALLED_BACK}"]
    assert member["state"] == "INPUT_REQUIRED" and "result" not in member, member
    assert member.get("inputPrompt") == new_prompt, member

    interrupts = [c for c in resumed if c.type == QueryChunk.TYPE_INTERRUPT]
    assert len(interrupts) == 1 and interrupts[0].content == new_prompt, resumed
    assert [(item["toolCallId"], item["message"]) for item, _ in _waiting_items(resumed)] == [
        (f"call-{CALLED_BACK}", new_prompt)
    ], resumed
    assert rig.agent.backfills == [], "还有成员在等输入，本地智能体不应被恢复"


# ── 四 · 已有失败结果的成员收到迟到失败回调：结果照上游保留 ────────────────────


def test_a_late_failure_callback_keeps_the_earlier_failure_result() -> None:
    """首轮一个成员同步失败（无描述）、另一个要求输入；之后失败成员的远端又推来一条带描述的失败回调。

    上游 `toolResult` 对失败成员先看 `member.result` 是否已是映射，从快照还原的失败成员正是，
    于是原样返回——回调只改状态，结果仍是首轮那份。续轮补齐时本地智能体拿到的也是它。
    """
    first_failure = {
        "ok": False, "code": "REMOTE_BUSINESS_FAILURE", "message": FAILURE_TEXT, "remoteAgentId": "billing",
    }
    rig = _Rig([[_status(TASK_STATE_FAILED, FAILURE_TEXT, task_id=CALLED_BACK_TASK)]])

    async def go() -> tuple[dict, dict]:
        await rig.first_round()
        before = (await rig.members())[f"call-{CALLED_BACK}"]
        assert await rig.runner.claim_callback(
            CALLED_BACK_TASK, _callback_body(TASK_STATE_FAILED, text="另一段失败说明", error_meta=JAVA_ENCODED)
        )
        after = (await rig.members())[f"call-{CALLED_BACK}"]
        await rig.resume("6222")
        return before, after

    before, after = asyncio.run(go())
    assert before.get("result") == first_failure, f"前提：首轮同步失败应写进快照，实为 {before}"
    assert (after["state"], after.get("result")) == ("FAILED", first_failure), after
    assert rig.agent.backfills == [
        {f"node-{CALLED_BACK}": first_failure, f"node-{CONTINUED}": CONTINUED_TEXT}
    ], rig.agent.backfills


# ── 五 · 其余非完成终态的结果类别照上游 `resultCategory` ──────────────────────


@pytest.mark.parametrize(
    ("state", "text", "expected"),
    [
        pytest.param(TASK_STATE_CANCELED, "远端已取消", {
            "ok": False, "code": "REMOTE_CANCELED", "message": "远端已取消", "remoteAgentId": "billing",
        }, id="取消"),
        pytest.param(TASK_STATE_REJECTED, "远端拒绝", {
            "ok": False, "code": "REMOTE_REJECTED", "message": "远端拒绝", "remoteAgentId": "billing",
        }, id="拒绝"),
        pytest.param(TASK_STATE_FAILED, "", {
            "ok": False, "code": "REMOTE_BUSINESS_FAILURE", "message": "Remote task did not complete",
            "remoteAgentId": "billing",
        }, id="失败无文本"),
    ],
)
def test_other_terminal_states_reported_by_push_callback_keep_the_upstream_category(
    state: TaskState, text: str, expected: dict
) -> None:
    """回调报取消、拒绝或不带文本的失败：回灌值的类别与文案照上游 `resultCategory` 与 `applyOutcome`。"""
    rig = _Rig(_waiting_first())

    async def go() -> dict:
        await rig.first_round()
        assert await rig.runner.claim_callback(CALLED_BACK_TASK, _callback_body(state, text=text))
        members = await rig.members()
        await rig.resume("6222")
        return members

    members = asyncio.run(go())
    assert members[f"call-{CALLED_BACK}"].get("result") == expected, members[f"call-{CALLED_BACK}"]
    assert rig.agent.backfills == [
        {f"node-{CALLED_BACK}": expected, f"node-{CONTINUED}": CONTINUED_TEXT}
    ], rig.agent.backfills


# ── 六 · 未指定状态带文本判失败，不提升为完成 ──────────────────────────────

#: 回调状态消息里的一段说明。
NOTE = "远端给了一段说明"


@pytest.mark.parametrize(
    ("wire_state", "expected_state", "expected_result"),
    [
        pytest.param(
            "TASK_STATE_UNSPECIFIED", "FAILED",
            {"ok": False, "code": "REMOTE_UNSPECIFIED", "message": NOTE, "remoteAgentId": "billing"},
            id="未指定带文本判失败",
        ),
        pytest.param("TASK_STATE_WORKING", "COMPLETED", NOTE, id="处理中带文本判完成"),
    ],
)
def test_an_unspecified_state_with_text_is_a_failure_not_a_completion(
    wire_state: str, expected_state: str, expected_result: Any
) -> None:
    """回调状态为 `TASK_STATE_UNSPECIFIED`、状态消息带文本：上游不提升为完成，按 `applyOutcome` 末支判失败。

    上游 `isResultBearingNonTerminalState` 的集合不含未指定；`resultCategory` 对它给 `REMOTE_` 加状态名，
    即 `REMOTE_UNSPECIFIED`；失败文案取状态消息文本。对照参数：同样的文本在处理中状态下提升为完成，
    结果取状态消息文本（任务产物为空）。

    **状态写进线级载荷**：协议库 `MessageToDict` 不输出取默认值的枚举，未指定会整个缺席，
    故在转出之后把它按协议的 JSON 写法填回去——远端显式报这个状态时，接收端读到的就是它。
    """
    rig = _Rig(_waiting_first())
    body = _callback_body(TASK_STATE_WORKING, text=NOTE)
    body["result"]["task"]["status"]["state"] = wire_state

    async def go() -> dict:
        await rig.first_round()
        assert await rig.runner.claim_callback(CALLED_BACK_TASK, body)
        members = await rig.members()
        await rig.resume("6222")
        return members

    members = asyncio.run(go())
    member = members[f"call-{CALLED_BACK}"]
    assert (member["state"], member.get("result")) == (expected_state, expected_result), member
    assert rig.agent.backfills == [
        {f"node-{CALLED_BACK}": expected_result, f"node-{CONTINUED}": CONTINUED_TEXT}
    ], rig.agent.backfills


# ── 七 · 只带投射产物的处理中回调不算带结果 ────────────────────────────────


def _projection_artifact() -> Artifact:
    """远端事件投射产物：元数据带 `agentEvent`，正文是委派提示——它不是业务结果。"""
    artifact = Artifact(artifact_id="delegation:rt-billing", parts=[Part(text=f"任务已委派给 {CALLED_BACK}")])
    artifact.metadata.update({"agentEvent": {"type": "delegation", "toolCallId": f"call-{CALLED_BACK}"}})
    return artifact


@pytest.mark.parametrize(
    ("extra", "expected_state", "expected_result"),
    [
        pytest.param(
            [], "FAILED",
            {
                "ok": False, "code": "REMOTE_WORKING", "message": "Remote task did not complete",
                "remoteAgentId": "billing",
            },
            id="只有投射产物判失败",
        ),
        pytest.param(
            [Artifact(artifact_id="a-2", parts=[Part(text="对账单已生成")])], "COMPLETED", "对账单已生成",
            id="另有业务产物时只取业务产物",
        ),
    ],
)
def test_a_working_callback_carrying_only_a_projection_artifact_is_not_a_result(
    extra: list, expected_state: str, expected_result: Any
) -> None:
    """处理中的回调只带一个投射产物、没有状态消息：上游 `extractTaskResult` 跳过它，`taskText` 为空，
    不提升为完成；`applyOutcome` 末支判失败，类别 `REMOTE_WORKING`，文案取缺省 `Remote task did not complete`。

    对照参数：再带一个普通业务产物时提升为完成，结果只取业务产物，投射产物的正文不混进去。
    """
    rig = _Rig(_waiting_first())
    body = _callback_body(TASK_STATE_WORKING, artifacts=[_projection_artifact(), *extra])

    async def go() -> dict:
        await rig.first_round()
        assert await rig.runner.claim_callback(CALLED_BACK_TASK, body)
        members = await rig.members()
        await rig.resume("6222")
        return members

    members = asyncio.run(go())
    member = members[f"call-{CALLED_BACK}"]
    assert (member["state"], member.get("result")) == (expected_state, expected_result), member
    assert rig.agent.backfills == [
        {f"node-{CALLED_BACK}": expected_result, f"node-{CONTINUED}": CONTINUED_TEXT}
    ], rig.agent.backfills


# ── 八 · 任务产物里的数据片段序列化成 JSON 进结果 ────────────────────────────


@pytest.mark.parametrize(
    ("parts", "expected"),
    [
        pytest.param(
            [
                Part(text="对账结果："),
                _data_part({"账户": "6222", "备注": None}),
                _data_part({"标签": ["月结", None]}),
                _data_part({"type": "llm_output", "index": 3, "payload": {"content": "中间片段"}}),
                _data_part({"说明": "<含尖括号>"}),
            ],
            #: 手写：文本原样；数据片段紧凑 JSON、不转义中文与尖括号、映射里的空值不输出、列表里的保留；
            #: 流式信封整片跳过。**每个映射只留一个非空成员**：协议库 protobuf 的映射不保证键序，
            #: 多键映射的序列化次序取决于实现，与被判的规则无关。
            '对账结果：{"账户":"6222"}{"标签":["月结",null]}{"说明":"<含尖括号>"}',
            id="文本加数据片段且跳过流式信封",
        ),
        pytest.param(
            [_data_part({"type": "answer", "index": 0, "payload": {"content": "终答正文"}})],
            "终答正文",
            id="终答信封取业务值",
        ),
        pytest.param(
            [_data_part({"type": "answer", "payload": {"output": {"金额": "100 元"}}})],
            '{"金额":"100 元"}',
            id="终答信封的结构化业务值序列化",
        ),
    ],
)
def test_data_parts_of_a_completed_callback_reach_the_backfill_as_json(parts: list, expected: str) -> None:
    """回调报完成、任务产物带数据片段：结果是上游 `A2aPartContent.extract` 的拼接串，不是空串。

    状态消息另带一段文本，结果仍取任务产物（上游完成态 `taskText` 非空白即用它）。
    """
    rig = _Rig(_waiting_first())
    body = _callback_body(
        TASK_STATE_COMPLETED, text="处理完成", artifacts=[Artifact(artifact_id="a-data", parts=parts)]
    )

    async def go() -> dict:
        await rig.first_round()
        assert await rig.runner.claim_callback(CALLED_BACK_TASK, body)
        members = await rig.members()
        await rig.resume("6222")
        return members

    members = asyncio.run(go())
    member = members[f"call-{CALLED_BACK}"]
    assert (member["state"], member.get("result")) == ("COMPLETED", expected), member
    assert rig.agent.backfills == [
        {f"node-{CALLED_BACK}": expected, f"node-{CONTINUED}": CONTINUED_TEXT}
    ], rig.agent.backfills


# ── 九 · 同步路径断流后查终态：结果取任务产物（含数据片段） ────────────────────


class _BrokenThenQueried(_ScriptedA2A):
    """首轮给出任务标识后断流；不支持重订阅；按标识查终态时给出完成态任务。"""

    def __init__(self, final: Task) -> None:
        super().__init__([[]])
        self._final = final

    async def send_message(self, request):  # noqa: ANN001, ANN201, ARG002
        self.calls += 1
        yield _status(TASK_STATE_WORKING, "处理中", task_id=CALLED_BACK_TASK)
        raise ConnectionError("故障注入：远端流中断")

    async def subscribe(self, request):  # noqa: ANN001, ANN201, ARG002
        from a2a.types import UnsupportedOperationError  # noqa: PLC0415

        # 空循环使本方法成为异步生成器：首次迭代即抛，不产出任何值。
        for item in ():
            yield item
        raise UnsupportedOperationError()

    async def get_task(self, request):  # noqa: ANN001, ANN201, ARG002
        return self._final


class _SingleDelegation(ConformingHandler):
    """本地智能体：首轮只委派一个远端，回灌续接轮记下回灌值。"""

    agent_id = LOCAL_AGENT

    def __init__(self) -> None:
        super().__init__()
        self.backfills: list[dict] = []

    async def stream_query(self, request):  # noqa: ANN001, ANN201
        if request.is_resume and request.resume_keyed_results:
            self.backfills.append(dict(request.resume_keyed_results))
            yield QueryChunk.of_final_answer("本地终答")
            return
        yield QueryChunk.of_interrupt(
            delegation=RemoteDelegation(
                tool_call_id=f"call-{CALLED_BACK}", agent_id=CALLED_BACK, tool_name=CALLED_BACK,
                arguments={"query": "查账"}, node_id=f"node-{CALLED_BACK}",
            )
        )


def test_the_final_state_query_after_a_broken_stream_takes_the_task_artifacts(monkeypatch) -> None:
    """同步路径：远端流断在处理中，重订阅不受支持，按标识查到完成态任务——产物带数据片段，状态消息另有文本。

    上游 `completeTaskOutcome` 对完成态先取 `extractTaskResult(task)`（数据片段序列化成 JSON），非空白即用它；
    本地智能体拿到的回灌值就是它，不是状态消息那段文本。此前本仓这一级只读状态消息的文本片段。

    **退避换成零**：降级件在重订阅前按 2 秒起步退避，与被判的取值无关，只拖慢判据。
    """
    from agent_runtime.adapters.outbound.remote import resilient_stream  # noqa: PLC0415

    monkeypatch.setattr(resilient_stream, "backoff_delay_s", lambda _attempt: 0)
    final = Task(id=CALLED_BACK_TASK, context_id="ctx")
    final.status.state = TASK_STATE_COMPLETED
    final.status.message.CopyFrom(
        Message(message_id="m-final", role=Role.ROLE_AGENT, parts=[Part(text="处理完成")])
    )
    final.artifacts.append(
        Artifact(artifact_id="a-data", parts=[Part(text="账单："), _data_part({"金额": "100 元"})])
    )
    directory = RemoteAgentDirectory()
    url = f"https://{CALLED_BACK}/a2a/"
    directory.mark_available(CALLED_BACK, url, [{"id": "query"}])
    transport = _BrokenThenQueried(final)
    coordinator = RemoteCallCoordinator(
        RemoteAgentConfig(), directory,
        lambda _url, *, event_rail=None: RemoteAgentClient(transport, event_rail=event_rail),
    )
    agent = _SingleDelegation()
    runner = build_remote_batch_runner(coordinator, task_store=InMemoryTaskStore(), task_factory=Task)
    orchestrator = ServeOrchestrator(agent, batch_runner=runner)
    request = ServeRequest.of_text("查账", conversation_id="conv-1").with_task_id(PARENT_TASK)

    async def go() -> list[QueryChunk]:
        return [chunk async for chunk in orchestrator.stream_query(request)]

    chunks = asyncio.run(go())
    assert not [c for c in chunks if c.type == QueryChunk.TYPE_ERROR], chunks
    assert agent.backfills == [{f"node-{CALLED_BACK}": '账单：{"金额":"100 元"}'}], agent.backfills


# ── 十 · 回调带来的是本 runtime 的任务：终答帧取正文，过程帧不算结果 ────────────────


# ── 十一 · 未带终答标记的产物整段是智能体核心终答信封：取信封里的业务值 ─────────────────


def _text_artifact(artifact_id: str, text: str, *, marked: bool = False) -> Artifact:
    """一个只有文本片段的产物；`marked` 为真时带终答标记（元数据键逐字取上游 `A2aPartContent.TERMINAL_RESULT_METADATA`）。"""
    artifact = Artifact(artifact_id=artifact_id, parts=[Part(text=text)])
    if marked:
        artifact.metadata.update({"_agentcore_terminal": True})
    return artifact


#: 期望值按上游 `A2aPartContent.extractTaskResult` 手算：未带标记的产物先 `extract` 成整段文本，
#: 再 `AgentCoreEnvelopeText.terminalText` 一次——是 `answer`／`workflow_final` 信封即取业务值
#: （`payload` 里先找，再在信封本身按 `content`、`delta`、`output`、`response` 找）作终答候选，
#: 带标记的与不带标记的终答候选都是后到者为准；没有任何终答候选时各产物依次拼接。
_ENVELOPE_CASES = [
    pytest.param(
        [_text_artifact("a-1", '{"type":"answer","content":"X"}')], "X", id="文本片段里的答复信封",
    ),
    pytest.param(
        [_text_artifact("a-1", "progress "), _text_artifact("a-2", '{"type":"workflow_final","output":"Y"}')],
        "Y", id="过程文本之后的工作流终态信封",
    ),
    pytest.param(
        [_text_artifact("a-1", '{"type":"workflow_final","output":{"金额":"100 元"}}')],
        '{"金额":"100 元"}', id="信封里的结构化业务值序列化",
    ),
    pytest.param(
        [_text_artifact("a-1", "M", marked=True), _text_artifact("a-2", '{"type":"answer","content":"R"}')],
        "R", id="带标记的终答之后又来一个信封",
    ),
    pytest.param(
        [_text_artifact("a-1", '{"type":"note","content":"Z"}'), _text_artifact("a-2", "!")],
        '{"type":"note","content":"Z"}!', id="对照：不是终答信封照常拼接",
    ),
]


@pytest.mark.parametrize(("artifacts", "expected"), _ENVELOPE_CASES)
def test_a_raw_terminal_envelope_in_a_callback_task_yields_its_business_value(
    artifacts: list, expected: str
) -> None:
    """推送回调报完成、任务产物是较老 runtime 写的原始终答信封：快照结果与回灌值都是信封里的业务值。"""
    rig = _Rig(_waiting_first())
    body = _callback_body(TASK_STATE_COMPLETED, text="处理完成", artifacts=artifacts)

    async def go() -> dict:
        await rig.first_round()
        assert await rig.runner.claim_callback(CALLED_BACK_TASK, body)
        members = await rig.members()
        await rig.resume("6222")
        return members

    members = asyncio.run(go())
    member = members[f"call-{CALLED_BACK}"]
    assert (member["state"], member.get("result")) == ("COMPLETED", expected), member
    assert rig.agent.backfills == [
        {f"node-{CALLED_BACK}": expected, f"node-{CONTINUED}": CONTINUED_TEXT}
    ], rig.agent.backfills


@pytest.mark.parametrize(("artifacts", "expected"), _ENVELOPE_CASES)
def test_a_raw_terminal_envelope_found_by_the_final_state_query_yields_its_business_value(
    monkeypatch, artifacts: list, expected: str
) -> None:
    """同步路径断流后按标识查到完成态任务，产物同上：本地智能体拿到的回灌值是信封里的业务值（上游 `completeTaskOutcome`）。"""
    from agent_runtime.adapters.outbound.remote import resilient_stream  # noqa: PLC0415

    monkeypatch.setattr(resilient_stream, "backoff_delay_s", lambda _attempt: 0)
    final = Task(id=CALLED_BACK_TASK, context_id="ctx")
    final.status.state = TASK_STATE_COMPLETED
    final.status.message.CopyFrom(
        Message(message_id="m-final", role=Role.ROLE_AGENT, parts=[Part(text="处理完成")])
    )
    for artifact in artifacts:
        final.artifacts.append(artifact)
    directory = RemoteAgentDirectory()
    url = f"https://{CALLED_BACK}/a2a/"
    directory.mark_available(CALLED_BACK, url, [{"id": "query"}])
    transport = _BrokenThenQueried(final)
    coordinator = RemoteCallCoordinator(
        RemoteAgentConfig(), directory,
        lambda _url, *, event_rail=None: RemoteAgentClient(transport, event_rail=event_rail),
    )
    agent = _SingleDelegation()
    runner = build_remote_batch_runner(coordinator, task_store=InMemoryTaskStore(), task_factory=Task)
    orchestrator = ServeOrchestrator(agent, batch_runner=runner)
    request = ServeRequest.of_text("查账", conversation_id="conv-1").with_task_id(PARENT_TASK)

    async def go() -> list[QueryChunk]:
        return [chunk async for chunk in orchestrator.stream_query(request)]

    chunks = asyncio.run(go())
    assert not [c for c in chunks if c.type == QueryChunk.TYPE_ERROR], chunks
    assert agent.backfills == [{f"node-{CALLED_BACK}": expected}], agent.backfills
