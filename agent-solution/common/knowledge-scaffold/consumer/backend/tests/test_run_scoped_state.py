# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Regression tests for releasing the process-global state keyed by a run."""

from __future__ import annotations

import asyncio

import pytest
from agent.runtime.contracts import (
    PublicEventDraft,
    RunScope,
    RunStatus,
    RuntimeInvocationContext,
    RuntimeResult,
)
from agent.runtime.manager import AsyncRunManager
from agent.runtime.run_scoped_state import release_run_scoped_state
from agent.runtime.store import utc_now_iso
from integration.observability import identity as identity_module
from llm import LLMRouter
from llm.router import configure_llm_router, get_llm_router, reset_llm_router_for_tests
from utils import streaming as streaming_module
from internal_access import internal


@pytest.fixture
def configured_router():
    """Install a process router so cancellation events can be registered."""
    configure_llm_router(LLMRouter())
    try:
        yield get_llm_router()
    finally:
        reset_llm_router_for_tests()


def _tracked_registries(router, run_id: str) -> tuple[bool, bool, bool]:
    return (
        run_id in internal(identity_module).identities,
        run_id in internal(router).cancel_events,
        run_id in internal(streaming_module).run_sequences,
    )


def _seed_run_registries(router, run_id: str) -> None:
    """Touch every registry the way a live run does on its first event."""
    streaming_module.build_agent_event(
        run_id=run_id,
        turn_id=1,
        event_type="turn.started",
        session_id="session_leak",
    )
    router.get_cancel_event(run_id)
    assert _tracked_registries(router, run_id) == (True, True, True)


def test_release_run_scoped_state_drops_every_registry(configured_router):
    router = configured_router
    _seed_run_registries(router, "run_release_all")

    release_run_scoped_state("run_release_all")

    assert _tracked_registries(router, "run_release_all") == (False, False, False)


def test_release_run_scoped_state_ignores_blank_run_id(configured_router):
    _seed_run_registries(configured_router, "run_release_blank")

    release_run_scoped_state("")
    release_run_scoped_state("   ")

    assert _tracked_registries(configured_router, "run_release_blank") == (True, True, True)


def test_release_run_scoped_state_continues_after_a_failing_step(configured_router, monkeypatch):
    """One broken registry must not strand the remaining ones."""
    router = configured_router
    _seed_run_registries(router, "run_release_partial")

    def explode(run_id: str) -> None:
        raise RuntimeError("synthetic registry failure")

    monkeypatch.setattr("integration.observability.clear_runtime_trace_identity", explode)

    release_run_scoped_state("run_release_partial")

    assert _tracked_registries(router, "run_release_partial") == (True, False, False)


def test_release_run_scoped_state_without_configured_router():
    """Run teardown must not depend on the LLM router having been configured."""
    reset_llm_router_for_tests()
    run_id = "run_release_no_router"
    streaming_module.build_agent_event(run_id=run_id, turn_id=1, event_type="turn.started")

    release_run_scoped_state(run_id)

    assert run_id not in internal(identity_module).identities
    assert run_id not in internal(streaming_module).run_sequences


class _BlockingRuntime:
    """Hold a run open until the test has seeded the run-scoped registries."""

    def __init__(self) -> None:
        self.started = asyncio.Event()
        self.released = asyncio.Event()

    async def execute(self, context, sink):
        self.started.set()
        await self.released.wait()
        await sink.emit(
            PublicEventDraft(
                schema_version="1.0",
                run_id=context.run_id,
                session_id=context.session_id,
                turn_id=context.turn_id,
                event_type="turn.finished",
                status="completed",
                source={"node": "synthetic", "component": "test"},
                payload={"status": "completed", "final_output": "synthetic answer"},
                created_at=utc_now_iso(),
            )
        )
        return RuntimeResult(status="completed", content="synthetic answer")

    async def cancel(self, run_id, reason):
        del reason
        self.released.set()
        return True


def test_terminal_run_releases_its_registries(configured_router):
    """The task done-callback must reach every run-scoped registry."""
    router = configured_router
    run_id = "run_manager_release"
    context = RuntimeInvocationContext(
        run_id=run_id,
        session_id="session_leak",
        turn_id=1,
        workspace_id="workspace_leak",
        username="operator_leak",
        query="synthetic question",
    )
    scope = RunScope("operator_leak", "workspace_leak", ("agent:run", "agent:read"))

    async def run_test():
        runtime = _BlockingRuntime()
        manager = AsyncRunManager(runtime)
        await manager.create_run(context, scope)
        await asyncio.wait_for(runtime.started.wait(), timeout=5.0)

        _seed_run_registries(router, run_id)
        runtime.released.set()

        async def wait_for_release():
            while manager.tracked_run_count or any(_tracked_registries(router, run_id)):
                await asyncio.sleep(0.005)

        await asyncio.wait_for(wait_for_release(), timeout=5.0)
        snapshot = await manager.get_run(run_id, scope)
        assert snapshot is not None and snapshot.status == RunStatus.COMPLETED

    asyncio.run(run_test())
