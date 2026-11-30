# coding: utf-8
# pylint: disable=protected-access,huawei-redefined-outer-name  # 测试替身与循环变量

"""批次持久化与续接交付判据（Feat-Func-001b §4.5）：请求快照排除、按 toolCallId 分组、两轮回灌。

## 权威依据

- 设计 §4.5（批次成员持久化与续接交付）与 §12 用例 4、28、29、45。
- 用例 4：`remote_response_metadata` 非空时，批次影子里原请求快照的键集合与字段为空时相同
  ——请求快照不得携带该字段（不进 metadata、不进请求快照）。
- 用例 28：两个完成成员带同名键不同值 → 按 `toolCallId` 分开，不同调用的同名字段互不覆盖。
- 用例 45：同批两轮，较早一轮已落定同伴（带元数据）+ 较晚一轮其他成员落定 →
  `remote_response_metadata` 同时含两轮成员各自的映射，键为各自的 `toolCallId`。
- 用例 29：自动续跑的执行请求（`_continuation_request`）不继承 `remote_response_metadata`。

需 a2a-sdk（`_request_snapshot` 经消息片段编码间接依赖），裸环境自动跳。
"""
from __future__ import annotations

import asyncio
import json
from urllib.parse import urlunsplit

import pytest

pytest.importorskip("a2a")

from agent_runtime.adapters.outbound.remote.batch_runner import (  # noqa: E402
    RemoteBatchExecutor,
    _continuation_request,
    _request_snapshot,
)
from agent_runtime.application.remote_batch import RemoteBatchSettlement  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.remote.delegation import (  # noqa: E402
    MEMBER_STATE_COMPLETED,
    MEMBER_STATE_FAILED,
    OUTCOME_COMPLETED,
    OUTCOME_PENDING_INPUT,
    BatchMemberEntry,
    MemberOutcome,
    SettledSibling,
)
from agent_runtime.tests.doubles import RecordingTaskStore


def _request(**kw: object) -> ServeRequest:
    base: dict[str, object] = dict(conversation_id="conv-1", tenant_id="t", user_id="u", space_id="s",
                messages=[{"role": "user", "content": "查余额"}], stream=True, metadata={})
    base.update(kw)
    return ServeRequest(**base)  # type: ignore[arg-type]


# ── 用例 4：请求快照排除 ───────────────────────────────────────────────


def test_04_request_snapshot_excludes_remote_response_metadata():
    with_meta = _request_snapshot(_request(remote_response_metadata={"toolCallId": {"k": "v"}}))
    without = _request_snapshot(_request())
    # 键集合与字段为空时相同；且不含 remote_response_metadata
    assert sorted(with_meta.keys()) == sorted(without.keys()), (
        f"非空字段的快照键集与空时不同：{sorted(with_meta.keys())} vs {sorted(without.keys())}"
    )
    assert "remote_response_metadata" not in with_meta
    # 也不进 metadata（该字段是独立字段，不并入 metadata）
    assert "remote_response_metadata" not in with_meta.get("metadata", {})
    # 快照其余取值两向相同
    assert with_meta == without


# ── 用例 28：按 toolCallId 分组、不合并不同调用 ─────────────────────────


def test_28_build_response_metadata_groups_by_tool_call_id():
    outcomes = {
        "tc-1": MemberOutcome(tool_call_id="tc-1", outcome=OUTCOME_COMPLETED,
                              response_metadata={"k": "a", "other": 1}),
        "tc-2": MemberOutcome(tool_call_id="tc-2", outcome=OUTCOME_COMPLETED,
                              response_metadata={"k": "b"}),
    }
    grouped = RemoteBatchSettlement.build_response_metadata(outcomes)
    # 两个成员同名键不同值 → 各自一份，互不覆盖
    assert grouped == {"tc-1": {"k": "a", "other": 1}, "tc-2": {"k": "b"}}, grouped
    # 不同 toolCallId 的同名键独立
    assert grouped["tc-1"]["k"] == "a" and grouped["tc-2"]["k"] == "b"

    # 同一 toolCallId 既在更早轮次的落定同伴里、又在本轮成果里：本轮成果覆盖，不做浅合并
    # （用例 28「不同调用做浅合并」的缺陷形态：浅合并会把两轮的同名字段混进同一份）。
    siblings = (SettledSibling(tool_call_id="tc-1", node_id="n",
                               value="old", response_metadata={"k": "old", "legacy": 1}),)
    grouped2 = RemoteBatchSettlement.build_response_metadata(outcomes, siblings)
    assert grouped2["tc-1"] == {"k": "a", "other": 1}, (
        f"本轮成果应覆盖更早轮次的同键元数据（不浅合并）：{grouped2['tc-1']}"
    )
    assert "legacy" not in grouped2["tc-1"], f"不得并入更早轮次的键：{grouped2['tc-1']}"


def test_28_noncompletion_outcome_not_grouped():
    # 非完成成员的元数据构造时已归一为空，不进映射
    from agent_runtime.domain.remote.delegation import OUTCOME_FAILED

    outcomes = {
        "tc-1": MemberOutcome(tool_call_id="tc-1", outcome=OUTCOME_FAILED,
                              response_metadata={"k": "should-be-empty"}),
    }
    grouped = RemoteBatchSettlement.build_response_metadata(outcomes)
    assert grouped == {}, f"非完成成员不应进分组：{grouped}"


# ── 用例 45：两轮回灌（较早同伴 + 本轮结果）─────────────────────────────


def test_45_build_response_metadata_merges_two_rounds():
    # 较早一轮已落定同伴（经 SettledSibling）+ 本轮其他成员落定（outcomes）
    siblings = (
        SettledSibling(tool_call_id="tc-early", node_id="n1", value="早",
                       response_metadata={"k": "early"}),
        SettledSibling(tool_call_id="tc-empty", node_id="n2", value="空",
                       response_metadata={}),
    )
    outcomes = {
        "tc-late": MemberOutcome(tool_call_id="tc-late", outcome=OUTCOME_COMPLETED,
                                 response_metadata={"k": "late"}),
    }
    grouped = RemoteBatchSettlement.build_response_metadata(outcomes, siblings)
    # 两轮成员各自的映射都在，键为各自 toolCallId；空元数据同伴不进
    assert grouped == {"tc-early": {"k": "early"}, "tc-late": {"k": "late"}}, grouped


def test_45_current_round_outcome_overrides_same_tool_call_sibling():
    # 同一 toolCallId 若既有早轮同伴又有本轮结果，本轮（outcomes）覆盖早轮（siblings）
    siblings = (SettledSibling(tool_call_id="tc-x", node_id="n", value="早",
                               response_metadata={"k": "early"}),)
    outcomes = {"tc-x": MemberOutcome(tool_call_id="tc-x", outcome=OUTCOME_COMPLETED,
                                      response_metadata={"k": "current"})}
    grouped = RemoteBatchSettlement.build_response_metadata(outcomes, siblings)
    assert grouped == {"tc-x": {"k": "current"}}, grouped


