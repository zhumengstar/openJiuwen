"""FEAT-003 T001/T002：全局事件配置、中断引擎与处置集成回归。

覆盖 VER-301（五事件可重复场景+配置校验）、VER-302（跨阶段一致）、
VER-303（多事件优先级裁决）、VER-304（事件+被中断策略审计）、
VER-305（处置输出经门禁）、VER-306（旁路零变化）。
"""

from __future__ import annotations

from collections import namedtuple

import pytest

from conftest import SAMPLE_DIR
from dialogue_management_builder.errors import (
    DialogueGovernanceError, UNKNOWN_REF,
)
from dialogue_management_builder.intent_system import load_intent_system
from dialogue_management_builder.interruption import (
    load_global_events,
)
from dialogue_management_builder.memory import RunMemory
from dialogue_management_builder.models import CallFlow
from dialogue_management_builder.release import RunManager
from dialogue_management_builder.store import VersionedStore

SAMPLE_FILES = {
    "cluster": "clusters.json", "template": "templates.json",
    "script": "scripts.json", "voice": "voices.json",
    "node": "nodes.json", "flow": "flows.json",
}


RuntimeFixture = namedtuple("RuntimeFixture", "manager engine config memory binding interrupts")


def build(tmp_path, run_id="run-001"):
    store = VersionedStore(tmp_path / f"store-{run_id}")
    for kind, filename in SAMPLE_FILES.items():
        store.load_json_file(kind, SAMPLE_DIR / filename)
    manager = RunManager(store)
    engine = load_intent_system(SAMPLE_DIR / "intents.json")
    from dialogue_management_builder.intent_system import IntentSystemConfig
    config = IntentSystemConfig.model_validate(engine.config.model_dump())
    interrupts = load_global_events(SAMPLE_DIR / "global_events.json")
    flow = CallFlow.model_validate(store.get("flow", "FL-COLLECT", 1))
    binding = manager.bind(run_id, flow)
    memory = RunMemory()
    return RuntimeFixture(manager, engine, config, memory, binding, interrupts)


class TestGlobalEventConfig:
    """TEST-001：配置加载校验（VER-301 前提）。"""

    @staticmethod
    def test_loads_five_events():
        interrupts = load_global_events(SAMPLE_DIR / "global_events.json")
        ids = [e.event_id for e in interrupts.config.events]
        assert ids == ["EV-COMPLAINT", "EV-VOICEMAIL", "EV-WRONG-NUMBER",
                       "EV-NOT-OWNER", "EV-ID-UNCONFIRMED"]

    @staticmethod
    def test_invalid_config_rejected(tmp_path):
        import json
        for bad in (
                {"version": 1, "events": []},                      # 空 events
                {"version": 1, "events": [
                    {"event_id": "EV-X", "priority": 100,
                     "action": "end_call", "node_id": "ND-X",
                     "cluster_id": "CL-X", "patterns": []}]},   # 空 patterns
        ):
            path = tmp_path / "bad.json"
            path.write_text(json.dumps(bad, ensure_ascii=False),
                            encoding="utf-8")
            with pytest.raises(Exception):
                load_global_events(path)


class TestEventEvaluation:
    """TEST-002/003：五事件可重复命中；多事件按优先级裁决。"""

    @staticmethod
    def test_five_events_each_hit():
        interrupts = load_global_events(SAMPLE_DIR / "global_events.json")
        cases = {
            "我要投诉你们的催收方式": "EV-COMPLAINT",
            "您好，现在无法接听您的电话": "EV-VOICEMAIL",
            "你打错了，这不是那个号码": "EV-WRONG-NUMBER",
            "他不在，人不在附近": "EV-NOT-OWNER",
            "我不知道你说什么，没有这回事": "EV-ID-UNCONFIRMED",
        }
        for utterance, expected in cases.items():
            hits = interrupts.system.evaluate(utterance)
            assert hits, utterance
            assert hits[0]["event_id"] == expected

    @staticmethod
    def test_multi_event_priority_resolution():
        interrupts = load_global_events(SAMPLE_DIR / "global_events.json")
        # 同时命中投诉（105）与号码错误（103）→ 投诉胜出
        hits = interrupts.system.evaluate("我要投诉，而且你打错了")
        assert hits[0]["event_id"] == "EV-COMPLAINT"
        assert any(h["event_id"] == "EV-WRONG-NUMBER" for h in hits)


