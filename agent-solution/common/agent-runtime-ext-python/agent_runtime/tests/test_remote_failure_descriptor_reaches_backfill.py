# coding: utf-8

"""远端自报的失败描述从失败终态一路走到回灌值与批次快照（Feat-Func-004b §4.6、§8.3）。

## 判什么

远端以失败终态结束时，状态消息元数据 `openjiuwen.error` 里带着它**自己**的失败描述
（稳定错误码、可选数字码、可重试位）。这组判据从那一帧喂进去，读的是最终出口：

1. **交还本地智能体的回灌值**——编排层续跑本地智能体时 `resume_keyed_results` 里的那一项；
2. **批次快照**——影子任务元数据 `_remote_batch` 里成员条目的 `result`；
3. **续轮补齐的同批结果**——从快照还原、随续轮回灌给本地智能体的那一项。

中间经过的是生产链路上的真件：远端客户端的映射、远端调用协调件、单成员调用器、
由组合根装配函数装出的批次执行器、编排层，任务存储用协议库的 `InMemoryTaskStore`。
只有远端传输（协议库客户端的 `send_message`）换成按脚本产事件的替身。

## 期望值从哪来（不由被测代码推出）

- 回灌值形态：上游 `openJiuwen/agent-runtime-java` `origin/develop` 4642486e 的
  `RemoteInvocationBatchMapper.toolResult`——`ok`、`code`（取成员的 `resultCategory`）、`message`，
  `remoteFailure` 非空时另写 `remoteError`。`remoteAgentId` 不在本组判据范围内（本仓另有遗留登记）。
- `remoteError` 的编码：同仓 `A2aErrorMetadata.encode`——`schemaVersion` 字符串 `"1"`、`code`、
  `numericCode` 只在非空时写、`retryable` 恒写，键序即此序。
- 解码规则：同仓 `A2aErrorMetadata.decodeValue`——非映射不认、码按 `String.valueOf` 读且全空白不认、
  数字码只认 `Number`（`Boolean` 不是 `Number`）并按 `intValue()` 收窄、可重试位只认布尔真。
- 类别：同仓 `A2ARemoteAgentClient.resultCategory` 对 FAILED 恒为 `REMOTE_BUSINESS_FAILURE`；
  `RemoteInvocationBatchMapper.applyOutcome` 对本地超时记 `TIMED_OUT` 与 `REMOTE_TIMEOUT`。
- 快照成员条目：上游 L2 `Feat-Func-004`（远程 Agent 编排）§5.4「失败值是结构化 Map；若带远端标准错误描述，
  则通过 `remoteError` 保留可序列化的 `AgentFailureDescriptor`」、§5.5 的影子任务标识
  `shadow:<localAgentId>:<parentTaskId>` 与成员字段 `result`。

## 每条判据怎样会失败

- 远端客户端不把描述放进错误帧 → 一、三、四、五红；
- 归结规则不把描述放进成员结果 → 一、三、四、五红，而远端客户端自己的往返判据仍绿；
- 回灌值不写 `remoteError` → 一、三、四、五红；
- 解码规则的某一支写错（空白码当码、布尔当数字码、字符串 `"true"` 当可重试）→ 四的对应参数红；
- 远端自报码进了类别位 → 二红（远端自报超时被当成本地超时，快照落成超时态）。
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
    TASK_STATE_COMPLETED,
    TASK_STATE_FAILED,
    TASK_STATE_INPUT_REQUIRED,
    Message,
    Part,
    Role,
    StreamResponse,
    TaskState,
    TaskStatus,
    TaskStatusUpdateEvent,
)

from agent_runtime.adapters.inbound.a2a.chunk_mapper import result_to_status_event  # noqa: E402
from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient  # noqa: E402
from agent_runtime.adapters.outbound.remote.config import (  # noqa: E402
    RemoteAgentConfig,
    RemoteEndpoint,
)
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator  # noqa: E402
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory  # noqa: E402
from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.remote.delegation import RemoteDelegation  # noqa: E402
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.tests.doubles import ConformingHandler  # noqa: E402

#: 上游 `A2aErrorMetadata.KEY`，逐字抄写，不从被测模块导入。
ERROR_KEY = "openjiuwen.error"
LOCAL_AGENT = "local-agent"
PARENT_TASK = "parent-1"
#: 上游 L2 `Feat-Func-004` §5.5：`shadow:<localAgentId>:<parentTaskId>`。
SHADOW_ID = f"shadow:{LOCAL_AGENT}:{PARENT_TASK}"
FAILING, HEALTHY, SLOW = "billing", "ledger", "slow"
FAILURE_TEXT = "下游账务服务超时"
HEALTHY_TEXT = "余额 100 元"

#: Java 编码的远端失败描述：上游 `A2aErrorMetadata.encode` 对
#: `new AgentFailureDescriptor("REMOTE_TIMEOUT", 504, true)` 的输出，逐键手写。
JAVA_ENCODED = {"schemaVersion": "1", "code": "REMOTE_TIMEOUT", "numericCode": 504, "retryable": True}


# ── 远端传输替身：按调用次数给出脚本化的事件 ─────────────────────────


class _ScriptedA2A:
    """协议库客户端的替身：第 n 次 `send_message` 产出第 n 段脚本；`hang` 段永不结束。"""

    def __init__(self, rounds: list) -> None:
        self._rounds = rounds
        self.calls = 0

    async def send_message(self, request):  # noqa: ANN001, ANN201, ARG002
        index = min(self.calls, len(self._rounds) - 1)
        self.calls += 1
        script = self._rounds[index]
        if script == "hang":
            await asyncio.sleep(3600)
        for resp in script:
            yield resp

    async def cancel_task(self, request) -> None:  # noqa: ANN001, ARG002
        return None


def _status(state: TaskState, text: str, *, task_id: str, error_meta: Any = None) -> StreamResponse:
    """一帧状态事件；`error_meta` 非空时写进状态消息元数据的 `openjiuwen.error`。"""
    message = Message(message_id=f"m-{task_id}", role=Role.ROLE_AGENT, parts=[Part(text=text)])
    if error_meta is not None:
        message.metadata.update({ERROR_KEY: error_meta})
    resp = StreamResponse()
    resp.status_update.CopyFrom(
        TaskStatusUpdateEvent(
            task_id=task_id, context_id="ctx", status=TaskStatus(state=state, message=message)
        )
    )
    return resp


def _failed(error_meta: Any, *, text: str = FAILURE_TEXT) -> list:
    return [_status(TASK_STATE_FAILED, text, task_id="rt-billing", error_meta=error_meta)]


def _completed(text: str = HEALTHY_TEXT) -> list:
    return [_status(TASK_STATE_COMPLETED, text, task_id="rt-ledger")]


def _coordinator(scripts: dict, *, config: Optional[RemoteAgentConfig] = None) -> RemoteCallCoordinator:
    """远端调用协调件：目录里登记每个远端，客户端工厂按地址取对应脚本。"""
    directory = RemoteAgentDirectory()
    transports = {}
    for agent_id, rounds in scripts.items():
        url = f"https://{agent_id}/a2a/"
        directory.mark_available(agent_id, url, [{"id": "query"}])
        transports[url] = _ScriptedA2A(rounds)

    def factory(url: str, *, event_rail: Any = None) -> RemoteAgentClient:
        return RemoteAgentClient(transports[url], event_rail=event_rail)

    return RemoteCallCoordinator(config or RemoteAgentConfig(), directory, factory)


# ── 本地智能体替身：首轮产委派，续接轮记下回灌值 ────────────────────────


class _LocalAgent(ConformingHandler):
    agent_id = LOCAL_AGENT

    def __init__(self, targets: list[str]) -> None:
        super().__init__()
        self._targets = targets
        #: 每次带回灌值的续接收到的 `resume_keyed_results`。
        self.backfills: list[dict] = []
        #: 被回灌恢复的那一刻读快照的探针；读到的依次记进 `snapshots`。
        #: **只能在这一刻读**：本地智能体这一轮续跑正常结束后影子即被删除（上游 `completeResume`），
        #: 整轮跑完再读就读不到了。
        self.snapshot_probe: Optional[Any] = None
        self.snapshots: list[dict] = []

    async def stream_query(self, request):  # noqa: ANN001, ANN201
        if request.is_resume and request.resume_keyed_results:
            self.backfills.append(dict(request.resume_keyed_results))
            if self.snapshot_probe is not None:
                self.snapshots.append(await self.snapshot_probe())
            yield QueryChunk.of_final_answer("本地终答")
            return
        for target in self._targets:
            yield QueryChunk.of_interrupt(
                delegation=RemoteDelegation(
                    tool_call_id=f"call-{target}", agent_id=target, tool_name=target,
                    arguments={"query": "查账"}, node_id=f"node-{target}",
                )
            )


async def _drain(orchestrator: ServeOrchestrator, request: ServeRequest) -> list:
    return [chunk async for chunk in orchestrator.stream_query(request)]


async def _members(store: InMemoryTaskStore) -> dict[str, dict]:
    """从任务存储读回影子任务的快照成员，按委托关联键索引。**直接读落盘形态，不经执行器的读取件。**"""
    shadow = await store.get(SHADOW_ID, ServerCallContext())
    assert shadow is not None, f"影子任务 {SHADOW_ID} 不在存储里"
    snapshot = json.loads(shadow.metadata["_remote_batch"])
    return {member["toolCallId"]: member for member in snapshot["members"]}


def _run_first_round(scripts: dict, targets: list[str], *, config: Optional[RemoteAgentConfig] = None):
    """跑一轮：本地智能体委派 → 批次 → 回灌续跑。返回（本地智能体, 快照成员）。

    快照成员取**本地智能体被回灌恢复那一刻**的影子（上游此时影子处在 `READY_TO_RESUME`）；
    这一轮续跑正常结束后影子被删除，本函数顺带确认这一点。
    """
    store = InMemoryTaskStore()
    agent = _LocalAgent(targets)

    def _probe_snapshot():  # noqa: ANN202
        return _members(store)

    agent.snapshot_probe = _probe_snapshot
    runner = build_remote_batch_runner(_coordinator(scripts, config=config), task_store=store, task_factory=Task)
    orchestrator = ServeOrchestrator(agent, batch_runner=runner)

    async def go() -> object:
        await _drain(orchestrator, ServeRequest.of_text("查账", conversation_id="conv-1").with_task_id(PARENT_TASK))
        return await store.get(SHADOW_ID, ServerCallContext())

    left = asyncio.run(go())
    assert left is None, "本地智能体续跑完成后影子应被删除（上游 `completeResume`）"
    assert len(agent.snapshots) == 1, f"应恰好在一次回灌恢复时读到快照：{agent.snapshots}"
    return agent, agent.snapshots[0]


# ── 一 · 远端自报的描述到达回灌值与批次快照 ──────────────────────────


@pytest.mark.parametrize("agent_event_enabled", [True, False], ids=["默认开投射", "显式关投射"])
def test_the_remote_failure_descriptor_reaches_the_local_agent_and_the_snapshot(agent_event_enabled: bool) -> None:
    """远端失败终态带 Java 编码的描述 → 回灌值与快照成员的 `result` 里都有 `remoteError`，逐键逐序相同。

    同批另一个成员正常完成，回灌值是它的正文——失败成员的描述不串到别的成员上。
    投射开关（远端事件投射，默认开）两个取值都要过：开时远端客户端多走一条投射轨。
    """
    agent, members = _run_first_round(
        {FAILING: [_failed(JAVA_ENCODED)], HEALTHY: [_completed()]},
        [FAILING, HEALTHY],
        config=RemoteAgentConfig(agent_event_enabled=agent_event_enabled),
    )

    expected_failure = {
        "ok": False,
        "code": "REMOTE_BUSINESS_FAILURE",
        "message": FAILURE_TEXT,
        "remoteAgentId": "billing",
        "remoteError": {"schemaVersion": "1", "code": "REMOTE_TIMEOUT", "numericCode": 504, "retryable": True},
    }
    assert len(agent.backfills) == 1, f"应恰好回灌一次：{agent.backfills}"
    backfill = agent.backfills[0]
    assert backfill == {f"node-{FAILING}": expected_failure, f"node-{HEALTHY}": HEALTHY_TEXT}, backfill
    assert list(backfill[f"node-{FAILING}"]["remoteError"]) == ["schemaVersion", "code", "numericCode", "retryable"], (
        "键序与上游编码不一致"
    )

    failed_member = members[f"call-{FAILING}"]
    assert failed_member["result"] == expected_failure, f"快照里的失败成员结果不对：{failed_member}"
    assert failed_member["state"] == "FAILED", failed_member
    assert members[f"call-{HEALTHY}"]["result"] == HEALTHY_TEXT, members[f"call-{HEALTHY}"]


# ── 二 · 远端自报超时不是本地超时 ────────────────────────────────


def test_a_remote_self_reported_timeout_is_not_a_local_timeout() -> None:
    """同一批里：一个远端自己报超时（失败终态），一个本地等超时。两者在回灌值与快照上可分辨。

    远端那一帧由本 runtime 自己的生产侧函数造（`result_to_status_event`），不是手写的——
    两侧的键名与形状对不上时这里转红。生产侧文档写明数字码恒不写、可重试位恒假，
    所以期望的 `remoteError` 没有 `numericCode`。
    """
    remote_timeout = StreamResponse()
    remote_timeout.status_update.CopyFrom(
        result_to_status_event(
            QueryChunk.of_error(FAILURE_TEXT, code="REMOTE_TIMEOUT"), task_id="rt-billing", context_id="ctx"
        )
    )
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(SLOW, f"https://{SLOW}/a2a/", timeout_s=0.05),))
    agent, members = _run_first_round(
        {FAILING: [[remote_timeout]], SLOW: ["hang"]}, [FAILING, SLOW], config=config
    )

    backfill = agent.backfills[0]
    remote = backfill[f"node-{FAILING}"]
    assert remote["code"] == "REMOTE_BUSINESS_FAILURE", remote
    assert remote["remoteError"] == {"schemaVersion": "1", "code": "REMOTE_TIMEOUT", "retryable": False}, remote
    local = backfill[f"node-{SLOW}"]
    assert local["code"] == "REMOTE_TIMEOUT", local
    assert "remoteError" not in local, f"本地超时时远端什么都没说，却带了远端描述：{local}"

    assert members[f"call-{FAILING}"]["state"] == "FAILED", members[f"call-{FAILING}"]
    assert members[f"call-{SLOW}"]["state"] == "TIMED_OUT", members[f"call-{SLOW}"]


# ── 三 · 续轮从快照补齐的同批结果仍带描述 ─────────────────────────────


def test_a_restored_sibling_keeps_its_remote_error_on_continuation() -> None:
    """首轮：失败成员带描述、另一个成员要求输入 → 本地任务挂起。续轮：那个成员完成 →
    本地智能体收到的回灌值里，失败成员那一项是从快照还原的，`remoteError` 原样在。

    上游同形：`RemoteInvocationBatchMapper.restore` 经 `restoreFailure` 从快照的 `error.remoteError`
    解码回成员，`resolution` 再经 `toolResult` 编码——对格式正确的描述，编解码一来一回是同一个值。
    """
    store = InMemoryTaskStore()
    agent = _LocalAgent([FAILING, HEALTHY])
    scripts = {
        FAILING: [_failed(JAVA_ENCODED)],
        HEALTHY: [
            [_status(TASK_STATE_INPUT_REQUIRED, "请提供账号", task_id="rt-ledger")],
            _completed(),
        ],
    }
    runner = build_remote_batch_runner(_coordinator(scripts), task_store=store, task_factory=Task)
    orchestrator = ServeOrchestrator(agent, batch_runner=runner)
    first = ServeRequest.of_text("查账", conversation_id="conv-1").with_task_id(PARENT_TASK)

    async def go() -> None:
        await _drain(orchestrator, first)
        assert agent.backfills == [], f"有成员在等输入时不得回灌：{agent.backfills}"
        await _drain(orchestrator, first.for_resume(user_supplement="6222").with_task_id(PARENT_TASK))

    asyncio.run(go())

    assert len(agent.backfills) == 1, agent.backfills
    assert agent.backfills[0] == {
        f"node-{FAILING}": {
            "ok": False,
            "code": "REMOTE_BUSINESS_FAILURE",
            "message": FAILURE_TEXT,
            "remoteAgentId": "billing",
            "remoteError": {"schemaVersion": "1", "code": "REMOTE_TIMEOUT", "numericCode": 504, "retryable": True},
        },
        f"node-{HEALTHY}": HEALTHY_TEXT,
    }, agent.backfills[0]


# ── 四 · 解码规则逐支照上游 ─────────────────────────────────────


_ABSENT = object()


@pytest.mark.parametrize(
    ("error_meta", "expected"),
    [
        pytest.param(None, _ABSENT, id="没有该键"),
        pytest.param("REMOTE_TIMEOUT", _ABSENT, id="不是映射"),
        pytest.param({"schemaVersion": "1", "code": "   ", "retryable": True}, _ABSENT, id="空白码"),
        pytest.param({"schemaVersion": "1", "retryable": True}, _ABSENT, id="缺码"),
        pytest.param(
            {"schemaVersion": "1", "code": "E_DOWNSTREAM"},
            {"schemaVersion": "1", "code": "E_DOWNSTREAM", "retryable": False},
            id="只有码时数字码不写可重试为假",
        ),
        pytest.param(
            {"code": "E_DOWNSTREAM", "numericCode": "504", "retryable": "true"},
            {"schemaVersion": "1", "code": "E_DOWNSTREAM", "retryable": False},
            id="字符串数字码与字符串可重试都不认",
        ),
        pytest.param(
            {"code": "E_DOWNSTREAM", "numericCode": True, "retryable": 1},
            {"schemaVersion": "1", "code": "E_DOWNSTREAM", "retryable": False},
            id="布尔不算数字码且数字不算可重试",
        ),
        pytest.param(
            {"code": "E_DOWNSTREAM", "numericCode": 504.9, "retryable": True},
            {"schemaVersion": "1", "code": "E_DOWNSTREAM", "numericCode": 504, "retryable": True},
            id="小数数字码向零截断",
        ),
        pytest.param(
            {"code": "E_DOWNSTREAM", "numericCode": -3.7, "retryable": False},
            {"schemaVersion": "1", "code": "E_DOWNSTREAM", "numericCode": -3, "retryable": False},
            id="负小数数字码向零截断",
        ),
        pytest.param(
            {"schemaVersion": 7, "code": 7, "numericCode": 0, "retryable": False},
            {"schemaVersion": "1", "code": "7", "numericCode": 0, "retryable": False},
            id="数值码读成文本且版本按本端重写且零数字码照写",
        ),
    ],
)
def test_the_failure_descriptor_is_decoded_like_java(error_meta: Any, expected: Any) -> None:
    """远端失败终态经远端客户端、协调件、单成员调用器与归结规则，到回灌值：`remoteError` 照上游解码与编码。

    元数据走真实的 protobuf `Struct`——线上就是它，数字在里面只有双精度，普通字典造数据会绕开这一步。
    类别位不随描述变化：有没有描述、描述长什么样，`code` 都是 `REMOTE_BUSINESS_FAILURE`。
    """
    caller = RemoteMemberCaller(_coordinator({FAILING: [_failed(error_meta)]}))
    delegation = RemoteDelegation(tool_call_id="call-1", agent_id=FAILING, tool_name=FAILING, node_id="node-1")
    value = asyncio.run(caller(delegation, "member-ctx")).to_backfill_value()

    assert isinstance(value, dict), value
    assert value["ok"] is False and value["code"] == "REMOTE_BUSINESS_FAILURE", value
    assert value["message"] == FAILURE_TEXT, value
    if expected is _ABSENT:
        assert "remoteError" not in value, f"没有稳定错误码时不该编一个描述出来：{value}"
    else:
        assert value["remoteError"] == expected, value
        assert list(value["remoteError"]) == list(expected), "键序与上游编码不一致"
