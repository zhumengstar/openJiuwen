# coding: utf-8
# 判据按上游 Java 同包语义组织：读执行器与存储的内部状态不构成受保护访问。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转。
# pylint: disable=line-too-long,protected-access

"""推送回调先于同步结果落定时，快照里这个成员取谁的结果（Feat-Func-004b §4.8，镜像评审 39b08f84d 第 2、3 条）。

## 判什么

两成员批次，成员 b 要求输入（影子留着、续接 b 时从快照补齐 a）。成员 a 的推送回调在它的同步结果
写入之前被认领，随后同步结果到达：

1. 同步结果为完成 → 快照与续接回灌取同步结果，不论回调是失败、处理中通知还是不带产物的任务引用；
2. 同步结果不是完成 → 回调定下的状态留下：
   - 回调报失败、同步也是结构化失败 → 状态为失败，回灌值取同步那份；
   - 回调报失败、同步要求输入 → 状态为失败，回灌值是回调那份，`remoteAgentId` 为 a 的目标；
   - 回调要求输入、同步失败 → 状态为要求输入，提示取回调。

## 期望值来源（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop`（41e8543b）
`service/agent-service-app/src/main/java/com/openjiuwen/service/app/orchestrator/`：

- `RemoteInvocationBatchCoordinator.finishInvocation` 以同步结果 `applyOutcome` 到内存成员；
  `finishBatchIfSettled` → `resolveSettledBatch` → `saveShadow` 写出快照后 `replayEarlyCallbacks`；
  首轮在此之前没有影子，推送回调经 `recoverCallback` 记作早到回调。
- `recoverShadow`：`if (member.state == MemberState.COMPLETED) return true;`，否则以
  `callbackOutcome` 再 `applyOutcome` 一次并 `saveShadow`。→ 第 1 条与第 2 条的状态。
- `RemoteInvocationBatch.Member.fail` 只改 `resultCategory`、`errorMessage`、`remoteFailure`、`completedAt`、
  `state`，不清 `result`；`RemoteInvocationBatchMapper.toolResult` 对非完成成员先看 `result` 是否已是映射，
  是就原样返回，否则现组 `{ok:false, code, message, remoteAgentId: member.agentName}`，
  `remoteFailure` 非空另带 `remoteError`（`A2aErrorMetadata.encode`）。→ 第 2 条两个失败情形的回灌值。
- `applyOutcome` 对 `TASK_STATE_INPUT_REQUIRED` 置 `INPUT_REQUIRED` 并以回调的提示为 `inputPrompt`；
  `snapshot` 对等输入成员不写 `result`。→ 第 2 条第三种情形。

批次执行器、编排器与协议库任务存储都是生产实现，推送回调走执行器的 `claim_callback`；只有远端成员调用
换成按脚本给结果的替身（拿到远端标识即登记，照生产成员调用件）。

## 每条怎样会失败

- 已被回调落定的成员一律保留回调结果（上一轮的形态）→ 第 1 条红；
- 回调报失败时不取同步那份结构化失败 → 第 2 条「同步失败」红；
- 回调那份不补 `remoteAgentId` → 第 2 条「同步要求输入」红；
- 首轮回调要求输入被同步结果覆盖 → 第 2 条「回调要求输入」红。
"""
from __future__ import annotations

import asyncio
import json
from typing import Any

import pytest

pytest.importorskip("a2a", reason="裸环境无协议库")

from a2a.server.context import ServerCallContext  # noqa: E402
from a2a.server.tasks import InMemoryTaskStore  # noqa: E402
from a2a.types import Task  # noqa: E402

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.domain.remote.delegation import (  # noqa: E402
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    MemberOutcome,
)
from agent_runtime.domain.result import QueryChunk  # noqa: E402
from agent_runtime.domain.waiting.continuation import ResumeInput  # noqa: E402
from agent_runtime.tests import test_remote_ready_batch_resume as ready_rig  # noqa: E402
from agent_runtime.tests import test_shadow_deleted_after_continuation as rig  # noqa: E402

#: 上游 `A2aErrorMetadata.encode` 对 `new AgentFailureDescriptor("REMOTE_TIMEOUT", 504, true)` 的输出，逐键手写。
_JAVA_ENCODED = {"schemaVersion": "1", "code": "REMOTE_TIMEOUT", "numericCode": 504, "retryable": True}


