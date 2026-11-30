# coding: utf-8
# 替身传输的 stream 方法读的是闭包里的块序列，不读 self——它模拟的是传输接口的形状，
# 形状由被替身的接口规定。华为规则名与标准 pylint 名都要写，本机与上游各认一个。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator

"""远端委派与领域聚合根的终态语义（Feat-Func-002b §4.4，施工台账 QCT 第 7 步）。

## 它锁什么

四个消费点从旧标记 `is_final_answer` 改读事件名后，各自的「终答优先、完成正文回落」：

- 远端工具（`adapters/outbound/remote/remote_tool.py`）：终答块是工具结果；只有完成信号时用其正文
- 领域聚合根（`domain/aggregate.py`）：终答块 → 完成正文 → 拼增量，三级
- 远端客户端（`adapters/outbound/remote/client.py`）：**带上游终态标记的 artifact 就是终答块**，
  不管帧里的事件名——上游 `A2aPartContent.extractTaskResult` 两级取结果的第一级；
  Java 的结构化终答（DataPart 是业务值本身）照上游 `A2aPartContent.extract` 序列化成 JSON 串
- 成员调用（`adapters/outbound/remote/member_caller.py`）：完成正文进状态文本回落位——
  由冻结集内的 `test_differential_member_results` 与本份第三条一起看住

## 每条判据怎样会失败

对应消费点漏掉回落、反转优先序、或不认终态标记，该条即红。
"""
from __future__ import annotations

import asyncio
import json
from typing import Any

from a2a.types.a2a_pb2 import Artifact, Part, StreamResponse, TaskArtifactUpdateEvent
from google.protobuf.json_format import MessageToDict

from agent_runtime.adapters.a2a_wire import TERMINAL_RESULT_META_KEY
from agent_runtime.adapters.inbound.a2a.chunk_mapper import output_to_artifact_event
from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient
from agent_runtime.adapters.outbound.remote.remote_tool import RemoteToolInvoker
from agent_runtime.domain.aggregate import aggregate_stream
from agent_runtime.domain.result import QueryChunk

_ANSWER = QueryChunk.of_final_answer("最终答案", event_type=QueryChunk.EVENT_FINAL_ANSWER_CHUNK)
_DONE = QueryChunk.of_final_answer("已受理", event_type=QueryChunk.EVENT_COMPLETED)
_THOUGHT = QueryChunk.of_event("thought", content="想一想")


# ── 远端工具 ───────────────────────────────────────────────────────────────


class _Coordinator:
    def __init__(self, chunks):
        self._chunks = list(chunks)

    async def call(self, agent_id: str, query: str, *, context_id: str = "") -> Any:  # noqa: ARG002
        for chunk in self._chunks:
            yield chunk


def _tool_outcome(chunks) -> str:
    return asyncio.run(RemoteToolInvoker("billing", _Coordinator(chunks)).invoke("查余额"))


def test_remote_tool_falls_back_to_the_completion_text_without_an_answer():
    assert _tool_outcome([_THOUGHT, _DONE]) == "已受理"


def test_remote_tool_prefers_the_answer_block_over_the_completion_text():
    assert _tool_outcome([_DONE, _ANSWER]) == "最终答案"
    assert _tool_outcome([_ANSWER, _DONE]) == "最终答案"


# ── 领域聚合根 ─────────────────────────────────────────────────────────────


async def _gen(chunks):
    for chunk in chunks:
        yield chunk


def _aggregate(chunks) -> str:
    return asyncio.run(aggregate_stream(_gen(chunks)))


def test_aggregate_three_level_priority():
    """终答块 → 完成正文 → 拼增量。完成正文不进增量拼接。"""
    assert _aggregate([_THOUGHT, _ANSWER, _DONE]) == "最终答案"
    # 完成信号先到、终答后到：终答仍赢——否则「先收到状态文本再收到结果」这种
    # 远端常见次序会把状态文本当成答案
    assert _aggregate([_THOUGHT, _DONE, _ANSWER]) == "最终答案"
    assert _aggregate([_THOUGHT, _DONE]) == "已受理"
    assert _aggregate([_THOUGHT, QueryChunk.of_event("t2", content="再想想")]) == "想一想再想想"
    # 空正文的完成信号不算回落、也不污染增量
    empty_done = QueryChunk.of_final_answer("", event_type=QueryChunk.EVENT_COMPLETED)
    assert _aggregate([_THOUGHT, empty_done]) == "想一想"


