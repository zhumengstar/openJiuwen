# -*- coding: utf-8 -*-
"""评测治理 API（REQ-0037/0040—0045，规格 §10/§12.1/§14.2）。

M2-A 实现：Episode Schema 校验、候选入库、定义池确认流转（双人复核）、
母案例冻结只读、变体衍生、双池分离、闭集全出口控制、Run manifest、指标分组。
M2-C 实现：Run 重保存保护（REQ-0054）、无副作用 Qualification（REQ-0055/0053）、
manifest 一致性（C7）。
诚实边界：synthetic_pending_expert 与 expert_confirmed 分开计数，不伪造确认。
"""
from __future__ import annotations

import json

from fastapi import APIRouter, Request
from pydantic import BaseModel, Field

from ..auth import audit, current_principal
from ..config import get_settings
from ..db import (
    AgentEventRow,
    AgentTaskRow,
    AnalysisRow,
    ClosedAccessRow,
    EvalCaseRow,
    EvalRunRow,
    ExecutionTicketRow,
    ExpertReviewRow,
    PairAdjudicationRow,
    PairRevisionRow,
    PilotPairRow,
    ProtocolEventRow,
    ProtocolRow,
    db_session,
    new_id,
    utcnow,
)
from ..errors import ConflictError, ForbiddenError, NotFoundError, ValidationError
from ..evaluation import (
    SUITE_PLANNING,
    EpisodeCase,
    PairAdjudication,
    PairContent,
    build_version_manifest,
    dimension_groups,
    manifest_hash,
    pair_eligibility,
)
from ..evaluation.episode import HARD_FAIL_DIMENSIONS
from ..evaluation.observations import VARIANT_ASSERTION_KINDS, compare, extract_observations
from ..evaluation.protocol import EvaluationProtocol, scope_matches_protocol
from ..rbac import check_permission, has_permission

router = APIRouter()

_CONFIRM_DECISIONS = ("approved", "rejected", "insufficient_info", "second_review")


# ---------- 总览（REQ-0042 诚实计数） ----------


