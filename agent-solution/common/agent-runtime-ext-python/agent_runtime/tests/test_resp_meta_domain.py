# coding: utf-8

"""响应元数据领域面判据（Feat-Func-001b-response-metadata §12.2）。

覆盖：
- `QueryResponse.metadata` 可空字段（用例 14/25 的领域面）
- 尾帧的成帧、识别与空输入拒绝（用例 4/7）
- `validate_response_metadata` 的线上安全闸（用例 5/6/8/12：非有限数、溢出整数、
  孤立代理键与串、NUL、带环、非映射输入；嵌套深度只在 A2A 承载层判，32 层放行、33 层拒绝，
  见 `check_a2a_capacity`）
- `ServeRequest.remote_response_metadata` 的内部字段纪律（用例 23/24/25：
  repr/相等性隐藏、构造期深拷贝、`with_task_id` 保留、`for_resume` 不继承）
- `aggregate_stream` 跳过尾帧、`aggregate_response` 取元数据（用例 14）
- 远端三数据类的元数据归一与快照形态（用例 27-34 的领域面）
"""

from __future__ import annotations

import asyncio

import pytest

from agent_runtime.domain.aggregate import ExecutionFailed, aggregate_response, aggregate_stream
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import (
    MEMBER_STATE_COMPLETED,
    MEMBER_STATE_FAILED,
    MEMBER_STATE_INPUT_REQUIRED,
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    REMOTE_RESPONSE_METADATA_FIELD,
    BatchMemberEntry,
    MemberOutcome,
    SettledSibling,
)
from agent_runtime.domain.result import (
    QueryChunk,
    QueryResponse,
    ResponseMetadataPayload,
    validate_response_metadata,
)

# ── QueryResponse ────────────────────────────────────────────────────────────


def test_query_response_metadata_defaults_none():
    """可空字段：缺省 `None`；作为字段值 `None` 与 `{}` 是不同值。

    对外零差异由出口层判空保证（`completed_status_event` 只在元数据非空时落保留键），
    不是字段相等性。
    """
    assert QueryResponse(result="r", conversation_id="c").metadata is None
    assert QueryResponse(result="r", conversation_id="c", metadata={}).metadata == {}
    assert QueryResponse(result="r", conversation_id="c", metadata={"a": 1}).metadata == {"a": 1}


# ── 尾帧：成帧、识别、空输入 ────────────────────────────────────────────────


def test_tail_frame_shape_and_recognition():
    """尾帧 `type=chunk`、事件名 `response_metadata`，载荷是 `ResponseMetadataPayload`。"""
    tail = QueryChunk.of_response_metadata({"a": 1})
    assert tail.type == QueryChunk.TYPE_CHUNK
    assert tail.event_type == QueryChunk.EVENT_RESPONSE_METADATA
    assert tail.content == ""
    assert tail.plugin == ""
    assert isinstance(tail.data["response_metadata"], ResponseMetadataPayload)
    assert tail.response_metadata == {"a": 1}
    assert tail.is_response_metadata


def test_native_event_named_response_metadata_is_not_a_tail_frame():
    """识别以载荷类型为准：名为 `response_metadata` 的框架原生事件不是尾帧（用例 4）。"""
    native = QueryChunk.of_event("response_metadata", content="x")
    assert native.response_metadata is None
    assert not native.is_response_metadata


def test_empty_metadata_must_not_frame():
    """空元数据不应成帧：入参为空映射抛 `ValueError`（调用方先判空）。"""
    with pytest.raises(ValueError):
        QueryChunk.of_response_metadata({})


def test_tail_frame_metadata_is_a_copy():
    """访问器返回副本：调用方改它不污染帧。"""
    tail = QueryChunk.of_response_metadata({"a": 1})
    got = tail.response_metadata
    got["a"] = 99
    assert tail.response_metadata == {"a": 1}


# ── validate_response_metadata ───────────────────────────────────────────────


def test_validate_rejects_non_mapping():
    with pytest.raises(ValueError):
        validate_response_metadata([1, 2])
    with pytest.raises(ValueError):
        validate_response_metadata("x")


