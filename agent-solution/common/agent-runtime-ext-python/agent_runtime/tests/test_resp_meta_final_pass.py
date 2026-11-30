"""FEAT-001 推送前全量终检（镜像检视 2026-10-21，提交 97c72b716）严重项的真实边界判据，主控先写，修复前为红。

成员调用件剥离转发字段时直接 ``pop`` 调用器给的完成帧，改了源对象。调用器复用同一个完成帧时，
第二次请求的元数据静默丢失。上游 Java ``A2aPartContent.extractResponseMetadata`` 复制来源映射、
不删源键。判据走父 A2A 入口两次 ``SendMessage``，第二次的最终 Task 仍须带元数据，源帧的键仍在。
"""
from __future__ import annotations

import asyncio
import collections
import json
from typing import Any

import pytest
from a2a.types.a2a_pb2 import Task

from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
from agent_runtime.application.remote_batch import RemoteMemberOutcomeRules
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    REMOTE_RESPONSE_METADATA_FIELD,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk

KEY = "_agentcore_response_metadata"


def test_remote_big_int_rounding_happens_in_the_protocol_library_and_is_passed_on_unchanged() -> None:
    """读取侧大整数：舍入发生在协议库解析报文时，本 runtime 原样传递收到的值（001b §13 刻意取舍）。

    推送前全量镜像检视（2026-10-21）报远端 ``9007199254740993`` 读成 ``9007199254740992.0``。主控逐出口推导后
    裁定容忍（ISSUE-LEDGER 2026-10-21「大整数：逐出口推导」）：a2a-sdk 的 JSON-RPC 传输用
    ``json_format.ParseDict`` 解析进 ``Task``，``Task.metadata`` 是 ``Struct``，数值一律双精度，早于本 runtime 的代码。
    本用例钉住两件事：一、损失在协议库那一步就已发生；二、本 runtime 的读取函数收到什么保留什么，不再改值，
    与上游 ``A2aPartContent.copyValue`` 的语义相同。
    """
    from google.protobuf.json_format import ParseDict  # noqa: PLC0415

    from agent_runtime.adapters.a2a_wire import response_metadata_of  # noqa: PLC0415
    from agent_runtime.adapters.outbound.remote.client import _struct_metadata  # noqa: PLC0415

    raw = {"id": "rt", "contextId": "rc", "status": {"state": "TASK_STATE_COMPLETED"},
           "metadata": {KEY: {"id": 9007199254740993}}}
    task = ParseDict(raw, Task())
    parsed = _struct_metadata(task)  # noqa: SLF001  # 客户端从协议库对象取元数据的同一个入口
    assert parsed[KEY]["id"] == 9007199254740992.0, "损失应发生在协议库解析这一步"
    assert parsed[KEY]["id"] != 9007199254740993
    got = response_metadata_of(parsed, completed=True)
    assert got == {"id": 9007199254740992.0}, "读取函数应原样传递协议库给出的值，不再改动"


# ── B-02：复制失败不得置空判成功（任务单 2026-10-21 清单终核） ──────────────────────────────────────


class _CyclicReplay:
    """远端调用器：完成帧带带环元数据（plain_copy 复制失败）。"""

    def __init__(self) -> None:
        cyclic: dict[str, object] = {}
        cyclic["self"] = cyclic
        self.frame = QueryChunk.of_completion("answer")
        self.frame.data["responseMetadata"] = cyclic

    async def call(self, *_a, **_k):
        yield self.frame


def test_member_caller_copy_failure_fails_member_not_succeeds() -> None:
    """成员调用件：带环元数据复制失败 → 成员结果失败（不是完成+空元数据）。"""
    replay = _CyclicReplay()
    caller = RemoteMemberCaller(replay)
    delegation = RemoteDelegation(
        tool_call_id="tc-1", agent_id="remote", tool_name="call",
        arguments={}, node_id="", parent_path=(), remote_task_id="",
        batch_siblings=(), claim_token="", waiting_siblings=(), parts=(),
    )

    async def run():
        return await caller(delegation, "ctx-1")

    outcome = asyncio.run(run())
    assert outcome.outcome == OUTCOME_FAILED, (
        f"带环元数据复制失败应使成员失败，实得 {outcome.outcome}"
    )


