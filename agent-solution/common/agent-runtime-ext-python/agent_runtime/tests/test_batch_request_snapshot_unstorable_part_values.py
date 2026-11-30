# coding: utf-8
# 判据直接读批次执行件存原请求的内部函数：读模块私有符号不构成受保护访问。
# pylint: disable=protected-access

"""批次影子存本轮原请求时，消息片段里 JSON 写不出的值不拖垮整个批次（Feat-Func-004b，待修清单 N134 的回退）。

## 判什么

批次执行件把本轮执行请求存进批次影子（`_request_snapshot`，照上游 `RemoteInvocationBatchMapper.requestSnapshot`），
影子以 JSON 落进任务元数据。元数据与消息里的普通值逐层过滤、JSON 写不出的丢掉；**消息片段编码后的 `data` 与
`metadata` 同样要过这道过滤**。片段里带 datetime、Decimal、set、bytes（自定义 REST 通道的 `build_context` 或
嵌入方直接构造执行请求时可以放进去）时：

1. `_request_snapshot` 的结果能写成 JSON，片段里 JSON 原生的字段原样保留，写不出的那一项丢掉；
2. 同一请求交给 `RemoteBatchExecutor.run_batch`，批次照常结束，结局与不传原请求时相同；
3. **同类：批次快照成员条目的 `parts`**（`_encoded_parts`，待修清单 N60 存首轮委派的片段）同样过这道过滤。
   委派片段来自委派中断载荷的 `attachments` 参数（`delegation_codec.build_delegation_payload`，程序化调用方可直接
   传中立片段对象），或嵌入方直接构造的 `RemoteDelegation`；两条路进来的片段带上述值时批次照常结束，
   快照里成员片段 JSON 原生的字段原样保留、写不出的丢掉。

## 期望值从哪来（不由被测代码推出）

- `_json_value` 自己的约定（「其余无法写进 JSON 的值返回 `_UNSTORABLE`，由调用方丢掉该项」），对元数据与消息
  里的普通值已如此处置；片段是同一份请求的一部分，没有理由例外。
- 改前（不存原请求）同一输入照常完成：同一执行器不传 `parent_request` 时两个成员分别为等待输入与完成。

怎样会失败：片段按 `part_to_payload` 编码后不再过滤，`_write_snapshot` 的 `json.dumps` 抛 `TypeError`，
`run_batch` 整批抛出，这一轮远端委派全部失败（成员片段一路报 `RemoteBatchSnapshotWriteFailed`，原因 `TypeError`）。
"""
from __future__ import annotations

import datetime
import decimal
import json

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")

from a2a.server.tasks import InMemoryTaskStore  # noqa: E402
from a2a.types.a2a_pb2 import Task  # noqa: E402

from agent_runtime.adapters.outbound.delegation_codec import (  # noqa: E402
    build_delegation_payload,
    parse_delegation,
)
from agent_runtime.adapters.outbound.remote import batch_runner  # noqa: E402
from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.message_part import MessagePart  # noqa: E402
from agent_runtime.domain.remote.delegation import (  # noqa: E402
    OUTCOME_COMPLETED,
    OUTCOME_PENDING_INPUT,
    MemberOutcome,
    RemoteDelegation,
)

_UNSTORABLE_VALUES = {
    "datetime": datetime.datetime(2026, 1, 1),
    "decimal": decimal.Decimal("1.5"),
    "set": {1, 2},
    "bytes": b"\x00\x01",
}


def _request(part: MessagePart) -> ServeRequest:
    return ServeRequest(
        conversation_id="conv",
        messages=[{"role": "user", "content": "hi", "parts": [part]}],
        metadata={"task_id": "parent-1"},
    )


@pytest.mark.parametrize("label", sorted(_UNSTORABLE_VALUES))
@pytest.mark.parametrize("where", ["data", "metadata"])
def test_unstorable_part_values_are_dropped_from_the_request_snapshot(label: str, where: str) -> None:
    """片段 `data` 或 `metadata` 里 JSON 写不出的一项被丢掉，其余原样保留，整份快照可写成 JSON。"""
    fields = {"keep": "v", "bad": _UNSTORABLE_VALUES[label]}
    part = MessagePart(kind="data", data=fields) if where == "data" else MessagePart(
        kind="data", data={"keep": "v"}, metadata=fields,
    )

    snapshot = batch_runner._request_snapshot(_request(part))

    json.dumps(snapshot, ensure_ascii=False)
    stored = snapshot["messages"][0]["parts"][0]
    assert stored["kind"] == "data"
    assert stored["data"]["keep"] == "v"
    assert "bad" not in stored.get(where, {})
    if where == "metadata":
        assert stored["metadata"] == {"keep": "v"}


