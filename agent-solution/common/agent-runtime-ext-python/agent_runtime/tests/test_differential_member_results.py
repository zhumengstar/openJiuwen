# coding: utf-8

"""失败结果结构的差分：两族字段集与级联三键（第七维度第二项）。

## 覆盖什么

回填给父智能体的级联结构是对外面。存量分两族，**字段集互不通用**：

- 工作流族：`workflow_id`、`status`、`result`、`error`、`elapsed_ms`
- 子智能体族：`entity_id`、`status`、`content`、`error`、`child_task_id`

外层是三键结构：结果集、跳过清单、并发上限回显。**第三键最易漏**——
按字段集相等比对时，少一个键即判不通过。

## 期望值来源

字段名与状态取值取自存量的冻结断言（`applications/a2a_service/tests/framework_parallel/
test_dispatch.py` 与 `test_workflows.py`）：子智能体族断言 `status`／`content`／
`child_task_id`，工作流族断言 `status`／`workflow_id`，失败两族都断言 `status`／`error`。

## 失败时字段存在且为空

存量的成功与失败共用同一结构，失败时结果字段是空串而非缺失。
本组对每族各验一次「失败时该键仍在」——这一条只有按字段集比对才抓得住。
"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.outbound.remote.result_projection import (
    FAMILY_WORKFLOW,
    STATUS_DONE,
    STATUS_FAILED,
    split_cascade,
    to_sub_agent_result,
    to_workflow_result,
)
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_SKIPPED,
    SKIP_REASON_CONCURRENCY,
    MemberOutcome,
)

#: 存量两族的字段集，取自冻结断言。
LEGACY_SUB_AGENT_FIELDS = {"entity_id", "status", "content", "error", "child_task_id"}
LEGACY_WORKFLOW_FIELDS = {"workflow_id", "status", "result", "error", "elapsed_ms"}

#: 存量级联结构的三键。
LEGACY_CASCADE_KEYS = {"sub_agent_results", "skipped_entities", "concurrency_limit"}


def _completed(content: str = "结果内容") -> MemberOutcome:
    return MemberOutcome(tool_call_id="tc-1", outcome=OUTCOME_COMPLETED, content=content)


def _failed(reason: str = "远端不可达") -> MemberOutcome:
    return MemberOutcome(tool_call_id="tc-1", outcome=OUTCOME_FAILED, content=reason)


# ── 子智能体族 ──────────────────────────────────────────────

def test_sub_agent_field_set_matches_legacy() -> None:
    """子智能体族的字段集与存量一致。

    **这条判据能失败**：增删任一字段立刻转红。
    """
    projected = to_sub_agent_result(_completed(), entity_id="A", child_task_id="child-1")
    assert set(projected) == LEGACY_SUB_AGENT_FIELDS


def test_sub_agent_success_carries_content_and_child_id() -> None:
    """成功时 `content` 承载产出、`child_task_id` 承载远端标识。

    存量冻结断言的正是这两项（`test_run_sub_agent_done_emits_lifecycle_and_captures_child_id`）。
    """
    projected = to_sub_agent_result(_completed("余额 100"), entity_id="A", child_task_id="child-1")
    assert projected["status"] == STATUS_DONE
    assert projected["content"] == "余额 100"
    assert projected["child_task_id"] == "child-1"
    assert projected["error"] == ""


def test_sub_agent_failure_keeps_content_key_empty() -> None:
    """失败时 `content` **存在且为空**，不是缺失。

    比对方按字段集相等判定，少一个键即不通过——「失败就不给这个键」是常见的写法，
    也正是这条要拦的。
    """
    projected = to_sub_agent_result(_failed("客户端工厂不可用"), entity_id="A")
    assert set(projected) == LEGACY_SUB_AGENT_FIELDS
    assert projected["status"] == STATUS_FAILED
    assert projected["content"] == ""
    assert projected["error"] == "客户端工厂不可用"


# ── 工作流族 ────────────────────────────────────────────────

def test_workflow_field_set_matches_legacy() -> None:
    """工作流族的字段集与存量一致，**与子智能体族不通用**。

    两族共用一套字段时，按位取值的调用方会读到不存在的键。
    """
    projected = to_workflow_result(_completed(), workflow_id="wf:a")
    assert set(projected) == LEGACY_WORKFLOW_FIELDS
    assert set(projected) != LEGACY_SUB_AGENT_FIELDS


def test_workflow_uses_result_not_content() -> None:
    """工作流族用 `result` 承载产出，不是 `content`。

    **这条判据能失败**：改用 `content` 立刻转红。
    """
    projected = to_workflow_result(_completed("工作流产出"), workflow_id="wf:a")
    assert projected["result"] == "工作流产出"
    assert "content" not in projected


def test_workflow_failure_keeps_result_key_empty() -> None:
    """工作流族失败时 `result` 存在且为空。"""
    projected = to_workflow_result(_failed("limit exceeded"), workflow_id="wf:a")
    assert set(projected) == LEGACY_WORKFLOW_FIELDS
    assert projected["result"] == ""
    assert projected["error"] == "limit exceeded"


# ── 级联三键 ────────────────────────────────────────────────

def test_cascade_has_all_three_keys() -> None:
    """级联结构含三键，**第三键不可漏**。

    `concurrency_limit` 回显当时生效的并发上限。存量的比对按字段集相等，
    少这一个键即判不通过——它最易漏，因为它既不是结果也不是跳过项。

    **这条判据能失败**：去掉任一键立刻转红。
    """
    archived = {"tc-1": _completed()}
    cascade = split_cascade(archived, concurrency_limit=3)
    assert set(cascade) == LEGACY_CASCADE_KEYS
    assert cascade["concurrency_limit"] == 3


def test_skipped_members_go_to_skip_list_not_results() -> None:
    """跳过项进跳过清单，**不进结果集**。

    混进结果集会让父智能体以为该成员执行过——而它从未发起。
    """
    archived = {
        "tc-1": _completed(),
        "tc-2": MemberOutcome(
            tool_call_id="tc-2", outcome=OUTCOME_SKIPPED, skip_reason=SKIP_REASON_CONCURRENCY
        ),
    }
    cascade = split_cascade(archived, concurrency_limit=1)
    assert len(cascade["sub_agent_results"]) == 1
    assert len(cascade["skipped_entities"]) == 1
    assert cascade["skipped_entities"][0]["reason"] == SKIP_REASON_CONCURRENCY


def test_skip_entry_carries_entity_id_name_and_reason() -> None:
    """跳过项带实体标识、实体名与原因三项。

    存量的跳过项就是这三项——少任一项，调用方无从知道是谁被跳过、为什么。
    """
    archived = {
        "tc-1": MemberOutcome(
            tool_call_id="tc-1", outcome=OUTCOME_SKIPPED, skip_reason=SKIP_REASON_CONCURRENCY
        )
    }
    entry = split_cascade(archived)["skipped_entities"][0]
    assert set(entry) == {"entity_id", "entity_name", "reason"}


def test_workflow_family_uses_its_own_results_key() -> None:
    """工作流族的结果集键是 `workflow_results`，不是 `sub_agent_results`。

    存量按族用不同的键名（`test_workflows.py` 断言的是 `workflow_results`）。
    """
    cascade = split_cascade({"wf:a": _completed()}, family=FAMILY_WORKFLOW)
    assert "workflow_results" in cascade
    assert "sub_agent_results" not in cascade


@pytest.mark.parametrize("outcome_kind", ["pending_input", "skipped"])
def test_non_completed_maps_to_failed_status(outcome_kind: str) -> None:
    """只有完成映射为 `done`，其余一律 `failed`。

    存量的结果结构只有这两个状态值，没有第三种。等待输入对父智能体而言
    同样是「这一项没拿到结果」。
    """
    outcome = MemberOutcome(tool_call_id="tc-1", outcome=outcome_kind, content="x")
    assert to_sub_agent_result(outcome, entity_id="A")["status"] == STATUS_FAILED


# ── 耗时字段的计量语义（Feat-Func-004b §8.2.1）────────────────


def test_elapsed_ms_is_zero_for_never_dispatched_members() -> None:
    """未发起过的成员耗时**恒 0**，不是缺失也不是空。

    字段缺失会让按字段集相等比对的调用方判不通过；空值则类型不符（该位是整数）。
    0 表达「没跑过，所以没耗时」——存量对未执行项就是这个表示。

    **这条判据能失败**：改成缺失或 None 立刻转红。
    """
    skipped = MemberOutcome(
        tool_call_id="tc-1", outcome=OUTCOME_SKIPPED, skip_reason=SKIP_REASON_CONCURRENCY
    )
    projected = to_workflow_result(skipped, workflow_id="wf:a")
    assert projected["elapsed_ms"] == 0
    assert isinstance(projected["elapsed_ms"], int)


def test_elapsed_ms_comes_from_the_member_not_the_clock() -> None:
    """投射件**不读时钟**，耗时取自成员自带的计量值。

    投射件一旦读时钟，同一输入就不再必得同一输出——差分验证随之失效
    （它比的正是「同一输入两侧输出是否一致」）。

    **这条判据能失败**：让投射件自己计时立刻转红。
    """
    import inspect

    from agent_runtime.adapters.outbound.remote import result_projection

    src = inspect.getsource(result_projection)
    for clock in ("time.monotonic", "time.time", "datetime.now"):
        assert clock not in src, f"投射件不应读时钟，却出现了 {clock}"

    outcome = MemberOutcome(
        tool_call_id="tc-1", outcome=OUTCOME_COMPLETED, content="x", elapsed_ms=1234
    )
    assert to_workflow_result(outcome, workflow_id="wf:a")["elapsed_ms"] == 1234


def test_explicit_elapsed_overrides_member_value() -> None:
    """显式传入的耗时优先于成员自带值。

    调用方可能在更外层有更准的计量口径（如含排队时长），本件不替它决定。
    """
    outcome = MemberOutcome(
        tool_call_id="tc-1", outcome=OUTCOME_COMPLETED, content="x", elapsed_ms=100
    )
    assert (
        to_workflow_result(outcome, workflow_id="wf:a", elapsed_ms=999)["elapsed_ms"] == 999
    )


def test_sub_agent_family_has_no_elapsed_field() -> None:
    """子智能体族**没有**耗时字段——两族字段集互不通用。

    给它加上会让字段集与存量不符。
    """
    outcome = MemberOutcome(
        tool_call_id="tc-1", outcome=OUTCOME_COMPLETED, content="x", elapsed_ms=1234
    )
    assert "elapsed_ms" not in to_sub_agent_result(outcome, entity_id="A")


def test_batch_runner_measures_with_monotonic_clock() -> None:
    """批次执行器用**单调时钟**计量，不用墙上时钟。

    墙上时钟受系统对时影响，跨对时的一次调用可能算出负值或异常大的值。
    耗时是「经过了多久」，那正是单调时钟回答的问题。

    **这条判据能失败**：改用 `time.time()` 立刻转红。
    """
    import inspect

    from agent_runtime.adapters.outbound.remote import batch_runner

    src = inspect.getsource(batch_runner)
    assert "time.monotonic()" in src, "批次执行器未用单调时钟计量"
    assert "time.time()" not in src, "不得用墙上时钟计量耗时"


def test_dispatched_member_gets_nonzero_elapsed() -> None:
    """真正发起过的成员拿到**非零**耗时。

    恒 0 说明计量没接上——而那与「未发起」的表示撞车，两种情形再也分不开。

    **这条判据能失败**：去掉计量包装立刻转红。
    """
    import asyncio

    from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
    from agent_runtime.domain.remote.delegation import RemoteDelegation

    async def _slow_caller(delegation, member_context_id, cancel_signal=None):
        await asyncio.sleep(0.02)
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor = RemoteBatchExecutor(_slow_caller)
    archived = asyncio.run(
        executor.run_batch(
            [RemoteDelegation(tool_call_id="tc-1", agent_id="a-1", arguments={})]
        )
    )
    assert archived["tc-1"].elapsed_ms > 0, "发起过的成员耗时不应为 0"


# ── 成员结果内容取终答，不拼增量（§8.2.0）────────────────


def _outcome_of(chunks):
    """经真实归结路径把结果块序列归为一个成员结果（不经传输）。"""
    import asyncio

    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
    from agent_runtime.domain.remote.delegation import RemoteDelegation

    class _Coord:
        last_remote_task_id = ""

        @staticmethod
        async def call(agent_id, message, **kwargs):
            for c in chunks:
                yield c

    caller = RemoteMemberCaller(coordinator=_Coord())
    return asyncio.run(
        caller(RemoteDelegation(tool_call_id="tc-1", agent_id="A"), "ctx-1")
    )


def test_content_takes_final_answer_not_concatenation() -> None:
    """完成时内容**取终答**，不把增量与终答拼起来。

    本版的终答帧是双写的——既作 artifact 出流、又随完成终态上线（§2.3.2）。
    消费侧两者都计入时，同一段文本出现两次，调用方无从分辨那是远端真说了两遍
    还是本地拼重了。存量只取终态文本（`_drive_sub_agent` 的 `content`）。

    **这条判据能失败**：改回拼接所有带内容的块立刻转红——部署级 E2E 实测读数
    正是同一段 JSON 连出两遍。
    """
    from agent_runtime.domain.result import QueryChunk

    outcome = _outcome_of(
        [
            QueryChunk.of_event("llm_output", content="思考中"),
            QueryChunk.of_final_answer("完整答案"),
            QueryChunk.of_completion(content="完整答案"),  # 传输件已按产物算出最终结果。
        ]
    )
    assert outcome.outcome == OUTCOME_COMPLETED
    assert outcome.content == "完整答案", "不得把增量拼进结果内容"


def test_duplicated_final_answer_counts_once() -> None:
    """终答帧出现两次时只计一次——这正是双写在消费侧的样子。"""
    from agent_runtime.domain.result import QueryChunk

    outcome = _outcome_of(
        [
            QueryChunk.of_final_answer("完整答案"),
            QueryChunk.of_final_answer("完整答案"),
            QueryChunk.of_completion(content="完整答案"),
        ]
    )
    assert outcome.content == "完整答案"


def test_without_final_answer_falls_back_to_increments() -> None:
    """没有终答产物时，传输件从累积产物提取拼接结果，再以完成信号交给成员调用器。"""
    from agent_runtime.domain.result import QueryChunk

    outcome = _outcome_of(
        [
            QueryChunk.of_event("llm_output", content="前半"),
            QueryChunk.of_event("llm_output", content="后半"),
            QueryChunk.of_completion(content="前半后半"),
        ]
    )
    assert outcome.outcome == OUTCOME_COMPLETED
    assert outcome.content == "前半后半"