def test_validate_accepts_and_copies_json_shapes():
    """合法形态：None/bool/int/有限float/UTF-8串/映射/列表/元组；返回深拷贝普通字典。"""
    value = {
        "a": None,
        "b": True,
        "c": 42,
        "d": 1.5,
        "e": "中文\0串",  # 含空字符（NUL）的字符串可以写入，不拒绝
        "f": {"g": [1, "两", None], "h": (3, 4)},
    }
    out = validate_response_metadata(value)
    assert out == {
        "a": None,
        "b": True,
        "c": 42,
        "d": 1.5,
        "e": "中文\0串",
        "f": {"g": [1, "两", None], "h": [3, 4]},
    }
    assert isinstance(out, dict) and isinstance(out["f"], dict)
    assert isinstance(out["f"]["h"], list)  # 元组归一为列表
    # 深拷贝：改输入不影响输出
    value["f"]["g"][0] = 999
    assert out["f"]["g"][0] == 1


def test_validate_rejects_nan_and_infinity():
    """非有限浮点一律违反（实测协议库结构体对它们序列化失败）。"""
    with pytest.raises(ValueError):
        validate_response_metadata({"n": float("nan")})
    with pytest.raises(ValueError):
        validate_response_metadata({"i": float("inf")})
    with pytest.raises(ValueError):
        validate_response_metadata({"d": {"e": float("-inf")}})


def test_validate_int_rejects_beyond_double_precision():
    """整数须能无损转为双精度（int(float(n)) == n），否则拒绝（详设 §13）。"""
    # 2^53、2^54 等 double 能精确表示的整数，通过
    assert validate_response_metadata({"ok": 2**53})["ok"] == 2**53
    assert validate_response_metadata({"neg": -(2**53)})["neg"] == -(2**53)
    assert validate_response_metadata({"ok54": 2**54})["ok54"] == 2**54
    assert validate_response_metadata({"neg54": -(2**54)})["neg54"] == -(2**54)
    # 2^53 + 1：通用校验放行，A2A 承载拒绝
    from agent_runtime.domain.result import check_a2a_capacity
    assert validate_response_metadata({"bad": 2**53 + 1})["bad"] == 2**53 + 1
    with pytest.raises(ValueError, match="双精度"):
        check_a2a_capacity({"bad": 2**53 + 1})
    with pytest.raises(ValueError, match="双精度"):
        check_a2a_capacity({"bad": 10**100})
    # 普通整数不受影响
    assert validate_response_metadata({"small": 42})["small"] == 42
    assert validate_response_metadata({"neg_small": -42})["neg_small"] == -42


def test_validate_rejects_lone_surrogate_in_key_and_value():
    """孤立代理字符的键与串都不可编码为 UTF-8，均违反。"""
    with pytest.raises(ValueError, match="键"):
        validate_response_metadata({"\ud800": 1})
    with pytest.raises(ValueError, match="字符串"):
        validate_response_metadata({"k": "ok\ud801"})
    # 非字符串键同样违反
    with pytest.raises(ValueError, match="键"):
        validate_response_metadata({1: "x"})


def test_validate_depth_limit_is_32_with_value_as_layer_one():
    """A2A 承载深度上限 32（值本身算第 1 层）。

    通用校验不查深度；A2A 承载限制查 ≤32 层。
    实测依据：protobuf 7.36.1 + a2a-sdk 1.0.0，d=32 OK、d=33 DecodeError。
    """
    from agent_runtime.domain.result import check_a2a_capacity

    def nest(depth: int) -> dict:
        node: object = "leaf"
        for _ in range(depth):
            node = {"k": node}
        return node  # type: ignore[return-value]

    # 通用校验放行 33 层
    assert validate_response_metadata(nest(33)) == nest(33)
    # A2A 承载：32 过、33 拒
    check_a2a_capacity(nest(32))
    with pytest.raises(ValueError, match="嵌套过深"):
        check_a2a_capacity(nest(33))
    # 列表也计入深度：1层map + 32层list = 33
    inner = 0
    for _ in range(32):
        inner = [inner]
    with pytest.raises(ValueError, match="嵌套过深"):
        check_a2a_capacity({"l": inner})


def test_validate_cycle_raises_value_error_not_recursion_error() -> None:
    """带环映射由循环引用检测挡下，抛 `ValueError` 而不是 `RecursionError`。"""
    cycle: dict = {}
    cycle["self"] = cycle
    with pytest.raises(ValueError):
        validate_response_metadata(cycle)


