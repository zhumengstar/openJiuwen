# coding: utf-8

"""``adapters/guardrail_identity.py`` 的身份构造与绑定（Feat-DFX-003b，M1，§4.8）。

覆盖 T69（降级规则）、T76（绑定/读取）、T55 的身份侧（载体构造，消费侧失败
关闭在适配子类，M3a 覆盖）。期望值取自详设 §4.8.1，不由实现推出。
"""
from __future__ import annotations

import contextvars
import dataclasses

import pytest

from agent_runtime.adapters.guardrail_identity import (
    INGRESS_TENANT_STATE_KEY,
    RUNTIME_ID,
    GuardrailIdentity,
    build_guardrail_identity,
    current_guardrail_identity,
    guardrail_identity_of,
    ingress_tenant_of,
)
from agent_runtime.adapters.guardrail_identity import (
    open_guardrail_identity_scope as open_guardrail_identity_scope_for_test,
)


def _run_in_fresh_context(fn):
    """在独立上下文里跑 fn（隔离 contextvar，避免测试间串）。"""
    ctx = contextvars.copy_context()
    return ctx.run(fn)


def test_runtime_id_is_stable_process_wide_constant():
    # §4.8.1：运行时标识取进程级常量，多次构造不漂移。
    a = build_guardrail_identity(
        tenant_id="t1", task_id="task", conversation_id="conv"
    )
    b = build_guardrail_identity(
        tenant_id="t2", task_id="task", conversation_id="conv"
    )
    assert a.runtime_id == RUNTIME_ID
    assert b.runtime_id == RUNTIME_ID
    assert a.runtime_id == b.runtime_id
    assert len(RUNTIME_ID) == 32  # uuid4().hex


def test_identity_uses_request_tenant_when_present():
    # 请求租户非空 → 取请求租户，不降级。
    identity = build_guardrail_identity(
        tenant_id="req-tenant",
        ingress_tenant_id="bus-tenant",
        trace_id="trace-1",
        client_ref="client-1",
        task_id="task",
        conversation_id="conv",
    )
    assert identity.tenant_id == "req-tenant"
    assert identity.trace_id == "trace-1"
    assert identity.client_ref == "client-1"
    assert identity.degraded == ()


def test_identity_falls_back_to_bus_envelope_tenant():
    # 请求租户空、总线信封租户非空 → 取信封租户，不降级（有效来源）。
    identity = build_guardrail_identity(
        tenant_id="",
        ingress_tenant_id="bus-tenant",
        task_id="task",
        conversation_id="conv",
    )
    assert identity.tenant_id == "bus-tenant"
    # 仅 trace_id/client_ref 缺省降级，tenant 不降级。
    assert "tenant_id" not in identity.degraded
    assert set(identity.degraded) == {"trace_id", "client_ref"}


def test_identity_degrades_tenant_trace_client_when_all_empty():
    # T69：两者都缺 → default 并标记；trace 留空并标记；client 落 unknown 并标记。
    identity = build_guardrail_identity(
        tenant_id="   ",  # 全空白视同缺
        trace_id="",
        client_ref="",
        task_id="task",
        conversation_id="conv",
    )
    assert identity.tenant_id == "default"
    assert identity.trace_id == ""
    assert identity.client_ref == "unknown"
    assert identity.degraded == ("tenant_id", "trace_id", "client_ref")


def test_identity_does_not_generate_trace_id():
    # §4.8.1：trace_id 缺失不生成，留空（按 Java 实现取「记空」一侧）。
    identity = build_guardrail_identity(
        tenant_id="t",
        client_ref="c",
        task_id="task",
        conversation_id="conv",
    )
    assert identity.trace_id == ""
    assert "trace_id" in identity.degraded


def test_task_runtime_conversation_never_degrade():
    identity = build_guardrail_identity(
        tenant_id="",
        task_id="task",
        conversation_id="conv",
    )
    assert identity.task_id == "task"
    assert identity.conversation_id == "conv"
    assert "task_id" not in identity.degraded
    assert "runtime_id" not in identity.degraded
    assert "conversation_id" not in identity.degraded


def test_register_then_read_by_conversation():
    # T76：受理时按会话标识登记，同一请求内多次按同一会话读回同一份身份。
    identity = build_guardrail_identity(
        tenant_id="t", task_id="task", conversation_id="conv-read-1"
    )
    scope = open_guardrail_identity_scope_for_test(identity)
    try:
        assert guardrail_identity_of("conv-read-1") is identity
        assert guardrail_identity_of("conv-read-1") is identity  # 同一冻结对象
    finally:
        scope.close()
    assert guardrail_identity_of("conv-read-1") is None


def test_current_is_none_when_no_session():
    # 消费侧读不到当前会话（单元测试里没有框架会话）即「未登记」——降级不拒绝。
    assert current_guardrail_identity() is None


def test_ingress_tenant_of_reads_state_key():
    # §4.8.1：从协议库调用上下文状态表取信封租户键；HTTP 客户端写不进。

    class _Ctx:
        def __init__(self, state):
            self.state = state

    assert ingress_tenant_of(_Ctx({INGRESS_TENANT_STATE_KEY: "bus-1"})) == "bus-1"
    # 键缺 → 空串。
    assert ingress_tenant_of(_Ctx({})) == ""
    # 状态表不是 dict → 空串。
    assert ingress_tenant_of(_Ctx(None)) == ""
    # 无 state 属性 → 空串。
    assert ingress_tenant_of(object()) == ""
    # 值非字符串 → 空串。
    assert ingress_tenant_of(_Ctx({INGRESS_TENANT_STATE_KEY: 5})) == ""


def test_ingress_tenant_of_reads_real_server_call_context():
    # 第 2 项核对：真实协议上下文 a2a.server.context.ServerCallContext 的
    # ``state`` 是 ``MutableMapping[str, Any]``（pydantic 字段，缺省 dict）；
    # ``protocol_adapter.py`` 既有模式即 ``context.call_context.state`` +
    # ``isinstance(state, dict)``——本件直接读 ``call_context.state``，形态一致。
    from a2a.server.context import ServerCallContext

    ctx = ServerCallContext()
    ctx.state[INGRESS_TENANT_STATE_KEY] = "bus-real"
    assert ingress_tenant_of(ctx) == "bus-real"
    # 缺键 → 空串。
    assert ingress_tenant_of(ServerCallContext()) == ""


def test_identity_is_frozen():
    identity = build_guardrail_identity(
        tenant_id="t", task_id="task", conversation_id="conv"
    )
    assert isinstance(identity, GuardrailIdentity)
    # 此前写成 try/assert False/except Exception：AssertionError 也被 except 吞掉，恒过。
    with pytest.raises(dataclasses.FrozenInstanceError):
        identity.tenant_id = "other"  # type: ignore[misc]
