# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

from copy import deepcopy
import json

import pytest
from solver_coordination.candidate_results import (
    CandidateResultsArtifact,
    build_candidate_results,
)
from solver_coordination.canonical import canonical_json_bytes, sha256_digest
from solver_coordination.contracts import (
    NormalizedInput,
    ProblemIR,
    SolverContractError,
    SolverResult,
    VerificationResult,
)

ITEM_IDS = tuple("ITEM_SYNTHETIC_{:04d}".format(index) for index in range(1, 10))
# Synthetic batch IDs whose sorted order (BATCH_1, BATCH_10, BATCH_11, BATCH_2, ...)
# differs from batch order; canonical JSON persistence sorts mapping keys.
NON_SORTING_ITEM_IDS = tuple("BATCH_{}".format(index) for index in range(1, 12))


def _candidate(candidate_id, assignment, rank, item_ids=ITEM_IDS):
    return {
        "candidate_id": candidate_id,
        "eligible": True,
        "assignment": dict(zip(item_ids, assignment)),
        "metrics": {
            "primary_score": 900 if candidate_id == "OPTION_0_TO_OPTION_1_K0004" else 100,
            "transition_count": int(len(set(assignment)) > 1),
            "safety_margin": 100,
            "candidate_rank": rank,
            "total_load": 9,
        },
    }


def _candidates(item_ids=ITEM_IDS):
    count = len(item_ids)
    candidates = [_candidate("ALL_0", ["OPTION_0"] * count, 0, item_ids)]
    candidates.append(_candidate("ALL_1", ["OPTION_1"] * count, 1, item_ids))
    for switch in range(1, count):
        candidates.append(
            _candidate(
                "OPTION_0_TO_OPTION_1_K{:04d}".format(switch),
                ["OPTION_0"] * switch + ["OPTION_1"] * (count - switch),
                len(candidates),
                item_ids,
            )
        )
    for switch in range(1, count):
        candidates.append(
            _candidate(
                "OPTION_1_TO_OPTION_0_K{:04d}".format(switch),
                ["OPTION_1"] * switch + ["OPTION_0"] * (count - switch),
                len(candidates),
                item_ids,
            )
        )
    return candidates


def _normalized_input(item_ids=ITEM_IDS):
    items = []
    for item_order, item_id in enumerate(item_ids, start=1):
        items.append({"item_order": item_order, "item_id": item_id})
    return NormalizedInput(operation_key="solve_synthetic_route", values={"items": items})


def _problem(item_ids=ITEM_IDS):
    candidates = _candidates(item_ids)
    return ProblemIR(
        problem_id="sha256:" + "1" * 64,
        problem_family="candidate_selection.v1",
        decision_space={"variables": ["selected_candidate"]},
        parameters={
            "candidate_selection": {
                "profile_id": "ordered_binary_route.v1",
                "candidate_count": len(candidates),
                "candidate_evaluation_digest": sha256_digest(candidates),
                "candidates": candidates,
            }
        },
        constraints=({"kind": "select_exactly_one_candidate"},),
        objectives=(
            {"metric": "primary_score", "sense": "maximize"},
            {"metric": "transition_count", "sense": "minimize"},
            {"metric": "safety_margin", "sense": "maximize"},
            {"metric": "candidate_rank", "sense": "minimize"},
        ),
        limits={"max_candidates": 128, "max_verification_candidates": 128},
    )


def _capability():
    return {
        "decision_model": {
            "profile_id": "ordered_binary_route.v1",
            "display_mapping": {
                "OPTION_0": "ROUTE_SYNTHETIC_A",
                "OPTION_1": "ROUTE_SYNTHETIC_B",
            },
        }
    }


def _solver_result(item_ids=ITEM_IDS):
    assignment = {
        "candidate_id": "OPTION_0_TO_OPTION_1_K0004",
        **{item_id: ("OPTION_0" if index <= 4 else "OPTION_1") for index, item_id in enumerate(item_ids, start=1)},
    }
    return SolverResult(
        problem_id=_problem(item_ids).problem_id,
        status="optimal",
        assignment=assignment,
        objective_values={
            "primary_score": 900,
            "transition_count": 1,
            "safety_margin": 100,
            "candidate_rank": 5,
        },
        diagnostics=(),
        engine={"name": "ortools-cp-sat", "version": "synthetic"},
    )


def _verification(*, status="verified", candidate_digest=None, item_ids=ITEM_IDS):
    return VerificationResult(
        problem_id=_problem(item_ids).problem_id,
        status=status,
        feasibility="feasible",
        optimality="proven_optimal",
        proof_kind="verifier_exhaustive_check",
        evidence=(
            {
                "kind": "verifier_exhaustive_check",
                "candidate_count": 2 * len(item_ids),
                "eligible_count": 2 * len(item_ids),
                "candidate_digest": candidate_digest
                or _problem(item_ids).parameters["candidate_selection"]["candidate_evaluation_digest"],
                "selected_candidate_id": "OPTION_0_TO_OPTION_1_K0004",
            },
        ),
    )


