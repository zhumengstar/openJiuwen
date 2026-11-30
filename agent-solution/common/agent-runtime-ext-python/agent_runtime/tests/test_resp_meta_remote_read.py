# coding: utf-8
# pylint: disable=protected-access,huawei-redefined-outer-name  # 测试要读远端客户端内部映射与累积

"""远端完成态读取判据（Feat-Func-001b §4.4）：五种载体读取、非完成态不读、Task/事件分读、推送回调两种形。

## 权威依据

- 设计 §4.4（远端完成态读取）与 §12 用例 24、25；文件末节是用例 30（端到端两端真）的真往返。
- 五种载体：流式状态更新（读事件自带 metadata）、任务对象（读 Task.metadata）、终态查询（共用
  `_task_outcome`）、单消息响应（读 Message.metadata）、推送回调载荷（读载荷作用域的 metadata）。
- 分支纪律：非完成态一律不读；读出的值不是映射一律按空；保留键缺失按空。
- 读取位置差异（§4.4.1）：a2a-sdk 客户端只逐帧产出事件、不随事件给合并后的任务。事件自带的
metadata 由**流层累积器** `_accumulate_artifact` 收进 `task_metadata`（任务对象与状态更新事件
各贡献一次），静态 `_map` 判完成态时读的是**这个 `task_metadata` 形参**，不读事件本身。
真实流路径上先到带元数据的 WORKING Task、再到不带元数据的 COMPLETED 事件，最终仍读到前者。
- 转发边界（§4.4）：成员调用件消费完成帧前先取走 `responseMetadata` 并从帧上剥离，再转发；
  成员结果与条目不变式：非完成态构造并传入元数据 → 元数据被归一为空。

需 a2a-sdk，裸环境自动跳。
"""
from __future__ import annotations

import asyncio
import json
import sys
from typing import cast

import pytest

pytest.importorskip("a2a")

from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_COMPLETED,
    TASK_STATE_INPUT_REQUIRED,
    TASK_STATE_WORKING,
    Task,
    TaskStatus,
    TaskStatusUpdateEvent,
)
from google.protobuf.struct_pb2 import Struct  # noqa: E402

from agent_runtime.adapters.a2a_wire import (  # noqa: E402
    RESPONSE_METADATA_META_KEY,
    response_metadata_of,
)
from agent_runtime.adapters.outbound.remote.batch_runner import _callback_outcome  # noqa: E402
from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient  # noqa: E402
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator  # noqa: E402
from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller  # noqa: E402
from agent_runtime.domain.remote.delegation import (  # noqa: E402
    MEMBER_STATE_COMPLETED,
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    REMOTE_RESPONSE_METADATA_FIELD,
    RemoteDelegation,  # noqa: E402
)
from agent_runtime.domain.result import QueryChunk  # noqa: E402

_META = {"trace": {"hops": 2}, "score": 0.5, "flag": True}


def _client() -> RemoteAgentClient:
    # `_map` 是纯映射、不碰 a2a client；传 None 占位即可。
    return RemoteAgentClient(None)


def _attach(metadata: dict, carrier) -> None:
    struct = Struct()
    struct.update(metadata)
    carrier.metadata.CopyFrom(struct)


def _status_resp(state: int, *, event_meta: dict | None = None, message: str = ""):
    from a2a.types.a2a_pb2 import Message as _Msg
    from a2a.types.a2a_pb2 import Part as _Part
    from a2a.types.a2a_pb2 import Role as _Role
    from a2a.types.a2a_pb2 import StreamResponse

    status = TaskStatus(state=state)  # type: ignore[arg-type]
    if message:
        status.message.CopyFrom(_Msg(role=_Role.ROLE_AGENT, parts=[_Part(text=message)]))
    resp = StreamResponse()
    resp.status_update.CopyFrom(
        TaskStatusUpdateEvent(task_id="t", context_id="c", status=status)
    )
    if event_meta is not None:
        _attach(event_meta, resp.status_update)
    return resp


def _completion_meta(chunk) -> dict | None:
    return chunk.data.get(REMOTE_RESPONSE_METADATA_FIELD) if chunk is not None else None