def _callback(state: str, text: str = "", *, error_meta: Any = None) -> dict:
    """推送回调的线级载荷（`result.task`，协议库 `Task` 的 JSON 形态）；`text` 为空时不带状态消息。"""
    status: dict = {"state": state}
    if text or error_meta is not None:
        message: dict = {"messageId": "m-cb", "role": "ROLE_AGENT", "parts": [{"text": text}] if text else []}
        if error_meta is not None:
            message["metadata"] = {"openjiuwen.error": error_meta}
        status["message"] = message
    return {"jsonrpc": "2.0", "result": {"task": {"id": rig._remote_id("a"), "contextId": "ctx", "status": status}}}


def _after_callback(executor_ref: list, payload: dict, sync: MemberOutcome) -> rig._Step:
    """成员 a：推送回调先被认领，随后同步结果才返回。"""

    async def step(delegation):  # noqa: ANN001, ANN202
        assert await executor_ref[0].claim_callback(rig._remote_id("a"), payload), "前置：回调应被认领"
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=sync.outcome, content=sync.content, error_code=sync.error_code
        )

    return step


async def _member(store: InMemoryTaskStore, call: str) -> dict:
    shadow = await store.get(rig.SHADOW_ID, ServerCallContext())
    assert shadow is not None
    return next(m for m in json.loads(shadow.metadata["_remote_batch"])["members"] if m["toolCallId"] == call)


def _run(payload: dict, sync: MemberOutcome, *, resume: bool) -> tuple[dict, list]:
    executor_ref: list = []
    orchestrator, executor, _caller, store, handler = rig._assemble(
        {"a": [_after_callback(executor_ref, payload, sync)], "b": [rig._pending("请补充"), rig._completed("ok-b")]},
        ["a", "b"],
    )
    executor_ref.append(executor)

    async def go() -> dict:
        await rig._collect(orchestrator.stream_query(rig._request()))
        member = await _member(store, "a")
        if resume:
            await rig._resume(orchestrator, "补充内容", "b")
        return member

    member = asyncio.run(go())
    return member, handler.resumes


_SYNC_DONE = MemberOutcome(tool_call_id="a", outcome=OUTCOME_COMPLETED, content="同步完整结果")


@pytest.mark.parametrize(
    "payload",
    [
        pytest.param(_callback("TASK_STATE_FAILED", "下游账务服务超时", error_meta=_JAVA_ENCODED), id="failed-callback"),
        pytest.param(_callback("TASK_STATE_WORKING"), id="working-notice-without-text"),
        pytest.param(_callback("TASK_STATE_COMPLETED"), id="completed-reference-without-artifact"),
    ],
)
def test_a_completed_sync_result_wins_over_an_earlier_callback(payload: dict) -> None:
    """同步结果为完成：快照与续接回灌都取同步结果（上游 `recoverShadow` 对已完成成员什么都不做）。"""
    member, resumes = _run(payload, _SYNC_DONE, resume=True)
    assert (member["state"], member["result"]) == ("COMPLETED", "同步完整结果"), member
    assert resumes == [({rig._node("b"): "ok-b", rig._node("a"): "同步完整结果"}, "")], resumes


def test_a_failed_callback_over_a_structured_sync_failure_keeps_the_sync_value() -> None:
    """回调报失败、同步也是结构化失败：状态失败，回灌值是同步那份（上游 `fail` 不清 `result`、`toolResult` 原样返回映射）。"""
    sync = MemberOutcome(tool_call_id="a", outcome=OUTCOME_FAILED, content="同步看到的失败", error_code="REMOTE_UNAVAILABLE")
    member, _ = _run(_callback("TASK_STATE_FAILED", "回调里的失败原因"), sync, resume=False)
    assert member["state"] == "FAILED", member
    assert member["result"] == {
        "ok": False, "code": "REMOTE_UNAVAILABLE", "message": "同步看到的失败", "remoteAgentId": rig.REMOTE_AGENT,
    }, member