def test_45_settled_result_carries_entry_metadata():
    # Feat-Func-001b §4.5.1：`_settled_result` 显式取自条目的元数据；条目非完成态时为空
    completed = BatchMemberEntry(
        tool_call_id="tc-1", state=MEMBER_STATE_COMPLETED,
        result="远端内容", has_result=True, response_metadata={"k": "v"},
    )
    sib = RemoteBatchExecutor._settled_result(completed)
    assert sib.response_metadata == {"k": "v"}, f"_settled_result 应带上条目的元数据：{sib.response_metadata}"

    failed = BatchMemberEntry(
        tool_call_id="tc-2", state=MEMBER_STATE_FAILED,
        result="失败", has_result=True, response_metadata={"k": "should-be-empty"},
    )
    sib2 = RemoteBatchExecutor._settled_result(failed)
    assert sib2.response_metadata == {}, f"非完成态条目的元数据应为空：{sib2.response_metadata}"

    # 完成态但结构化回灌值（dict）：元数据保留（不再按回灌值类型清空，归一由条目状态保证）
    structured = BatchMemberEntry(
        tool_call_id="tc-3", state=MEMBER_STATE_COMPLETED,
        result={"ok": True, "data": "x"}, has_result=True, response_metadata={"k": "v"},
    )
    sib3 = RemoteBatchExecutor._settled_result(structured)
    assert sib3.value == {"ok": True, "data": "x"}, f"结构化回灌值应原样保留：{sib3.value}"
    assert sib3.response_metadata == {"k": "v"}, f"完成态结构化回灌值的元数据应保留：{sib3.response_metadata}"


class _T:

    def __init__(self, id_: str) -> None:
        self.id = id_
        self.metadata: dict = {}


class _Store:

    def __init__(self) -> None:
        self.tasks: dict[str, _T] = {}

    async def get(self, task_id, context):  # noqa: ANN001, ANN201
        return self.tasks.get(task_id)

    async def save(self, task, context):  # noqa: ANN001, ANN201, ARG002
        self.tasks[task.id] = task

    async def delete(self, task_id, context=None):  # noqa: ANN001, ANN201, ARG002
        self.tasks.pop(task_id, None)


async def test_43_re_registration_of_settled_member_keeps_metadata_and_result():
    # Feat-Func-001b 用例 43（改写，镜像评审 3351d38e9 严重项二，DP-5）：对**已落定**成员重登记，
    # 正文、result 与元数据三者**一起保留**（照 Java：`captureRemoteTaskId` 只在
    # `!batch.isResolved && member.state == RUNNING` 时改 `remoteTaskId`，已落定成员一个字段都不动；
    # `RemoteInvocationBatchMapper` 的快照与恢复也保留完成成员的元数据）。三者仍同命运，只是这次一起保留。
    # 原用例断言「同时清除」——那是拿我方丢正文的旧缺陷当基准，与 Java 一比那条旧行为本身是缺陷。

    task_id = "task-43"
    tool_call_id = "tc-43"
    task = _T(task_id)
    settled_entry = BatchMemberEntry(
        tool_call_id=tool_call_id, remote_task_id="remote-43",
        settled=True, state=MEMBER_STATE_COMPLETED,
        result="远端内容", has_result=True, response_metadata={"k": "v"},
    )
    task.metadata["_remote_batch"] = json.dumps({"members": [settled_entry.to_dict()]})
    store = _Store()
    store.tasks[task_id] = task

    async def caller(delegation, member_context_id, *, cancel_signal=None):  # noqa: ANN001, ANN201
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED)

    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_T)
    await executor._register_member_locked(task_id, "parent-43", tool_call_id, "remote-43b")

    snapshot = json.loads(task.metadata["_remote_batch"])
    entries = [e for e in snapshot["members"] if e["toolCallId"] == tool_call_id]
    assert len(entries) == 1, f"重登记后应仍有一条：{entries}"
    rebuilt = entries[0]
    # 三者同命运一起保留（此前被这次读改写抹掉——检视员 probe_registration.py 的复现形状）
    assert rebuilt.get("result") == "远端内容", f"正文应保留：{rebuilt}"
    assert rebuilt.get("responseMetadata") == {"k": "v"}, f"元数据应保留：{rebuilt}"
    # 仍保持已落定（不因重登记而复活）
    assert rebuilt["settled"] is True
    assert rebuilt.get("state") == MEMBER_STATE_COMPLETED, f"终态应保留：{rebuilt}"


async def test_43b_re_registration_of_sync_completed_member_keeps_outcome():
    # 全量检视 262e23ddb critical（主控裁定，DP-5 照 Java）：对**同步完成但未置 settled**
    # 的成员重登记，正文/元数据/result 同样必须保留，**不受 settled 标志影响**——
    # `captureRemoteTaskId` 只在「批次未落定且成员 RUNNING」时改 `remoteTaskId`，凡非运行态
    # 成员一个字段都不动。继承此前只加在 settled 分支（用例 43），漏了这条同步完成路径：
    # 非运行态重登记仍会把 result/responseMetadata 读改写抹掉、快照续接再读不到成功结果。

    task_id = "task-43b"
    tool_call_id = "tc-43b"
    task = _T(task_id)
    # 同步完成：state=COMPLETED 但 settled=False（重登记入口仍是 _register_member_locked，
    # 不直接改目标 entry——否则测的就不是重登记这条路径）。
    entry = BatchMemberEntry(
        tool_call_id=tool_call_id, remote_task_id="remote-43b",
        settled=False, state=MEMBER_STATE_COMPLETED,
        result="远端答案-43b", has_result=True, response_metadata={"score": 0.9},
    )
    task.metadata["_remote_batch"] = json.dumps({"members": [entry.to_dict()]})
    store = _Store()
    store.tasks[task_id] = task

    async def caller(delegation, member_context_id, *, cancel_signal=None):  # noqa: ANN001, ANN201
        return MemberOutcome(tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED)

    executor = RemoteBatchExecutor(caller, task_store=store, task_factory=_T)
    await executor._register_member_locked(task_id, "parent-43b", tool_call_id, "remote-43b")

    snapshot = json.loads(task.metadata["_remote_batch"])
    entries = [e for e in snapshot["members"] if e["toolCallId"] == tool_call_id]
    assert len(entries) == 1, f"重登记后应仍有一条：{entries}"
    rebuilt = entries[0]
    # 三者保留（非运行态重登记也保留）；不因重登记复活（settled 仍 False）；终态不退回
    assert rebuilt.get("result") == "远端答案-43b", f"正文应保留（非运行态重登记）：{rebuilt}"
    assert rebuilt.get("responseMetadata") == {"score": 0.9}, f"元数据应保留：{rebuilt}"
    assert rebuilt.get("settled") is False, f"settled 应保持 False：{rebuilt}"
    assert rebuilt.get("state") == MEMBER_STATE_COMPLETED, f"终态应保持 COMPLETED：{rebuilt}"


