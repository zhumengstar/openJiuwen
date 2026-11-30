"""Reason codes and rule checking for FEAT-003."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

REASON_RULE_INTENT_MISS = "rule_intent_miss"
REASON_MODEL_MISMATCH = "model_intent_mismatch"
REASON_MODEL_INCOMPLETE = "model_incomplete"

STAGE_RULE = "rule"
STAGE_MODEL = "model"


@dataclass
class SampleRecord:
    row_id: str
    query: str
    context: str
    intentlist: list[str]
    raw: dict[str, Any]


def rule_check(sample: SampleRecord, catalog_names: set[str]) -> tuple[bool, str | None]:
    """Return (passed, reason_code)."""
    if not sample.intentlist:
        return False, REASON_RULE_INTENT_MISS
    for name in sample.intentlist:
        if name not in catalog_names:
            return False, REASON_RULE_INTENT_MISS
    return True, None
