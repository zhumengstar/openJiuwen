# -*- coding: utf-8 -*-
"""EvaluationProtocol 完整合同（REQ-0056/0057，规格 §12.3—12.4）。

协议是完整、版本化、经批准的实体，不只一个"最小样本数"。
min_N 严格整数校验；内容变化产生新 revision/hash 并重新批准。
"""
from __future__ import annotations

import hashlib
import json
from typing import Any

from pydantic import BaseModel, Field, field_validator, model_validator

PROTOCOL_SCHEMA_VERSION = "pba-protocol-1"


def canonical_hash(obj: Any) -> str:
    return "sha256:" + hashlib.sha256(
        json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    ).hexdigest()


class ProtocolScope(BaseModel):
    """范围条件：匹配=交集（REQ-0057）。"""

    run_ids: list[str] = Field(default_factory=list)  # 空=不限
    task_suites: list[str] = Field(default_factory=list)  # Run 冻结 suite 匹配
    domains: list[str] = Field(default_factory=list)
    populations: list[str] = Field(default_factory=list)
    time_from: str = ""
    time_to: str = ""
    data_cutoff: str = ""


class ImprovementThreshold(BaseModel):
    """R15 §4.3：结构化批准改善阈值（协议侧可机读准则）。

    direction=decrease：指标下降为改善方向；min_abs_change：|配对差| 须 ≥ 该值
    才判 improved（R15 反例：协议要求至少减少 20 分钟，差 -15 不能判 improved）。
    """

    direction: str = Field(pattern="^(decrease|increase)$")
    min_abs_change: float = Field(ge=0)

    @field_validator("min_abs_change", mode="before")
    @classmethod
    def _finite_change(cls, v):
        if isinstance(v, bool):
            raise ValueError("min_abs_change 必须是有限数值，收到布尔值")
        if isinstance(v, float) and (v != v or v in (float("inf"), float("-inf"))):
            raise ValueError(f"min_abs_change 必须是有限数值，收到 {v!r}")
        return v


class BaselineComparison(BaseModel):
    baselines: list[str] = Field(min_length=2)  # 如 ["B0","B4"]
    primary_metrics: list[str] = Field(min_length=1)
    secondary_metrics: list[str] = Field(default_factory=list)
    hard_gates: list[str] = Field(default_factory=list)
    tolerances: dict[str, float] = Field(default_factory=dict)
    non_inferiority_margin: float | None = None
    improvement_criteria: str = ""
    # R15 §4.3：结构化改善阈值（按指标）。发布消费端优先按此判定 improved；
    # 自由文本 improvement_criteria 无结构化阈值时，文本规则不可机读执行，
    # improved/not_improved 判定按 unsupported 处理（不替换为内置符号判断）。
    improvement_thresholds: dict[str, ImprovementThreshold] = Field(default_factory=dict)

    @model_validator(mode="after")
    def _threshold_keys_approved(self) -> "BaselineComparison":
        """R16 §4.3-2：阈值 key 必须属于批准的 primary+secondary 指标。

        未批准指标的阈值不能进入协议（一个 secondary 的阈值不能替代
        另一个 primary 的规则——创建/批准阶段即拒绝，消费端 fail closed）。
        """
        approved = set(self.primary_metrics) | set(self.secondary_metrics)
        unknown = sorted(set(self.improvement_thresholds) - approved)
        if unknown:
            raise ValueError(
                f"improvement_thresholds 含未批准指标 {unknown}；阈值 key 必须属于 "
                f"primary_metrics+secondary_metrics（当前批准集合：{sorted(approved)}）"
            )
        return self


class StatisticsPlan(BaseModel):
    independent_unit: str = "client"  # client / client-task
    clustering: str = ""
    pairing: str = ""
    missing_rule: str = ""
    exclusion_rules: list[str] = Field(default_factory=list)
    min_n: int = Field(ge=1)  # 严格整数：字段类型即合同
    power_basis: str = ""

    @field_validator("min_n", mode="before")
    @classmethod
    def _strict_int(cls, v):
        """REQ-0056：3.9/true/null/字符串"3"不能隐式转换。"""
        if isinstance(v, bool):
            raise ValueError("min_n 必须是严格整数，收到布尔值")
        if isinstance(v, float) and not v.is_integer():
            raise ValueError(f"min_n 必须是严格整数，收到 {v}")
        if isinstance(v, str):
            raise ValueError(f"min_n 必须是严格整数，收到字符串 {v!r}")
        return v


class AdjudicationPolicy(BaseModel):
    standard: str = ""
    required_approvals: list[str] = Field(default_factory=list)  # 审批角色/主体
    conflict_of_interest_rule: str = ""


class EvaluationProtocol(BaseModel):
    """REQ-0056 完整协议实体。"""

    schema_version: str = PROTOCOL_SCHEMA_VERSION
    protocol_id: str = Field(min_length=1)
    revision: int = Field(ge=1)
    trial_id: str = Field(min_length=1)
    initiator: str = Field(min_length=1)
    scope: ProtocolScope
    comparison: BaselineComparison
    statistics: StatisticsPlan
    sampling: str = ""
    task_composition: str = ""
    difficulty_order_control: str = ""
    data_sources: list[str] = Field(default_factory=list)
    data_mode: str = "synthetic"
    adjudication: AdjudicationPolicy = Field(default_factory=AdjudicationPolicy)
    notes: str = ""

    @model_validator(mode="after")
    def _check(self) -> "EvaluationProtocol":
        if self.schema_version != PROTOCOL_SCHEMA_VERSION:
            raise ValueError(f"schema_version 必须是 {PROTOCOL_SCHEMA_VERSION}")
        for b in self.comparison.baselines:
            if b not in ("B0", "B1", "B2", "B3", "B4"):
                raise ValueError(f"baseline 必须是 B0—B4，当前 {b}")
        return self

    def content_hash(self) -> str:
        """canonical 内容摘要（审批前计算并固化，改内容必须新 revision）。"""
        return canonical_hash(self.model_dump(exclude={"revision"}))


def scope_matches_protocol(
    protocol: EvaluationProtocol,
    run_suites: set[str],
    run_id: str,
    domain: str = "",
    population: str = "",
) -> tuple[bool, str]:
    """REQ-0057 范围交集：所有给出条件都必须满足；run 匹配不豁免 domain/population。

    run_suites 来自 Run 冻结快照（不是当前数据集动态分类）。
    未知范围（空 scope 全字段）→ 待建立（不视为匹配）。
    """
    s = protocol.scope
    if not any([s.run_ids, s.task_suites, s.domains, s.populations]):
        return False, "协议范围为空（全局范围必须明确批准），待建立"
    if s.run_ids and run_id not in s.run_ids:
        return False, f"run {run_id} 不在协议 run 范围"
    if s.task_suites and not (run_suites & set(s.task_suites)):
        return False, f"run 冻结 suite {sorted(run_suites)} 与协议 task_suites {s.task_suites} 无交集"
    if s.domains and domain not in s.domains:
        return False, f"domain {domain!r} 不在协议范围（run 匹配不豁免 domain）"
    if s.populations and population not in s.populations:
        return False, f"population {population!r} 不在协议范围"
    return True, "匹配"
