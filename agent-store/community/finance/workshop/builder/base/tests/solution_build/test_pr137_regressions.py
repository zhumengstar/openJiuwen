"""Cancellation truth and event identity across failed/restarted attempts."""

import pytest

from finance_builder_base.contracts import ErrorDetail
from finance_builder_base.solution_build import (
    BuildFailure, CancellationToken, FailureCategory, InMemoryCheckpointStore,
    ResponsibilityBoundary, SolutionBuildCoordinator, StageExecutionResult,
    SolutionBuildStatus, StageStatus, standard_build_plan,
)
from test_coordinator import _definition, _passed, _runners


def failure(stage_id, status=StageStatus.FAILED):
    return StageExecutionResult(
        status=status,
        summary="backend unavailable",
        failure=BuildFailure(
            category=FailureCategory.BACKEND,
            stage_id=stage_id,
            responsibility=ResponsibilityBoundary.BACKEND,
            error=ErrorDetail(code="test.backend_failed", message="backend unavailable"),
            next_action="retry stage",
        ),
    )


@pytest.mark.parametrize("outcome", ["failed", "blocked", "exception"])
def test_stage_failure_takes_precedence_over_simultaneous_cancel(outcome):
    plan = standard_build_plan()
    token = CancellationToken()
    runners = _runners(plan)
    first = plan.stages[0].stage_id
    observed = []

    class CancellingFailure:
        supports_replay = True

        @staticmethod
        def run(context):
            token.cancel()
            if outcome == "exception":
                raise RuntimeError("cancel coincides with backend failure")
            if outcome == "blocked":
                return failure(first, StageStatus.BLOCKED)
            return failure(first)

    runners[first] = CancellingFailure()
    result = SolutionBuildCoordinator(runners, InMemoryCheckpointStore(), observed.append).run(
        _definition(), plan, cancellation=token
    )
    expected = SolutionBuildStatus.BLOCKED if outcome == "blocked" else SolutionBuildStatus.FAILED
    assert result.status is expected
    assert result.report.stages[-1].status.value == expected.value
    assert observed[-1].task_status is expected
    assert any(event.event_type.value == "cancel-requested" for event in observed)
    assert runners[plan.stages[1].stage_id].calls == 0


@pytest.mark.parametrize("failure_index", [0, 1])
def test_repeated_resume_never_reuses_an_observed_event_id(failure_index):
    plan = standard_build_plan()
    store = InMemoryCheckpointStore()
    runners = _runners(plan)
    failed = plan.stages[failure_index].stage_id
    runners[failed].result = failure(failed)
    observed = []
    first = SolutionBuildCoordinator(runners, store, observed.append).run(_definition(), plan)
    assert first.status is SolutionBuildStatus.FAILED
    second = SolutionBuildCoordinator(runners, store, observed.append).run(
        _definition(), plan, resume=True
    )
    assert second.status is SolutionBuildStatus.FAILED
    runners[failed].result = _passed()
    resumed = SolutionBuildCoordinator(runners, store, observed.append).run(
        _definition(), plan, resume=True
    )
    assert resumed.status is SolutionBuildStatus.COMPLETED
    ids = [event.event_id for event in observed]
    assert len(set(ids)) == len(ids)
    if failure_index:
        assert runners[plan.stages[0].stage_id].calls == 1
    assert [event.sequence for event in resumed.events] == list(range(1, len(resumed.events) + 1))


def test_observer_interruption_does_not_reuse_an_emitted_id():
    plan = standard_build_plan()
    store = InMemoryCheckpointStore()
    observed = []

    def interrupt(event):
        observed.append(event)
        raise RuntimeError("observer disconnected after receiving event")

    with pytest.raises(RuntimeError, match="observer disconnected"):
        SolutionBuildCoordinator(_runners(plan), store, interrupt).run(_definition(), plan)
    result = SolutionBuildCoordinator(_runners(plan), store, observed.append).run(
        _definition(), plan, resume=True
    )
    assert result.status is SolutionBuildStatus.COMPLETED
    assert len({event.event_id for event in observed}) == len(observed)