def test_validate_error_message_has_path_not_value():
    """违反位置给键路径、不含值。"""
    bad_value = float("nan")
    with pytest.raises(ValueError) as exc:
        validate_response_metadata({"outer": {"inner": bad_value}})
    message = str(exc.value)
    assert "outer" in message and "inner" in message
    assert repr(bad_value) not in message


# ── ServeRequest.remote_response_metadata ────────────────────────────────────


def test_remote_response_metadata_default_empty_and_hidden():
    """缺省空映射；repr 与相等性比较中隐藏（用例 23/24）。"""
    req = ServeRequest(conversation_id="c")
    assert req.remote_response_metadata == {}
    assert "remote_response_metadata" not in repr(req)
    left = ServeRequest(conversation_id="c", remote_response_metadata={"t": {"k": "v"}})
    right = ServeRequest(conversation_id="c")
    assert left == right  # compare=False：不相等的元数据不影响请求相等性
    assert "remote_response_metadata" not in repr(left)


def test_remote_response_metadata_not_from_external_metadata():
    """外部请求体里同名键不得写入它：`metadata` 与 `remote_response_metadata` 是两回事（用例 25）。"""
    req = ServeRequest(
        conversation_id="c",
        metadata={"remote_response_metadata": {"t": {"injected": True}}},
    )
    assert req.remote_response_metadata == {}
    assert "remote_response_metadata" in req.metadata


def test_remote_response_metadata_deep_copied_at_construction():
    """构造期深拷贝：构造方改自己的内层容器（含嵌套列表），请求里不变。"""
    mine = {"t1": {"k": "v", "inner": {"x": 1}, "arr": [1, {"deep": 2}]}}
    req = ServeRequest(remote_response_metadata=mine)
    mine["t1"]["k"] = "changed"
    mine["t1"]["inner"]["x"] = 999
    mine["t1"]["arr"][1]["deep"] = 999
    assert req.remote_response_metadata == {"t1": {"k": "v", "inner": {"x": 1}, "arr": [1, {"deep": 2}]}}


def test_with_task_id_preserves_remote_response_metadata():
    """`with_task_id` 保留该字段（用例 25）。"""
    req = ServeRequest(conversation_id="c", remote_response_metadata={"t": {"k": "v"}})
    derived = req.with_task_id("task-1")
    assert derived.remote_response_metadata == {"t": {"k": "v"}}
    assert derived.task_id == "task-1"


def test_for_resume_does_not_inherit_but_takes_explicit_mapping():
    """`for_resume` 不继承被续接请求上的值，只取显式传入的映射（用例 25）。"""
    req = ServeRequest(
        conversation_id="c",
        messages=[{"role": "user", "content": "hi"}],
        remote_response_metadata={"t-prev": {"k": "v"}},
    )
    # 不传：派生请求上为空
    assert req.for_resume(user_supplement="s").remote_response_metadata == {}
    # 显式传：只取传入的那份，不含旧值
    derived = req.for_resume(user_supplement="s", remote_response_metadata={"t-new": {"k": "v"}})
    assert derived.remote_response_metadata == {"t-new": {"k": "v"}}
    assert derived.is_resume


# ── aggregate_stream / aggregate_response ────────────────────────────────────


def _run(coro):
    return asyncio.run(coro)


def _stream(chunks):
    async def gen():
        for chunk in chunks:
            yield chunk

    return gen()


# 用例 14 的「带终答」变体已删（2026-10-20 返工）：
# 有终答时 _aggregate_chunks 直接返回终答，尾帧是否混进增量不影响返回值，
# 任何聚合处变异都打不红它。用例 14 由 _without_final 那条守着。




def test_aggregate_stream_skips_tail_frame_without_final():
    """无终答、只有增量与尾帧时：尾帧内容不进增量拼接（用例 14 的另一面）。"""
    tail = QueryChunk(
        type=QueryChunk.TYPE_CHUNK,
        data={
            "event_type": QueryChunk.EVENT_RESPONSE_METADATA,
            "content": "尾帧内容",
            "plugin": "",
            "response_metadata": ResponseMetadataPayload({"a": 1}),
        },
    )
    chunks = [QueryChunk.of_event("thought", content="正文"), tail]
    assert _run(aggregate_stream(_stream(chunks))) == "正文"


