# coding: utf-8
# 判据按上游 Java 同包语义组织：读执行器与存储的内部状态不构成受保护访问。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转。
# pylint: disable=line-too-long,protected-access

"""批次落定后快照要能被续接原样重放（Feat-Func-004b §4.8，镜像评审 8e45b1788 三条严重项）。

## 判什么

1. **推送回调早于同步结果**：成员 a 的完成回调在它的同步结果写入之前被认领，同批 b 要求输入。
   a 的条目要带与 b 相同的轮次标识，续接 b 之后本地智能体收到的回灌含 a 的结果（键是 a 的节点标识）。
2. **批次执行中被取消**：本地智能体不以取消结果被恢复；快照里取消态成员的回灌值是结构化失败；
   下一次续接以快照里的同一份结构化失败恢复本地智能体，而不是一句与远端答复无从区分的原因文本。
3. **单成员批次落定**：本地智能体以批次结果续跑抛错后，影子里这个成员是完成态并带回灌值；
   客户端再续接时本地智能体收到远端结果，而不是客户端这一轮的原文。

## 期望值来源（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop`（41e8543b）
`service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/`：

- `RemoteInvocationBatchCoordinator.resolveSettledBatch`：没有成员等输入时不分成员数
  `saveShadow(batch, "READY_TO_RESUME")`；`saveShadow` 写 `RemoteInvocationBatchMapper.snapshot`，
  每个成员都写 `toolCallId`、`toolName`、`agentName`、`state`，非等输入成员写 `result`；
  写完 `replayEarlyCallbacks`，早到回调经 `recoverShadow` 重放，已完成成员空操作。
  → 第 1 条：回调先到不影响成员身份与同批归属，`resolution` 含全部成员；第 3 条：单成员同样留可续跑快照。
- `RemoteInvocationBatchCoordinator.resume`：影子为 `READY_TO_RESUME` 即 `resumeReadyBatch`，
  以 `batchMapper.resolution(batch)` 恢复 Core，不调远端。→ 第 3 条的重试读数。
- `A2AEnabledServeOrchestrator.streamQuery`：循环条件 `!handle.isCancelled() && !observer.isCancelled()`，
  批次交回续跑请求后被取消即退出、不调 Core；`finally` 里 `abortResume` 只释放认领，影子保留。
  → 第 2 条：取消后本地智能体不被恢复。
- `RemoteInvocationBatchMapper.toolResult`：非完成成员恒回 `{ok:false, code, message, remoteAgentId}`；
  本地起因取消的类别照 `RemoteInvocationDispatcher` 宿主停机一支的 `REMOTE_CANCELLED`，与 `resultCategory`
  对远端取消终态的 `REMOTE_CANCELED` 分开（待修清单 N54）。→ 第 2 条快照与重放的回灌值。

批次执行器、编排器与任务存储都是生产实现（存储为协议库的 `InMemoryTaskStore`），推送回调走执行器的
`claim_callback`、取消走编排器的 `mark_cancelled`；只有远端成员调用换成按脚本给结果的替身，
它像生产的成员调用件一样在拿到远端标识时登记、流结束时看取消标志。

## 每条怎样会失败

- `_write_member_state_locked` 对已被回调落定的成员整条跳过（不补轮次与身份）→ 第 1 条红；
- `MemberOutcome.to_backfill_value` 对取消态回原因文本 → 第 2 条红；
- 编排层在取消后照常以批次结果续跑本地智能体 → 第 2 条红；
- `_record_wait_state` 对首轮单成员批次的已落定成员早退 → 第 3 条红。
"""
from __future__ import annotations

import asyncio
import json

import pytest

pytest.importorskip("a2a", reason="裸环境无协议库")

