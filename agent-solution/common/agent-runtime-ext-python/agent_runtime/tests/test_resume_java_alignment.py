# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，读内部状态不构成受保护访问。
# pylint: disable=protected-access
"""续接与回调认领三处照 Java 对齐的判据。

期望值全部取自上游 Java（`openJiuwen/agent-runtime-java` `origin/develop` 4642486e），
**不由被测代码推出**：

- `RemoteInvocationBatchMapper.applyOutcome` 第一行 `member.completedAt = Instant.now()`：
  每次应用结果（含要求输入）都写完成时间；
- `RemoteInvocationBatchCoordinator.resumeWaitingBatch`：续轮选中的成员置 `QUEUED`，但置的是从快照
  还原出来的**内存批次对象**，本方法不调 `saveShadow`；快照只在成员落定后由 `resolveSettledBatch`
  整份重写。活动批次表与核心续接认领表（`RemoteInvocationCoordinatorState` 的 `activeByParent`、
  `coreResumeClaims`）都是实例字段，删除一律两参 `remove`；
- `RemoteInvocationBatchMapper.callbackOutcome`：状态为空、无法识别、提交中、处理中
  （`isResultBearingNonTerminalState`）且任务产物或状态消息带非空文本时，提升为完成。

另一条：编排层只调度不等待的收尾任务必须留引用（事件循环只持弱引用）。

每条判据在以下改动下转红：
- 落态写入去掉 `completed_at` → 完成时间那条转红；
- 认领时改写快照（置排队或写认领标记）→ 认领不改写快照那条转红；
- 续发时把成员写成运行中 → 续发期间保持等输入那条转红；
- 还回等待点不核对认领标记 → 迟到的还回那条转红；
- 不带认领标记的还回不按委托关联键释放 → 不带标记的还回那条转红；
- 占着的那条续接自己还回时不释放 → 自己还回那条转红；
- 回调映射去掉带文本提升 → 处理中带文本判完成那条转红；
- 收尾任务不入引用集 → 留引用那条转红。
"""
from __future__ import annotations

import asyncio
import gc
import json

import pytest

from agent_runtime.adapters.outbound.remote.batch_runner import (
    OUTCOME_COMPLETED,
    OUTCOME_PENDING_INPUT,
    MemberOutcome,
    RemoteBatchExecutor,
    RemoteDelegation,
    shadow_task_id,
)
from agent_runtime.tests.doubles import RecordingTaskStore

PARENT, LOCAL, REMOTE_AGENT, CALL, REMOTE_TASK = "parent-1", "local-agent", "remote-agent", "call-1", "rt-1"


class _Task:
    def __init__(self, task_id: str = "") -> None:
        self.id = task_id
        self.metadata: dict = {}


def _executor(store: RecordingTaskStore) -> RemoteBatchExecutor:
    return RemoteBatchExecutor(caller=object(), task_store=store, task_factory=_Task)


def _member(store: RecordingTaskStore) -> dict:
    task = store.tasks[shadow_task_id(parent_task_id=PARENT, agent_id=LOCAL)]
    members = json.loads(task.metadata["_remote_batch"])["members"]
    return next(m for m in members if m["toolCallId"] == CALL)


def _delegation() -> RemoteDelegation:
    return RemoteDelegation(tool_call_id=CALL, agent_id=REMOTE_AGENT, remote_task_id=REMOTE_TASK)


async def _land_waiting(executor: RemoteBatchExecutor) -> None:
    """首轮：成员落在要求输入（带远端任务标识）。"""
    await executor._record_wait_state(
        PARENT, LOCAL, _delegation(),
        MemberOutcome(tool_call_id=CALL, outcome=OUTCOME_PENDING_INPUT),
    )


@pytest.mark.parametrize("outcome", [OUTCOME_PENDING_INPUT, OUTCOME_COMPLETED])
def test_applying_an_outcome_writes_the_completion_time(outcome: str) -> None:
    store = RecordingTaskStore()
    executor = _executor(store)

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001,ANN202
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=outcome, content="x")

    executor.attach_caller(caller)
    # 经公开入口 `run_batch` 应用结果：成员带远端任务标识，单成员批次也写快照。
    asyncio.run(executor.run_batch([_delegation()], parent_task_id=PARENT, agent_id=LOCAL))
    assert _member(store).get("completedAt"), f"应用结果（{outcome}）未写完成时间：{_member(store)}"


def _raw_snapshot(store: RecordingTaskStore) -> str:
    return store.tasks[shadow_task_id(parent_task_id=PARENT, agent_id=LOCAL)].metadata["_remote_batch"]


