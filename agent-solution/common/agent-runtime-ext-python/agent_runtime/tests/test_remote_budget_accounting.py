# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long,protected-access


"""并发预算与未发起成员的交代（权威 FEAT-004 §4 与 §5）。

## 这组判据防的是什么

权威 `Technical-AF/docs/develop/02-features/FEAT-004-task-driven-remote-agent-communication.md:126`
「并发预算不足时，runtime 可以排队部分调用，但**不得丢弃委托或静默改写结果**」；
同文 `:39`（MUST）「同批次中部分下游调用失败、拒绝或超时时，runtime 必须保留成功项和
失败项，并把它们作为对应 `toolCallId` 的**结构化结果**回填」。

修前有两处失守，实测读数：

    组合根参数： ['coordinator', 'task_store', 'call_context', 'task_factory', 'concurrency']
    回填给父智能体： {'n1': '天气晴', 'n2': ''}

- 一个**从未发起**的委托被以空串回填。父智能体无从区分「远端回了空」与
  「本地根本没发」——而这两件事的应对完全不同。这是 `:126` 明禁的「静默改写结果」。
- 权威允许的补救手段（排队）在出货路径上**不可达**：装配工厂没有队列上限参数，
  而执行器的默认值是 0，于是三级判定退化成「发起或跳过」两级。两端都在、断的是中间。

## 期望值的来源

- 权威 `FEAT-004:126`、`:39`（上引）
- 上游对队列已满的成员给的是带错误码的失败：`openJiuwen/agent-runtime-java` ·
  `RemoteInvocationDispatcher` 的 `submit` 三级判定（并发内启动 → 队列未满入队 → 否则
  `fail(FAILED, "REMOTE_OVERLOADED", "Remote invocation queue is full")`），
  排队等待超时同样 `fail`（同一类的 `failExpired`）。本体照此（D-4b）
- 存量把未发起项放进**独立的跳过清单**并带原因（`.legacy-oracle/applications/a2a_service/
  orchestrator/handlers/remote_agent_handler.py` 的 `skipped_entities`）——
  **存量同样不给它们回填空串**。本体今天只剩调用深度超限这一种跳过
- 队列上限默认 256、排队超时默认 30 秒：上游 `A2AProperties.RemoteInvocationProperties`
  的 `maxQueueSize`、`queueTimeoutSeconds`；问题台账 P2-04b 于 2026-09-22 裁定取 256

## 每条判据怎样会失败

- 未发起项的回填值退回空串或原样内容 → 第一、二条红
- 过载与深度超限给出同一份交代 → 第二条红
- 装配工厂丢掉队列上限参数、或收下却不透传 → 第三、四条红
- 两处默认值不是同一个数 → 第五条红
- 排队层不生效（队列内的成员仍未被发起）→ 第六条红
"""
from __future__ import annotations

import asyncio
import inspect
from typing import Any

from agent_runtime.application.remote_batch import RemoteBatchAdmission, RemoteBatchSettlement
from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    OUTCOME_SKIPPED,
    SKIP_REASON_MAX_DEPTH,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.tests.doubles import RecordingTaskStore

#: 「远端确实回了空」这一情形的回填值。跳过项**不得**与它相同——
#: 相同即等于把「没发起」冒充成「发起了、结果为空」。
EMPTY_REMOTE_ANSWER = ""

#: 队列上限的默认值，取上游 `A2AProperties.RemoteInvocationProperties` 的 `maxQueueSize = 256`
#: ——**不是我在这里定的数**，也不从被测代码读。
UPSTREAM_QUEUE_LIMIT = 256

#: 排队等待超时的默认秒数，取上游同一处的 `queueTimeoutSeconds = 30L`。
UPSTREAM_QUEUE_TIMEOUT_S = 30

#: 上游过载类别（`RemoteInvocationDispatcher` 的 `submit` 与 `failExpired`）。
UPSTREAM_OVERLOADED = "REMOTE_OVERLOADED"


