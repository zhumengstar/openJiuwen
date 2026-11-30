"""FEAT-002 T003：端到端集成回归——态势→决策→FEAT-001 门禁→OutputRecord。

覆盖 VER-208（全链可重复运行与确定性重放）、VER-207 端到端（连续无命中
安全挂断经门禁放行）、VER-204/205 的真实样例流程版本。
"""

from __future__ import annotations

import json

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

TURN_SEQUENCE = [
    ("remind", "我周五之前把这个钱还上", {"customer_name": "客户甲"}),
    ("remind", "我周五之前把这个钱还上", None),
    ("complaint", "你们别老打电话了，我最近没钱",
     {"callback_hours": 4}),
    ("remind", "嗯嗯嗯嗯嗯", None),
    ("remind", "嘟嘟嘟嘟嘟", None),
]


def run_full_conversation(tmp_path, run_id: str = "e2e-run") -> list[dict]:
    store = VersionedStore(tmp_path / f"store-{run_id}")
    for kind, filename in SAMPLE_FILES.items():
        store.load_json_file(kind, SAMPLE_DIR / filename)
    manager = RunManager(store)
    engine = load_intent_system(SAMPLE_DIR / "intents.json")
    from dialogue_management_builder.intent_system import IntentSystemConfig
    config = IntentSystemConfig.model_validate(engine.config.model_dump())
    flow = CallFlow.model_validate(store.get("flow", "FL-COLLECT", 1))
    binding = manager.bind(run_id, flow)
    memory = RunMemory()

    trace = []
    for stage, utterance, variables in TURN_SEQUENCE:
        record = decide(manager, engine, config, memory, binding, stage,
                        utterance, variables=variables)
        trace.append(json.loads(record.model_dump_json()))
    return trace


class TestEndToEnd:
    """TEST-012/013：多轮全链经 FEAT-001 门禁；连续无命中安全挂断。"""

    @staticmethod
    def test_full_conversation_through_gate(tmp_path):
        trace = run_full_conversation(tmp_path, "e2e-run")
        assert len(trace) == len(TURN_SEQUENCE)
        # 每轮门禁全部放行（含挂断话术），零 gate_denied
        assert all(t["gate"]["outcome"] == "released" for t in trace)
        # 轮次走势：承诺提醒 → repeat 提醒 → 投诉处置 → 澄清 → 挂断
        actions = [t["action"] for t in trace]
        assert actions == ["remind", "remind", "handle_complaint",
                           "clarify", "hang_up"]
        chosen = [t["chosen_script_ref"]["asset_id"] for t in trace]
        assert chosen == ["SK-REM-001", "SK-REM-003", "SK-CMP-001",
                          "SK-CLAR-001", "SK-END-001"]
        # 五层追溯：流程/节点/话术/文本/语音
        last = trace[-1]["gate"]["record"]
        assert last["flow_id"] == "FL-COLLECT"
        assert last["node_id"] == "ND-HANGUP"
        assert last["script_id"] == "SK-END-001" and last["script_version"] == 1
        assert last["voice_id"] == "V-END-001"
        assert "再见" in last["rendered_text"]

    @staticmethod
    def test_unmatched_counter_visible_in_trace(tmp_path):
        trace = run_full_conversation(tmp_path, "counter-run")
        assert trace[3]["unmatched"] is True
        assert trace[3]["consecutive_unmatched"] == 1
        assert trace[4]["consecutive_unmatched"] == 2
        assert trace[4]["no_alternative"] is False


class TestDeterminism:
    """TEST-014：同一输入序列两次运行决策轨迹逐字段一致（VER-208）。"""

    @staticmethod
    def test_replay_is_identical(tmp_path):
        first = run_full_conversation(tmp_path, "replay-run")
        second = run_full_conversation(tmp_path, "replay-run")
        assert first == second
