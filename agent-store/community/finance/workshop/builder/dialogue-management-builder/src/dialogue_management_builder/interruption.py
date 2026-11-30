"""全局风险中断（FEAT-003）：安全快速通道，叠加于 FEAT-002 决策之前。

投诉、语音信箱、号码错误、非本人、身份无法确认五类特殊事件在任意业务阶段
以全局最高优先级（配置空间 ≥100，恒高于 FEAT-002 意图优先级 ≤20）中断常规
策略：命中即短路常规决策，处置动作/节点/话术直接来自事件配置，处置输出经
FEAT-001 门禁放行；被中断的常规策略完整记录。未命中事件时与 FEAT-002 行为
逐字节一致（常规路径零变化）。零 LLM、零网络。
"""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import TYPE_CHECKING, Optional

from pydantic import Field

from .decision import DecisionRecord, _variables_for_script, decide
from .errors import (
    RESOLUTION_FAILED, DialogueGovernanceError,
)
from .gate import GateRequest, gate_output_checked
from .intent_system import IntentPattern, IntentSystem, IntentSystemConfig
from .memory import RunMemory
from .models import DataMarker, GovernanceModel, NodeRef

if TYPE_CHECKING:
    from .release import RunManager


class GlobalEventDef(GovernanceModel):
    """全局事件定义：priority 越大越优先；并列按 event_id 字典序稳定裁决。"""

    event_id: str = Field(min_length=1)
    priority: int
    action: str = Field(min_length=1)
    node_id: str = Field(min_length=1)
    cluster_id: str = Field(min_length=1)
    profile_tag: str = "default"
    patterns: list[IntentPattern] = Field(min_length=1)


class GlobalEventConfig(GovernanceModel):
    """全局事件配置（版本化）。event_id 全局唯一；priority 允许并列。"""

    version: int = Field(ge=1)
    data_marker: DataMarker = "synthetic"
    events: list[GlobalEventDef] = Field(min_length=1)

    def model_post_init(self, __context) -> None:  # noqa: D105
        ids = [e.event_id for e in self.events]
        if len(ids) != len(set(ids)):
            raise DialogueGovernanceError(
                RESOLUTION_FAILED, "全局事件配置存在重复 event_id")


class GlobalEventSystem:
    """确定性全局事件识别器：命中即候选（不裁决，裁决在包装器内）。"""

    def __init__(self, config: GlobalEventConfig) -> None:
        self.config = config

    def evaluate(self, utterance: str) -> list[dict]:
        hits = []
        for event in self.config.events:
            best = None
            evidences = []
            for pattern in event.patterns:
                match = re.search(pattern.pattern, utterance)
                if match:
                    evidences.append(pattern.evidence or pattern.pattern)
                    if best is None or pattern.confidence > best:
                        best = pattern.confidence
            if best is not None:
                hits.append({
                    "event_id": event.event_id,
                    "priority": event.priority,
                    "confidence": best,
                    "evidence": "、".join(evidences),
                    "action": event.action,
                    "node_id": event.node_id,
                    "cluster_id": event.cluster_id,
                    "profile_tag": event.profile_tag,
                })
        hits.sort(key=lambda h: (-h["priority"], h["event_id"]))
        return hits


class InterruptedDecisionRecord(DecisionRecord):
    """中断轮决策记录：在 FEAT-002 决策记录上扩展事件与被中断策略字段。"""

    event: dict | None = None
    interrupted: dict | None = None