def test_batch_executor_copy_failure_fails_member_not_succeeds() -> None:
    """remote_batch 路径：带环元数据复制失败 → 成员结果失败。

    用嵌套带环（列表内嵌映射）触发 plain_copy 的 ValueError，
    验证 member_caller 的 ValueError 分支（与第一条测试同入口、不同触发形态）。
    remote_batch.py 的同形 fix 由 test_repro_completion_host_metadata_keys_raises_keeps_body 覆盖。
    """
    # 嵌套带环：列表 → 映射 → 回指
    inner: dict[str, object] = {}
    inner["ref"] = inner
    cyclic = {"items": [inner]}

    class _NestedCyclicReplay:
        async def call(self, *_a, **_k):
            frame = QueryChunk.of_completion("answer")
            frame.data[REMOTE_RESPONSE_METADATA_FIELD] = cyclic
            yield frame

    replay = _NestedCyclicReplay()
    caller = RemoteMemberCaller(replay)
    delegation = RemoteDelegation(
        tool_call_id="tc-2", agent_id="remote", tool_name="call",
        arguments={}, node_id="", parent_path=(), remote_task_id="",
        batch_siblings=(), claim_token="", waiting_siblings=(), parts=(),
    )

    async def run():
        return await caller(delegation, "ctx-2")

    outcome = asyncio.run(run())
    assert outcome.outcome == OUTCOME_FAILED, (
        f"嵌套带环元数据复制失败应使成员失败，实得 {outcome.outcome}"
    )


def test_remote_batch_classify_cyclic_metadata_fails_member() -> None:
    """remote_batch classify 路径：带环 response_metadata → 成员失败（非完成）。

    直接调 RemoteMemberOutcomeRules.classify（不经 RemoteMemberCaller），
    验证 application/remote_batch.py 的 except ValueError 分支。
    """
    cyclic: dict[str, object] = {}
    cyclic["self"] = cyclic

    delegation = RemoteDelegation(
        tool_call_id="tc-3", agent_id="remote", tool_name="call",
        arguments={}, node_id="", parent_path=(), remote_task_id="",
        batch_siblings=(), claim_token="", waiting_siblings=(), parts=(),
    )
    outcome = RemoteMemberOutcomeRules.classify(
        delegation, ["text"], None, None, "answer",
        terminal_seen=True, answer="answer",
        response_metadata=cyclic,
    )
    assert outcome.outcome == OUTCOME_FAILED, (
        f"带环元数据经 classify 应使成员失败，实得 {outcome.outcome}"
    )
    assert "循环引用" in outcome.content, (
        f"失败原因应含'循环引用'，实得 {outcome.content!r}"
    )


# ── mirror 严重项修复（2026-10-21 增量镜像检视） ────────────────────────────────────────────────────


class _HostValueErrorMapping(collections.abc.Mapping):
    """宿主映射：items() 抛 ValueError（不是带环）。继承 Mapping 让 isinstance 通过。"""

    def __init__(self) -> None:
        self._data = {"key": "value"}

    def items(self):
        raise ValueError("host traversal failure")

    def keys(self):
        return self._data.keys()

    def __getitem__(self, key):
        return self._data[key]

    def __len__(self):
        return len(self._data)

    def __iter__(self):
        return iter(self._data)


class _ErrorThenCyclicReplay:
    """先交远端失败帧，再交带环完成帧。"""

    def __init__(self) -> None:
        self.error_frame = QueryChunk.of_error("quota exceeded")
        self.error_frame.data["remoteError"] = {
            "schemaVersion": "1",
            "code": "QUOTA",
            "numericCode": 429,
            "retryable": True,
        }
        cyclic: dict[str, object] = {}
        cyclic["self"] = cyclic
        self.completion_frame = QueryChunk.of_completion("cached answer")
        self.completion_frame.data["responseMetadata"] = cyclic

    async def call(self, *_a, **_k):
        yield self.error_frame
        yield self.completion_frame


def test_host_valueerror_traversal_treated_as_empty_not_cyclic() -> None:
    """宿主映射遍历抛 ValueError（非环）→ 按空处理、正文保留、成员完成。"""
    class _HostReplay:
        async def call(self, *_a, **_k):
            frame = QueryChunk.of_completion("answer-ok")
            frame.data[REMOTE_RESPONSE_METADATA_FIELD] = _HostValueErrorMapping()
            yield frame

    caller = RemoteMemberCaller(_HostReplay())
    delegation = RemoteDelegation(
        tool_call_id="tc-h", agent_id="remote", tool_name="call",
        arguments={}, node_id="", parent_path=(), remote_task_id="",
        batch_siblings=(), claim_token="", waiting_siblings=(), parts=(),
    )

    async def run():
        return await caller(delegation, "ctx-h")

    outcome = asyncio.run(run())
    assert outcome.outcome == OUTCOME_COMPLETED, (
        f"宿主遍历 ValueError 应按空处理、成员完成，实得 {outcome.outcome}"
    )