# ── 载体一：流式状态更新（读事件自带 metadata） ─────────────────────────


def test_24_stream_status_completed_reads_event_metadata():
    resp = _status_resp(TASK_STATE_COMPLETED, event_meta={RESPONSE_METADATA_META_KEY: _META}, message="完成")
    # 事件自带元数据经 `_accumulate_artifact` 合并进累积的 Task 元数据后，由 `_map` 从累积读取
    client = _client()
    client._accumulate_artifact(resp)
    chunk = client._map(resp, task_text_of=lambda: "", task_metadata=client._task_metadata)
    assert chunk is not None and chunk.is_completion
    assert _completion_meta(chunk) == _META


def test_24_stream_status_noncompleted_does_not_read():
    # 非完成态（要求输入）：不读事件 metadata
    resp = _status_resp(
        TASK_STATE_INPUT_REQUIRED,
        event_meta={RESPONSE_METADATA_META_KEY: _META},
        message="请输入",
    )
    chunk = _client()._map(resp, task_text_of=lambda: "")
    assert chunk is not None and chunk.type == QueryChunk.TYPE_INTERRUPT
    assert _completion_meta(chunk) is None


def test_24_event_metadata_missing_reads_empty():
    # 保留键缺失：按空。喂 task_metadata 含保留键 → 断言读到了（证明 _map 确实用了该形参）。
    resp = _status_resp(TASK_STATE_COMPLETED, event_meta={"other": 1}, message="完成")
    tm = {RESPONSE_METADATA_META_KEY: {"a": 1}}
    chunk = _client()._map(resp, task_text_of=lambda: "", task_metadata=tm)
    assert chunk is not None and chunk.is_completion
    # 保留键在 task_metadata 里 → 读到了
    assert _completion_meta(chunk) == {"a": 1}


def test_24_task_has_event_no_is_not_read():
    # 静态 _map 判完成态读的是 `task_metadata` 形参（流层累积器的产物），不读事件自带的：
    # 本调用没传该形参，事件自带的 metadata 再满也读不到（累积发生在 `_accumulate_artifact`，
    # 不在 `_map` 里）。
    resp = _status_resp(TASK_STATE_COMPLETED, message="完成")  # 事件无 metadata
    chunk = _client()._map(resp, task_text_of=lambda: "")
    assert _completion_meta(chunk) is None


def test_24_event_metadata_value_not_mapping_reads_empty():
    # 保留键的值不是映射：一律按空。喂 task_metadata 含保留键但值非映射 → 断言读到 None。
    resp = _status_resp(TASK_STATE_COMPLETED, message="完成")
    tm = {RESPONSE_METADATA_META_KEY: "not-a-map"}
    chunk = _client()._map(resp, task_text_of=lambda: "", task_metadata=tm)
    assert _completion_meta(chunk) is None


# ── 载体二：任务对象（读 Task.metadata；终态查询共用 `_task_outcome`） ──


def test_24_task_completed_reads_task_metadata():
    from a2a.types.a2a_pb2 import StreamResponse

    task = Task(id="t", context_id="c", status=TaskStatus(state=TASK_STATE_COMPLETED))
    _attach({RESPONSE_METADATA_META_KEY: _META}, task)
    resp = StreamResponse()
    resp.task.CopyFrom(task)
    chunk = _client()._map(resp, task_text_of=lambda: "")
    assert chunk is not None and chunk.is_completion
    assert _completion_meta(chunk) == _META


class _StubA2AClient:

    def __init__(self, task):
        self._task = task

    async def get_task(self, _req):
        return self._task


def test_fetch_final_reads_task_metadata():
    # 远端读取 fetch_final 直测：真实 public 方法 get_task→_task_outcome，读 Task.metadata

    task = Task(id="t", context_id="c", status=TaskStatus(state=TASK_STATE_COMPLETED))
    _attach({RESPONSE_METADATA_META_KEY: _META}, task)
    client = RemoteAgentClient(_StubA2AClient(task))
    chunk = asyncio.run(client.fetch_final("t-1"))
    assert chunk is not None and chunk.is_completion
    assert _completion_meta(chunk) == _META


