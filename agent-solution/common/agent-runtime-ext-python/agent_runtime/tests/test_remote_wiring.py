# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long,protected-access


"""装配与单成员调用器的判据（Feat-Func-004b §3.4）。

## 判什么

上一轮实现 §4.8 后留了一个断点：批次执行器零装配点、单成员调用器无生产实现、
成员登记无调用方——三件齐备却跑不起来。本组钉住把它们连起来的那一层。

## 期望值来源

我方详设 §3.4 的五个子节（构造链、调用器职责、登记时机、存储视图、未装配时的行为），
与 §4.6 的九个结果类别映射表。对标形态见
`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/a2a/client/RemoteAgentCaller.java`
的 `callOutcome` 第三参数（标识观察者）。**不由被测代码推出**。

## 怎样才会失败

- 装配不回填调用器 → 构造链那条转红
- 标识不回传 → 登记时机那条转红（成员不在快照里）
- 结果映射顺序错 → 对应的映射那条转红
- 流静默结束判成完成 → 协议错误那条转红
"""
from __future__ import annotations

import asyncio
import json

import pytest

from agent_runtime.adapters.outbound.remote.batch_runner import shadow_task_id
from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import RecordingTaskStore


class _Task:
    def __init__(self, task_id: str = "") -> None:
        self.id = task_id
        self.metadata: dict = {}


class _Coordinator:
    """远端调用协调件替身：按脚本产出结果块，并在首帧后暴露远端任务标识。"""

    def __init__(self, chunks: list, remote_task_id: str = "remote-1") -> None:
        self._chunks = chunks
        self._rid = remote_task_id
        self.calls: list[tuple] = []

    def call(  # noqa: ANN201
        self, agent_id, message, *, context_id="", metadata=None,  # noqa: ANN001
        session_context=None, on_remote_task_id=None, cancel_signal=None,  # noqa: ANN001
        event_rail=None, parts=(), task_id="",  # noqa: ANN001
    ):
        """**参数面对齐端口**：含远端标识观察者与出站片段。

        标识经观察者转出，不再落成自己的属性——那个形态在并发调用下会被后一次覆盖，
        且它是端口没声明的隐性要求（按端口写出来的实现在这条路径上静默失能）。
        """
        self.calls.append((agent_id, message, context_id))
        chunks, rid = self._chunks, self._rid
        observer = on_remote_task_id

        async def _gen():
            for i, c in enumerate(chunks):
                if i == 0:
                    # 远端受理后标识才可得——与真实客户端同形（它在消费事件时捕获）
                    if observer is not None:
                        observer(rid)
                yield c

        return _gen()


def _wire(coordinator: _Coordinator, store: RecordingTaskStore):  # noqa: ANN202
    counter = {"n": 0}

    def _factory() -> _Task:
        counter["n"] += 1
        return _Task()

    runner = build_remote_batch_runner(
        coordinator, task_store=store, task_factory=_factory
    )
    original = runner._new_shadow

    def _new_shadow(task_id: str):  # noqa: ANN202
        task = original(task_id)
        if task is not None:
            task.id = task_id
        return task

    runner._new_shadow = _new_shadow  # type: ignore[assignment]
    return runner


def _delegation(query: str = "查一下") -> RemoteDelegation:
    return RemoteDelegation(
        tool_call_id="tc-1", agent_id="a1", tool_name="ask",
        arguments={"query": query},
    )


# ── 构造链 ───────────────────────────────────────────────────


def test_wiring_produces_runner_with_caller_attached() -> None:
    """装配产出的执行器**已回填调用器**。

    两件互相引用，故装配分两步（先建执行器、再建调用器回填）。漏了回填，
    执行器构造得出来但一跑就空——而那要到第一次远端委派时才暴露。

    **这条判据能失败**：去掉回填立刻转红。
    """
    runner = _wire(_Coordinator([]), RecordingTaskStore())
    assert runner._caller is not None, "装配未回填单成员调用器"
    assert isinstance(runner._caller, RemoteMemberCaller)


def test_runner_uses_the_store_it_was_given() -> None:
    """执行器用装配传入的存储，不自建。

    §3.4.4 要求传原始存储而非过滤视图——传错的后果是一条快照也读不到，
    且不报错。这条锁住「传进去的确实被用上」，视图选择由装配方负责。
    """
    store = RecordingTaskStore()
    runner = _wire(_Coordinator([]), store)
    assert runner._store is store


# ── 登记时机：受理后、终态前 ─────────────────────────────────