# ── 用例 29：自动续跑请求不继承 remote_response_metadata ─────────────────


def test_29_continuation_request_does_not_inherit_remote_response_metadata():
    snapshot = _request_snapshot(
        _request(metadata={"someKey": "v"}, remote_response_metadata={"toolCallId": {"k": "v"}})
    )
    req = _continuation_request(snapshot, parent_task_id="parent-1")
    assert req is not None
    # 自动续跑请求的 remote_response_metadata 为空（不继承）
    assert req.remote_response_metadata == {}, f"续跑请求不应继承元数据：{req.remote_response_metadata}"
    # 快照里没有该字段，恢复自然也拿不到
    assert "remote_response_metadata" not in snapshot


# ── 用例 27：同步结果落定成员时，成果元数据随条目写入快照 ─────────────────


class _T27:

    def __init__(self, id_: str) -> None:
        self.id = id_
        self.metadata: dict = {}


def test_27_sync_write_carries_outcome_metadata_to_entry():
    # Feat-Func-001b §4.5.2 / 用例 27：同步结果落定成员时，成果元数据随条目写入快照——
    # 元数据跟随被留下的条目，不论走哪条写入路径。非完成成果构造期已归一为空。
    from agent_runtime.domain.remote.delegation import RemoteDelegation

    task = _T27("task-27")
    store = RecordingTaskStore()
    store.tasks["task-27"] = task
    deleg = RemoteDelegation(tool_call_id="tc-27", agent_id="a", tool_name="t",
                             node_id="n", remote_task_id="remote-27")
    executor = RemoteBatchExecutor(lambda *a, **k: None, task_store=store, task_factory=_T27)

    # 完成成果带元数据 → 条目落盘后带出
    asyncio.run(executor._write_member_state_locked(
        "task-27", "parent-27", deleg, MEMBER_STATE_COMPLETED,
        round_id="1", result="done", has_result=True, response_metadata={"k": "v"},
    ))
    snap = json.loads(task.metadata["_remote_batch"])
    entry = [e for e in snap["members"] if e["toolCallId"] == "tc-27"][0]
    assert entry.get("responseMetadata") == {"k": "v"}, f"同步写入应带上成果元数据：{entry}"


async def test_27_sync_write_without_metadata_clears_entry_metadata():
    # 非完成成果（元数据构造期已归一为空）落定 → 条目不写元数据键
    from agent_runtime.domain.remote.delegation import RemoteDelegation

    task = _T27("task-27b")
    store = RecordingTaskStore()
    store.tasks["task-27b"] = task
    deleg = RemoteDelegation(tool_call_id="tc-27b", agent_id="a", tool_name="t",
                             node_id="n", remote_task_id="remote-27b")
    executor = RemoteBatchExecutor(lambda *a, **k: None, task_store=store, task_factory=_T27)

    def _entry():
        snap = json.loads(task.metadata["_remote_batch"])
        return [e for e in snap["members"] if e["toolCallId"] == "tc-27b"][0]

    # 预置：先写一次**带元数据**的完成态条目——没有这一步，「清除」无从证明
    # （提交前清单 B-06：原用例只写了一次空元数据，键本来就不在，判据恒真）。
    await executor._write_member_state_locked(
        "task-27b", "parent-27b", deleg, MEMBER_STATE_COMPLETED,
        round_id="1", result="ok", has_result=True, response_metadata={"k": "v"},
    )
    preset = _entry()
    assert preset.get("responseMetadata") == {"k": "v"}, (
        f"预置应写入元数据键，否则下面的断言没有对象：{preset}"
    )

    # 再写一次空元数据：条目状态不变，元数据键必须消失（不留旧值）
    await executor._write_member_state_locked(
        "task-27b", "parent-27b", deleg, MEMBER_STATE_COMPLETED,
        round_id="1", result="ok", has_result=True, response_metadata={},
    )
    entry = _entry()
    assert "responseMetadata" not in entry, (
        f"空元数据写入后不得留下旧元数据键：{entry}"
    )


# 保持符号引用，避免未用导入告警
_ = (OUTCOME_COMPLETED,)


def test_27_callback_result_fields_carry_metadata():
    # Feat-Func-001b §4.5.2 / 用例 27：回调认领写条目时，那份元数据一并写（_callback_result_fields）。
    entry = BatchMemberEntry(tool_call_id="tc-cb", remote_task_id="remote-cb")
    outcome = MemberOutcome(
        tool_call_id="tc-cb", outcome=OUTCOME_COMPLETED, content="done",
        response_metadata={"k": "v"},
    )
    fields = RemoteBatchExecutor._callback_result_fields(entry, outcome)
    assert fields["response_metadata"] == {"k": "v"}, f"回调认领应带出元数据：{fields}"
    # 非完成成果（元数据已归一为空）：写空元数据，由 to_dict 判完成态决定是否落键
    wait_outcome = MemberOutcome(
        tool_call_id="tc-cb", outcome=OUTCOME_PENDING_INPUT, content="please",
    )
    wait_fields = RemoteBatchExecutor._callback_result_fields(entry, wait_outcome)
    assert wait_fields["response_metadata"] == {}, f"等输入回调不应带元数据：{wait_fields}"


# ── 案例 53：收缩载荷回查成功 ─────────────────────────────────────────────


def test_53_shrunk_payload_backfill_success():
    """收缩回调经回查补齐：完整结果含保留键，成员落定带元数据。"""

    # 收缩载荷（webhook 超限分支的精确形态）
    shrunk = {
        "jsonrpc": "2.0",
        "result": {"task": {"id": "t53", "status": {"state": "TASK_STATE_COMPLETED"}}},
        "notificationId": "t53:TASK_STATE_COMPLETED",
    }
    # 回查返回的完整载荷
    full_payload = {
        "jsonrpc": "2.0",
        "result": {"task": {
            "id": "t53",
            "status": {"state": "TASK_STATE_COMPLETED",
                       "message": {"parts": [{"text": "短答案"}]}},
            "artifacts": [{"parts": [{"text": "短答案"}]}],
            "metadata": {"_agentcore_response_metadata": {"score": 0.9}},
        }},
        "notificationId": "t53:TASK_STATE_COMPLETED",
    }

    call_count = 0

    async def fake_fetch(agent_id: str, task_id: str):
        nonlocal call_count
        call_count += 1
        assert agent_id == "agent-a"
        assert task_id == "t53"
        return full_payload

    executor = RemoteBatchExecutor(
        caller=None, task_store=None,
        fetch_task_payload=fake_fetch,
    )

    entry = BatchMemberEntry(
        tool_call_id="tc-53", agent_id="agent-a", remote_task_id="t53",
    )

    # 验证收缩检测
    assert RemoteBatchExecutor._is_shrunk_payload(shrunk) is True
    assert RemoteBatchExecutor._is_shrunk_payload(full_payload) is False

    # 回查成功：返回完整载荷
    result = asyncio.run(executor._maybe_backfill_shrunk(entry, shrunk))
    assert result is not None, "回查成功应返回完整载荷"
    assert result == full_payload
    assert call_count == 1, f"回查应恰好一次：{call_count}"