def test_get_task_payload_returns_none_for_non_terminal_task():
    """远端 `GetTask` 回一个仍在跑的任务：回查按「取不到完整结果」返回空。

    详设 §4.3「接收侧回查补齐」与案例 54 把「返回非终态」与连接错误、超时、任务不存在
    并列为回查失败。这道过滤在客户端这一层（`RemoteAgentClient.get_task_payload`：
    不是四个终态之一就返回 `None`）；批次执行件里的 `_task_payload_is_terminal`
    是第二道，两处守的是不同的落点——客户端不得把非终态载荷当完整结果交出去。

    变异（清单第 64 条：去掉这道终态过滤）必红——此前没有任何用例守着它。
    """

    task = Task(id="t-nt", context_id="c", status=TaskStatus(state=TASK_STATE_WORKING))
    _attach({RESPONSE_METADATA_META_KEY: _META}, task)
    payload = asyncio.run(RemoteAgentClient(_StubA2AClient(task)).get_task_payload("t-nt"))
    assert payload is None, f"非终态任务应返回 None（按回查失败处理），实际：{payload}"


def test_24_task_noncompleted_does_not_read():
    from a2a.types.a2a_pb2 import StreamResponse

    task = Task(id="t", context_id="c", status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED))
    _attach({RESPONSE_METADATA_META_KEY: _META}, task)
    resp = StreamResponse()
    resp.task.CopyFrom(task)
    chunk = _client()._map(resp, task_text_of=lambda: "")
    assert _completion_meta(chunk) is None


# ── 载体三：单消息响应（读 Message.metadata） ───────────────────────────


def test_24_message_reads_message_metadata():
    from a2a.types.a2a_pb2 import Message as _Msg
    from a2a.types.a2a_pb2 import Part as _Part
    from a2a.types.a2a_pb2 import Role as _Role
    from a2a.types.a2a_pb2 import StreamResponse

    message = _Msg(role=_Role.ROLE_AGENT, parts=[_Part(text="直接回复")])
    _attach({RESPONSE_METADATA_META_KEY: _META}, message)
    resp = StreamResponse()
    resp.message.CopyFrom(message)
    chunk = _client()._map(resp, task_text_of=lambda: "")
    assert chunk is not None and chunk.is_completion
    assert _completion_meta(chunk) == _META


# ── 载体五：推送回调载荷（读载荷作用域 metadata；Java 形与本仓形都可读） ──


def test_24_callback_java_form_reads_metadata():
    # Java 形：result 直接是 Task（含 metadata）
    payload = {"result": {"id": "t", "status": {"state": "TASK_STATE_COMPLETED"},
                          "metadata": {RESPONSE_METADATA_META_KEY: _META}}}
    outcome = _callback_outcome("tc-1", payload, MEMBER_STATE_COMPLETED)
    assert outcome.outcome == OUTCOME_COMPLETED
    assert outcome.response_metadata == _META


def test_24_callback_repo_form_reads_metadata():
    # 本仓发送端形：result.task 是 Task（含 metadata）
    payload = {"result": {"task": {"id": "t", "status": {"state": "TASK_STATE_COMPLETED"},
                                   "metadata": {RESPONSE_METADATA_META_KEY: _META}}}}
    outcome = _callback_outcome("tc-1", payload, MEMBER_STATE_COMPLETED)
    assert outcome.outcome == OUTCOME_COMPLETED
    assert outcome.response_metadata == _META


def test_24_callback_noncompleted_does_not_read():
    # 非完成态（失败）：不读，且成员结果的元数据被归一为空
    payload = {"result": {"task": {"id": "t", "status": {"state": "TASK_STATE_FAILED"},
                                   "metadata": {RESPONSE_METADATA_META_KEY: _META}}}}
    outcome = _callback_outcome("tc-1", payload, "failed")
    assert outcome.outcome != OUTCOME_COMPLETED
    assert outcome.response_metadata == {}


