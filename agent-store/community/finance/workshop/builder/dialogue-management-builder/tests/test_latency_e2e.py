"""FEAT-004 T002/T003：decide_with_latency 集成与运行级统计回归。

覆盖 VER-402/403（复杂通道超预算受控降级+门禁）、VER-407（无降级轮语义与
FEAT-002/003 一致）、TEST-008（多轮瀑布与统计正确）、TEST-010（事件轮恒走
safe 且无降级）。
"""

from __future__ import annotations

from collections import namedtuple

import pytest

from conftest import SAMPLE_DIR
from dialogue_management_builder.decision import decide
from dialogue_management_builder.intent_system import load_intent_system
from dialogue_management_builder.interruption import load_global_events
from dialogue_management_builder.latency import load_latency_config
from dialogue_management_builder.latency_decision import decide_with_latency
from dialogue_management_builder.memory import RunMemory
from dialogue_management_builder.models import CallFlow
from dialogue_management_builder.release import RunManager
from dialogue_management_builder.store import VersionedStore

SAMPLE_FILES = {
    "cluster": "clusters.json", "template": "templates.json",
    "script": "scripts.json", "voice": "voices.json",
    "node": "nodes.json", "flow": "flows.json",
}


RuntimeFixture = namedtuple("RuntimeFixture", "manager engine intent_config interrupts latency_config memory binding")


def build(tmp_path):
    store = VersionedStore(tmp_path / "store")
    for kind, filename in SAMPLE_FILES.items():
        store.load_json_file(kind, SAMPLE_DIR / filename)
    manager = RunManager(store)
    engine = load_intent_system(SAMPLE_DIR / "intents.json")
    from dialogue_management_builder.intent_system import IntentSystemConfig
    intent_config = IntentSystemConfig.model_validate(
        engine.config.model_dump())
    interrupts = load_global_events(SAMPLE_DIR / "global_events.json")
    latency_config = load_latency_config(SAMPLE_DIR / "latency_config.json")
    flow = CallFlow.model_validate(store.get("flow", "FL-COLLECT", 1))
    binding = manager.bind("run-001", flow)
    memory = RunMemory()
    return RuntimeFixture(manager, engine, intent_config, interrupts, latency_config,
                          memory, binding)


class TestComplexBudgetDegradation:
    """TEST-005/006：复杂通道超预算 → 受控降级 + 门禁放行。"""

    @staticmethod
    def test_weak_utterance_degrades_on_budget(tmp_path):
        (manager, engine, intent_config, interrupts, latency_config,
         memory, binding) = build(tmp_path)
        record = decide_with_latency(
            manager, interrupts, engine, intent_config, latency_config,
            memory, binding, "remind", "我最近好像有点困难")  # 弱候选 → complex
        assert record.channel == "complex"
        assert record.degraded is True
        assert record.degrade_reason == "budget_exceeded"
        assert record.latency["exceeded"] is True
        # 降级话术为 approved 澄清话术且经门禁放行
        assert record.gate["outcome"] == "released"
        assert record.gate["record"]["script_id"] == "SK-CLAR-001"
        assert record.gate["record"]["voice_id"] == "V-CLAR-001"

    @staticmethod
    def test_strong_intent_within_regular_budget(tmp_path):
        (manager, engine, intent_config, interrupts, latency_config,
         memory, binding) = build(tmp_path)
        record = decide_with_latency(
            manager, interrupts, engine, intent_config, latency_config,
            memory, binding, "remind", "我周五之前把这个钱还上",
            variables={"customer_name": "客户甲"})
        assert record.channel == "regular"
        assert record.degraded is False
        assert record.chosen_script_ref["asset_id"] == "SK-REM-001"
        assert record.gate["outcome"] == "released"


class TestSafeChannelAndRegression:
    """TEST-010/009：事件轮恒走 safe 且无降级；无降级轮语义一致。"""

    @staticmethod
    def test_event_routes_safe_and_never_degrades(tmp_path):
        (manager, engine, intent_config, interrupts, latency_config,
         memory, binding) = build(tmp_path)
        record = decide_with_latency(
            manager, interrupts, engine, intent_config, latency_config,
            memory, binding, "remind", "我要投诉你们的催收方式",
            variables={"callback_hours": 4})
        assert record.channel == "safe"
        assert record.degraded is False
        assert record.action == "handle_complaint"
        assert record.event is not None
        assert record.event["event_id"] == "EV-COMPLAINT"

    @staticmethod
    def test_no_degrade_semantics_match_feat002(tmp_path):
        """VER-407：无降级轮次的动作与话术选择与 FEAT-002 decide() 一致。"""
        (manager, engine, intent_config, interrupts, latency_config,
         memory, binding) = build(tmp_path)
        utterance = "我周五之前把这个钱还上"
        variables = {"customer_name": "客户甲"}
        latency_record = decide_with_latency(
            manager, interrupts, engine, intent_config, latency_config,
            memory, binding, "remind", utterance, variables=variables)
        base_memory = RunMemory()  # 独立记忆：基准调用不叠加本次运行的已用状态
        base_record = decide(manager, engine, intent_config, base_memory,
                             binding, "remind", utterance,
                             variables=variables)
        assert latency_record.degraded is False
        assert latency_record.action == base_record.action
        assert latency_record.chosen_script_ref == \
            base_record.chosen_script_ref


class TestRunMetrics:
    """TEST-008：多轮瀑布累计与运行级统计（P50/P95/超时率/降级率）。"""

    @staticmethod
    def test_metrics_over_known_sequence(tmp_path):
        (manager, engine, intent_config, interrupts, latency_config,
         memory, binding) = build(tmp_path)
        sequence = [
            ("remind", "我周五之前把这个钱还上",
             {"customer_name": "客户甲"}),          # regular，无降级
            ("remind", "我最近好像有点困难", None),  # complex，超预算降级
            ("remind", "我要投诉你们的催收方式",
             {"callback_hours": 4}),                # safe 事件中断
        ]
        records = []
        from dialogue_management_builder.latency import summarize
        latency_records = []
        degraded_flags = []
        for stage, utterance, variables in sequence:
            record = decide_with_latency(
                manager, interrupts, engine, intent_config, latency_config,
                memory, binding, stage, utterance, variables=variables)
            latency_records.append(
                load_latency_config(SAMPLE_DIR / "latency_config.json")
                and record_latency_of(record))
            degraded_flags.append(record.degraded)
            records.append(record)
        metrics = summarize(latency_records, degraded_flags)
        assert metrics.turns == 3
        assert metrics.timeout_rate == pytest.approx(1 / 3)
        assert metrics.degradation_rate == pytest.approx(1 / 3)
        totals = sorted(r.total_ms for r in latency_records)
        assert metrics.p95_ms == 1800  # 线性插值：900+0.9*(1900-900)
        assert metrics.p50_ms <= metrics.p95_ms <= max(totals)
        # 通道判定
        assert [r.channel for r in latency_records] == ["regular", "complex",
                                                        "safe"]


def record_latency_of(record):
    from dialogue_management_builder.latency import LatencyRecord
    latency = dict(record.latency)
    return LatencyRecord(
        channel=latency.pop("channel"), phases=latency.pop("phases"),
        total_ms=latency.pop("total_ms"),
        budget_ms=latency.pop("budget_ms"), exceeded=latency.pop("exceeded"))