def test_the_resume_claim_does_not_rewrite_the_snapshot() -> None:
    """认领远端等待点时快照逐字不变：上游 `resumeWaitingBatch` 不调 `saveShadow`。"""
    store = RecordingTaskStore()
    executor = _executor(store)

    async def go() -> tuple[str, object, str]:
        await _land_waiting(executor)
        before = _raw_snapshot(store)
        claimed = await executor.waiting_member(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)
        return before, claimed, _raw_snapshot(store)

    before, claimed, after = asyncio.run(go())
    assert isinstance(claimed, tuple) and len(claimed) == 1 and claimed[0].claim_token, claimed
    assert after == before, f"认领改写了快照：\n认领前 {before}\n认领后 {after}"
    assert "resumeClaim" not in after


def test_the_resumed_member_stays_input_required_in_the_snapshot_until_it_settles() -> None:
    """续发在途期间快照上的成员仍是等输入，落定后才写成结果态（上游快照只在落定后由 `resolveSettledBatch` 重写）。"""
    store = RecordingTaskStore()
    executor = _executor(store)
    entered, release = asyncio.Event(), asyncio.Event()

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001,ANN202
        entered.set()
        await release.wait()
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok")

    executor.attach_caller(caller)

    async def go() -> tuple[str, dict]:
        await _land_waiting(executor)
        claimed = await executor.waiting_member(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)
        assert isinstance(claimed, tuple) and len(claimed) == 1, f"前置：应命中等待点，实得 {claimed!r}"
        batch = asyncio.ensure_future(executor.run_batch(list(claimed), parent_task_id=PARENT, agent_id=LOCAL))
        await asyncio.wait_for(entered.wait(), timeout=5)
        during = _member(store)["state"]
        release.set()
        await asyncio.wait_for(batch, timeout=5)
        return during, _member(store)

    during, after = asyncio.run(go())
    assert during == "INPUT_REQUIRED", f"续发在途期间快照被改写成了 {during!r}"
    assert after["state"] == "COMPLETED" and after.get("completedAt"), after


def test_a_release_without_a_claim_token_frees_the_named_member_only() -> None:
    """不带认领标记的还回按委托关联键释放：点名别的成员不释放，点名被认领的成员才释放。"""
    from agent_runtime.adapters.outbound.remote.batch_runner import RemoteContinuationRejected

    store = RecordingTaskStore()
    executor = _executor(store)

    async def go() -> tuple[object, object]:
        await _land_waiting(executor)
        await executor.waiting_member(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)
        await executor.release_wait_point(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id="other-call")
        still_held = await executor.waiting_member(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)
        await executor.release_wait_point(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)
        return still_held, await executor.waiting_member(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)

    still_held, freed = asyncio.run(go())
    assert isinstance(still_held, RemoteContinuationRejected), f"点名别的成员的还回释放了认领：{still_held!r}"
    assert isinstance(freed, tuple) and len(freed) == 1, f"点名被认领成员的还回没释放认领：{freed!r}"


def _task_payload(state: str, *, artifact_text: str = "", status_text: str = "") -> dict:
    task: dict = {"id": REMOTE_TASK, "context_id": "ctx", "status": {"state": state}}
    if status_text:
        task["status"]["message"] = {"parts": [{"kind": "text", "text": status_text}]}
    if artifact_text:
        task["artifacts"] = [{"parts": [{"kind": "text", "text": artifact_text}]}]
    return {"jsonrpc": "2.0", "result": {"task": task}}


@pytest.mark.parametrize(
    ("payload", "want"),
    [
        (_task_payload("TASK_STATE_WORKING", artifact_text="结果"), "COMPLETED"),
        (_task_payload("TASK_STATE_SUBMITTED", status_text="结果"), "COMPLETED"),
        (_task_payload("", artifact_text="结果"), "COMPLETED"),
        (_task_payload("some-unknown-state", status_text="结果"), "COMPLETED"),
        (_task_payload("TASK_STATE_WORKING"), "FAILED"),
        (_task_payload("TASK_STATE_WORKING", artifact_text="   "), "FAILED"),
        (_task_payload("TASK_STATE_FAILED", status_text="出错了"), "FAILED"),
        (_task_payload("TASK_STATE_INPUT_REQUIRED", status_text="请补充"), "INPUT_REQUIRED"),
        (_task_payload("TASK_STATE_COMPLETED"), "COMPLETED"),
    ],
)
def test_callback_state_follows_java_callback_outcome(payload: dict, want: str) -> None:
    store = RecordingTaskStore()
    executor = _executor(store)

    async def go() -> dict:
        await executor.register_member(
            parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL, remote_task_id=REMOTE_TASK
        )
        assert await executor.claim_callback(REMOTE_TASK, payload)
        return _member(store)

    assert asyncio.run(go())["state"] == want


