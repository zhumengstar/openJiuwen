# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""A2A adapter contract tests over canonical Runs and durable Turns."""

from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
from dataclasses import replace

import pytest
from google.protobuf.json_format import ParseDict
from google.protobuf.timestamp_pb2 import Timestamp

from a2a.types.a2a_pb2 import Task

from agent.runtime.contracts import (
    USER_WORKSPACE_RUN_CONCURRENCY_LIMIT,
    RunPreflightSnapshot,
    RunSnapshot,
    RunStatus,
    RuntimeResult,
)
from agent.runtime.errors import RunConflictError
from api.protocols.a2a import service as a2a_service
from api.protocols.a2a.models import A2ATaskCreateRequest, A2ATaskState
from api.protocols.a2a.service import A2ATaskService, TaskNotCancelableError
from api.protocols.a2a.standard import project_task
from persistence.execution_store import ExecutionStore


class _InlinePool:
    async def run(self, function, *args, **kwargs):
        return function(*args, **kwargs)


class _Manager:
    def __init__(self):
        self.snapshots = {}
        self.contexts = []
        self.cancelled = []

    @asynccontextmanager
    async def session_guard(self, _scope, _session_id):
        yield

    async def assert_session_available(self, _scope, _session_id):
        return None

    async def create_run(self, context, scope, *, session_guarded=False):
        assert session_guarded is True
        self.contexts.append(context)
        snapshot = RunSnapshot(
            run_id=context.run_id,
            session_id=context.session_id,
            turn_id=context.turn_id,
            status=RunStatus.QUEUED,
            created_at="2026-01-01T00:00:00Z",
            updated_at="2026-01-01T00:00:00Z",
            last_seq=0,
            scope=scope,
            context=context,
        )
        self.snapshots[context.run_id] = snapshot
        return snapshot, True

    async def get_run(self, run_id, scope):
        snapshot = self.snapshots.get(run_id)
        return snapshot if snapshot is not None and scope.owns(snapshot) else None

    async def cancel_run(self, run_id, scope, reason):
        snapshot = await self.get_run(run_id, scope)
        assert snapshot is not None
        self.cancelled.append((run_id, reason))
        snapshot = replace(
            snapshot,
            status=RunStatus.CANCELLED,
            result=RuntimeResult(status="cancelled"),
        )
        self.snapshots[run_id] = snapshot
        return snapshot


class _Runtime:
    def __init__(self, manager, *, preflight_builder=None):
        self.manager = manager
        self.short_io = _InlinePool()
        if preflight_builder is not None:
            self.protocol_preflight_builder = preflight_builder


def _service(tmp_path, manager=None, *, preflight_builder=None):
    manager = manager or _Manager()
    return (
        A2ATaskService(
            runtime=_Runtime(manager, preflight_builder=preflight_builder),
            execution_store=ExecutionStore(str(tmp_path / "executions")),
            username="operator_a",
            workspace_id="workspace_demo",
        ),
        manager,
    )


def test_legacy_naive_timestamp_survives_durable_a2a_projection():
    turn = {
        "run_id": "run_legacy_timestamp",
        "session_id": "session_legacy_timestamp",
        "status": "success",
        "start_time": "2026-09-08T18:34:23.147169",
        "end_time": "2026-09-08T18:34:24.147169",
        "final_output": {"answer": "synthetic answer"},
    }

    task = project_task(
        A2ATaskService.project_turn(
            turn,
            external_task_id="durable_task_legacy_timestamp",
        )
    )

    assert task["status"]["timestamp"] == "2026-09-08T18:34:24.147169Z"
    parsed = ParseDict(task, Task(), ignore_unknown_fields=True)
    expected_timestamp = Timestamp()
    expected_timestamp.FromJsonString("2026-09-08T18:34:24.147169Z")
    assert parsed.status.timestamp == expected_timestamp


