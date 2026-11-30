"""Intent aggregation, bounded confidence, and final vector routing decisions."""

from __future__ import annotations

import math
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from typing import Any

from intent_agent.catalog import IntentCatalog
from intent_agent.contracts import (
    IntentMode,
    IntentReason,
    IntentResult,
    IntentRoute,
    StandardIntent,
)

from .contracts import SampleCandidate, VectorConfigurationError


def _positive_int(value: object, field: str) -> int:
    is_boolean = isinstance(value, bool)
    is_integer = isinstance(value, int)
    is_positive = is_integer and value >= 1
    if not all((not is_boolean, is_integer, is_positive)):
        raise VectorConfigurationError(f"{field} must be a positive integer")
    return value


def _unit(value: object, field: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise VectorConfigurationError(f"{field} must be between 0 and 1")
    number = float(value)
    if not math.isfinite(number) or not 0.0 <= number <= 1.0:
        raise VectorConfigurationError(f"{field} must be between 0 and 1")
    return number


def _section(value: Mapping[str, Any], name: str) -> Mapping[str, Any]:
    section = value.get(name, {})
    if not isinstance(section, Mapping):
        raise VectorConfigurationError(f"{name} must be an object")
    return section


@dataclass(frozen=True, slots=True)
class VectorDecisionConfig:
    evidence_limit_per_intent: int = 3
    gate_threshold: float | None = None
    margin_threshold: float = 0.0
    loop_candidate_limit: int = 3

    @classmethod
    def from_mapping(cls, value: Mapping[str, Any]) -> VectorDecisionConfig:
        aggregation = _section(value, "aggregation")
        confidence = _section(value, "confidence")
        loop = _section(value, "loop")
        raw_gate = confidence.get("gate_threshold")
        return cls(
            evidence_limit_per_intent=_positive_int(
                aggregation.get("evidence_limit_per_intent", 3),
                "aggregation.evidence_limit_per_intent",
            ),
            gate_threshold=(None if raw_gate is None else _unit(raw_gate, "confidence.gate_threshold")),
            margin_threshold=_unit(
                confidence.get("margin_threshold", 0.0),
                "confidence.margin_threshold",
            ),
            loop_candidate_limit=_positive_int(loop.get("candidate_limit", 3), "loop.candidate_limit"),
        )


@dataclass(frozen=True, slots=True)
class IntentCandidate:
    intent: StandardIntent
    score: float
    confidence: float
    evidence: tuple[SampleCandidate, ...]
    rank: int

    def __post_init__(self) -> None:
        if not math.isfinite(self.score):
            raise ValueError("score must be finite")
        if not 0.0 <= self.confidence <= 1.0:
            raise ValueError("confidence must be between 0 and 1")
        if not self.evidence or self.rank < 1:
            raise ValueError("evidence must be non-empty and rank must be positive")


def _normalized_scores(candidates: tuple[SampleCandidate, ...]) -> dict[str, float]:
    def logistic(score: float) -> float:
        if score >= 0:
            return 1.0 / (1.0 + math.exp(-score))
        exponent = math.exp(score)
        return exponent / (1.0 + exponent)

    return {item.sample_id: logistic(float(item.score)) for item in candidates}


class VectorIntentDecisionEngine:
    """Count-neutral aggregation followed by deterministic mode decisions."""

    @staticmethod
    def aggregate(
        candidates: Iterable[SampleCandidate],
        catalog: IntentCatalog,
        allowed_intents: Iterable[str],
        config: VectorDecisionConfig,
    ) -> tuple[IntentCandidate, ...]:
        allowed = set(allowed_intents)
        best_samples: dict[str, SampleCandidate] = {}
        for item in candidates:
            if item.intent_name not in catalog or item.intent_name not in allowed:
                continue
            current = best_samples.get(item.sample_id)
            if current is None or item.score > current.score:
                best_samples[item.sample_id] = item
        samples = tuple(best_samples.values())
        if not samples:
            return ()

        normalized = _normalized_scores(samples)
        grouped: dict[str, list[SampleCandidate]] = {}
        for item in samples:
            grouped.setdefault(item.intent_name, []).append(item)

        unranked: list[tuple[StandardIntent, float, float, tuple[SampleCandidate, ...]]] = []
        for intent_name, evidence in grouped.items():
            ordered = tuple(
                sorted(evidence, key=lambda item: (-item.score, item.sample_id))[: config.evidence_limit_per_intent]
            )
            unranked.append(
                (
                    catalog[intent_name],
                    float(ordered[0].score),
                    max(normalized[item.sample_id] for item in ordered),
                    ordered,
                )
            )
        unranked.sort(key=lambda item: (-item[2], item[0].intent_name))
        return tuple(
            IntentCandidate(
                intent=intent,
                score=score,
                confidence=confidence,
                evidence=evidence,
                rank=index,
            )
            for index, (intent, score, confidence, evidence) in enumerate(unranked, start=1)
        )

    @staticmethod
    def decide(
        mode: IntentMode,
        candidates: tuple[IntentCandidate, ...],
        config: VectorDecisionConfig,
    ) -> IntentResult:
        if not candidates:
            return IntentResult(
                route=IntentRoute.NO_MATCH,
                reason=IntentReason.NO_VALID_CANDIDATE,
            )

        top = candidates[0]
        margin = top.confidence - candidates[1].confidence if len(candidates) > 1 else 1.0
        limited = tuple(item.intent for item in candidates[: config.loop_candidate_limit])

        if mode is IntentMode.LOOP:
            return IntentResult(
                route=IntentRoute.LOOP,
                intents=limited,
                confidence=top.confidence,
                reason=IntentReason.LOOP_MODE_REQUESTED,
            )

        confidence_ok = config.gate_threshold is None or top.confidence >= config.gate_threshold
        margin_ok = margin >= config.margin_threshold
        if mode is IntentMode.GATE:
            if confidence_ok and margin_ok:
                return IntentResult(
                    route=IntentRoute.GATE,
                    intents=(top.intent,),
                    confidence=top.confidence,
                )
            return IntentResult(
                route=IntentRoute.NO_MATCH,
                reason=IntentReason.BELOW_GATE_THRESHOLD,
            )

        if not confidence_ok:
            return IntentResult(
                route=IntentRoute.LOOP,
                intents=limited,
                confidence=top.confidence,
                reason=IntentReason.LOW_CONFIDENCE,
            )
        if not margin_ok:
            return IntentResult(
                route=IntentRoute.LOOP,
                intents=limited,
                confidence=top.confidence,
                reason=IntentReason.LOW_MARGIN,
            )
        return IntentResult(
            route=IntentRoute.GATE,
            intents=(top.intent,),
            confidence=top.confidence,
        )
