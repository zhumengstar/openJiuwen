# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

import json

from solver_coordination.agent_tools.solver_terminal import SolverTerminalOutcomeProjector


def test_terminal_projector_fails_the_run_for_an_incompatible_package_contract():
    outcome = SolverTerminalOutcomeProjector().project(
        {
            "status": "error",
            "code": "knowledge_package_solver_contract_incompatible",
            "phase": "snapshot",
            "retryable": False,
        },
        tool_name="solve_synthetic_aaaaaaaa",
    )

    assert json.loads(outcome.content) == {
        "code": "knowledge_package_solver_contract_incompatible",
        "phase": "snapshot",
        "retryable": False,
        "status": "error",
    }
    assert outcome.terminal is True
    assert outcome.outcome_class == "failure_terminal"
    assert "final_output" not in outcome.state_updates
    assert outcome.state_updates["terminal_error"] == {
        "error_code": "knowledge_package_solver_contract_incompatible",
        "message": "知识包求解器契约版本不兼容，请升级或重新导入知识包。",
        "tool_name": "solve_synthetic_aaaaaaaa",
    }


def test_terminal_projector_completes_the_run_only_for_authoritative_results():
    outcome = SolverTerminalOutcomeProjector().project(
        {"status": "completed", "authoritative": True, "summary": {"text": "Synthetic plan"}}
    )

    assert outcome.terminal is True
    assert outcome.outcome_class == "authoritative_terminal"
    assert outcome.state_updates["final_output"] == "Synthetic plan"
    assert "terminal_error" not in outcome.state_updates


def test_terminal_projector_returns_missing_input_to_the_model():
    outcome = SolverTerminalOutcomeProjector().project(
        {"status": "awaiting_input", "missing": ["item_count"]}
    )

    assert outcome.terminal is False
    assert outcome.outcome_class == "model_recoverable"
    assert json.loads(outcome.content)["missing"] == ["item_count"]


def test_terminal_projector_fails_a_still_running_job_instead_of_handing_it_to_the_model():
    outcome = SolverTerminalOutcomeProjector().project(
        {"status": "accepted", "job_id": "job-synthetic", "authoritative": False}
    )

    assert outcome.terminal is True
    assert outcome.outcome_class == "failure_terminal"
    assert outcome.state_updates["terminal_error"]["error_code"] == "solver_still_running"
    assert json.loads(outcome.content)["retryable"] is True


def test_only_verified_results_expose_a_public_result_without_internal_fields():
    authoritative = SolverTerminalOutcomeProjector().project(
        {
            "status": "completed",
            "authoritative": True,
            "summary": {"text": "Synthetic plan"},
            "job_id": "job-synthetic",
            "problem_ir": {"internal": "must not leave"},
        }
    )
    failed = SolverTerminalOutcomeProjector().project({"status": "error", "code": "solver_timed_out"})
    recoverable = SolverTerminalOutcomeProjector().project({"status": "awaiting_input", "missing": ["x"]})

    assert authoritative.public_result == {
        "status": "completed",
        "authoritative": True,
        "summary": {"text": "Synthetic plan"},
        "job_id": "job-synthetic",
    }
    assert failed.public_result is None
    assert recoverable.public_result is None


def test_readiness_codes_end_the_run_with_administrator_guidance():
    for code in (
        "solver_binding_not_configured",
        "solver_binding_ambiguous",
        "solver_binding_incompatible",
        "solver_credential_unavailable",
        "solver_contract_invalid",
    ):
        outcome = SolverTerminalOutcomeProjector().error(code=code, phase="select", retryable=False)

        assert outcome.outcome_class == "failure_terminal"
        assert outcome.state_updates["terminal_error"]["error_code"] == code
        assert "错误码" not in outcome.state_updates["terminal_error"]["message"]
        assert json.loads(outcome.content)["retryable"] is False
