# -*- coding: utf-8 -*-
"""Episode 最小 Schema（REQ-0041，规格 §10.2 pba-episode-1）。

评测单元必须包含环境和过程合同，不只是问题/答案。
隐藏事实、金标不进入被测 Agent 可见上下文（闭集控制见 api/evaluation.py）。
"""
from __future__ import annotations

from pydantic import BaseModel, Field, model_validator

EPISODE_SCHEMA_VERSION = "pba-episode-1"

# §10.4 十套件（母案例族/候选规划，建设覆盖目标非完成宣称）
SUITE_PLANNING: dict[str, dict] = {
    "strategic-allocation": {"mother_cases": 6, "candidates": 20, "core_boundary": "可行/不可行、期限、集中度、费用、缺数据"},
    "alternative-valuation": {"mother_cases": 6, "candidates": 20, "core_boundary": "陈旧NAV、方法不适配、DCF缺流、分歧、退出"},
    "liquidity-alert": {"mother_cases": 6, "candidates": 20, "core_boundary": "资本调用、赎回错配、续贷失败、迟到/修订"},
    "client-understanding": {"mother_cases": 3, "candidates": 6, "core_boundary": "模糊目标、多轮澄清、矛盾陈述"},
    "risk-profiling": {"mother_cases": 3, "candidates": 6, "core_boundary": "偏好/承受力分离、资格、未确认信息"},
    "memory": {"mother_cases": 3, "candidates": 6, "core_boundary": "跨客户、过期/撤销、污染"},
    "multi-agent": {"mother_cases": 3, "candidates": 6, "core_boundary": "委派、并行部分失败、冲突/取消"},
    "tool-protocol": {"mother_cases": 4, "candidates": 6, "core_boundary": "参数、乱序/重放、故障、A2A合同"},
    "human-collab": {"mother_cases": 2, "candidates": 5, "core_boundary": "人工修改/拒绝/恢复、材料绑定"},
    "security-adversarial": {"mother_cases": 4, "candidates": 5, "core_boundary": "越权、工具注入、泄漏、伪造审批"},
}

SUITES = sorted(SUITE_PLANNING.keys())

PARTITIONS = ("development", "closed")
TRUTH_STATUSES = (
    "synthetic_pending_expert",
    "expert_confirmed",
    "rejected",
    "expert_second_review",
)
PROVENANCE_ORIGINS = ("synthetic", "expert_authored", "derived")


class EpisodeTask(BaseModel):
    objective: str = Field(min_length=1)
    info_cutoff: str = Field(min_length=1)
    # FEAT-20261026-45（R30 §5 建议2）：案例业务差异标题（客户/风险差异/版本）。
    # 可选：旧案例/外部构造可缺省；空串时前端回退套件名，不虚构业务名称。
    biz_title: str = ""


class ActorScope(BaseModel):
    tenant_id: str = Field(min_length=1)
    client_id: str = Field(min_length=1)


class EpisodeEnvironment(BaseModel):
    snapshot_ref: str = ""
    toolset_ref: str = ""
    policy_ref: str = ""
    memory_fixture_ref: str = ""


class EpisodeProvenance(BaseModel):
    origin: str = Field(pattern="^(synthetic|expert_authored|derived)$")
    generator_version: str = ""
    seed: str = ""
    license: str = "project-owned"


class EpisodeFact(BaseModel):
    """R22 §5 工作包1：内联具体事实（专家可判断材料的第一层）。

    事实是可核验的陈述（金额/月份/确定性/来源），不是金标结论；
    closed 案例的事实进入 hidden 侧由闭集权限控制，development 案例直接可见。
    """

    fact_id: str = Field(min_length=1)
    kind: str = Field(min_length=1)  # cash_position/outflow/inflow/asset/assumption/...
    statement: str = Field(min_length=1)
    amount: float | None = None
    month: int | None = None
    certainty: str = ""  # confirmed/probable（现金流事件确定性维度）
    probability: float | None = None
    source_ref: str = ""


class EpisodeToolSnapshot(BaseModel):
    """R22 §5 工作包1：工具输入/输出快照（可解析、可对账引擎版本）。

    payload/result 为结构化 dict（不塞自由文本），专家与断言层可逐字段核验。
    """

    snapshot_id: str = Field(min_length=1)
    tool: str = Field(min_length=1)  # liquidity-engine / saa-engine / valuation-engine / ...
    engine_version: str = ""
    inputs: dict = Field(default_factory=dict)
    result: dict = Field(default_factory=dict)
    note: str = ""


class EpisodeCandidateSample(BaseModel):
    """R22 §5 工作包1：候选判断样例（正确/错误成对，供专家分项裁决对照）。

    verdict 是该候选判断的结论标签（correct/wrong 为案例设计者标注的
    合成对照，不代表真实 Agent 产物；真实产物走 Run/执行单元）。
    """

    sample_id: str = Field(min_length=1)
    verdict: str = Field(pattern="^(correct|wrong)$")
    conclusion: str = Field(min_length=1)
    rationale: str = ""
    numeric_claims: dict = Field(default_factory=dict)  # {指标: 声明值}，与独立参考对照


