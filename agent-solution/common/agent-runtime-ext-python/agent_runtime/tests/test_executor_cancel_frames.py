# coding: utf-8

"""a2a executor 取消帧相关的**其余**判据（Feat-DFX-003b）。

2026-10-22：本文件原有九组「取消帧」判据（T03/T04/T05/T07/T09/T10/T15/T85/T101）
全部是同一形态——自己 `new` 一个 `CooperativeCancelReport()`、调 `mark()`、断言
`.cancelled` 为真。断言对象是刚构造的替身本身，没有任何产品代码参与，也不进执行器；
T05 更是在函数里写死 `terminal_state = TaskState.FAILED` 再断言它等于 `FAILED`。
按仓规点名的空绿形态，九组已全部删除（主控裁定：空心测试给的是假信心，不留）。
其中 T07/T09 另**有**真判据（执行器取消帧派发、聚合取消键）；T03/T04/T05/T85/T101
的真实判据另行补齐；T10/T15 随叠放切片处理。

仍在的总线待决项（T89/T90）、身份降级（T55）与 ContextVar 泄漏（B4c）是本文件原有内容，
与上面九组无关。T66（确认夹带追踪字段、续接换租户）的判据在
`test_guardrail_confirmation_identity.py`，即详设第 12 章 T66 行点名的五条。
旧执行器版本对照（T18）已移交实环路后续详设第 12 章：这里那条用例
取不到旧版就跳过、取到了前提也不成立而跳过，从未判过，故删除。
"""

from __future__ import annotations


class TestT89MixedPendingItems:
    """T89：同轮待决混端侧工具与权限确认。"""

    @staticmethod
    def test_permission_pending_from_task() -> None:
        """permission_pending_from_task 从 Task 提取权限待决。"""
        from agent_runtime.adapters.inbound.a2a.chunk_mapper import (
            permission_pending_from_task,
        )

        class _FakeMessage:
            role = 2
            metadata = {
                "_interrupt": {
                    "items": [
                        {"toolCallId": "call-1", "_interrupt_kind": "tool_permission_ask"},
                        {"toolCallId": "call-2", "_interrupt_kind": "client_tool"},
                    ]
                }
            }

        class _FakeStatus:
            @staticmethod
            def has_field(name: str) -> bool:
                return name == "message"

            HasField = has_field  # 协议库消息对象的方法名（protobuf 规定），被测代码按它调用
            message = _FakeMessage()

        class _FakeTask:
            status = _FakeStatus()
            history = ()

        result = permission_pending_from_task(_FakeTask())
        # permission_pending_of 不做类别混杂校验——所有项都返回
        assert "call-1" in result
        assert result["call-1"] == "tool_permission_ask"


class TestT90ClientToolAsPermission:
    """T90：端侧工具配为请求确认。"""

    @staticmethod
    def test_permission_pending_identifies_kind() -> None:
        """permission_pending 识别中断种类。"""
        from agent_runtime.adapters.inbound.a2a.chunk_mapper import (
            permission_pending_from_task,
        )

        class _FakeMessage:
            role = 2
            metadata = {
                "_interrupt": {
                    "toolCallId": "call-1",
                    "_interrupt_kind": "tool_permission_ask",
                }
            }

        class _FakeStatus:
            @staticmethod
            def has_field(name: str) -> bool:
                return name == "message"

            HasField = has_field  # 协议库消息对象的方法名（protobuf 规定），被测代码按它调用
            message = _FakeMessage()

        class _FakeTask:
            status = _FakeStatus()
            history = ()

        result = permission_pending_from_task(_FakeTask())
        assert result == {"call-1": "tool_permission_ask"}


