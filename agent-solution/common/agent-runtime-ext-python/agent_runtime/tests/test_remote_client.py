# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name


"""FEAT-004 RemoteAgentClient：远端 StreamResponse → QueryChunk（venv，a2a-sdk）。

用 inbound chunk_mapper 造"远端会发的" A2A 事件包进 StreamResponse，RemoteAgentClient 映射回
QueryChunk（round-trip 语义一致）。fake a2a client 产 StreamResponse 流。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("a2a")

from a2a.types.a2a_pb2 import StreamResponse  # noqa: E402

from agent_runtime.adapters.inbound.a2a.chunk_mapper import (  # noqa: E402
    output_to_artifact_event,
    result_to_status_event,
)
from agent_runtime.adapters.outbound.remote.agent_event_rail import (  # noqa: E402
    AgentEventRail,
)
from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient  # noqa: E402
from agent_runtime.domain.agent_event import AGENT_EVENT_KEY
from agent_runtime.domain.result import QueryChunk


class _FakeA2AClient:
    def __init__(self, responses):
        self._responses = responses
        self.sent = []

    async def send_message(self, request):
        self.sent.append(request)
        for r in self._responses:
            yield r

    async def subscribe(self, request):
        """重订阅——**此前这个方法在替身上不存在**，
        于是断流重连那条路径在判据里完全不可达，而生产上它是常态。
        """
        self.sent.append(request)
        for r in self._responses:
            yield r


def _artifact_resp(output_event):
    ev = output_to_artifact_event(output_event, task_id="t", context_id="c")
    r = StreamResponse()
    r.artifact_update.CopyFrom(ev)
    return r


def _text_artifact_resp(text: str):
    """构造一个 **TextPart** 载体的 artifact 事件。

    **这是真实多跳链路上会收到的形态**：中间 runtime 把 FEAT-027 的三类事件
    投射到对外 wire 时，委派边正文是固定文案、状态帧是状态文本、输出帧是业务文本——
    三者都不是 JSON 对象／数组，故一律落 TextPart
    （`agent_runtime/adapters/inbound/a2a/chunk_mapper.py` 的 `_remote_output_part`）。
    """
    from a2a.types.a2a_pb2 import Artifact, Part, TaskArtifactUpdateEvent

    artifact = Artifact(artifact_id="a-1", parts=[Part(text=text)])
    r = StreamResponse()
    r.artifact_update.CopyFrom(
        TaskArtifactUpdateEvent(task_id="t", context_id="c", artifact=artifact)
    )
    return r


def test_a_text_part_artifact_does_not_crash_the_upstream_hop() -> None:
    """**上游收到 TextPart 载体的产物时不得崩在解析前**。

    真实多跳链路上，下游 runtime 投出的 FEAT-027 产物全是 TextPart（见 `_text_artifact_resp`），
    而本件此前无条件按 DataPart 解（`parts[0].data`）——protobuf 的 oneof
    在取错分支时给出空消息或抛，于是**上游在走到「保留下游标签」那段之前就断了**，
    整个成员调用失败。

    权威要求中间 runtime 保留下游的标签与 Artifact 标识
    （权威仓 `Technical-AF/docs` 的 `develop/02-features/FEAT-027-标准流式响应数据协议.md`
    的透传条款）——保留分支写得再对，走不到就等于没有。

    独立复核 2026-08-17 抓出这条（027b 的 D-1），判为严重。
    """
    client = RemoteAgentClient(_FakeA2AClient([_text_artifact_resp("任务已委派给 billing")]))
    chunks = _run(client)

    assert chunks, "TextPart 载体的产物被整条吞掉了"
    texts = [getattr(c, "content", "") for c in chunks]
    assert any("委派" in str(x) for x in texts), (
        f"下游正文没透传上来：{texts}"
    )


def _status_resp(result):
    ev = result_to_status_event(result, task_id="t", context_id="c")
    r = StreamResponse()
    r.status_update.CopyFrom(ev)
    return r


def _terminal_status_resp():
    """构造一个**终态** status 帧（COMPLETED）。"""
    from a2a.types.a2a_pb2 import TASK_STATE_COMPLETED, TaskStatus, TaskStatusUpdateEvent

    r = StreamResponse()
    r.status_update.CopyFrom(
        TaskStatusUpdateEvent(
            task_id="t", context_id="c",
            status=TaskStatus(state=TASK_STATE_COMPLETED),
        )
    )
    return r


def test_an_artifact_arriving_after_the_terminal_status_is_not_forwarded() -> None:
    """终态之后迟到的业务产物**整个不投**，不是「不贴标签但照样投」。

    权威 `FEAT-027:156`／`:240` 逐字：已投射终态 status 后，
    **不再投射该 source 后续迟到的 status 或 output**。`:247` 把它列为必须覆盖的测试项。

    **此前只挡住了标签**：投射轨的终态保护返回空（`agent_event_rail.py` 的
    `if self._terminal_reached: return None`），而调用方把业务帧原样返回，
    于是那一帧仍被 `stream()` 让出、经成员调用件转发、落成父 Task 上的一个 Artifact。
    对外表现是**下游已经收尾，父流上却又冒出一段它的产物**——
    而客户端此时多半已按终态结束了渲染。

    独立复核 2026-08-17 实跑探针抓出这条，判为严重。
    """
    rail_client = RemoteAgentClient(
        _FakeA2AClient([_terminal_status_resp(), _text_artifact_resp("迟到的产物")]),
        event_rail=AgentEventRail(
            local_agent_id="a", parent_task_id="t-parent", remote_agent_id="b"
        ),
    )

    chunks = _run(rail_client)
    texts = [str(c.content or "") for c in chunks]
    assert not any("迟到的产物" in x for x in texts), (
        f"终态之后的产物仍被投到父流：{texts}"
    )


def _task_resp_without_task_id():
    """构造一个 **Task 型事件但 taskId 为空** 的响应。

    真实链路上这形态来自下游 runtime 的实现缺陷或中间跳的改写。
    """
    from a2a.types.a2a_pb2 import Artifact, Part, TaskArtifactUpdateEvent

    r = StreamResponse()
    r.artifact_update.CopyFrom(
        TaskArtifactUpdateEvent(
            task_id="",  # **空**——正是本条要抓的形态
            context_id="c",
            artifact=Artifact(artifact_id="a-1", parts=[Part(text="下游产物")]),
        )
    )
    return r


def test_a_task_event_without_a_task_id_is_a_protocol_error_not_a_silent_skip() -> None:
    """Task 型事件缺 taskId → **按协议错误处理**，不是静默跳过（`FEAT-027:122`）。

    权威逐字：「若远端已经产生 Task 型事件，后续事件 taskId 缺失或不一致，
    按协议错误处理」；`FEAT-027:244` 把它与「本地配置错误」明确分开，
    要求两类可分辨。

    **判别依据是事件类型，不是「有没有拿到 taskId」**——详设 §4 逐字写明这一点。
    此前的实现是 `task_id = self._task_id_of(resp); if task_id: ...`，
    而 `_task_id_of` 对空 taskId 的 Task 型事件也返回空串，于是判别依据
    恰恰变成了「有没有拿到 taskId」：**缺失被静默跳过，投射轨的协议错误分支
    在生产路径上零调用点**。

    静默跳过的后果：那一帧的来源信息凭空消失，父流上看不出下游产过它，
    而排查时没有任何线索——独立复核 2026-08-17 抓出这条，判为严重。
    """
    from agent_runtime.adapters.outbound.remote.agent_event_rail import RemoteProtocolError

    rail = AgentEventRail(
        local_agent_id="a", parent_task_id="t-parent", remote_agent_id="b"
    )
    client = RemoteAgentClient(
        _FakeA2AClient([_task_resp_without_task_id()]), event_rail=rail
    )

    with pytest.raises(RemoteProtocolError):
        _run(client)


def _run(client, **kw):
    async def go():
        return [r async for r in client.stream("查余额", **kw)]

    return asyncio.run(go())


def test_output_and_completed_roundtrip():
    # 002 §4.1：终答是**内容 chunk**（走 artifact 通道），不再是独立终态帧
    responses = [
        _artifact_resp(QueryChunk.of_event(event_type="thought", content="想一想")),
        _artifact_resp(QueryChunk.of_final_answer("最终答")),
    ]
    results = _run(RemoteAgentClient(_FakeA2AClient(responses)))
    assert all(r.type == QueryChunk.TYPE_CHUNK for r in results)
    out = results[0]
    assert out.event_type == "thought"
    assert out.content == "想一想"


def test_tool_plugin_preserved():
    resp = _artifact_resp(QueryChunk.of_event(event_type="tool_start", content="调用", plugin="query_balance"))
    results = _run(RemoteAgentClient(_FakeA2AClient([resp])))
    assert results[0].plugin == "query_balance"


def test_failed_maps_to_failed():
    results = _run(RemoteAgentClient(_FakeA2AClient([_status_resp(QueryChunk.of_error("上游异常"))])))
    assert results[-1].type == QueryChunk.TYPE_ERROR
    assert "上游异常" in results[-1].message


def test_input_required_maps_to_interrupted():
    resp = _status_resp(QueryChunk.of_interrupt(content="请输入验证码"))
    results = _run(RemoteAgentClient(_FakeA2AClient([resp])))
    assert results[-1].type == QueryChunk.TYPE_INTERRUPT
    assert results[-1].content == "请输入验证码"


def test_stream_close_without_terminal_yields_no_final_answer():
    """流关闭无终态 → 绝不合成"完成"（FEAT-002 §5 中断检测 MUST：不得误报 completed）。

    新模型下（002 §2.4）：完成=流正常结束 + 终答内容帧；故"不误报完成"的断言是
    **不产终答帧**（`is_final_answer` 恒假），而非"不产 chunk"——普通增量本就是 chunk。
    """
    resp = _artifact_resp(QueryChunk.of_event(event_type="llm_output", content="只有增量"))
    results = _run(RemoteAgentClient(_FakeA2AClient([resp])))
    assert results, "增量应被投递"
    assert all(not r.is_final_answer for r in results)  # 无终答 → 未误报完成
    assert all(r.type == QueryChunk.TYPE_CHUNK for r in results)  # 仅增量内容帧


def test_metadata_forwarded_to_request():
    client = _FakeA2AClient([])
    _run(RemoteAgentClient(client), context_id="conv-1", metadata={"trace_id": "x"})
    req = client.sent[0]
    assert dict(req.metadata) == {"trace_id": "x"}
    assert req.message.context_id == "conv-1"


def test_resubscribe_frames_carry_the_producer_label() -> None:
    """**断流重连之后的帧同样带生产者标签**（`FEAT-027:38`／`:39`）。

    重订阅走的是 `subscribe()`，而它此前只做映射、不做投射——
    没有 `_project`（委派边与状态帧）也没有 `_label`（产物帧贴标签）。

    对外后果：**断流之前的帧带标签、之后的每一帧都不带**。
    多跳链路上更糟——下游已经贴好的嵌套标签在重连之后被整个丢弃，
    父流上再也看不出那些产物来自哪一跳。

    而断流重连在生产上是常态（`resilient_stream` 的降级链正是为它而设），
    也就是说**这条路径一旦触发，标签体系整个失效**。

    独立复核 2026-08-18 用真装配探针抓出（027b F-3）。
    """
    rail = AgentEventRail(
        local_agent_id="a", parent_task_id="t-parent", remote_agent_id="b"
    )
    client = RemoteAgentClient(
        _FakeA2AClient([_text_artifact_resp("重连之后的产物")]), event_rail=rail
    )

    async def _drain():
        return [c async for c in client.subscribe("t-1")]

    chunks = asyncio.run(_drain())

    # **断言落在产物帧那一条上，不是「列表非空」**。
    #
    # 原断言是 `assert labeled`（带标签的帧至少一条），而这条流里的第一帧是
    # 委派边——它由 `_project` 产出、**本身就带标签**，于是断言由它即满足。
    # 独立复核 2026-08-19（027b 的 J-1）隔离快照实测：把重订阅路径上的
    # `labeled = self._label(resp, result)` 改成 `labeled = result`，
    # 本判据与同族七个文件**全绿**——产物帧那一条的标签没有任何东西钉住。
    #
    # 这是「逐条测的是并集」的标准失效形态：`FEAT-027:38`／`:39` 在主流路径上
    # 各有绿判据，而它们在**重订阅路径**上所依赖的那一次调用，无人守护。
    produced = [c for c in chunks if c.content == "重连之后的产物"]
    assert produced, f"重连之后的产物帧根本没出来：{[c.data for c in chunks]}"
    for chunk in produced:
        event = (chunk.data or {}).get(AGENT_EVENT_KEY)
        assert event, (
            f"重连之后的**产物帧**不带生产者标签：{chunk.data}——"
            "断流之前带、之后不带，多跳链路上下游已贴好的标签也被丢弃"
        )


def test_a_late_artifact_after_the_terminal_status_is_dropped_on_the_resubscribe_path() -> None:
    """**重订阅路径上**，终态之后迟到的产物同样整个不投（`FEAT-027:156`／`:240`）。

    主流路径（`stream()`）那一半早有判据（本文件的
    `test_an_artifact_arriving_after_the_terminal_status_is_not_forwarded`），
    **重订阅这一半此前零判据**。

    两条路径把「贴标签」与「终态门禁」压在同一个返回值上——
    `_label` 返回帧＝贴上标签，返回 `None`＝被终态门禁挡下整帧不投。
    于是那一次调用被去掉时，四条权威条款同时失效，
    而调用方看到的只是「帧照常流过、只是不带标签」——**终态那一半连症状都没有**。

    独立复核 2026-08-19（027b 的 J-1）用隔离快照实测到这个缺口。

    **这条判据能失败**：把重订阅路径上的 `labeled = self._label(resp, result)`
    改成 `labeled = result` 立刻转红——迟到的产物会被放行。
    """
    rail = AgentEventRail(
        local_agent_id="a", parent_task_id="t-parent", remote_agent_id="b"
    )
    client = RemoteAgentClient(
        _FakeA2AClient([
            _terminal_status_resp(),
            _text_artifact_resp("终态之后迟到的产物"),
        ]),
        event_rail=rail,
    )

    async def _drain():
        return [c async for c in client.subscribe("t-1")]

    chunks = asyncio.run(_drain())

    late = [c for c in chunks if c.content == "终态之后迟到的产物"]
    assert not late, (
        f"终态之后迟到的产物被投到了父流上：{[c.data for c in chunks]}——"
        "调用方会在完成之后继续收到内容，而每一帧单看都是合法的"
    )


def _message_resp(text: str):
    """构造一个 **Message 型**（非 Task 型）流响应。

    远端以独立 Message 直接答复、不建子 Task 时就是这个形态。
    """
    from a2a.types.a2a_pb2 import Message, Part

    r = StreamResponse()
    r.message.CopyFrom(
        Message(message_id="m-1", context_id="c", parts=[Part(text=text)])
    )
    return r


def test_a_message_only_reply_completes_without_forming_a_delegation() -> None:
    """TC-027-020 远端以独立 Message 答复时正常完成，**不形成委派边**（`FEAT-027:36`）。

    权威原文：合法的独立 Message 结果可以正常完成远程调用，
    但由于不存在子 Task，**不形成 Task delegation**。

    **这一侧此前零判据**——全仓唯一驱动 message 型载荷的地方不带轨，
    根本进不到那条判定。于是这条分界线只测了一侧：
    Task 型那侧有判据，Message 型这侧没有。
    **一条线只有两侧都测，才知道它画在了正确的位置。**

    分界线在 `agent_runtime/adapters/outbound/remote/client.py:27` 的
    `_TASK_SHAPED_PAYLOADS`：**按事件类型判，不按「有没有拿到 taskId」判**。
    按后者判会同时打翻两条——缺 taskId 的 Task 型事件被静默跳过
    （`FEAT-027:122` 落空），而一次正常完成的 Message 调用会被报成协议错误
    （`FEAT-027:36` 落空）。

    独立复核 2026-08-19（027b 的 J-2）点出这个缺口。

    **这条判据能失败**：把判别改成 `if task_id:`（按有没有取到标识判）立刻转红——
    Message 型载荷取不到 taskId，会被当成「不是 Task 型」照走，
    但轨的委派边此时已经被 `observe_remote_task("")` 触发。
    """
    rail = AgentEventRail(
        local_agent_id="a", parent_task_id="t-parent", remote_agent_id="b"
    )
    client = RemoteAgentClient(
        _FakeA2AClient([_message_resp("直接答复，不建子任务")]), event_rail=rail
    )

    async def _drain():
        return [c async for c in client.stream("问一句")]

    chunks = asyncio.run(_drain())

    delegations = [
        c for c in chunks
        if ((c.data or {}).get(AGENT_EVENT_KEY) or {}).get("type") == "delegation"
    ]
    assert not delegations, (
        f"Message 型答复也生成了委派边：{[c.data for c in chunks]}——"
        "没有子 Task 却声明了一条委派关系，调用方会去查一个不存在的远端任务"
    )


def test_a_task_shaped_event_without_a_task_id_is_a_protocol_error() -> None:
    """TC-027-020b Task 型事件缺任务标识时按协议错误处理，**不得静默跳过**（`FEAT-027:122`）。

    这是分界线的另一半。判别依据必须是**事件类型**，不能是「有没有拿到 taskId」——
    按后者判，「缺 taskId」这件事就变成了「这不是 Task 型事件」，
    于是该报协议错误的形态被静默跳过，调用方拿到一条看起来正常的流。

    与 `test_a_message_only_reply_completes_without_forming_a_delegation` 是一对：
    **一条线只有两侧都测，才知道它画在了正确的位置。**

    **这条判据能失败**：把 `client.py` 的判别改成 `if task_id:` 立刻转红——
    缺标识的 artifact 事件会被当成「不是 Task 型」照走，一声不吭。
    """
    from a2a.types.a2a_pb2 import Artifact, Part, TaskArtifactUpdateEvent

    resp = StreamResponse()
    resp.artifact_update.CopyFrom(
        TaskArtifactUpdateEvent(          # 故意不给 task_id
            context_id="c",
            artifact=Artifact(artifact_id="a-1", parts=[Part(text="无主产物")]),
        )
    )

    from agent_runtime.adapters.outbound.remote.agent_event_rail import (
        RemoteProtocolError,
    )

    rail = AgentEventRail(
        local_agent_id="a", parent_task_id="t-parent", remote_agent_id="b"
    )
    client = RemoteAgentClient(_FakeA2AClient([resp]), event_rail=rail)

    async def _drain():
        return [c async for c in client.stream("问一句")]

    with pytest.raises(RemoteProtocolError) as caught:
        asyncio.run(_drain())
    assert "task id" in str(caught.value), (
        f"抛的不是「缺任务标识」这条协议错误：{caught.value}"
    )


# ── 失败终态的结构化错误码要往返 ───────────────────────────────


def test_the_structured_error_code_survives_the_round_trip() -> None:
    """远端失败终态里的稳定错误码，映射回来之后还在。

    生产侧这一版刚把它写上去（`chunk_mapper._failure_message`：状态消息 metadata 上的
    `openjiuwen.error`，形如 `{schemaVersion, code, retryable}`），**消费侧不读就等于没写**：
    南向调用结果上只剩一句失败文案，调用方分不出超时与其它失败。
    社区评审 2026-09-23 指出，实测 `REMOTE_TIMEOUT` 被映射成空串。

    **往返而不是各测一半**：用生产侧的 `result_to_status_event` 造事件、
    再由客户端映射回来，两侧的键名与形状必须对上才通得过——各自造假数据时，
    两边一起写错同一个键名照样全绿（本仓已有的「期望值与被测对象同源」那类假绿）。

    **这条判据能失败**：把 `of_error` 的 `code=` 去掉，本条转红。
    """
    event = result_to_status_event(
        QueryChunk.of_error("远端失败", code="REMOTE_TIMEOUT"),
        task_id="t", context_id="c",
    )
    resp = StreamResponse()
    resp.status_update.CopyFrom(event)

    chunks = _run(RemoteAgentClient(_FakeA2AClient([resp])))
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert errors, f"失败终态没映射成错误帧：{chunks}"
    #: 分类照上游 `resultCategory(FAILED)` 固定为业务失败；远端自报的描述单独携带、整份读回，
    #: 不进分类位——进了就与本地调用超时的 `REMOTE_TIMEOUT` 撞成同一个值。
    assert errors[0].code == "REMOTE_BUSINESS_FAILURE", errors[0].code
    #: 期望值来自两处独立来源：生产侧文档（`_failure_message`：数字码恒不写、可重试位恒假）
    #: 与上游 `A2aErrorMetadata.encode` 的形态（`schemaVersion` 为字符串 `"1"`，数字码为空时不写该键）。
    assert errors[0].data.get("remoteError") == {
        "schemaVersion": "1", "code": "REMOTE_TIMEOUT", "retryable": False,
    }, f"结构化失败描述在南向调用结果上丢了或走了形：{errors[0].data!r}"


def test_a_failure_without_a_code_does_not_invent_one() -> None:
    """对端没给结构化错误码时**不编一个**——「码为空」与「没有这个键」同一档。

    这是生产侧文档写明的读取侧契约。编一个码出来，调用方会拿它当对端的真实分类去分支。

    **这条判据能失败**：把读不到时的回落改成任意非空串，本条转红。
    """
    from a2a.types.a2a_pb2 import TASK_STATE_FAILED, TaskStatus, TaskStatusUpdateEvent

    resp = StreamResponse()
    resp.status_update.CopyFrom(
        TaskStatusUpdateEvent(task_id="t", context_id="c",
                              status=TaskStatus(state=TASK_STATE_FAILED))
    )
    chunks = _run(RemoteAgentClient(_FakeA2AClient([resp])))
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert errors, f"失败终态没映射成错误帧：{chunks}"
    assert "remoteError" not in errors[0].data, f"对端没给码，读回时却填了一个：{errors[0].data!r}"


@pytest.mark.parametrize("code", ["   ", "\t", ""])
def test_a_blank_error_code_counts_as_no_code(code: str) -> None:
    """全空白的错误码按没有码处理（上游 `A2aErrorMetadata.decodeValue` 的 `code.isBlank()`）。

    此前只判空串，`"   "` 原样读回成一个「码」。
    **能失败**：把判空改回只看真值，前两个参数转红。
    """
    from types import SimpleNamespace

    from agent_runtime.adapters.outbound.remote.client import ERROR_METADATA_KEY, _remote_failure

    status = SimpleNamespace(message=SimpleNamespace(
        metadata={ERROR_METADATA_KEY: {"schemaVersion": 1, "code": code, "retryable": False}}
    ))
    assert _remote_failure(status) is None


def test_a_real_error_code_is_still_read_back_verbatim() -> None:
    """判空不误伤真码：非空白的码原样读回。"""
    from types import SimpleNamespace

    from agent_runtime.adapters.outbound.remote.client import ERROR_METADATA_KEY, _remote_failure

    status = SimpleNamespace(message=SimpleNamespace(
        metadata={ERROR_METADATA_KEY: {"code": "REMOTE_TIMEOUT"}}
    ))
    failure = _remote_failure(status)
    assert failure is not None and failure.code == "REMOTE_TIMEOUT", failure


@pytest.mark.parametrize(("raw", "want"), [(0, "0"), (7, "7"), (False, "false"), (None, "")])
def test_non_string_error_codes_are_read_like_java_string_value_of(raw: object, want: str) -> None:
    """非字符串的码照上游 `String.valueOf` 读成文本，只有空值当没有码。

    **经真实的 protobuf `Struct` 载体**：线上元数据就是它，数字在里面只有双精度，
    用普通字典造数据会绕开这一步。**能失败**：取值改回 `or ""`，`0` 与 `False` 转红；
    不还原整数值的浮点，`0` 与 `7` 读成 `"0.0"`、`"7.0"` 转红。
    """
    from types import SimpleNamespace

    from google.protobuf.struct_pb2 import Struct

    from agent_runtime.adapters.outbound.remote.client import ERROR_METADATA_KEY, _remote_failure

    metadata = Struct()
    metadata.update({ERROR_METADATA_KEY: {"code": raw}})
    status = SimpleNamespace(message=SimpleNamespace(metadata=metadata))
    failure = _remote_failure(status)
    assert (failure.code if failure is not None else "") == want


def test_protobuf_numbers_in_remote_artifact_metadata_stay_doubles_like_upstream():
    """protobuf 结构值的数字保持双精度，与上游 Java 保留浮点表示一致。"""
    from a2a.types import a2a_pb2

    from agent_runtime.adapters.outbound.remote.client import _struct_metadata

    artifact = a2a_pb2.Artifact(artifact_id="a1")
    artifact.metadata.update({"agentEvent": {"type": "custom", "seq": 3, "ratio": 0.5}})
    event = _struct_metadata(artifact)["agentEvent"]
    assert isinstance(event["seq"], float) and event["seq"] == 3.0, event
    assert event["ratio"] == 0.5, event


def _appended_text_artifact_resp(text: str, *, append: bool):
    """同一产物标识上的一个文本片段；`append` 为真即接到已有产物之后（远端逐字流式的形态）。"""
    from a2a.types.a2a_pb2 import Artifact, Part, TaskArtifactUpdateEvent

    r = StreamResponse()
    r.artifact_update.CopyFrom(
        TaskArtifactUpdateEvent(
            task_id="t", context_id="c", append=append,
            artifact=Artifact(artifact_id="a1", parts=[Part(text=text)]),
        )
    )
    return r


@pytest.mark.parametrize("path", ["stream", "subscribe"])
def test_the_result_text_is_computed_once_when_the_remote_completes(monkeypatch, path: str) -> None:
    """远端逐字追加产物时，结果文本只在完成态那一帧算一次（远端与 REST 检视 2026-09-26 第 1 条）。

    照上游 `A2ARemoteAgentClient.completeTaskOutcome`：结局落定时才调一次
    `A2aPartContent.extractTaskResult(outcome.task())`，逐事件只由协议库追加产物。此前每个事件都把
    全部累积产物重算一遍，N 个片段总开销随 N 平方增长（检视实测 16000 个片段 4.65 秒，基线 0.08 秒）。

    期望值来源：上游只在结局落定处取一次（计数 1），不由被测函数推出；正文仍是全部片段按序拼接，
    与改动前同值（N94 的「产物优先」不变）。判据按调用次数判，不按耗时判（耗时随机器抖动）。
    """
    from agent_runtime.adapters.outbound.remote import client as client_module

    calls: list[int] = []
    real = client_module.task_result_text

    def counting(*args, **kwargs):
        calls.append(1)
        return real(*args, **kwargs)

    monkeypatch.setattr(client_module, "task_result_text", counting)
    pieces = [f"tok{i} " for i in range(50)]
    responses = [
        _appended_text_artifact_resp(piece, append=index > 0) for index, piece in enumerate(pieces)
    ] + [_terminal_status_resp()]
    client = RemoteAgentClient(_FakeA2AClient(responses))

    async def drain():
        source = client.stream("hi") if path == "stream" else client.subscribe("t")
        return [chunk async for chunk in source]

    chunks = asyncio.run(drain())

    assert len(calls) == 1, f"50 个产物片段加一个完成态，结果文本应只算 1 次，实得 {len(calls)} 次"
    completions = [c for c in chunks if c.data.get("event_type") == QueryChunk.EVENT_COMPLETED]
    assert [c.data.get("content") for c in completions] == ["".join(pieces)]
