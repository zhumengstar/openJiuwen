"""领域契约值对象：供纯 Reducer/Validator 使用，不依赖 ORM 或网络。"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime
from typing import Any


@dataclass(frozen=True)
class AssertionView:
    id: str
    topic: str
    speaker: str
    subject_ref: str
    predicate: str
    object_ref: str
    polarity: str
    assertion_type: str
    condition_text: str = ""
    condition_resolved: bool = True
    confidence: float | None = None
    evidence_id: str = ""
    evidence_time: datetime | None = None
    # 意图 C 独立时态窗口（业务适用/系统获知；None=未知）。
    # Reducer 的 S 窗口仍按政策 TTL 从证据时间起算，C 窗口独立表达，
    # C 到期不等于 S 到期；不据此改写既有窗口裁决。
    valid_from: datetime | None = None
    valid_to: datetime | None = None
    known_from: datetime | None = None
    known_to: datetime | None = None
    sequence_no: int = 0
    source_namespace: str = ""
    # 来源身份（STATE-07）：namespace 只是来源域，
    # 可信顺序的边界是"同一事件/纪要"（sequence_no）；同 namespace 不同事件
    # 的同时点冲突顺序仍未知，须进入复核而非按到达先后裁决。
    source_event_id: str = ""


@dataclass(frozen=True)
class StateView:
    id: str
    state_key: str
    status: str
    verification: str
    valid_from: datetime
    valid_to: datetime | None
    commit_revision: int
    value: dict[str, Any] = field(default_factory=dict)


@dataclass(frozen=True)
class WatermarkView:
    basis_time: datetime
    decision_type: str


@dataclass(frozen=True)
class IntentPolicy:
    """意图状态政策（可配置）。"""

    policy_id: str = "intent_ttl"
    version: int = 1
    ttl_days: int = 30  # 历史示例，可配置；非所有类型同一 TTL
    review_ttl_days: int = 14
    # 注册目录中 approved 标签的 ttl_hours
    # 覆盖政策默认 ttl_days（None 表示未配置，走政策默认）
    tag_ttl_hours: int | None = None


@dataclass(frozen=True)
class CandidateBatch:
    """一次归约的全部输入（含完整度）。"""

    customer_id: str
    state_key: str
    state_type: str
    assertions: tuple[AssertionView, ...]
    existing_active: StateView | None
    watermark: WatermarkView | None
    coverage_complete: bool
    as_of: datetime
    source_order_known: bool = True
    correct_invalid_evidence: dict[str, Any] | None = None
