"""FEAT-004 T001：通道路由、确定性瀑布、预算与统计回归。

覆盖 VER-401（三通道路由）、VER-404（瀑布求和）、VER-405（分位数）、
VER-406（配置化）。
"""

from __future__ import annotations

import json

from collections import namedtuple

import pytest

from conftest import SAMPLE_DIR
from dialogue_management_builder.intent_system import load_intent_system
from dialogue_management_builder.interruption import load_global_events
from dialogue_management_builder.latency import (
    LatencyConfig, load_latency_config, percentile, route_channel,
    simulate_latency,
)
from dialogue_management_builder.latency_decision import decide_with_latency
from dialogue_management_builder.memory import RunMemory
from dialogue_management_builder.models import CallFlow
from dialogue_management_builder.release import RunManager
from dialogue_management_builder.store import VersionedStore

CONFIG_PATH = SAMPLE_DIR / "latency_config.json"


def load_config() -> LatencyConfig:
    return load_latency_config(CONFIG_PATH)


class TestChannelRouting:
    """TEST-001：三通道路由纯函数。"""

    @staticmethod
    def test_event_hit_routes_safe():
        assert route_channel(event_hit=True, has_strong_winner=True,
                             has_candidates=True) == "safe"

    @staticmethod
    def test_strong_winner_routes_regular():
        assert route_channel(event_hit=False, has_strong_winner=True,
                             has_candidates=True) == "regular"

    @staticmethod
    def test_weak_or_empty_routes_complex():
        assert route_channel(event_hit=False, has_strong_winner=False,
                             has_candidates=True) == "complex"
        assert route_channel(event_hit=False, has_strong_winner=False,
                             has_candidates=False) == "complex"


class TestWaterfallAndStats:
    """TEST-002/003：瀑布求和一致；P50/P95 数学正确。"""

    @staticmethod
    def test_regular_waterfall_six_phases_and_sum():
        config = load_config()
        record = simulate_latency(config.channels["regular"], "regular")
        assert len(record.phases) == 6, "常规通道应有六阶段瀑布"
        assert sum(record.phases.values()) == record.total_ms
        assert record.total_ms <= config.channels["regular"].budget_ms

    @staticmethod
    def test_complex_default_exceeds_budget():
        config = load_config()
        record = simulate_latency(config.channels["complex"], "complex")
        assert record.exceeded is True
        assert record.total_ms > record.budget_ms

    @staticmethod
    def test_safe_has_no_budget_and_never_exceeds():
        config = load_config()
        record = simulate_latency(config.channels["safe"], "safe")
        assert record.budget_ms is None
        assert record.exceeded is False

    @staticmethod
    def test_percentile_math():
        values = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10]
        assert percentile(values, 50) == 5 or percentile(values, 50) in (5, 6)
        assert percentile([100, 200], 50) == 150
        assert percentile([100, 200], 95) == 195
        assert percentile([], 50) == 0
        assert percentile([500], 95) == 500


class TestConfigurable:
    """TEST-004：预算/阶段模拟值为版本化配置，修改即改变行为。"""

    @staticmethod
    def test_budget_change_flips_exceeded(tmp_path):
        config = load_config()
        complex_cfg = config.channels["complex"]
        total = complex_cfg.total_ms()
        strict = complex_cfg.model_copy(update={"budget_ms": total - 1})
        loose = complex_cfg.model_copy(update={"budget_ms": total + 1})
        strict_record = simulate_latency(strict, "complex")
        loose_record = simulate_latency(loose, "complex")
        assert strict_record.exceeded is True
        assert loose_record.exceeded is False

    @staticmethod
    def test_invalid_config_rejected(tmp_path):
        path = tmp_path / "latency.json"
        path.write_text(json.dumps({
            "version": 1, "data_marker": "synthetic",
            "channels": {"regular": {"budget_ms": -1,
                                     "phases": {"asr": 100}}}}),
            encoding="utf-8")
        with pytest.raises(Exception):
            load_latency_config(path)


RuntimeFixture = namedtuple("RuntimeFixture", "manager engine intent_config interrupts latency_config memory binding")


def build(tmp_path):
    store = VersionedStore(tmp_path / "store")
    for kind, filename in {
        "cluster": "clusters.json", "template": "templates.json",
        "script": "scripts.json", "voice": "voices.json",
        "node": "nodes.json", "flow": "flows.json",
    }.items():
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


class TestUnmatchedMemoryBeforeDegrade:
    """R2：超预算降级不得丢失 unmatched 状态；安全挂断优先于预算降级。"""

    @staticmethod
    def test_two_unmatched_over_budget_second_is_hang_up(tmp_path):
        (manager, engine, intent_config, interrupts, latency_config,
         memory, binding) = build(tmp_path)
        first = decide_with_latency(
            manager, interrupts, engine, intent_config, latency_config,
            memory, binding, "remind", "嗯嗯嗯嗯嗯")
        assert first.degraded is True
        assert first.degrade_reason == "budget_exceeded"
        assert memory.consecutive_unmatched == 1
        second = decide_with_latency(
            manager, interrupts, engine, intent_config, latency_config,
            memory, binding, "remind", "嘟嘟嘟嘟嘟")
        # 第 2 轮无命中达阈值 → 安全挂断优先（FEAT-002 语义保留）
        assert second.action == "hang_up"
        assert second.chosen_script_ref["asset_id"] == "SK-END-001"
        assert second.gate["outcome"] == "released"
        # R3：一轮只更新一次状态——精确为 2，不重复计数
        assert second.consecutive_unmatched == 2
        assert memory.consecutive_unmatched == 2

    @staticmethod
    def test_unmatched_within_loose_complex_budget_updates_once(tmp_path):
        """预算充足时仍走 FEAT-002：首轮澄清，次轮才安全挂断。"""
        (manager, engine, intent_config, interrupts, latency_config,
         memory, binding) = build(tmp_path)
        complex_config = latency_config.channels["complex"]
        latency_config.channels["complex"] = complex_config.model_copy(
            update={"budget_ms": complex_config.total_ms() + 1})

        first = decide_with_latency(
            manager, interrupts, engine, intent_config, latency_config,
            memory, binding, "remind", "嗯嗯嗯嗯嗯")
        assert first.channel == "complex"
        assert first.degraded is False
        assert first.action == "clarify"
        assert first.consecutive_unmatched == 1

        second = decide_with_latency(
            manager, interrupts, engine, intent_config, latency_config,
            memory, binding, "remind", "嘟嘟嘟嘟嘟")
        assert second.action == "hang_up"
        assert second.degrade_reason == "safety_hangup"
        assert second.consecutive_unmatched == 2

    @staticmethod
    def test_weak_candidates_do_not_inflate_counter(tmp_path):
        (manager, engine, intent_config, interrupts, latency_config,
         memory, binding) = build(tmp_path)
        record = decide_with_latency(
            manager, interrupts, engine, intent_config, latency_config,
            memory, binding, "remind", "我最近好像有点困难")
        assert record.degraded is True
        assert memory.consecutive_unmatched == 0  # 弱候选非 unmatched