class TestT55IdentityDegradation:
    """T55：身份载体缺失/tenant 空/缺字段（3 格降级规则 §4.8.1）。"""

    @staticmethod
    def test_no_identity_carrier() -> None:
        """未登记的会话查不到身份（载体缺失）。"""
        from agent_runtime.adapters.guardrail_identity import guardrail_identity_of

        assert guardrail_identity_of("conv-never-registered") is None
        # 空白会话标识直接查不到，不受进程内登记表其他条目影响
        assert guardrail_identity_of("") is None

    @staticmethod
    def test_empty_tenant() -> None:
        """tenant 为空：build 降级。"""
        from agent_runtime.adapters.guardrail_identity import (
            build_guardrail_identity,
        )
        identity = build_guardrail_identity(tenant_id="", trace_id="", task_id="", conversation_id="")
        assert identity.tenant_id == "default"  # 降级规则：空租户取 default

    @staticmethod
    def test_scope_registers_and_revokes() -> None:
        """登记后可查、关闭即撤销（照上游 `GuardrailAuditScope`）。"""
        from agent_runtime.adapters.guardrail_identity import (
            build_guardrail_identity,
            guardrail_identity_of,
            open_guardrail_identity_scope,
        )

        identity = build_guardrail_identity(
            tenant_id="t1", trace_id="tr1", task_id="task1", conversation_id="conv-scope-1"
        )
        scope = open_guardrail_identity_scope(identity)
        try:
            registered = guardrail_identity_of("conv-scope-1")
            assert registered is not None
            assert registered.tenant_id == "t1"
        finally:
            scope.close()
        assert guardrail_identity_of("conv-scope-1") is None


# T17：既有判据——引用 test_shutdown_cancel_settlement.py 的 G1/G2/G3 测试
# （中断路径/失败路径/普通路径遇取消的终态行为），不新写测试。
# 全量单测 5155/0 覆盖。


# 身份登记表的语义（§4.8.1，照上游 `GuardrailAuditScope`）。
#
# 四条：嵌套登记关闭时恢复外层、乱序撤销不抹掉后登记的那份、不同会话互不串值、
# 空白会话标识不登记。上一版这里是「ContextVar 只绑不清」的判据——框架把智能体循环
# 放在入口之前建好的任务组里，上下文变量传不到护栏回调（2026-10-22 实测），
# 因此换成按会话登记表。
#
# 写成模块级函数（不是类里的方法）：变异复核按 `文件::函数` 定位判据，类方法带类名
# 时定位不到，会把「没跑到」读成「没转红」。


def test_a_blank_conversation_registers_nothing() -> None:
    """会话标识空白不登记：回调按会话查表，键为空就永远查不到，登记无意义。"""
    from agent_runtime.adapters.guardrail_identity import (
        _BY_CONVERSATION,
        build_guardrail_identity,
        open_guardrail_identity_scope,
    )

    scope = open_guardrail_identity_scope(
        build_guardrail_identity(tenant_id="t1", task_id="task1", conversation_id="")
    )
    try:
        # 表里根本没有插入空键（`guardrail_identity_of("")` 对空键恒返回 None，
        # 只断言它会成为空绿——查不到可能只是查询侧挡掉了空键）。
        assert "" not in _BY_CONVERSATION
    finally:
        scope.close()


def test_nested_scope_restores_the_previous_registration() -> None:
    """嵌套登记：内层关闭恢复外层，而不是把会话的登记整个抹掉。"""
    from agent_runtime.adapters.guardrail_identity import (
        build_guardrail_identity,
        guardrail_identity_of,
        open_guardrail_identity_scope,
    )

    outer = build_guardrail_identity(
        tenant_id="t-outer", trace_id="", task_id="task-o", conversation_id="conv-nest"
    )
    inner = build_guardrail_identity(
        tenant_id="t-inner", trace_id="", task_id="task-i", conversation_id="conv-nest"
    )
    outer_scope = open_guardrail_identity_scope(outer)
    inner_scope = open_guardrail_identity_scope(inner)
    try:
        assert guardrail_identity_of("conv-nest").tenant_id == "t-inner"
    finally:
        inner_scope.close()
    try:
        assert guardrail_identity_of("conv-nest").tenant_id == "t-outer", (
            "内层关闭应恢复外层登记，否则同会话后续请求的身份被抹掉"
        )
    finally:
        outer_scope.close()
    assert guardrail_identity_of("conv-nest") is None