# ── 远端客户端：带上游终态标记的 artifact ──────────────────────────────────


class _FakeA2AClient:
    def __init__(self, responses):
        self._responses = list(responses)

    async def send_message(self, *args: Any, **kwargs: Any):  # noqa: ARG002
        for resp in self._responses:
            yield resp


def _chunks_of(*responses) -> list[QueryChunk]:
    async def _run():
        client = RemoteAgentClient(_FakeA2AClient(responses))
        return [c async for c in client.stream("查余额", context_id="conv-1")]

    return asyncio.run(_run())


def test_our_own_terminal_artifact_roundtrips_as_an_answer_block():
    """入站侧给终答 artifact 打的标记，出站侧**靠标记**读回终答块。

    帧里本就带着我方事件名 `final_answer_chunk`，只按事件名读也是终答——那样这条对
    「标记」不敏感（独立复核 2026-08-25 实测：去掉打标它仍绿）。故先断言标记确实打上，
    再把帧里的事件名抹掉，只剩标记时仍须读成终答块。
    """
    event = output_to_artifact_event(_ANSWER, task_id="t", context_id="c")
    assert MessageToDict(event.artifact.metadata).get(TERMINAL_RESULT_META_KEY) is True
    event.artifact.parts[0].data.struct_value.update({"type": "remote_output"})  # 抹掉事件名，只留标记
    resp = StreamResponse()
    resp.artifact_update.CopyFrom(event)
    chunks = _chunks_of(resp)
    assert chunks and chunks[-1].is_answer, chunks
    assert chunks[-1].content == "最终答案"


def test_a_java_style_text_artifact_with_the_terminal_marker_is_an_answer_block():
    """Java 服务端的终答 artifact 是 TextPart 加 `_agentcore_terminal: true`。

    帧里没有我方事件名——只认标记，事件名一律判为终答。
    """
    artifact = Artifact(artifact_id="a-1", parts=[Part(text="来自 Java 的终答")])
    artifact.metadata.update({TERMINAL_RESULT_META_KEY: True})
    resp = StreamResponse()
    resp.artifact_update.CopyFrom(
        TaskArtifactUpdateEvent(task_id="t", context_id="c", artifact=artifact, append=False, last_chunk=True)
    )
    chunks = _chunks_of(resp)
    assert chunks and chunks[-1].is_answer, chunks
    assert chunks[-1].content == "来自 Java 的终答"
    # 没有标记的文本 artifact 仍是普通远端输出
    plain = Artifact(artifact_id="a-2", parts=[Part(text="过程文本")])
    resp2 = StreamResponse()
    resp2.artifact_update.CopyFrom(
        TaskArtifactUpdateEvent(task_id="t", context_id="c", artifact=plain, append=False, last_chunk=False)
    )
    assert not _chunks_of(resp2)[-1].is_answer


def test_a_java_style_structured_terminal_is_serialized_like_the_upstream_client():
    """Java 服务端对非文本业务值产的终答是 DataPart + 标记，part 里就是业务值、没有 `content` 键。

    上游客户端 `A2aPartContent.extract` 对这种 part 整体序列化成 JSON 串；本客户端同法——
    否则终答块正文为空（独立复核 2026-08-25 实测），结构化正文躺在 `data` 里没人读。
    向量用字符串值，避免把两侧数字格式化的差异算进「同法」里。
    """
    part = Part()  # `Part.data` 是 protobuf 的 Value，结构化值落在 struct_value
    part.data.struct_value.update({"balance": "6312.58", "currency": "CNY"})
    artifact = Artifact(artifact_id="a-3", parts=[part])
    artifact.metadata.update({TERMINAL_RESULT_META_KEY: True})
    resp = StreamResponse()
    resp.artifact_update.CopyFrom(
        TaskArtifactUpdateEvent(task_id="t", context_id="c", artifact=artifact, append=False, last_chunk=True)
    )
    chunks = _chunks_of(resp)
    assert chunks and chunks[-1].is_answer, chunks
    assert json.loads(chunks[-1].content) == {"balance": "6312.58", "currency": "CNY"}
    # 紧凑、不转义非 ASCII、键按字典序——protobuf 的 map 不保证键序，排序后同一份值总产同一串
    assert chunks[-1].content == '{"balance":"6312.58","currency":"CNY"}'