def test_54_shrunk_payload_state_not_a_string_is_not_shrunk():
    """收缩判定只看载荷形态：`status.state` 不是字符串时判非收缩，不得抛错。

    独立检视 2026-10-18（全量 g8，major）：`status["state"] in terminal_states`
    在 state 是列表或映射时抛 TypeError——一次形态判断崩在认领路径上。
    详设 §4.3 按「`result.task` 只有 id 与终态的 status.state」判形，
    非字符串的 state 不是终态状态名，属非收缩形态，交原有落定路径处理。
    """

    for bad_state in (["TASK_STATE_COMPLETED"], {"name": "TASK_STATE_COMPLETED"}, None, 1, 0.5):
        payload = {"jsonrpc": "2.0", "result": {"task": {
            "id": "t-shape", "status": {"state": bad_state},
        }}}
        assert RemoteBatchExecutor._is_shrunk_payload(payload) is False, (
            f"非字符串的 status.state 应判非收缩，且不得抛错：{bad_state!r}"
        )


# ── 案例 54：回查失败不当空成功 ───────────────────────────────────────────


def test_54_shrunk_payload_backfill_failure():
    """回查失败（连接错误/超时/任务不存在/非终态）：不认领、不落定。

    参数化四种失败形态，经真实 _maybe_backfill_shrunk 路径。
    每种断言回查助手不认领（返回空）；成员保持未落定的快照断言在
    `test_54_shrunk_payload_backfill_failure_through_claim_callback`。
    """

    shrunk = {
        "jsonrpc": "2.0",
        "result": {"task": {"id": "t54", "status": {"state": "TASK_STATE_COMPLETED"}}},
        "notificationId": "t54:TASK_STATE_COMPLETED",
    }

    async def _fetch_connection_error(agent_id: str, task_id: str):
        raise ConnectionError("远端连接失败")

    async def _fetch_timeout(agent_id: str, task_id: str):
        raise ConnectionError("回查超时")

    async def _fetch_not_found(agent_id: str, task_id: str):
        return None  # 任务不存在 → coordinator 捕获 TaskNotFoundError 返回 None

    async def _fetch_non_terminal(agent_id: str, task_id: str):
        return None  # 非终态 → client 返回 None

    cases = [
        ("connection_error", _fetch_connection_error),
        ("timeout", _fetch_timeout),
        ("not_found", _fetch_not_found),
        ("non_terminal", _fetch_non_terminal),
    ]
    for label, fetch_fn in cases:
        executor = RemoteBatchExecutor(
            caller=None, task_store=None,
            fetch_task_payload=fetch_fn,
        )
        entry = BatchMemberEntry(
            tool_call_id="tc-54", agent_id="agent-a", remote_task_id="t54",
        )
        result = asyncio.run(executor._maybe_backfill_shrunk(entry, shrunk))
        assert result is None, f"{label}: 回查失败应返回 None（不认领）"

    # 无回查回调时：收缩载荷按未认领处理（详设 §4.3）
    executor_no_fetch = RemoteBatchExecutor(caller=None, task_store=None)
    entry2 = BatchMemberEntry(
        tool_call_id="tc-54", agent_id="agent-a", remote_task_id="t54",
    )
    result2 = asyncio.run(executor_no_fetch._maybe_backfill_shrunk(entry2, shrunk))
    assert result2 is None, "无回查回调应返回 None（不认领）"


# ── agent_id 真实路径用例（DEV-11）────────────────────────────────────────


class _AgentIdStore:

    def __init__(self):
        self.data = {}

    async def get(self, task_id, ctx=None):
        return self.data.get(task_id)

    async def save(self, task, ctx=None):
        self.data[task.id] = task

    async def delete(self, task_id, context=None):
        self.data.pop(task_id, None)

    async def list(self, request, ctx=None):

        class _Listed:

            def __init__(self, tasks):
                self.tasks = tasks
                self.next_page_token = ""
        return _Listed(list(self.data.values()))


class _AgentIdTask:

    def __init__(self, **kw):
        self.id = kw.get("id") or ""
        self.metadata = kw.get("metadata") or {}


@pytest.mark.anyio


async def test_agent_id_single_member_uses_delegation_target():
    """单成员首次登记 → 收缩回调 → 回查入参是委托目标，不是父智能体。"""
    from agent_runtime.adapters.outbound.remote.batch_context import (
        reset_batch_context,
        set_batch_context,
    )

    captured = []

    async def fake_fetch(agent_id, task_id):
        captured.append((agent_id, task_id))
        return {
            "result": {"task": {
                "id": task_id, "context_id": "c",
                "status": {"state": "TASK_STATE_COMPLETED"},
                "artifacts": [{"parts": [{"text": "ok"}]}],
            }},
        }

    store = _AgentIdStore()
    executor = RemoteBatchExecutor(
        caller=None, task_store=store, task_factory=_AgentIdTask,
        fetch_task_payload=fake_fetch,
    )

    _ctx = set_batch_context({"parent_task_id": "p", "agent_id": "PARENT"})
    claim_count = 0
    _orig_claim = executor.claim_callback

    async def _counting_claim(rid, payload):
        nonlocal claim_count
        claim_count += 1
        return await _orig_claim(rid, payload)
    executor.claim_callback = _counting_claim
    try:
        await executor.on_member_remote_id("tc-1", "rt-1", member_agent_id="remote-b")
        claimed = await _counting_claim("rt-1", {
            "result": {"task": {
                "id": "rt-1",
                "status": {"state": "TASK_STATE_COMPLETED"},
            }},
        })
        assert claim_count == 1, f"claim_callback 应被调一次: {claim_count}"
        assert claimed is True, f"应认领成功: {claimed}"
        assert captured == [("remote-b", "rt-1")], \
            f"回查入参应是委托目标: {captured}"
    finally:
        reset_batch_context(_ctx)


@pytest.mark.anyio