def test_a_failed_callback_over_a_waiting_sync_result_carries_the_remote_agent_id() -> None:
    """回调报失败、同步要求输入：状态失败，回灌值是回调那份，`remoteAgentId` 为成员目标（上游 `toolResult` 写 `member.agentName`）。"""
    sync = MemberOutcome(tool_call_id="a", outcome=OUTCOME_PENDING_INPUT, content="同步看到的追问")
    member, _ = _run(_callback("TASK_STATE_FAILED", "下游账务服务超时", error_meta=_JAVA_ENCODED), sync, resume=False)
    assert member["state"] == "FAILED", member
    assert member["result"] == {
        "ok": False, "code": "REMOTE_BUSINESS_FAILURE", "message": "下游账务服务超时",
        "remoteAgentId": rig.REMOTE_AGENT, "remoteError": _JAVA_ENCODED,
    }, member


def test_an_input_required_callback_outlives_a_failed_sync_result_in_the_first_round() -> None:
    """首轮回调要求输入、同步失败：成员留在要求输入，提示取回调（上游重放以回调 `applyOutcome` 结束）。"""
    sync = MemberOutcome(tool_call_id="a", outcome=OUTCOME_FAILED, content="同步看到的失败", error_code="REMOTE_UNAVAILABLE")
    member, _ = _run(_callback("TASK_STATE_INPUT_REQUIRED", "回调里的追问"), sync, resume=False)
    assert (member["state"], member.get("inputPrompt")) == ("INPUT_REQUIRED", "回调里的追问"), member
    assert "result" not in member or member["result"] is None, member


def test_a_continuation_round_result_is_not_overridden_by_an_earlier_rounds_input_required_callback() -> None:
    """续轮不适用「回调先到」：首轮被要求输入回调认领过的等待点，续轮的失败结果照常落定，快照不再提供这个等待点。

    上游续轮的推送回调由 `recoverShadow` 改在影子上，随后 `resolveSettledBatch` 以内存批次（续轮的同步结果）
    整份 `saveShadow` 覆盖；本仓续轮成员在快照上本来就是等输入、可能带着首轮回调留下的已认领标记，
    那是这个等待点自己。把它当作先到的回调留下，本地智能体拿到失败结果后快照还在提供等待点。
    """
    first = MemberOutcome(tool_call_id="a", outcome=OUTCOME_PENDING_INPUT, content="同步看到的追问")
    executor_ref: list = []
    store = InMemoryTaskStore()
    caller = rig._Caller({
        "a": [_after_callback(executor_ref, _callback("TASK_STATE_INPUT_REQUIRED", "回调里的追问"), first),
              rig._failed("续发失败", error_code="REMOTE_UNAVAILABLE")],
        "b": [rig._completed("ok-b")],
    })
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=Task)
    caller.executor = executor
    executor_ref.append(executor)
    # 本地智能体以批次结果续跑时抛错：影子留着，才读得到续轮落定后的快照（续跑正常结束即删影子）。
    handler = ready_rig._RaisesOnceOnBackfill(store, ["a", "b"])
    orchestrator = ServeOrchestrator(handler, batch_runner=executor)

    async def go() -> tuple[dict, dict]:
        await rig._collect(orchestrator.stream_query(rig._request()))
        waiting = await _member(store, "a")
        with pytest.raises(RuntimeError):
            await rig._resume(orchestrator, "补充内容", "a")
        return waiting, await _member(store, "a")

    waiting, settled = asyncio.run(go())
    assert waiting["state"] == "INPUT_REQUIRED" and "callback" in waiting, f"前置：首轮等待点应由回调认领过：{waiting}"
    assert settled["state"] == "FAILED", f"续轮的失败结果被首轮回调留下的等待态顶掉：{settled}"
    assert settled["result"] == {
        "ok": False, "code": "REMOTE_UNAVAILABLE", "message": "续发失败", "remoteAgentId": rig.REMOTE_AGENT,
    }, settled


def test_a_completed_callback_over_a_failed_sync_result_stays_in_its_batch() -> None:
    """回调报完成、同步失败：成员取回调的完成结果并补齐轮次，续接 b 时本地智能体收到整批。

    上游同步失败先落到内存成员上，`replayEarlyCallbacks` 以回调结果 `applyOutcome` 成完成（结果取回调文本）；
    成员身份与批次归属来自内存批次，`resolution` 含全部成员。
    """
    sync = MemberOutcome(tool_call_id="a", outcome=OUTCOME_FAILED, content="同步看到的失败", error_code="REMOTE_UNAVAILABLE")
    member, resumes = _run(_callback("TASK_STATE_COMPLETED", "回调带来的结果"), sync, resume=True)
    assert (member["state"], member["result"]) == ("COMPLETED", "回调带来的结果"), member
    assert member.get("roundId"), f"回调留下的成员没有补齐轮次：{member}"
    assert resumes == [({rig._node("b"): "ok-b", rig._node("a"): "回调带来的结果"}, "")], resumes


