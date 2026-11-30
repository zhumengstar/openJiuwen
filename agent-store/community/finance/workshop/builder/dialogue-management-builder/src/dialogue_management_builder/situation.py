"""对话态势构建（FEAT-002 US-201/203）：候选裁决与 unmatched 计数。

裁决规则（owner 已确认）：
1. 单一候选且置信度 ≥ 强意图阈值 → 该意图胜出（strong_resolved）；
2. 多候选 → 按业务配置 priority 裁决：高优先级者为本次意图，低者记录
   ``priority_lower`` 忽略（即使低者置信度更高）；最高优先级并列 → 无法裁决，
   交由安全澄清；
3. 仅弱候选（全部低于阈值）且无法按优先级裁决 → 安全澄清；
4. 零候选 → ``unmatched``；连续计数由记忆层维护，达到阈值触发安全挂断。
"""

from __future__ import annotations

from typing import Optional

from pydantic import Field

from .intent_system import IntentSystem
from .models import GovernanceModel


class ConversationSituation(GovernanceModel):
    """一轮对话的独立态势快照（不隶属任何状态图节点）。"""

    stage: str = Field(min_length=1)
    candidates: list[dict] = Field(default_factory=list)
    winner: Optional[dict] = None
    ignored: list[dict] = Field(default_factory=list)
    unmatched: bool = False
    multi_intent: bool = False
    strong_resolved: bool = False
    consecutive_unmatched: int = Field(ge=0, default=0)


def build_situation(engine: IntentSystem, utterance: str, stage: str,
                    consecutive_unmatched: int) -> ConversationSituation:
    """从用户话语构建态势快照（裁决归属；计数由调用方经记忆维护后传入）。"""
    candidates = engine.evaluate(utterance)
    if not candidates:
        return ConversationSituation(
            stage=stage, candidates=[], winner=None, ignored=[],
            unmatched=True, multi_intent=False, strong_resolved=False,
            consecutive_unmatched=consecutive_unmatched)

    multi = len(candidates) >= 2
    ordered = sorted(candidates, key=lambda c: (-c["priority"], -c["confidence"],
                                                c["intent_id"]))
    threshold = engine.config.strong_intent_threshold
    if not multi and ordered[0]["confidence"] < threshold:
        # 单一弱候选：不足以强意图推进 → 安全澄清（候选保留）
        return ConversationSituation(
            stage=stage, candidates=candidates, winner=None, ignored=[],
            unmatched=False, multi_intent=False, strong_resolved=False,
            consecutive_unmatched=consecutive_unmatched)
    if multi and ordered[0]["priority"] == ordered[1]["priority"]:
        # 最高优先级并列：无法裁决 → 安全澄清，候选全保留
        return ConversationSituation(
            stage=stage, candidates=candidates, winner=None, ignored=[],
            unmatched=False, multi_intent=True, strong_resolved=False,
            consecutive_unmatched=consecutive_unmatched)

    winner = ordered[0]
    ignored = [
        {"intent_id": c["intent_id"], "confidence": c["confidence"],
         "reason": "priority_lower"}
        for c in ordered[1:]
    ] if multi else []
    strong = winner["confidence"] >= engine.config.strong_intent_threshold
    return ConversationSituation(
        stage=stage, candidates=candidates, winner=winner, ignored=ignored,
        unmatched=False, multi_intent=multi, strong_resolved=strong,
        consecutive_unmatched=consecutive_unmatched)