from a2a.server.context import ServerCallContext  # noqa: E402
from a2a.server.tasks import InMemoryTaskStore  # noqa: E402
from a2a.types import Task  # noqa: E402

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.domain.remote.delegation import (  # noqa: E402
    OUTCOME_CANCELED,
    OUTCOME_COMPLETED,
    MemberOutcome,
)
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.domain.waiting.continuation import ResumeInput  # noqa: E402
from agent_runtime.tests import test_remote_ready_batch_resume as ready_rig  # noqa: E402
from agent_runtime.tests import test_shadow_deleted_after_continuation as rig  # noqa: E402

#: 上游 `toolResult` 对本地取消成员的结构化失败（类别取上游 `RemoteInvocationDispatcher` 宿主停机一支的
#: `REMOTE_CANCELLED`，不是远端取消终态的 `REMOTE_CANCELED`）；`message` 是成员调用给的原因文本，
#: `remoteAgentId` 是该成员的目标智能体。
_CANCELED = {"ok": False, "code": "REMOTE_CANCELLED", "message": "用户取消", "remoteAgentId": rig.REMOTE_AGENT}


async def _members(store: InMemoryTaskStore) -> dict[str, dict]:
    """影子里的成员条目，按委托关联键；直接读落盘形态。"""
    shadow = await store.get(rig.SHADOW_ID, ServerCallContext())
    if shadow is None:
        return {}
    return {m["toolCallId"]: m for m in json.loads(shadow.metadata["_remote_batch"])["members"]}


# ── 一 · 推送回调早于同步结果：成员仍属同一批，续接回灌含它 ─────────────────────────


def _completed_after_its_callback(executor_ref: list, text: str) -> rig._Step:
    """成员 a：远端的完成推送回调先被认领，随后同步结果才返回（两者一致）。"""
    payload = {
        "jsonrpc": "2.0",
        "result": {"task": {"id": rig._remote_id("a"), "context_id": "ctx", "status": {
            "state": "TASK_STATE_COMPLETED",
            "message": {"messageId": "m", "role": "ROLE_AGENT", "parts": [{"text": text}]},
        }}},
    }

    async def step(delegation):  # noqa: ANN001, ANN202
        assert await executor_ref[0].claim_callback(rig._remote_id("a"), payload)
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content=text)

    return step


def test_a_member_settled_by_an_early_callback_stays_in_its_batch() -> None:
    """a 的完成回调先到、b 要求输入：a 带同批轮次标识，续接 b 后本地智能体收到 a 与 b 两份结果。"""
    executor_ref: list = []
    orchestrator, executor, _caller, store, handler = rig._assemble(
        {"a": [_completed_after_its_callback(executor_ref, "ok-a")],
         "b": [rig._pending("请补充"), rig._completed("ok-b")]},
        ["a", "b"],
    )
    executor_ref.append(executor)

    async def go() -> dict[str, dict]:
        await rig._collect(orchestrator.stream_query(rig._request()))
        members = await _members(store)
        await rig._resume(orchestrator, "补充内容", "b")
        return members

    members = asyncio.run(go())
    assert members["a"]["state"] == "COMPLETED" and members["a"]["result"] == "ok-a", members
    assert members["a"].get("roundId") and members["a"].get("roundId") == members["b"].get("roundId"), (
        f"回调先落定的成员脱离了自己的批次：{members}"
    )
    assert members["a"].get("nodeId") == rig._node("a"), members
    assert handler.resumes == [({rig._node("b"): "ok-b", rig._node("a"): "ok-a"}, "")], (
        f"续接 b 后本地智能体收到的回灌不是整批：{handler.resumes}"
    )


# ── 二 · 批次执行中被取消：不以取消结果恢复，快照留结构化失败 ─────────────────────


