"""版本化意图体系（FEAT-002）：配置加载与确定性话语匹配。

每个意图声明：业务优先级（priority，越大越高）、触发正则及各自置信度、
映射的沟通动作、允许话术簇、命中所累积的画像标签。多意图归属由
priority 裁决（见 situation.py），本模块只产出候选。
"""

from __future__ import annotations

import json
import re
from pathlib import Path

from pydantic import Field

from .errors import DialogueGovernanceError, RESOLUTION_FAILED
from .models import DataMarker, GovernanceModel


class IntentPattern(GovernanceModel):
    """触发模式：正则 + 该模式命中时的置信度。"""

    pattern: str = Field(min_length=1)
    confidence: float = Field(ge=0, le=1)
    evidence: str = ""


class IntentDef(GovernanceModel):
    """意图定义：priority 越大优先级越高；多意图归属按它裁决。"""

    intent_id: str = Field(min_length=1)
    priority: int
    action: str = Field(min_length=1)
    cluster_id: str = Field(min_length=1)
    profile_tag: str = "default"
    patterns: list[IntentPattern] = Field(min_length=1)


class IntentSystemConfig(GovernanceModel):
    """意图体系配置（版本化）。priority 全局唯一，保证裁决确定性。"""

    version: int = Field(ge=1)
    strong_intent_threshold: float = Field(default=0.8, ge=0, le=1)
    max_consecutive_unmatched: int = Field(default=2, ge=1)
    data_marker: DataMarker = "synthetic"
    intents: list[IntentDef] = Field(min_length=1)

    def model_post_init(self, __context) -> None:  # noqa: D105
        ids = [i.intent_id for i in self.intents]
        if len(ids) != len(set(ids)):
            raise DialogueGovernanceError(
                RESOLUTION_FAILED, "意图体系配置存在重复 intent_id")
        # 注意：priority 允许并列（并列 = 无法裁决 → 安全澄清，见 situation.py）


class IntentSystem:
    """确定性意图识别器：对话语求值并产出候选（不裁决归属）。"""

    def __init__(self, config: IntentSystemConfig) -> None:
        self.config = config

    def evaluate(self, utterance: str) -> list[dict]:
        """返回按 (priority 降序, confidence 降序, intent_id) 排序的候选列表。"""
        candidates = []
        for intent in self.config.intents:
            best = None
            evidences = []
            for pattern in intent.patterns:
                match = re.search(pattern.pattern, utterance)
                if match:
                    evidences.append(pattern.evidence or pattern.pattern)
                    if best is None or pattern.confidence > best:
                        best = pattern.confidence
            if best is not None:
                candidates.append({
                    "intent_id": intent.intent_id,
                    "confidence": best,
                    "evidence": "、".join(evidences),
                    "priority": intent.priority,
                    "action": intent.action,
                    "cluster_id": intent.cluster_id,
                    "profile_tag": intent.profile_tag,
                })
        candidates.sort(key=lambda c: (-c["priority"], -c["confidence"],
                                       c["intent_id"]))
        return candidates


def load_intent_system(path: Path) -> IntentSystem:
    """从 JSON 文件加载意图体系配置。"""
    payload = json.loads(Path(path).read_text(encoding="utf-8"))
    return IntentSystem(IntentSystemConfig.model_validate(payload))
