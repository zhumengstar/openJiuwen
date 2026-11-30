# coding: utf-8

"""批次快照里的成员条目被后续写入改写时，不丢先前写下的字段（Feat-Func-004b §4.4、§4.6）。

## 判什么

成员条目由多处写入：成员落态（`_record_wait_state`）、本地超时落定、登记远端任务标识、回调认领。
后写的若重建整条条目，先写的字段就没了。这组判据各从一个生产入口喂进去，读最终出口：

1. **本地超时落定**：同批一个成员本地等超时、另一个要求输入。超时成员在快照里的条目仍带目标、
   工具名、节点标识、轮次标识与回灌值；客户端续接另一个成员后，本地智能体恢复一次，
   回灌值里有这个超时成员的结果，与快照里存的同值。
2. **登记远端任务标识**：同批两个成员都要求输入。定向续接其中一个，续发途中被宿主撤销
   （远端已给出任务标识，登记在撤销收尾时发生）；之后定向续接另一个，它完成后第一个成员仍在等，
   对外中断正文是它的远端原本给的提示。

链路是生产真件：远端客户端、远端调用协调件、单成员调用器、组合根装出的批次执行器、编排层，
任务存储用协议库的 `InMemoryTaskStore`，只有远端传输换成按脚本产事件的替身。

## 期望值从哪来（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop` 4642486e：

- `RemoteInvocationBatchMapper.applyOutcome`：调用超时记 `TIMED_OUT` 与类别 `REMOTE_TIMEOUT`；
  `snapshot` 为非要求输入的成员写 `result`（`toolResult`：`{ok:false, code, message, …}`），并写
  `toolName`、`agentName`；`restore` 与 `resolution` 把快照里的 `result` 原样交给本地智能体。
  超时是本地判定，远端什么都没说，没有 `remoteError`。
- `RemoteInvocationBatchCoordinator.resumeWaitingBatch` 只改从快照还原出的内存批次对象、不调 `saveShadow`；
  登记远端标识（`RemoteInvocationCoordinatorState.captureRemoteTaskId`）只改内存里的 `remoteTaskId`。
  快照上要求输入成员的 `inputPrompt` 直到它落定才重写，`publicInterrupt` 再次暴露时正文取它。
- 节点标识、轮次标识是本仓快照独有的字段（上游一个快照只承载一个批次），期望值取自本组判据
  自己给出的委派与「同批成员同一轮次」这条定义。

## 每条判据怎样会失败

- 本地超时落定时重建条目 → 一红（快照里超时成员没有回灌值与身份字段，续轮以半个批次恢复）；
- 登记远端标识时不继承要求输入的提示 → 二红（再次暴露成上游缺省提示）；
- 登记远端标识时不继承成员的片段 → 三红（下一次续轮投递不带首轮委派的文件片段）。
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
    TASK_STATE_INPUT_REQUIRED,
    TASK_STATE_WORKING,
    Message,
    Part,
    Role,
    StreamResponse,
    TaskState,
    TaskStatus,
    TaskStatusUpdateEvent,
)

from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient  # noqa: E402
from agent_runtime.adapters.outbound.remote.config import (  # noqa: E402
    RemoteAgentConfig,
    RemoteEndpoint,
)
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator  # noqa: E402
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.message_part import MessagePart  # noqa: E402
from agent_runtime.domain.remote.delegation import RemoteDelegation  # noqa: E402
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.domain.waiting.continuation import ResumeInput  # noqa: E402
from agent_runtime.tests.doubles import ConformingHandler  # noqa: E402

LOCAL_AGENT = "local-agent"
PARENT_TASK = "parent-1"
#: 上游 L2 `Feat-Func-004` §5.5：`shadow:<localAgentId>:<parentTaskId>`。
SHADOW_ID = f"shadow:{LOCAL_AGENT}:{PARENT_TASK}"
ASKER_TEXT = "余额 100 元"

#: 脚本里的这一项表示「在此停住，直到测试放行」。
_Hold = asyncio.Event


class _ScriptedA2A:
    """协议库客户端的替身：第 n 次 `send_message` 产出第 n 段脚本。

    脚本项是事件就等它被置位；`"hang"` 整段永不结束（供本地超时用）。
    """

    def __init__(self, rounds: list) -> None:
        self._rounds = rounds
        self.calls = 0
        #: 每次 `send_message` 收到的请求（协议库 `SendMessageRequest`），按到达顺序。
        self.requests: list = []

    async def send_message(self, request):  # noqa: ANN001, ANN201
        self.requests.append(request)
        index = min(self.calls, len(self._rounds) - 1)
        self.calls += 1
        script = self._rounds[index]
        if script == "hang":
            await asyncio.sleep(3600)
        for item in script:
            if isinstance(item, asyncio.Event):
                await item.wait()
                continue
            yield item

    async def cancel_task(self, request) -> None:  # noqa: ANN001, ARG002
        return None


def _status(state: TaskState, text: str, *, task_id: str) -> StreamResponse:
    message = Message(message_id=f"m-{task_id}", role=Role.ROLE_AGENT, parts=[Part(text=text)])
    resp = StreamResponse()
    resp.status_update.CopyFrom(
        TaskStatusUpdateEvent(task_id=task_id, context_id="ctx", status=TaskStatus(state=state, message=message))
    )
    return resp


class _LocalAgent(ConformingHandler):
    """首轮对 `targets` 各产一个委派；带回灌值的续接轮记下回灌值。"""

    agent_id = LOCAL_AGENT

    def __init__(self, targets: tuple[str, ...], parts: tuple[MessagePart, ...] = ()) -> None:
        super().__init__()
        self._targets = targets
        self._parts = parts
        self.backfills: list[dict] = []

    async def stream_query(self, request):  # noqa: ANN001, ANN201
        if request.is_resume and request.resume_keyed_results:
            self.backfills.append(dict(request.resume_keyed_results))
            yield QueryChunk.of_final_answer("本地终答")
            return
        for target in self._targets:
            yield QueryChunk.of_interrupt(
                delegation=RemoteDelegation(
                    tool_call_id=f"call-{target}", agent_id=target, tool_name=target,
                    arguments={"query": "查账"}, node_id=f"node-{target}", parts=self._parts,
                )
            )


class _Rig:
    """一套装好的链路：本地智能体、组合根装出的批次执行器、编排层、任务存储。"""

    def __init__(
        self, scripts: dict, *, config: Optional[RemoteAgentConfig] = None, parts: tuple[MessagePart, ...] = ()
    ) -> None:
        directory = RemoteAgentDirectory()
        transports = {}
        for agent_id, rounds in scripts.items():
            url = f"https://{agent_id}/a2a/"
            directory.mark_available(agent_id, url, [{"id": "query"}])
            transports[url] = _ScriptedA2A(rounds)

        def factory(url: str, *, event_rail: Any = None) -> RemoteAgentClient:
            return RemoteAgentClient(transports[url], event_rail=event_rail)

        coordinator = RemoteCallCoordinator(config or RemoteAgentConfig(), directory, factory)
        self.store = InMemoryTaskStore()
        self.transports = transports
        self.agent = _LocalAgent(tuple(scripts), parts)
        runner = build_remote_batch_runner(coordinator, task_store=self.store, task_factory=Task)
        self.orchestrator = ServeOrchestrator(self.agent, batch_runner=runner)

    async def first_round(self) -> list[QueryChunk]:
        request = ServeRequest.of_text("查账", conversation_id="conv-1").with_task_id(PARENT_TASK)
        return [chunk async for chunk in self.orchestrator.stream_query(request)]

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


def _interrupts(chunks: list[QueryChunk]) -> list[tuple[str, str]]:
    """等输入成员的（调用标识，提示）：一个批次一帧，成员在中断值的 `items` 里。"""
    found: list[tuple[str, str]] = []
    for c in chunks:
        if c.type != QueryChunk.TYPE_INTERRUPT:
            continue
        for item in (c.public_interrupt or {}).get("items", []):
            found.append((item["toolCallId"], item["message"]))
    return found


def _error_codes(chunks: list[QueryChunk]) -> list[str]:
    return [chunk.code for chunk in chunks if chunk.type == QueryChunk.TYPE_ERROR]


# ── 一 · 本地超时落定不丢成员条目的身份字段与回灌值 ─────────────────────────


def test_a_locally_timed_out_member_keeps_its_entry_and_is_backfilled_on_continuation() -> None:
    """同批：`slow` 本地等超时（端点超时 0.05 秒、远端一直不回），`asker` 要求输入。

    快照里 `slow` 的条目：状态超时，回灌值是本地超时的结构化失败（类别 `REMOTE_TIMEOUT`、没有
    `remoteError`），目标、工具名、节点标识与委派一致，轮次标识与同批的 `asker` 相同。
    客户端续接 `asker`，它完成后本地智能体恢复一次，回灌值里 `slow` 那一项与快照里存的相同。
    """
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint("slow", "https://slow/a2a/", timeout_s=0.05),))
    rig = _Rig(
        {
            "asker": [
                [_status(TASK_STATE_INPUT_REQUIRED, "请提供卡号", task_id="rt-asker")],
                [_status(TASK_STATE_COMPLETED, ASKER_TEXT, task_id="rt-asker")],
            ],
            "slow": ["hang"],
        },
        config=config,
    )

    async def go() -> tuple[dict, list[QueryChunk]]:
        await rig.first_round()
        assert rig.agent.backfills == [], "前提：有成员在等输入时不得回灌"
        members = await rig.members()
        return members, await rig.resume("6222")

    members, resumed = asyncio.run(go())
    slow, asker = members["call-slow"], members["call-asker"]
    assert slow["state"] == "TIMED_OUT", slow
    assert (slow.get("agentName"), slow.get("toolName"), slow.get("nodeId")) == ("slow", "slow", "node-slow"), (
        f"超时成员的身份字段丢了：{slow}"
    )
    assert slow.get("roundId") and slow.get("roundId") == asker.get("roundId"), f"超时成员脱离了自己的批次：{slow}"
    result = slow.get("result")
    assert isinstance(result, dict), f"超时成员没有回灌值：{slow}"
    assert result.get("ok") is False and result.get("code") == "REMOTE_TIMEOUT", result
    assert isinstance(result.get("message"), str) and result["message"], result
    assert "remoteError" not in result, f"本地超时时远端什么都没说，却带了远端描述：{result}"

    assert _error_codes(resumed) == [], resumed
    assert rig.agent.backfills == [{"node-slow": result, "node-asker": ASKER_TEXT}], rig.agent.backfills


# ── 二 · 续发途中登记远端标识不丢要求输入的提示 ─────────────────────────────


def test_a_wait_point_keeps_its_prompt_after_a_cancelled_continuation_registered_it() -> None:
    """`a`、`b` 首轮都要求输入（提示 `PA`、`PB`）。定向续接 `a`：远端先回一帧处理中（带任务标识），
    随后停住；此时宿主撤销这一轮，登记远端标识在撤销收尾时发生。之后定向续接 `b`，它完成，
    `a` 仍在等——对外中断正文是 `PA`；快照里 `a` 仍是要求输入、提示仍是 `PA`。
    """
    hold = _Hold()
    rig = _Rig(
        {
            "a": [
                [_status(TASK_STATE_INPUT_REQUIRED, "PA", task_id="rt-a")],
                [_status(TASK_STATE_WORKING, "处理中", task_id="rt-a"), hold],
            ],
            "b": [
                [_status(TASK_STATE_INPUT_REQUIRED, "PB", task_id="rt-b")],
                [_status(TASK_STATE_COMPLETED, "b 已完成", task_id="rt-b")],
            ],
        }
    )

    async def go() -> tuple[dict, list[QueryChunk]]:
        await rig.first_round()
        consumer = asyncio.ensure_future(rig.resume("6222", targeted={"call-a": "6222"}))
        for _ in range(20):  # 让续发走到远端停住的那一步
            await asyncio.sleep(0)
        consumer.cancel()
        with pytest.raises(asyncio.CancelledError):
            await consumer
        chunks: list[QueryChunk] = []
        for _ in range(50):  # 撤销收尾（释放认领）在后续几轮事件循环里跑完
            chunks = await rig.resume("1234", targeted={"call-b": "1234"})
            if "REMOTE_BATCH_ALREADY_ACTIVE" not in _error_codes(chunks):
                break
            await asyncio.sleep(0)
        return await rig.members(), chunks

    members, chunks = asyncio.run(go())
    a = members["call-a"]
    assert a.get("remoteTaskId") == "rt-a", f"前提：撤销收尾时应已登记远端标识，实为 {a}"
    assert (a["state"], a.get("inputPrompt")) == ("INPUT_REQUIRED", "PA"), a
    assert _error_codes(chunks) == [], chunks
    assert _interrupts(chunks) == [("call-a", "PA")], chunks
    assert rig.agent.backfills == [], "a 仍在等输入，本地智能体不应被恢复"


# ── 三 · 续发途中登记远端标识不丢成员的片段（待修清单 N60）──────────────────


def test_a_wait_point_keeps_its_file_part_after_a_cancelled_continuation_registered_it() -> None:
    """`a`、`b` 首轮都要求输入，委派都带一个文件片段。定向续接 `a`：远端回一帧处理中后停住，宿主撤销这一轮，
    登记远端标识在撤销收尾时发生；之后再定向续接 `a`，这次续轮投递仍带着首轮的文件片段。

    期望来源：上游登记远端标识（`RemoteInvocationCoordinatorState.captureRemoteTaskId`）只改内存里的
    `remoteTaskId`，快照上成员的 `parts` 直到落定整份重写时仍是那一份；续轮 `new RemoteCall(..., member.parts)`
    带回它（`RemoteInvocationBatchCoordinator.start`）。
    """
    part = MessagePart(kind="raw", raw=b"FEAT036-REREG", filename="doc.bin", media_type="application/octet-stream")
    hold = _Hold()
    rig = _Rig(
        {
            "a": [
                [_status(TASK_STATE_INPUT_REQUIRED, "PA", task_id="rt-a")],
                [_status(TASK_STATE_WORKING, "处理中", task_id="rt-a"), hold],
                [_status(TASK_STATE_INPUT_REQUIRED, "PA2", task_id="rt-a")],
            ],
            "b": [[_status(TASK_STATE_INPUT_REQUIRED, "PB", task_id="rt-b")]],
        },
        parts=(part,),
    )

    async def go() -> list[QueryChunk]:
        await rig.first_round()
        consumer = asyncio.ensure_future(rig.resume("6222", targeted={"call-a": "6222"}))
        for _ in range(20):  # 让续发走到远端停住的那一步
            await asyncio.sleep(0)
        consumer.cancel()
        with pytest.raises(asyncio.CancelledError):
            await consumer
        chunks: list[QueryChunk] = []
        for _ in range(50):  # 撤销收尾（释放认领）在后续几轮事件循环里跑完
            chunks = await rig.resume("1234", targeted={"call-a": "1234"})
            if "REMOTE_BATCH_ALREADY_ACTIVE" not in _error_codes(chunks):
                break
            await asyncio.sleep(0)
        return chunks

    chunks = asyncio.run(go())
    requests = rig.transports["https://a/a2a/"].requests
    assert _error_codes(chunks) == [], chunks
    assert len(requests) == 3, f"应有首轮与两次续轮投递，实为 {len(requests)} 次"
    last = requests[-1].message
    assert last.task_id == "rt-a", "续轮续接远端原任务"
    assert [(p.raw, p.filename, p.media_type) for p in last.parts if p.WhichOneof("content") == "raw"] == [
        (b"FEAT036-REREG", "doc.bin", "application/octet-stream")
    ], last.parts