def test_remote_error_before_cyclic_completion_not_overwritten() -> None:
    """远端失败帧在带环完成帧之前到达 → 结果保持失败（不被复制失败覆盖）。"""
    caller = RemoteMemberCaller(_ErrorThenCyclicReplay())
    delegation = RemoteDelegation(
        tool_call_id="tc-e", agent_id="remote", tool_name="call",
        arguments={}, node_id="", parent_path=(), remote_task_id="",
        batch_siblings=(), claim_token="", waiting_siblings=(), parts=(),
    )

    async def run():
        return await caller(delegation, "ctx-e")

    outcome = asyncio.run(run())
    assert outcome.outcome == OUTCOME_FAILED, (
        f"远端失败帧应先于带环完成帧，结果保持失败，实得 {outcome.outcome}"
    )
    assert "quota" in outcome.content.lower() or "QUOTA" in outcome.error_code, (
        f"应保留原始远端错误（quota），实得 content={outcome.content!r} error_code={outcome.error_code!r}"
    )


def test_remote_batch_classify_host_valueerror_treated_as_empty() -> None:
    """批量结算路径：宿主映射遍历抛 ValueError（非环）→ 成员完成、元数据为空。

    对应 lead-0394：application/remote_batch.py 此前 except ValueError 一律判带环，
    宿主 ValueError 在批量路径被误判为失败。
    """
    delegation = RemoteDelegation(
        tool_call_id="tc-bh", agent_id="remote", tool_name="call",
        arguments={}, node_id="", parent_path=(), remote_task_id="",
        batch_siblings=(), claim_token="", waiting_siblings=(), parts=(),
    )
    outcome = RemoteMemberOutcomeRules.classify(
        delegation, ["text"], None, None, "answer-ok",
        terminal_seen=True, answer="answer-ok",
        response_metadata=_HostValueErrorMapping(),
    )
    assert outcome.outcome == OUTCOME_COMPLETED, (
        f"宿主遍历 ValueError 应按空处理、成员完成，实得 {outcome.outcome}"
    )
    assert outcome.content == "answer-ok", (
        f"正文应保留，实得 {outcome.content!r}"
    )


# ── 全量终检（2026-10-21 fb80f7ebd）复现判据 ────────────────────────────────────────────────────────


def test_deep_legitimate_json_metadata_is_read_not_silently_dropped() -> None:
    """#4：合法深层 JSON（超过 Python 递归上限、但 json.loads 能解析）不得被按空吞掉。

    全量检视 critical 复现：`response_metadata_of` 的 `except Exception` 把
    `RecursionError` 也按「宿主遍历异常」处理 → 回调确认成功、元数据永久丢失。

    lead-0515 改道后：遍历与上游同形（递归、无深度上限），超出解释器承载时在入口显式失败。
    故这里**只能**两种结果之一——原样读出，或显式失败；绝不接受「按空吞掉后仍判成功」。
    """
    from agent_runtime.adapters.a2a_wire import response_metadata_of
    from agent_runtime.domain.result import ResponseMetadataCyclicError

    depth = 1500
    parsed = json.loads('{"a":' * depth + "1" + "}" * depth)
    with pytest.raises(ResponseMetadataCyclicError):
        response_metadata_of({KEY: parsed}, completed=True)


def test_classmethod_provider_is_accepted_at_assembly() -> None:
    """#7：`@classmethod` 形态的提供者不得在装配期被误拒。

    全量检视 major 复现：`require` 的签名核定把 classmethod 的绑定签名
    `(session, request)` 当成缺参数，合法宿主无法装配。
    """
    from agent_runtime.adapters.outbound.agentcore.response_metadata import (
        ResponseMetadataProvider,
    )
    from agent_runtime.bootstrap.a2a_app import require

    class _Provider:
        @classmethod
        def response_metadata(cls, session, request):
            return {"kind": "cm"}

    require(_Provider(), ResponseMetadataProvider, param="response_metadata_provider")


class _PartialProvider:
    """`functools.partial` 绑定判据的被测提供者（`self` 真被用到，不是空壳类）。"""

    def __init__(self) -> None:
        self.payload: dict[str, object] = {"kind": "partial"}

    def response_metadata(self, session, request):
        return self.payload