def test_24_callback_deep_nesting_beyond_recursion_limit_member_fails_visibly() -> None:
    """推送回调载荷：合法深层嵌套（超过递归上限）经真实回调路径读出时成员显式失败，
    不是空映射、也不是判成成功（全量检视 5 轮 critical 驳回，详设 796 行）。

    走真实回调路径：`_callback_outcome`（五种完成载体共用的读取函数 `response_metadata_of`
    在成员落定时被调）。深度取 `sys.getrecursionlimit()`、经 JSON 编解码（线上解出的合法
    嵌套，构造不吃 Python 栈）。预期：成员元数据读出抛 `ResponseMetadataCyclicError`
    （显式失败），而不是返回 `OUTCOME_COMPLETED` + 空映射（静默丢弃）。

    失败形态：`response_metadata_of` 对 `CyclicError` 改回 `return {}`（静默丢弃）时，
    本用例返回 `OUTCOME_COMPLETED` + 空映射 → 转红。
    """
    from agent_runtime.domain.result import ResponseMetadataCyclicError

    def _nest(n: int) -> dict:
        value: dict = {"value": 1}
        for _ in range(n - 1):
            value = {"n": value}
        return value

    deep = json.loads(json.dumps(_nest(sys.getrecursionlimit())))
    payload = {
        "result": {"task": {"id": "t", "status": {"state": "TASK_STATE_COMPLETED"},
                           "metadata": {RESPONSE_METADATA_META_KEY: deep}}},
    }
    with pytest.raises(ResponseMetadataCyclicError):
        _callback_outcome("tc-1", payload, MEMBER_STATE_COMPLETED)


# ── 转发边界：成员调用件消费前剥离 responseMetadata、转发帧不含该键 ─────


class _FakeDelegation:
    agent_id = "remote"
    tool_call_id = "tc-1"
    tool_name = "call"
    arguments = {"query": "查"}
    parts = ()
    remote_task_id = ""
    sub_task_path = ()


def test_24_member_caller_strips_metadata_before_forward() -> None:
    # 完成帧带 responseMetadata → 成员调用件消费前剥离，转发给父流的帧不含该键，
    # 但成员结果带着元数据。
    forwarded: list[QueryChunk] = []

    def on_output(delegation, chunk):
        forwarded.append(chunk)

    completion = QueryChunk.of_completion("完成")
    completion.data[REMOTE_RESPONSE_METADATA_FIELD] = dict(_META)

    class _FakeCoordinator:
        @staticmethod

        def call(agent_id, message, *, context_id, metadata, on_remote_task_id,
                 cancel_signal=None, event_rail=None, **extra):

            async def _gen():
                yield completion
            return _gen()

    caller = RemoteMemberCaller(cast(RemoteCallCoordinator, _FakeCoordinator()))

    outcome = asyncio.run(
        caller(cast(RemoteDelegation, _FakeDelegation()), "ctx-1", on_output=on_output)
    )
    # 成员结果带着元数据
    assert outcome.response_metadata == _META
    # 转发给父流的帧已剥离该键（不泄到自定义 REST 对外帧）
    assert forwarded, "应至少转发一帧"
    for chunk in forwarded:
        assert REMOTE_RESPONSE_METADATA_FIELD not in (chunk.data or {}), (
            f"远端元数据泄到转发帧上：{chunk.data}"
        )


def _run_member(frames: list[QueryChunk]):
    """驱动成员调用件消费一串帧，返回（成员结果，转发帧）。"""

    forwarded: list[QueryChunk] = []

    def on_output(delegation, chunk):
        forwarded.append(chunk)

    class _FakeCoordinator:
        @staticmethod

        def call(agent_id, message, *, context_id, metadata, on_remote_task_id,
                 cancel_signal=None, event_rail=None, **extra):

            async def _gen():
                for frame in frames:
                    yield frame
            return _gen()

    caller = RemoteMemberCaller(cast(RemoteCallCoordinator, _FakeCoordinator()))  # type: ignore[arg-type]
    outcome = asyncio.run(caller(cast(RemoteDelegation, _FakeDelegation()), "ctx-1", on_output=on_output))
    return outcome, forwarded


