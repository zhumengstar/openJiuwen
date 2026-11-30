# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic interrupted-run context recovery regressions."""

import asyncio
from copy import deepcopy
from types import SimpleNamespace

import pytest

from agent.runtime.contracts import RuntimeErrorInfo, RuntimeInvocationContext, RuntimeResult
from agent.runtime.jiuwen import JiuwenAsyncAgentRuntime
from agent.runtime.service import OrchestratorSessionAdapter
from persistence.chat_store import ChatStore
from persistence.execution_store import ExecutionStore, TurnOwnershipError
from internal_access import internal


def _history():
    messages = []
    for round_name in ("A", "B"):
        messages.extend(
            [
                {"role": "user", "content": f"synthetic query {round_name}"},
                {
                    "role": "assistant",
                    "content": "",
                    "tool_calls": [
                        {
                            "id": f"call-{round_name}",
                            "type": "function",
                            "function": {"name": "lookup", "arguments": "{}"},
                        }
                    ],
                },
                {
                    "role": "tool",
                    "tool_call_id": f"call-{round_name}",
                    "name": "lookup",
                    "content": f"synthetic result {round_name}",
                },
            ]
        )
    return messages


@pytest.fixture
def recovery_stack(tmp_path):
    context = RuntimeInvocationContext(
        run_id="run_demo",
        session_id="session_demo",
        turn_id=1,
        workspace_id="workspace_demo",
        username="operator_a",
        query="synthetic query B",
    )
    chat_store = ChatStore(str(tmp_path / "chat"))
    chat_store.create_session(session_id=context.session_id)
    execution_store = ExecutionStore(str(tmp_path / "executions"))
    execution_store.start_turn(
        context.session_id, context.turn_id, context.run_id, context.query,
    )
    orchestrator = SimpleNamespace(
        _get_stores=lambda _username, _workspace: (chat_store, execution_store),
    )
    adapter = OrchestratorSessionAdapter(lambda: orchestrator)
    state = internal(JiuwenAsyncAgentRuntime).build_engine_state(context)
    state["messages"] = _history()
    return context, execution_store, adapter, state


def test_tool_boundary_checkpoint_is_durable_before_terminal(recovery_stack):
    context, store, adapter, state = recovery_stack

    asyncio.run(internal(adapter).run_context_snapshot_callback(context, store)(state))

    checkpoint = store.get_run_context_checkpoint(
        context.session_id, context.turn_id, run_id=context.run_id,
    )
    assert checkpoint["history_messages"] == _history()
    assert store.get_llm_context(context.session_id) == []
    assert "_run_context_checkpoints" not in store.get_session_history(context.session_id)
    restarted = ExecutionStore(str(store.storage_dir))
    assert restarted.get_llm_context(context.session_id) == _history()
    assert (
        restarted.get_turn(context.session_id, context.turn_id)["error_code"]
        == "SERVICE_RESTARTED"
    )
    assert restarted.get_run_context_checkpoint(
        context.session_id, context.turn_id, run_id=context.run_id,
    ) is None


@pytest.mark.parametrize("status", ["cancelled", "failed"])
def test_terminal_without_history_uses_checkpoint_once(recovery_stack, status):
    context, store, adapter, state = recovery_stack
    asyncio.run(internal(adapter).run_context_snapshot_callback(context, store)(state))

    error = RuntimeErrorInfo(
        error_code="SYNTHETIC_FAILURE", message="synthetic failure", source="runtime",
    ) if status == "failed" else None
    asyncio.run(adapter.finalize(context, RuntimeResult(status=status, error=error)))

    assert store.get_llm_context(context.session_id) == _history()
    follow_up = context.model_copy(
        update={"run_id": "run_follow_up", "turn_id": 2, "query": "continue"},
    )
    prepared = asyncio.run(adapter.prepare(follow_up))
    inherited = [message.model_dump(exclude_none=True) for message in prepared.history_messages]
    assert inherited == _history()
    assert prepared.turn_id == 2


def test_checkpoint_drops_pending_tool_call(recovery_stack):
    context, store, adapter, state = recovery_stack
    state["messages"].append(
        {
            "role": "assistant",
            "content": "",
            "tool_calls": [
                {
                    "id": "call-unfinished",
                    "type": "function",
                    "function": {"name": "lookup", "arguments": "{}"},
                }
            ],
        }
    )

    asyncio.run(internal(adapter).run_context_snapshot_callback(context, store)(state))
    asyncio.run(adapter.finalize(context, RuntimeResult(status="cancelled")))

    assert store.get_llm_context(context.session_id) == _history()


def test_checkpoint_enforces_ownership_and_ignores_late_writes(recovery_stack):
    context, store, adapter, state = recovery_stack
    asyncio.run(internal(adapter).run_context_snapshot_callback(context, store)(state))
    with pytest.raises(TurnOwnershipError):
        store.save_run_context_checkpoint(
            context.session_id,
            context.turn_id,
            run_id="run_other",
            history_messages=[],
        )
    asyncio.run(adapter.finalize(context, RuntimeResult(status="cancelled")))
    store.start_turn(context.session_id, 2, "run_follow_up", "continue")
    later_history = [*_history(), {"role": "user", "content": "continue"}]
    store.set_llm_context(context.session_id, later_history)

    assert store.save_run_context_checkpoint(
        context.session_id,
        context.turn_id,
        run_id=context.run_id,
        history_messages=[],
    ) is False
    assert store.get_llm_context(context.session_id) == later_history


def test_checkpoint_read_is_defensive_and_write_is_atomic(recovery_stack, monkeypatch):
    context, store, adapter, state = recovery_stack
    asyncio.run(internal(adapter).run_context_snapshot_callback(context, store)(state))
    checkpoint = store.get_run_context_checkpoint(
        context.session_id, context.turn_id, run_id=context.run_id,
    )
    checkpoint["history_messages"].clear()
    assert store.get_llm_context(context.session_id) == []
    next_history = [*_history(), {"role": "assistant", "content": "synthetic progress"}]

    def fail_replace(_source, _destination):
        raise OSError("synthetic atomic-write failure")

    with monkeypatch.context() as patch:
        patch.setattr("persistence.execution_store.os.replace", fail_replace)
        with pytest.raises(OSError, match="synthetic atomic-write failure"):
            store.save_run_context_checkpoint(
                context.session_id,
                context.turn_id,
                run_id=context.run_id,
                history_messages=deepcopy(next_history),
            )
    assert ExecutionStore(str(store.storage_dir)).get_llm_context(context.session_id) == _history()