def test_non_descriptor_callable_keeps_receiver_argument() -> None:
    """增量复核 major：没有 `__get__` 的可调用对象不得被剥掉接收者参数。

    独立复现：`SimpleNamespace(response_metadata=functools.partial(P.response_metadata))`
    交给 `require` 被放行，而实际按协议调用 `provider.response_metadata(session, request)`
    抛 `missing 1 required positional argument` —— 装配期该拒的没拒。
    反向对照：绑定后的 `partial(P().response_metadata)` 必须放行（它确实调得通）。
    """
    import functools
    from types import SimpleNamespace

    from agent_runtime.adapters.outbound.agentcore.response_metadata import (
        ResponseMetadataProvider,
    )
    from agent_runtime.bootstrap.a2a_app import require

    unbound = SimpleNamespace(
        response_metadata=functools.partial(_PartialProvider.response_metadata)
    )
    try:
        require(unbound, ResponseMetadataProvider, param="response_metadata_provider")
    except Exception:
        pass  # 装配期拒绝：正确
    else:
        raise AssertionError(
            "未绑定接收者的 partial 实际调不通，装配期必须拒绝，不得放行"
        )

    bound = SimpleNamespace(
        response_metadata=functools.partial(_PartialProvider().response_metadata)
    )
    require(bound, ResponseMetadataProvider, param="response_metadata_provider")


class _PairsMapping(collections.abc.Mapping):
    """`items()` 返回 `list` 而非 `tuple` 的合法 `Mapping`（增量复核 2026-10-21 C1）。"""

    def __init__(self, data: dict) -> None:
        self._data = data

    def __getitem__(self, key: object) -> object:
        return self._data[key]

    def __iter__(self) -> "collections.abc.Iterator[object]":
        return iter(self._data)

    def __len__(self) -> int:
        return len(self._data)

    def items(self):  # noqa: D401 - 与 Mapping.items 同契约，只是产出 list
        return [[key, item] for key, item in self._data.items()]


def test_mapping_items_yielding_lists_is_copied_not_truncated() -> None:
    """C1：`Mapping.items()` 产出 list 时不得被当成「迭代器耗尽」。

    独立复现（增量镜像 2026-10-21）：迭代拷贝用 `isinstance(child, tuple)` 判耗尽，
    `items()` 返回 list 的合法映射整层被静默截断成 `{}`。
    """
    from agent_runtime.domain.result import response_metadata_plain_copy

    got = response_metadata_plain_copy(
        {"outer": _PairsMapping({"id": 7, "tag": "kept"})}
    )
    assert got == {"outer": {"id": 7, "tag": "kept"}}, f"映射子项被截断：{got}"


def test_pairs_mapping_response_metadata_survives_read_side() -> None:
    """C1 真实边界：`items()` 产出 list 的映射经读侧复制后内容完整。"""
    from agent_runtime.adapters.a2a_wire import response_metadata_of

    got = response_metadata_of(
        {KEY: {"outer": _PairsMapping({"id": 7, "tag": "kept"})}}, completed=True
    )
    assert got == {"outer": {"id": 7, "tag": "kept"}}, f"读侧被截断：{got}"


def test_deep_response_metadata_fails_explicitly_at_resume_construction() -> None:
    """C2（lead-0515 口径）：超出递归承载的元数据在续跑构造处显式失败，不静默丢层。

    改道后 `_deep_copy_mapping` 与上游同形（递归）；1500 层转成
    `ResponseMetadataRuleViolation`，不逸出 `RecursionError`。
    """
    from agent_runtime.domain.context import ServeRequest
    from agent_runtime.domain.result import ResponseMetadataRuleViolation

    depth = 1500
    deep: Any = json.loads('{"a":' * depth + "1" + "}" * depth)
    base = ServeRequest.of_text("续跑")

    with pytest.raises(ResponseMetadataRuleViolation):
        base.for_resume(remote_response_metadata={"call-1": deep})


def test_deep_response_metadata_survives_resume_request_construction() -> None:
    """C2 承载以内：200 层深元数据在续跑请求里逐层读出、不被截断。"""
    from agent_runtime.domain.context import ServeRequest

    depth = 200
    deep: Any = json.loads('{"a":' * depth + "1" + "}" * depth)
    base = ServeRequest.of_text("续跑")

    resumed = base.for_resume(remote_response_metadata={"call-1": deep})

    node: object = resumed.remote_response_metadata["call-1"]
    seen = 0
    while isinstance(node, dict) and "a" in node:
        node = node["a"]
        seen += 1
    assert seen == depth, f"深元数据在续跑请求里被截断：复制到 {seen} 层（期望 {depth}）"
    assert node == 1