# ── 续轮：回调先于续轮同步结果到达，一律以续轮同步结果为准 ─────────────────────────


def test_a_continuation_callback_does_not_override_a_failed_continuation_result() -> None:
    """续轮回调报完成、续轮同步失败：快照取续轮的失败；本地智能体续跑抛错后重试，两次回灌相同。

    上游续轮的影子已在，回调经 `recoverShadow` 改在影子上；续轮成员落定后 `finishInvocation` →
    `resolveSettledBatch` → `saveShadow` 以内存批次（续轮同步结果）整份覆盖影子，重试经 `resumeReadyBatch`
    以同一份结果重放。
    """
    executor_ref: list = []
    failed = MemberOutcome(tool_call_id="a", outcome=OUTCOME_FAILED, content="续发失败", error_code="REMOTE_UNAVAILABLE")
    store = InMemoryTaskStore()
    caller = rig._Caller({
        "a": [rig._pending("请补充a"),
              _after_callback(executor_ref, _callback("TASK_STATE_COMPLETED", "回调带来的结果"), failed)],
        "b": [rig._completed("ok-b")],
    })
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=Task)
    caller.executor = executor
    executor_ref.append(executor)
    handler = ready_rig._RaisesOnceOnBackfill(store, ["a", "b"])
    orchestrator = ServeOrchestrator(handler, batch_runner=executor)

    async def go() -> dict:
        await rig._collect(orchestrator.stream_query(rig._request()))
        with pytest.raises(RuntimeError):
            await rig._resume(orchestrator, "补充内容", "a")
        member = await _member(store, "a")
        await rig._collect(orchestrator.resume_query(rig._request(), ResumeInput(user_supplement="重试")))
        return member

    member = asyncio.run(go())
    expected = {"ok": False, "code": "REMOTE_UNAVAILABLE", "message": "续发失败", "remoteAgentId": rig.REMOTE_AGENT}
    assert (member["state"], member["result"]) == ("FAILED", expected), member
    backfills = [dict(r[0]) for r in handler.resumes if r[0]]
    assert backfills == [{rig._node("a"): expected, rig._node("b"): "ok-b"}] * 2, (
        f"续跑与重试两次回灌不同：{handler.resumes}"
    )


def test_a_continuation_callback_does_not_swallow_a_renewed_wait_point() -> None:
    """续轮回调报失败、续轮同步再次要求输入：快照里 a 仍是等输入，客户端的回答续到远端，回灌远端的最终结果。

    上游同一条：续轮以内存批次（a 再次 `INPUT_REQUIRED`）整份覆盖影子，客户端已见的中断对应一个真实的等待点。
    """
    executor_ref: list = []
    again = MemberOutcome(tool_call_id="a", outcome=OUTCOME_PENDING_INPUT, content="还需要卡号")
    store = InMemoryTaskStore()
    caller = rig._Caller({
        "a": [rig._pending("请补充a"),
              _after_callback(executor_ref, _callback("TASK_STATE_FAILED", "回调里的失败"), again),
              rig._completed("终于完成")],
        "b": [rig._completed("ok-b")],
    })
    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=Task)
    caller.executor = executor
    executor_ref.append(executor)
    handler = rig._Handler(store, ["a", "b"], after_backfill=[QueryChunk.of_final_answer("本地终答")])
    orchestrator = ServeOrchestrator(handler, batch_runner=executor)

    async def go() -> dict:
        await rig._collect(orchestrator.stream_query(rig._request()))
        await rig._resume(orchestrator, "补充内容", "a")
        member = await _member(store, "a")
        await rig._collect(orchestrator.resume_query(rig._request(), ResumeInput(user_supplement="6222")))
        return member

    member = asyncio.run(go())
    assert (member["state"], member.get("inputPrompt")) == ("INPUT_REQUIRED", "还需要卡号"), member
    assert [c[0] for c in caller.calls] == ["a", "b", "a", "a"], f"客户端的回答没有续到远端：{caller.calls}"
    assert handler.resumes == [({rig._node("a"): "终于完成", rig._node("b"): "ok-b"}, "")], handler.resumes