def test_detached_cleanup_tasks_are_referenced_until_done() -> None:
    from agent_runtime.application import serve

    async def go() -> tuple[bool, bool]:
        gate = asyncio.Event()

        async def cleanup() -> None:
            await gate.wait()

        holder: set = set()
        serve._schedule_detached(cleanup(), "判据", holder)
        gc.collect()
        held = len(holder) == 1
        gate.set()
        for _ in range(5):
            await asyncio.sleep(0)
        return held, len(holder) == 0

    held, released = asyncio.run(go())
    assert held, "只调度不等待的收尾任务没留引用，可能在跑完前被回收"
    assert released, "收尾任务完成后应移出引用集"


def test_a_late_release_does_not_hand_back_a_wait_point_another_continuation_holds() -> None:
    """同一等待点只推进一次（`CL-c9a64a25cfd9`，MUST）：迟到的还回不得动别的续接占着的等待点。

    顺序：续接 1 认领 → 续接 1 还回 → 续接 2 认领 → 续接 1 迟到的还回 → 续接 3 尝试认领。
    照上游 `RemoteInvocationCoordinatorState.removeBatch` 的两参 `remove`，只删属于自己的那一批：
    续接 1 迟到的还回带的是它自己的认领标记，已不是快照上的那个，应当什么都不做；
    于是续接 3 必须被拒，等待点仍由续接 2 占着。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import RemoteContinuationRejected

    store = RecordingTaskStore()
    executor = _executor(store)

    async def go() -> tuple[dict, object]:
        await _land_waiting(executor)
        first = await executor.waiting_member(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)
        assert isinstance(first, tuple) and first[0].claim_token, first
        await executor.release_wait_point(
            parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL, claim=first[0].claim_token
        )
        second = await executor.waiting_member(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)
        assert isinstance(second, tuple) and second[0].claim_token != first[0].claim_token
        await executor.release_wait_point(
            parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL, claim=first[0].claim_token
        )
        held = _member(store)
        third = await executor.waiting_member(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)
        return held, third

    held, third = asyncio.run(go())
    assert held["state"] == "INPUT_REQUIRED", f"认领与还回都不该改写快照：{held}"
    assert isinstance(third, RemoteContinuationRejected), f"迟到的还回释放了续接 2 的认领，同一等待点被第三条续接再次认领：{third!r}"


def test_the_owner_release_still_hands_the_wait_point_back() -> None:
    """占着等待点的那条续接自己还回时照常释放（带着自己的认领标记），下一条续接能认领。"""
    store = RecordingTaskStore()
    executor = _executor(store)

    async def go() -> tuple[dict, object]:
        await _land_waiting(executor)
        claimed = await executor.waiting_member(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)
        assert isinstance(claimed, tuple) and len(claimed) == 1, f"前置：应命中等待点，实得 {claimed!r}"
        await executor.release_wait_point(
            parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL, claim=claimed[0].claim_token
        )
        return _member(store), await executor.waiting_member(parent_task_id=PARENT, agent_id=LOCAL, tool_call_id=CALL)

    member, next_claim = asyncio.run(go())
    assert member["state"] == "INPUT_REQUIRED"
    assert isinstance(next_claim, tuple) and len(next_claim) == 1, f"自己还回之后等待点应可再认领：{next_claim!r}"


def test_a_wait_point_that_cannot_be_persisted_fails_the_batch_visibly() -> None:
    """远端要求输入、而等待点写不进快照：**整个批次失败**，不以「等输入」交回，也不改判成员结果。

    照上游 `finishBatchIfSettled`：快照写入抛出即 `completeExceptionally`，本地智能体不被恢复。
    此前本仓把它归结为该成员的 `REMOTE_ERROR` 失败并照常回灌——远端给的是「要求输入」，
    本地智能体拿到的却是一个远端从没给过的失败。只记日志时更糟：成员仍报「等输入」，而续轮
    找不到等待点，续接被静默交给本地智能体。**能失败**：写失败时不再上抛，本条转红。
    """

    class _FailingStore(RecordingTaskStore):
        async def save(self, task, context) -> None:  # noqa: ANN001
            raise OSError("故障注入：存储写失败")

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001,ANN202
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_PENDING_INPUT)

    executor = _executor(_FailingStore())
    executor.attach_caller(caller)

    async def go():  # noqa: ANN202
        return await executor.run_batch(
            [RemoteDelegation(tool_call_id=CALL, agent_id=REMOTE_AGENT)],
            parent_context_id="ctx", parent_task_id=PARENT, agent_id=LOCAL,
        )

    from agent_runtime.adapters.outbound.remote.batch_runner import (  # noqa: PLC0415
        RemoteBatchSnapshotWriteFailed,
    )

    with pytest.raises(RemoteBatchSnapshotWriteFailed) as raised:
        asyncio.run(go())
    assert isinstance(raised.value.__cause__, OSError), f"原始的存储异常应挂在原因上：{raised.value!r}"

