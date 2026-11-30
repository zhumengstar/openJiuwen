# coding: utf-8

"""详设与实现一致性：Committer 检视的四条严重项（2026-10-22 主控裁定，任务书
`evidence/iter4/tasks/FEAT-001-design-consistency-fix-20261022.md`）。

## 判什么（每条都落在最终对外输出，不判中间函数）

1. **非映射元数据必须使请求失败**（裁定 1）：`ServeOrchestrator._relay` 此前先 `dict(meta)`
   再校验，非映射被转成合法映射而放行；假值（`[]`、`False`、`""`）被 `if meta` 直接跳过。
   新口径：`None` 表示没有元数据；任何不是 `Mapping` 的值按提供者缺陷使请求失败，
   对外文案以「响应元数据提供者：」开头。空映射仍表示没有元数据、请求成功。
2. **未配置提供者时对外形态与改前逐字节相同**（裁定 2）：事件 data 里的 `UserDict`
   在基准里输出为字符串，`wire_values._json_safe_recursive` 把识别从 `dict` 放宽到
   `Mapping` 之后变成了对象。通用载荷恢复只认 `dict`。
3. **源流正常走完时关闭异常不改结果**（裁定 3）：`_closing_if_possible` 此前在
   `main_exc is None` 时抛关闭异常，`_relay` 把成功请求改成失败。
   新口径：只记警告日志，不改变请求结果。
4. **还原快照时忽略非法成员元数据要留警告**（裁定 4）：§9.1 承诺警告级忽略，
   代码没有这条警告；补在 `RemoteBatchExecutor._member_entries` 读出成员条目处，
   警告不带值（用例 47）。

## 期望值从哪来

- 裁定原文见任务书（主控 2026-10-22），不是从被测代码反读。
- 基准形态取自 `evidence/iter4/resp-meta-001b/design-consistency-addb815/compat_base.jsonl`
  （改前 HEAD 的实测输出），不是从本树推导。
"""
from __future__ import annotations

import asyncio
import json
import logging
from typing import Any

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor

#: 保留键是契约字面量（上游 Java `A2aPartContent.RESPONSE_METADATA`），抄字面量。
RESPONSE_METADATA_META_KEY = "_agentcore_response_metadata"


# --------------------------------------------------------------------------
# 裁定 4：还原快照时忽略非法成员元数据要留警告（不带值）
# --------------------------------------------------------------------------

_BAD_METADATA_VALUE = "SECRET-VALUE-IN-SNAPSHOT"


class _Store:
    """最小的任务存储替身：影子任务列表 + 读写（协议库存储基类的用法子集）。"""

    def __init__(self) -> None:
        self.data: dict[str, Any] = {}

    async def get(self, task_id, ctx=None):  # noqa: ARG002
        return self.data.get(task_id)

    async def save(self, task, ctx=None):  # noqa: ARG002
        self.data[task.id] = task

    async def delete(self, task_id, context=None):  # noqa: ARG002
        self.data.pop(task_id, None)

    async def list(self, request, ctx=None):  # noqa: ARG002
        tasks = list(self.data.values())

        class _Listed:
            def __init__(self, items):
                self.tasks = items
                self.next_page_token = ""

        return _Listed(tasks)


class _Task:
    def __init__(self, **kw):
        self.id = kw.get("id") or ""
        self.metadata = kw.get("metadata") or {}


def _shadow_with_member(metadata_value: Any) -> tuple[_Store, RemoteBatchExecutor]:
    """造一个装了单个已完成成员条目的影子任务，返回存储与执行器（公开入口 `claim_callback` 用）。"""
    store = _Store()
    store.data["shadow:a:p"] = _Task(
        id="shadow:a:p",
        metadata={
            "_remote_batch": {
                "members": [
                    {
                        "toolCallId": "call-1",
                        "remoteTaskId": "rt-1",
                        "state": "COMPLETED",
                        "responseMetadata": metadata_value,
                    }
                ]
            }
        },
    )
    return store, RemoteBatchExecutor(caller=None, task_store=store, task_factory=_Task)