# ── 成员调用：完成正文进状态文本回落位 ──────────────────────────────────


def _member_outcome(chunks):
    from agent_runtime.adapters.outbound.remote.batch_context import (  # noqa: PLC0415
        reset_batch_context,
        set_batch_context,
    )
    from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig  # noqa: PLC0415
    from agent_runtime.adapters.outbound.remote.coordinator import (
        RemoteCallCoordinator,  # noqa: PLC0415
    )
    from agent_runtime.adapters.outbound.remote.directory import (
        RemoteAgentDirectory,  # noqa: PLC0415
    )
    from agent_runtime.adapters.outbound.remote.member_caller import (
        RemoteMemberCaller,  # noqa: PLC0415
    )
    from agent_runtime.domain.remote.delegation import RemoteDelegation  # noqa: PLC0415

    class _Downstream:
        def __init__(self, event_rail=None):  # noqa: ANN001, ARG002
            pass

        async def stream(self, text, *, context_id="", metadata=None, **_):  # noqa: ANN001, ARG002
            for chunk in chunks:
                yield chunk

    directory = RemoteAgentDirectory()
    directory.mark_available("billing", "https://downstream", [{"id": "query"}])
    caller = RemoteMemberCaller(RemoteCallCoordinator(
        RemoteAgentConfig(), directory, lambda url, *, event_rail=None: _Downstream(event_rail),
    ))
    delegation = RemoteDelegation(tool_call_id="call-1", agent_id="billing", tool_name="query")
    token = set_batch_context({"parent_task_id": "task-p", "agent_id": "agent-a"})
    try:
        return asyncio.run(caller(delegation, "ctx-1", on_output=lambda _d, _c: None))
    finally:
        reset_batch_context(token)


def test_member_outcome_falls_back_to_the_completion_text_without_an_answer():
    """远端只给 COMPLETED 状态正文、没有终答块 → 成员结果取它（上游 `statusText` 那一级）。"""
    from agent_runtime.domain.remote.delegation import OUTCOME_COMPLETED  # noqa: PLC0415

    outcome = _member_outcome([_DONE])
    assert outcome.outcome == OUTCOME_COMPLETED
    assert outcome.content == "已受理"


def test_member_outcome_takes_the_completion_text_computed_by_the_transport():
    """终答块之后到来的完成信号带着正文时，成员结果取完成信号的正文（待修清单 N94）。

    传输件在远端完成时已照上游 `completeTaskOutcome` 算好结果文本（累积产物的业务结果优先、状态消息文本回落），
    上游的结果就在这一刻落定。此前本条钉「终答块优先于完成正文」（序列为完成在前、终答在后），那是把终答块
    排在上游结果之前；远端既流了普通产物、又在完成状态里写一句说明时，那条优先序让回灌取错。
    """
    outcome = _member_outcome([_ANSWER, _DONE])
    assert outcome.content == "已受理"


def test_member_outcome_keeps_the_empty_result_computed_by_the_transport():
    """上游 completeTaskOutcome 已给出空结果，不得用此前逐帧终答覆盖它。

    真实输入见公开入口的空快照重订阅用例：旧流产物随后从完整快照消失，最终结果为空。
    旧断言以替身的旧终答为准，与 Java 最终结果契约相反。
    """
    outcome = _member_outcome([_ANSWER, QueryChunk.of_completion()])
    assert outcome.content == ""


def test_member_completion_text_goes_to_the_status_slot_not_into_the_increments():
    """增量 + 完成信号：完成正文进状态文本回落位，**不拼进增量**。

    归结规则（`application/remote_batch.py` 的 `classify`）：完成时取终答或状态文本、不拼增量。
    完成正文若被当成增量，结果会变成「过程已受理」——同一段状态文本混进业务产出。
    """
    outcome = _member_outcome([QueryChunk.of_event("remote_output", content="过程"), _DONE])
    assert outcome.content == "已受理", outcome