def test_new_execution_timestamp_survives_durable_a2a_projection(tmp_path):
    service, _manager = _service(tmp_path)
    turn, created = service.execution_store.create_turn_for_run(
        session_id="session_timestamp",
        user_request="synthetic question",
        idempotency_key_hash="timestamp-key-hash",
        request_fingerprint="timestamp-fingerprint",
        protocol_metadata={
            "protocol": "a2a",
            "external_run_id": "durable_task_timestamp",
        },
    )
    assert created is True
    service.execution_store.complete_turn(
        "session_timestamp",
        turn["turn_id"],
        {"answer": "synthetic answer"},
        "synthetic summary",
    )

    durable_turn = service.execution_store.get_turn(
        "session_timestamp", turn["turn_id"]
    )
    assert durable_turn is not None
    payload = project_task(
        service.project_turn(
            durable_turn,
            external_task_id="durable_task_timestamp",
        )
    )

    assert payload["status"]["timestamp"].endswith("Z")
    parsed = ParseDict(payload, Task(), ignore_unknown_fields=True)
    expected_timestamp = Timestamp()
    expected_timestamp.FromJsonString(payload["status"]["timestamp"])
    assert parsed.status.timestamp == expected_timestamp


def test_create_task_keeps_external_id_out_of_canonical_identity(tmp_path):
    service, manager = _service(tmp_path)

    view, snapshot = asyncio.run(
        service.create_task(
            A2ATaskCreateRequest(
                message="synthetic question",
                session_id="session_demo",
                task_id="external_task_demo",
            )
        )
    )

    assert view.id == "external_task_demo"
    assert snapshot.run_id.startswith("agentic-")
    assert snapshot.run_id != view.id
    assert view.metadata["canonical_run_id"] == snapshot.run_id
    assert manager.contexts[0].supports_user_interaction is False
    assert manager.contexts[0].concurrency_limit == USER_WORKSPACE_RUN_CONCURRENCY_LIMIT
    assert manager.contexts[0].entry == "a2a"
    _, turn = service.execution_store.find_turn_by_protocol_id("a2a", "external_task_demo")
    assert turn["run_id"] == snapshot.run_id


def test_create_task_builds_one_dynamic_preflight_before_each_durable_turn(
    tmp_path,
):
    events = []
    calls = []
    expected = RunPreflightSnapshot(
        workspace_id="workspace_demo",
        workspace_config_generation=1,
        system_config_generation=1,
    )

    def build_preflight(**kwargs):
        events.append("preflight")
        calls.append(kwargs)
        return expected

    service, manager = _service(
        tmp_path,
        preflight_builder=build_preflight,
    )
    create_turn = service.execution_store.create_turn_for_run

    def tracked_create_turn(*args, **kwargs):
        events.append("durable_turn")
        return create_turn(*args, **kwargs)

    service.execution_store.create_turn_for_run = tracked_create_turn
    for index in range(2):
        asyncio.run(
            service.create_task(
                A2ATaskCreateRequest(
                    message=f"synthetic question {index}",
                    session_id=f"session_dynamic_preflight_{index}",
                    task_id=f"external_task_{index}",
                    context={"model_profile_id": "global:synthetic"},
                )
            )
        )

    assert len(calls) == 2
    assert [call["session_id"] for call in calls] == [
        "session_dynamic_preflight_0",
        "session_dynamic_preflight_1",
    ]
    assert events == [
        "preflight",
        "durable_turn",
        "preflight",
        "durable_turn",
    ]
    assert [context.preflight_snapshot for context in manager.contexts] == [
        expected,
        expected,
    ]


def test_create_task_releases_protocol_id_when_preflight_fails(tmp_path):
    calls = []

    def build_preflight(**_kwargs):
        calls.append("preflight")
        if len(calls) == 1:
            raise ValueError("synthetic preflight failure")
        return RunPreflightSnapshot(
            workspace_id="workspace_demo",
            workspace_config_generation=1,
            system_config_generation=1,
        )

    service, manager = _service(tmp_path, preflight_builder=build_preflight)
    request = A2ATaskCreateRequest(
        message="synthetic question",
        session_id="session_preflight_retry",
        task_id="external_task_preflight_retry",
    )

    with pytest.raises(ValueError, match="synthetic preflight failure"):
        asyncio.run(service.create_task(request))
    assert service.execution_store.find_turn_by_protocol_id(
        "a2a",
        "external_task_preflight_retry",
    ) == (None, None)

    view, _snapshot = asyncio.run(service.create_task(request))

    assert view.id == "external_task_preflight_retry"
    assert len(manager.contexts) == 1
    assert calls == ["preflight", "preflight"]