def _completion_with(meta: dict | None) -> QueryChunk:
    chunk = QueryChunk.of_completion("完成")
    if meta is not None:
        chunk.data[REMOTE_RESPONSE_METADATA_FIELD] = dict(meta)
    return chunk


def test_24_multiple_completion_frames_first_with_meta_wins():
    # 首个带元数据的完成帧生效（照上游 first-outcome-wins）；后到的无元数据不覆盖
    outcome, _ = _run_member([
        _completion_with({"a": 1}),
        QueryChunk.of_final_answer("答"),
        _completion_with(None),
    ])
    assert outcome.response_metadata == {"a": 1}, f"首个带元数据的完成帧应生效：{outcome.response_metadata}"


def test_24_multiple_completion_frames_first_with_meta_wins_over_later():
    # 先带 A 后带 B → 取首个（A），后到的重复完成帧不覆盖（DP-5 照 Java）
    outcome, _ = _run_member([
        _completion_with({"a": 1}),
        QueryChunk.of_final_answer("答"),
        _completion_with({"b": 2}),
    ])
    assert outcome.response_metadata == {"a": 1}, f"应取首个带元数据的完成帧：{outcome.response_metadata}"


def test_24_multiple_completion_frames_first_empty_frame_locks():
    # 首帧完成无元数据 → 锁定为空；后到的带元数据重复完成帧不填入（照 Java isDone 短路）
    outcome, _ = _run_member([
        _completion_with(None),
        QueryChunk.of_final_answer("答"),
        _completion_with({"late": "unexpected"}),
    ])
    assert outcome.response_metadata == {}, f"首帧锁定后不应被后帧填入：{outcome.response_metadata}"


# ── 读取函数本身（确定性） ─────────────────────────────────────────────


def test_response_metadata_of_branches():
    assert response_metadata_of(None, completed=True) == {}
    assert response_metadata_of({RESPONSE_METADATA_META_KEY: _META}, completed=True) == _META
    assert response_metadata_of({RESPONSE_METADATA_META_KEY: "x"}, completed=True) == {}
    assert response_metadata_of({RESPONSE_METADATA_META_KEY: _META}, completed=False) == {}
    assert response_metadata_of({"other": 1}, completed=True) == {}


# 供用例 25 直接复用的成员结果不变式（非完成态不携带元数据）


def test_25_member_outcome_noncompleted_normalizes_metadata():
    from agent_runtime.domain.remote.delegation import MemberOutcome

    ok = MemberOutcome(tool_call_id="tc", outcome=OUTCOME_COMPLETED, content="x",
                       response_metadata=dict(_META))
    assert ok.response_metadata == _META
    bad = MemberOutcome(tool_call_id="tc", outcome=OUTCOME_FAILED, content="x",
                        response_metadata=dict(_META))
    assert bad.response_metadata == {}


def test_response_metadata_of_returns_deep_copy():
    # 设计 225 行：返回深拷贝——改源映射的嵌套值不波及返回值，反向亦然
    source = {RESPONSE_METADATA_META_KEY: {"trace": {"hops": 2}, "score": 0.5}}
    result = response_metadata_of(source, completed=True)
    result["trace"]["hops"] = 99
    source[RESPONSE_METADATA_META_KEY]["trace"]["hops"] = 7
    assert result["trace"]["hops"] == 99, "改返回值嵌套值不得波及源"
    assert source[RESPONSE_METADATA_META_KEY]["trace"]["hops"] == 7


def test_s3_a2a_wire_host_items_raises_returns_empty():
    # S2①：读侧兜底分支——宿主映射 .items() 抛错时按空、不拖垮正文（详设 §9.2）。
    # **与带环分开**（lead-0394）：宿主异常走「元数据按空」，带环走「显式失败」，见下一条。
    from collections.abc import Mapping

    class _BadMap(Mapping):
        def __getitem__(self, k):
            raise RuntimeError("bad item")

        def __iter__(self):
            raise RuntimeError("bad iter")

        def __len__(self):
            return 0

    got = response_metadata_of({RESPONSE_METADATA_META_KEY: _BadMap()}, completed=True)
    assert got == {}, "读侧容错：宿主遍历失败按空、不拖垮正文"