def _artifact():
    return build_candidate_results(
        problem=_problem(),
        capability=_capability(),
        normalized_input=_normalized_input(),
        solver_result=_solver_result(),
        verification=_verification(),
    )


def test_candidate_results_are_complete_business_ordered_and_select_combination_10():
    artifact = _artifact()
    payload = artifact.to_dict()

    assert payload["schema_version"] == "solver.candidate-results.v1"
    assert payload["candidate_count"] == 18
    assert payload["candidate_source_kind"] == "problem_ir.candidate_selection"
    assert (
        payload["candidate_source_digest"]
        == _problem().parameters["candidate_selection"]["candidate_evaluation_digest"]
    )
    assert payload["option_labels"] == {
        "OPTION_0": "ROUTE_SYNTHETIC_A",
        "OPTION_1": "ROUTE_SYNTHETIC_B",
    }
    assert [row["combination_no"] for row in payload["candidates"]] == list(range(1, 19))
    winner = next(row for row in payload["candidates"] if row["selected"])
    assert winner["combination_no"] == 10
    assert winner["candidate_id"] == "OPTION_0_TO_OPTION_1_K0004"
    assert winner["assignment"] == ["OPTION_0"] * 4 + ["OPTION_1"] * 5
    assert winner["metrics"]["candidate_rank"] == 5


def test_candidate_results_round_trip_revalidates_the_complete_payload():
    artifact = _artifact()

    restored = CandidateResultsArtifact.from_dict(artifact.to_dict())

    assert restored == artifact
    assert restored.digest == artifact.digest


@pytest.mark.parametrize(
    "mutate",
    [
        lambda payload: payload.update(candidate_count=17),
        lambda payload: payload["candidates"][0].update(combination_no=2),
        lambda payload: payload["candidates"][9].update(selected=False),
        lambda payload: payload.update(selected_candidate_id="UNKNOWN_CANDIDATE"),
        lambda payload: payload.update(candidate_source_digest="sha256:" + "2" * 64),
    ],
)
def test_candidate_results_reject_tampered_content(mutate):
    payload = deepcopy(_artifact().to_dict())
    mutate(payload)

    with pytest.raises(SolverContractError):
        CandidateResultsArtifact.from_dict(payload)


def _domain_problem(*, metric_scale=100, profile_id="refinery_route.v1"):
    problem = _problem()
    parameters = dict(problem.parameters)
    parameters["domain_evaluation"] = {
        "profile_id": profile_id,
        "metric_scale": metric_scale,
    }
    return ProblemIR(
        problem_id=problem.problem_id,
        problem_family=problem.problem_family,
        decision_space=problem.decision_space,
        parameters=parameters,
        constraints=problem.constraints,
        objectives=problem.objectives,
        limits=problem.limits,
    )


def test_candidate_results_describe_domain_metrics_with_their_scale_and_unit():
    payload = build_candidate_results(
        problem=_domain_problem(),
        capability=_capability(),
        normalized_input=_normalized_input(),
        solver_result=_solver_result(),
        verification=_verification(),
    ).to_dict()

    assert payload["metric_display"] == [
        {
            "key": "primary_score",
            "label": "利润",
            "unit": "元",
            "scale": 100,
            "sense": "maximize",
        },
        {
            "key": "safety_margin",
            "label": "最小余量",
            "unit": "%",
            "scale": 100,
            "sense": "maximize",
        },
    ]
    restored = CandidateResultsArtifact.from_dict(payload)
    assert restored.digest == sha256_digest(payload)


def test_candidate_results_omit_metric_display_outside_the_domain_profile():
    payload = build_candidate_results(
        problem=_domain_problem(profile_id="other_profile.v1"),
        capability=_capability(),
        normalized_input=_normalized_input(),
        solver_result=_solver_result(),
        verification=_verification(),
    ).to_dict()

    # Legacy artifacts were persisted without the field; they must keep loading and
    # must keep reproducing the digest that was stored alongside them.
    assert "metric_display" not in payload
    assert CandidateResultsArtifact.from_dict(payload).digest == sha256_digest(payload)


@pytest.mark.parametrize(
    "mutate",
    [
        lambda payload: payload["metric_display"][0].update(scale=0),
        lambda payload: payload["metric_display"][0].update(sense="unknown"),
        lambda payload: payload["metric_display"][0].update(label=" "),
        lambda payload: payload["metric_display"][0].update(key="absent_metric"),
        lambda payload: payload["metric_display"][0].pop("unit"),
        lambda payload: payload["metric_display"].append(
            dict(payload["metric_display"][0])
        ),
    ],
)
def test_candidate_results_reject_tampered_metric_display(mutate):
    payload = deepcopy(
        build_candidate_results(
            problem=_domain_problem(),
            capability=_capability(),
            normalized_input=_normalized_input(),
            solver_result=_solver_result(),
            verification=_verification(),
        ).to_dict()
    )
    mutate(payload)

    with pytest.raises(SolverContractError):
        CandidateResultsArtifact.from_dict(payload)