async def test_agent_id_batch_seed_uses_delegation_target():
    """批量种子路径：回查入参是种子的委托目标。"""
    from agent_runtime.adapters.outbound.remote.batch_context import (
        reset_batch_context,
        set_batch_context,
    )
    from agent_runtime.domain.remote.delegation import RemoteDelegation

    captured = []

    async def fake_fetch(agent_id, task_id):
        captured.append((agent_id, task_id))
        return {
            "result": {"task": {
                "id": task_id, "context_id": "c",
                "status": {"state": "TASK_STATE_COMPLETED"},
                "artifacts": [{"parts": [{"text": "ok"}]}],
            }},
        }

    store = _AgentIdStore()
    executor = RemoteBatchExecutor(
        caller=None, task_store=store, task_factory=_AgentIdTask,
        fetch_task_payload=fake_fetch,
    )

    from agent_runtime.adapters.shadow import shadow_task_id
    _ctx = set_batch_context({"parent_task_id": "p", "agent_id": "PARENT"})
    try:
        # 批量种子：_seed_queued_members 写 previous.agent_id="remote-b"
        de = RemoteDelegation(tool_call_id="tc-1", agent_id="remote-b", tool_name="fn")
        task_id = shadow_task_id(parent_task_id="p", agent_id="PARENT")
        async with executor._snapshot_lock(task_id):
            await executor._seed_queued_members(task_id, "p", [de])

        # 登记：member_agent_id 不同，但 previous.agent_id 优先
        await executor.on_member_remote_id("tc-1", "rt-1", member_agent_id="SHOULD-NOT-USE")
        # 收缩载荷 → 回查
        claimed = await executor.claim_callback("rt-1", {
            "result": {"task": {
                "id": "rt-1",
                "status": {"state": "TASK_STATE_COMPLETED"},
            }},
        })
        assert claimed is True, f"应认领成功: {claimed}"
        assert captured == [("remote-b", "rt-1")], \
            f"回查入参应是种子的委托目标: {captured}"
    finally:
        reset_batch_context(_ctx)


def test_agent_id_old_two_param_observer_still_works():
    """A3(a)：只收两参的旧观察者仍被调用（登记发生）。"""
    from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller

    registered = []

    async def old_observer(tool_call_id, remote_task_id):
        registered.append((tool_call_id, remote_task_id))

    coordinator = RemoteCallCoordinator.__new__(RemoteCallCoordinator)
    coordinator.directory = {}
    coordinator._config = None

    def _no_client(url):
        return None
    coordinator.client_factory = _no_client

    caller = RemoteMemberCaller(
        coordinator, on_remote_task_id=old_observer,
    )

    from unittest.mock import MagicMock
    delegation = MagicMock()
    delegation.tool_call_id = "tc-old"
    delegation.agent_id = "agent-target"

    result = asyncio.run(caller._notify_remote_task_id(delegation, "t-old"))
    assert result is True, "旧观察者应被调用"
    assert registered == [("tc-old", "t-old")]


def test_56_observer_signature_five_forms_registration_reaches_executor():
    """观察者签名的五种形态都要登记成功（详设案例 56；提交前清单 B-02 第二处）。

    判据交给 Python 自己的绑定规则（`sig.bind(工具调用标识, 远端标识, member_agent_id=委托目标)`：
    绑得上就追加关键字，绑不上就按旧式两参调用），不再手写「看名字与种类」的槽位规则。
    五种形态逐个走真实 `RemoteBatchExecutor`：观察者把收到的参数原样转给
    `executor.on_member_remote_id`，再断言①回调确实执行了一次、②收到的参数与形态相符、
    ③标识登记到位（随后回调能认领该成员）。

    | 形态 | 追加关键字会怎样 | 期望 |
    |---|---|---|
    | `obs(member_agent_id, remote_task_id)` | 同一参数绑定两次 | 按两参调用 |
    | `obs(a, b)` | 多余关键字 | 按两参调用 |
    | `obs(a, b, *, member_agent_id="")` | 落进仅限关键字参数 | 追加 |
    | `obs(a, b, member_agent_id="")` | 落进第三个位置参数 | 追加 |
    | `obs(member_agent_id, remote_task_id, /, **kwargs)` | 仅位置参数不吃关键字，落进 kwargs | 追加 |
    """
    from agent_runtime.adapters.outbound.remote.batch_context import (
        reset_batch_context,
        set_batch_context,
    )
    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
    from agent_runtime.domain.remote.delegation import RemoteDelegation

    def _drive(make_observer):
        """返回 (收到的调用记录, 认领结果)。"""
        calls: list[tuple[tuple, dict]] = []
        store = _AgentIdStore()
        executor = RemoteBatchExecutor(
            caller=None, task_store=store, task_factory=_AgentIdTask,
        )

        async def observer(*args, **kwargs):
            got = (args, kwargs)
            calls.append(got)
            # 观察者做的事与生产装配一致：把标识转给执行件登记（bootstrap/remote_wiring.py）
            member_agent_id = str(kwargs.get("member_agent_id", "") or "")
            await executor.on_member_remote_id(args[0], args[1], member_agent_id=member_agent_id)

        caller = RemoteMemberCaller(
            object(),  # 只用登记路径，不建客户端
            on_remote_task_id=make_observer(observer),  # type: ignore[arg-type]
        )
        ctx = set_batch_context({"parent_task_id": "p-56", "agent_id": "PARENT"})
        try:
            notified = asyncio.run(caller._notify_remote_task_id(
                RemoteDelegation(tool_call_id="tc-56", agent_id="remote-b", tool_name="call"),
                "rt-56",
            ))
            claimed = asyncio.run(executor.claim_callback("rt-56", {
                "result": {"task": {
                    "id": "rt-56", "status": {"state": "TASK_STATE_COMPLETED"},
                    "artifacts": [{"parts": [{"text": "ok"}]}],
                }},
            }))
        finally:
            reset_batch_context(ctx)
        assert notified is True, "观察者的调用不得被吞成失败"
        return calls, claimed

    def _wrap_two_arg_names():
        """旧式两参、参数名撞 `member_agent_id`（g11）：按两参调用。"""
        def make(inner):
            async def obs(member_agent_id, remote_task_id):
                await inner(member_agent_id, remote_task_id)
            return obs
        return make

    def _wrap_plain_two():
        def make(inner):
            async def obs(a, b):
                await inner(a, b)
            return obs
        return make

    def _wrap_kw_only():
        def make(inner):
            async def obs(a, b, *, member_agent_id=""):
                await inner(a, b, member_agent_id=member_agent_id)
            return obs
        return make

    def _wrap_third_positional():
        def make(inner):
            async def obs(a, b, member_agent_id=""):
                await inner(a, b, member_agent_id=member_agent_id)
            return obs
        return make

    def _wrap_positional_only_with_kwargs():
        def make(inner):
            async def obs(member_agent_id, remote_task_id, /, **kwargs):
                await inner(member_agent_id, remote_task_id, **kwargs)
            return obs
        return make

    # ①② 前两种形态只收两个位置实参，第三个关键字不得追加
    for label, make in (("旧式重名两参", _wrap_two_arg_names()), ("普通两参", _wrap_plain_two())):
        calls, claimed = _drive(make)
        assert calls == [(("tc-56", "rt-56"), {})], (
            f"{label}：应按旧式两参调用，实得 {calls}"
        )
        assert claimed is True, f"{label}：登记后应能认领成员"

    # ③④⑤ 三种形态可追加，委托目标必须到达
    for label, make in (
        ("仅限关键字", _wrap_kw_only()),
        ("第三个位置参数", _wrap_third_positional()),
        ("仅位置参数加 kwargs", _wrap_positional_only_with_kwargs()),
    ):
        calls, claimed = _drive(make)
        assert calls == [(("tc-56", "rt-56"), {"member_agent_id": "remote-b"})], (
            f"{label}：应带委托目标关键字，实得 {calls}"
        )
        assert claimed is True, f"{label}：登记后应能认领成员"