def test_create_task_normalizes_operation_pin_for_preflight_and_execution(tmp_path):
    calls = []

    def build_preflight(**kwargs):
        calls.append(kwargs)
        return RunPreflightSnapshot(
            workspace_id="workspace_demo",
            workspace_config_generation=1,
            system_config_generation=1,
            deterministic_candidate=True,
        )

    service, manager = _service(tmp_path, preflight_builder=build_preflight)

    asyncio.run(
        service.create_task(
            A2ATaskCreateRequest(
                message="synthetic question",
                session_id="session_operation_pin",
                task_id="external_task_operation_pin",
                context={"requested_operation_key": "  synthetic_operation  "},
            )
        )
    )

    assert calls[0]["user_context"]["requested_operation_key"] == ("synthetic_operation")
    assert manager.contexts[0].requested_operation_key == "synthetic_operation"


def test_duplicate_external_task_id_is_rejected(tmp_path):
    service, _manager = _service(tmp_path)
    request = A2ATaskCreateRequest(
        message="synthetic question",
        session_id="session_demo",
        task_id="external_task_demo",
    )
    asyncio.run(service.create_task(request))

    with pytest.raises(RunConflictError, match="task_id already exists"):
        asyncio.run(service.create_task(request))


def test_message_id_retry_replays_original_task_without_new_run(tmp_path):
    service, manager = _service(tmp_path)
    request = A2ATaskCreateRequest(
        message="synthetic question",
        message_id="message_retry_demo",
    )

    first_view, first_snapshot = asyncio.run(service.create_task(request))
    second_view, second_snapshot = asyncio.run(service.create_task(request))

    assert second_view.id == first_view.id
    assert second_snapshot.run_id == first_snapshot.run_id
    assert len(manager.contexts) == 1


def test_message_id_reuse_with_changed_request_is_rejected(tmp_path):
    service, _manager = _service(tmp_path)
    asyncio.run(
        service.create_task(
            A2ATaskCreateRequest(
                message="first request",
                message_id="message_conflict_demo",
            )
        )
    )

    from agent.runtime.errors import IdempotencyConflictError

    with pytest.raises(IdempotencyConflictError, match="messageId"):
        asyncio.run(
            service.create_task(
                A2ATaskCreateRequest(
                    message="changed request",
                    message_id="message_conflict_demo",
                )
            )
        )


def test_message_id_reuse_with_changed_context_is_rejected(tmp_path):
    service, _manager = _service(tmp_path)
    asyncio.run(
        service.create_task(
            A2ATaskCreateRequest(
                message="same request",
                session_id="session_a",
                message_id="message_context_conflict_demo",
            )
        )
    )

    from agent.runtime.errors import IdempotencyConflictError

    with pytest.raises(IdempotencyConflictError, match="messageId"):
        asyncio.run(
            service.create_task(
                A2ATaskCreateRequest(
                    message="same request",
                    session_id="session_b",
                    message_id="message_context_conflict_demo",
                )
            )
        )


def test_message_id_isolated_by_principal_and_workspace(tmp_path):
    service, _manager = _service(tmp_path)
    other_user = A2ATaskService(
        runtime=service.runtime,
        execution_store=service.execution_store,
        username="operator_b",
        workspace_id="workspace_other",
    )
    request = A2ATaskCreateRequest(
        message="same message id in another scope",
        message_id="message_scope_demo",
    )

    first_view, _ = asyncio.run(service.create_task(request))
    second_view, _ = asyncio.run(other_user.create_task(request))

    assert second_view.id != first_view.id


def test_unexpected_awaiting_is_projected_as_interaction_not_supported(tmp_path):
    service, manager = _service(tmp_path)
    scope = service.scope
    context = manager.contexts[0] if manager.contexts else None
    if context is None:
        from agent.runtime.contracts import RuntimeInvocationContext

        context = RuntimeInvocationContext(
            run_id="agentic-synthetic",
            session_id="session_demo",
            turn_id=1,
            workspace_id="workspace_demo",
            username="operator_a",
            query="synthetic question",
            supports_user_interaction=False,
        )
    snapshot = RunSnapshot(
        run_id=context.run_id,
        session_id=context.session_id,
        turn_id=context.turn_id,
        status=RunStatus.AWAITING_INPUT,
        created_at="2026-01-01T00:00:00Z",
        updated_at="2026-01-01T00:00:01Z",
        last_seq=1,
        scope=scope,
        context=context,
        result=RuntimeResult(status="awaiting_input"),
        pending_interaction={"id": "interaction_demo", "type": "input"},
    )

    view = service.project(snapshot, external_task_id="external_task_demo")

    assert view.state is A2ATaskState.FAILED
    assert view.metadata["error_code"] == "INTERACTION_NOT_SUPPORTED"