def test_aggregate_response_returns_metadata_from_tail():
    """`aggregate_response` 带 `metadata`（用例 14）。"""
    chunks = [
        QueryChunk.of_event("thought", content="想"),
        QueryChunk.of_final_answer("终答"),
        QueryChunk.of_response_metadata({"a": 1}),
    ]
    response = _run(aggregate_response(_stream(chunks), conversation_id="c"))
    assert response.result == "终答"
    assert response.conversation_id == "c"
    assert response.metadata == {"a": 1}


def test_aggregate_response_metadata_none_without_tail():
    """没有尾帧时 `metadata` 为 `None`。"""
    response = _run(aggregate_response(_stream([QueryChunk.of_final_answer("x")]), "c"))
    assert response.metadata is None


def test_aggregate_response_error_frame_still_raises():
    """错误帧照旧抬回异常（聚合只在成功路径上）。"""
    chunks = [QueryChunk.of_response_metadata({"a": 1}), QueryChunk.of_error("炸了")]
    with pytest.raises(ExecutionFailed):
        _run(aggregate_response(_stream(chunks), "c"))


# ── 远端三数据类 ─────────────────────────────────────────────────────────────


def test_member_outcome_normalizes_metadata_on_non_completion():
    """仅完成态非空，其余态构造时归一为空（用例 27 的领域面）。"""
    assert MemberOutcome(tool_call_id="t", outcome=OUTCOME_COMPLETED, content="r",
                         response_metadata={"k": "v"}).response_metadata == {"k": "v"}
    assert MemberOutcome(tool_call_id="t", outcome=OUTCOME_FAILED,
                         response_metadata={"k": "v"}).response_metadata == {}
    assert MemberOutcome(tool_call_id="t", outcome=OUTCOME_PENDING_INPUT,
                         response_metadata={"k": "v"}).response_metadata == {}


def test_member_outcome_metadata_not_in_backfill_value():
    """元数据不进回灌值 `to_backfill_value`。"""
    outcome = MemberOutcome(
        tool_call_id="t", outcome=OUTCOME_COMPLETED, content="远端内容",
        response_metadata={"k": "v"},
    )
    assert outcome.to_backfill_value() == "远端内容"


def test_batch_member_entry_snapshot_roundtrip():
    """快照键 `responseMetadata`：仅完成态且非空才写；还原仅完成态且为映射才读（用例 27-29）。"""
    completed = BatchMemberEntry(
        tool_call_id="t", state=MEMBER_STATE_COMPLETED,
        result="远端内容", has_result=True,
        response_metadata={"k": "v"},
    )
    raw = completed.to_dict()
    assert raw[REMOTE_RESPONSE_METADATA_FIELD] == {"k": "v"}
    assert dict(BatchMemberEntry.from_dict(raw).response_metadata) == {"k": "v"}

    # 非完成态：写侧不落键
    failed = BatchMemberEntry(tool_call_id="t", state=MEMBER_STATE_FAILED,
                              response_metadata={"k": "v"})
    assert REMOTE_RESPONSE_METADATA_FIELD not in failed.to_dict()
    assert failed.response_metadata == {}

    # 等输入态落盘的元数据读不回来
    raw_input = {"toolCallId": "t", "state": MEMBER_STATE_INPUT_REQUIRED,
                 REMOTE_RESPONSE_METADATA_FIELD: {"k": "v"}}
    assert BatchMemberEntry.from_dict(raw_input).response_metadata == {}

    # 旧条目没有该键：读回空，不凭空长出
    assert BatchMemberEntry.from_dict(
        {"toolCallId": "t", "state": MEMBER_STATE_COMPLETED, "result": "r"}
    ).response_metadata == {}

    # 落盘里元数据不是映射：读回空
    raw_bad = {"toolCallId": "t", "state": MEMBER_STATE_COMPLETED,
               REMOTE_RESPONSE_METADATA_FIELD: "not-a-mapping"}
    assert BatchMemberEntry.from_dict(raw_bad).response_metadata == {}