def test_agent_id_direct_connection_on_member_remote_id():
    """A3(b)：on_remote_task_id=executor.on_member_remote_id 直连，委托目标参数到达。

    验证：直连时 executor.on_member_remote_id 被调用且 member_agent_id 参数
    携带委托目标（通过 mock 包装捕获调用参数）。
    """
    from agent_runtime.adapters.outbound.remote.batch_context import (
        reset_batch_context,
        set_batch_context,
    )

    executor = RemoteBatchExecutor(caller=None, task_store=None)

    captured = []
    original = executor.on_member_remote_id

    async def _capture(tool_call_id, remote_task_id, *, member_agent_id=""):
        captured.append({"tool_call_id": tool_call_id,
                         "remote_task_id": remote_task_id,
                         "member_agent_id": member_agent_id})
        await original(tool_call_id, remote_task_id, member_agent_id=member_agent_id)

    from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller

    coordinator = RemoteCallCoordinator.__new__(RemoteCallCoordinator)
    coordinator.directory = {}
    coordinator._config = None

    def _no_client(url):
        return None
    coordinator.client_factory = _no_client

    caller = RemoteMemberCaller(
        coordinator, on_remote_task_id=_capture,
    )

    from unittest.mock import MagicMock
    delegation = MagicMock()
    delegation.tool_call_id = "tc-direct"
    delegation.agent_id = "agent-target-direct"

    token = set_batch_context({"parent_task_id": "pt", "agent_id": "pa"})
    try:
        result = asyncio.run(caller._notify_remote_task_id(delegation, "t-direct"))
    finally:
        reset_batch_context(token)
    assert result is True, "直连观察者应被调用"
    assert captured and captured[0]["member_agent_id"] == "agent-target-direct"


class _FakeEntry:
    available = True
    url = urlunsplit(("http", "fake", "", "", ""))


class _FakeEndpoint:
    timeout_s = 5.0


def test_54_shrunk_payload_task_not_found_via_coordinator():
    """A5：任务不存在——经真实 coordinator.get_task_payload 的 TaskNotFoundError 转换。

    注入的假客户端 get_task_payload 直接抛 TaskNotFoundError（模拟传输层行为），
    coordinator 应捕获并返回 None。变异（if False:）必须红。
    """
    from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator

    class _FakeClient:

        async def get_task_payload(self, task_id):
            from a2a.utils.errors import TaskNotFoundError
            raise TaskNotFoundError()

    coordinator = RemoteCallCoordinator.__new__(RemoteCallCoordinator)
    coordinator.directory = {"agent-a": _FakeEntry()}
    coordinator._config = type("_Cfg", (), {"endpoint": lambda self, aid: _FakeEndpoint()})()

    def _make_client(url):
        return _FakeClient()
    coordinator.client_factory = _make_client

    result = asyncio.run(coordinator.get_task_payload("agent-a", "t54nf"))
    assert result is None, f"TaskNotFoundError 应返回 None: {result}"




def test_54b_only_the_protocol_task_not_found_type_reads_as_missing():
    """!865 检视建议二：按**类型**认「远端任务不存在」，不按类名字符串（照上游 `RuntimeBusEventConsumer`
    的 `catch (TaskNotFoundError missing)`）。同名而不是协议库那个类的异常原样上抛，不当成任务不存在。

    修前（`type(exc).__name__ == "TaskNotFoundError"`）这条红：同名异常被吞成 `None`。
    """
    from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator

    class TaskNotFoundError(Exception):  # 与协议库同名、不是同一个类
        pass

    class _FakeClient:

        async def get_task_payload(self, task_id):
            raise TaskNotFoundError("同名不同类")

    coordinator = RemoteCallCoordinator.__new__(RemoteCallCoordinator)
    coordinator.directory = {"agent-a": _FakeEntry()}
    coordinator._config = type("_Cfg", (), {"endpoint": lambda self, aid: _FakeEndpoint()})()

    def _client_factory(url):
        del url
        return _FakeClient()

    coordinator.client_factory = _client_factory

    with pytest.raises(TaskNotFoundError):
        asyncio.run(coordinator.get_task_payload("agent-a", "t54b"))