def test_member_is_registered_before_stream_ends() -> None:
    """成员在**流结束前**就已登记进快照。

    权威 `FEAT-004:38` MUST（远端任务标识关联）：下游受理调用并返回远端任务标识时，
    本地须在内部把该标识与父任务、对应调用关联键关联起来，用于后续远端续轮路由
    与回调认领。**登记时机是这条的实质**——等调用结束再登记，那段窗口内到达的
    回调就认领不到。

    这是 §3.4.3 的核心：远端受理时就分配标识，等调用结束再登记会让这段窗口内
    到达的回调全部绕进早到表，副本若此间重启回调就丢了。

    **这条判据能失败**：把标识回传挪到流结束后立刻转红——
    本判据在中途检查快照，那时流还没结束。
    """
    seen: list[bool] = []
    store = RecordingTaskStore()

    class _Watching(_Coordinator):
        def call(  # noqa: ANN201
            self, agent_id, message, *, context_id="", metadata=None,  # noqa: ANN001
            session_context=None, on_remote_task_id=None, cancel_signal=None,  # noqa: ANN001
            event_rail=None, parts=(), task_id="",  # noqa: ANN001
        ):
            observer = on_remote_task_id

            async def _gen():
                # 标识经观察者转出，与端口一致
                if observer is not None:
                    observer("remote-1")
                yield QueryChunk.of_event("answer", content="片段")
                # 此刻流未结束——检查成员是否已登记
                task = store.tasks.get(shadow_task_id(parent_task_id="p1", agent_id="a1"))
                snap = json.loads(task.metadata["_remote_batch"]) if task else {}
                seen.append(any(
                    m.get("remoteTaskId") == "remote-1"
                    for m in snap.get("members", [])
                ))
                yield QueryChunk.of_event("answer", content="完")

            return _gen()

    runner = _wire(_Watching([]), store)

    async def _run():
        runner._batch_context = {"parent_task_id": "p1", "agent_id": "a1"}
        return await runner._caller(_delegation(), "ctx-1")

    asyncio.run(_run())
    assert seen and seen[0], "流结束前成员尚未登记——窗口内到达的回调会绕进早到表"


def test_no_registration_outside_batch_context() -> None:
    """不在批次执行期内时**不登记**。

    上下文为空说明没有对应的影子任务，硬写会建出一个无主的快照。
    """
    store = RecordingTaskStore()
    runner = _wire(_Coordinator([QueryChunk.of_event("answer", content="x")]), store)

    async def _run():
        runner._batch_context = {}
        await runner._caller(_delegation(), "ctx-1")

    asyncio.run(_run())
    assert store.tasks == {}, f"批次上下文为空时建了快照：{list(store.tasks)}"


# ── 结果映射（§4.6 的类别表）─────────────────────────────────


def test_text_chunks_aggregate_into_completed() -> None:
    """传输件把内容聚合进完成结果，成员调用器保留该结果、不重复拼逐帧正文。"""
    coordinator = _Coordinator([
        QueryChunk.of_event("answer", content="前半"), QueryChunk.of_event("answer", content="后半"),
        QueryChunk.of_completion(content="前半后半"),
    ])
    outcome = asyncio.run(RemoteMemberCaller(coordinator)(_delegation(), "ctx"))

    assert outcome.outcome == OUTCOME_COMPLETED
    assert outcome.content == "前半后半"


def test_error_wins_over_interrupt() -> None:
    """**错误优先于中断**：远端先要求输入随后失败时，最终事实是失败。

    顺序反了会让一个已失败的成员被记成「在等输入」，批次因此永远等不到回填。

    **这条判据能失败**：调换判定顺序立刻转红。
    """
    coordinator = _Coordinator([
        QueryChunk.of_interrupt(content="请补充"),
        QueryChunk.of_error("远端炸了", code="REMOTE_BUSINESS_FAILURE"),
    ])
    outcome = asyncio.run(RemoteMemberCaller(coordinator)(_delegation(), "ctx"))

    assert outcome.outcome == OUTCOME_FAILED
    assert outcome.error_code == "REMOTE_BUSINESS_FAILURE"


def test_interrupt_wins_over_text() -> None:
    """**中断优先于完成**：有中断说明远端在等输入，此时的文本是提示不是结果。"""
    coordinator = _Coordinator([
        QueryChunk.of_event("answer", content="正在处理"),
        QueryChunk.of_interrupt(content="请提供账号"),
    ])
    outcome = asyncio.run(RemoteMemberCaller(coordinator)(_delegation(), "ctx"))

    assert outcome.outcome == OUTCOME_PENDING_INPUT
    assert outcome.content == "请提供账号"


def test_silent_stream_is_unavailable_not_completed() -> None:
    """流静默结束判**不可用**，不判完成（待修清单 N93；此前判协议错误）。

    上游 `A2ARemoteAgentClient.completeOutcomeOnStreamEnd` 以「closed the stream before a terminal event」令调用失败，
    `applyOutcome` 按原文归 `REMOTE_UNAVAILABLE`。

    把「什么都没说」当作成功，会让父智能体拿到一个空结果继续推理——
    那比一个明确的失败难查得多。

    **这条判据能失败**：改判完成立刻转红。
    """
    outcome = asyncio.run(RemoteMemberCaller(_Coordinator([]))(_delegation(), "ctx"))

    assert outcome.outcome == OUTCOME_FAILED
    assert outcome.error_code == "REMOTE_UNAVAILABLE"
    assert outcome.content == "远端在给出终态前关闭了流"


