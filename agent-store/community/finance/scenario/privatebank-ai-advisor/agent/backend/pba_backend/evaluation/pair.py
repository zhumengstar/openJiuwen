# -*- coding: utf-8 -*-
"""Pair 采集与独立裁决合同（REQ-0048/0050，规格 §11.3—11.4）。

真实 Pair：修订/hash、双方产物/资料/计时、采集者、身份映射、信息截止和独立裁决。
裁决人不得是该对采集/作业责任人；意见 append-only；"最后一条yes"不能擦除未解决的no。
"""
from __future__ import annotations

from pydantic import BaseModel, Field, model_validator

from .protocol import canonical_hash

PAIR_SCHEMA_VERSION = "pba-pair-1"

# 计时五分项（REQ-0048）
TIMING_KEYS = ("human_active_time", "human_review_time", "waiting_time", "end_to_end_time", "system_latency")
# 人力分项（避免重复计数：active+review ≤ end_to_end）
HUMAN_TIMING_KEYS = ("human_active_time", "human_review_time")
TIMING_TOLERANCE = 1.05  # 分项和 ≤ 端到端×容差（毫秒对齐误差）

ADJUDICATION_DECISIONS = ("yes", "no", "disputed", "arbitrated_yes", "arbitrated_no")
TIMING_UNITS = "minutes"


class TimingRecord(BaseModel):
    """计时五分项 + 补录校验（REQ-0048）。"""

    human_active_time: float = Field(ge=0)
    human_review_time: float = Field(ge=0)
    waiting_time: float = Field(ge=0)
    end_to_end_time: float = Field(ge=0)
    system_latency: float = Field(ge=0)
    manual_entries: list[dict] = Field(default_factory=list)  # 补录：{key, source, reason, amount}
    # FEAT-20261020-11（R03/F08）：测量来源留痕——stopwatch=现场计时 / external_import=经核验外部工时 / manual_estimate=人工估算（需理由）
    source: str = Field(default="stopwatch", pattern="^(stopwatch|external_import|manual_estimate)$")
    note: str = ""

    @model_validator(mode="after")
    def _check_no_double_counting(self) -> "TimingRecord":
        # 人工估算必须有说明依据（来源注释"manual_estimate=人工估算（需理由）"的落地校验）
        if self.source == "manual_estimate" and not self.note.strip():
            raise ValueError("manual_estimate 人工估算必须提供 note 说明估算依据")
        # R05 §4.6：端到端为 0 却有人力分项 > 0 —— 视为漏采端到端，不接受
        # （旧逻辑只在 end_to_end>0 时校验一致性，active=30/review=10/e2e=0 会漏过）
        human_sum = self.human_active_time + self.human_review_time
        if self.end_to_end_time <= 0 and human_sum > 0:
            raise ValueError(
                f"端到端时长为 0 但人力分项合计 {human_sum} > 0（分钟）；端到端未采集时不得提交人力工时"
            )
        # 人力分项之和不得超过端到端×容差（避免人力分项重复计数）
        if self.end_to_end_time > 0 and human_sum > self.end_to_end_time * TIMING_TOLERANCE:
            raise ValueError(
                f"人力分项重复计数：active+review={human_sum} 超过 end_to_end={self.end_to_end_time}×{TIMING_TOLERANCE}"
            )
        for entry in self.manual_entries:
            for k in ("key", "source", "reason", "amount"):
                if k not in entry:
                    raise ValueError(f"补录必须含 {k}（来源/原因不可缺）")
            if entry["key"] not in TIMING_KEYS:
                raise ValueError(f"补录 key 必须是 {TIMING_KEYS} 之一")
        return self


class PairArtifactRefs(BaseModel):
    """双方产物/资料引用（同客户同任务同截止配对，REQ-0047）。"""

    baseline_artifacts: dict[str, list[str]]  # 如 {"B0": ["ref1"], "B4": ["ref2"]}
    material_refs: list[str] = Field(default_factory=list)

    @model_validator(mode="after")
    def _check(self) -> "PairArtifactRefs":
        if len(self.baseline_artifacts) < 2:
            raise ValueError("配对至少两个 baseline 的产物引用")
        for b, refs in self.baseline_artifacts.items():
            if b not in ("B0", "B1", "B2", "B3", "B4"):
                raise ValueError(f"baseline 必须是 B0—B4，当前 {b}")
            if not refs:
                raise ValueError(f"baseline {b} 产物引用不能为空")
        return self


class PairContent(BaseModel):
    """Pair 修订内容：hash 覆盖全部关键字段；新修订不能沿用旧裁决（REQ-0050）。"""

    schema_version: str = PAIR_SCHEMA_VERSION
    client_mapping_ref: str = Field(min_length=1)
    task_binding: dict = Field(default_factory=dict)
    info_cutoff: str = Field(min_length=1)
    artifacts: PairArtifactRefs
    # R02/UX09：计时未采集就是 None（不填默认值）；正式资格由 pair_eligibility 阻断
    timing: TimingRecord | None = None
    # FEAT-20261020-11（R03/F08）：B0/B4 分别计时——人工原流程（B0）与 AI 辅助人工+复核（B4）
    # 各自独立测量记录；提供本字段时正式资格要求 B0 与 B4 两套齐备（timing 旧单套字段保留兼容）。
    timing_by_baseline: dict[str, TimingRecord] | None = None

    @model_validator(mode="after")
    def _check_timing_by_baseline(self) -> "PairContent":
        if self.timing_by_baseline:
            for b in self.timing_by_baseline:
                if b not in ("B0", "B4"):
                    raise ValueError(f"timing_by_baseline 键必须是 B0/B4，当前 {b}")
        return self

    def content_hash(self) -> str:
        return canonical_hash(self.model_dump())