def test_54_shrunk_payload_backfill_failure_via_coordinator_fetch():
    """B6-2：远端回查在**协调器一层**的四种失败形态（连接错误/超时/任务不存在/非终态）。

    本用例只驱动 `RemoteCallCoordinator.get_task_payload`，不含认领路径（认领路径见
    `test_54_shrunk_payload_backfill_failure_through_claim_callback`；原名写「经真实
    claim_callback」，实际未调它——镜像评审 2026-10-18 指出）。

    变异（去掉 TaskNotFoundError 转换）必须红。
    """
    from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator

    class _FakeClient:

        def __init__(self, exc=None, result=None):
            self._exc = exc
            self._result = result
            self.get_task_payload_calls = 0

        async def get_task_payload(self, task_id):
            self.get_task_payload_calls += 1
            if self._exc:
                raise self._exc
            return self._result

    def _make_executor(client):
        executor = RemoteBatchExecutor(caller=None, task_store=None)
        coordinator = RemoteCallCoordinator.__new__(RemoteCallCoordinator)
        coordinator.directory = {"agent-a": _FakeEntry()}
        coordinator._config = type("_Cfg", (), {"endpoint": lambda self, aid: _FakeEndpoint()})()

        def _factory(url):
            return client
        coordinator.client_factory = _factory
        return executor

    from a2a.utils.errors import TaskNotFoundError

    cases = [
        ("connection_error", ConnectionError("conn fail"), False),
        ("timeout", ConnectionError("timeout"), False),
        ("task_not_found", TaskNotFoundError(), False),
        ("non_terminal", None, False),  # result=None means non-terminal
    ]

    for label, exc, _expected in cases:
        if label == "non_terminal":
            client = _FakeClient(result=None)
        else:
            client = _FakeClient(exc=exc)

        coord = RemoteCallCoordinator.__new__(RemoteCallCoordinator)
        coord.directory = {"agent-a": _FakeEntry()}
        coord._config = type("_Cfg", (), {"endpoint": lambda self, aid: _FakeEndpoint()})()

        def _f(url, _client=client):
            return _client
        coord.client_factory = _f

        if label in ("task_not_found", "non_terminal"):
            result = asyncio.run(coord.get_task_payload("agent-a", "t54cb"))
            assert result is None, f"{label}: 应返回 None（不认领）"
            assert client.get_task_payload_calls == 1, (
                f"{label}: get_task_payload 应被调一次: {client.get_task_payload_calls}"
            )
        else:
            # ConnectionError 和 TimeoutError 经 coordinator 转换后仍抛 ConnectionError
            try:
                result = asyncio.run(coord.get_task_payload("agent-a", "t54cb"))
                raise AssertionError(f"{label}: 应抛异常")
            except ConnectionError:
                pass  # 回查失败：连接错误（不认领）
            assert client.get_task_payload_calls == 1, (
                f"{label}: get_task_payload 应被调一次: {client.get_task_payload_calls}"
            )


@pytest.mark.anyio
async def test_54_shrunk_payload_backfill_failure_through_claim_callback():
    """回查失败经**真实 `claim_callback`**：不认领，成员保持未落定，快照不动。

    镜像评审 2026-10-18（B-06 ②）：原用例名写「经真实 claim_callback」，实际只调
    `coordinator.get_task_payload`，认领那条路径从没跑过。本用例走真实认领入口：
    成员先经 `on_member_remote_id` 登记进影子快照，再以案例 54 点名的四种失败形态的回查
    回调（连接错误、超时、任务不存在、**返回非终态**）调用 `claim_callback`，断言返回假、
    快照里的成员仍未落定，且不得落定为空答案的成功。

    「返回非终态」这一形态此前被当回查成功（成员按收缩回调自报的终态落定）——详设
    §4.3「回查补齐」与案例 54 把它与连接错误并列：按『回灌没发生』处理。
    变异：把回查失败当空成功（或直接落定），本用例转红。
    """
    from a2a.utils.errors import TaskNotFoundError

    from agent_runtime.adapters.outbound.remote.batch_context import (
        reset_batch_context,
        set_batch_context,
    )

    shrunk = {
        "jsonrpc": "2.0",
        "result": {"task": {"id": "rt-54cb", "status": {"state": "TASK_STATE_COMPLETED"}}},
        "notificationId": "rt-54cb:TASK_STATE_COMPLETED",
    }

    async def _fetch_connection_error(agent_id, task_id):
        raise ConnectionError("conn fail")

    async def _fetch_timeout(agent_id, task_id):
        raise asyncio.TimeoutError()

    async def _fetch_not_found(agent_id, task_id):
        raise TaskNotFoundError()

    async def _fetch_non_terminal(agent_id, task_id):
        # 远端说这个任务还在跑：回查按「回灌没发生」处理，不得拿收缩回调自报的终态落定
        return {"result": {"task": {
            "id": task_id, "status": {"state": "TASK_STATE_WORKING"},
            "artifacts": [{"parts": [{"text": "半截答案"}]}],
        }}}

    for label, fetch_fn in (
        ("connection_error", _fetch_connection_error),
        ("timeout", _fetch_timeout),
        ("task_not_found", _fetch_not_found),
        ("non_terminal", _fetch_non_terminal),
    ):
        store = _AgentIdStore()
        executor = RemoteBatchExecutor(
            caller=None, task_store=store, task_factory=_AgentIdTask,
            fetch_task_payload=fetch_fn,
        )
        ctx = set_batch_context({"parent_task_id": f"p-{label}", "agent_id": "PARENT"})
        try:
            await executor.on_member_remote_id("tc-54cb", "rt-54cb", member_agent_id="remote-b")
            claimed = await executor.claim_callback("rt-54cb", shrunk)
        finally:
            reset_batch_context(ctx)

        assert claimed is False, f"{label}: 回查失败不得认领：{claimed}"
        members = []
        for task in store.data.values():
            raw = task.metadata.get("_remote_batch")
            if raw:
                members += json.loads(raw)["members"]
        assert members, f"{label}: 快照里应有该成员"
        unsettled = [m for m in members if not m.get("settled")]
        assert len(unsettled) == len(members), f"{label}: 回查失败后成员不得落定：{members}"


@pytest.mark.anyio
async def test_54_shrunk_payload_backfill_returns_another_task_is_not_claimed():
    """回查回来的是**别的任务**：按回查失败处理，不得写进当前成员。

    全量检视 2026-10-19（g8）：`_maybe_backfill_shrunk` 按 `entry.remote_task_id` 发 `GetTask`，
    拿回来的载荷过去只校验「是否终态」，不校验任务标识。标识对不上时，另一个任务的
    artifacts 与元数据会被写进当前成员（张冠李戴）。详设 §4.3 未写这一形态，详设由主控补；
    代码按同一条失败分支处理：不认领、释放判重占位、成员保持未落定。
    """
    from agent_runtime.adapters.outbound.remote.batch_context import (
        reset_batch_context,
        set_batch_context,
    )

    shrunk = {
        "jsonrpc": "2.0",
        "result": {"task": {"id": "rt-A", "status": {"state": "TASK_STATE_COMPLETED"}}},
        "notificationId": "rt-A:TASK_STATE_COMPLETED",
    }
    asked: list[str] = []

    async def _fetch_other_task(agent_id, task_id):
        asked.append(task_id)
        # 请求 rt-A，底层回一个完成任务，但标识是 rt-B
        return {"result": {"task": {
            "id": "rt-B", "status": {"state": "TASK_STATE_COMPLETED"},
            "artifacts": [{"parts": [{"text": "别的任务的答案"}]}],
        }}}

    store = _AgentIdStore()
    executor = RemoteBatchExecutor(
        caller=None, task_store=store, task_factory=_AgentIdTask,
        fetch_task_payload=_fetch_other_task,
    )
    ctx = set_batch_context({"parent_task_id": "p-id-mismatch", "agent_id": "PARENT"})
    try:
        await executor.on_member_remote_id("tc-id-mismatch", "rt-A", member_agent_id="remote-b")
        claimed = await executor.claim_callback("rt-A", shrunk)
    finally:
        reset_batch_context(ctx)

    assert asked == ["rt-A"], f"应按成员的远端标识回查：{asked}"
    assert claimed is False, f"标识对不上不得认领：{claimed}"
    members = []
    for task in store.data.values():
        raw = task.metadata.get("_remote_batch")
        if raw:
            members += json.loads(raw)["members"]
    assert members, "快照里应有该成员"
    assert all(not m.get("settled") for m in members), (
        f"标识对不上时成员不得落定，且不得写入别的任务的结果：{members}"
    )