def test_cancel_uses_canonical_run_id(tmp_path):
    service, manager = _service(tmp_path)
    _view, snapshot = asyncio.run(
        service.create_task(
            A2ATaskCreateRequest(
                message="synthetic question",
                session_id="session_demo",
                task_id="external_task_demo",
            )
        )
    )

    cancelled = asyncio.run(service.cancel_task("external_task_demo"))

    assert cancelled.state is A2ATaskState.CANCELED
    assert manager.cancelled == [(snapshot.run_id, "a2a_cancel")]


def test_cancel_terminal_task_rejected_when_requested(tmp_path):
    service, manager = _service(tmp_path)
    _view, snapshot = asyncio.run(service.create_task(
        A2ATaskCreateRequest(
            message="synthetic question",
            session_id="session_demo",
            task_id="external_task_demo",
        )
    ))
    manager.snapshots[snapshot.run_id] = replace(
        snapshot,
        status=RunStatus.COMPLETED,
        result=RuntimeResult(status="completed", content="done"),
    )

    with pytest.raises(TaskNotCancelableError):
        asyncio.run(service.cancel_task("external_task_demo", reject_terminal=True))

    assert manager.cancelled == []


def test_cancel_terminal_task_default_delegates_for_legacy_facade(tmp_path):
    service, manager = _service(tmp_path)
    _view, snapshot = asyncio.run(service.create_task(
        A2ATaskCreateRequest(
            message="synthetic question",
            session_id="session_demo",
            task_id="external_task_demo",
        )
    ))
    manager.snapshots[snapshot.run_id] = replace(
        snapshot,
        status=RunStatus.COMPLETED,
        result=RuntimeResult(status="completed", content="done"),
    )

    view = asyncio.run(service.cancel_task("external_task_demo"))

    # The legacy facade path keeps delegating to the canonical manager, whose
    # own terminal guard returns the terminal snapshot unchanged.
    assert manager.cancelled == [(snapshot.run_id, "a2a_cancel")]
    assert view.state is A2ATaskState.CANCELED


def test_wait_for_task_state_returns_terminal_immediately(tmp_path):
    service, manager = _service(tmp_path)
    _view, snapshot = asyncio.run(service.create_task(
        A2ATaskCreateRequest(
            message="synthetic question",
            session_id="session_demo",
            task_id="external_task_demo",
        )
    ))
    manager.snapshots[snapshot.run_id] = replace(
        snapshot,
        status=RunStatus.COMPLETED,
        result=RuntimeResult(status="completed", content="done"),
    )

    async def scenario():
        return await service.wait_for_task_state("external_task_demo")

    view, waited_snapshot = asyncio.run(scenario())

    assert view.state is A2ATaskState.COMPLETED
    assert waited_snapshot.run_id == snapshot.run_id


def test_wait_for_task_state_polls_until_background_completion(tmp_path):
    service, manager = _service(tmp_path)
    _view, snapshot = asyncio.run(service.create_task(
        A2ATaskCreateRequest(
            message="synthetic question",
            session_id="session_demo",
            task_id="external_task_demo",
        )
    ))

    async def complete_later():
        await asyncio.sleep(0.05)
        manager.snapshots[snapshot.run_id] = replace(
            snapshot,
            status=RunStatus.COMPLETED,
            result=RuntimeResult(status="completed", content="done"),
        )

    async def scenario():
        background = asyncio.create_task(complete_later())
        try:
            return await service.wait_for_task_state(
                "external_task_demo", poll_interval=0.01
            )
        finally:
            await background

    view, _waited = asyncio.run(scenario())

    assert view.state is A2ATaskState.COMPLETED
    assert view.result is not None