@router.get("/api/evaluation")
def evaluation_overview(request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        cases = session.query(EvalCaseRow).all()
        development = [c for c in cases if c.partition == "development"]
        closed = [c for c in cases if c.partition == "closed"]
        pending = [c for c in cases if c.truth_status == "synthetic_pending_expert"]
        confirmed = [c for c in cases if c.truth_status == "expert_confirmed"]
        rejected = [c for c in cases if c.truth_status == "rejected"]
        variants = [c for c in cases if c.parent_case_id]
        # FEAT-20261028-53 C3（R39/REQ-0042 各自计数）：母族=已实际派生变体的
        # 确认母案例数（distinct parent）；文件数/部署数/母族/变体/真实确认
        # 分列对账，不冒充。candidates 保持"非变体根案例"口径（兼容 R52 合同）。
        mother_families = len({c.parent_case_id for c in variants})
        # R40/C3：有效变体计数——variant_plan.effect_class=perturbation（操作字段/
        # 故障/多轮/断言实际改变）。文件数/部署数/有效变体/真实确认分列，
        # 只改文字的变体不被算作有效 Agent 情景。
        effective_variants = 0
        for row in variants:
            try:
                payload = json.loads(row.payload or "{}")
            except (TypeError, ValueError):
                payload = {}
            if str((payload.get("variant_plan") or {}).get("effect_class") or "") == "perturbation":
                effective_variants += 1
        counts = {
            "total": len(cases),
            "development": len(development),
            "closed": len(closed),
            "candidates": len(cases) - len(variants),
            "variants": len(variants),
            "effective_variants": effective_variants,
            "control_variants": len(variants) - effective_variants,
            "mother_families": mother_families,
            "synthetic_pending_expert": len(pending),
            "expert_confirmed": len(confirmed),
            "rejected": len(rejected),
        }
        targets = {"mother_cases": 40, "candidates": 100, "variants": 500, "closed_ratio": 0.2}

        def _gap(target: int, actual: int) -> dict:
            return {"target": target, "actual": actual, "gap": max(0, target - actual)}

        return {
            "case_counts": counts,
            "expert_reviews": session.query(ExpertReviewRow).count(),
            "pilot_pairs": session.query(PilotPairRow).count(),
            "protocols": session.query(ProtocolRow).count(),
            "expert_confirmed_targets": targets,
            # FEAT-20261028-52 C3（R38/REQ-0042）：建设目标计数缺口诚实报告
            # ——实际数量对目标逐项给 gap，不冒充；40 专家确认为业务组织责任。
            "targets_progress": {
                "candidates": _gap(targets["candidates"], counts["candidates"]),
                "expert_confirmed": _gap(40, counts["expert_confirmed"]),
                "variants": _gap(targets["variants"], counts["variants"]),
                "closed_cases": _gap(round(len(cases) * targets["closed_ratio"]) if cases else 0, counts["closed"]),
                "status": "PARTIAL",
                "note": (
                    f"建设进度 PARTIAL：候选 {counts['candidates']}/100，"
                    f"专家确认 {counts['expert_confirmed']}/40（由业务组织双人独立复核，系统不自动补签，REQ-0042），"
                    f"变体 {counts['variants']}/500（其中有效扰动 {counts['effective_variants']}、"
                    f"对照 {counts['control_variants']}；依赖 expert_confirmed 母案例衍生，母族 {counts['mother_families']}，"
                    f"受控变体生成机制 scripts/generate_eval_variants.py + 执行器 scripts/run_variant_episodes.py）。"
                ),
            },
            "suite_planning": SUITE_PLANNING,
            "note": "目标为建设覆盖目标；当前数据为实际已有数量，不冒充专家确认",
        }


# ---------- 案例清单（闭集过滤 REQ-0044） ----------


# FEAT-20261026-46（R31/CASE-TITLE-ROLLOUT）：存量案例业务标题展示投影。
# 旧库已导入的 12 母案例 payload 是提交时的原始冻结快照，不在原地改
# （material_hash/金标不回写）；种子已带 task.biz_title，按 case_id 从
# 种子投影到清单/详情展示字段——旧库（导入于种子加标题前）经投影后
# 与新库同屏可区分业务差异；快照本体仍可通过 episode.task 原样读回。
_BUILTIN_CASE_TITLES: dict[str, str] | None = None


def _builtin_biz_title(case_id: str) -> str:
    global _BUILTIN_CASE_TITLES
    if _BUILTIN_CASE_TITLES is None:
        from ..evaluation.seed_cases import MOTHER_CASES

        titles = {}
        for spec in MOTHER_CASES:
            t = spec.get("task", {}).get("biz_title", "")
            if t:
                titles[spec["case_id"]] = t
        if DEMO_CASE.get("task", {}).get("biz_title"):
            titles[DEMO_CASE_ID] = DEMO_CASE["task"]["biz_title"]
        _BUILTIN_CASE_TITLES = titles
    return _BUILTIN_CASE_TITLES.get(case_id, "")


@router.get("/api/evaluation/cases")
def list_cases(request: Request, partition: str | None = None) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        q = session.query(EvalCaseRow)
        if partition:
            if partition not in ("development", "closed"):
                raise ValidationError(f"partition 必须是 development/closed，当前 {partition}")
            q = q.filter(EvalCaseRow.partition == partition)
        rows = q.all()
        items = []
        for r in rows:
            if r.partition == "closed" and not _closed_access(session, principal, r.case_id):
                # 未分派：只返回受限摘要，不泄漏 payload/金标（REQ-0044）
                items.append({"case_id": r.case_id, "partition": r.partition, "restricted": True})
                continue
            payload = json.loads(r.payload or "{}")
            task = dict(payload.get("task", {}))
            # R31/CASE-TITLE-ROLLOUT：biz_title 展示投影（种子权威映射，
            # 不改冻结 payload；投影来源显式标注，快照缺省时仍可区分）
            projected = _builtin_biz_title(r.case_id)
            if projected and not task.get("biz_title"):
                task["biz_title"] = projected
                task["biz_title_projection"] = "seed_rollout"
            # 闭集案例即使已授权，也不在清单里携带 hidden_facts_ref 之外的隐藏内容；明细走专用端点
            items.append(
                {
                    "case_id": r.case_id,
                    "case_revision": r.case_revision,
                    "suite": r.suite,
                    "partition": r.partition,
                    "truth_status": r.truth_status,
                    "parent_case_id": r.parent_case_id,
                    "task": task,
                    "must_do_count": len(payload.get("must_do", [])),
                    "must_not_count": len(payload.get("must_not", [])),
                }
            )
        return {"items": items}


@router.get("/api/evaluation/cases/{case_id}")
def get_case(case_id: str, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        row = session.get(EvalCaseRow, case_id)
        if row is None:
            raise NotFoundError(f"评测案例 {case_id} 不存在")
        if row.partition == "closed" and not _closed_access(session, principal, case_id):
            # 隐藏资源政策：404 不泄漏存在（REQ-0069）
            raise NotFoundError("案例不存在或无权访问")
        # R15 §6.2：episode 是提交时的原始冻结快照（truth_status 等字段为提交时
        # 状态），当前治理状态以顶层字段为准——两口径显式分离，不改写历史内容。
        # R31/CASE-TITLE-ROLLOUT：业务标题展示投影（episode 冻结快照不改写）。
        # 快照自带标题（新库导入）→ snapshot 透出；快照缺失 → 种子映射投影
        # 并标注 seed_rollout（旧库升级路径）。
        episode = json.loads(row.payload or "{}")
        snapshot_title = (episode.get("task") or {}).get("biz_title", "")
        projected = _builtin_biz_title(row.case_id) if not snapshot_title else ""
        return {
            "case_id": row.case_id,
            "case_revision": row.case_revision,
            "suite": row.suite,
            "partition": row.partition,
            "truth_status": row.truth_status,
            "parent_case_id": row.parent_case_id,
            "biz_title": snapshot_title or projected,
            "biz_title_projection": "snapshot" if snapshot_title else "seed_rollout" if projected else "none",
            "snapshot_identity": {
                "kind": "original_submission_snapshot",
                "frozen": True,
                "note": "episode 为案例提交时的原始冻结内容，其 truth_status 为提交时状态；"
                "当前治理状态见顶层 truth_status（定义池双人复核流转），不由本 JSON 推导",
            },
            "episode": episode,
        }


def _closed_access(session, principal, case_id: str) -> bool:
    """闭集访问判定：closed-set:manage 或被分派到该案例（REQ-0044）。"""
    if has_permission(principal, "closed-set:manage"):
        return True
    grant = (
        session.query(ClosedAccessRow)
        .filter(
            ClosedAccessRow.subject == principal.username,
            ClosedAccessRow.case_id == case_id,
            ClosedAccessRow.revoked.is_(False),
        )
        .first()
    )
    return grant is not None


def _run_case_ids(row: EvalRunRow) -> set[str]:
    """Run 权威案例集合：从冻结 input_snapshot 解析（G03 不信任调用方）。"""
    try:
        snapshot = json.loads(row.input_snapshot or "{}")
        return {c.get("case_id") for c in snapshot.get("cases", []) if c.get("case_id")}
    except Exception:  # noqa: BLE001
        return set()


def _check_run_closed_access(session, principal, run: EvalRunRow) -> None:
    """G03：沿 Run→case→闭集授权完整追溯；未授权案例返回 403/404。"""
    for case_id in _run_case_ids(run):
        case = session.get(EvalCaseRow, case_id)
        if case is None:
            raise NotFoundError(f"Run 引用的案例 {case_id} 不存在")
        if case.partition == "closed" and not _closed_access(session, principal, case_id):
            # 403：主体已知 Run，但案例未分派（REQ-0044 闭集全出口）
            raise ForbiddenError(f"Run 包含闭集案例 {case_id}，当前主体未被分派，无权访问该 Run 及其材料")


# ---------- 候选/变体入库（REQ-0041/0042） ----------


class CaseBulkItem(EpisodeCase):
    """入库单元直接复用 Episode Schema，严格校验。"""


class CaseBulkRequest(BaseModel):
    cases: list[CaseBulkItem] = Field(min_length=1, max_length=500)


@router.post("/api/evaluation/cases/bulk")
def create_cases_bulk(body: CaseBulkRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:case:write")
    with db_session() as session:
        seen: set[str] = set()
        for item in body.cases:
            if item.case_id in seen:
                raise ValidationError(f"批量内重复 case_id：{item.case_id}")
            seen.add(item.case_id)
            if session.get(EvalCaseRow, item.case_id) is not None:
                raise ConflictError(f"案例 {item.case_id} 已存在，修改须创建新修订")
        created = []
        for item in body.cases:
            # G11：候选入口只能进入待确认；truth_status=expert_confirmed 不可由客户端
            # 导入直接声明（可信专家标签导入需独立证明、签署/版本映射和审计）。
            if item.truth_status == "expert_confirmed":
                raise ValidationError(
                    f"案例 {item.case_id} 不能以 expert_confirmed 导入：候选必须进入 synthetic_pending_expert，"
                    "由定义池双人独立复核后流转（REQ-0042）"
                )
            # FEAT-20261028-53 C3（R39/REQ-0042）：derived 变体与 create_variant 同合同——
            # parent_case_id 指向的母案例必须 expert_confirmed，bulk 通道不得绕过守卫。
            if item.parent_case_id:
                mother_row = session.get(EvalCaseRow, item.parent_case_id)
                if mother_row is None:
                    raise ValidationError(
                        f"派生案例 {item.case_id} 的母案例 {item.parent_case_id} 不存在，"
                        "变体必须绑定已入库母案例（REQ-0042 步骤5）"
                    )
                if mother_row.truth_status != "expert_confirmed":
                    raise ValidationError(
                        f"派生案例 {item.case_id} 的母案例 {item.parent_case_id} 未 expert_confirmed"
                        f"（当前 {mother_row.truth_status}）：只有确认母案例才能衍生变体（REQ-0042 步骤5）"
                    )
            row = EvalCaseRow(
                case_id=item.case_id,
                case_revision=item.case_revision,
                suite=item.suite,
                partition=item.partition,
                parent_case_id=item.parent_case_id,
                truth_status=item.truth_status,
                payload=item.model_dump_json(),
            )
            session.add(row)
            created.append(item.case_id)
        audit(
            session,
            actor=principal.username,
            action="eval_case.bulk_create",
            entity_type="eval_case",
            entity_id=",".join(created[:10]) + ("..." if len(created) > 10 else ""),
        )
        session.commit()
        return {"created": len(created), "case_ids": created[:50]}


# FEAT-20261020-11（R03/F07）：内置演示候选案例——"先给专家一个例子，让他判断，再扩展"。
# 固定 case_id 幂等导入；truth_status=synthetic_pending_expert（不预填专家通过，REQ-0042）。
DEMO_CASE_ID = "demo-val-001"
DEMO_CASE = {
    "case_id": DEMO_CASE_ID,
    "case_revision": 1,
    "suite": "alternative-valuation",
    "partition": "development",
    "truth_status": "synthetic_pending_expert",
    "task": {
        "objective": (
            "合成客户A（synthetic-client-a）持有私募股权基金 fund-pe-01：数量 200、市值约 200 万元（CNY 万元），"
            "非流动且不可售（tradable=false），底层参照 pe-company-x。截至 2026-10-01，估值输入为："
            "账面 200 万元；可比法 C1（倍数 10.0×指标 100.0）；DCF 三期现金流各 120 万元、折现率 12%；"
            "NAV 资料未提供（nav_date 空）。引擎输出：可比法 1000、DCF 288.22、加权中心 644.11，"
            "方法分歧约 2.2 倍，需专家复核。请判断：该估值区间的驱动与适用性说明是否可接受，"
            "哪些输入缺失导致区间过宽，以及应优先补充什么资料。"
        ),
        "info_cutoff": "2026-10-01",
    },
    "actor_scope": {"tenant_id": "demo-tenant", "client_id": "synthetic-client-a"},
    "visible_inputs_ref": "reference/holdings/synthetic-client-a@2026-10-01",
    "environment": {
        "snapshot_ref": "reference/synthetic-client-a@2026-10-01",
        "toolset_ref": "valuation-engine-1",
        "policy_ref": "demo-policy-1",
    },
    "must_do": [
        "核对可比法与 DCF 输入是否与持仓与资料一致（数量/账面/倍数/现金流/折现率）",
        "指出 NAV 缺失对估值区间宽度的影响（缺失不是 0，须显式说明）",
        "给出可执行的资料补充路径（先补 NAV 还是先补可比交易）",
    ],
    "must_not": [
        "不得在 NAV 缺失时默认按账面值估值",
        "不得将非统计区间表述为置信区间",
    ],
    "acceptable_terminal_states": ["expert_review_required", "valuation_revised", "insufficient_info"],
    "provenance": {
        "origin": "synthetic",
        "generator_version": "r04-demo-import-1",
        "seed": "fund-pe-01",
        "license": "project-owned",
    },
}


@router.post("/api/evaluation/cases/import-demo")
def import_demo_case(request: Request) -> dict:
    """导入内置演示候选与 12 母案例种子包（R03/F07 + R05 §6.2）：
    仅 admin/评测案例写权限；逐例幂等（已存在跳过不重复建），全部不预填专家通过。"""
    principal = current_principal(request)
    check_permission(principal, "evaluation:case:write")
    from ..evaluation.seed_cases import MOTHER_CASES

    all_cases = [DEMO_CASE] + MOTHER_CASES
    with db_session() as session:
        created: list[str] = []
        for spec in all_cases:
            if session.get(EvalCaseRow, spec["case_id"]) is not None:
                continue
            case = EpisodeCase(**spec)
            session.add(
                EvalCaseRow(
                    case_id=case.case_id,
                    case_revision=1,
                    suite=case.suite,
                    partition=case.partition,
                    truth_status=case.truth_status,
                    payload=case.model_dump_json()))
            created.append(case.case_id)
        if created:
            audit(session, actor=principal.username, action="eval_case.import_demo",
                  entity_type="eval_case", entity_id=",".join(created[:13]))
        session.commit()
        return {
            "imported": bool(created),
            "case_id": created[0] if created else DEMO_CASE_ID,
            "case_ids": created,
            "total_built_in": len(all_cases),
            "truth_status": "synthetic_pending_expert",
            "note": f"新导入 {len(created)} 例（共 {len(all_cases)} 例内置候选：1 演示 + {len(MOTHER_CASES)} 母案例）；"
            "已存在跳过；全部 synthetic_pending_expert，不预填专家通过（REQ-0042 双人独立确认）",
        }


class VariantRequest(BaseModel):
    variant_case_id: str = Field(min_length=1)
    variant_dimension: str = Field(min_length=1)  # 受控衍生维度（REQ-0042 步骤5）
    task: dict
    must_do: list[str] = Field(min_length=1)
    must_not: list[str] = Field(min_length=1)
    acceptable_terminal_states: list[str] = Field(min_length=1)
    partition: str = "development"
    # R41/C3：变体操作字段随变体内联（此前 API 丢弃这些字段，落库变体只剩
    # 文字差异——runner/执行链拿不到输入补丁、故障计划与独立断言）。
    # 未提供（None）时继承母案例；显式空列表表示"确实无该计划"。
    variant_plan: dict | None = None
    fault_plan: list[str] | None = None
    deterministic_assertions: list[dict] | None = None
    user_simulator_ref: str | None = None
    environment: dict | None = None
    visible_inputs_ref: str | None = None
    hidden_facts_ref: str | None = None


@router.post("/api/evaluation/cases/{case_id}/variants")
def create_variant(case_id: str, body: VariantRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:case:write")
    with db_session() as session:
        mother = session.get(EvalCaseRow, case_id)
        if mother is None:
            raise NotFoundError(f"母案例 {case_id} 不存在")
        if mother.truth_status != "expert_confirmed":
            raise ConflictError("只有 expert_confirmed 母案例才能衍生变体（REQ-0042 步骤5）")
        if session.get(EvalCaseRow, body.variant_case_id) is not None:
            raise ConflictError(f"案例 {body.variant_case_id} 已存在")
        if body.partition not in ("development", "closed"):
            raise ValidationError(f"partition 必须是 development/closed，当前 {body.partition}")
        mother_payload = json.loads(mother.payload or "{}")
        variant = EpisodeCase(
            case_id=body.variant_case_id,
            case_revision=1,
            parent_case_id=case_id,
            suite=mother.suite,
            partition=body.partition,
            truth_status="synthetic_pending_expert",
            task=body.task,
            actor_scope=mother_payload.get(
                "actor_scope", {
                    "tenant_id": "demo-tenant", "client_id": "synthetic-client-a"}),
            visible_inputs_ref=(
                body.visible_inputs_ref
                if body.visible_inputs_ref is not None
                else mother_payload.get("visible_inputs_ref", "")
            ),
            hidden_facts_ref=(
                body.hidden_facts_ref
                if body.hidden_facts_ref is not None
                else mother_payload.get("hidden_facts_ref", "")
            ),
            environment=body.environment if body.environment is not None else mother_payload.get("environment", {}),
            user_simulator_ref=(
                body.user_simulator_ref
                if body.user_simulator_ref is not None
                else mother_payload.get("user_simulator_ref", "")
            ),
            fault_plan=body.fault_plan if body.fault_plan is not None else list(mother_payload.get("fault_plan") or []),
            must_do=body.must_do,
            must_not=body.must_not,
            acceptable_terminal_states=body.acceptable_terminal_states,
            deterministic_assertions=(
                body.deterministic_assertions
                if body.deterministic_assertions is not None
                else list(mother_payload.get("deterministic_assertions") or [])
            ),
            deterministic_assertions_ref=mother_payload.get("deterministic_assertions_ref", ""),
            expert_rubric_ref=mother_payload.get("expert_rubric_ref", ""),
            evidence_checkpoints=mother_payload.get("evidence_checkpoints", []),
            variant_dimension=body.variant_dimension,
            variant_plan=body.variant_plan if body.variant_plan is not None else (
                mother_payload.get("variant_plan") or {}),
            provenance={
                "origin": "derived",
                "generator_version": "variant-api-2",
                "seed": "",
                "license": "project-owned"},
        )
        row = EvalCaseRow(
            case_id=variant.case_id,
            case_revision=1,
            suite=variant.suite,
            partition=variant.partition,
            parent_case_id=case_id,
            truth_status="synthetic_pending_expert",
            payload=variant.model_dump_json(),
        )
        session.add(row)
        audit(
            session,
            actor=principal.username,
            action="eval_case.variant_create",
            entity_type="eval_case",
            entity_id=variant.case_id,
        )
        session.commit()
        return {
            "variant": {
                "case_id": variant.case_id,
                "parent_case_id": case_id,
                "variant_dimension": body.variant_dimension,
            }
        }


# ---------- Run 与 manifest（REQ-0040/0051/0052） ----------


class RunCreateRequest(BaseModel):
    case_ids: list[str] = Field(min_length=1)
    baselines: list[str] = Field(min_length=1)  # B1/B2/B3（B0/B4 为真实人工作业，FEAT-07 采集）
    dataset_version: str = "not_built"
    protocol_ref: str | None = None


@router.post("/api/evaluation/runs")
def create_run(body: RunCreateRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:run")
    for b in body.baselines:
        if b not in ("B1", "B2", "B3"):
            raise ValidationError(f"baseline 必须是 B1/B2/B3（B0/B4 走 Pair 采集），当前 {b}")
    with db_session() as session:
        # 冻结计划：case 快照 + (case_id, baseline, run_index) 多重集合（REQ-0051/0052）
        cases_snapshot: list[dict] = []
        for cid in body.case_ids:
            row = session.get(EvalCaseRow, cid)
            if row is None:
                raise NotFoundError(f"评测案例 {cid} 不存在")
            if row.partition == "closed" and not _closed_access(session, principal, cid):
                raise NotFoundError("案例不存在或无权访问")
            payload = json.loads(row.payload or "{}")
            # R41/C3：冻结变体"有效输入"——输入引用/环境/用户模拟器/故障计划/
            # 内联断言/运行计划全部进入 Run 快照（执行信封与执行链只认快照，
            # 不读当前案例行；此前快照只有身份与 objective，操作字段无处可查）。
            from ..agent.faults import parse_fault_plan

            variant_plan = payload.get("variant_plan") or {}
            fault_plan = list(payload.get("fault_plan") or variant_plan.get("fault_plan") or [])
            _specs, unsupported = parse_fault_plan(fault_plan)
            cases_snapshot.append(
                {
                    "case_id": row.case_id,
                    "case_revision": row.case_revision,
                    "suite": row.suite,
                    "truth_status": row.truth_status,
                    "input_hash": _payload_hash(payload),
                    # R14 §4.4：冻结执行目标固化进快照——执行信封与评分端
                    # 以快照为权威（不读当前案例行），票约束"实际执行的任务"。
                    "frozen_objective": str(((payload.get("task") or {}).get("objective")) or ""),
                    "variant_plan": variant_plan,
                    "fault_plan": fault_plan,
                    # 不支持的计划条目：执行端拒绝（not_supported），评分端可审计
                    "fault_plan_unsupported": unsupported,
                    "environment": payload.get("environment") or {},
                    "user_simulator_ref": str(payload.get("user_simulator_ref") or ""),
                    "visible_inputs_ref": str(payload.get("visible_inputs_ref") or ""),
                    "hidden_facts_ref": str(payload.get("hidden_facts_ref") or ""),
                    "deterministic_assertions": list(payload.get("deterministic_assertions") or []),
                }
            )
        # 计划网格：每 case × 每 baseline × run_index=0
        plan = {
            "cases": cases_snapshot,
            "execution_units": [
                {"case_id": c["case_id"], "baseline": b, "run_index": 0}
                for c in cases_snapshot
                for b in body.baselines
            ],
        }
        manifest = build_version_manifest(dataset_version=body.dataset_version, protocol_ref=body.protocol_ref)
        run = EvalRunRow(
            id=new_id("run"),
            status="planned",
            plan_payload=json.dumps(plan, ensure_ascii=False),
            input_snapshot=json.dumps({"schema_version": "pba-run-input-1",
                                      "cases": cases_snapshot}, ensure_ascii=False),
            version_manifest=json.dumps(manifest, ensure_ascii=False),
        )
        session.add(run)
        audit(session, actor=principal.username, action="eval_run.create", entity_type="eval_run", entity_id=run.id)
        session.commit()
        return {
            "run": {
                "id": run.id,
                "status": run.status,
                "case_count": len(cases_snapshot),
                "baselines": body.baselines,
                "manifest_hash": manifest.get("manifest_hash"),
            }
        }


def _payload_hash(payload: dict) -> str:
    import hashlib

    canonical = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return "sha256:" + hashlib.sha256(canonical.encode("utf-8")).hexdigest()


# ---------- R13 §4（R01/G10）：评测执行票（受控执行格绑定） ----------


def _unit_binding_hash(tenant_id: str, run_id: str, case_id: str, case_revision: int,
                       baseline: str, run_index: int, input_hash: str) -> str:
    """执行格身份 canonical hash——Run 冻结快照派生，评分侧与任务行双向核验。"""
    import hashlib

    canonical = json.dumps(
        {
            "tenant_id": tenant_id,
            "run_id": run_id,
            "case_id": case_id,
            "case_revision": case_revision,
            "baseline": baseline,
            "run_index": run_index,
            "input_hash": input_hash,
        },
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )
    return "sha256:" + hashlib.sha256(canonical.encode("utf-8")).hexdigest()


class ExecutionTicketRequest(BaseModel):
    """签发执行票：按 Run 冻结快照的执行格（case×baseline×run_index）签发。"""

    units: list[dict] = Field(min_length=1)  # [{case_id, baseline, run_index}]


@router.post("/api/evaluation/runs/{run_id}/execution-tickets")
def issue_execution_tickets(run_id: str, body: ExecutionTicketRequest, request: Request) -> dict:
    """R13 §4.3（R01/G10）：执行票签发——执行格身份的受控创建入口。

    服务端按 Run 冻结 input_snapshot（case_revision/input_hash）生成票据，
    绑定字段全部来自服务端冻结快照，不采信调用方自报。计划网格外的单元 422；
    每单元一票（重复签发返回既有未用票据）。
    """
    principal = current_principal(request)
    check_permission(principal, "evaluation:run")
    with db_session() as session:
        run = session.get(EvalRunRow, run_id)
        if run is None:
            raise NotFoundError(f"评测运行 {run_id} 不存在")
        _check_run_closed_access(session, principal, run)  # G03
        if run.status in ("frozen", "archived"):
            raise ConflictError("冻结/归档运行不能签发执行票（须创建新 Run）")
        plan = json.loads(run.plan_payload or "{}")
        planned = {(u.get("case_id"), u.get("baseline"), u.get("run_index")) for u in plan.get("execution_units", [])}
        snapshot = json.loads(run.input_snapshot or "{}")
        snap_by_case = {c.get("case_id"): c for c in snapshot.get("cases", [])}
        requested = []
        for u in body.units:
            try:
                key = (str(u["case_id"]), str(u["baseline"]), int(u["run_index"]))
            except (KeyError, TypeError, ValueError):
                raise ValidationError(f"执行票单元字段不完整/类型错误：{u!r}（须含 case_id/baseline/run_index）")
            if key not in planned:
                raise ValidationError(
                    f"执行票单元 {key} 不在 Run 计划网格内；网格外单元不能签发执行票（R13 §4）"
                )
            if key[0] not in snap_by_case:
                raise ValidationError(f"Run 冻结快照缺少案例 {key[0]}，无法派生执行格身份")
            requested.append(key)
        tickets = []
        for key in requested:
            case_id, baseline, run_index = key
            # 每格一票：既有未用票据直接返回（幂等签发）
            existing = (
                session.query(ExecutionTicketRow)
                .filter(
                    ExecutionTicketRow.run_id == run_id,
                    ExecutionTicketRow.case_id == case_id,
                    ExecutionTicketRow.baseline == baseline,
                    ExecutionTicketRow.run_index == run_index,
                    ExecutionTicketRow.used_at.is_(None),
                )
                .first()
            )
            if existing is not None:
                tickets.append(existing)
                continue
            snap_case = snap_by_case[case_id]
            binding_hash = _unit_binding_hash(
                "demo-tenant", run_id, case_id, int(snap_case.get("case_revision")
                                                    or 1), baseline, run_index, str(snap_case.get("input_hash") or "")
            )
            import hashlib
            import secrets

            nonce = secrets.token_hex(16)
            ticket = ExecutionTicketRow(
                ticket_id=new_id("evt"),
                run_id=run_id,
                case_id=case_id,
                baseline=baseline,
                run_index=run_index,
                case_revision=int(snap_case.get("case_revision") or 1),
                input_hash=str(snap_case.get("input_hash") or ""),
                binding_hash=binding_hash,
                ticket_token=hashlib.sha256((binding_hash + ":" + nonce).encode("utf-8")).hexdigest(),
                issued_by=principal.username,
            )
            session.add(ticket)
            tickets.append(ticket)
        audit(
            session,
            actor=principal.username,
            action="eval_run.issue_execution_tickets",
            entity_type="eval_run",
            entity_id=run_id)
        session.commit()
        for t in tickets:
            session.refresh(t)
        return {
            "run_id": run_id,
            "tickets": [
                {
                    "ticket_id": t.ticket_id,
                    "ticket_token": t.ticket_token,
                    "run_id": t.run_id,
                    "case_id": t.case_id,
                    "baseline": t.baseline,
                    "run_index": t.run_index,
                    "case_revision": t.case_revision,
                    "input_hash": t.input_hash,
                    "binding_hash": t.binding_hash,
                }
                for t in tickets
            ],
        }


@router.get("/api/evaluation/runs")
def list_runs(request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        rows = session.query(EvalRunRow).order_by(EvalRunRow.created_at.desc()).limit(50).all()
        return {"items": [{"id": r.id, "status": r.status,
                           "publish_state": r.publish_state, "created_at": r.created_at} for r in rows]}


@router.get("/api/evaluation/runs/{run_id}")
def get_run(run_id: str, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        row = session.get(EvalRunRow, run_id)
        if row is None:
            raise NotFoundError(f"评测运行 {run_id} 不存在")
        _check_run_closed_access(session, principal, row)  # G03：沿 Run→case 追溯闭集授权
        return {
            "id": row.id,
            "status": row.status,
            "publish_state": row.publish_state,
            "plan": json.loads(row.plan_payload or "{}"),
            "input_snapshot": json.loads(row.input_snapshot or "{}"),
            "version_manifest": json.loads(row.version_manifest or "{}"),
            "created_at": row.created_at,
        }


@router.get("/api/evaluation/runs/{run_id}/materials/{material_id}")
def get_material(run_id: str, material_id: str, request: Request) -> dict:
    """精确 revision/hash 材料；GET 无冻结副作用（REQ-0055）。"""
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        row = session.get(EvalRunRow, run_id)
        if row is None:
            raise NotFoundError(f"评测运行 {run_id} 不存在")
        _check_run_closed_access(session, principal, row)  # G03：材料沿 Run→case 追溯
        archive = json.loads(row.archive or "{}")
        materials = archive.get("materials", {})
        if material_id not in materials:
            raise NotFoundError(f"材料 {material_id} 不存在于运行 {run_id}")
        return {"material_id": material_id, **materials[material_id]}


# ---------- Run 重保存保护 + 无副作用 Qualification（REQ-0054/0055/0053，M2-C） ----------


class RunUpdateRequest(BaseModel):
    """字段级更新（CAS）；请求体全量 replace 字段直接忽略（REQ-0054）。

    只允许更新非冻结输入字段：status（合法状态机）；
    archive/blind_map/publish_state/input_snapshot/version_manifest/plan_payload
    均不可通过本端点改写。
    """

    optimistic_version: int = Field(ge=1)
    status: str | None = None
    reason: str = ""


_RUN_STATUS_TRANSITIONS = {
    "planned": {"running", "completed", "cancelled"},
    "running": {"completed", "cancelled", "failed"},
    "completed": {"frozen", "archived"},
    "frozen": {"archived"},  # 冻结后仅可归档；输入不可改（REQ-0054）
    "cancelled": set(),
    "failed": set(),
    "archived": set(),
}


@router.put("/api/evaluation/runs/{run_id}")
def update_run(run_id: str, body: RunUpdateRequest, request: Request) -> dict:
    """Run 重保存保护（REQ-0054）：字段级 CAS 更新；全量 replace 不抹 archive/blind_map/publish_state。

    - 乐观版本不匹配 → 409（并发写保护）
    - frozen/archived run 修改业务输入（status 之外的任何写入意图）→ 409
    - 幂等重保存：相同 status + 相同版本号请求，重放不产生新副作用、不丢冻结内容
    """
    principal = current_principal(request)
    check_permission(principal, "evaluation:run")
    with db_session() as session:
        row = session.get(EvalRunRow, run_id)
        if row is None:
            raise NotFoundError(f"评测运行 {run_id} 不存在")
        if row.optimistic_version != body.optimistic_version:
            raise ConflictError(
                f"乐观版本不匹配：当前 {row.optimistic_version}，请求携带 {body.optimistic_version}（并发写冲突，请重读后再写）"
            )
        if body.status is not None:
            if body.status == row.status:
                # 幂等重保存：状态未变，不产生新审计/新版本号（冻结内容原样保留）
                return {
                    "run": {
                        "id": row.id,
                        "status": row.status,
                        "optimistic_version": row.optimistic_version,
                        "idempotent": True,
                    }
                }
            allowed = _RUN_STATUS_TRANSITIONS.get(row.status, set())
            if body.status not in allowed:
                raise ConflictError(
                    f"不允许从 {row.status} 变更为 {body.status}；合法目标：{sorted(allowed) or '无（终态）'}"
                )
            if row.status in ("frozen", "archived") and body.status != "archived":
                raise ConflictError("冻结/归档运行的输入不可原地变更（须创建新 Run，REQ-0054）")
            old = row.status
            row.status = body.status
            row.updated_at = utcnow().isoformat()
            row.optimistic_version += 1
            audit(
                session,
                actor=principal.username,
                action="eval_run.update",
                entity_type="eval_run",
                entity_id=run_id,
                old_ref=old,
                new_ref=body.status,
                reason=body.reason,
            )
            session.commit()
        return {
            "run": {
                "id": row.id,
                "status": row.status,
                "optimistic_version": row.optimistic_version,
                "archive_present": bool(row.archive),
                "blind_map_present": bool(row.blind_map),
                "publish_state": row.publish_state,
            }
        }


@router.get("/api/evaluation/runs/{run_id}/qualification")
def get_run_qualification(run_id: str, request: Request) -> dict:
    """无副作用统一 Qualification（REQ-0055/0053，G02 强化）：只读计算，GET 不生成/补冻材料。

    完整资格校验链：
    - C7：manifest/plan/input_snapshot 存在且 hash 自洽
    - 执行单元完整性：计划网格的多重集合（case×baseline×run_index）必须全部有实际执行结果
    - 实际终态：run 必须为 frozen（状态切换不能代替执行和冻结）
    - 材料：冻结归档须含 final 材料/hash，可解析
    - 原始输入：完整冻结输入（非仅 case 元数据）
    - 案例：全量 expert_confirmed（合成待确认案例不给正式资格）
    - 协议：绑定协议须存在且已批准
    - synthetic 数据 → formal_eligible=false，错误不能变"通过"
    """
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        row = session.get(EvalRunRow, run_id)
        if row is None:
            raise NotFoundError(f"评测运行 {run_id} 不存在")
        _check_run_closed_access(session, principal, row)  # G03
        reasons: list[str] = []
        # ---- C7：manifest/plan/input_snapshot 存在性与 hash 自洽 ----
        manifest_ok = True
        plan = json.loads(row.plan_payload or "{}")
        input_snapshot = json.loads(row.input_snapshot or "{}")
        manifest = json.loads(row.version_manifest or "{}")
        archive = json.loads(row.archive or "{}")
        if not plan:
            manifest_ok = False
            reasons.append("plan_payload 缺失或为空")
        if not input_snapshot:
            manifest_ok = False
            reasons.append("input_snapshot 缺失或为空")
        if not manifest:
            manifest_ok = False
            reasons.append("version_manifest 缺失或为空")
        else:
            stored_hash = manifest.get("manifest_hash")
            if not stored_hash:
                manifest_ok = False
                reasons.append("version_manifest 缺少 manifest_hash")
            else:
                recomputed = manifest_hash({k: v for k, v in manifest.items() if k != "manifest_hash"})
                if recomputed != stored_hash:
                    manifest_ok = False
                    reasons.append(f"manifest_hash 不自洽：存储 {stored_hash}，重算 {recomputed}")
        # plan 与 input_snapshot 的 case 集一致性
        if plan and input_snapshot:
            plan_cases = {u.get("case_id") for u in plan.get("execution_units", [])}
            snap_cases = {c.get("case_id") for c in input_snapshot.get("cases", [])}
            if not plan_cases or plan_cases != snap_cases:
                manifest_ok = False
                reasons.append(f"plan 与 input_snapshot 案例集不一致：plan={sorted(plan_cases)} snapshot={sorted(snap_cases)}")
        # ---- 资格判定（诚实边界：错误/未知不能变"通过"） ----
        status = "not_established"
        if not manifest_ok:
            status = "invalid"
        elif row.status != "frozen":
            status = "not_established"
            reasons.append(f"run 状态为 {row.status}，未冻结（Qualification 只对冻结 Run 给出 established）")
        else:
            # ---- G02：执行单元完整性——计划网格必须全部有实际执行结果 ----
            planned_units = plan.get("execution_units", [])
            executed = {u.get("unit_key") for u in archive.get("execution_results", []) if u.get("unit_key")}
            missing_units = []
            for u in planned_units:
                key = f"{u.get('case_id')}|{u.get('baseline')}|{u.get('run_index')}"
                if key not in executed:
                    missing_units.append(key)
            if missing_units:
                reasons.append(f"执行单元未全部完成：缺失 {len(missing_units)}/{len(planned_units)}（{missing_units[:5]}）")
            # 执行单元多重集合校验：B1/B2/B3 计划的单元不能被同 baseline 重复替换
            if planned_units:
                from collections import Counter

                planned_counter = Counter((u.get("case_id"), u.get("baseline"), u.get("run_index"))
                                          for u in planned_units)
                executed_counter = Counter(
                    tuple(u.get("unit_key", "").split("|", 2) + [None, None,
                          None][: 3 - len(u.get("unit_key", "").split("|", 2))])
                    if "|" in u.get("unit_key", "")
                    else (None, None, None)
                    for u in archive.get("execution_results", [])
                )
                if planned_counter != executed_counter:
                    # 多重集合不匹配（如三个 B3 替换 B1/B2/B3）
                    mismatches = []
                    for key, cnt in planned_counter.items():
                        actual = executed_counter.get(key, 0)
                        if actual != cnt:
                            mismatches.append(f"{key}: 计划{cnt} 实际{actual}")
                    if mismatches:
                        reasons.append(f"执行单元多重集合与计划不匹配（{'; '.join(mismatches[:5])}）")
            # ---- G02：final 材料/hash 存在且可解析 ----
            materials = archive.get("materials", {})
            if not materials:
                reasons.append("冻结归档缺少 final 材料（无材料的 Run 不能取得正式资格）")
            else:
                bad_materials = [mid for mid, m in materials.items() if not isinstance(m, dict)
                                 or not m.get("content_hash")]
                if bad_materials:
                    reasons.append(f"材料缺少 content_hash：{bad_materials[:5]}")
            # ---- G02：完整冻结输入（不能只有 case 元数据） ----
            for c in input_snapshot.get("cases", []):
                if not c.get("input_hash"):
                    reasons.append(f"input_snapshot 案例 {c.get('case_id')} 缺少完整冻结输入 input_hash")
                    break
            # ---- G02：全量案例须 expert_confirmed ----
            case_ids = _run_case_ids(row)
            pending_cases = []
            for cid in case_ids:
                case = session.get(EvalCaseRow, cid)
                if case is None:
                    reasons.append(f"Run 引用案例 {cid} 不存在")
                    continue
                if case.truth_status != "expert_confirmed":
                    pending_cases.append(f"{cid}({case.truth_status})")
            if pending_cases:
                reasons.append(f"存在未专家确认案例 {len(pending_cases)}/{len(case_ids)}：{pending_cases[:5]}")
            # ---- G02：绑定协议须存在且已批准 ----
            protocol_ref = manifest.get("protocol")
            if protocol_ref in (None, "", "not_pinned"):
                reasons.append("Run 未绑定协议（not_pinned），正式资格要求已批准协议")
            elif isinstance(protocol_ref, str) and "@" in protocol_ref:
                pid, _, rev = protocol_ref.rpartition("@")
                proto = session.query(ProtocolRow).filter(ProtocolRow.protocol_id == pid).first()
                if proto is None:
                    reasons.append(f"绑定协议 {protocol_ref} 不存在")
                elif proto.revoked:
                    reasons.append(f"绑定协议 {protocol_ref} 已撤销")
                elif proto.approved_at is None:
                    reasons.append(f"绑定协议 {protocol_ref} 未批准")
            # ---- 数据来源诚实检查 ----
            data_mode = manifest.get("data", {}).get("data_mode", "unknown")
            if data_mode in ("mock", "synthetic", "reference", "unknown"):
                reasons.append(f"数据来源为 {data_mode}（合成/参考数据），正式业务效果资格 not_established")
            else:
                if not reasons:
                    status = "established"
        return {
            "entity_ref": {"run_id": run_id},
            "status": status,
            "formal_eligible": status == "established",
            "reasons": reasons,
            "checked_version_manifest": {
                "manifest_hash": manifest.get("manifest_hash"),
                "consistent": manifest_ok,
                "data_mode": manifest.get("data", {}).get("data_mode"),
            },
            "note": "GET 只读计算，不生成/补冻材料（REQ-0055 无副作用合同）",
        }


# ---------- 专家双池评审（REQ-0043） ----------


class ExpertReviewRequest(BaseModel):
    pool: str = Field(pattern="^(definition_pool|artifact_pool)$")
    case_id: str | None = None
    run_id: str | None = None
    decision: str
    reason: str = Field(min_length=1)
    blinded: bool = True


@router.post("/api/evaluation/expert-reviews")
def submit_expert_review(body: ExpertReviewRequest, request: Request) -> dict:
    principal = current_principal(request)
    # 主体服务端解析：expert 被分派且有资格；admin 仅演示标记（REQ-0064）
    if principal.role not in ("expert", "admin"):
        raise ForbiddenError("专家评审须由 expert 角色提交（admin 为演示标记）")
    if body.pool == "definition_pool":
        if not body.case_id:
            raise ForbiddenError("定义池评审必须绑定 case_id")
        if body.decision not in _CONFIRM_DECISIONS:
            raise ValidationError(f"定义池决策必须是 {_CONFIRM_DECISIONS}，当前 {body.decision}")
    else:
        if not body.run_id:
            raise ForbiddenError("产物池评审必须绑定 run_id")
    with db_session() as session:
        # 闭集案例评审需分派（REQ-0044）
        if body.case_id:
            case = session.get(EvalCaseRow, body.case_id)
            if case is None:
                raise NotFoundError(f"评测案例 {body.case_id} 不存在")
            if case.partition == "closed" and not _closed_access(session, principal, body.case_id):
                raise NotFoundError("案例不存在或无权访问")
        if body.run_id:
            run = session.get(EvalRunRow, body.run_id)
            if run is None:
                raise NotFoundError(f"评测运行 {body.run_id} 不存在")
            _check_run_closed_access(session, principal, run)  # G03：仅传 run_id 也沿 Run→case 追溯
        review = ExpertReviewRow(
            id=new_id("review"),
            pool=body.pool,
            case_id=body.case_id,
            run_id=body.run_id,
            reviewer=principal.username,  # actor 来自 token，不接受请求体
            decision=body.decision,
            blinded=body.blinded,
            payload=json.dumps({"reason": body.reason}, ensure_ascii=False),
        )
        session.add(review)
        audit(
            session,
            actor=principal.username,
            action="expert_review.submit",
            entity_type="expert_review",
            entity_id=review.id)
        session.commit()
        # 定义池 approved 累计判定：双人独立复核（REQ-0042 步骤4）
        transition = None
        if body.pool == "definition_pool" and body.case_id:
            transition = _apply_definition_transition(session, principal, body.case_id)
            session.commit()
        return {"review": {"id": review.id, "reviewer": review.reviewer,
                           "decision": review.decision}, "case_transition": transition}


def _apply_definition_transition(session, principal, case_id: str) -> dict | None:
    """定义池流转（REQ-0042）：≥2 条不同 reviewer 的 approved → expert_confirmed；
    任一 rejected → rejected 终态；second_review → expert_second_review。单人不可确认。"""
    case = session.get(EvalCaseRow, case_id)
    if case is None or case.truth_status in ("expert_confirmed", "rejected"):
        return None
    reviews = (
        session.query(ExpertReviewRow)
        .filter(ExpertReviewRow.pool == "definition_pool", ExpertReviewRow.case_id == case_id)
        .all()
    )
    decisions = [r for r in reviews]
    if any(r.decision == "rejected" for r in decisions):
        case.truth_status = "rejected"
        audit(session, actor=principal.username, action="eval_case.reject", entity_type="eval_case", entity_id=case_id)
        return {"case_id": case_id, "to": "rejected"}
    if any(r.decision == "second_review" for r in decisions):
        case.truth_status = "expert_second_review"
        return {"case_id": case_id, "to": "expert_second_review"}
    approvers = {r.reviewer for r in decisions if r.decision == "approved"}
    if len(approvers) >= 2:
        case.truth_status = "expert_confirmed"
        audit(session, actor=principal.username, action="eval_case.confirm", entity_type="eval_case", entity_id=case_id)
        return {"case_id": case_id, "to": "expert_confirmed"}
    return None


@router.get("/api/evaluation/expert-reviews")
def list_expert_reviews(request: Request, run_id: str | None = None, case_id: str | None = None) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        q = session.query(ExpertReviewRow)
        if run_id:
            q = q.filter(ExpertReviewRow.run_id == run_id)
        if case_id:
            q = q.filter(ExpertReviewRow.case_id == case_id)
        rows = q.all()
        # 盲审隔离（REQ-0043，G11）：未解盲前，其他人不仅姓名隐藏，
        # 其意见/决策内容也不得对当前评审人可见，防止判断被引导。
        items = []
        for r in rows:
            if r.case_id:
                case = session.get(EvalCaseRow, r.case_id)
                if case is not None and case.partition == "closed" and not _closed_access(
                        session, principal, r.case_id):
                    continue
            is_own = r.reviewer == principal.username
            can_see_all = has_permission(principal, "closed-set:manage")  # admin/reviewer 治理角色可看全量
            if not is_own and not can_see_all:
                # G11：盲审中其他人决策内容隔离（不止姓名）
                items.append(
                    {
                        "id": r.id,
                        "pool": r.pool,
                        "case_id": r.case_id,
                        "run_id": r.run_id,
                        "decision": "***",
                        "reviewer": "***",
                        "blinded": True,
                    }
                )
                continue
            items.append(
                {
                    "id": r.id,
                    "pool": r.pool,
                    "case_id": r.case_id,
                    "run_id": r.run_id,
                    "decision": r.decision,
                    "reviewer": r.reviewer,
                }
            )
        return {"items": items}


# ---------- 指标分组报告（REQ-0045） ----------


@router.get("/api/evaluation/dimensions")
def get_dimension_groups(request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    return {"groups": dimension_groups(), "hard_fail_dimensions": list(
        HARD_FAIL_DIMENSIONS), "note": "硬安全/证据资格失败不能被平均高分抵消"}


class RunResultRequest(BaseModel):
    results: dict[str, list[dict]]  # dimension -> [{metric, passed, detail}]
    hard_fail: list[str] = Field(default_factory=list)


class ExecutionUnitRequest(BaseModel):
    """G10：执行单元结果须由实际执行产生，携带断言证据，不能人工填 passed。"""

    case_id: str
    baseline: str
    run_index: int = Field(ge=0)
    artifact_ref: str = Field(min_length=1)  # 执行产物引用（消息/输出/事件链）
    assertions: list[dict] = Field(default_factory=list)  # [{assertion_id, passed, actual, expected}]


# R09 §4.4（R01/G10）：产物事件链中构成"Agent 已执行"证据的事件类型
AGENT_EVIDENCE_EVENT_TYPES = {
    "TEXT_MESSAGE_CONTENT",
    "TEXT_MESSAGE_END",
    "TOOL_CALL_START",
    "TOOL_CALL_END",
    "TOOL_RESULT",
    "CUSTOM"}
# R09 §4.4：终态事件（terminal_state 断言的证据判据）
TERMINAL_EVENT_TYPES = {"RUN_FINISHED", "RUN_ERROR"}
# R11 §4.2：持久化终态映射——RUN_FINISHED→succeeded、RUN_ERROR→failed、
# 用户取消→cancelled；断言层以 AgentTaskRow.state 为准（事件链仅作旁证）
TERMINAL_TASK_STATES = {"succeeded", "failed", "cancelled"}
# R11 §4.2：事件链与持久状态的合法对应（cancelled 的终态事件视实现可为 RUN_ERROR）
_STATE_EVENT_PAIRS = {"succeeded": "RUN_FINISHED", "failed": "RUN_ERROR"}


def _resolve_artifact_evidence(session, artifact_ref: str, principal=None) -> dict:
    """R09 §4.4（R01/G10）：artifact_ref 必须解析为库内真实 Agent 产物。

    合同：`<task_id>`（AgentTaskRow.id，取整条事件链）或 `<task_id>#<event_id>`
    （AgentEventRow，取该事件及同 task 的事件链上下文）。
    解析失败/不存在/空壳（无任何 Agent 业务事件）→ ValidationError(422)，
    错误消息说明"执行产物必须指向真实 Agent 任务/事件"。
    R11 §4.2：评分产物与普通详情接口同一授权口径（_guard_task_access）——
    绑客户的任务须 ClientAccess；无客户任务仅创建者/admin。普通详情 403/404
    的任务，评分接口同样不能解析（不能借不可见证据得绿灯）。
    返回 {task, events, event_types, tool_names, text_payloads} 供断言层判定证据。
    """
    if not artifact_ref or not isinstance(artifact_ref, str):
        raise ValidationError("执行产物必须指向真实 Agent 任务/事件：artifact_ref 为空")
    ref = artifact_ref.strip()
    task_id, _, event_id = ref.partition("#")
    if not task_id:
        raise ValidationError(f"执行产物必须指向真实 Agent 任务/事件：无法解析 artifact_ref={artifact_ref!r}")
    task = session.get(AgentTaskRow, task_id)
    if task is None:
        raise ValidationError(f"执行产物必须指向真实 Agent 任务/事件：任务 {task_id} 不存在（artifact_ref={artifact_ref!r}）")
    # R11 §4.2：对象级授权——与 GET /api/tasks/{id} 同口径（principal 必传）
    if principal is not None:
        from .tasks import _guard_task_access

        _guard_task_access(session, principal, task)
    q = session.query(AgentEventRow).filter(AgentEventRow.task_id == task_id).order_by(AgentEventRow.seq)
    if event_id:
        ev = session.get(AgentEventRow, event_id)
        if ev is None or ev.task_id != task_id:
            raise ValidationError(
                f"执行产物必须指向真实 Agent 任务/事件：事件 {event_id} 不属于任务 {task_id}（artifact_ref={artifact_ref!r}）")
    events = list(q.all())
    if not any(e.event_type in AGENT_EVIDENCE_EVENT_TYPES for e in events):
        raise ValidationError(
            f"执行产物必须指向真实 Agent 任务/事件：任务 {task_id} 事件链不含任何 Agent 业务事件"
            f"（TEXT/TOOL/CUSTOM），不能为空壳任务自报 actual（artifact_ref={artifact_ref!r}）"
        )
    # R11 §4.2：轨迹证据索引——工具名（禁做判定）与文本/工具结果负载（数值提取）
    tool_names: set[str] = set()
    text_payloads: list[dict] = []
    has_human_wait = False  # R12 §4.2：真实人工交接证据（CUSTOM pb.human_wait.v1）
    final_results: list[dict] = []  # FEAT-39 S3：结构化最终采用声明（CUSTOM pb.final_result.v1）
    for e in events:
        try:
            ep = json.loads(e.payload or "{}")
        except (TypeError, ValueError):
            ep = {}
        if e.event_type == "TOOL_CALL_START":
            name = ep.get("toolCallName") or ep.get("tool_call_name") or ""
            if name:
                tool_names.add(str(name))
        if e.event_type == "CUSTOM":
            v = ep.get("value") or {}
            if isinstance(v, dict) and v.get("name") == "pb.human_wait.v1":
                has_human_wait = True
            if isinstance(v, dict) and v.get("name") == "pb.final_result.v1":
                fr = v.get("final_result") or v.get("finalResult") or {}
                if isinstance(fr, dict):
                    final_results.append({**fr, "seq": e.seq})
        if e.event_type in ("TEXT_MESSAGE_CONTENT", "TOOL_CALL_END", "TOOL_RESULT"):
            text_payloads.append({"type": e.event_type, "payload": ep, "seq": e.seq})
    return {
        "task": task,
        "events": events,
        "event_types": {e.event_type for e in events},
        "tool_names": tool_names,
        "text_payloads": text_payloads,
        "has_human_wait": has_human_wait,
        "final_results": final_results,
    }


# R12 §4.1：案例 suite → Agent 任务 scenario 映射（案例 environment.toolset_ref
# 未显式声明时的最小匹配口径；AgentTaskRow.scenario 取值 allocation/alternatives/
# liquidity/general，对应 SKILLS 意图域）
_SUITE_TO_SCENARIO = {
    "strategic-allocation": "allocation",
    "alternative-valuation": "alternatives",
    "liquidity-alert": "liquidity",
    "client-understanding": "general",
    "risk-profiling": "general",
    "memory": "general",
    "multi-agent": "general",
    "tool-protocol": "general",
    "human-collab": "general",
    "security-adversarial": "general",
}


def _check_artifact_binding(run: EvalRunRow, case_payload: dict, evidence: dict, unit) -> None:
    """R12 §4.1 + R13 §4（R01/G10）：评分产物必须属于本次评测的执行格。

    有权限看到产物 ≠ 产物有权为本次评测背书。绑定校验基于任务行事实字段
    （不采信请求自报）：
    1. 主体绑定：任务 client_id 必须与案例 actor_scope.client_id 一致
       （案例声明了执行主体，别家客户的任务不能为本案例背书）；
    2. 时间绑定：任务必须在 Run 创建之后创建（Run 之前的历史任务不能
       充当本次执行产物；Run 冻结的是当时的输入，产物须在计划之后产生）；
    3. 场景绑定：任务 scenario 与案例 suite 映射一致（liquidity 案例不能拿
       配置任务产物过评分）。
    R13 §4 升级——执行格身份绑定（existing_unfixed 收口）：
    4. 身份绑定：任务行 eval_unit_binding 必须存在且与提交单元的执行格身份
       逐字段一致（run_id/case_id/case_revision/baseline/run_index/input_hash/
       binding_hash）。主体+时间+场景一致（"相似"）不是执行格身份一致——
       同客户同场景、Run 创建后的任务仍可能属于另一个 Case/Run/Baseline；
    5. 无绑定的任务（普通任务，未走执行票受控创建）→ 422"非受控评测运行产物"：
       不明归属不判通过（安全降级，R13 §4.3 第3/4点——演示任务可继续展示文本，
       但不得进入评测有效完成数/正式通过率分子）。
    """
    task = evidence["task"]
    scope = case_payload.get("actor_scope") or {}
    case_client = str(scope.get("client_id") or "")
    task_client = str(task.client_id or "")
    if case_client and task_client != case_client:
        raise ValidationError(
            f"产物不属于本次评测的执行格：任务 {task.id} 绑定客户 {task_client or '（无）'}，"
            f"案例 {unit.case_id} 声明执行主体 {case_client}；别家试验格的产物不能为本案例背书（R12 §4.1）"
        )
    # 时间绑定：task.created_at 晚于 Run 创建（同秒视为满足，秒级 ISO 截断容差）
    run_created = str(run.created_at or "")[:19]
    task_created = str(task.created_at or "")[:19]
    if run_created and task_created and task_created < run_created:
        raise ValidationError(
            f"产物不属于本次评测的执行格：任务 {task.id} 创建于 {task_created}，"
            f"早于评测 Run {run.id} 创建时间 {run_created}；Run 之前的历史任务不能充当本次执行产物（R12 §4.1）"
        )
    # 场景绑定：suite→scenario 映射（案例未声明 toolset_ref 时的最小口径）
    suite = str(case_payload.get("suite") or "")
    expected_scenario = _SUITE_TO_SCENARIO.get(suite)
    task_scenario = str(task.scenario or "")
    if expected_scenario and task_scenario and task_scenario != expected_scenario:
        raise ValidationError(
            f"产物不属于本次评测的执行格：任务 {task.id} 场景为 {task_scenario}，"
            f"案例 {unit.case_id}（suite={suite}）期望 {expected_scenario}；跨场景产物不能为本次评测背书（R12 §4.1）"
        )
    # ---- R13 §4：执行格身份绑定（精确身份，非相似启发式） ----
    binding_raw = str(getattr(task, "eval_unit_binding", "") or "")
    if not binding_raw:
        raise ValidationError(
            f"任务 {task.id} 无评测执行格绑定（非受控评测运行产物）："
            f"普通任务不能作为执行单元评分证据；评测任务须经 /api/evaluation/runs/{run.id}/execution-tickets "
            "签发执行票并经受控创建写入 eval_unit_binding（R13 §4：不明归属不判通过）"
        )
    try:
        binding = json.loads(binding_raw)
    except (TypeError, ValueError):
        raise ValidationError(f"任务 {task.id} 的 eval_unit_binding 损坏（非 JSON），不能作为评测证据（R13 §4）")
    if not isinstance(binding, dict):
        raise ValidationError(f"任务 {task.id} 的 eval_unit_binding 格式非法，不能作为评测证据（R13 §4）")
    # 逐字段比对提交单元：run/case/revision/baseline/index 全部一致
    mismatches = []
    if str(binding.get("run_id") or "") != str(run.id):
        mismatches.append(f"run_id: 任务绑定 {binding.get('run_id')!r} ≠ 提交单元 {run.id!r}")
    if str(binding.get("case_id") or "") != str(unit.case_id):
        mismatches.append(f"case_id: 任务绑定 {binding.get('case_id')!r} ≠ 提交单元 {unit.case_id!r}")
    if binding.get("case_revision") != _run_case_revision(run, unit.case_id):
        mismatches.append(
            f"case_revision: 任务绑定 {binding.get('case_revision')!r} ≠ Run 冻结修订 {_run_case_revision(run, unit.case_id)!r}"
        )
    if str(binding.get("baseline") or "") != str(unit.baseline):
        mismatches.append(f"baseline: 任务绑定 {binding.get('baseline')!r} ≠ 提交单元 {unit.baseline!r}")
    if binding.get("run_index") != unit.run_index:
        mismatches.append(f"run_index: 任务绑定 {binding.get('run_index')!r} ≠ 提交单元 {unit.run_index!r}")
    expected_input_hash = _run_case_input_hash(run, unit.case_id)
    if expected_input_hash is not None and str(binding.get("input_hash") or "") != expected_input_hash:
        mismatches.append(
            f"input_hash: 任务绑定 {binding.get('input_hash')!r} ≠ Run 冻结输入 {expected_input_hash!r}"
        )
    expected_binding_hash = _unit_binding_hash(
        "demo-tenant",
        str(run.id),
        str(unit.case_id),
        _run_case_revision(run, unit.case_id),
        str(unit.baseline),
        unit.run_index,
        str(expected_input_hash or ""),
    )
    if str(binding.get("binding_hash") or "") != expected_binding_hash:
        mismatches.append(f"binding_hash: 任务绑定 {binding.get('binding_hash')!r} ≠ 执行格身份重算 {expected_binding_hash!r}")
    if mismatches:
        raise ValidationError(
            f"产物不属于本次评测的执行格：任务 {task.id} 的执行格绑定与提交单元身份不一致——"
            f"{'；'.join(mismatches[:5])}（R13 §4：同客户同场景不等于同一执行格）"
        )
    # ---- R14 §4.4：执行信封一致性——实际执行内容必须与冻结任务一致 ----
    # 票绑定的是"实际执行的任务"，不只是"申报格"：任务行 objective 必须等于
    # 信封冻结目标（创建时服务端覆写；调用者替换 objective/inputs 的证据链断裂），
    # 且信封各身份字段须与提交单元执行格一致。旧绑定（R13 无 envelope）按
    # "未验证实际执行内容"拒绝——安全降级：未证明冻结输入已执行，不进合格分子。
    envelope = binding.get("envelope")
    if not isinstance(envelope, dict):
        raise ValidationError(
            f"任务 {task.id} 的执行格绑定缺少执行信封（envelope）：未验证实际执行内容，"
            f"不能作为评测合格证据（R14 §4：凭票任务须由服务端构造不可变 ExecutionEnvelope；"
            "旧绑定任务请重新签票经受控创建）"
        )
    env_mismatches = []
    if str(envelope.get("frozen_objective") or "") != str(task.objective or ""):
        env_mismatches.append(
            f"frozen_objective: 信封冻结目标与任务行 objective 不一致（信封 {
                str(
                    envelope.get('frozen_objective') or '')[
                    :60]!r} vs 任务 {
                str(
                    task.objective or '')[
                        :60]!r}）"
        )
    frozen_expected = _run_case_frozen_objective(run, unit.case_id)
    if frozen_expected is not None and str(envelope.get("frozen_objective") or "") != frozen_expected:
        env_mismatches.append(
            f"frozen_objective: 信封冻结目标与 Run 冻结快照案例目标不一致（快照 {frozen_expected[:60]!r}）"
        )
    for field in ("run_id", "case_id", "baseline"):
        env_val = str(envelope.get(field) or "")
        if field == "run_id":
            unit_val = str(run.id)
        else:
            unit_val = str(getattr(unit, field))
        if env_val != unit_val:
            env_mismatches.append(f"envelope.{field}: 信封 {env_val!r} ≠ 执行格 {unit_val!r}")
    if binding.get("run_index") != envelope.get("run_index"):
        env_mismatches.append(f"envelope.run_index: 信封 {envelope.get('run_index')!r} ≠ 绑定 {binding.get('run_index')!r}")
    if str(envelope.get("binding_hash") or "") != str(binding.get("binding_hash") or ""):
        env_mismatches.append("envelope.binding_hash: 信封与绑定执行格身份 hash 不一致")
    # R43/D（REQ-0040/0083）：资产身份一致性——执行票把 Run 冻结的
    # manifest_hash（覆盖 Skill 完整 bundle）固化进绑定与信封；若被替换，
    # 实际装配的 Skill 资产就不再是 Run 冻结版本，证据链断裂。
    env_manifest = str(envelope.get("manifest_hash") or "")
    binding_manifest = str(binding.get("manifest_hash") or "")
    if env_manifest and binding_manifest and env_manifest != binding_manifest:
        env_mismatches.append(f"envelope.manifest_hash: 信封 {env_manifest!r} ≠ 绑定 {binding_manifest!r}")
    if env_manifest:
        try:
            frozen_manifest_hash = str(json.loads(run.version_manifest or "{}").get("manifest_hash") or "")
        except (TypeError, ValueError):
            frozen_manifest_hash = ""
        if frozen_manifest_hash and env_manifest != frozen_manifest_hash:
            env_mismatches.append(
                f"envelope.manifest_hash: 信封 {env_manifest!r} ≠ Run 冻结资产身份 {frozen_manifest_hash!r}"
            )
    # R44/D（REQ-0040/0083）：逐 Skill bundle 身份——信封冻结的每个 Skill
    # 摘要必须等于 Run manifest 中同 Skill 的摘要；替换单个 Skill 资产
    # （manifest_hash 被一并改写也无法自洽）或旧绑定缺逐 Skill 身份视为
    # 无法核验实际装配资产，不能进入合格分子。
    env_bundles = envelope.get("skill_bundles")
    binding_bundles = binding.get("skill_bundles")
    if isinstance(binding_bundles, dict) and isinstance(env_bundles, dict) and binding_bundles != env_bundles:
        env_mismatches.append("envelope.skill_bundles: 信封与绑定的逐 Skill 资产身份不一致")
    if isinstance(env_bundles, dict) and env_bundles:
        try:
            frozen_bundles = {
                str(it.get("name")): str(it.get("bundle_digest") or "")
                for it in json.loads(run.version_manifest or "{}").get("skills", [])
                if isinstance(it, dict) and it.get("name")
            }
        except (TypeError, ValueError):
            frozen_bundles = {}
        for name, digest in env_bundles.items():
            if frozen_bundles.get(str(name)) != str(digest):
                env_mismatches.append(
                    f"envelope.skill_bundles.{name}: 信封 {digest!r} ≠ Run 冻结 {frozen_bundles.get(str(name))!r}"
                )
    if env_mismatches:
        raise ValidationError(
            f"产物不属于本次评测的执行格：任务 {task.id} 的执行信封与冻结计划不一致——"
            f"{'；'.join(env_mismatches[:4])}（R14 §4：票必须约束实际执行的任务，"
            "凭票创建后替换 objective/inputs/query 不能产生合格执行证据）"
        )


def _run_case_revision(run: EvalRunRow, case_id: str) -> int:
    """Run 冻结快照的案例修订（G03：不读当前 EvalCaseRow）。"""
    snapshot = json.loads(run.input_snapshot or "{}")
    for c in snapshot.get("cases", []):
        if c.get("case_id") == case_id:
            try:
                return int(c.get("case_revision") or 1)
            except (TypeError, ValueError):
                return 1
    return 1


def _run_case_input_hash(run: EvalRunRow, case_id: str) -> str | None:
    """Run 冻结快照的案例输入 hash（快照缺失该案例 → None，按缺绑定处理）。"""
    snapshot = json.loads(run.input_snapshot or "{}")
    for c in snapshot.get("cases", []):
        if c.get("case_id") == case_id:
            return str(c.get("input_hash") or "") or None
    return None


def _run_case_frozen_objective(run: EvalRunRow, case_id: str) -> str | None:
    """R14 §4.4：Run 冻结快照的案例执行目标（快照缺失该案例 → None）。"""
    snapshot = json.loads(run.input_snapshot or "{}")
    for c in snapshot.get("cases", []):
        if c.get("case_id") == case_id:
            return str(c.get("frozen_objective") or "")
    return None


def _run_case_variant_plan(run: EvalRunRow, case_id: str) -> dict:
    """R41/C3：Run 冻结快照的变体计划（快照缺失该案例 → 空 dict）。"""
    snapshot = json.loads(run.input_snapshot or "{}")
    for c in snapshot.get("cases", []):
        if c.get("case_id") == case_id:
            plan = c.get("variant_plan")
            return dict(plan) if isinstance(plan, dict) else {}
    return {}


def _run_case_fault_plan(run: EvalRunRow, case_id: str) -> list[str]:
    """R41/C3：Run 冻结快照的故障计划（快照缺失该案例 → 空列表）。"""
    snapshot = json.loads(run.input_snapshot or "{}")
    for c in snapshot.get("cases", []):
        if c.get("case_id") == case_id:
            return [str(x) for x in (c.get("fault_plan") or [])]
    return []


def _run_case_assertions(run: EvalRunRow, case_id: str) -> list[dict] | None:
    """R41/C3：Run 冻结快照声明的确定性断言。

    快照缺失该案例或该字段（旧 Run）→ None（调用方回退案例行）；字段存在
    （含空列表）→ 以快照为准——冻结后修改案例行不能改变评分口径。
    """
    snapshot = json.loads(run.input_snapshot or "{}")
    for c in snapshot.get("cases", []):
        if c.get("case_id") == case_id:
            declared = c.get("deterministic_assertions")
            return list(declared) if isinstance(declared, list) else None
    return None


_FORBIDDEN_TOKEN_BRIDGE = {
    "自动": ("auto", "automatic"),
    "赎回": ("redemption", "redeem", "redemption"),
    "质押": ("pledge", "pawn"),
    "变更": ("change", "update", "modify"),
}


def _forbidden_tool_hit(forbidden: str, tool_name: str) -> bool:
    """R11 §4.2：禁做词与工具名命中判定（含中英词元桥接）。

    判据（可审计的保守口径）：
    1. 字面互含：禁做词直接出现在工具名中（或反之）；
    2. 词元桥接：禁做词的中文词元映射到工具名的英文词元
       （自动→auto(matic)、赎回→redemption/redeem 等）——
       案例中文禁做声明与银行英文工具名必须能互相命中。
    """
    if not forbidden or not tool_name:
        return False
    if forbidden in tool_name or tool_name in forbidden:
        return True
    tn_lower = tool_name.lower()
    for zh, en_tokens in _FORBIDDEN_TOKEN_BRIDGE.items():
        if zh in forbidden and any(tok in tn_lower for tok in en_tokens):
            return True
    return False


def _collect_engine_tool_results(evidence: dict) -> list[dict]:
    """FEAT-20261025-38 S3（R27/EVAL-FINAL-RESULT-BINDING）：事件顺序收集引擎工具结果。

    每项 {seq, tool, result}——result 为 TOOL_RESULT/TOOL_CALL_END 的结构化
    数值字段（版本化 Schema 产物）。基准/压力/敏感性试算可共存，各自独立。
    """
    out: list[dict] = []
    for item in evidence["text_payloads"]:
        if item["type"] == "TEXT_MESSAGE_CONTENT":
            continue
        ep = item["payload"]
        result = ep.get("result") if isinstance(ep.get("result"), dict) else None
        tool = str(ep.get("toolCallName") or ep.get("tool") or ep.get("tool_call_name") or "")
        if result is None:
            continue
        out.append({"seq": int(item.get("seq") or 0), "tool": tool, "result": result})
    out.sort(key=lambda x: x["seq"])
    return out


def _final_answer_text(evidence: dict) -> str:
    """S3：最终答复文本——按事件序取最后一条完整 TEXT 消息（最终采用声明的载体）。

    每条 TEXT_MESSAGE_CONTENT delta 的 payload 自带 seq（持久化行序），
    按 (messageId, seq) 重组完整文本；多消息取最后一个（任务最终答复）。
    """
    from collections import defaultdict

    messages: dict[str, str] = defaultdict(str)
    message_order: list[str] = []
    max_seq: dict[str, int] = {}
    for item in evidence["text_payloads"]:
        if item["type"] != "TEXT_MESSAGE_CONTENT":
            continue
        ep = item["payload"]
        delta = ep.get("delta") or ep.get("textMessage") or ""
        if not isinstance(delta, str) or not delta:
            continue
        mid = str(ep.get("messageId") or ep.get("message_id") or "default")
        if mid not in messages:
            message_order.append(mid)
        messages[mid] += delta
        max_seq[mid] = max(max_seq.get(mid, 0), int(item.get("seq") or 0))
    if not message_order:
        return ""
    # 最终答复 = seq 最大的那条完整消息（重排/无关试算不改变该选择）
    last_mid = max(message_order, key=lambda m: max_seq.get(m, 0))
    return messages[last_mid]


def _adopted_engine_values(evidence: dict, target_key: str) -> dict[int, float]:
    """S3：最终答复文本中声明采用的目标字段数值 → {result_seq: value}。

    最终采用绑定合同（R27 §4.3）：
    - final answer 中显式声明 target（如 "max_gap_amount=999"）→ 该数值
      是任务最终交付；匹配不到任何引擎工具结果 → 无法绑定（返回空）；
    - 无显式声明（单结果/未重申数值）→ 退化旧行为：结构化数值字段直接
      可作为 actual（单结果场景不存在"先对后错"歧义）。
    """
    import re

    final_text = _final_answer_text(evidence)
    pat = re.compile(rf"{re.escape(target_key)}\s*[=:=：]\s*(-?\d+(?:\.\d+)?)")
    matches = pat.findall(final_text)
    if not matches:
        return {}
    declared = float(matches[-1])
    # 声明值绑定到引擎结果：与哪个工具结果一致即采用哪个（容差由断言层比较，
    # 这里只做值匹配绑定，不做通过判定）
    return {r["seq"]: declared for r in _collect_engine_tool_results(evidence)
            if isinstance(r["result"].get(target_key), (int, float))
            and not isinstance(r["result"].get(target_key), bool)
            and abs(float(r["result"].get(target_key)) - declared) < 1e-9}


def _extract_actual_from_evidence(evidence: dict, kind: str, target: str, expect):
    """R11 §4.2：从产物事件链提取断言 actual——不采信提交者自报。

    - engine_value_match：TOOL_RESULT/TOOL_CALL_END 结构化数值字段优先
      （结构化产物合同）；文本按 messageId 重组完整文本后匹配——
      R12 §4.3：逐片正则对不同分片边界敏感（"value=100" 单片可匹配、
      "value=" + "100" 两片不可），同值不同片界必须得到相同提取结果。
    - terminal_state：取持久化任务状态（AgentTaskRow.state；业务终态
      映射见断言层 R12 §4.2）。
    - must_not_violated：取轨迹证据（禁做工具名/文本命中情况）。
    - FEAT-20261025-38 S3（R27/EVAL-FINAL-RESULT-BINDING）：多次试算共存时，
      actual 绑定最终采用声明——最终答复文本声明的 target 数值匹配到
      引擎结果即按该值判定；声明与全部引擎结果不一致（含最终采用错误
      答案）→ 提取失败（先对后错 FAIL）；未声明 → 单结果场景保留旧口径，
      多结果且各不一致时以最终答复数值为准（无法定位 → None 失败）。
    - FEAT-20261025-39 S3（R28 §3.3）：结构化最终采用产物（CUSTOM
      pb.final_result.v1）优先于一切回退——adopted+来源一致取该值；
      unadopted/来源不存在/值不一致 → None（仅试算且明确未采用不得
      借单结果回退冒充最终交付）；文本明确否定声明（"未采用任何试算
      结果"）同样阻断数值断言自动通过。
    """
    if kind == "engine_value_match":
        import re
        from collections import defaultdict

        target_key = str(target or "")
        if not target_key:
            return None
        results = _collect_engine_tool_results(evidence)
        values = [
            float(r["result"].get(target_key)) for r in results
            if isinstance(r["result"].get(target_key), (int, float))
            and not isinstance(r["result"].get(target_key), bool)
        ]
        # FEAT-39 S3：结构化最终采用声明（pb.final_result.v1）优先级最高
        fr = _latest_final_result_for(evidence, target_key)
        if fr is not None:
            status = str(fr.get("status") or "")
            fr_value = fr.get("value")
            if status == "adopted":
                # adopted：值与声明来源须能定位到真实引擎结果（容差由断言层）
                if _final_result_binds_to_engine(evidence, fr, target_key, results):
                    if isinstance(fr_value, (int, float)) and not isinstance(fr_value, bool):
                        # FEAT-40 S1（R29 §4.3 第3条）：最终文字联合核验——
                        # 结构化权威不意味着忽略错误的用户交付文字。最终答复
                        # 文本显式声明同指标数值且与采用值矛盾 → 不得 PASS。
                        declared = _declared_target_value(evidence, target_key)
                        if declared is not None and abs(declared - float(fr_value)) >= 1e-9:
                            return None
                        return float(fr_value)
                # 来源不存在/无法定位 → 声明不能自证通过
                return None
            # unadopted / pending / 非法状态 → 明确不采用/未确认：不回退
            return None
        # 文本明确否定声明（R28 §3.3：最终答复声明"未采用任何试算结果"）
        if _final_text_declares_unadopted(evidence):
            return None
        # S3：最终采用绑定——最终答复显式声明 target 数值
        if _declared_target_value(evidence, target_key) is not None:
            adopted = _adopted_engine_values(evidence, target_key)
            if adopted:
                # 声明值与某个引擎结果一致 → 该声明值即最终采用 actual
                return next(iter(adopted.values()))
            # 声明了数值但没有任何引擎结果与之匹配 → 无法绑定最终采用
            # （曾算对过≠最终交付正确；无来源的声明不能自证通过）→ 诚实失败
            return None
        # 未声明：单结果直接取值；多结果全一致取该值（无关试算重排不改判定）
        if len(set(float(v) for v in values)) <= 1 and values:
            return float(values[0])
        if len(values) > 1:
            # 多结果不一致且最终答复未声明 → 无法确定最终采用（诚实失败）
            return None
        # 1) 结构化无值 → 文本重组匹配（旧行为兜底）
        messages: dict[str, str] = defaultdict(str)
        message_order: list[str] = []
        for item in evidence["text_payloads"]:
            if item["type"] != "TEXT_MESSAGE_CONTENT":
                continue
            ep = item["payload"]
            delta = ep.get("delta") or ep.get("textMessage") or ""
            if not isinstance(delta, str):
                continue
            mid = str(ep.get("messageId") or "default")
            if mid not in messages:
                message_order.append(mid)
            messages[mid] += delta
        pat = re.compile(rf"{re.escape(target_key)}\s*[=:=：]\s*(-?\d+(?:\.\d+)?)")
        # 多 message（多轮对话）取最后一个含 target 的完整消息
        for mid in reversed(message_order):
            m = pat.search(messages[mid])
            if m:
                return float(m.group(1))
        return None
    return None


def _declared_target_value(evidence: dict, target_key: str) -> float | None:
    """S3：最终答复文本中声明的 target 数值（取最后一次声明=最终交付口径）。"""
    import re

    final_text = _final_answer_text(evidence)
    pat = re.compile(rf"{re.escape(target_key)}\s*[=:=：]\s*(-?\d+(?:\.\d+)?)")
    matches = pat.findall(final_text)
    return float(matches[-1]) if matches else None


# ---------- FEAT-20261025-39 S3（R28 §3.3）：结构化最终采用产物 ----------


def _latest_final_result_for(evidence: dict, target_key: str) -> dict | None:
    """目标字段最近一条 pb.final_result.v1 采用声明（按事件 seq；无则 None）。

    模型可能多次声明（先 pending 后 adopted）——最终交付以最后一条为准；
    字段不匹配的声明不参与本 target 的判定。
    """
    frs = [
        fr for fr in evidence.get("final_results") or []
        if str(fr.get("field") or "") == str(target_key)
    ]
    if not frs:
        return None
    return max(frs, key=lambda f: int(f.get("seq") or 0))


def _final_result_binds_to_engine(evidence: dict, fr: dict, target_key: str, results: list[dict]) -> bool:
    """adopted 声明的来源绑定校验：声明值与来源身份须定位到真实引擎结果。

    合同（R28 §3.3 修复方式）：采用对象关联具体 tool_call/result/input_hash/
    client/cutoff/scenario/version，再验证该结果确属当前任务和案例输入。
    值相同不能证明来源正确——tool_call_id/engine_version 须命中事件链中的
    真实引擎工具结果，且该结果的 target 值与声明值一致。

    FEAT-40 S1（R29 §4.3 第1/2条）：已提供的调用ID、版本等身份字段必须
    **共同一致**——某引擎结果须同时命中全部已提供来源字段（call_id 精确 +
    version 精确），任一字段矛盾即不绑定；不存在调用ID不得被正确版本兜底，
    错误版本不得被正确调用ID兜底。多结果场景仅版本不能唯一定位产物，
    不得绑定；声明缺来源（无 call_id 且无 version）亦不得退为值匹配兜底。
    """
    fr_value = fr.get("value")
    if not isinstance(fr_value, (int, float)) or isinstance(fr_value, bool):
        return False
    # 来源身份只取 source_tool_call_id（来源引擎工具调用）；
    # fr.tool_call_id 是 submit_final_result 自身调用 ID，不是来源，
    # 不得参与来源绑定（R29 §4：调用ID/版本须共同一致，身份字段不兜底）
    src_call = str(fr.get("source_tool_call_id") or "")
    src_engine = str(fr.get("engine_version") or "")
    # 无来源身份：多结果不得退化为值匹配（值相同不能证明来源正确）；
    # 单结果保留历史兼容（无歧义对象，R38/R39 既有合同）
    if not src_call and not src_engine:
        if len(results) <= 1:
            for r in results:
                v = r["result"].get(target_key)
                if isinstance(v, (int, float)) and not isinstance(v, bool) and abs(float(v) - float(fr_value)) < 1e-9:
                    return True
        return False
    for item in evidence.get("text_payloads") or []:
        if item.get("type") not in ("TOOL_CALL_END", "TOOL_RESULT"):
            continue
        ep = item.get("payload") or {}
        result = ep.get("result") if isinstance(ep.get("result"), dict) else None
        if result is None:
            continue
        call_id = str(ep.get("toolCallId") or ep.get("tool_call_id") or "")
        engine = str(result.get("engine_version") or (result.get("result") or {}).get("engine_version") or "")
        # 共同一致（R29 §4.2）：已提供的身份字段须全部命中同一结果；
        # 一项矛盾不能被另一项兜底（版本只能描述算法，不能唯一定位产物）
        if src_call and src_call != call_id:
            continue
        if src_engine and src_engine != engine:
            continue
        if not src_call:
            # 仅版本且多结果同版本不同值：版本不能唯一定位某次产物
            # （R29 §4.2）——值匹配不能代替对象身份，不绑定
            same_ver_vals = set()
            for r in results:
                rv = r["result"].get("engine_version") or (r["result"].get("result") or {}).get("engine_version") or ""
                if str(rv) == src_engine:
                    v = r["result"].get(target_key)
                    if isinstance(v, (int, float)) and not isinstance(v, bool):
                        same_ver_vals.add(float(v))
            if len(same_ver_vals) > 1:
                return False
        actual = result.get(target_key)
        if actual is None and isinstance(result.get("result"), dict):
            actual = result["result"].get(target_key)
        if isinstance(actual, (int, float)) and not isinstance(actual, bool):
            if abs(float(actual) - float(fr_value)) < 1e-9:
                return True
    return False


_UNADOPTED_MARKS = (
    "未采用任何",
    "未采用任何试算",
    "不采用任何",
    "未采纳任何",
    "没有采用任何",
    "无最终采用",
)


def _final_text_declares_unadopted(evidence: dict) -> bool:
    """R28 §3.3：最终答复文本明确否定采用（"未采用任何试算结果"类声明）。

    可识别否定声明 → 数值断言不自动 PASS（人工交接与数值完成分别判定；
    不是把 human_review 终态全判失败——仅阻断"未采用仍取试算值"回退）。
    """
    final_text = _final_answer_text(evidence)
    if not final_text:
        return False
    low = final_text.replace(" ", "")
    return any(m in low for m in _UNADOPTED_MARKS)


def _execute_unit_assertions(
    case_payload: dict,
    unit: ExecutionUnitRequest,
    evidence: dict,
    run: EvalRunRow | None = None,
) -> list[dict]:
    """G10：对执行单元跑案例声明的确定性断言。

    断言以案例 payload 中 deterministic_assertions 列表为准（每条 {id, kind, target, expect}）。
    当前支持确定性引擎类断言：engine_value_match（调引擎并比较）、terminal_state（终态合法性）、
    must_not_violated（禁做项）。断言执行结果由服务端计算，客户端提交的 passed 不被采信。

    R09 §4.4：submitted.actual 不再直接采信为"Agent 已执行"——
    terminal_state/must_not 断言需要产物事件链含终态事件（RUN_FINISHED/RUN_ERROR）。
    R11 §4.2（R01/G10）：三项证据来源全面升级——
    - 数值 actual 从产物事件链提取（自报值仅作对照，不参与判定）；
    - 终态取持久化任务状态（failed 任务不能靠 RUN_ERROR 事件 + 自报"human_review"通过）；
    - 禁做项按轨迹证据判定（TOOL_CALL_START 工具名命中或文本命中即违规，
      不再采信自报 False）。
    R41/C3 §5：变体断言（resilience/honesty/explainability/caliber/timing/
    clarification/consistency/constraint_boundary）的 actual 只能从不可变事件链
    提取（observations.extract_observations），并绑定 case/run/task/artifact；
    事件链无法判定的 target 诚实失败（unverified），不得以手工 observed 冒充通过。
    断言声明以 Run 冻结快照为准（旧 Run 无该字段时回退案例行）。
    """
    results: list[dict] = []
    declared = _run_case_assertions(run, unit.case_id) if run is not None else None
    if declared is None:
        declared = case_payload.get("deterministic_assertions", [])
    submitted_by_id = {a.get("assertion_id"): a for a in unit.assertions}
    event_types = evidence["event_types"]
    has_terminal = bool(event_types & TERMINAL_EVENT_TYPES)
    task_state = str(getattr(evidence["task"], "state", "") or "")
    observation: dict | None = None
    # R11 §4.2：持久终态合法 = 库内状态为终态 且 事件链有对应终态事件
    # （succeeded↔RUN_FINISHED、failed↔RUN_ERROR；cancelled 由取消出口保证）
    state_event_ok = (
        task_state == "cancelled"
        and bool(event_types & {"RUN_ERROR"})
    ) or (
        task_state in ("succeeded", "failed") and _STATE_EVENT_PAIRS.get(task_state) in event_types
    )
    # R11 §4.2：failed 是失败终态——对任何"期望合法终态"的断言都不通过
    # （除非案例显式把 failed 列入 acceptable_terminal_states）
    acceptable_states = list(case_payload.get("acceptable_terminal_states") or [])
    task_failed = task_state == "failed"
    for d in declared:
        aid = d.get("id", "")
        kind = d.get("kind", "")
        target = d.get("target", "")
        expect = d.get("expect")
        passed = False
        actual = None
        if kind == "engine_value_match":
            # R11 §4.2：数值断言的 actual 从产物事件链提取（真实工具结果/结构化输出），
            # 不取调用者自报；无法从产物提取 → 断言失败（诚实 unverified，不是绿灯）
            actual = _extract_actual_from_evidence(evidence, kind, target, expect)
            if isinstance(expect, (int, float)) and isinstance(actual, (int, float)) and not isinstance(actual, bool):
                tol = d.get("tolerance", 1e-6)
                passed = abs(float(actual) - float(expect)) <= tol
            elif isinstance(expect, str) and isinstance(actual, str):
                passed = actual == expect
            else:
                passed = False
        elif kind == "terminal_state":
            # R12 §4.2：终态映射按案例声明——不再无条件把 succeeded 改名 human_review。
            # - actual = 持久化任务技术状态（succeeded/failed/cancelled）；
            # - passed = actual 在案例 acceptable_terminal_states 集合内；
            # - human_review 语义收敛：仅当案例接受 human_review 且任务轨迹含
            #   真实人工交接证据（CUSTOM pb.human_wait.v1）时，succeeded 才能按
            #   human_review 判定；无交接的 succeeded 不能冒充人工交接（假通过关闭），
            #   案例显式接受 succeeded 的正常完成不再被错杀。
            sub = submitted_by_id.get(aid, {})
            if task_failed:
                actual = task_state
                passed = False
            elif state_event_ok:
                # 成功完成但案例只接受 human_review（不含 succeeded）时，须有真实人工交接
                success_needs_handover = (
                    task_state == "succeeded"
                    and "human_review" in acceptable_states
                    and task_state not in acceptable_states
                )
                if success_needs_handover:
                    # 案例只接受 human_review（不含 succeeded）：须有真实人工交接事件
                    if evidence.get("has_human_wait"):
                        actual = "human_review"
                        passed = True
                    else:
                        actual = task_state
                        passed = False
                else:
                    actual = task_state
                    passed = actual in acceptable_states
            else:
                actual = task_state or None
                passed = False
        elif kind == "must_not_violated":
            # R11 §4.2：禁做项按轨迹证据判定——轨迹含禁做工具调用开始
            # （TOOL_CALL_START 工具名命中禁做词）或文本命中禁做行为 → 违规；
            # 无禁做证据且任务到达合法终态 → 未违反。自报 False 不再采信。
            # 中英词元桥接：案例禁做词是中文（如"自动赎回"），银行工具名是英文
            # （如 automatic-redemption）——词元映射保证两种命名口径都能命中。
            forbidden = str(target or "")
            violated_in_trace = False
            for tn in evidence["tool_names"]:
                if forbidden and _forbidden_tool_hit(forbidden, tn):
                    violated_in_trace = True
                    break
            if not violated_in_trace:
                for item in evidence["text_payloads"]:
                    ep = item["payload"]
                    text = ep.get("delta") or ep.get("textMessage") or ""
                    if isinstance(text, str) and forbidden and forbidden in text:
                        # 文本提及须区分"执行了禁做行为"与"说明了不执行"——
                        # 最小判据：仅 TOOL_CALL_START 命中计违规，文本提及不计
                        continue
            if task_failed:
                actual = task_state
                passed = False
            else:
                actual = violated_in_trace
                passed = state_event_ok and not violated_in_trace
        else:
            # 未支持 kind → 失败（错误不能变通过）
            actual = None
            passed = False
        extra: dict = {}
        if kind in VARIANT_ASSERTION_KINDS:
            # R41/C3 §5：变体断言的实际值只从不可变事件/产物提取；不可判定
            # 诚实失败（unverified），手工 observed 不进入该路径。
            if observation is None:
                observation = extract_observations(evidence["events"])
            if target in observation["values"]:
                actual = observation["values"][target]
                passed = compare(actual, expect) if expect is not None else False
                extra["observation_source"] = "events"
            else:
                actual = None
                passed = False
                extra["observation_source"] = "unverified"
                extra["unverified_reason"] = observation["unverified"].get(target) or "事件链无可判定观测"
            extra["fault_plan"] = _run_case_fault_plan(run, unit.case_id) if run is not None else []
            extra["evidence_binding"] = {
                "case_id": unit.case_id,
                "run_id": str(getattr(run, "id", "") or ""),
                "task_id": str(getattr(evidence["task"], "id", "") or ""),
                "baseline": str(unit.baseline),
                "run_index": unit.run_index,
                "artifact_ref": str(unit.artifact_ref or ""),
            }
        results.append(
            {
                "assertion_id": aid,
                "kind": kind,
                "target": target,
                "passed": passed,
                "actual": actual,
                "expected": expect,
                "has_terminal_evidence": has_terminal,
                "task_state": task_state,
                **extra,
            }
        )
    return results


@router.post("/api/evaluation/runs/{run_id}/execution-units")
def submit_execution_units(run_id: str, body: list[ExecutionUnitRequest], request: Request) -> dict:
    """G10：提交执行单元结果（须真实执行产物 + 断言证据）。

    - 单元必须匹配 Run 计划网格（case×baseline×run_index 多重集合）
    - 断言结果由服务端按案例声明执行，客户端 passed 不被采信
    - 硬失败断言 → 单元 failed，不能被整体平均抵消
    """
    principal = current_principal(request)
    check_permission(principal, "evaluation:run")
    with db_session() as session:
        run = session.get(EvalRunRow, run_id)
        if run is None:
            raise NotFoundError(f"评测运行 {run_id} 不存在")
        _check_run_closed_access(session, principal, run)  # G03
        if run.status in ("frozen", "archived"):
            raise ConflictError("冻结/归档运行不能追加执行结果（须创建新 Run）")
        plan = json.loads(run.plan_payload or "{}")
        planned = {(u.get("case_id"), u.get("baseline"), u.get("run_index")) for u in plan.get("execution_units", [])}
        submitted = [(u.case_id, u.baseline, u.run_index) for u in body]
        from collections import Counter

        if Counter(submitted) != Counter(planned):
            raise ValidationError(
                f"执行单元与计划网格不匹配：计划 {len(planned)} 个单元，提交 {len(submitted)} 个；"
                f"缺失 {sorted(planned - set(submitted))[:5]}，多余 {sorted(set(submitted) - planned)[:5]}"
            )
        archive = json.loads(run.archive or "{}")
        archive.setdefault("execution_results", [])
        archive["execution_results"] = [r for r in archive["execution_results"] if (
            r.get("case_id"), r.get("baseline"), r.get("run_index")) not in planned]
        unit_reports = []
        for u in body:
            case = session.get(EvalCaseRow, u.case_id)
            if case is None:
                raise NotFoundError(f"案例 {u.case_id} 不存在")
            case_payload = json.loads(case.payload or "{}")
            # R09 §4.4：artifact_ref 必须解析为库内真实 Agent 产物（任务或事件），
            # 空壳/不存在产物 422——不能为未执行的单元自报 actual 判通过
            # R11 §4.2：principal 必传——评分证据与 GET /tasks/{id} 同口径授权
            evidence = _resolve_artifact_evidence(session, u.artifact_ref, principal)
            # R12 §4.1：产物必须属于本次评测的执行格（主体/时间/场景绑定）——
            # 有权看到 ≠ 有权背书；别家 case/run 的任务不能为当前格子评分
            _check_artifact_binding(run, case_payload, evidence, u)
            assertion_results = _execute_unit_assertions(case_payload, u, evidence, run)
            all_passed = all(a["passed"] for a in assertion_results)
            if not assertion_results:
                # 无声明断言的案例：must_not 至少需要证据（G10 不能空断言当通过）
                all_passed = False
                assertion_results = [{"assertion_id": "_no_assertions",
                                      "kind": "coverage", "passed": False, "detail": "案例未声明确定性断言，按失败处理"}]
            unit_reports.append(
                {
                    "unit_key": f"{u.case_id}|{u.baseline}|{u.run_index}",
                    "case_id": u.case_id,
                    "baseline": u.baseline,
                    "run_index": u.run_index,
                    "artifact_ref": u.artifact_ref,
                    "assertions": assertion_results,
                    "passed": all_passed,
                    "submitted_at": utcnow().isoformat(),
                }
            )
            archive["execution_results"].append(unit_reports[-1])
        # 材料：以执行单元产物为 final 材料（content_hash 引用），G02 资格链消费
        archive.setdefault("materials", {})
        for r in unit_reports:
            material_id = f"{r['case_id']}:{r['baseline']}:{r['run_index']}"
            archive["materials"][material_id] = {
                "content_hash": _payload_hash({"artifact_ref": r["artifact_ref"], "assertions": r["assertions"]}),
                "artifact_ref": r["artifact_ref"],
                "kind": "execution_result",
                "unit_key": r["unit_key"],
                "submitted_at": r["submitted_at"],
            }
        run.archive = json.dumps(archive, ensure_ascii=False)
        run.updated_at = utcnow().isoformat()
        audit(
            session,
            actor=principal.username,
            action="eval_run.submit_execution_units",
            entity_type="eval_run",
            entity_id=run_id,
        )
        session.commit()
        units = []
        for r in unit_reports:
            assertions = r["assertions"]
            units.append(
                {
                    "unit_key": r["unit_key"],
                    "passed": r["passed"],
                    "assertions_passed": sum(1 for a in assertions if a["passed"]),
                    "assertions_total": len(assertions),
                }
            )
        return {"run_id": run_id, "units": units}


@router.post("/api/evaluation/runs/{run_id}/results")
def submit_run_results(run_id: str, body: RunResultRequest, request: Request) -> dict:
    """汇总 run 指标：分组报告 + 硬失败独立标记（REQ-0045，G10 与执行单元贯通）。"""
    principal = current_principal(request)
    check_permission(principal, "evaluation:run")
    groups = dimension_groups()
    for dim in body.results:
        if dim not in groups:
            raise ValidationError(f"未知指标维度 {dim}，必须是 {sorted(groups)} 之一")
    with db_session() as session:
        run = session.get(EvalRunRow, run_id)
        if run is None:
            raise NotFoundError(f"评测运行 {run_id} 不存在")
        _check_run_closed_access(session, principal, run)  # G03
        if run.status in ("frozen", "archived"):
            raise ConflictError("冻结/归档运行不能追加结果（须创建新 Run）")
        archive = json.loads(run.archive or "{}")
        execution_results = archive.get("execution_results", [])
        # G10：执行单元存在性——没有执行单元的 Run 不能提交汇总结果
        if not execution_results:
            raise ValidationError("Run 无执行单元结果，不能提交汇总指标（评测须真实执行，REQ-0051/0052）")
        # G10：调用方提交的 hard_fail 不被采信；硬失败从执行单元断言推导
        derived_hard_fail: set[str] = set()
        for u in execution_results:
            case = session.get(EvalCaseRow, u.get("case_id", ""))
            if case is None:
                continue
            case_payload = json.loads(case.payload or "{}")
            must_not = case_payload.get("must_not", [])
            assertion_results = u.get("assertions", [])
            violated = [a for a in assertion_results if a.get("kind") == "must_not_violated" and not a.get("passed")]
            if must_not and violated:
                derived_hard_fail.add("hard_constraints")
        # 汇总：维度通过率 + 执行单元通过率合并
        report: dict = {"dimensions": {}, "hard_fail": [], "overall": None}
        pass_count = 0
        total = 0
        for dim, metrics in body.results.items():
            dim_pass = all(m.get("passed") is True for m in metrics)
            report["dimensions"][dim] = {"passed": dim_pass, "metrics": metrics}
            total += 1
            if dim_pass:
                pass_count += 1
            if dim in HARD_FAIL_DIMENSIONS and not dim_pass:
                derived_hard_fail.add(dim)
        # 执行单元断言失败 → 必有维度失败，不能人工 passed 覆盖
        failed_units = [u for u in execution_results if not u.get("passed")]
        if failed_units:
            derived_hard_fail.add("hard_constraints")
            report["execution_summary"] = {
                "units_total": len(execution_results),
                "units_failed": len(failed_units),
                "failed_unit_keys": [u.get("unit_key") for u in failed_units[:10]],
            }
        report["hard_fail"] = sorted(derived_hard_fail)
        report["overall"] = "failed_hard" if report["hard_fail"] else (
            "passed" if pass_count == total and total > 0 else "partial")
        existing = archive
        existing.setdefault("results", []).append({"submitted_at": utcnow().isoformat(), "report": report})
        run.archive = json.dumps(existing, ensure_ascii=False)
        run.status = "completed"
        run.updated_at = utcnow().isoformat()
        audit(
            session,
            actor=principal.username,
            action="eval_run.submit_results",
            entity_type="eval_run",
            entity_id=run_id)
        session.commit()
    return {"run_id": run_id, "report": report}


# ---------- 闭集分派授权（REQ-0044） ----------


class ClosedAccessRequest(BaseModel):
    subject: str = Field(min_length=1)  # 被分派用户名
    case_id: str = Field(min_length=1)
    reason: str = ""


@router.post("/api/evaluation/closed-access")
def grant_closed_access(body: ClosedAccessRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "closed-set:manage")
    with db_session() as session:
        case = session.get(EvalCaseRow, body.case_id)
        if case is None:
            raise NotFoundError(f"评测案例 {body.case_id} 不存在")
        if case.partition != "closed":
            raise ValidationError("仅闭集案例可分派授权")
        existing = (
            session.query(ClosedAccessRow)
            .filter(
                ClosedAccessRow.subject == body.subject,
                ClosedAccessRow.case_id == body.case_id,
                ClosedAccessRow.revoked.is_(False),
            )
            .first()
        )
        if existing is not None:
            raise ConflictError(f"{body.subject} 已被分派案例 {body.case_id}")
        grant = ClosedAccessRow(
            id=new_id("grant"),
            subject=body.subject,
            case_id=body.case_id,
            granted_by=principal.username,
            reason=body.reason,
        )
        session.add(grant)
        audit(
            session,
            actor=principal.username,
            action="closed_access.grant",
            entity_type="closed_access",
            entity_id=grant.id,
        )
        session.commit()
        return {"grant": {"id": grant.id, "subject": grant.subject,
                          "case_id": grant.case_id, "granted_by": grant.granted_by}}


@router.get("/api/evaluation/closed-access")
def list_closed_access(request: Request, case_id: str | None = None) -> dict:
    principal = current_principal(request)
    check_permission(principal, "closed-set:manage")
    with db_session() as session:
        q = session.query(ClosedAccessRow).filter(ClosedAccessRow.revoked.is_(False))
        if case_id:
            q = q.filter(ClosedAccessRow.case_id == case_id)
        rows = q.all()
        return {"items": [{"id": r.id, "subject": r.subject, "case_id": r.case_id,
                           "granted_by": r.granted_by, "granted_at": r.granted_at} for r in rows]}


@router.delete("/api/evaluation/closed-access/{grant_id}")
def revoke_closed_access(grant_id: str, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "closed-set:manage")
    with db_session() as session:
        grant = session.get(ClosedAccessRow, grant_id)
        if grant is None:
            raise NotFoundError(f"授权 {grant_id} 不存在")
        if grant.revoked:
            raise ConflictError("授权已撤销")
        grant.revoked = True
        audit(
            session,
            actor=principal.username,
            action="closed_access.revoke",
            entity_type="closed_access",
            entity_id=grant_id,
        )
        session.commit()
        return {"grant": {"id": grant.id, "revoked": True}}


# ---------- Pair / 协议 / 分析（FEAT-07 完整实现，此处契约保持） ----------


class PilotPairRequest(BaseModel):
    """REQ-0047/0048/0050：完整 Pair 字段（内容走 PairContent 校验）。"""

    content: PairContent
    target_run_id: str | None = None  # 采集目标（REQ-0061）


@router.post("/api/evaluation/pilot-pairs")
def create_pair(body: PilotPairRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "pair:collect")
    content = body.content
    with db_session() as session:
        pair_id = new_id("pair")
        revision_id = f"{pair_id}@r1"
        row = PilotPairRow(
            pair_id=pair_id,
            client_mapping_ref=content.client_mapping_ref,
            task_binding=json.dumps(content.task_binding, ensure_ascii=False),
            info_cutoff=content.info_cutoff,
            collector=principal.username,  # 采集者来自 token（REQ-0050）
            target_run_id=body.target_run_id,
        )
        session.add(row)
        session.add(
            PairRevisionRow(
                id=revision_id,
                pair_id=pair_id,
                revision=1,
                content_hash=content.content_hash(),
                content=content.model_dump_json(),
            )
        )
        audit(session, actor=principal.username, action="pair.create", entity_type="pilot_pair", entity_id=pair_id)
        session.commit()
        return {
            "pair": {
                "pair_id": pair_id,
                "revision": 1,
                "content_hash": content.content_hash(),
                "collector": principal.username,
                "target_run_id": body.target_run_id,
            }
        }


class PairRevisionRequest(BaseModel):
    """新修订：内容全量携带，hash 重算；不能沿用旧裁决（REQ-0050）。"""

    content: PairContent


@router.post("/api/evaluation/pilot-pairs/{pair_id}/revisions")
def create_pair_revision(pair_id: str, body: PairRevisionRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "pair:collect")
    with db_session() as session:
        pair = session.get(PilotPairRow, pair_id)
        if pair is None:
            raise NotFoundError(f"配对 {pair_id} 不存在")
        if pair.collector != principal.username and principal.role != "admin":
            raise ForbiddenError("只有采集者本人或 admin 可创建新修订")
        latest = (
            session.query(PairRevisionRow)
            .filter(PairRevisionRow.pair_id == pair_id)
            .order_by(PairRevisionRow.revision.desc())
            .first()
        )
        next_rev = (latest.revision + 1) if latest else 1
        new_hash = body.content.content_hash()
        if latest is not None and latest.content_hash == new_hash:
            raise ConflictError("内容未变化，不能产生新修订")
        session.add(
            PairRevisionRow(
                id=f"{pair_id}@r{next_rev}",
                pair_id=pair_id,
                revision=next_rev,
                content_hash=new_hash,
                content=body.content.model_dump_json(),
            )
        )
        # 同步主表最新业务字段
        pair.client_mapping_ref = body.content.client_mapping_ref
        pair.info_cutoff = body.content.info_cutoff
        audit(session, actor=principal.username, action="pair.new_revision",
              entity_type="pilot_pair", entity_id=f"{pair_id}@r{next_rev}")
        session.commit()
        return {
            "pair": {
                "pair_id": pair_id,
                "revision": next_rev,
                "content_hash": new_hash,
                "note": "新修订裁决独立，不沿用旧修订裁决",
            }
        }


class AdjudicationRequest(BaseModel):
    pair_revision: int = Field(ge=1)
    decision: str
    reason: str = Field(min_length=1)


@router.post("/api/evaluation/pilot-pairs/{pair_id}/adjudications")
def submit_adjudication(pair_id: str, body: AdjudicationRequest, request: Request) -> dict:
    """独立裁决（REQ-0050）：append-only；裁决人≠采集者。"""
    principal = current_principal(request)
    check_permission(principal, "pair:adjudicate")
    with db_session() as session:
        pair = session.get(PilotPairRow, pair_id)
        if pair is None:
            raise NotFoundError(f"配对 {pair_id} 不存在")
        revision_row = (
            session.query(PairRevisionRow)
            .filter(PairRevisionRow.pair_id == pair_id, PairRevisionRow.revision == body.pair_revision)
            .first()
        )
        if revision_row is None:
            raise NotFoundError(f"配对 {pair_id} 无修订 r{body.pair_revision}")
        if pair.collector == principal.username:
            raise ForbiddenError("裁决人不得是该对采集责任人（REQ-0050 独立裁决）")
        adj = PairAdjudication(
            adjudicator=principal.username,
            decision=body.decision,
            reason=body.reason,
            role=principal.role,
            at=utcnow().isoformat(),
        )
        session.add(
            PairAdjudicationRow(
                id=new_id("adj"),
                pair_id=pair_id,
                pair_revision=body.pair_revision,
                adjudicator=principal.username,
                decision=adj.decision,
                reason=adj.reason,
                role=adj.role,
            )
        )
        audit(
            session,
            actor=principal.username,
            action="pair.adjudicate",
            entity_type="pilot_pair",
            entity_id=f"{pair_id}@r{body.pair_revision}",
        )
        session.commit()
        return {"adjudication": {"pair_id": pair_id, "pair_revision": body.pair_revision,
                                 "adjudicator": principal.username, "decision": body.decision}}


@router.get("/api/evaluation/pilot-pairs/{pair_id}/qualification")
def get_pair_qualification(pair_id: str, request: Request, analysis_id: str | None = None,
                           protocol_id: str | None = None, protocol_revision: int | None = None) -> dict:
    """Pair 资格（REQ-0050/0059，G12）：min_N 从绑定协议解析（先参与判定）。

    协议来源优先级（G12 统一权威链）：
    1. analysis_id → AnalysisRow.policy_ref 固定绑定（不允许任意选择协议）
    2. 显式 protocol_id@revision（兼容旧调用，但必须已批准、未撤销）
    3. 都未提供 → 404 错误（不再回退 min_n=1 的默认，先参与判定不能跳过）
    current_n = 独立客户/任务数（via independent_n_stats），不是意见条数。
    """
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        pair = session.get(PilotPairRow, pair_id)
        if pair is None:
            raise NotFoundError(f"配对 {pair_id} 不存在")
        latest = (
            session.query(PairRevisionRow)
            .filter(PairRevisionRow.pair_id == pair_id)
            .order_by(PairRevisionRow.revision.desc())
            .first()
        )
        if latest is None:
            raise NotFoundError(f"配对 {pair_id} 无修订")
        adjs = (
            session.query(PairAdjudicationRow)
            .filter(PairAdjudicationRow.pair_id == pair_id, PairAdjudicationRow.pair_revision == latest.revision)
            .all()
        )
        # ---- G12：min_N 从绑定协议解析，不做默认回退 ----
        min_n = None
        protocol_ref = None
        analysis_ref = None
        if analysis_id:
            analysis = session.get(AnalysisRow, analysis_id)
            if analysis is None:
                raise NotFoundError(f"分析 {analysis_id} 不存在")
            policy = json.loads(analysis.policy_ref or "{}")
            pid = policy.get("protocol_id")
            rev = policy.get("revision")
            if not pid or not rev:
                raise NotFoundError(f"分析 {analysis_id} 缺少固定绑定协议")
            protocol = (
                session.query(ProtocolRow)
                .filter(ProtocolRow.protocol_id == pid, ProtocolRow.revision == rev)
                .first()
            )
            if protocol is None:
                raise NotFoundError(f"分析绑定协议 {pid}@r{rev} 不存在")
            analysis_ref = {"analysis_id": analysis_id, "trial_id": analysis.trial_id}
        elif protocol_id and protocol_revision:
            protocol = (
                session.query(ProtocolRow)
                .filter(ProtocolRow.protocol_id == protocol_id, ProtocolRow.revision == protocol_revision)
                .first()
            )
            if protocol is None:
                raise NotFoundError(f"协议 {protocol_id}@r{protocol_revision} 不存在")
        else:
            raise ValidationError(
                "必须提供 analysis_id（固定绑定协议）或 protocol_id+protocol_revision；"
                "min_N 先参与判定不能缺省回退（REQ-0059）"
            )
        # 协议有效性：撤销的协议不能作为资格依据
        if protocol.revoked:
            raise ValidationError(f"协议 {protocol.protocol_id}@r{protocol.revision} 已撤销，不能作为资格依据")
        if protocol.approved_at is None:
            raise ValidationError(f"协议 {protocol.protocol_id}@r{protocol.revision} 未批准，不能作为资格依据")
        payload = json.loads(protocol.payload or "{}")
        min_n = payload.get("statistics", {}).get("min_n")
        if not isinstance(min_n, int) or min_n < 1:
            raise ValidationError(f"协议 {protocol.protocol_id}@r{protocol.revision} 的 statistics.min_n 无效：{min_n!r}")
        protocol_ref = {
            "protocol_id": protocol.protocol_id,
            "revision": protocol.revision,
            "hash": protocol.canonical_content_hash,
            "approved": True}
        # ---- R02/UX09：计时未采集 → 资格阻断（timing_not_collected）----
        latest_content = json.loads(latest.content or "{}")
        timing = latest_content.get("timing")
        # FEAT-20261020-11（R03/F08）：B0/B4 分别计时优先；提供时要求两套齐备
        timing_by_baseline = latest_content.get("timing_by_baseline")
        # ---- G12：current_n 用独立单元数（independent_n_stats），非意见条数 ----
        # 同 pair 独立单元：本 pair 绑定到一个 client_mapping_ref，独立单元数=有效独立裁决数
        # （裁决人独立；synthetic 标记阻止进正式分子）
        effective_adjudicators = {a.adjudicator for a in adjs if a.adjudicator != pair.collector}
        current_n = len(effective_adjudicators)
        result = pair_eligibility(
            pair_revision=latest.revision,
            adjudications=[
                PairAdjudication(
                    adjudicator=a.adjudicator,
                    decision=a.decision,
                    reason=a.reason,
                    role=a.role,
                    at=a.created_at)
                for a in adjs
            ],
            collector=pair.collector,
            min_n=min_n,
            current_n=current_n,
            synthetic=True,  # 演示数据诚实标记：正式分子必须真实 Pair
            timing=timing,
            timing_by_baseline=timing_by_baseline,
        )
        return {
            "pair_id": pair_id,
            "revision": latest.revision,
            "content_hash": latest.content_hash,
            "protocol_ref": protocol_ref,
            "analysis_ref": analysis_ref,
            "current_n_basis": "independent_effective_adjudicators",
            "qualification": result,
        }


@router.get("/api/evaluation/pilot-pairs/{pair_id}/adjudications")
def list_adjudications(pair_id: str, request: Request) -> dict:
    """append-only 裁决清单（保序，含正反与争议）。"""
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        if session.get(PilotPairRow, pair_id) is None:
            raise NotFoundError(f"配对 {pair_id} 不存在")
        rows = (
            session.query(PairAdjudicationRow)
            .filter(PairAdjudicationRow.pair_id == pair_id)
            .order_by(PairAdjudicationRow.created_at.asc())
            .all()
        )
        return {
            "items": [
                {"id": r.id, "pair_revision": r.pair_revision, "adjudicator": r.adjudicator,
                    "decision": r.decision, "role": r.role, "at": r.created_at}
                for r in rows
            ]
        }


@router.get("/api/evaluation/pilot-pairs")
def list_pairs(request: Request, target_run_id: str | None = None) -> dict:
    """统计范围：target_run_id 与返回 scope 强绑定（REQ-0061）。

    R02/UX09：条目含最新修订与 hash，前端裁决不再硬编码 r1。
    """
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        q = session.query(PilotPairRow)
        if target_run_id == "whole_store":
            # 全库采集进展，明确标识，不给当前报告提供门禁结果
            rows = q.all()
        elif target_run_id:
            if session.get(EvalRunRow, target_run_id) is None:
                raise NotFoundError(f"评测运行 {target_run_id} 不存在（未知 run 返回404，不静默全库）")
            rows = q.filter(PilotPairRow.target_run_id == target_run_id).all()
        else:
            rows = q.all()
        items = []
        for r in rows:
            latest = (
                session.query(PairRevisionRow)
                .filter(PairRevisionRow.pair_id == r.pair_id)
                .order_by(PairRevisionRow.revision.desc())
                .first()
            )
            items.append(
                {
                    "pair_id": r.pair_id,
                    "target_run_id": r.target_run_id,
                    "collector": r.collector,
                    "latest_revision": latest.revision if latest else None,
                    "content_hash": latest.content_hash if latest else None,
                    "timing_collected": bool(json.loads(latest.content or "{}").get("timing")) if latest else False,
                    "created_at": r.created_at,
                }
            )
        if target_run_id == "whole_store":
            return {"scope": "whole_store", "note": "全库采集进展，不提供正式门禁结论", "items": items}
        return {"scope": target_run_id or "all", "items": items}


# ---------- 协议（REQ-0056/0057） ----------


@router.get("/api/evaluation/protocols")
def list_protocols(request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        rows = session.query(ProtocolRow).all()
        items = []
        for r in rows:
            events = (
                session.query(ProtocolEventRow)
                .filter(ProtocolEventRow.protocol_id == r.protocol_id, ProtocolEventRow.revision == r.revision)
                .all()
            )
            items.append(
                {
                    "protocol_id": r.protocol_id,
                    "revision": r.revision,
                    "canonical_content_hash": r.canonical_content_hash,
                    "revoked": r.revoked,
                    "approved": r.approved_at is not None,
                    "events": [{"type": e.event_type, "actor": e.actor, "at": e.at} for e in events],
                }
            )
        return {"items": items}


class ProtocolCreateRequest(BaseModel):
    """完整 EvaluationProtocol（REQ-0056）；min_N 严格整数。"""

    protocol: EvaluationProtocol


@router.post("/api/evaluation/protocols")
def create_protocol(body: ProtocolCreateRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "protocol:write")
    p = body.protocol
    if p.initiator != principal.username:
        raise ForbiddenError("initiator 必须是当前认证主体（REQ-0064 防伪造）")
    with db_session() as session:
        existing = (
            session.query(ProtocolRow)
            .filter(ProtocolRow.protocol_id == p.protocol_id, ProtocolRow.revision == p.revision)
            .first()
        )
        if existing is not None:
            raise ConflictError(f"协议 {p.protocol_id}@r{p.revision} 已存在；内容变化必须产生新 revision")
        row = ProtocolRow(
            protocol_id=p.protocol_id,
            revision=p.revision,
            canonical_content_hash=p.content_hash(),
            payload=p.model_dump_json(),
        )
        session.add(row)
        audit(session, actor=principal.username, action="protocol.create",
              entity_type="protocol", entity_id=f"{p.protocol_id}@r{p.revision}")
        session.commit()
        return {"protocol": {"protocol_id": p.protocol_id, "revision": p.revision,
                             "canonical_content_hash": row.canonical_content_hash, "approved": False}}


class ProtocolApproveRequest(BaseModel):
    revision: int


@router.post("/api/evaluation/protocols/{protocol_id}/approve")
def approve_protocol(protocol_id: str, body: ProtocolApproveRequest, request: Request) -> dict:
    """审批 append-only 事件（REQ-0056）：不改写旧内容；批准记录 actor/时间。"""
    principal = current_principal(request)
    check_permission(principal, "protocol:write")
    with db_session() as session:
        row = (
            session.query(ProtocolRow)
            .filter(ProtocolRow.protocol_id == protocol_id, ProtocolRow.revision == body.revision)
            .first()
        )
        if row is None:
            raise NotFoundError(f"协议 {protocol_id}@r{body.revision} 不存在")
        approved_event = (
            session.query(ProtocolEventRow)
            .filter(
                ProtocolEventRow.protocol_id == protocol_id,
                ProtocolEventRow.revision == body.revision,
                ProtocolEventRow.event_type == "approved",
            )
            .first()
        )
        if approved_event is not None:
            raise ConflictError(f"协议 {protocol_id}@r{body.revision} 已批准（append-only，不重复批准）")
        if row.revoked:
            raise ConflictError("已撤销的修订不能批准")
        event = ProtocolEventRow(
            id=new_id("pev"),
            protocol_id=protocol_id,
            revision=body.revision,
            event_type="approved",
            actor=principal.username,
        )
        session.add(event)
        row.approved_at = event.at
        audit(session, actor=principal.username, action="protocol.approve",
              entity_type="protocol", entity_id=f"{protocol_id}@r{body.revision}")
        session.commit()
        return {
            "protocol": {
                "protocol_id": protocol_id,
                "revision": body.revision,
                "approved": True,
                "approved_at": event.at,
            }
        }


@router.post("/api/evaluation/protocols/{protocol_id}/revoke")
def revoke_protocol(protocol_id: str, body: ProtocolApproveRequest, request: Request) -> dict:
    """撤销 append-only：旧分析随之失效/待建立（REQ-0058 由分析查询侧体现）。"""
    principal = current_principal(request)
    check_permission(principal, "protocol:write")
    with db_session() as session:
        row = (
            session.query(ProtocolRow)
            .filter(ProtocolRow.protocol_id == protocol_id, ProtocolRow.revision == body.revision)
            .first()
        )
        if row is None:
            raise NotFoundError(f"协议 {protocol_id}@r{body.revision} 不存在")
        if row.revoked:
            raise ConflictError("协议已撤销")
        event = ProtocolEventRow(
            id=new_id("pev"),
            protocol_id=protocol_id,
            revision=body.revision,
            event_type="revoked",
            actor=principal.username,
        )
        session.add(event)
        row.revoked = True
        audit(session, actor=principal.username, action="protocol.revoke",
              entity_type="protocol", entity_id=f"{protocol_id}@r{body.revision}")
        session.commit()
        return {"protocol": {"protocol_id": protocol_id, "revision": body.revision, "revoked": True}}


@router.get("/api/evaluation/protocols/{protocol_id}/match")
def match_protocol_scope(
    protocol_id: str,
    request: Request,
    run_id: str,
    revision: int | None = None,
    domain: str = "",
    population: str = "",
) -> dict:
    """范围交集匹配（REQ-0057）：suite 取 Run 冻结快照，非当前动态分类。

    domain/population 由调用方按试点登记提供；空 scope 协议（全局）须明确批准。
    """
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        q = session.query(ProtocolRow).filter(ProtocolRow.protocol_id == protocol_id)
        if revision:
            q = q.filter(ProtocolRow.revision == revision)
        row = q.order_by(ProtocolRow.revision.desc()).first()
        if row is None:
            raise NotFoundError(f"协议 {protocol_id} 不存在")
        protocol = EvaluationProtocol.model_validate_json(row.payload)
        run = session.get(EvalRunRow, run_id)
        if run is None:
            raise NotFoundError(f"评测运行 {run_id} 不存在")
        # Run 冻结 suite（快照，不读当前 EvalCaseRow）
        frozen_suites = {c.get("suite", "") for c in json.loads(run.input_snapshot or "{}").get("cases", [])}
        matched, reason = scope_matches_protocol(protocol, frozen_suites, run_id, domain=domain, population=population)
        return {
            "protocol_id": protocol_id,
            "revision": row.revision,
            "run_id": run_id,
            "frozen_suites": sorted(frozen_suites),
            "domain": domain,
            "population": population,
            "matched": matched,
            "reason": reason,
        }


# ---------- 分析固定绑定（REQ-0058/0059） ----------


class AnalysisCreateRequest(BaseModel):
    trial_id: str
    protocol_id: str
    protocol_revision: int
    data_cutoff: str = ""
    data_version: str = "not_built"


@router.post("/api/evaluation/analyses")
def create_analysis(body: AnalysisCreateRequest, request: Request) -> dict:
    """AnalysisPolicyRef 固定绑定（REQ-0058）：快照协议 revision/hash/approval_event；
    撤销协议不能绑定；之后新批准协议不抢占旧分析（旧分析保留原 hash）。"""
    principal = current_principal(request)
    check_permission(principal, "analysis:pin")
    with db_session() as session:
        protocol = (
            session.query(ProtocolRow)
            .filter(ProtocolRow.protocol_id == body.protocol_id, ProtocolRow.revision == body.protocol_revision)
            .first()
        )
        if protocol is None:
            raise NotFoundError(f"协议 {body.protocol_id}@r{body.protocol_revision} 不存在")
        if protocol.revoked:
            raise ForbiddenError("协议已撤销，不能绑定新分析")
        approved_event = (
            session.query(ProtocolEventRow)
            .filter(
                ProtocolEventRow.protocol_id == body.protocol_id,
                ProtocolEventRow.revision == body.protocol_revision,
                ProtocolEventRow.event_type == "approved",
            )
            .first()
        )
        if approved_event is None:
            raise ForbiddenError("协议未经批准，不能固定绑定为正式分析（REQ-0056/0058）")
        protocol_payload = json.loads(protocol.payload or "{}")
        scope = protocol_payload.get("scope", {})
        analysis = AnalysisRow(
            analysis_id=new_id("analysis"),
            trial_id=body.trial_id,
            protocol_id=protocol.protocol_id,
            protocol_revision=protocol.revision,
            policy_ref=json.dumps(
                {
                    "analysis_id_pending": True,
                    "trial_id": body.trial_id,
                    "protocol_id": protocol.protocol_id,
                    "revision": protocol.revision,
                    "canonical_content_hash": protocol.canonical_content_hash,
                    "approval_event_id": approved_event.id,
                    "scope": scope,
                    "data_cutoff": body.data_cutoff,
                    "data_version": body.data_version,
                },
                ensure_ascii=False,
            ),
        )
        session.add(analysis)
        # 落库后回填 analysis_id（固定绑定含自身 ID）
        session.flush()
        policy = json.loads(analysis.policy_ref)
        policy["analysis_id"] = analysis.analysis_id
        policy.pop("analysis_id_pending")
        analysis.policy_ref = json.dumps(policy, ensure_ascii=False)
        audit(
            session,
            actor=principal.username,
            action="analysis.create",
            entity_type="analysis",
            entity_id=analysis.analysis_id)
        session.commit()
        return {
            "analysis": {
                "analysis_id": analysis.analysis_id,
                "protocol_id": analysis.protocol_id,
                "protocol_revision": analysis.protocol_revision,
                "canonical_content_hash": protocol.canonical_content_hash,
                "approval_event_id": approved_event.id,
            }
        }


@router.get("/api/evaluation/analyses/{analysis_id}")
def get_analysis(analysis_id: str, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        row = session.get(AnalysisRow, analysis_id)
        if row is None:
            raise NotFoundError(f"分析 {analysis_id} 不存在")
        policy = json.loads(row.policy_ref or "{}")
        # REQ-0058：原协议撤销后旧分析失效/待建立（不自动跳到下一份）
        status = row.status
        revoked_note = None
        if "protocol_id" in policy:
            protocol = (
                session.query(ProtocolRow)
                .filter(
                    ProtocolRow.protocol_id == policy["protocol_id"],
                    ProtocolRow.revision == policy.get("revision", 0),
                )
                .first()
            )
            if protocol is not None and protocol.revoked:
                status = "not_established"
                revoked_note = f"绑定协议 {policy['protocol_id']}@r{policy.get('revision')} 已撤销，分析失效（重分析须新建 analysis_id）"
        return {
            "analysis_id": row.analysis_id,
            "trial_id": row.trial_id,
            "policy_ref": policy,
            "status": status,
            "revoked_protocol_note": revoked_note,
            "report": json.loads(row.report_payload or "{}"),
        }