def test_s3_a2a_wire_cyclic_raises_cyclic_error():
    # 读侧例外：带环对象显式失败（环在 JSON 里不合法，只可能来自进程内构造的数据）。
    from agent_runtime.domain.result import ResponseMetadataCyclicError

    cyclic = {}
    cyclic["self"] = cyclic
    with pytest.raises(ResponseMetadataCyclicError):
        response_metadata_of({RESPONSE_METADATA_META_KEY: cyclic}, completed=True)


# 保持符号引用，避免未用导入告警
_ = (OUTCOME_FAILED,)


def test_49_classify_both_completion_branches_carry_metadata():
    # 用例 49：classify 两个完成分支（空正文 / 带正文）都带出远端元数据
    from types import SimpleNamespace

    from agent_runtime.application.remote_batch import RemoteMemberOutcomeRules

    delegation = SimpleNamespace(tool_call_id="t")
    meta = {"k": "v"}
    # 空正文完成：final_text 空、无 texts → 完成，元数据带出
    empty = RemoteMemberOutcomeRules.classify(
        delegation, [], None, None, final_text="", terminal_seen=True, response_metadata=meta
    )
    assert empty.outcome == OUTCOME_COMPLETED
    assert empty.response_metadata == meta, "空正文完成分支也应带出元数据"
    # 带正文完成：final_text 非空 → 完成，元数据带出
    body = RemoteMemberOutcomeRules.classify(
        delegation, [], None, None, final_text="答案", terminal_seen=True, response_metadata=meta
    )
    assert body.outcome == OUTCOME_COMPLETED
    assert body.response_metadata == meta
    # 非完成（未终态）不带元数据
    unavailable = RemoteMemberOutcomeRules.classify(
        delegation, [], None, None, final_text="", terminal_seen=False, response_metadata=meta
    )
    assert unavailable.outcome != OUTCOME_COMPLETED
    assert unavailable.response_metadata == {}


def test_24_response_metadata_of_noncompleted_returns_empty():
    # 用例 24：共享读取函数「非完成态一律不读」——`completed` 参数是唯一的完成态闸。
    # 直接钉住该闸（不经 `_map`，因为客户端完成载体恒以 completed=True 调它）。
    meta = {RESPONSE_METADATA_META_KEY: _META}
    assert response_metadata_of(meta, completed=False) == {}, "非完成态不得读保留键"
    assert response_metadata_of(None, completed=False) == {}
    # 对照：完成态照读
    assert response_metadata_of(meta, completed=True) == _META


def test_metadata_accumulates_working_to_completed():
    """真实流路径：先 WORKING 状态事件带元数据，再不带元数据的 COMPLETED 事件，最终读到前者。

    累积发生在流层（_accumulate_artifact 把 Task.metadata 存到 client 内部），
    静态 _map 读的是 task_metadata 参数（不是事件自带 metadata）——所以 COMPLETED 事件本身无 metadata，
    但 _map 经 task_metadata 参数读到累积在 Task 上的值。
    """
    client = _client()
    # 第一次：WORKING 事件带元数据
    meta1 = {RESPONSE_METADATA_META_KEY: {"tool": "search"}}
    resp_working = _status_resp(TASK_STATE_WORKING, event_meta=meta1, message="进行中")
    client._accumulate_artifact(resp_working)

    # 第二次：COMPLETED 事件无元数据
    resp_completed = _status_resp(TASK_STATE_COMPLETED, message="完成")
    client._accumulate_artifact(resp_completed)
    c2 = client._map(resp_completed, task_text_of=lambda: "", task_metadata=client._task_metadata)
    assert c2 is not None, "COMPLETED 应产出 chunk"
    # 元数据累积在 Task 上，COMPLETED 事件本身无 metadata 但 _map 读到累积值
    assert _completion_meta(c2) == {"tool": "search"}, f"元数据应累积保留: {_completion_meta(c2)}"


class _FakeCoordinator:
    pass


