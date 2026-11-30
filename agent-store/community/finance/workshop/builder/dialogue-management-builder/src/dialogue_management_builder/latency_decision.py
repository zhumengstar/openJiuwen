"""decide_with_latency：三通道路由 + 时延瀑布 + 预算降级（FEAT-004）。

叠加顺序：FEAT-003 中断引擎先行求值——命中 → safe 通道（中断处置照旧，恒不
降级）；未命中 → FEAT-002 态势裁决——强意图 → regular 通道原样决策；弱/模糊/
无命中 → complex 通道（复杂理解模拟位）：预算内按 FEAT-002 语义产出（澄清），
超预算 → 受控降级（approved 澄清话术 + budget_exceeded），本轮零自由文本。

LatencyDecisionRecord 在 DecisionRecord 上扩展 channel/latency/degraded/
degrade_reason 字段（向后兼容）。
"""

from __future__ import annotations


from pydantic import Field

from .decision import DecisionRecord, decide
from .errors import DialogueGovernanceError
from .gate import GateRequest, gate_output_checked
from .intent_system import IntentSystem, IntentSystemConfig
from .interruption import InterruptEngine
from .latency import (
    LatencyConfig, LatencyRecord, route_channel, simulate_latency,
)
from .memory import RunMemory
from .models import NodeRef
from .release import RunManager
from .situation import build_situation


class LatencyDecisionRecord(DecisionRecord):
    """带通道与时延信息的决策记录（safe 轮可携带 FEAT-003 事件字段）。"""

    channel: str = Field(min_length=1)
    latency: dict = Field(default_factory=dict)
    degraded: bool = False
    degrade_reason: str = ""
    event: dict | None = None
    interrupted: dict | None = None


def decide_with_latency(
        manager: RunManager, interrupts: InterruptEngine,
        engine: IntentSystem, intent_config: IntentSystemConfig,
        latency_config: LatencyConfig, memory: RunMemory, binding,
        stage: str, utterance: str,
        variables: dict | None = None) -> LatencyDecisionRecord:
    """一轮完整低时延决策：路由 → 预算 → 降级或原语义 → 门禁。"""
    hits = interrupts.system.evaluate(utterance)
    situation = build_situation(engine, utterance, stage,
                                memory.consecutive_unmatched)
    channel = route_channel(
        event_hit=bool(hits),
        has_strong_winner=situation.winner is not None
        and situation.strong_resolved,
        has_candidates=bool(situation.candidates))
    channel_cfg = latency_config.channels[channel]
    latency = simulate_latency(channel_cfg, channel)

    if channel == "safe":
        # 安全快速通道：FEAT-003 中断处置照旧，恒不降级
        base = interrupts.decide_with_interrupts(
            manager, engine, intent_config, memory, binding, stage,
            utterance, variables=variables)
        degraded, reason = False, ""
        event = base_event_of(base)
        interrupted = base_interrupted_of(base)
        return _wrap(base, channel, latency, degraded, reason,
                     event=event, interrupted=interrupted)

    unmatched_turn = situation.unmatched

    # 安全挂断优先于预算降级（R4 评审修复）：本轮 unmatched 且 prospective
    # 达阈值 → 受控结束（沿 Manifest 选 approved 结束话术经门禁），
    # 状态更新在本轮只发生一次（不重复计数）。
    if (unmatched_turn and
            memory.consecutive_unmatched + 1 >= intent_config.max_consecutive_unmatched):
        memory.note_unmatched()
        hang = _safety_hangup_record(manager, binding, stage, utterance)
        return LatencyDecisionRecord(
            run_id=binding.run_id, stage=stage, utterance=utterance,
            action="hang_up", winner_intent="", ignored_intents=[],
            unmatched=True, multi_intent=situation.multi_intent,
            consecutive_unmatched=memory.consecutive_unmatched,
            candidates=hang["candidates"],
            chosen_script_ref=hang["chosen_script_ref"],
            no_alternative=False, gate=hang["gate"],
            channel=channel, latency=latency.model_dump(),
            degraded=True, degrade_reason="safety_hangup")

    if not latency.exceeded:
        # 预算内 → decide() 处理记忆（FEAT-002 语义，含 unmatched 计数）
        base = decide(manager, engine, intent_config, memory, binding,
                      stage, utterance, variables=variables)
        return _wrap(base, channel, latency, False, "")

    # complex 超预算 → 受控降级：approved 澄清话术 + budget_exceeded
    if unmatched_turn:
        memory.note_unmatched()
    degraded_record = _degrade(manager, binding, stage, utterance)
    return LatencyDecisionRecord(
        run_id=binding.run_id, stage=stage, utterance=utterance,
        action=degraded_record["action"],
        winner_intent="", ignored_intents=[],
        unmatched=situation.unmatched, multi_intent=situation.multi_intent,
        consecutive_unmatched=memory.consecutive_unmatched,
        candidates=degraded_record["candidates"],
        chosen_script_ref=degraded_record["chosen_script_ref"],
        no_alternative=False, gate=degraded_record["gate"],
        channel=channel, latency=latency.model_dump(),
        degraded=True, degrade_reason="budget_exceeded")


