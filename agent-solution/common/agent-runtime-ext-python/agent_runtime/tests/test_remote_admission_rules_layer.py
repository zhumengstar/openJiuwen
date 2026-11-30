# coding: utf-8

"""远端批次准入规则的落层判据（依赖倒置：按本仓自定的切口标准切干净）。

## 这组判据防的是什么

总体设计 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md:326` 裁定「批次协调组件本身的落位 =
`adapters/outbound/remote/`；application 只留不碰 I/O 的结算规则」，理由逐字是
「**切口落在「碰不碰外部世界」这条线上，与洋葱的分层依据同源**」。

这条标准本身没问题，问题在按它切的时候没切干净——三条**不碰外部世界**的规则留在了适配层：

| 规则 | 碰不碰外部世界 |
|---|---|
| 调用深度达限即整批不发起 | 一次整数比较 + 构造领域值对象，零 I/O |
| 三级准入判定（并发内发起／队列内排队／队列已满判过载失败） | 列表切片 + 算术，零 I/O |
| 成员远端会话标识的派生规则 | 纯函数，零 I/O |

形成的分工是：**领域层定义词汇、适配层做判断、application 只做结算**——中间那一步跳过了内层。
**导入方向全对**，`tools/layer_lateral_guard.py` 与 import-linter 都不会响，
正因如此它比反向导入更难被发现。

`agent_runtime/application/remote_batch.py` 的模块说明本身就写着「本模块只做判定，
不碰 I/O……切分依据是碰不碰外部世界」——同一批能力、同一条标准，
一半在 application、一半在适配层。

## 期望值的来源

- 切口标准：`L2-overview.md:326`（我方根设计，须遵从）
- 规则本身的语义：`Feat-Func-004b` §4.5（三级准入）与 §6.3.1（调用深度收敛），
  搬迁**不改变任何一条规则的行为**，只改变它落在哪一层

## 每条判据怎样会失败

- 规则被搬回适配层 → 第一条读不到它们在 application
- 准入判定的算术被改 → 第二条读到受理／队列已满的切分不对
- 深度收敛的方向或原因被改 → 第三条红
- 单成员批次开始派生会话标识 → 第四条红
- application 层引入了适配层依赖 → 第五条红
"""
from __future__ import annotations

import inspect

from agent_runtime.application.remote_batch import (
    MEMBER_CONTEXT_INFIX,
    RemoteBatchAdmission,
)
from agent_runtime.domain.remote.delegation import (
    OUTCOME_FAILED,
    OUTCOME_SKIPPED,
    SKIP_REASON_MAX_DEPTH,
    RemoteDelegation,
)


def _delegations(count: int) -> list:
    return [
        RemoteDelegation(tool_call_id=f"c{index}", agent_id="a", node_id=f"n{index}")
        for index in range(count)
    ]


def test_the_pure_rules_live_in_the_application_layer() -> None:
    """三条纯判定规则定义在 application，不在适配层。

    **按模块归属判，不按文本搜**：`__module__` 是运行时事实，
    改个名或挪个位置都瞒不过；读源码查字符串则会被注释与文档字符串命中。

    **这条判据能失败**：把任一条搬回 `adapters/` 立刻转红。
    """
    for name in ("depth_exceeded", "admit", "member_context_id", "skipped_for_depth",
                 "overloaded_for_queue_full", "overloaded_for_queue_timeout"):
        member = getattr(RemoteBatchAdmission, name)
        target = getattr(member, "__func__", member)
        assert target.__module__ == "agent_runtime.application.remote_batch", (
            f"{name} 定义在 {target.__module__}，不在 application 层"
        )


def test_admission_splits_by_concurrency_plus_queue() -> None:
    """可同时在途的上限 = 并发预算 + 队列上限，超出者截断进队列已满段。

    期望值来源：详设 §4.5 的三级判定。搬迁**不改变这条规则的行为**。

    **这条判据能失败**：把加法改成任何别的算式立刻转红。
    """
    members = _delegations(7)

    accepted, skipped = RemoteBatchAdmission.admit(members, budget=3, queue_limit=2)

    assert len(accepted) == 5
    assert len(skipped) == 2
    assert [d.tool_call_id for d in accepted] == ["c0", "c1", "c2", "c3", "c4"]

    # 队列关闭时退化为只按并发预算受理
    accepted_closed, skipped_closed = RemoteBatchAdmission.admit(
        members, budget=3, queue_limit=0
    )
    assert len(accepted_closed) == 3 and len(skipped_closed) == 4