class TestInterruptIntegration:
    """TEST-004~010：短路中断、跨阶段一致、审计与门禁、失败关闭。"""

    @staticmethod
    def test_bypass_zero_change_when_no_event(tmp_path):
        """VER-306：未命中事件时与 FEAT-002 decide() 行为一致。"""
        manager, engine, config, memory, binding, interrupts = build(tmp_path)
        record = interrupts.decide_with_interrupts(
            manager, engine, config, memory, binding, "remind",
            "我周五之前把这个钱还上",
            variables={"customer_name": "客户甲"})
        assert record.action == "remind"
        assert record.chosen_script_ref["asset_id"] == "SK-REM-001"
        assert record.gate["outcome"] == "released"

    @staticmethod
    def test_interrupt_short_circuits_normal_intent(tmp_path):
        """TEST-005：常规意图与全局事件同话语 → 事件胜出且原策略被记录。"""
        manager, engine, config, memory, binding, interrupts = build(tmp_path)
        record = interrupts.decide_with_interrupts(
            manager, engine, config, memory, binding, "remind",
            "我要投诉，但我周五之前也会把钱还上")
        assert record.action == "handle_complaint"
        assert record.event["event_id"] == "EV-COMPLAINT"
        assert record.interrupted["winner_intent"] == "INT-COMPLAINT"
        # 中断后不执行原策略选择
        assert record.chosen_script_ref["asset_id"] == "SK-CMP-001"

    @staticmethod
    def test_cross_stage_consistency(tmp_path):
        """VER-302：同一事件话语在两个业务阶段中断结果一致。"""
        outcomes = []
        for stage in ("remind", "complaint"):
            manager, engine, config, memory, binding, interrupts = build(
                tmp_path)
            record = interrupts.decide_with_interrupts(
                manager, engine, config, memory, binding, stage,
                "他不在，人不在附近")
            outcomes.append((record.action,
                             record.chosen_script_ref["asset_id"]))
        assert outcomes[0] == outcomes[1] == ("end_call", "SK-NOT-001")

    @staticmethod
    def test_audit_fields_present(tmp_path):
        """VER-304：事件与被中断策略字段完整。"""
        manager, engine, config, memory, binding, interrupts = build(tmp_path)
        record = interrupts.decide_with_interrupts(
            manager, engine, config, memory, binding, "remind",
            "我要投诉你们的催收方式")
        dumped = record.model_dump()
        assert dumped["event"]["event_id"] == "EV-COMPLAINT"
        assert dumped["event"]["evidence"]
        assert dumped["interrupted"]["candidates"] is not None

    @staticmethod
    def test_disposal_output_through_gate(tmp_path):
        """VER-305：处置输出经门禁五层追溯。"""
        manager, engine, config, memory, binding, interrupts = build(tmp_path)
        record = interrupts.decide_with_interrupts(
            manager, engine, config, memory, binding, "remind",
            "我要投诉你们的催收方式",
            variables={"callback_hours": 4})
        gate_record = record.gate["record"]
        assert (gate_record["flow_id"], gate_record["flow_version"]) == \
            ("FL-COLLECT", 1)
        assert gate_record["script_id"] == "SK-CMP-001"
        assert gate_record["voice_id"] == "V-CMP-001"

    @staticmethod
    def test_missing_disposal_node_fails_closed(tmp_path):
        """处置节点未登记 → 失败关闭，不使用替代文本。"""
        manager, engine, config, memory, binding, interrupts = build(tmp_path)
        interrupts.config.events[3].node_id = "ND-GHOST"  # EV-NOT-OWNER 指向未登记节点
        with pytest.raises(DialogueGovernanceError) as excinfo:
            interrupts.decide_with_interrupts(
                manager, engine, config, memory, binding, "remind",
                "他不在，人不在附近")
        assert excinfo.value.code in {UNKNOWN_REF, "RESOLUTION_FAILED"}


class TestManifestPinnedInterrupt:
    """R2：中断处置节点沿运行 Manifest 精确版本解析（失败关闭）。"""

    @staticmethod
    def test_uses_pinned_version_after_new_version_registered(tmp_path):
        """绑定后节点登记 v2：中断仍解析 Manifest 钉住的 v1。"""
        manager, engine, config, memory, binding, interrupts = build(tmp_path)
        from dialogue_management_builder.models import ReusableNode
        node = ReusableNode.model_validate(store_node(manager, "ND-NOT-OWNER", 1))
        manager.store.register("node", node.model_copy(update={
            "version": 2, "purpose": "升级后的非本人处置",
            "content_sha256": ""}))
        record = interrupts.decide_with_interrupts(
            manager, engine, config, memory, binding, "remind",
            "他不在，人不在附近")
        # 处置仍走 v1 节点登记的审核话术（Manifest 钉住）
        assert record.chosen_script_ref["asset_id"] == "SK-NOT-001"
        assert record.gate["outcome"] == "released"

    @staticmethod
    def test_event_node_out_of_manifest_fails_closed(tmp_path):
        """事件处置节点不在运行依赖快照内 → 失败关闭。"""
        manager, engine, config, memory, binding, interrupts = build(tmp_path)
        interrupts.config.events[3].node_id = "ND-GHOST"  # 未登记节点
        with pytest.raises(DialogueGovernanceError) as excinfo:
            interrupts.decide_with_interrupts(
                manager, engine, config, memory, binding, "remind",
                "他不在，人不在附近")
        assert excinfo.value.code == "RESOLUTION_FAILED"


def store_node(manager, node_id, version):
    from dialogue_management_builder.models import ReusableNode
    return ReusableNode.model_validate(
        manager.store.get("node", node_id, version))