class InterruptEngine:
    """中断引擎：事件求值 + decide_with_interrupts 短路包装器。"""

    def __init__(self, config: GlobalEventConfig) -> None:
        self.config = config
        self.system = GlobalEventSystem(config)

    @staticmethod
    def pinned_node_version(binding, node_id: str) -> Optional[int]:
        """沿运行绑定的 Manifest 解析事件处置节点的精确版本（失败关闭）。"""
        for node_ref in binding.manifest.node_refs:
            if node_ref.node_id == node_id:
                return node_ref.version
        return None

    def decide_with_interrupts(
            self, manager: RunManager, engine: IntentSystem,
            config: IntentSystemConfig, memory: RunMemory, binding,
            stage: str, utterance: str,
            variables: dict | None = None) -> DecisionRecord:
        """未命中全局事件 → 原样委托 FEAT-002 决策；命中 → 短路中断处置。"""
        hits = self.system.evaluate(utterance)
        if not hits:
            return decide(manager, engine, config, memory, binding, stage,
                          utterance, variables=variables)
        return self._interrupt(manager, binding, stage, utterance, hits,
                               engine, memory, variables)

    # -- 中断处置 ------------------------------------------------------------

    def _interrupt(self, manager: RunManager, binding, stage: str,
                   utterance: str, hits: list[dict], engine: IntentSystem,
                   memory: RunMemory, variables: dict | None) \
            -> InterruptedDecisionRecord:
        event = hits[0]
        others = [
            {"event_id": h["event_id"], "reason": "priority_lower"}
            for h in hits[1:]
        ]
        # 被中断的常规策略：完整记录原态势（胜出意图与候选），不执行
        situation = build_situation_record(engine, utterance, stage, memory)
        interrupted = {
            "winner_intent": situation.get("winner_intent", ""),
            "candidates": situation.get("candidates", []),
            "action": situation.get("action", "clarify"),
        }
        # 事件命中同样更新记忆（画像累积 + 重置无命中计数）
        memory.note_hit(event.get("profile_tag", "default"))

        node_version = self.pinned_node_version(binding, event["node_id"])
        if node_version is None:
            raise DialogueGovernanceError(
                RESOLUTION_FAILED,
                f"事件 {event['event_id']} 的处置节点 "
                f"{event['node_id']} 不在运行依赖快照内（失败关闭）")
        node_ref = NodeRef(node_id=event["node_id"], version=node_version)
        node_record = manager.store.get("node", node_ref.node_id,
                                        node_ref.version)
        if event["action"] not in node_record.get("actions", []):
            raise DialogueGovernanceError(
                RESOLUTION_FAILED,
                f"事件 {event['event_id']} 的处置动作与节点能力不一致")
        pool = []
        for ref in node_record.get("asset_refs", []):
            try:
                script_record = manager.store.get("script", ref["asset_id"],
                                                  ref["version"])
            except DialogueGovernanceError:
                continue
            if script_record.get("action") != event["action"]:
                continue
            if script_record.get("cluster_id") != event["cluster_id"]:
                continue
            pool.append(script_record)
        if not pool:
            raise DialogueGovernanceError(
                RESOLUTION_FAILED,
                f"事件 {event['event_id']} 无可用处置话术")
        pool.sort(key=lambda s: s["script_id"])
        chosen = pool[0]

        outcome = gate_output_checked(manager, GateRequest.model_validate({
            "run_id": binding.run_id,
            "node_ref": {"node_id": node_ref.node_id,
                         "version": node_ref.version},
            "script_ref": {"asset_id": chosen["script_id"],
                           "version": chosen["version"], "kind": "script"},
            "variables": _variables_for_script(manager, chosen,
                                               dict(variables or {})),
            "basis": f"global_interrupt:{event['event_id']}",
        }))
        if outcome["outcome"] == "released":
            memory.note_said(chosen["script_id"])

        candidates = [{
            "script_id": s["script_id"], "version": s["version"],
            "usage": s.get("usage", "first"),
            "profile_tags": s.get("profile_tags", ["default"]),
            "reason": "selected" if s["script_id"] == chosen["script_id"]
            else "low_rank"}
            for s in sorted(pool, key=lambda s: s["script_id"])]

        return InterruptedDecisionRecord(
            run_id=binding.run_id, stage=stage, utterance=utterance,
            action=event["action"], winner_intent="",
            ignored_intents=others, unmatched=False,
            multi_intent=len(hits) > 1, consecutive_unmatched=0,
            candidates=candidates,
            chosen_script_ref={"asset_id": chosen["script_id"],
                               "version": chosen["version"], "kind": "script"},
            no_alternative=False, gate=outcome,
            event={"event_id": event["event_id"],
                   "priority": event["priority"],
                   "evidence": event["evidence"]},
            interrupted=interrupted)


def build_situation_record(engine: IntentSystem, utterance: str, stage: str,
                           memory: RunMemory) -> dict:
    """被中断常规策略的审计快照（复用 FEAT-002 态势构建，只取记录字段）。"""
    from .situation import build_situation
    situation = build_situation(engine, utterance, stage,
                                memory.consecutive_unmatched)
    winner = situation.winner or {}
    return {
        "winner_intent": winner.get("intent_id", ""),
        "candidates": situation.candidates,
        "action": winner.get("action", "clarify"),
    }


def load_global_events(path: Path) -> GlobalEventSystem:
    """从 JSON 文件加载全局事件配置。"""
    payload = json.loads(Path(path).read_text(encoding="utf-8"))
    return InterruptEngine(GlobalEventConfig.model_validate(payload))