# -- 内部 --------------------------------------------------------------------


def base_event_of(base: DecisionRecord) -> dict | None:
    return getattr(base, "event", None)


def base_interrupted_of(base: DecisionRecord) -> dict | None:
    return getattr(base, "interrupted", None)


def _wrap(base: DecisionRecord, channel: str, latency: LatencyRecord,
          degraded: bool, reason: str, event: dict | None = None,
          interrupted: dict | None = None) -> LatencyDecisionRecord:
    payload = base.model_dump()
    payload.update({"channel": channel, "latency": latency.model_dump(),
                    "degraded": degraded, "degrade_reason": reason})
    if event is not None:
        payload["event"] = event
    if interrupted is not None:
        payload["interrupted"] = interrupted
    return LatencyDecisionRecord.model_validate(payload)


def _safety_hangup_record(manager: RunManager, binding, stage: str,
                          utterance: str) -> dict:
    """安全挂断：沿 Manifest 选择 approved 结束话术（SK-END-001），经门禁放行。

    R3 语义：连续无命中达阈值时不进入复杂理解、也不重复计数——状态更新已在
    本轮完成，此处只产出受控结束记录。
    """
    flow_record = manager.store.get("flow", binding.flow_ref.flow_id,
                                    binding.flow_ref.version)
    for stage_binding in flow_record.get("stages", []):
        node_ref = NodeRef.model_validate(stage_binding["node_ref"])
        try:
            node_record = manager.store.get("node", node_ref.node_id,
                                            node_ref.version)
        except DialogueGovernanceError:
            continue
        if "hang_up" not in node_record.get("actions", []):
            continue
        for ref in node_record.get("asset_refs", []):
            try:
                script_record = manager.store.get("script", ref["asset_id"],
                                                  ref["version"])
            except DialogueGovernanceError:
                continue
            if (script_record["action"] != "hang_up" or
                    script_record["status"] != "approved"):
                continue
            outcome = gate_output_checked(manager, GateRequest.model_validate({
                "run_id": binding.run_id,
                "node_ref": {"node_id": node_ref.node_id,
                             "version": node_ref.version},
                "script_ref": {"asset_id": script_record["script_id"],
                               "version": script_record["version"],
                               "kind": "script"},
                "variables": {},
                "basis": "safety_hangup:consecutive_unmatched",
            }))
            return {
                "action": "hang_up",
                "candidates": [{
                    "script_id": script_record["script_id"],
                    "version": script_record["version"],
                    "reason": "selected"}],
                "chosen_script_ref": {
                    "asset_id": script_record["script_id"],
                    "version": script_record["version"], "kind": "script"},
                "gate": outcome,
            }
    raise DialogueGovernanceError(
        "RESOLUTION_FAILED", "安全挂断路径未找到可用的 approved 结束话术")


def _degrade(manager: RunManager, binding, stage: str, utterance: str) -> dict:
    """受控降级：沿绑定流程找 approved 澄清话术，经门禁放行。"""
    flow_record = manager.store.get("flow", binding.flow_ref.flow_id,
                                    binding.flow_ref.version)
    for stage_binding in flow_record.get("stages", []):
        node_ref = NodeRef.model_validate(stage_binding["node_ref"])
        try:
            node_record = manager.store.get("node", node_ref.node_id,
                                            node_ref.version)
        except DialogueGovernanceError:
            continue
        if "clarify" not in node_record.get("actions", []):
            continue
        for ref in node_record.get("asset_refs", []):
            try:
                script_record = manager.store.get("script", ref["asset_id"],
                                                  ref["version"])
            except DialogueGovernanceError:
                continue
            if script_record["action"] != "clarify" or \
                    script_record["status"] != "approved":
                continue
            outcome = gate_output_checked(manager, GateRequest.model_validate({
                "run_id": binding.run_id,
                "node_ref": {"node_id": node_ref.node_id,
                             "version": node_ref.version},
                "script_ref": {"asset_id": script_record["script_id"],
                               "version": script_record["version"],
                               "kind": "script"},
                "variables": {},
                "basis": "degrade:budget_exceeded",
            }))
            return {
                "action": "clarify",
                "candidates": [{
                    "script_id": script_record["script_id"],
                    "version": script_record["version"],
                    "reason": "selected"}],
                "chosen_script_ref": {
                    "asset_id": script_record["script_id"],
                    "version": script_record["version"], "kind": "script"},
                "gate": outcome,
            }
    raise DialogueGovernanceError(
        "RESOLUTION_FAILED", "降级路径未找到可用的 approved 澄清话术")