async def _caller(delegation, ctx, *, cancel_signal=None):  # noqa: ANN001, ARG001
    waiting = delegation.tool_call_id == "a"
    return MemberOutcome(
        tool_call_id=delegation.tool_call_id,
        outcome=OUTCOME_PENDING_INPUT if waiting else OUTCOME_COMPLETED,
        content="q?" if waiting else "ok",
    )


@pytest.mark.parametrize("label", sorted(_UNSTORABLE_VALUES))
async def test_a_batch_with_unstorable_part_values_in_the_request_still_completes(label: str) -> None:
    """原请求片段带 JSON 写不出的值时，批次结局与不传原请求时相同，不整批抛出。"""
    delegations = [RemoteDelegation(tool_call_id=x, agent_id="r") for x in "ab"]
    value = _UNSTORABLE_VALUES[label]
    part = MessagePart(kind="data", data={"when": value}, metadata={"at": value})

    with_request = RemoteBatchExecutor(None, task_store=InMemoryTaskStore(), task_factory=Task)
    with_request.attach_caller(_caller)
    outcomes = await with_request.run_batch(
        delegations, parent_task_id="parent-1", parent_context_id="conv", agent_id="L",
        parent_request=_request(part),
    )

    without_request = RemoteBatchExecutor(None, task_store=InMemoryTaskStore(), task_factory=Task)
    without_request.attach_caller(_caller)
    baseline = await without_request.run_batch(
        delegations, parent_task_id="parent-1", parent_context_id="conv", agent_id="L",
    )

    assert {k: v.outcome for k, v in outcomes.items()} == {k: v.outcome for k, v in baseline.items()}
    assert {k: v.outcome for k, v in outcomes.items()} == {"a": OUTCOME_PENDING_INPUT, "b": OUTCOME_COMPLETED}


def _delegations(route: str, part: MessagePart) -> list[RemoteDelegation]:
    if route == "direct":
        return [RemoteDelegation(tool_call_id=x, agent_id="r", parts=(part,)) for x in "ab"]
    delegations = []
    for x in "ab":
        delegation = parse_delegation(build_delegation_payload(
            agent_id="r", tool_name="r", arguments={"query": "q", "attachments": [part]},
            node_id=x, tool_call_id=x,
        ))
        assert delegation is not None
        delegations.append(delegation)
    return delegations


@pytest.mark.parametrize("label", sorted(_UNSTORABLE_VALUES))
@pytest.mark.parametrize("route", ["direct", "interrupt-payload"])
async def test_unstorable_values_in_delegation_parts_are_dropped_from_the_member_entries(
    label: str, route: str,
) -> None:
    """委派片段带 JSON 写不出的值：批次照常结束，快照成员片段只留 JSON 原生的字段。"""
    value = _UNSTORABLE_VALUES[label]
    part = MessagePart(kind="data", data={"keep": "v", "bad": value}, metadata={"keep": "m", "bad": value})
    executor = RemoteBatchExecutor(None, task_store=InMemoryTaskStore(), task_factory=Task)
    executor.attach_caller(_caller)

    outcomes = await executor.run_batch(
        _delegations(route, part), parent_task_id="parent-1", parent_context_id="conv", agent_id="L",
    )

    assert {k: v.outcome for k, v in outcomes.items()} == {"a": OUTCOME_PENDING_INPUT, "b": OUTCOME_COMPLETED}
    shadow = await executor._store.get("shadow:L:parent-1", executor._call_context())
    members = executor._snapshot_of(shadow)["members"]
    assert [m["toolCallId"] for m in members] == ["a", "b"]
    for member in members:
        assert member["parts"] == [
            {"kind": "data", "data": {"keep": "v"}, "metadata": {"keep": "m"}}
        ], member["parts"]
