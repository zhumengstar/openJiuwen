"""经装配根装出的调用器要把会话上下文带上南向报文（G-01，Feat-Func-004b §2.3.1 / §3.4.1）。

2026-08-26 二轮重核发现：`build_remote_batch_runner` 根本没有 `session_store` 形参，
调用器又只能在构造期收一个写死的父会话标识，于是经组合根装出来的部署形态下南向
永远只发单文本片段——存量走 `session_context.headers` 的凭据透传路径整条断掉，
而两条部署级场景（`run-remote-tool.sh`、`run-session-context.sh`）都看不见它。

本组判据**从装配根进、看协调件收到的东西**，不直接构造调用器：
- 工厂不把 `session_store` 转交给调用器 → 「带上下文」那条转红
- 批次执行器不把 `parent_context_id` 置入批次上下文 → 「读到本批次会话」那条转红
- 报文体少存量七键之一 → 「七键齐」那条转红
"""
from __future__ import annotations

import asyncio

from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner
from agent_runtime.domain.remote.delegation import RemoteDelegation
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import RecordingTaskStore

#: 存量 `_drive_sub_agent` 组装的七个键，逐字。
LEGACY_KEYS = {"headers", "params", "trace_id", "body", "sub_task_path", "session_id", "traceparent"}


class _Task:
    def __init__(self, task_id: str = "") -> None:
        self.id = task_id
        self.metadata: dict = {}


class _SessionStore:
    """共享会话缓存替身：按会话标识返回首轮快照。记录被问了哪个会话。"""

    def __init__(self, snapshots: dict) -> None:
        self._snapshots = snapshots
        self.asked: list[str] = []

    async def get_request(self, conversation_id: str):  # noqa: ANN201
        self.asked.append(conversation_id)
        return self._snapshots.get(conversation_id)

    @staticmethod
    async def put_request_if_absent(conversation_id: str, snapshot: dict, *, ttl_s: int) -> bool:
        return False


class _Coordinator:
    """协调件替身：只记录收到的会话上下文。"""

    def __init__(self) -> None:
        self.session_contexts: list = []

    def call(  # noqa: ANN201
        self, agent_id, message, *, context_id="", metadata=None,  # noqa: ANN001
        session_context=None, on_remote_task_id=None, cancel_signal=None,  # noqa: ANN001
        event_rail=None, parts=(), task_id="",  # noqa: ANN001
    ):
        self.session_contexts.append(session_context)

        async def _gen():
            if on_remote_task_id is not None:
                on_remote_task_id("remote-1")
            yield QueryChunk.of_event("answer", content="ok")

        return _gen()


def _run(session_store, *, parent_context_id: str = "conv-1"):  # noqa: ANN001, ANN202
    coordinator = _Coordinator()
    runner = build_remote_batch_runner(
        coordinator,
        task_store=RecordingTaskStore(),
        task_factory=lambda: _Task(),  # 执行器以零参调用工厂（参考宿主传 `Task`）
        session_store=session_store,
    )
    delegation = RemoteDelegation(
        tool_call_id="tc-1", agent_id="a1", tool_name="ask", arguments={"query": "查一下"},
    )
    asyncio.run(runner.run_batch(
        [delegation], parent_context_id=parent_context_id, parent_task_id="task-1", agent_id="me",
    ))
    return coordinator


def test_the_wired_caller_carries_the_session_context() -> None:
    """经装配根装出的调用器把会话上下文交给协调件——不是 None。"""
    store = _SessionStore({"conv-1": {"headers": {"x-user-id": "u-1"}, "params": {}, "trace_id": "t-1", "body": {}}})
    coordinator = _run(store)

    assert coordinator.session_contexts, "协调件没被调用"
    ctx = coordinator.session_contexts[0]
    assert ctx is not None, "经装配根装出的调用器没带会话上下文——南向回落单文本片段"
    assert ctx["headers"] == {"x-user-id": "u-1"}


def test_the_caller_reads_the_conversation_of_this_batch() -> None:
    """调用器问的是**本批次**的父会话，不是构造期写死的空串。"""
    store = _SessionStore({"conv-9": {"headers": {"h": "9"}, "params": {}, "trace_id": "t-9", "body": {}}})
    coordinator = _run(store, parent_context_id="conv-9")

    assert store.asked == ["conv-9"], f"问的会话不对：{store.asked}"
    assert coordinator.session_contexts[0]["session_id"] == "conv-9"


def test_the_context_carries_all_seven_legacy_keys() -> None:
    """报文体是存量七键，一个不少。"""
    store = _SessionStore({"conv-1": {"headers": {}, "params": {}, "trace_id": "t", "body": {}}})
    coordinator = _run(store)

    assert set(coordinator.session_contexts[0]) == LEGACY_KEYS


def test_without_a_session_store_the_context_is_absent() -> None:
    """不注入读取件时仍是回落形态——这是显式行为，不是缺陷。"""
    coordinator = _run(None)

    assert coordinator.session_contexts == [None]