def _claim(store: _Store, executor: RemoteBatchExecutor) -> bool:
    payload = {"result": {"task": {"id": "rt-1", "status": {"state": "TASK_STATE_COMPLETED"}}}}

    return asyncio.run(executor.claim_callback("rt-1", payload))


def test_invalid_member_metadata_in_snapshot_logs_warning_without_value(caplog):
    """快照条目 `state=COMPLETED` 且 `responseMetadata` 非映射 ⇒ 认领成功 + 至少一条警告。

    走公开入口 `claim_callback`：真实认领链路里还原处会读两次成员条目（列表阶段与拿锁后重读），
    故警告可能不止一条——判据只要求「有」，并逐条确认不带值（用例 47）。
    """
    store, executor = _shadow_with_member(_BAD_METADATA_VALUE)
    with caplog.at_level(logging.WARNING):
        claimed = _claim(store, executor)
    assert claimed is True
    texts = [record.getMessage() for record in caplog.records]
    assert any("元数据" in text for text in texts), texts
    assert all(_BAD_METADATA_VALUE not in text for text in texts), texts


def test_valid_member_metadata_in_snapshot_restores_without_warning(caplog):
    """合法元数据照旧认领，且不产生这条警告（否则警告本身成了噪声）。"""
    store, executor = _shadow_with_member({"trace": {"hops": 2}})
    with caplog.at_level(logging.WARNING):
        claimed = _claim(store, executor)
    assert claimed is True
    assert not [record for record in caplog.records if "元数据" in record.getMessage()]


def _shadow_with_non_completed_member(
    state: str, metadata_value: Any
) -> tuple[_Store, RemoteBatchExecutor]:
    """造一个装了单个非完成态成员条目的影子任务（详设 §8/§9.1：非完成态带元数据应警告）。"""
    store = _Store()
    store.data["shadow:a:p"] = _Task(
        id="shadow:a:p",
        metadata={
            "_remote_batch": {
                "members": [
                    {
                        "toolCallId": "call-1",
                        "remoteTaskId": "rt-1",
                        "state": state,
                        "responseMetadata": metadata_value,
                    }
                ]
            }
        },
    )
    return store, RemoteBatchExecutor(caller=None, task_store=store, task_factory=_Task)


def test_non_completed_member_metadata_in_snapshot_logs_warning(caplog):
    """非 COMPLETED 成员带 `responseMetadata`（不论是否为映射）⇒ 忽略并记警告（详设 §8/§9.1）。

    详设 §8：「快照里 `responseMetadata` 不是映射，或成员非完成态却带了它」；
    §9.1：「还原时忽略非法元数据（警告级，警告写在 batch_runner 读出成员条目的比对处）」。
    判据只要求「有」警告，并逐条确认不带值（用例 47）。不要求认领成功
    （非完成态成员可能不被本次回调认领，但还原处读成员条目时警告照记）。
    """
    store, executor = _shadow_with_non_completed_member("FAILED", _BAD_METADATA_VALUE)
    with caplog.at_level(logging.WARNING):
        _claim(store, executor)
    texts = [record.getMessage() for record in caplog.records]
    assert any("元数据" in text for text in texts), texts
    assert all(_BAD_METADATA_VALUE not in text for text in texts), texts


def test_non_completed_member_dict_metadata_in_snapshot_logs_warning(caplog):
    """非 COMPLETED 成员带映射元数据也警告（非完成态的判据不看值的类型，详设 §8）。"""
    store, executor = _shadow_with_non_completed_member("FAILED", {"private": _BAD_METADATA_VALUE})
    with caplog.at_level(logging.WARNING):
        _claim(store, executor)
    texts = [record.getMessage() for record in caplog.records]
    assert any("元数据" in text for text in texts), texts
    assert all(_BAD_METADATA_VALUE not in text for text in texts), texts