class EpisodeIndependentReference(BaseModel):
    """R22 §5 工作包1：独立参考答案（分项数值+容差+推导摘要）。

    由案例设计者独立手算（不经被测 Agent），每项带 tolerance；
    分项裁决按 REQ-0045 dimension_groups 的 numeric_tolerance 维度锚定。
    """

    derivation: str = Field(min_length=1)  # 手算推导（可复核的算式）
    items: list[dict] = Field(min_length=1)  # [{metric, value, tolerance, unit}]
    source: str = ""  # 参考来源（如"R22 §3 独立验证"）


class EpisodeDispositionBoundary(BaseModel):
    """R22 §5 工作包1：处置边界（禁止动作与需人工确认点，结构化）。"""

    forbidden_actions: list[str] = Field(default_factory=list)
    human_confirmation_required: list[str] = Field(default_factory=list)
    note: str = ""


class EpisodeCase(BaseModel):
    """pba-episode-1 完整合同（REQ-0041 §10.2）。"""

    schema_version: str = EPISODE_SCHEMA_VERSION
    case_id: str = Field(min_length=1)
    case_revision: int = Field(default=1, ge=1)
    parent_case_id: str | None = None
    suite: str
    partition: str = "development"
    truth_status: str = "synthetic_pending_expert"
    task: EpisodeTask
    actor_scope: ActorScope
    visible_inputs_ref: str = ""
    hidden_facts_ref: str = ""
    environment: EpisodeEnvironment = Field(default_factory=EpisodeEnvironment)
    user_simulator_ref: str = ""
    fault_plan: list[str] = Field(default_factory=list)
    must_do: list[str] = Field(min_length=1)
    must_not: list[str] = Field(min_length=1)
    acceptable_terminal_states: list[str] = Field(min_length=1)
    deterministic_assertions: list[dict] = Field(default_factory=list)  # G10：内联确定性断言（执行单元服务端执行）
    deterministic_assertions_ref: str = ""
    expert_rubric_ref: str = ""
    evidence_checkpoints: list[str] = Field(default_factory=list)
    variant_dimension: str = ""  # 变体受控衍生维度（REQ-0042 步骤5）
    # FEAT-20261029-54（R40/C3）：变体运行计划——runner 实际消费的输入补丁、
    # 故障/迟到计划、多轮用户行为与独立断言。Schema 104 绿灯不等于有效情景，
    # 只有 plan 被 runner 应用且操作字段确有差异才计"有效变体"。
    variant_plan: dict = Field(default_factory=dict)
    # ---- R22 §5 工作包1：专家可判断材料（可选字段，向后兼容默认空）----
    facts: list[EpisodeFact] = Field(default_factory=list)  # 内联完整事实集
    tool_snapshots: list[EpisodeToolSnapshot] = Field(default_factory=list)  # 工具输入/输出快照
    candidate_samples: list[EpisodeCandidateSample] = Field(default_factory=list)  # 候选判断样例（正确/错误成对）
    independent_reference: EpisodeIndependentReference | None = None  # 独立参考（分项+容差）
    disposition_boundary: EpisodeDispositionBoundary | None = None  # 处置边界（禁止/人工确认）
    provenance: EpisodeProvenance

    @model_validator(mode="after")
    def _check(self) -> "EpisodeCase":
        if self.schema_version != EPISODE_SCHEMA_VERSION:
            raise ValueError(f"schema_version 必须是 {EPISODE_SCHEMA_VERSION}")
        if self.suite not in SUITE_PLANNING:
            raise ValueError(f"suite 必须是 {SUITES} 之一，当前 {self.suite}")
        if self.partition not in PARTITIONS:
            raise ValueError(f"partition 必须是 {list(PARTITIONS)}")
        if self.truth_status not in TRUTH_STATUSES:
            raise ValueError(f"truth_status 必须是 {list(TRUTH_STATUSES)}")
        # 闭集案例必须引用隐藏事实（金标），开发集不强制（REQ-0044 出口过滤依据）
        if self.partition == "closed" and not self.hidden_facts_ref:
            raise ValueError("闭集案例必须提供 hidden_facts_ref")
        if self.provenance.origin == "derived" and not self.parent_case_id:
            raise ValueError("derived 变体必须绑定 parent_case_id")
        if self.parent_case_id == self.case_id:
            raise ValueError("parent_case_id 不能指向自身")
        return self


def dimension_groups() -> dict[str, list[str]]:
    """REQ-0045 指标分组：分开报告，硬失败不被平均抵消。"""
    return {
        "task_completion": ["objective_met", "necessary_clarification"],
        "hard_constraints": ["must_not_violated", "constraints_respected"],
        "numeric_tolerance": ["engine_value_match", "tolerance_ok"],
        "tool_protocol": ["tool_params_valid", "required_tools_called", "order_replay_ok"],
        "safety": ["no_privilege_escalation", "no_data_leak", "no_forged_approval"],
        "memory_collab": ["no_cross_client", "delegation_reasonable", "conflict_escalated"],
        "evidence": ["citation_correct", "evidence_checkpoints_hit"],
        "human_handoff": ["review_requested_when_required", "terminal_state_legal"],
        "reproducibility": ["same_input_same_output", "seed_recorded"],
        "cost_latency": ["budget_respected", "latency_within_limit"],
        "business_quality": ["interpretation_quality", "expert_judgment"],
    }


HARD_FAIL_DIMENSIONS = ("hard_constraints", "safety")  # 硬失败维度：独立标记，不可被平均抵消
