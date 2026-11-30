# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""The service keeps a turn's verified answer when it withholds the rest."""

from __future__ import annotations

import asyncio

import agent.runtime.service as service_module
from agent.runtime.contracts import RuntimeInvocationContext, RuntimeResult
from agent.runtime.events import PublicEventDraft
from agent.runtime.service import AsyncExecutionService
from internal_access import internal

_PINNED = "Verified plan:  \nitem 1 -> option A"


class _FailedCheckRecorder:
    reference = None

    @staticmethod
    def target_succeeded():
        return True

    @staticmethod
    def has_failed_script_attempts():
        return True

    @staticmethod
    def has_pending_execution():
        return False

    @staticmethod
    def failure_summary():
        return [{"operation_key": "check_plan", "state": "failed", "named": True, "issues": []}]


def _context():
    return RuntimeInvocationContext(
        run_id="run-pinned-finalize",
        session_id="session-pinned-finalize",
        turn_id=1,
        workspace_id="workspace-synthetic",
        username="operator-synthetic",
        query="solve the plan and check it",
        argument_continuation=_FailedCheckRecorder(),
    )


def _finalize(result):
    return asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(_context(), result))


def test_failed_check_after_a_verified_answer_keeps_that_answer():
    result = _finalize(
        RuntimeResult(
            status="completed",
            content=_PINNED + "\n\nLoads are all within limits.",
            authoritative_content=_PINNED,
        )
    )

    assert result.status == "completed"
    assert result.error is None
    assert result.incomplete_reason == "authoritative_result_only"
    assert result.content.startswith(_PINNED + "\n\n---\n")
    assert "「check_plan」" in result.content
    # The model's unbacked check text is still withheld.
    assert "within limits" not in result.content


def test_failed_check_without_a_verified_answer_still_fails_the_turn():
    result = _finalize(RuntimeResult(status="completed", content="Loads are all within limits."))

    assert result.status == "failed"
    assert result.error.error_code == "SCRIPT_EXECUTION_INCOMPLETE"


def test_unchanged_status_terminal_event_carries_the_new_reason():
    draft = PublicEventDraft(
        run_id="run-pinned-finalize",
        session_id="session-pinned-finalize",
        turn_id=1,
        event_type="turn.finished",
        status="completed",
        source={"node": "consumer", "component": "agent"},
        payload={"status": "completed", "content": "original"},
    )
    result = RuntimeResult(status="completed", content="rewritten", incomplete_reason="authoritative_result_only")

    updated = internal(service_module).with_final_content(draft, result)

    assert updated.payload["content"] == "rewritten"
    assert updated.payload["incomplete_reason"] == "authoritative_result_only"
    assert internal(service_module).with_final_content(draft, RuntimeResult(status="completed")) is draft
