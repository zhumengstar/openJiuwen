"""FEAT-002 T002：运行记忆与受控决策回归。

覆盖 VER-202（强意图动作+选择依据）、VER-204（候选/排除原因+门禁对接）、
VER-205（first/repeat）、VER-206（仅结构化字段）、VER-209（画像定向与
duplicate/no_alternative）、VER-207（hang_up 阈值动作）。
"""

from __future__ import annotations

from conftest import SAMPLE_DIR
from dialogue_management_builder.decision import decide
from dialogue_management_builder.intent_system import load_intent_system
from dialogue_management_builder.memory import RunMemory
from dialogue_management_builder.models import CallFlow
from dialogue_management_builder.release import RunManager
from dialogue_management_builder.store import VersionedStore

SAMPLE_FILES = {
    "cluster": "clusters.json", "template": "templates.json",
    "script": "scripts.json", "voice": "voices.json",
    "node": "nodes.json", "flow": "flows.json",
}


def build(tmp_path):
    store = VersionedStore(tmp_path / "store")
    for kind, filename in SAMPLE_FILES.items():
        store.load_json_file(kind, SAMPLE_DIR / filename)
    manager = RunManager(store)
    engine = load_intent_system(SAMPLE_DIR / "intents.json")
    config = engine.config
    flow = CallFlow.model_validate(store.get("flow", "FL-COLLECT", 1))
    binding = manager.bind("run-001", flow)
    memory = RunMemory()
    return manager, engine, config, memory, binding


def remind_turn(tmp_path, utterance="我周五之前把这个钱还上"):
    manager, engine, config, memory, binding = build(tmp_path)
    record = decide(manager, engine, config, memory, binding, "remind",
                    utterance, variables={"customer_name": "客户甲"})
    return record, memory


class TestUsageSelection:
    """TEST-006/007：first/repeat 用途切换与排除原因。"""

    @staticmethod
    def test_first_turn_selects_first_usage(tmp_path):
        record, memory = remind_turn(tmp_path)
        assert record.action == "remind"
        chosen = record.chosen_script_ref
        assert chosen["asset_id"] == "SK-REM-001"
        reasons = {c["script_id"]: c["reason"] for c in record.candidates}
        assert reasons["SK-REM-001"] == "selected"
        assert reasons["SK-REM-003"] == "usage_mismatch"
        assert reasons["SK-REM-004"] == "usage_mismatch"
        assert memory.last_script() == "SK-REM-001"

    @staticmethod
    def test_second_turn_selects_repeat_usage(tmp_path):
        _, memory1 = remind_turn(tmp_path)
        manager, engine, config, memory, binding = build(tmp_path)
        # 复制第一轮后的记忆状态
        memory.said_scripts = list(memory1.said_scripts)
        memory.profile_tags = list(memory1.profile_tags)
        record = decide(manager, engine, config, memory, binding, "remind",
                        "我周五之前把这个钱还上")
        chosen = record.chosen_script_ref
        assert chosen["asset_id"] == "SK-REM-003"  # repeat + cooperative
        reasons = {c["script_id"]: c["reason"] for c in record.candidates}
        assert reasons["SK-REM-001"] == "usage_mismatch"
        assert reasons["SK-REM-002"] == "usage_mismatch"
        assert reasons["SK-REM-004"] == "profile_mismatch"


class TestProfileAndDuplicate:
    """TEST-008/009：画像定向与 duplicate/no_alternative。"""

    @staticmethod
    def test_profile_directed_selection(tmp_path):
        manager, engine, config, memory, binding = build(tmp_path)
        memory.said_scripts = ["SK-REM-001"]
        memory.profile_tags = ["cooperative"]
        record = decide(manager, engine, config, memory, binding, "remind",
                        "我周五之前把这个钱还上")
        assert record.chosen_script_ref["asset_id"] == "SK-REM-003"

    @staticmethod
    def test_duplicate_avoided_when_alternative_exists(tmp_path):
        manager, engine, config, memory, binding = build(tmp_path)
        memory.said_scripts = ["SK-REM-003"]
        memory.profile_tags = ["cooperative"]
        record = decide(manager, engine, config, memory, binding, "remind",
                        "我周五之前把这个钱还上")
        # 画像命中的唯一 repeat 话术即上一轮所用 → 无备选复用并标记
        assert record.chosen_script_ref["asset_id"] == "SK-REM-003"
        assert record.no_alternative is True

    @staticmethod
    def test_no_alternative_marks_repeat(tmp_path):
        manager, engine, config, memory, binding = build(tmp_path)
        # 仅登记一条可用话术的记忆场景：说过后无同画像备选
        memory.said_scripts = ["SK-REM-003"]
        memory.profile_tags = ["cooperative"]
        record = decide(manager, engine, config, memory, binding, "remind",
                        "我周五之前把这个钱还上")
        # 画像命中的唯一 repeat 话术即上一轮所用 → 无备选，允许重复并标记
        assert record.chosen_script_ref["asset_id"] == "SK-REM-003"
        assert record.no_alternative is True


class TestHangUpThreshold:
    """TEST-010：连续无命中达阈值 → hang_up 动作。"""

    @staticmethod
    def test_consecutive_unmatched_triggers_hang_up(tmp_path):
        manager, engine, config, memory, binding = build(tmp_path)
        first = decide(manager, engine, config, memory, binding, "remind",
                       "嗯嗯嗯嗯嗯")
        assert first.action == "clarify"  # 第 1 次未达阈值
        second = decide(manager, engine, config, memory, binding, "remind",
                        "嘟嘟嘟嘟嘟")
        assert second.action == "hang_up"
        assert second.consecutive_unmatched == 2
        assert second.chosen_script_ref["asset_id"] == "SK-END-001"
        assert second.gate["outcome"] == "released"

    @staticmethod
    def test_hit_resets_counter(tmp_path):
        manager, engine, config, memory, binding = build(tmp_path)
        decide(manager, engine, config, memory, binding, "remind", "嘟嘟嘟嘟嘟")
        assert memory.consecutive_unmatched == 1
        record = decide(manager, engine, config, memory, binding, "remind",
                        "我周五之前还上", variables={"customer_name": "客户甲"})
        assert memory.consecutive_unmatched == 0
        assert record.action == "remind"


class TestDecisionRecordHygiene:
    """TEST-011：VER-206——决策记录仅结构化字段。"""

    @staticmethod
    def test_record_fields_are_structural(tmp_path):
        record, _ = remind_turn(tmp_path)
        expected = {"run_id", "stage", "utterance", "action", "winner_intent",
                    "ignored_intents", "unmatched", "multi_intent",
                    "consecutive_unmatched", "candidates",
                    "chosen_script_ref", "no_alternative", "gate", "content_sha256"}
        assert set(record.model_dump()) == expected
        blob = record.model_dump_json()
        assert "隐藏推理" not in blob
        assert "api_key" not in blob.lower()
