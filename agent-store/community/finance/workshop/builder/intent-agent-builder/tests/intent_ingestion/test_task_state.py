from __future__ import annotations

import pytest

from intent_ingestion.models import (
    AcceptanceBaseline,
    InputVersion,
    ReviewRound,
    UserDecision,
)


def test_state_models_round_trip() -> None:
    version = InputVersion(2, "tasks/w/versions/v002/intents.jsonl", 1, "now")
    baseline = AcceptanceBaseline(2, "principles.md", "config.yml", 1, "now")
    round_record = ReviewRound(3, 2, 2, "needs_review", {"findings": []}, "now")
    decision = UserDecision("d1", "f1", "confirm", "确认冲突", 2, 2, "now")

    assert InputVersion.from_dict(version.to_dict()) == version
    assert AcceptanceBaseline.from_dict(baseline.to_dict()) == baseline
    assert ReviewRound.from_dict(round_record.to_dict()) == round_record
    assert UserDecision.from_dict(decision.to_dict()) == decision


@pytest.mark.parametrize(
    ("decision", "finding_id", "note"),
    [
        ("confirm", None, "确认"),
        ("reject", None, "否定"),
        ("unknown", "f1", "说明"),
        ("note", None, " "),
    ],
)
def test_invalid_user_decision_is_rejected(
    decision: str,
    finding_id: str | None,
    note: str,
) -> None:
    with pytest.raises(ValueError):
        UserDecision("d1", finding_id, decision, note, 1, 1, "now")