def test_s3_delegation_read_mappingproxy_normalized():
    # S3：落盘条目元数据含嵌套只读映射（合成：真实源为 JSON 普通 dict，此例证 plain-copy 兜住只读）：
    # 老 deepcopy 崩（cannot pickle 'mappingproxy'）；修后归一。
    from types import MappingProxyType

    raw = {"toolCallId": "t", "state": MEMBER_STATE_COMPLETED,
           REMOTE_RESPONSE_METADATA_FIELD: {"trace": MappingProxyType({"hops": 2})}}
    got = BatchMemberEntry.from_dict(raw).response_metadata
    assert got == {"trace": {"hops": 2}}, f"只读嵌套未归一：{got!r}"
    assert isinstance(got.get("trace"), dict)


def test_s3_delegation_write_metadata_not_shared():
    # S3：写侧落盘元数据是递归拷贝——改落盘形态的嵌套不波及成员条目源（浅拷贝变异下会共享、红）。
    entry = BatchMemberEntry(
        tool_call_id="t", state=MEMBER_STATE_COMPLETED, result="r", has_result=True,
        response_metadata={"trace": {"hops": 2}},
    )
    raw = entry.to_dict()
    raw[REMOTE_RESPONSE_METADATA_FIELD]["trace"]["hops"] = 99
    assert entry.response_metadata["trace"]["hops"] == 2, "改落盘形态嵌套不得波及成员条目源"


def test_settled_sibling_metadata_only_on_completion():
    """同伴元数据按状态归一：完成态保留（无论回灌值类型），非完成态的归一在
    写入侧（`BatchMemberEntry.__post_init__`）完成，`SettledSibling` 本身不再
    按回灌值类型二次清空。
    """
    completed = SettledSibling(tool_call_id="t", node_id="n", value="远端内容",
                               response_metadata={"k": "v"})
    assert completed.response_metadata == {"k": "v"}
    # 完成态但结构化回灌值（dict）：元数据保留（不再按值类型清空）
    completed_structured = SettledSibling(tool_call_id="t", node_id="n",
                                         value={"ok": True, "data": "x"}, response_metadata={"k": "v"})
    assert completed_structured.response_metadata == {"k": "v"}


def test_38_from_dict_tolerates_unknown_keys():
    # 用例 38：落盘条目里混有别的写入方留的未知键 → 不报错、正常还原（旧键被忽略）
    raw = {
        "toolCallId": "t",
        "state": MEMBER_STATE_COMPLETED,
        "result": "r",
        "someUnknownForeignKey": {"weird": [1, 2, 3]},
        REMOTE_RESPONSE_METADATA_FIELD: {"k": "v"},
    }
    entry = BatchMemberEntry.from_dict(raw)
    assert entry is not None, "未知键不应导致条目读回失败"
    assert entry.tool_call_id == "t"
    assert entry.response_metadata == {"k": "v"}
    # 未知键不进入还原后的条目面
    assert not hasattr(entry, "someUnknownForeignKey")


class _AcloseFailingIterator:
    """迭代器：产出若干帧后耗尽；aclose 抛 RuntimeError。"""

    def __init__(self, chunks):
        self._chunks = list(chunks)
        self._idx = 0

    def __aiter__(self):
        return self

    async def __anext__(self):
        if self._idx >= len(self._chunks):
            raise StopAsyncIteration
        c = self._chunks[self._idx]
        self._idx += 1
        return c

    async def aclose(self):
        raise RuntimeError("aclose failed")


@pytest.mark.anyio
async def test_aggregate_aclose_failure_success_path_raises():
    """A6 情形 1：主路径成功、aclose 抛 RuntimeError → RuntimeError 抬出。"""

    chunks = [
        QueryChunk.of_chunk({"text": "hello"}),
    ]
    with pytest.raises(RuntimeError, match="aclose failed"):
        await aggregate_stream(_AcloseFailingIterator(chunks))


@pytest.mark.anyio
async def test_aggregate_aclose_failure_main_exc_gets_note():
    """A6 情形 2：主路径抛 ExecutionFailed、aclose 也抛 → ExecutionFailed 抬出且 __notes__ 含关闭失败。"""

    chunks = [
        QueryChunk.of_error({"message": "boom"}),
    ]
    with pytest.raises(ExecutionFailed) as exc_info:
        await aggregate_stream(_AcloseFailingIterator(chunks))
    assert any("RuntimeError" in note for note in (exc_info.value.__notes__ or [])), (
        f"__notes__ 应含关闭失败: {exc_info.value.__notes__}"
    )