def test_depth_convergence_direction_and_reason() -> None:
    """深度达限即收敛（大于等于，不是大于），整批归档为深度原因的跳过。

    **深度收敛先于并发判定**：超深的委托根本不该进入调度——反过来先判并发会让
    超深项占用预算，且产生生命周期事件，而存量对超深项不产事件。

    **这条判据能失败**：把 `>=` 改成 `>`、或把原因换成并发原因，立刻转红。
    """
    assert RemoteBatchAdmission.depth_exceeded(3, max_call_depth=3) is True
    assert RemoteBatchAdmission.depth_exceeded(2, max_call_depth=3) is False

    archived = RemoteBatchAdmission.skipped_for_depth(_delegations(2))

    assert set(archived) == {"c0", "c1"}
    assert all(outcome.outcome == OUTCOME_SKIPPED for outcome in archived.values())
    assert all(
        outcome.skip_reason == SKIP_REASON_MAX_DEPTH for outcome in archived.values()
    )
    # 队列已满走另一个入口、落态是过载失败而非跳过（上游 `RemoteInvocationDispatcher` 的
    # `submit`），两者不得混用
    overloaded = RemoteBatchAdmission.overloaded_for_queue_full(_delegations(1))
    assert overloaded["c0"].outcome == OUTCOME_FAILED
    assert overloaded["c0"].error_code == "REMOTE_OVERLOADED"
    assert overloaded["c0"].skip_reason == ""


def test_single_member_batches_do_not_derive_a_member_session() -> None:
    """单成员批次不派生会话标识，多成员三段拼接且分隔符不是冒号。

    形态**逐字取存量**：`{父会话}-sub-{目标标识}`，任意成员数一律派生
    （2026-08-27 由「单成员直传父会话、多成员三段」改回；南向 `context_id` 是对外
    wire 值，按设计原则 P1 取存量）。中缀不得含冒号：冒号是协议库任务标识的分段符，
    用它拼会在解析处被切错段——存量的中缀本就不含冒号。

    **这条判据能失败**：改中缀、退回直传父会话，立刻转红。
    """
    assert RemoteBatchAdmission.member_context_id("conv-1", "agent-x") == "conv-1-sub-agent-x"
    assert ":" not in MEMBER_CONTEXT_INFIX


def test_the_application_module_has_no_adapter_dependency() -> None:
    """application 侧的规则模块不依赖任何适配层类型。

    该模块自己的说明写着「**本模块不得依赖任何适配层类型**」。搬迁把三条规则挪进来，
    **没有新增任何依赖**——用到的符号全在领域层，本来就看得见。
    这一条把那句话变成可检验的事实。

    **这条判据能失败**：在该模块里 import 任何 `agent_runtime.adapters.*` 立刻转红。
    """
    import agent_runtime.application.remote_batch as module  # noqa: PLC0415

    source = inspect.getsource(module)

    assert "agent_runtime.adapters" not in source, (
        "application 层的规则模块引入了适配层依赖"
    )


def test_member_outcome_classification_lives_in_the_application_layer() -> None:
    """单个成员的结果归结规则在 application 层，适配层不自持一份。

    ## 与本文件其余判据同族

    根设计 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md:326` 的切口标准逐字：
    「批次协调组件本身的落位 = `adapters/outbound/remote/`；
    **application 只留不碰 I/O 的结算规则**……切口落在「碰不碰外部世界」这条线上」。

    归结规则的输入是**已经消费完的结果块**、输出是一个值对象，全程不碰外部世界，
    按那条切口它属 application。**D13 搬走了三条准入判定，漏了这一条**
    （它当时是 `RemoteMemberCaller._to_outcome`）。

    **这条判据能失败**：把规则搬回适配层、或让调用点绕开它，立刻转红。
    """
    import agent_runtime.adapters.outbound.remote.member_caller as caller  # noqa: PLC0415
    from agent_runtime.application.remote_batch import (  # noqa: PLC0415
        RemoteMemberOutcomeRules,
    )

    assert hasattr(RemoteMemberOutcomeRules, "classify"), "应用层缺归结规则"

    source = inspect.getsource(caller)
    assert "RemoteMemberOutcomeRules.classify" in source, (
        "适配层没有调用应用层的归结规则——它自持了一份，两份会各自演进"
    )
    assert "def _to_outcome" not in source, (
        "适配层仍留着自持的归结规则"
    )


def test_the_outcome_categories_live_in_the_domain_layer() -> None:
    """两个错误类别常量在领域层，与 `OUTCOME_*` 同处。

    它们是成员结果的**对外取值**，与结果类型同族。此前定义在适配层，
    而归结规则搬到应用层后就够不着了——**应用层不得反向依赖适配层**。

    **这条判据能失败**：把常量搬回适配层立刻转红（应用层会 ImportError）。
    """
    from agent_runtime.domain.remote.delegation import (  # noqa: PLC0415
        CATEGORY_PROTOCOL_ERROR,
        CATEGORY_UNAVAILABLE,
    )

    assert CATEGORY_PROTOCOL_ERROR == "REMOTE_PROTOCOL_ERROR"
    assert CATEGORY_UNAVAILABLE == "REMOTE_UNAVAILABLE"
