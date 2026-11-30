"""FEAT-002 T001：意图体系配置与态势构建回归。

覆盖 VER-201（态势字段）、VER-203（多意图优先级裁决与并列澄清）、
VER-207（零命中 unmatched 与计数）。
"""

from __future__ import annotations

import pytest

from conftest import SAMPLE_DIR
from dialogue_management_builder.intent_system import (
    IntentSystem, IntentSystemConfig, load_intent_system,
)
from dialogue_management_builder.situation import build_situation

INTENTS_PATH = SAMPLE_DIR / "intents.json"


def engine() -> IntentSystem:
    return load_intent_system(INTENTS_PATH)


class TestIntentConfig:
    @staticmethod
    def test_loads_with_priorities():
        config = IntentSystemConfig.model_validate(
            load_intent_system(INTENTS_PATH).config.model_dump())
        assert config.strong_intent_threshold == 0.8
        assert config.max_consecutive_unmatched == 2
        priorities = {i.intent_id: i.priority for i in config.intents}
        assert priorities["INT-COMPLAINT"] == 20
        assert priorities["INT-REPAY-PROMISE"] == 10

    @staticmethod
    def test_tie_priority_is_legal_configuration(tmp_path):
        """并列优先级是合法配置（裁决时走安全澄清，见 situation）。"""
        import json
        payload = {
            "version": 1, "strong_intent_threshold": 0.8,
            "max_consecutive_unmatched": 2, "data_marker": "synthetic",
            "intents": [
                {"intent_id": "INT-A", "priority": 5, "action": "clarify",
                 "cluster_id": "CL-CLARIFY",
                 "patterns": [{"pattern": "a", "confidence": 0.5}]},
                {"intent_id": "INT-B", "priority": 5, "action": "clarify",
                 "cluster_id": "CL-CLARIFY",
                 "patterns": [{"pattern": "b", "confidence": 0.5}]},
            ],
        }
        path = tmp_path / "intents.json"
        path.write_text(json.dumps(payload, ensure_ascii=False),
                        encoding="utf-8")
        config = load_intent_system(path).config
        assert [i.priority for i in config.intents] == [5, 5]


class TestSituation:
    """TEST-001~005：裁决四场景。"""

    @staticmethod
    def test_single_strong_intent_wins():
        situation = build_situation(engine(), "我周五之前还上这笔钱",
                                    stage="remind", consecutive_unmatched=0)
        assert situation.unmatched is False
        assert situation.winner is not None
        assert situation.winner["intent_id"] == "INT-REPAY-PROMISE"
        assert situation.winner["confidence"] >= 0.8
        assert situation.strong_resolved is True
        # VER-201：字段完整
        assert situation.stage == "remind"
        assert situation.candidates[0]["evidence"]

    @staticmethod
    def test_multi_intent_resolved_by_priority():
        """TEST-002：投诉（优先级 20）胜过困难（优先级 5）。"""
        situation = build_situation(engine(), "你们别老打电话了，我最近没钱",
                                    stage="remind", consecutive_unmatched=0)
        assert situation.multi_intent is True
        assert situation.winner["intent_id"] == "INT-COMPLAINT"
        ignored = {i["intent_id"]: i["reason"] for i in situation.ignored}
        assert ignored.get("INT-FINANCIAL-HARDSHIP") == "priority_lower"

    @staticmethod
    def test_priority_tie_falls_back_to_clarify():
        """TEST-003：并列优先级（困难/拖延均 5）→ 无 winner，走安全澄清。"""
        situation = build_situation(engine(), "我最近没钱，这事再说吧",
                                    stage="remind", consecutive_unmatched=0)
        assert situation.multi_intent is True
        assert situation.winner is None
        assert {c["intent_id"] for c in situation.candidates} >= {
            "INT-FINANCIAL-HARDSHIP", "INT-DEFER"}

    @staticmethod
    def test_zero_hit_unmatched_and_counter():
        """TEST-004：零命中 → unmatched=True；计数由记忆传入透出。"""
        situation = build_situation(engine(), "嗯嗯嗯嗯嗯", stage="remind",
                                    consecutive_unmatched=1)
        assert situation.unmatched is True
        assert situation.winner is None
        assert situation.candidates == []
        assert situation.consecutive_unmatched == 1

    @staticmethod
    def test_weak_single_candidate_not_promoted():
        """TEST-005：单一弱候选（<0.80）不成为强意图（走安全澄清）。"""
        situation = build_situation(engine(), "最近手头有点困难",
                                    stage="remind", consecutive_unmatched=0)
        assert situation.candidates, "弱候选应保留在态势中"
        assert situation.winner is None
        assert situation.strong_resolved is False

    @staticmethod
    def test_invalid_config_rejected(tmp_path):
        import json
        payload = {
            "version": 1, "data_marker": "synthetic", "intents": [],
        }
        path = tmp_path / "intents.json"
        path.write_text(json.dumps(payload), encoding="utf-8")
        with pytest.raises(Exception):
            load_intent_system(path)