def test_agent_id_legacy_observer_named_member_agent_id_still_runs():
    """旧式观察者的**参数名**撞上 `member_agent_id` 时仍要照常执行（全量检视 g11）。

    旧契约是 `Callable[[str, str], Awaitable[None]]`，对两个参数的名字没有任何限制；
    `async def observer(member_agent_id, remote_task_id)` 是合法写法。签名判断若只看
    「有没有一个叫 member_agent_id 的参数」而不看它占的是第几个位置，就会误判成可追加
    关键字，于是同一个参数被绑定两次，抛 TypeError 被吞，回调一次都不执行，
    远端任务标识登记不上、后续回调认领不上（对外行为与存量不等价）。
    """
    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
    from agent_runtime.domain.remote.delegation import RemoteDelegation

    registered: list[tuple[str, str]] = []

    store = _AgentIdStore()
    executor = RemoteBatchExecutor(
        caller=None, task_store=store, task_factory=_AgentIdTask,
    )

    async def legacy_observer(member_agent_id, remote_task_id):  # 检视员给的签名
        # 旧契约下第一个位置实参就是工具调用标识（名字随调用方起）；真实装配里观察者
        # 就是把标识转给执行件登记的（bootstrap/remote_wiring.py 的 on_remote_task_id）。
        registered.append((member_agent_id, remote_task_id))
        await executor.on_member_remote_id(member_agent_id, remote_task_id)

    class _Coordinator:  # 只用到调用路径，不建客户端
        pass

    caller = RemoteMemberCaller(_Coordinator(), on_remote_task_id=legacy_observer)  # type: ignore[arg-type]

    ctx = None
    from agent_runtime.adapters.outbound.remote.batch_context import (
        reset_batch_context,
        set_batch_context,
    )
    ctx = set_batch_context({"parent_task_id": "p-legacy-name", "agent_id": "PARENT"})
    try:
        # 先登记成员，再走观察者的登记路径
        asyncio.run(executor.on_member_remote_id("tc-legacy", "", member_agent_id="remote-b"))
        notified = asyncio.run(caller._notify_remote_task_id(
            RemoteDelegation(tool_call_id="tc-legacy", agent_id="remote-b", tool_name="call"),
            "rt-legacy",
        ))
        claimed = asyncio.run(executor.claim_callback("rt-legacy", {
            "result": {"task": {
                "id": "rt-legacy", "status": {"state": "TASK_STATE_COMPLETED"},
                "artifacts": [{"parts": [{"text": "ok"}]}],
            }},
        }))
    finally:
        reset_batch_context(ctx)

    assert notified is True, "旧式观察者的调用结果不得被吞成失败"
    assert registered == [("tc-legacy", "rt-legacy")], (
        f"回调必须执行一次且带对参数（第一个位置实参是工具调用标识）：{registered}"
    )
    assert claimed is True, f"标识登记成功后回调应能认领：{claimed}"


def test_f2_early_callback_survives_transient_backfill_failure():
    """F2: 早到回调补拉瞬时失败后放回早到表，第二次登记补拉恢复。

    变异：去掉 register_member 里补拉失败后的 `_remember_early` 放回即红（(1,1) 而非 (1,2)）。
    """
    from agent_runtime.adapters.outbound.remote.batch_context import (
        reset_batch_context,
        set_batch_context,
    )

    shrunk = {"result": {"task": {"id": "rt-1", "status": {"state": "TASK_STATE_COMPLETED"}}}}
    full = {"result": {"task": {"id": "rt-1", "context_id": "c",
            "status": {"state": "TASK_STATE_COMPLETED"},
            "artifacts": [{"parts": [{"text": "ok"}]}],
            "metadata": {"_agentcore_response_metadata": {"k": "v"}}}}}

    calls = []

    async def fetch(agent_id, task_id):
        calls.append((agent_id, task_id))
        if len(calls) == 1:
            raise ConnectionError("transient")
        return full

    store = _AgentIdStore()

    def _member():
        """快照里那个成员（落盘形态）。"""
        members: list[dict] = []
        for task in store.data.values():
            raw = task.metadata.get("_remote_batch")
            if raw:
                members += json.loads(raw)["members"]
        mine = [m for m in members if m.get("toolCallId") == "tc-1"]
        assert len(mine) == 1, f"快照里应恰有一个 tc-1 成员：{members}"
        return mine[0]

    async def go():
        ex = RemoteBatchExecutor(caller=None, task_store=store,
                                 task_factory=_AgentIdTask, fetch_task_payload=fetch)
        tok = set_batch_context({"parent_task_id": "p", "agent_id": "PARENT"})
        try:
            # 1) 回调先于登记到达：进早到表
            await ex.claim_callback("rt-1", shrunk)
            # 2) 第一次登记：取早到表→补拉瞬时失败
            await ex.on_member_remote_id("tc-1", "rt-1", member_agent_id="remote-b")
            first = len(calls)
            after_first = _member()
            # 3) 第二次登记：补拉恢复
            await ex.on_member_remote_id("tc-1", "rt-1", member_agent_id="remote-b")
            return first, len(calls), after_first, _member()
        finally:
            reset_batch_context(tok)

    first, total, after_first, after_second = asyncio.run(go())
    assert first == 1 and total == 2, f"补拉次数应 (1,2)：({first},{total})"

    # 补拉的**效果**断言（提交前清单 B-06：原用例只数了次数，证明不了恢复落了盘）：
    # ① 瞬时失败那一轮之后，成员仍未落定——瞬时失败不得把成员按收缩载荷的自报终态落定；
    assert not after_first.get("settled"), (
        f"补拉瞬时失败后成员不得落定：{after_first}"
    )
    assert "responseMetadata" not in after_first, (
        f"补拉没成功时不得写入元数据：{after_first}"
    )
    # ② 第二轮之后，状态、正文、元数据三者都已落盘。
    assert after_second.get("settled") is True, f"恢复后成员应落定：{after_second}"
    assert after_second.get("state") == MEMBER_STATE_COMPLETED, (
        f"恢复后状态应是完成态：{after_second}"
    )
    assert after_second.get("result") == "ok", f"正文应落盘：{after_second}"
    assert after_second.get("responseMetadata") == {"k": "v"}, (
        f"回查补齐的元数据应落盘：{after_second}"
    )