class PairAdjudication(BaseModel):
    """独立裁决（append-only）：裁决人≠采集者；正反意见与争议保留。"""

    adjudicator: str
    decision: str
    reason: str = Field(min_length=1)
    role: str = ""
    at: str = ""

    @model_validator(mode="after")
    def _check(self) -> "PairAdjudication":
        if self.decision not in ADJUDICATION_DECISIONS:
            raise ValueError(f"裁决必须是 {ADJUDICATION_DECISIONS}，当前 {self.decision}")
        return self


def pair_eligibility(
    pair_revision: int,
    adjudications: list[PairAdjudication],
    collector: str,
    min_n: int,
    current_n: int,
    synthetic: bool = True,
    timing: dict | None = None,
    timing_by_baseline: dict | None = None,
) -> dict:
    """Pair 正式资格计算（REQ-0050/0059）：

    - 裁决人不得是采集者（同人裁决视为无效并标记）。
    - 同修订存在未解决 no/disputed → 不 eligible（后到 yes 不擦除 no）。
    - 新修订裁决表必须只含该修订裁决（调用方保证，本函数不跨修订聚合）。
    - min_N 先参与：批准 min_N 下 N 不足 → not_established。
    - synthetic pair 不进正式分子。
    - R02/UX09：计时未采集（timing=None）→ 阻断（不采信任何默认耗时）。
    - FEAT-20261020-11（R03/F08）：采用 timing_by_baseline 时，B0 与 B4 必须两套齐备；
      缺任一侧即 timing_not_collected 阻断（人工原流程与 AI 辅助流程不能互相替代测量）。
    - FEAT-20261020-12（R05 §4.6）：旧单套 timing 保留可读，但永远不能作为 B0/B4 正式
      成对计时——输出 legacy_incomplete 阻断；正式资格只认 timing_by_baseline 两侧齐备。
    """
    reasons: list[dict] = []
    if timing_by_baseline is not None:
        missing = [b for b in ("B0", "B4") if not timing_by_baseline.get(b)]
        if missing:
            reasons.append(
                {
                    "code": "timing_not_collected",
                    "severity": "blocking",
                    "detail": f"B0/B4 分别计时缺失：{missing}；人工原流程与 AI 辅助流程须各自测量，不接受单套替代",
                }
            )
    elif timing is not None:
        reasons.append(
            {
                "code": "legacy_incomplete",
                "severity": "blocking",
                "detail": "旧单套 timing 不能作为 B0/B4 正式成对计时（legacy_incomplete）；须分别测量 B0 与 B4 后以 timing_by_baseline 提交",
            }
        )
    else:
        reasons.append(
            {
                "code": "timing_not_collected",
                "severity": "blocking",
                "detail": "计时未采集（null/未建立）；未采集不得进入正式资格，不接受默认值",
            }
        )
    effective = [a for a in adjudications if a.adjudicator != collector]
    invalid_same_person = [a for a in adjudications if a.adjudicator == collector]
    if invalid_same_person:
        reasons.append({"code": "adjudicator_is_collector", "severity": "blocking",
                       "detail": f"采集者自裁 {len(invalid_same_person)} 条无效"})
    if not effective:
        reasons.append({"code": "no_independent_adjudication", "severity": "blocking", "detail": "无有效独立裁决"})
    else:
        unresolved = [a for a in effective if a.decision in ("no", "disputed")]
        if unresolved:
            reasons.append(
                {
                    "code": "unresolved_negative_or_disputed",
                    "severity": "blocking",
                    "detail": f"存在未解决 no/disputed {len(unresolved)} 条（最后一条 yes 不能擦除）",
                }
            )
        else:
            approved = [a for a in effective if a.decision in ("yes", "arbitrated_yes")]
            if not approved:
                reasons.append({"code": "no_positive_adjudication",
                               "severity": "blocking", "detail": "无 yes/arbitrated_yes"})
    if current_n < min_n:
        reasons.append({"code": "sample_below_min_n", "severity": "blocking",
                       "detail": f"N={current_n} < 批准 min_N={min_n}"})
    if synthetic:
        reasons.append({"code": "synthetic_pair", "severity": "blocking", "detail": "synthetic 演示 Pair 不进入正式分子/分母"})
    formal_eligible = not any(r["severity"] == "blocking" for r in reasons)
    status = "qualified" if formal_eligible else "not_established"
    return {
        "entity_ref": f"pair@r{pair_revision}",
        "status": status,
        "formal_eligible": formal_eligible,
        "reasons": reasons,
        "counts": {
            "adjudications_total": len(adjudications),
            "effective": len(effective),
            "invalid_same_person": len(invalid_same_person),
        },
        "checked_min_n": min_n,
    }