def _backfill(outcomes: dict, delegations: list) -> dict:
    return RemoteBatchSettlement.build_backfill(outcomes, delegations)


def test_a_skipped_delegation_is_distinguishable_from_an_empty_remote_answer() -> None:
    """未发起的委托，其回填值必须与「远端回了空」不同。

    父智能体只看得到回填值。两者相同时，它对一个从未发出去的调用会当作
    「对方说没有」来继续推理——而正确的应对是重试或降级。
    """
    delegations = [
        RemoteDelegation(tool_call_id="c1", agent_id="a1", node_id="n1"),
        RemoteDelegation(tool_call_id="c2", agent_id="a2", node_id="n2"),
    ]
    outcomes = {
        # 真的发起了、远端回了空——这一项是**对照组**，它的值必须保持原样。
        "c1": MemberOutcome(
            tool_call_id="c1", outcome=OUTCOME_COMPLETED, content=EMPTY_REMOTE_ANSWER
        ),
        "c2": MemberOutcome(
            tool_call_id="c2",
            outcome=OUTCOME_SKIPPED,
            skip_reason=SKIP_REASON_MAX_DEPTH,
        ),
    }

    backfill = _backfill(outcomes, delegations)

    assert backfill["n1"] == EMPTY_REMOTE_ANSWER, "真实的空结果被改写了"
    assert backfill["n2"] != EMPTY_REMOTE_ANSWER, "未发起的委托仍以空串冒充远端结果"


def test_each_reason_for_not_dispatching_is_carried_into_the_backfilled_value() -> None:
    """两种「没发起」给出**各自**的交代，不合并成一句话。

    队列已满与调用深度超限的应对不同：前者可重试，后者重试多少次都一样。
    给同一句话等于把这个区别抹掉。队列已满照上游是过载失败，深度超限是存量有、
    上游没有的跳过态——两者的码位本就不同。
    """
    delegations = [
        RemoteDelegation(tool_call_id="c1", agent_id="a1", node_id="n1"),
        RemoteDelegation(tool_call_id="c2", agent_id="a2", node_id="n2"),
    ]
    outcomes = {
        **RemoteBatchAdmission.overloaded_for_queue_full(delegations[:1]),
        "c2": MemberOutcome(
            tool_call_id="c2", outcome=OUTCOME_SKIPPED, skip_reason=SKIP_REASON_MAX_DEPTH
        ),
    }

    backfill = _backfill(outcomes, delegations)

    assert backfill["n1"] != backfill["n2"], "两种未发起给出了同一份交代"
    # **锁机器可读的那一位**：回填值已按权威 `FEAT-004:39` 改为结构化结果，
    # `code` 是父 Agent 用来分类处理的字段，文案只是给人看的。
    assert backfill["n1"]["code"] == UPSTREAM_OVERLOADED
    assert backfill["n2"]["code"] == SKIP_REASON_MAX_DEPTH
    # 人类可读的交代也要各自不同，那是这条判据原本的意图。
    assert backfill["n1"]["message"] == "Remote invocation queue is full"
    assert "深度" in backfill["n2"]["message"]


def test_the_wiring_factory_exposes_the_queue_limit() -> None:
    """装配工厂能把队列上限交给执行器。

    工厂没有这个参数时，宿主无法打开排队层——而排队正是权威 `:126` 为
    「不得丢弃委托」指定的补救手段。此前正是这个形态。
    """
    from agent_runtime.tests.test_remote_wiring import (  # noqa: PLC0415
        _Coordinator,
        _Task,
    )

    parameters = inspect.signature(build_remote_batch_runner).parameters

    assert "queue_limit" in parameters, "装配工厂没有队列上限参数，排队层在出货路径上不可达"
    assert "queue_timeout_s" in parameters, "装配工厂没有排队超时参数，宿主无从调它"
    # 形参默认是 None（表示未显式传，以便与配置段区分），**生效默认值**看执行器上的取值：
    # 不传这两项装出来的执行器必须是上游的 256／30。
    runner = build_remote_batch_runner(_Coordinator([]), task_store=RecordingTaskStore(), task_factory=_Task)
    assert runner._queue_limit == UPSTREAM_QUEUE_LIMIT
    assert runner._queue_timeout_s == UPSTREAM_QUEUE_TIMEOUT_S


