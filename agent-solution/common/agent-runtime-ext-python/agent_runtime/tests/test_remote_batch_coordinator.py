# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name


"""委派批次协调判据（FEAT-004 §4.3/§4.4/§4.5，§8 待补 ②③⑤结构）。

覆盖屏障、单次回灌、成员失败隔离、并发预算排队、tool_call_id↔node_id 桥接。

**上游前置未满足的诚实边界**：Python agent-core 的 `PregelTaskManager.wait_all()` 在首个
`GraphInterrupt` 后 cancel 其余并发 rail，故实际同轮只会有一个委派。本套测试按 N 验协调器
结构（上游具备后无需改结构即可放开扇出），但**不据此声称并发批次已在真实链路生效**。

裸环境可跑：本层是纯 asyncio 编排，零 agent-core 绑定——`InteractiveInput` 的构造归
adapter（`adapters/outbound/agentcore/handler.py`），application 不碰框架类型。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.application.remote_batch import RemoteBatchSettlement
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    MemberOutcome,
    RemoteDelegation,
)


def _delegation(call_id, *, agent="billing", node_id="node-1", query="q"):
    return RemoteDelegation(
        tool_call_id=call_id, agent_id=agent, tool_name=agent,
        arguments={"query": query}, node_id=node_id,
    )


def _ok(call_id, content="done"):
    return MemberOutcome(tool_call_id=call_id, outcome=OUTCOME_COMPLETED, content=content)


# ------------------------------------------------------------ 并发与归档

def test_results_archived_by_tool_call_id_regardless_of_completion_order():
    """并发完成顺序任意 → 结果仍按 tool_call_id 精确归位，不串线（§2.1）。

    权威 `FEAT-004:36` MUST：须按委托关联键关联每个委托、远程结果与回填项，
    **不得按完成顺序、工具名或目标智能体猜测**；`FEAT-004:125` 重申并行不保证
    完成顺序、结果身份由该键决定；`FEAT-004:167` 要求验证不会只保留最后一个、
    不会串线、不会按完成顺序错配。本判据令后发起者先完成，正是那三条的反例场景。
    """
    async def caller(d, member_ctx, cancel_signal=None):
        await asyncio.sleep(0.02 if d.tool_call_id == "a" else 0.0)  # a 后完成
        return _ok(d.tool_call_id, content=f"result-{d.tool_call_id}")

    coord = RemoteBatchExecutor(caller)
    outcomes = asyncio.run(coord.run_batch([_delegation("a"), _delegation("b")]))
    assert outcomes["a"].content == "result-a"
    assert outcomes["b"].content == "result-b"


def test_single_delegation_is_normalized_to_size_one_batch():
    """单委托 = size-1 批次——不走另一条代码路径（§2.1，防单/批语义漂移）。

    权威 `FEAT-004:32` MUST（单个下游调用代理）：父智能体产生单个委托时，
    须代理一次远程调用并在结果返回后恢复父任务；`FEAT-004:164` 进一步禁止
    「要求显式批量工具才能触发多个下游调用」——单与批走同一条路径，
    正是这两条合起来的要求：单委托不该有自己的第二套语义。
    """
    async def caller(d, member_ctx, cancel_signal=None):
        return _ok(d.tool_call_id)

    coord = RemoteBatchExecutor(caller)
    outcomes = asyncio.run(coord.run_batch([_delegation("only")]))
    assert list(outcomes) == ["only"]
    assert RemoteBatchSettlement.barrier_satisfied(outcomes) is True


def test_concurrency_budget_queues_rather_than_drops():
    """预算不足**排队**，绝不丢弃委托或静默改写结果（§4.3）。

    权威 `FEAT-004:34` MUST：对彼此独立的同批次委托，须在**受控并发预算内**
    并行发起；`FEAT-004:126` 明确预算不足时可排队，但**不得丢弃委托或静默改写结果**。
    本判据同时断言并发峰值受控与全部委托都拿到结果——只断前者时，
    一个「超预算就丢弃」的实现也会绿。
    """
    in_flight = 0
    peak = 0

    async def caller(d, member_ctx, cancel_signal=None):
        nonlocal in_flight, peak
        in_flight += 1
        peak = max(peak, in_flight)
        await asyncio.sleep(0.01)
        in_flight -= 1
        return _ok(d.tool_call_id)

    coord = RemoteBatchExecutor(caller, concurrency=2)
    members = [_delegation(f"c{i}") for i in range(6)]
    outcomes = asyncio.run(coord.run_batch(members))
    assert len(outcomes) == 6, "全部委托都要有结果——排队不等于丢弃"
    assert peak <= 2, f"并发超预算：peak={peak}"


def test_each_started_member_emits_its_lifecycle_start_frame():
    """真被发起的成员各发一帧发起边界，帧里带自己的实体名。

    ## 这条判据是变异残留暴露出来的

    发起帧那一行曾被一次变异验证改成 `pass` 且未还原，而**全量 1992 条判据照样全绿**——
    该行为当时没有任何判据锁着。同文件另有判据锁「这一帧的信封长什么样」
    （`test_contract_shape_locked` 与 `test_differential_envelopes` 的 `node_start`），
    但**没有一条锁「它到底发没发」**。信封形态对而帧根本不发，那些判据一条都不会红。

    发起边界是集成方观察远端成员进度的第一个信号：它不发，调用方看到的是
    「批次开始了，然后长时间什么都没有」，而两侧日志都正常。

    **这条判据能失败**：把那一行改回 `pass`，本例立刻转红。

    权威 `FEAT-004:34` MUST：对彼此独立的同批次委托，须在受控并发预算内并行发起。
    「发起」要可被观察，才谈得上受控。
    """
    seen = []

    async def caller(d, member_ctx, cancel_signal=None):
        return _ok(d.tool_call_id)

    def on_member_output(delegation, chunk):
        seen.append((delegation.tool_call_id, chunk))

    coord = RemoteBatchExecutor(caller)
    members = [_delegation("c1", agent="billing"), _delegation("c2", agent="risk")]
    asyncio.run(coord.run_batch(members, on_member_output=on_member_output))

    starts = [(cid, c) for cid, c in seen if c.data.get("event_type") == "node_start"]
    assert [cid for cid, _ in starts] == ["c1", "c2"], (
        f"两个成员各该发一帧发起边界，实得 {[cid for cid, _ in seen]}"
    )
    assert [c.data["data"]["entity_name"] for _, c in starts] == ["billing", "risk"], (
        "发起帧要带发起的是哪个实体——名字错了，调用方无从对应是哪个成员起来了"
    )


# ------------------------------------------------------------ 成员失败隔离

def test_member_failure_does_not_cancel_siblings():
    """单成员失败 → 转其 tool_call_id 的结构化失败，同批其他成员照常完成（§4.5）。

    权威 `FEAT-004:41` MUST：超时与失败作为对应下游调用的**结果性失败**参与汇聚；
    `FEAT-004:150` 明确部分失败**不得引入新的父任务状态**，应经结果内容表达——
    本判据断言失败落成该成员的结构化结果（带错误码），而不是整批中止或另立状态。

    权威 `FEAT-004:140` MUST：同批次采用 all-settled 语义——单个下游调用失败**不得**导致
    父智能体提前恢复，也**不得吞掉**其他成功结果。本判据让一个成员失败，核对兄弟调用
    既没被连带取消、其结果也照常进入回灌。
    """
    async def caller(d, member_ctx, cancel_signal=None):
        if d.tool_call_id == "bad":
            raise RuntimeError("远端拒绝")
        await asyncio.sleep(0.01)
        return _ok(d.tool_call_id, content="fine")

    coord = RemoteBatchExecutor(caller)
    outcomes = asyncio.run(coord.run_batch([_delegation("bad"), _delegation("good")]))
    assert outcomes["bad"].outcome == OUTCOME_FAILED
    assert outcomes["bad"].error_code == "REMOTE_ERROR"
    assert outcomes["good"].content == "fine", "同批成员不得被牵连取消"


def test_failure_is_backfilled_as_a_structured_result_not_a_sentence():
    """失败**作为结构化结果回灌**——父 Task 不因单成员失败自动失败（§4.5 失败二分）。

    ## 这条判据此前锁的是与权威对立的形态

    原断言是 `"远端调用失败" in value and "超时" in value`——它锁死了「回一句话」。
    而权威
    `Technical-AF/docs/develop/02-features/FEAT-004-task-driven-remote-agent-communication.md:39`
    是 MUST：「必须保留成功项和失败项，并把它们作为对应 `toolCallId` 的**结构化结果**回填」。

    **判据锁住违背权威的行为时，它比没有判据更坏**——它会让每一次正确的修改转红，
    于是正确的那个改动看起来像是"破坏了测试"。本仓这是第五次遇到这一族。

    字段名取自上游同一位置（`RemoteInvocationBatchMapper.java:269-273`）。

    **这条判据能失败**：回退成人类可读句子立刻转红。
    """
    failed = MemberOutcome(
        tool_call_id="x", outcome=OUTCOME_FAILED, content="超时", error_code="REMOTE_TIMEOUT"
    )
    value = failed.to_backfill_value()

    assert isinstance(value, dict), f"失败项回的不是结构化结果：{value!r}"
    assert value["ok"] is False
    # **错误码是机器可读的那一位**：父 Agent 按它分类处理，而不是匹配文案。
    assert value["code"] == "REMOTE_TIMEOUT"
    assert value["message"] == "超时"


def test_skipped_is_backfilled_structured_and_keeps_its_own_code():
    """跳过项同样结构化，且 `code` 保留跳过原因、不并入失败码。

    「保留跳过态」是既定裁定（存量的跳过清单带 `reason`，改成失败态会让它无处安放），
    而那条裁定正是靠这个码位存活的——并进 `REMOTE_FAILED` 就等于撤销它。

    **这条判据能失败**：把跳过原因换成通用失败码立刻转红。
    """
    from agent_runtime.domain.remote.delegation import (  # noqa: PLC0415
        OUTCOME_SKIPPED,
        SKIP_REASON_CONCURRENCY,
    )

    skipped = MemberOutcome(
        tool_call_id="y", outcome=OUTCOME_SKIPPED, skip_reason=SKIP_REASON_CONCURRENCY
    )
    value = skipped.to_backfill_value()

    assert isinstance(value, dict), f"跳过项回的不是结构化结果：{value!r}"
    assert value["code"] == SKIP_REASON_CONCURRENCY, "跳过原因被并进了通用失败码"
    assert value["message"], "跳过项没有人类可读的交代"


def test_non_completed_backfill_values_carry_the_remote_agent_id():
    """失败与跳过两支都带 `remoteAgentId`，取调用方传入的智能体标识；给不出时写空值。

    上游 `RemoteInvocationBatchMapper.toolResult` 对每个非完成成员恒写这个键（取 `member.agentName`）。
    """
    from agent_runtime.domain.remote.delegation import (  # noqa: PLC0415
        OUTCOME_SKIPPED,
        SKIP_REASON_MAX_DEPTH,
    )

    failed = MemberOutcome(tool_call_id="f", outcome=OUTCOME_FAILED, content="下游失败", error_code="REMOTE_TIMEOUT")
    skipped = MemberOutcome(tool_call_id="s", outcome=OUTCOME_SKIPPED, skip_reason=SKIP_REASON_MAX_DEPTH)

    assert failed.to_backfill_value("billing")["remoteAgentId"] == "billing"
    assert skipped.to_backfill_value("billing")["remoteAgentId"] == "billing"
    assert skipped.to_backfill_value()["remoteAgentId"] is None


def test_success_is_backfilled_as_the_remote_content_itself():
    """成功项**原样回远端内容**，不套壳。

    与上游同形（`RemoteInvocationBatchMapper.java:264` 成功时原样返回 `member.result`）。
    套一层壳会让父 Agent 对成功与失败走两套取值路径。

    **这条判据能失败**：给成功项加壳立刻转红。
    """

    ok = MemberOutcome(tool_call_id="z", outcome=OUTCOME_COMPLETED, content="账户余额 100 元")
    assert ok.to_backfill_value() == "账户余额 100 元"


# ---------------------------------------------------------------- 屏障

def test_barrier_not_satisfied_while_member_pending_input():
    """成员 INPUT_REQUIRED 不满足屏障——父 Task 挂起等输入，不带半个批次恢复 core（§4.3）。"""
    outcomes = {
        "a": _ok("a"),
        "b": MemberOutcome(tool_call_id="b", outcome=OUTCOME_PENDING_INPUT, content="请补充"),
    }
    assert RemoteBatchSettlement.barrier_satisfied(outcomes) is False


def test_barrier_satisfied_when_all_settled_including_failures():
    """稳定态 = COMPLETED **或**结构化失败——失败也算达标，否则批次永远卡住。

    权威 `FEAT-004:35` MUST（全部落定汇聚）：同批次全部到达结果性终态后才能回填并恢复；
    `FEAT-004:117` 是同一条的行为语义表述；`FEAT-004:140` 进一步要求单个失败
    **不得让父智能体提前恢复、也不得吞掉其他成功结果**——失败是一种落定，不是缺席。
    """
    outcomes = {
        "a": _ok("a"),
        "b": MemberOutcome(tool_call_id="b", outcome=OUTCOME_FAILED, content="err"),
    }
    assert RemoteBatchSettlement.barrier_satisfied(outcomes) is True


def test_empty_batch_does_not_satisfy_barrier():
    """空批次不算屏障满足——没有成员就没有可回灌的结果，不该触发恢复。"""
    assert RemoteBatchSettlement.barrier_satisfied({}) is False


def test_all_pending_members_exposed_not_just_first():
    """父 Task 须**并列**暴露全部 pending member（§4.4），不是只报第一个。"""
    outcomes = {
        "a": MemberOutcome(tool_call_id="a", outcome=OUTCOME_PENDING_INPUT, content="A?"),
        "b": MemberOutcome(tool_call_id="b", outcome=OUTCOME_PENDING_INPUT, content="B?"),
        "c": _ok("c"),
    }
    pending = RemoteBatchSettlement.pending_members(outcomes)
    assert {p.tool_call_id for p in pending} == {"a", "b"}


# ------------------------------------------------- 单次回灌与标识桥接

def test_backfill_keys_translate_tool_call_id_to_node_id():
    """回灌键翻译：runtime 按 tool_call_id 关联，agent-core 按 **node_id** 定位。

    混为一谈会让回灌落错节点——这是两套标识，只在回灌那一刻翻译。
    """
    delegations = [
        _delegation("call-a", node_id="react_node_1"),
        _delegation("call-b", node_id="react_node_2"),
    ]
    outcomes = {"call-a": _ok("call-a", "RA"), "call-b": _ok("call-b", "RB")}
    backfill = RemoteBatchSettlement.build_backfill(outcomes, delegations)
    assert backfill == {"react_node_1": "RA", "react_node_2": "RB"}


def test_backfill_falls_back_to_tool_call_id_when_node_id_missing(caplog):
    """缺 node_id → 回退用 tool_call_id 作键（不丢结果），但必须告警（会落错节点）。"""
    import logging

    delegations = [_delegation("call-x", node_id="")]
    outcomes = {"call-x": _ok("call-x", "RX")}
    with caplog.at_level(logging.WARNING, logger="agent_runtime"):
        backfill = RemoteBatchSettlement.build_backfill(outcomes, delegations)
    assert backfill == {"call-x": "RX"}
    assert any("node_id" in r.getMessage() for r in caplog.records)


def test_backfill_is_one_mapping_for_the_whole_batch():
    """全批一个映射 → 一个 InteractiveInput 单次恢复 core（§4.3），不是逐成员多次恢复。

    权威 `FEAT-004:33` MUST：runtime 须能接收同一父任务、同一轮 agent-loop 产生的**多个**
    下游智能体调用委托，并保持每个委托的独立身份。本判据用三个委托核对回填映射恰好三条、
    且三个值互不相同——身份若被吞掉，映射就会少一条或值被顶掉。
    """
    delegations = [_delegation(f"c{i}", node_id=f"n{i}") for i in range(3)]
    outcomes = {f"c{i}": _ok(f"c{i}", f"r{i}") for i in range(3)}
    backfill = RemoteBatchSettlement.build_backfill(outcomes, delegations)
    assert len(backfill) == 3 and set(backfill.values()) == {"r0", "r1", "r2"}


def test_delegation_exposes_query_from_arguments():
    """委派携 arguments；query 是占位工具的入参约定（§4.1）。"""
    assert _delegation("a", query="查余额").query == "查余额"
    assert RemoteDelegation(tool_call_id="a", agent_id="b").query == ""