def test_candidate_results_reject_an_invalid_domain_metric_scale():
    with pytest.raises(SolverContractError, match="scale"):
        build_candidate_results(
            problem=_domain_problem(metric_scale=0),
            capability=_capability(),
            normalized_input=_normalized_input(),
            solver_result=_solver_result(),
            verification=_verification(),
        )


def test_candidate_results_reject_unverified_or_digest_divergent_evidence():
    with pytest.raises(SolverContractError, match="verified"):
        build_candidate_results(
            problem=_problem(),
            capability=_capability(),
            normalized_input=_normalized_input(),
            solver_result=_solver_result(),
            verification=_verification(status="rejected"),
        )

    with pytest.raises(SolverContractError, match="digest"):
        build_candidate_results(
            problem=_problem(),
            capability=_capability(),
            normalized_input=_normalized_input(),
            solver_result=_solver_result(),
            verification=_verification(candidate_digest="sha256:" + "3" * 64),
        )


def _non_sorting_artifact(problem):
    return build_candidate_results(
        problem=problem,
        capability=_capability(),
        normalized_input=_normalized_input(NON_SORTING_ITEM_IDS),
        solver_result=_solver_result(NON_SORTING_ITEM_IDS),
        verification=_verification(item_ids=NON_SORTING_ITEM_IDS),
    )


def _persisted_problem(problem):
    """Reload ProblemIR the way the artifact store does: canonical JSON, sorted keys."""

    return ProblemIR(**json.loads(canonical_json_bytes(problem.to_dict())))


def _expected_sequence(candidate_id, count):
    if candidate_id == "ALL_0":
        return ["OPTION_0"] * count
    if candidate_id == "ALL_1":
        return ["OPTION_1"] * count
    first, remainder = candidate_id.split("_TO_")
    second, switch_text = remainder.rsplit("_K", 1)
    switch = int(switch_text)
    return [first] * switch + [second] * (count - switch)


def test_candidate_results_follow_input_batch_order_for_persisted_problems():
    problem = _problem(NON_SORTING_ITEM_IDS)
    persisted = _persisted_problem(problem)
    persisted_candidate = persisted.parameters["candidate_selection"]["candidates"][0]
    assert tuple(persisted_candidate["assignment"]) != NON_SORTING_ITEM_IDS

    in_memory_artifact = _non_sorting_artifact(problem)
    persisted_artifact = _non_sorting_artifact(persisted)

    assert persisted_artifact == in_memory_artifact
    assert persisted_artifact.digest == in_memory_artifact.digest
    payload = persisted_artifact.to_dict()
    assert payload["item_ids"] == list(NON_SORTING_ITEM_IDS)
    for row in payload["candidates"]:
        assert row["assignment"] == _expected_sequence(row["candidate_id"], 11)
    winner = next(row for row in payload["candidates"] if row["selected"])
    assert winner["candidate_id"] == "OPTION_0_TO_OPTION_1_K0004"
    assert winner["assignment"] == ["OPTION_0"] * 4 + ["OPTION_1"] * 7
    assert CandidateResultsArtifact.from_dict(payload).digest == persisted_artifact.digest


@pytest.mark.parametrize(
    "item_ids",
    [
        NON_SORTING_ITEM_IDS[:-1],
        NON_SORTING_ITEM_IDS + ("BATCH_UNKNOWN",),
        NON_SORTING_ITEM_IDS[:-1] + ("BATCH_UNKNOWN",),
    ],
)
def test_candidate_results_reject_input_items_that_do_not_match_candidates(item_ids):
    with pytest.raises(SolverContractError, match="candidate assignment is invalid"):
        build_candidate_results(
            problem=_persisted_problem(_problem(NON_SORTING_ITEM_IDS)),
            capability=_capability(),
            normalized_input=_normalized_input(item_ids),
            solver_result=_solver_result(NON_SORTING_ITEM_IDS),
            verification=_verification(item_ids=NON_SORTING_ITEM_IDS),
        )


def test_candidate_results_reject_a_persisted_candidate_with_a_changed_option():
    payload = json.loads(canonical_json_bytes(_problem(NON_SORTING_ITEM_IDS).to_dict()))
    candidate = payload["parameters"]["candidate_selection"]["candidates"][3]
    candidate["assignment"]["BATCH_10"] = "OPTION_0"

    with pytest.raises(SolverContractError, match="digest"):
        _non_sorting_artifact(ProblemIR(**payload))