def test_exception_becomes_failed_outcome_not_raise() -> None:
    """调用异常翻译为失败结果，**不抛出**。

    抛出会牵连同批——批次执行器另有兜底，但依赖兜底会让错误分类退化为一个笼统的码。
    """

    class _Boom(_Coordinator):
        def call(self, *a, **k):  # noqa: ANN001,ANN201
            async def _gen():
                for _ in ():
                    yield
                raise RuntimeError("传输层炸了")

            return _gen()

    outcome = asyncio.run(RemoteMemberCaller(_Boom([]))(_delegation(), "ctx"))

    assert outcome.outcome == OUTCOME_FAILED
    assert outcome.error_code == "REMOTE_UNAVAILABLE"
    assert "传输层炸了" in outcome.content


# ── 消息取值 ─────────────────────────────────────────────────


def test_message_taken_from_query_argument() -> None:
    """发给远端的消息取自委托参数的既有约定键。"""
    coordinator = _Coordinator([QueryChunk.of_event("answer", content="ok")])
    asyncio.run(RemoteMemberCaller(coordinator)(_delegation("查余额"), "ctx"))

    assert coordinator.calls[0][1] == "查余额"


@pytest.mark.parametrize("arguments", [{}, {"query": ""}, {"other": "x"}])
def test_missing_query_falls_back_to_tool_name_not_empty(arguments: dict) -> None:
    """取不到查询文本时退回工具名，**不发空消息**。

    远端收到空输入会产出一个无意义的答复，而那会被父智能体当作真实结果。

    **这条判据能失败**：改为发空串立刻转红。
    """
    coordinator = _Coordinator([QueryChunk.of_event("answer", content="ok")])
    delegation = RemoteDelegation(
        tool_call_id="tc-1", agent_id="a1", tool_name="ask", arguments=arguments
    )
    asyncio.run(RemoteMemberCaller(coordinator)(delegation, "ctx"))

    assert coordinator.calls[0][1] == "ask", "取不到查询文本时发了空消息"


def test_member_context_id_is_passed_through() -> None:
    """成员会话标识原样传给协调件。

    多成员批次靠它让下游把各成员分到不同会话；传错会让它们在远端合并、互相覆盖状态。
    """
    coordinator = _Coordinator([QueryChunk.of_event("answer", content="ok")])
    asyncio.run(RemoteMemberCaller(coordinator)(_delegation(), "conv_batch_tc-1"))

    assert coordinator.calls[0][2] == "conv_batch_tc-1"


def _completed_status_frame(text: str = "") -> QueryChunk:
    """一帧 COMPLETED 终态状态帧，正文可空。

    **标签逐字照 `_is_terminal_status_frame` 认的那套**（事件键 + `type=status` +
    `state=completed`）——按「大概那几个字段」写的替身认不出来，判据就变成恒真。
    """
    import dataclasses  # noqa: PLC0415

    from agent_runtime.domain.agent_event import AGENT_EVENT_KEY, AgentEventType

    # **`data` 不能经 `of_event` 传**：那个工厂会把传入的 `data` 再套一层
    # （`{"event_type": …, "content": …, "data": {…}}`），于是标签落到第二层，
    # `_is_terminal_status_frame` 读第一层读不到——实测这么造出来的帧判别为假，
    # 判据会因为「替身不像真帧」而红，看起来却像被测代码坏了。
    #
    # `QueryChunk` 是冻结的，用 `replace` 换 `data` 而不是赋值。
    return dataclasses.replace(
        QueryChunk.of_event(text),
        data={AGENT_EVENT_KEY: {"type": AgentEventType.STATUS.value, "state": "completed"}},
    )


def test_completed_terminal_with_empty_body_is_success_not_protocol_error() -> None:
    """**收到 COMPLETED 终态、正文为空 = 成功**，不判协议错误（Eco-r9-A）。

    ## 它与上一条判据的分界

    上一条守的是 Case A：流**静默结束**，连终态都没有——那是真协议错误。
    本条守的是 Case B：终态收到了，只是正文空。上一版把两档压进同一个分支
    一并判失败，于是本版比存量与 Java 都严，属**反向偏离**对外兼容。

    ## 期望值来自两个独立事实源，不由被测代码推出

    - **上游**：`A2ARemoteAgentClient` 的 `handleOutcomeEvent` 在终态为
      `TASK_STATE_COMPLETED` 时取 `taskText.isBlank() ? statusText : taskText`，
      而**状态原样带出**（`resultCategory(COMPLETED)` 返回 `"COMPLETED"`）——
      回落后仍为空也不改判
    - **存量**：`remote_agent_handler` 对 COMPLETED 恒正常返回

    **这条判据能失败**（实测）：把 `classify` 的 `terminal_seen` 分支去掉，
    立刻转红并报 `REMOTE_PROTOCOL_ERROR`。
    """
    outcome = asyncio.run(
        RemoteMemberCaller(_Coordinator([_completed_status_frame()]))(_delegation(), "ctx")
    )

    assert outcome.outcome == OUTCOME_COMPLETED, (
        f"收到 COMPLETED 终态却判成 {outcome.outcome}／{outcome.error_code}——"
        "本版比存量与 Java 都严，那是反向偏离对外兼容"
    )
    assert outcome.content == ""
    assert not outcome.error_code