def test_cyclic_metadata_callback_member_finalizes_failed(caplog):
    """回调载荷元数据带环（`ResponseMetadataCyclicError`）⇒ 成员显式落定 FAILED（详设 §9.2），不 500、不挂 WORKING。

    详设第 796 行：「超出时在入口显式失败（读侧成员失败……），不静默丢弃、不判成功」。
    改前：`_callback_outcome` 抛 `ResponseMetadataCyclicError` 逸出 → 回调 500、成员停 WORKING。
    改后：捕获 CyclicError、把该成员显式落定 FAILED（固定文案、不带元数据值）、回调不 500（200 accepted/backfilled）。
    判据走公开入口 `claim_callback`（真实认领链路），断言最终快照里的成员状态、固定文案、日志不含元数据值。
    """
    from agent_runtime.domain.remote.delegation import REMOTE_TASK_DID_NOT_COMPLETE  # noqa: PLC0415

    store = _Store()
    store.data["shadow:a:p"] = _Task(
        id="shadow:a:p",
        metadata={
            "_remote_batch": {
                "members": [
                    {"toolCallId": "call-1", "remoteTaskId": "rt-1", "state": "WORKING"}
                ]
            }
        },
    )
    executor = RemoteBatchExecutor(caller=None, task_store=store, task_factory=_Task)
    deep_meta: dict[str, Any] = {}
    deep_meta["self"] = deep_meta  # 带环
    payload = {
        "result": {
            "task": {
                "id": "rt-1",
                "status": {"state": "TASK_STATE_COMPLETED"},
                "metadata": {RESPONSE_METADATA_META_KEY: deep_meta},
            }
        }
    }
    with caplog.at_level(logging.WARNING):
        claimed = asyncio.run(executor.claim_callback("rt-1", payload))
    assert claimed is True  # 改后：不抛 CyclicError
    task = store.data.get("shadow:a:p")
    remote_batch = json.loads(task.metadata["_remote_batch"])
    members = remote_batch["members"]
    assert members[0]["state"] == "FAILED"
    # 固定文案、不带元数据值（裁决 a）
    assert members[0].get("result", {}).get("message") == REMOTE_TASK_DID_NOT_COMPLETE
    texts = [record.getMessage() for record in caplog.records]
    assert all("self" not in text for text in texts), texts


def test_cyclic_metadata_callback_re_delivery_idempotent():
    """FAILED+has_callback 成员重投递幂等：二次回调不抛、成员仍 FAILED（裁决 c）。

    `_callback_is_noop_for` 只认 COMPLETED；FAILED 成员非空操作，重投递重新应用结果。
    重投递结果仍是 FAILED（同一 CyclicError 路径），不报错、不改变状态。
    """
    store = _Store()
    store.data["shadow:a:p"] = _Task(
        id="shadow:a:p",
        metadata={
            "_remote_batch": {
                "members": [
                    {"toolCallId": "call-1", "remoteTaskId": "rt-1", "state": "WORKING"}
                ]
            }
        },
    )
    executor = RemoteBatchExecutor(caller=None, task_store=store, task_factory=_Task)
    deep_meta: dict[str, Any] = {}
    deep_meta["self"] = deep_meta
    payload = {
        "result": {
            "task": {
                "id": "rt-1",
                "status": {"state": "TASK_STATE_COMPLETED"},
                "metadata": {RESPONSE_METADATA_META_KEY: deep_meta},
            }
        }
    }
    # 第一次回调：成员落定 FAILED
    claimed_1 = asyncio.run(executor.claim_callback("rt-1", payload))
    assert claimed_1 is True
    # 第二次回调（重投递）：不抛、成员仍 FAILED
    claimed_2 = asyncio.run(executor.claim_callback("rt-1", payload))
    assert claimed_2 is True  # 二次回调仍认领（FAILED 非空操作）
    task = store.data.get("shadow:a:p")
    remote_batch = json.loads(task.metadata["_remote_batch"])
    members = remote_batch["members"]
    assert members[0]["state"] == "FAILED"
