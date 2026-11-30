# coding: utf-8

"""超限处置：并发预算与等待队列都满时的成员结果（第七维度第一项）。

## 覆盖什么

**本体照上游，不照存量**。上游 `RemoteInvocationDispatcher` 的 `submit` 是三级判定：
运行数未达并发上限就发起，队列未满就入队，否则当场
`fail(FAILED, "REMOTE_OVERLOADED", "Remote invocation queue is full")`、不发起。
上游 L2 `Feat-Func-019` 的错误处理表「并发队列已满」行同此。

存量对子智能体级超限的处置是**截断保留前 N，其余进跳过清单**并带
`concurrency_limit` 原因（冻结于 `applications/a2a_service/tests/framework_parallel/
test_dispatch.py` 的 `test_concurrency_truncation_keeps_first_n`）。本体此前照存量，
按「本体跟权威、兼容差异进补丁」的裁定（D-4b）改为上游形态；
**两者相同的一半仍在这里锁住**：受理的是按提交顺序的前 N 个。
与存量的差异写在 `upgrade/UPGRADE-GUIDE.md` 的「远端委派超限：与 v0.1.1 的差异」。

## 期望值来源

- 队列已满的类别与文案：上游 `RemoteInvocationDispatcher` 的 `submit`，逐字抄来，
  不从被测代码读
- 队列上限默认 256：上游 `A2AProperties.RemoteInvocationProperties` 的 `maxQueueSize`
- 受理个数：手算，「并发预算 + 队列上限」
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    SKIP_REASON_CONCURRENCY,
    MemberOutcome,
    RemoteDelegation,
)

#: 存量默认并发上限（`applications/a2a_service/config.py` 的全局并发子 Agent 上限）。
LEGACY_CONCURRENCY = 3

#: 存量跳过项的原因值。
LEGACY_SKIP_REASON = "concurrency_limit"

#: 上游队列已满时的结果类别与文案（`RemoteInvocationDispatcher` 的 `submit`）。
JAVA_OVERLOADED = "REMOTE_OVERLOADED"
JAVA_QUEUE_FULL_MESSAGE = "Remote invocation queue is full"

#: 上游队列上限默认值（`A2AProperties.RemoteInvocationProperties` 的 `maxQueueSize`）。
JAVA_DEFAULT_QUEUE_SIZE = 256


def _delegations(n: int) -> list[RemoteDelegation]:
    return [
        RemoteDelegation(tool_call_id=f"tc-{i}", agent_id=f"a-{i}", arguments={})
        for i in range(n)
    ]


async def _caller(delegation: RemoteDelegation, member_context_id: str, cancel_signal=None) -> MemberOutcome:
    return MemberOutcome(
        tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
    )


def _run(members: int, *, concurrency: int = LEGACY_CONCURRENCY, queue_limit: int = 0):
    """**队列上限在这里显式给**：默认值 256 时这组判据里的批次一个都不会超限。"""
    executor = RemoteBatchExecutor(
        _caller, concurrency=concurrency, queue_limit=queue_limit
    )
    return asyncio.run(executor.run_batch(_delegations(members)))


def _overloaded(archived: dict) -> list[MemberOutcome]:
    return [outcome for outcome in archived.values() if outcome.error_code == JAVA_OVERLOADED]


def test_skip_reason_matches_legacy_value() -> None:
    """存量词表里跳过原因的取值不变。

    本体已不再对超限产出它，但存量级联结构的投射件与差分判据仍按它对照，
    改一个字即与存量失配。
    """
    assert SKIP_REASON_CONCURRENCY == LEGACY_SKIP_REASON


def test_queue_closed_dispatches_the_budget_and_overloads_the_rest() -> None:
    """队列配 0 时，并发预算内的发起，其余**当场判过载失败**。

    五个委托、并发上限三、队列 0：三个发起、两个过载（手算）。
    存量在这里给两个跳过项，上游给两个失败——本体照上游。

    **这条判据能失败**：退回跳过清单，或改回「全部发起」，立刻转红。
    """
    archived = _run(5)
    completed = [outcome for outcome in archived.values() if outcome.outcome == OUTCOME_COMPLETED]
    assert len(completed) == LEGACY_CONCURRENCY, f"应发起 {LEGACY_CONCURRENCY} 个"
    assert len(_overloaded(archived)) == 2, f"其余两个应判过载失败：{archived}"
    assert not any(outcome.is_skipped for outcome in archived.values()), (
        f"队列已满的成员仍被判成跳过，而上游判失败：{archived}"
    )


def test_first_n_are_the_ones_kept() -> None:
    """发起的是**前 N 个**，不是任意 N 个。

    存量冻结断言的是「前三个被发起」这个顺序，上游按提交顺序先到先得，两者在这一点上相同。
    换成任意顺序会让同一批委托在两次调用中得到不同结果。
    """
    archived = _run(5)
    kept = sorted(k for k, outcome in archived.items() if outcome.outcome == OUTCOME_COMPLETED)
    assert kept == ["tc-0", "tc-1", "tc-2"]


def test_overloaded_members_carry_the_upstream_category_and_text() -> None:
    """过载成员的结果类别与文案逐字是上游的：`REMOTE_OVERLOADED`、`Remote invocation queue is full`。

    **分母先落实**：先断言确有两个过载成员，再逐个核对——否则一个都没有时循环不执行，
    判据空绿。

    **这条判据能失败**：换类别或换文案立刻转红。
    """
    archived = _run(5)
    overloaded = [archived["tc-3"], archived["tc-4"]]
    for outcome in overloaded:
        assert outcome.outcome == OUTCOME_FAILED, outcome
        assert outcome.error_code == JAVA_OVERLOADED, outcome
        assert outcome.content == JAVA_QUEUE_FULL_MESSAGE, outcome
        # 没被发起就没有耗时
        assert outcome.elapsed_ms == 0, outcome


def test_overloaded_counts_as_settled_for_the_barrier() -> None:
    """过载失败算稳定态，屏障不必等它。

    不算稳定会让一个从未发起的成员把整个批次挂住（上游：批次内无排队与运行中的成员即可结算）。
    """
    archived = _run(5)
    assert all(outcome.is_settled for outcome in archived.values())


def test_no_overload_when_within_budget() -> None:
    """未超限时一个都不判过载。

    过载只在超限时发生——正常批次被误判会静默丢掉委托。
    """
    archived = _run(LEGACY_CONCURRENCY)
    assert not _overloaded(archived)
    assert len(archived) == LEGACY_CONCURRENCY


def test_queue_layer_raises_the_admitted_ceiling() -> None:
    """开启排队层后，可同时在途的上限抬高到「并发预算 + 队列上限」。

    五个委托、并发三加队列二时全部受理，无过载项。

    **这条判据能失败**：把上限算错（只按并发预算受理）立刻转红。
    """
    archived = _run(5, queue_limit=2)
    assert not _overloaded(archived), "并发三加队列二应全部受理"
    assert all(outcome.outcome == OUTCOME_COMPLETED for outcome in archived.values())


def test_queue_layer_still_overloads_beyond_its_ceiling() -> None:
    """排队层开启也不是无限收——超出「并发 + 队列」的判过载失败。

    七个委托、上限五，应恰有两个过载，且是最后提交的那两个（手算）。
    """
    archived = _run(7, queue_limit=2)
    assert sorted(outcome.tool_call_id for outcome in _overloaded(archived)) == ["tc-5", "tc-6"]


def test_queue_default_is_the_upstream_256() -> None:
    """排队层**默认开启、上限 256**，取上游。

    此前默认 0（排队层关闭），理由是「默认开启会让对外结果集与存量不同」。
    问题台账 P2-04b 于 2026-09-22 裁定取 256：存量没有队列上限这一项，无值可对齐；
    默认关闭时权威「并发预算不足时可以排队，但不得丢弃委托」在默认装配下不满足。

    **这条判据能失败**：把默认值改回 0 或别的数立刻转红。
    """
    import inspect

    default = inspect.signature(RemoteBatchExecutor.__init__).parameters["queue_limit"].default
    assert default == JAVA_DEFAULT_QUEUE_SIZE


# ── 调用深度收敛（第七维度第三项，§6.3.1）──────────────────

from agent_runtime.domain.remote.delegation import SKIP_REASON_MAX_DEPTH  # noqa: E402

#: 存量的调用深度上限默认值。
LEGACY_MAX_CALL_DEPTH = 3


def _run_at_depth(members: int, depth: int, *, max_depth: int = LEGACY_MAX_CALL_DEPTH):
    executor = RemoteBatchExecutor(_caller, max_call_depth=max_depth)
    return asyncio.run(executor.run_batch(_delegations(members), call_depth=depth))


def test_max_call_depth_default_matches_legacy() -> None:
    """深度上限默认值与存量一致（3）。

    **这条判据能失败**：改默认值立刻转红。
    """
    import inspect

    default = (
        inspect.signature(RemoteBatchExecutor.__init__).parameters["max_call_depth"].default
    )
    assert default == LEGACY_MAX_CALL_DEPTH


def test_within_depth_limit_dispatches_normally() -> None:
    """未达上限时照常发起。

    深度收敛只在达到上限时生效——正常层级被误收敛会让多层编排整个失效。
    """
    archived = _run_at_depth(2, depth=LEGACY_MAX_CALL_DEPTH - 1)
    assert not any(outcome.is_skipped for outcome in archived.values())


def test_at_depth_limit_skips_whole_batch() -> None:
    """达到上限时**整批不发起**。

    深度是批次级属性，不是成员级——同一批的成员处在同一层。

    **这条判据能失败**：改成部分发起或不收敛立刻转红。
    """
    archived = _run_at_depth(3, depth=LEGACY_MAX_CALL_DEPTH)
    assert all(outcome.is_skipped for outcome in archived.values())
    assert len(archived) == 3


def test_depth_skip_carries_max_call_depth_reason() -> None:
    """深度超限的跳过原因是 `max_call_depth`，**与并发超限区分**。

    两种跳过的原因值不同，调用方据此分辨是「太深」还是「太挤」。

    **这条判据能失败**：两种原因用同一个值立刻转红。
    """
    archived = _run_at_depth(2, depth=LEGACY_MAX_CALL_DEPTH)
    for outcome in archived.values():
        assert outcome.skip_reason == SKIP_REASON_MAX_DEPTH
    assert SKIP_REASON_MAX_DEPTH != SKIP_REASON_CONCURRENCY


def test_depth_check_precedes_concurrency_check() -> None:
    """深度判定**先于**并发判定。

    先判并发会让超深项占用并发预算，且产生生命周期事件——存量对超深项不产事件。
    五个委托、并发三、已达深度上限时，应当全部跳过且原因都是深度而非并发。
    """
    executor = RemoteBatchExecutor(_caller, concurrency=3, max_call_depth=2)
    archived = asyncio.run(executor.run_batch(_delegations(5), call_depth=2))
    assert all(outcome.skip_reason == SKIP_REASON_MAX_DEPTH for outcome in archived.values())