class _CancellingCaller:
    """远端成员调用替身：a 发起后客户端取消本流；流结束时取消标志已置位即归结为取消态（照生产成员调用件）。"""

    def __init__(self) -> None:
        self.executor: RemoteBatchExecutor | None = None
        self.orchestrator: ServeOrchestrator | None = None
        self.calls: list[str] = []

    async def __call__(self, delegation, member_context_id, *, cancel_signal=None):  # noqa: ANN001, ANN201
        self.calls.append(delegation.tool_call_id)
        await self.executor.on_member_remote_id(delegation.tool_call_id, rig._remote_id(delegation.tool_call_id))
        if delegation.tool_call_id == "a":
            self.orchestrator.mark_cancelled(rig.CONVERSATION)
        await asyncio.sleep(0)
        if cancel_signal is not None and cancel_signal.cancelled:
            return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_CANCELED, content="用户取消")
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok-" + delegation.tool_call_id)


class _RecordingHandler(rig._Handler):
    """记下本地智能体每一次被启动时收到的回灌（含首轮的空回灌）。"""

    def __init__(self, *args, **kwargs) -> None:  # noqa: ANN002, ANN003
        super().__init__(*args, **kwargs)
        self.started: list[dict] = []

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        self.started.append(dict(request.resume_keyed_results or {}))
        async for chunk in super().stream_query(request):
            yield chunk


def test_a_batch_cancelled_mid_flight_does_not_resume_the_local_agent_with_cancel_text() -> None:
    """取消后本地智能体不被恢复；快照与下一次续接的回灌都是结构化失败。"""
    store = InMemoryTaskStore()
    caller = _CancellingCaller()
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=Task)
    handler = _RecordingHandler(store, ["a", "b"], after_backfill=[QueryChunk.of_final_answer("本地终答")])
    orchestrator = ServeOrchestrator(handler, batch_runner=executor)
    caller.executor, caller.orchestrator = executor, orchestrator

    async def go() -> tuple[list[dict], dict[str, dict], list[dict]]:
        await rig._collect(orchestrator.stream_query(rig._request()))
        after_cancel = list(handler.started)
        members = await _members(store)
        handler.started.clear()
        await rig._collect(orchestrator.resume_query(rig._request(), ResumeInput(user_supplement="继续", recovery_point_id="")))
        return after_cancel, members, list(handler.started)

    after_cancel, members, next_round = asyncio.run(go())
    assert after_cancel == [{}], f"取消之后本地智能体仍被批次结果恢复：{after_cancel}"
    assert {call: m.get("result") for call, m in members.items()} == {"a": _CANCELED, "b": _CANCELED}, members
    assert next_round == [{rig._node("a"): _CANCELED, rig._node("b"): _CANCELED}], (
        f"下一次续接回灌的不是结构化失败：{next_round}"
    )
    assert caller.calls == ["a", "b"], f"续接又调了远端：{caller.calls}"


# ── 三 · 单成员批次落定：续跑抛错后重试收到远端结果 ─────────────────────────────


def test_a_single_member_batch_leaves_a_resumable_snapshot() -> None:
    """单成员批次：本地智能体续跑抛错后影子里成员已完成并带回灌值，重试时本地智能体收到远端结果。"""
    store = InMemoryTaskStore()
    caller = rig._Caller({"a": [rig._completed("ok-a")]})
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=Task)
    caller.executor = executor
    handler = ready_rig._RaisesOnceOnBackfill(store, ["a"])
    orchestrator = ServeOrchestrator(handler, batch_runner=executor)

    async def go() -> dict[str, dict]:
        with pytest.raises(RuntimeError):
            await rig._collect(orchestrator.stream_query(rig._request()))
        members = await _members(store)
        await rig._collect(orchestrator.resume_query(rig._request(), ResumeInput(user_supplement="重试")))
        return members

    members = asyncio.run(go())
    assert members["a"]["state"] == "COMPLETED" and members["a"]["result"] == "ok-a", members
    assert handler.resumes[1:] == [({rig._node("a"): "ok-a"}, "")], (
        f"重试时本地智能体收到的不是远端结果：{handler.resumes}"
    )
    assert [c[0] for c in caller.calls] == ["a"], f"重试又调了远端：{caller.calls}"