def test_auto_resume_registers_the_shadowed_requests_conversation() -> None:
    """自动续跑按影子里原请求的会话重新登记（本轮入口的会话标识与它不是同一个）。

    只钉登记这一半：字段取自原请求；调用链标识原请求没留（`ServeRequest` 不带该字段），
    故为空并进降级清单。
    """
    from types import SimpleNamespace

    from agent_runtime.adapters.guardrail_identity import guardrail_identity_of
    from agent_runtime.adapters.inbound.a2a.executor import _open_guardrail_scope_for_request

    shadow = SimpleNamespace(
        tenant_id="t-resume", task_id="task-resume-1", conversation_id="conv-resume-1"
    )
    scope = _open_guardrail_scope_for_request(shadow)
    assert scope is not None
    try:
        registered = guardrail_identity_of("conv-resume-1")
        assert registered is not None, "续跑分支没有按原请求的会话登记"
        assert registered.tenant_id == "t-resume"
        assert registered.task_id == "task-resume-1"
        assert registered.trace_id == "" and "trace_id" in registered.degraded
    finally:
        scope.close()
    assert guardrail_identity_of("conv-resume-1") is None


def test_identity_is_registered_by_conversation_not_by_task() -> None:
    """登记键是会话标识：按任务标识查不到，按会话查得到（照上游 `GuardrailAuditScope`）。"""
    from agent_runtime.adapters.guardrail_identity import (
        build_guardrail_identity,
        guardrail_identity_of,
        open_guardrail_identity_scope,
    )

    scope = open_guardrail_identity_scope(
        build_guardrail_identity(
            tenant_id="t-key", task_id="task-key-1", conversation_id="conv-key-1"
        )
    )
    try:
        assert guardrail_identity_of("conv-key-1") is not None, "按会话查不到"
        assert guardrail_identity_of("task-key-1") is None, (
            "按任务标识也查得到——登记键不是会话标识，回调按会话查表就会落空"
        )
    finally:
        scope.close()


def test_closing_out_of_order_leaves_the_later_registration_alone() -> None:
    """同会话两次登记、先登记的那次先撤销：后登记的那份必须还在。

    `close()` 的有条件撤销就是为这个次序存在的（照上游 `GuardrailAuditScope`）：
    无条件删除会把仍在跑的那次请求的身份一并抹掉，此后它的审计记录整体降级。
    """
    from agent_runtime.adapters.guardrail_identity import (
        build_guardrail_identity,
        guardrail_identity_of,
        open_guardrail_identity_scope,
    )

    first = open_guardrail_identity_scope(
        build_guardrail_identity(
            tenant_id="t-first", task_id="task-1", conversation_id="conv-order"
        )
    )
    second = open_guardrail_identity_scope(
        build_guardrail_identity(
            tenant_id="t-second", task_id="task-2", conversation_id="conv-order"
        )
    )
    try:
        first.close()  # 先登记的请求先结束
        remaining = guardrail_identity_of("conv-order")
        assert remaining is not None, "先结束的那次把后登记的那份一并抹掉了"
        assert remaining.tenant_id == "t-second", (
            f"撤销后留下的不是仍在跑的那份：{remaining.tenant_id!r}"
        )
    finally:
        second.close()
    # 已登记的已知限制（照上游同形）：后结束的那次恢复到它登记前的那份，
    # 于是表里留下的是*先结束*的那次的身份。这里把它钉住，避免以后有人
    # 当成缺陷"顺手修"成另一种语义；真正清掉要等那次登记的句柄也关闭。
    leftover = guardrail_identity_of("conv-order")
    assert leftover is not None and leftover.tenant_id == "t-first", (
        f"并发登记的残留形态变了：{leftover!r}"
    )
    first.close()
    assert guardrail_identity_of("conv-order") is None


def test_different_conversations_do_not_leak() -> None:
    """不同会话各自登记，互不串值。"""
    from agent_runtime.adapters.guardrail_identity import (
        build_guardrail_identity,
        guardrail_identity_of,
        open_guardrail_identity_scope,
    )

    first = open_guardrail_identity_scope(
        build_guardrail_identity(
            tenant_id="t1", trace_id="", task_id="task1", conversation_id="conv-a"
        )
    )
    second = open_guardrail_identity_scope(
        build_guardrail_identity(
            tenant_id="t2", trace_id="", task_id="task2", conversation_id="conv-b"
        )
    )
    try:
        assert guardrail_identity_of("conv-a").tenant_id == "t1"
        assert guardrail_identity_of("conv-b").tenant_id == "t2"
        assert guardrail_identity_of("conv-c") is None
    finally:
        first.close()
        second.close()