def test_wait_for_task_state_observes_cancellation(tmp_path):
    service, manager = _service(tmp_path)
    _view, snapshot = asyncio.run(service.create_task(
        A2ATaskCreateRequest(
            message="synthetic question",
            session_id="session_demo",
            task_id="external_task_demo",
        )
    ))

    async def cancel_later():
        await asyncio.sleep(0.05)
        await service.cancel_task("external_task_demo")

    async def scenario():
        background = asyncio.create_task(cancel_later())
        try:
            return await service.wait_for_task_state(
                "external_task_demo", poll_interval=0.01
            )
        finally:
            await background

    view, _waited = asyncio.run(scenario())

    assert view.state is A2ATaskState.CANCELED
    assert manager.cancelled == [(snapshot.run_id, "a2a_cancel")]


def test_wait_for_task_state_timeout_returns_current_view(tmp_path):
    service, _manager = _service(tmp_path)
    asyncio.run(service.create_task(
        A2ATaskCreateRequest(
            message="synthetic question",
            session_id="session_demo",
            task_id="external_task_demo",
        )
    ))

    async def scenario():
        return await service.wait_for_task_state(
            "external_task_demo", timeout=0.05, poll_interval=0.01
        )

    view, _waited = asyncio.run(scenario())

    # Server-side deadline keeps blocking sends bounded; the client keeps
    # polling via GET /tasks/{id} afterwards.
    assert view.state is A2ATaskState.PENDING


def test_send_wait_stop_states_cover_terminal_and_interrupted():
    # §3.2.2: blocking waits stop at terminal states and at interrupted
    # states. REJECTED/AUTH_REQUIRED do not exist in this projection yet;
    # INPUT_REQUIRED is included so multi-turn support cannot regress the
    # blocking contract (audit Minor-3, commit 2bf132bf).
    assert a2a_service.SEND_WAIT_STOP_STATES == frozenset(
        {
            A2ATaskState.COMPLETED,
            A2ATaskState.FAILED,
            A2ATaskState.CANCELED,
            A2ATaskState.INPUT_REQUIRED,
            A2ATaskState.NOT_FOUND,
        }
    )


def test_list_tasks_enumerates_protocol_scoped_tasks(tmp_path):
    service, manager = _service(tmp_path)
    _first, first_snapshot = asyncio.run(service.create_task(
        A2ATaskCreateRequest(
            message="first question",
            session_id="session_list_one",
            task_id="task_list_one",
        )
    ))
    _second, second_snapshot = asyncio.run(service.create_task(
        A2ATaskCreateRequest(
            message="second question",
            session_id="session_list_two",
            task_id="task_list_two",
        )
    ))

    # Turns from other protocols stay invisible to the A2A list.
    service.execution_store.create_turn_for_run(
        session_id="session_list_two",
        user_request="other protocol request",
        idempotency_key_hash="list-acp-hash",
        request_fingerprint="list-acp-fingerprint",
        protocol_metadata={"protocol": "acp", "external_run_id": "task_other"},
    )
    # A2A turns without an external id cannot be addressed and are skipped.
    service.execution_store.create_turn_for_run(
        session_id="session_list_two",
        user_request="anonymous a2a request",
        idempotency_key_hash="list-anon-hash",
        request_fingerprint="list-anon-fingerprint",
        protocol_metadata={"protocol": "a2a"},
    )

    # Complete both durable turns so durable and live state diverge.
    for session_id, external_id in (
        ("session_list_one", "task_list_one"),
        ("session_list_two", "task_list_two"),
    ):
        mapped_session, turn = service.execution_store.find_turn_by_protocol_id(
            "a2a", external_id
        )
        assert mapped_session == session_id
        service.execution_store.complete_turn(
            session_id, turn["turn_id"], {"answer": "done"}, "synthetic summary"
        )
    # Drop the live run for the second task to force the durable fallback.
    del manager.snapshots[second_snapshot.run_id]
    del first_snapshot

    views = {
        view.id: view for view in asyncio.run(service.list_tasks())
    }

    assert set(views) == {"task_list_one", "task_list_two"}
    # Live snapshot wins over the completed durable turn for the first task.
    assert views["task_list_one"].state is A2ATaskState.PENDING
    # Durable fallback projects the persisted terminal status for the second.
    assert views["task_list_two"].state is A2ATaskState.COMPLETED