def test_the_wiring_factory_passes_the_queue_limit_through() -> None:
    """收下参数还不够，要**透传到执行器**。

    只加参数不透传时，上一条判据照样绿——签名对了、行为没变。
    这正是本条要堵的那个形态（同一个病在并发上限那一项上已被
    `test_remote_defaults_locked` 记录过：两处各写一份，改一处漏一处没有症状）。
    """
    from agent_runtime.tests.test_remote_wiring import (  # noqa: PLC0415
        _Coordinator,
        _Task,
    )

    runner = build_remote_batch_runner(
        _Coordinator([]),
        task_store=RecordingTaskStore(),
        task_factory=_Task,
        concurrency=1,
        queue_limit=7,
        queue_timeout_s=9,
    )

    assert runner._queue_limit == 7
    assert runner._queue_timeout_s == 9


def test_both_queue_limit_defaults_are_the_same_number() -> None:
    """装配工厂、执行器与配置段的队列上限与排队超时默认值**各是同一个数**。

    两处各写一份时，改了一处漏另一处不会有任何症状——直到生产上装配路径取到的是
    没改的那个。同一个病在并发上限那一项上已被 `test_remote_defaults_locked` 记录过。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import (  # noqa: PLC0415
        RemoteBatchExecutor,
    )
    from agent_runtime.bootstrap.config.runtime_config import (  # noqa: PLC0415
        RemoteInvocationConfig,
    )
    from agent_runtime.tests.test_remote_wiring import (  # noqa: PLC0415
        _Coordinator,
        _Task,
    )

    # 装配工厂一侧取**不传参时执行器上的生效值**：形参默认是 None（未显式传），
    # 生效默认值由执行器的构造默认值兜底，装配工厂不另存一份。
    wiring = build_remote_batch_runner(_Coordinator([]), task_store=RecordingTaskStore(), task_factory=_Task)
    executor = inspect.signature(RemoteBatchExecutor.__init__).parameters
    section = RemoteInvocationConfig()

    assert (
        wiring._queue_limit
        == executor["queue_limit"].default
        == section.max_queue_size
        == UPSTREAM_QUEUE_LIMIT
    )
    assert (
        wiring._queue_timeout_s
        == executor["queue_timeout_s"].default
        == section.queue_timeout_seconds
        == UPSTREAM_QUEUE_TIMEOUT_S
    )


def test_members_within_the_queue_budget_are_actually_dispatched() -> None:
    """打开排队层后，超出并发上限但在队列内的成员**真的被发起**。

    只把参数接上而排队层不生效，读数与修前一样——这一条测的是行为，不是签名。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import (  # noqa: PLC0415
        RemoteBatchExecutor,
    )
    from agent_runtime.tests.test_remote_wiring import _Task  # noqa: PLC0415

    delegations = [
        RemoteDelegation(tool_call_id=f"c{index}", agent_id="a", node_id=f"n{index}")
        for index in range(3)
    ]

    async def _caller(delegation: Any, context_id: str, cancel_signal=None) -> MemberOutcome:
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    def _dispatched(queue_limit: int) -> set:
        executor = RemoteBatchExecutor(
            caller=_caller,
            concurrency=1,
            queue_limit=queue_limit,
            task_store=RecordingTaskStore(),
            task_factory=_Task,
        )
        outcomes = asyncio.run(
            executor.run_batch(delegations, parent_task_id="t", agent_id="a")
        )
        return {
            call_id
            for call_id, outcome in outcomes.items()
            if outcome.outcome == OUTCOME_COMPLETED
        }

    # **先证明关闭时确实有没发起的**——否则「排队生效」与「本来就没超限」读数相同。
    assert _dispatched(0) == {"c0"}
    assert _dispatched(2) == {"c0", "c1", "c2"}