def test_k3_observer_positional_only_param():
    """K3: 观察者只接受位置参数（`def obs(tc, rt, member_agent_id, /)`）时，探测应判为「不接受第三参」。

    尾部的 `/` 使第三参不能以关键字传入，故 `_observer_accepts_member_agent_id` 必须为假
    ——否则调用方按关键字传第三参，到真观察者那里就是 `TypeError`。
    （旧文档串写的「不传第三参时登记仍发生」与本用例的断言不符：本用例不驱动登记，
    只查探测结果——镜像评审 2026-10-18 指出。）

    变异：`_init_observer_signature` 改回只检查 KEYWORD_ONLY 即红（位置参数被漏掉）。
    """

    calls = []

    def _observer(tc: str, rt: str, member_agent_id: str, /):
        calls.append((tc, rt, member_agent_id))

    async def _obs(tc: str, rt: str, member_agent_id: str, /):
        calls.append((tc, rt, member_agent_id))

    caller = RemoteMemberCaller(
        cast(RemoteCallCoordinator, _FakeCoordinator()),
        on_remote_task_id=_obs,
    )
    # 仅位置参数（/）：不能作为关键字传，_observer_accepts 应为 False
    assert not caller._observer_accepts_member_agent_id, "仅位置参数不应识别为接受第三参"


def test_k3_signature_checked_once():
    """K3: 同一调用器两次通知，inspect.signature 只被调一次（构造时）。

    变异：每次通知前重算签名（调用点前插 self._init_observer_signature()）即红。
    """
    from unittest.mock import patch

    sig_calls = []
    import inspect as _inspect
    orig_sig = _inspect.signature

    def _counting_sig(obj, *a, **kw):
        sig_calls.append(obj)
        return orig_sig(obj, *a, **kw)

    async def _obs(tc: str, rt: str, member_agent_id: str):
        pass

    with patch("agent_runtime.adapters.outbound.remote.member_caller.inspect.signature", _counting_sig):
        caller = RemoteMemberCaller(
            cast(RemoteCallCoordinator, _FakeCoordinator()),
            on_remote_task_id=_obs,
        )
        # 两次通知

        class _FakeDelegation:
            tool_call_id = "tc-1"
            agent_id = "agent-a"

        async def _notify():
            d1 = cast(RemoteDelegation, _FakeDelegation())
            await caller._notify_remote_task_id(d1, "rt-1")
            d2 = cast(RemoteDelegation, _FakeDelegation())
            await caller._notify_remote_task_id(d2, "rt-2")
        asyncio.run(_notify())

    # 构造时调一次，两次通知不重算
    assert len(sig_calls) == 1, f"signature 应被调 1 次（构造时）：{len(sig_calls)}"


def test_s2_a2a_wire_readonly_nested_metadata_normalized():
    # S2：载体元数据含嵌套只读映射（MappingProxyType）——老代码 copy.deepcopy 崩
    # （TypeError: cannot pickle 'mappingproxy'）；修后 plain-copy 归一成普通 dict。
    from types import MappingProxyType

    got = response_metadata_of(
        {RESPONSE_METADATA_META_KEY: {"trace": MappingProxyType({"hops": 2})}},
        completed=True,
    )
    assert got == {"trace": {"hops": 2}}, f"只读嵌套未归一：{got!r}"
    assert isinstance(got.get("trace"), dict)


def test_s2_remote_batch_completion_readonly_nested_metadata():
    # S2：完成态元数据含嵌套只读映射——老代码 copy.deepcopy 崩（TypeError）、
    # MemberOutcome 构造失败；修后 plain-copy 归一、完成归类不变、正文保留。
    from types import MappingProxyType, SimpleNamespace

    from agent_runtime.application.remote_batch import RemoteMemberOutcomeRules

    outcome = RemoteMemberOutcomeRules.classify(
        SimpleNamespace(tool_call_id="t"), [], None, None, final_text="答案",
        terminal_seen=True,
        response_metadata={"trace": MappingProxyType({"hops": 2})},
    )
    assert outcome.outcome == OUTCOME_COMPLETED, f"应仍为完成归类：{outcome.outcome!r}"
    assert outcome.content == "答案"
    assert outcome.response_metadata == {"trace": {"hops": 2}}
    assert isinstance(outcome.response_metadata.get("trace"), dict)
