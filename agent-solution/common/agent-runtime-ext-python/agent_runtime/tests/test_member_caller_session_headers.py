# coding: utf-8

"""会话数据片段按模式过滤（Feat-Func-043b §4.7，装配侧之外的调用器入口）。

## 它防的是什么

- 会话快照里的请求头（含 ``Authorization``、``Cookie``）整包放进南向报文第二个
  数据片段——详设 §4.7 的收紧点。
- 缺省模式漂移：不经装配函数直接构造 ``RemoteMemberCaller`` 的宿主（参考宿主与
  部署级脚本）拿到的过滤不是缺省的 ``sensitive-excluded``。
- 过滤改写快照本身——存量冻结的会话键面与其他读取方受影响（详设：快照本身不改）。

## 期望值来源

详设 ``Feat-Func-043b`` §4.7：``RemoteMemberCaller`` 构造器增加 ``session_header_mode``
形参、缺省 ``sensitive-excluded``；数据片段的其他字段（参数、追踪标识、正文、
会话标识、``traceparent``）不变。
"""

from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.remote.member_caller import (
    RemoteMemberCaller,
)
from agent_runtime.domain.remote.delegation import RemoteDelegation
from agent_runtime.domain.result import QueryChunk


class _FakeStore:
    """会话读取件替身：返回带敏感头的快照，并留底以便断言未被改写。"""

    def __init__(self):
        self.snapshot = {
            "headers": {
                "Authorization": "Bearer snap-01",
                "Cookie": "sid=s1",
                "X-Trace-Id": "trace-1",
            },
            "params": {"p": "1"},
            "trace_id": "snap-trace",
            "body": {"b": "1"},
        }

    async def get_request(self, conversation_id: str):
        return self.snapshot


def _caller_with(mode=None):
    frames = [QueryChunk.of_final_answer("终答")]
    seen: list[dict] = []

    class _Coordinator:
        @staticmethod
        def call(agent_id, message, **kwargs):  # noqa: ANN001, ANN003, ANN201
            async def _gen():  # noqa: ANN202
                seen.append(dict(kwargs))
                for frame in frames:
                    yield frame

            return _gen()

    store = _FakeStore()
    kwargs = {
        "coordinator": _Coordinator(),
        "session_store": store,
        "parent_conversation_id": "conv-1",
    }
    if mode is not None:
        kwargs["session_header_mode"] = mode
    return RemoteMemberCaller(**kwargs), store, seen


def test_default_mode_filters_sensitive_headers_on_the_wire() -> None:
    """缺省（不传形参）即 sensitive-excluded：敏感头不进南向片段，其余字段原样。"""
    caller, store, seen = _caller_with()
    delegation = RemoteDelegation(tool_call_id="c1", agent_id="remote", node_id="n1")
    outcome = asyncio.run(caller(delegation, "member-ctx"))
    assert outcome is not None
    session_context = seen[0]["session_context"]
    headers = session_context["headers"]
    assert "authorization" not in {k.lower() for k in headers}
    assert "cookie" not in {k.lower() for k in headers}
    assert headers.get("X-Trace-Id") == "trace-1"
    # 数据片段其他字段不变
    assert session_context["params"] == {"p": "1"}
    assert session_context["body"] == {"b": "1"}
    assert store.snapshot["headers"]["Authorization"] == "Bearer snap-01"


def test_none_mode_yields_empty_headers() -> None:
    caller, _, seen = _caller_with(mode="none")
    delegation = RemoteDelegation(tool_call_id="c1", agent_id="remote", node_id="n1")
    asyncio.run(caller(delegation, "member-ctx"))
    assert seen[0]["session_context"]["headers"] == {}


def test_snapshot_not_mutated_by_the_filter() -> None:
    caller, store, _ = _caller_with(mode="sensitive-excluded")
    delegation = RemoteDelegation(tool_call_id="c1", agent_id="remote", node_id="n1")
    asyncio.run(caller(delegation, "member-ctx"))
    assert store.snapshot["headers"] == {
        "Authorization": "Bearer snap-01",
        "Cookie": "sid=s1",
        "X-Trace-Id": "trace-1",
    }


async def _drive(caller, delegation):
    """在批次上下文里驱动一次调用：装配出来的调用器从上下文取会话标识。

    直接构造时会话标识走构造参数（``parent_conversation_id``）；装配出来的调用器没有
    那个参数，会话标识来自批次上下文，故判据要在上下文里跑，否则读到的是空会话、
    「过滤生效」与「根本没读到会话」分不开。
    """
    from agent_runtime.adapters.outbound.remote.batch_context import (
        reset_batch_context,
        set_batch_context,
    )

    token = set_batch_context({"parent_context_id": "conv-1"})
    try:
        return await caller(delegation, "member-ctx")
    finally:
        reset_batch_context(token)


class _WiringStore:
    async def get_request(self, conversation_id: str):
        return {"headers": {"Authorization": "Bearer snap-01", "X-Trace-Id": "trace-1"}}


def _wire(session_headers=None):
    """走装配函数装一套：返回它产出的调用器与协调件记下的报文。

    2026-10-22 独立评审：配置项 ``session_headers`` 通过绑定与校验后没有传给调用器，
    配了非默认模式等于没配、且没有任何信号。判据从装配入口进，不直接构造调用器。
    """
    import types

    from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner

    seen: list[dict] = []

    class _Coordinator:
        @staticmethod
        def call(agent_id, message, **kwargs):  # noqa: ANN001, ANN003, ANN201
            async def _gen():  # noqa: ANN202
                seen.append(dict(kwargs))
                yield QueryChunk.of_final_answer("终答")

            return _gen()

    config = None
    if session_headers is not None:
        config = types.SimpleNamespace(session_headers=session_headers)
    runner = build_remote_batch_runner(
        _Coordinator(),
        task_store=None,
        task_factory=lambda: None,
        session_store=_WiringStore(),
        remote_invocation=config,
    )
    return runner.member_caller, seen


def test_wiring_passes_configured_session_header_mode_to_the_caller() -> None:
    """装配期把配置里的模式交给调用器：配 none 时南向不带任何会话头。"""
    caller, seen = _wire(session_headers="none")
    delegation = RemoteDelegation(tool_call_id="c1", agent_id="remote", node_id="n1")
    asyncio.run(_drive(caller, delegation))
    assert seen, "调用器没有真正发起调用，判据没走到装配结果上"
    assert seen[0]["session_context"]["headers"] == {}


def test_wiring_defaults_to_sensitive_excluded_when_config_absent() -> None:
    """没有配置段时仍是缺省的 sensitive-excluded：敏感头照旧不进南向片段。"""
    caller, seen = _wire()
    delegation = RemoteDelegation(tool_call_id="c1", agent_id="remote", node_id="n1")
    asyncio.run(_drive(caller, delegation))
    headers = seen[0]["session_context"]["headers"]
    assert "authorization" not in {k.lower() for k in headers}
    assert headers.get("X-Trace-Id") == "trace-1"
