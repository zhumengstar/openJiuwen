from __future__ import annotations

import pytest
from intent_agent import (
    IntentCatalog,
    IntentMode,
    IntentReason,
    IntentRoute,
)
from intent_agent.routers.vector_similarity.implementation import SampleCandidate
from intent_agent.routers.vector_similarity.implementation.decision import (
    VectorDecisionConfig,
    VectorIntentDecisionEngine,
)


def _catalog() -> IntentCatalog:
    return IntentCatalog.from_lines(
        [
            '{"intent_name":"a","intent_description":"A"}',
            '{"intent_name":"b","intent_description":"B"}',
        ]
    )


def _sample(sample_id: str, intent: str, score: float) -> SampleCandidate:
    return SampleCandidate(sample_id, intent, sample_id, score, "semantic")


def test_aggregation_is_count_neutral_bounded_and_scope_filtered() -> None:
    engine = VectorIntentDecisionEngine()
    candidates = engine.aggregate(
        [
            _sample("a1", "a", 0.8),
            _sample("a2", "a", 0.7),
            _sample("a3", "a", 0.6),
            _sample("b1", "b", 0.9),
            _sample("outside", "outside", 1.0),
        ],
        _catalog(),
        {"a", "b"},
        VectorDecisionConfig(evidence_limit_per_intent=2),
    )
    assert [item.intent.intent_name for item in candidates] == ["b", "a"]
    assert candidates[0].confidence > candidates[1].confidence
    assert len(candidates[1].evidence) == 2
    assert all(0 <= item.confidence <= 1 for item in candidates)


def test_equal_scores_use_stable_intent_tie_break() -> None:
    candidates = VectorIntentDecisionEngine().aggregate(
        [_sample("b1", "b", 0.5), _sample("a1", "a", 0.5)],
        _catalog(),
        {"a", "b"},
        VectorDecisionConfig(),
    )
    assert [item.intent.intent_name for item in candidates] == ["a", "b"]


@pytest.mark.parametrize("mode", list(IntentMode))
def test_empty_candidates_are_no_match(mode: IntentMode) -> None:
    result = VectorIntentDecisionEngine().decide(mode, (), VectorDecisionConfig())
    assert result.route is IntentRoute.NO_MATCH
    assert result.reason is IntentReason.NO_VALID_CANDIDATE


def test_gate_without_threshold_returns_top1_and_threshold_failure_is_no_match() -> None:
    engine = VectorIntentDecisionEngine()
    candidates = engine.aggregate(
        [_sample("a1", "a", 0.4)],
        _catalog(),
        {"a", "b"},
        VectorDecisionConfig(),
    )
    assert engine.decide(IntentMode.GATE, candidates, VectorDecisionConfig()).route is IntentRoute.GATE
    failed = engine.decide(
        IntentMode.GATE,
        candidates,
        VectorDecisionConfig(gate_threshold=0.8),
    )
    assert failed.route is IntentRoute.NO_MATCH
    assert failed.reason is IntentReason.BELOW_GATE_THRESHOLD


def test_loop_is_bounded_and_stable() -> None:
    engine = VectorIntentDecisionEngine()
    candidates = engine.aggregate(
        [_sample("a1", "a", 0.8), _sample("b1", "b", 0.7)],
        _catalog(),
        {"a", "b"},
        VectorDecisionConfig(),
    )
    result = engine.decide(IntentMode.LOOP, candidates, VectorDecisionConfig(loop_candidate_limit=1))
    assert result.route is IntentRoute.LOOP
    assert len(result.intents) == 1
    assert result.reason is IntentReason.LOOP_MODE_REQUESTED


def test_gate_loop_reason_priority_is_confidence_then_margin() -> None:
    engine = VectorIntentDecisionEngine()
    candidates = engine.aggregate(
        [_sample("a1", "a", 0.6), _sample("b1", "b", 0.59)],
        _catalog(),
        {"a", "b"},
        VectorDecisionConfig(),
    )
    low_confidence = engine.decide(
        IntentMode.GATE_LOOP,
        candidates,
        VectorDecisionConfig(gate_threshold=1.0, margin_threshold=0.5),
    )
    assert low_confidence.reason is IntentReason.LOW_CONFIDENCE

    low_margin = engine.decide(
        IntentMode.GATE_LOOP,
        candidates,
        VectorDecisionConfig(gate_threshold=0.0, margin_threshold=0.5),
    )
    assert low_margin.reason is IntentReason.LOW_MARGIN


@pytest.mark.parametrize(
    "value",
    [
        {"aggregation": {"evidence_limit_per_intent": 0}},
        {"confidence": {"gate_threshold": 1.1}},
        {"confidence": {"margin_threshold": -0.1}},
        {"loop": {"candidate_limit": 0}},
    ],
)
def test_invalid_decision_config_is_rejected(value) -> None:
    with pytest.raises(ValueError):
        VectorDecisionConfig.from_mapping(value)
