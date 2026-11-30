# -*- coding: utf-8 -*-
"""确定性引擎 HTTP API（REQ-0014—0028/0068）：包装 FEAT-03 四个引擎。

前端业务页面直接调用；所有端点 RBAC `analysis:run`；输入校验失败 400 带结构化错误；
引擎输出带 engine_version（可追溯）。引擎无状态可重放：同输入+seed 同输出。
"""
from __future__ import annotations

import dataclasses
import json
from typing import Any

from fastapi import APIRouter, Request
from pydantic import BaseModel, Field

from ..auth import audit, current_principal
from ..config import get_settings
from ..db import AgentEventRow, AlertRow, db_session, utcnow
from ..engines import liquidity as liq
from ..engines import lookthrough, saa, valuation
from ..errors import ConflictError, NotFoundError, ValidationError
from ..exposure_state import resolve_exposure_state
from ..rbac import check_permission
from ..seed import REF_AS_OF

router = APIRouter()


def _to_dict(obj: Any) -> dict:
    """dataclass → dict（嵌套列表递归）。"""

    def conv(node):
        if dataclasses.is_dataclass(node) and not isinstance(node, type):
            return {k: conv(v) for k, v in dataclasses.asdict(node).items()}
        return node

    return conv(obj)


def _audit_engine(request: Request, engine: str, payload: dict) -> None:
    principal = current_principal(request)
    with db_session() as session:
        # FEAT-20261020-11（R03/F02/T5）：审计键值都落 payload_safe，
        # 使"针对某客户的求解"可据 client_id/as_of/mode 对账，而不是只看键名。
        audit(
            session,
            actor=principal.username,
            action=f"analysis.{engine}",
            entity_type="analysis",
            entity_id=engine,
            new_ref=str(sorted(payload.keys())),
            payload_safe=payload,
        )
        session.commit()


# ---------- 持仓穿透（REQ-0017） ----------


class LookthroughBody(BaseModel):
    holdings: list[dict] = Field(default_factory=list)
    underlying_map: dict[str, list[dict]] = Field(default_factory=dict)
    max_depth: int = 5


@router.post("/api/analysis/lookthrough")
def run_lookthrough_api(body: LookthroughBody, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:run")
    if not body.holdings:
        raise ValidationError("holdings 不能为空")
    result = lookthrough.run_lookthrough(
        lookthrough.LookthroughInput(
            holdings=body.holdings,
            underlying_map=body.underlying_map,
            max_depth=body.max_depth)
    )
    _audit_engine(request, "lookthrough", {"holdings": len(body.holdings)})
    return {"result": _to_dict(result)}


# ---------- SAA（REQ-0018—0021） ----------


class SAAConstraintsBody(BaseModel):
    min_weights: dict[str, float] = Field(default_factory=dict)
    max_weights: dict[str, float] = Field(default_factory=dict)
    asset_class_limits: dict[str, float] = Field(default_factory=dict)
    cash_floor: float = 0.0
    illiquid_cap: float = 1.0
    current_weights: dict[str, float] = Field(default_factory=dict)
    reference_weights: dict[str, float] = Field(default_factory=dict)
    turnover_penalty: float = 0.0
    transaction_cost_bps: dict[str, float] = Field(default_factory=dict)
    fixed_illiquid_weights: dict[str, float] = Field(default_factory=dict)
    # FEAT-20261028-52 C1（R38/REQ-0019）：发行人/底层集中与可售限制。
    # client_bound 模式下 asset_tradable/asset_issuers/asset_underlyings 由
    # 服务端权威快照覆盖（请求只可提交收紧型 issuer/underlying 上限）。
    issuer_limits: dict[str, float] = Field(default_factory=dict)
    underlying_limits: dict[str, float] = Field(default_factory=dict)
    tradable_only: bool = False
    asset_issuers: dict[str, str] = Field(default_factory=dict)
    asset_underlyings: dict[str, list[str]] = Field(default_factory=dict)
    asset_tradable: dict[str, bool] = Field(default_factory=dict)


class SAABody(BaseModel):
    cma: dict  # {asset_classes, expected_returns, volatilities, correlation_matrix}
    constraints: SAAConstraintsBody
    asset_classes_map: dict[str, str] = Field(default_factory=dict)
    # FEAT-20261020-11（R03/F02）：客户上下文快照——前端从授权端点取快照后随请求提交，
    # 服务端写入审计，使"针对某客户的求解"可对账（client_id/资料截止/持仓截止/输入模式）。
    client_context: dict = Field(default_factory=dict)
    alpha: float = Field(default=0.95, gt=0.0, lt=1.0)  # G06：CVaR 置信域 (0,1)
    n_scenarios: int = Field(default=200, ge=1)  # G06：场景数 ≥1
    seed: int = 42
    iterations: int = Field(default=400, ge=1)


# R09 §4.1（R03/F02）：client_bound 求解的权威硬约束底座字段——服务端按授权快照
# 构建，请求只允许表达"收紧"（更严的 min/max/cap），任何放宽都是 422。
# 缺省键视为"未提交"（不与权威值比较），不视为 0。
def _strictness_violations(requested: dict, authoritative: dict) -> list[str]:
    """R09 §4.1：请求约束相对权威底座的放宽判定。

    只比较权威底座存在的键；请求缺失该键 = 未提交（允许，按权威值求解）。
    - min/floor 类（cash_floor、min_weights）：请求值 < 权威值 = 放宽；
    - cap/max 类（illiquid_cap、asset_class_limits、max_weights）：请求值 > 权威值 = 放宽；
    - current_weights / fixed_illiquid_weights：事实字段，不可自报（与权威不一致即拒）。
    """
    violations: list[str] = []

    def _cmp(label: str, req_val, auth_val, *, higher_is_looser: bool) -> None:
        if req_val is None:
            return
        try:
            rv, av = float(req_val), float(auth_val)
        except (TypeError, ValueError):
            violations.append(f"{label} 非数值：{req_val!r}")
            return
        tol = 1e-9
        if higher_is_looser and rv > av + tol:
            violations.append(f"{label} 请求 {rv:.4f} 高于权威值 {av:.4f}（放宽客户硬约束）")
        if not higher_is_looser and rv < av - tol:
            violations.append(f"{label} 请求 {rv:.4f} 低于权威值 {av:.4f}（放宽客户硬约束）")

    auth_cons = authoritative.get("constraints") or {}
    _cmp("cash_floor", requested.get("cash_floor"), auth_cons.get("cash_floor"), higher_is_looser=False)
    _cmp("illiquid_cap", requested.get("illiquid_cap"), auth_cons.get("illiquid_cap"), higher_is_looser=True)
    auth_limits = auth_cons.get("asset_class_limits") or {}
    if auth_limits:
        for k, v in (requested.get("asset_class_limits") or {}).items():
            _cmp(f"asset_class_limits.{k}", v, auth_limits.get(k, 1.0), higher_is_looser=True)
    # 事实字段：自报权重与权威快照不一致（容差外）即拒，不区分方向
    for fact_key in ("current_weights", "fixed_illiquid_weights"):
        req_map = requested.get(fact_key) or {}
        auth_map = authoritative.get(fact_key) or {}
        for k, v in req_map.items():
            av = auth_map.get(k)
            if av is None:
                violations.append(f"{fact_key}.{k} 不在权威快照中（不能自报持仓事实）")
                continue
            try:
                if abs(float(v) - float(av)) > 1e-6:
                    violations.append(f"{fact_key}.{k} 请求 {float(v):.4f} 与权威快照 {float(av):.4f} 不一致")
            except (TypeError, ValueError):
                violations.append(f"{fact_key}.{k} 非数值：{v!r}")
    return violations


def _authoritative_constraints(snapshot: dict) -> dict:
    """R09 §4.1：从授权快照构建引擎约束底座（服务端权威，不信任请求）。

    R43/SAA-ZERO-CAP（REQ-0019/0021）：数值语义按"键是否存在且非 None"判定，
    不得用 `or` 缺省——权威 0%（合法且常见：禁止非流动性资产）被
    `float(cons.get("illiquid_cap") or 1.0)` 抹成 100%，后续预检/交集/后验
    全部失效，引擎反而产出可行候选（假绿）。0.0 与"未声明"是两种语义。
    """
    cons = dict(snapshot.get("constraints") or {})

    def _num(key: str, default: float) -> float:
        value = cons.get(key)
        return default if value is None else float(value)

    out = {
        "asset_class_limits": dict(cons.get("asset_class_limits") or {}),
        "cash_floor": _num("cash_floor", 0.0),
        "illiquid_cap": _num("illiquid_cap", 1.0),
        "current_weights": dict(snapshot.get("current_weights") or {}),
        "fixed_illiquid_weights": dict(snapshot.get("fixed_illiquid_weights") or {}),
    }
    return out


def _intersect_constraints(authoritative: dict, requested_unset: dict, requested: dict) -> tuple[dict, dict]:
    """R11 §4.1（R03/F02）：权威底座与请求收紧项的可行域交集合并。

    同一维度取更严者：floor/min 取较大者，cap/max 取较小者，类别限制逐键取较小者。
    未提交键（不在 requested_unset 中）按权威值——缺省不等于 0 或 1，
    不能用 or 默认值把权威值抹掉。放宽已由 _strictness_violations 拒绝（422），
    因此本函数假定 requested_unset 中的显式键只能是收紧或相等。
    返回 (合并后的引擎约束 dict, effective_constraints 展示字典)。
    """
    merged = dict(authoritative)
    effective: dict = {}
    # cash_floor：floor 取较大者（请求 0.8 > 权威 0 → 生效 0.8）
    if "cash_floor" in requested_unset:
        req_floor = float(requested.get("cash_floor") or 0.0)
        merged["cash_floor"] = max(float(authoritative.get("cash_floor") or 0.0), req_floor)
        effective["cash_floor"] = {
            "authoritative": float(authoritative.get("cash_floor") or 0.0),
            "requested": req_floor,
            "effective": merged["cash_floor"],
        }
    else:
        effective["cash_floor"] = {
            "authoritative": float(authoritative.get("cash_floor") or 0.0),
            "requested": None,
            "effective": float(authoritative.get("cash_floor") or 0.0),
        }
    # illiquid_cap：cap 取较小者（请求 0.1 < 权威 1.0 → 生效 0.1）
    if "illiquid_cap" in requested_unset and requested.get("illiquid_cap") is not None:
        req_cap = float(requested.get("illiquid_cap"))
        merged["illiquid_cap"] = min(float(authoritative.get("illiquid_cap")), req_cap)
        effective["illiquid_cap"] = {
            "authoritative": float(authoritative.get("illiquid_cap")),
            "requested": req_cap,
            "effective": merged["illiquid_cap"],
        }
    else:
        effective["illiquid_cap"] = {
            "authoritative": float(authoritative.get("illiquid_cap")),
            "requested": None,
            "effective": float(authoritative.get("illiquid_cap")),
        }
    # asset_class_limits：逐键取较小者（cap），未提交键按权威值
    auth_limits = dict(authoritative.get("asset_class_limits") or {})
    req_limits = requested_unset.get("asset_class_limits") or {}
    merged_limits = dict(auth_limits)
    for k, v in req_limits.items():
        av = auth_limits.get(k)
        if av is None:
            continue  # 权威无此键：请求不能新增放宽（由放宽检测兜底；新增键视为收紧限制）
        merged_limits[k] = min(float(av), float(v))
    merged["asset_class_limits"] = merged_limits
    effective["asset_class_limits"] = merged_limits
    # min_weights / max_weights：请求逐键与权威（默认 0/1）取交——
    # 权威快照不产出单资产上下限，这里语义为"请求只能收紧"：
    # min 取较大者、max 取较小者（相对引擎默认 0/1 即请求值本身）
    merged["min_weights"] = dict(requested.get("min_weights") or {})
    merged["max_weights"] = dict(requested.get("max_weights") or {})
    merged["reference_weights"] = requested.get("reference_weights") or {}
    merged["turnover_penalty"] = requested.get("turnover_penalty") or 0.0
    merged["transaction_cost_bps"] = requested.get("transaction_cost_bps") or {}
    effective["min_weights"] = merged["min_weights"]
    effective["max_weights"] = merged["max_weights"]
    return merged, effective


@router.post("/api/analysis/saa")
def run_saa_api(body: SAABody, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:run")
    # R08 §3.4（R07§4.4/R06/N01）：client_bound 模式必须授权并按服务端权威快照
    # 判定数据质量——未知分类敞口（unknown_class_mv>0）阻断求解，不能把
    # 已分类部分静默归一成"完整客户方案"；standalone 独立试算保留自由。
    # R09 §4.1（R03/F02）：client_bound 进一步升级为服务端权威约束底座——
    # 硬约束（上限/下限/锁定/当前权重）由快照构建，请求只允许收紧；
    # 清空 constraints 或伪造 current_weights 不再能绕过不可售锁定。
    client_context = body.client_context or {}
    authoritative_snapshot: dict | None = None
    authoritative_constraints: dict | None = None
    if str(client_context.get("mode", "")) == "client_bound":
        client_id = str(client_context.get("client_id") or "")
        if not client_id:
            raise ValidationError("client_bound 模式必须携带 client_id（绑定身份求解）；独立试算请用 standalone")
        from .clients import get_client_constraint_snapshot

        # 复用授权+权威快照解析（不信任请求自报约束）
        snap = get_client_constraint_snapshot(client_id, request)
        unknown = float(snap.get("unknown_class_mv") or 0.0)
        if unknown > 0:
            raise ValidationError(
                f"客户 {client_id} 存在 {unknown:.2f} 万元未分类敞口（占组合 "
                f"{float(snap.get('unclassified_ratio') or 0.0):.2%}）：client_bound 求解需完整分类口径，"
                "请先补齐资产主数据分类，或改用 standalone 独立情景试算（结果不代表客户实际组合）"
            )
        # R09 §4.1：as_of 一致性——请求声明与快照不一致是可诊断冲突，不静默接受旧截止。
        # 比较按日期部分规范化（"2026-10-01" 与 "2026-10-01T00:00:00+08:00" 视为同一截止日），
        # 只拒绝真正的截止日偏移（用旧日期绕过锁定的场景）。
        req_as_of = str(client_context.get("as_of") or "")
        if req_as_of:
            snap_as_of = str(snap.get("as_of") or "")
            if req_as_of[:10] != snap_as_of[:10]:
                raise ValidationError(
                    f"client_bound 求解的截止时点与客户权威快照不一致：请求 {req_as_of}，快照 {snap_as_of}"
                    "（持仓/约束已更新；请刷新快照后按当前截止求解，不能用旧截止绕过锁定）"
                )
        # R09 §4.1：放宽/伪造检测——任何相对权威底座的放宽或事实字段不一致都是 422。
        # exclude_unset 只取显式提交的键：Pydantic 缺省值（如 illiquid_cap=1.0）
        # 不代表用户提交了放宽值，缺省键按权威值求解（不参与比较）。
        violations = _strictness_violations(body.constraints.model_dump(exclude_unset=True), snap)
        if violations:
            raise ValidationError(
                f"client_bound 求解不能放宽或伪造客户硬约束（权威快照截至 {snap.get('as_of')}）："
                f"{'；'.join(violations[:8])}。"
                "情景试算请用 standalone（结果不代表客户实际组合）；放宽须走显式豁免审批"
            )
        authoritative_snapshot = snap
        authoritative_constraints = _authoritative_constraints(snap)
    try:
        saa.validate_cma(body.cma)
    except saa.CMAValidationError as exc:
        raise ValidationError(f"CMA 校验失败：{exc}") from exc
    if authoritative_constraints is not None:
        # R11 §4.1（R03/F02）：权威底座 + 请求收紧项逐维交集合并——
        # cash_floor 取较大者、illiquid_cap/asset_class_limits 取较小者；
        # 请求 0.8 现金下限不再被权威 0 覆盖（收紧生效，冲突由引擎预检报告）。
        cons, effective_constraints_payload = _intersect_constraints(
            authoritative_constraints,
            body.constraints.model_dump(exclude_unset=True),
            body.constraints.model_dump(),
        )
        # FEAT-20261028-52 C1（R38/REQ-0019）：client_bound 的发行人/底层/可售
        # 权威输入——可售标志与底层映射来自持仓事实（请求自报一律覆盖为权威值，
        # 不可伪造"可售"绕过锁定）；issuer/underlying 上限由请求提交（收紧型
        # 约束，权威底座无既有上限时不构成放宽）。
        # FEAT-20261028-53（R39/C1-AUTHORITATIVE-EXPOSURE-AXIS）：底层映射按
        # 求解轴提升——快照产品级 asset_underlyings 的键是产品 ID（fund-pe-01），
        # 而类别轴求解的键是类别名；未提升时映射未命中 → pe-company-x 敞口被
        # 算成 0（19.84% 穿透 > 10% 仍返回 suboptimal 候选）。class_underlyings
        # 为服务端按类别聚合的产品底层并集（权威分组，非均分/改名），优先采用；
        # 产品级映射仅在键恰与求解资产同名时保留（兼容产品级求解轴）。
        c1_inputs = authoritative_snapshot.get("c1_inputs") or {}
        cons["asset_tradable"] = dict(c1_inputs.get("asset_tradable") or {})
        axis_underlyings: dict[str, list[str]] = {}
        class_u = c1_inputs.get("class_underlyings") or {}
        if isinstance(class_u, dict):
            for k, v in class_u.items():
                if isinstance(v, list):
                    axis_underlyings[str(k)] = [str(x) for x in v]
        for k, v in (c1_inputs.get("asset_underlyings") or {}).items():
            if k in (body.cma.get("asset_classes") or []) and k not in axis_underlyings:
                axis_underlyings[k] = [str(x) for x in v]
        cons["asset_underlyings"] = axis_underlyings
        # FEAT-20261029-54（R40/C1-WEIGHTED-EXPOSURE）：产品→底层加权敞口矩阵
        # （类别内按产品市值占比，同底层跨产品合并）+ 锁定最低敞口（不可售持仓
        # 折算组合占比）+ 未知构成类别。缺资料类别在引擎预检 fail-closed，
        # 不再按底层数量均分；API/Agent/复核/冻结/报告同一合同。
        # R41/C1：核验状态走唯一转换器——凡非 complete/verified（unknown、
        # assumed_equal_split、缺失、显式 false）均进入未核验集合，引擎在存在
        # 底层上限时 fail-closed，不再把假定均分当已核验。
        cons.update(resolve_exposure_state(c1_inputs).engine_fields())
        cons["issuer_limits"] = dict(body.constraints.issuer_limits or {})
        cons["underlying_limits"] = dict(body.constraints.underlying_limits or {})
        cons["tradable_only"] = bool(body.constraints.tradable_only)
        cons["asset_issuers"] = dict(body.constraints.asset_issuers or {})
        cons = saa.SAAConstraints(**cons)
    else:
        cons = saa.SAAConstraints(**body.constraints.model_dump())
        effective_constraints_payload = None
    result = saa.run_saa(
        saa.SAARequest(
            cma=body.cma,
            constraints=cons,
            asset_classes_map=body.asset_classes_map,
            alpha=body.alpha,
            n_scenarios=body.n_scenarios,
            seed=body.seed,
            iterations=body.iterations,
        )
    )
    audit_keys = {"seed": body.seed, "alpha": body.alpha}
    if body.client_context:
        audit_keys["client_id"] = str(body.client_context.get("client_id", ""))
        audit_keys["as_of"] = str(body.client_context.get("as_of", ""))
        audit_keys["mode"] = str(body.client_context.get("mode", "client_bound"))
    if authoritative_snapshot is not None:
        # R09 §4.1：审计附权威求解标记（约束来源可对账）
        audit_keys["constraint_source"] = "authoritative_snapshot"
        audit_keys["authoritative"] = True
    _audit_engine(request, "saa", audit_keys)
    payload = {"result": _to_dict(result)}
    if authoritative_snapshot is not None:
        payload["client_snapshot"] = {
            "client_id": authoritative_snapshot.get("client_id"),
            "as_of": authoritative_snapshot.get("as_of"),
            "holdings_as_of": authoritative_snapshot.get("holdings_as_of"),
            "constraint_source": "authoritative_snapshot",
        }
        # R11 §4.1：生效约束三列对照（客户底线 / 本次条件 / 最终生效值）
        if effective_constraints_payload is not None:
            payload["effective_constraints"] = effective_constraints_payload
    return payload


class GoalSimBody(BaseModel):
    cma: dict
    weights: dict[str, float]
    horizon_months: int = 12
    initial_value: float = 100.0
    target_amount: float = 120.0
    monthly_contribution: float = 0.0
    n_paths: int = 500
    seed: int = 42


@router.post("/api/analysis/goal-simulation")
def run_goal_sim_api(body: GoalSimBody, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:run")
    try:
        result = saa.run_goal_simulation(
            cma=body.cma,
            weights=body.weights,
            horizon_months=body.horizon_months,
            initial_value=body.initial_value,
            target_amount=body.target_amount,
            monthly_contribution=body.monthly_contribution,
            n_paths=body.n_paths,
            seed=body.seed,
        )
    except saa.CMAValidationError as exc:
        raise ValidationError(f"CMA 校验失败：{exc}") from exc
    _audit_engine(request, "goal_simulation", {"seed": body.seed, "periods": body.horizon_months})
    return {"result": result}


# ---------- 另类估值（REQ-0022—0025） ----------


class QualityBody(BaseModel):
    nav_date: str | None = None
    as_of_date: str
    max_nav_age_days: int = 90
    has_financials: bool = True
    has_cashflow: bool = True
    has_terms: bool = True
    has_market_price: bool = False


class CalibrationBackfillBody(BaseModel):
    """FEAT-20261028-52 C2（R38/REQ-0025）：事后回填参照值记录。

    无 backfill → 原结果 calibration_status 维持 not_calibrated。
    """

    target_type: str = Field(
        description="参照目标类型：gp_report_nav/internal_analysis/expert_approved/secondary_realizable/actual_exit"
    )
    source: str = Field(min_length=1)
    reference_time: str = Field(min_length=1)
    information_cutoff: str = Field(min_length=1, description="信息截止日，须 ≥ 原估值 as_of 才算同口径")
    comparability: str = Field(min_length=1)
    actual_value: float
    original_value: float | None = None
    adjustment_note: str | None = None


class ValuationBody(BaseModel):
    asset_id: str
    quality: QualityBody
    book_value: float = 0.0
    comps: list[dict] = Field(default_factory=list)
    exit_multiple: float | None = None
    exit_metric_value: float | None = None
    entry_cost: float | None = None
    dcf_cashflows: list[dict] = Field(default_factory=list)
    discount_rate: float | None = None
    terminal_growth: float | None = None
    secondary_discount: float | None = None
    external_reference: dict | None = None
    method_weights: dict[str, float] = Field(default_factory=dict)
    manual_adjustments: list[dict] = Field(default_factory=list)
    calibration_backfill: CalibrationBackfillBody | None = None


@router.post("/api/analysis/valuation")
def run_valuation_api(body: ValuationBody, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:run")
    # R38/W8：日期非法（not-a-date 等）在质量检查即拒绝——结构化 422，
    # 不再让裸 ValueError 落到 500。
    try:
        q = valuation.check_quality(
            asset_id=body.asset_id,
            nav_date=body.quality.nav_date,
            as_of_date=body.quality.as_of_date,
            max_nav_age_days=body.quality.max_nav_age_days,
            has_financials=body.quality.has_financials,
            has_cashflow=body.quality.has_cashflow,
            has_terms=body.quality.has_terms,
            has_market_price=body.quality.has_market_price,
        )
    except valuation.ValuationInputError as exc:
        raise ValidationError(f"估值输入参数非法：{exc}") from exc  # 422 结构化
    except (TypeError, ValueError) as exc:
        raise ValidationError(f"估值质量检查输入非法：{exc}") from exc
    req = valuation.ValuationRequest(
        asset_id=body.asset_id,
        quality=q,
        book_value=body.book_value,
        comps=body.comps,
        exit_multiple=body.exit_multiple,
        exit_metric_value=body.exit_metric_value,
        entry_cost=body.entry_cost,
        dcf_cashflows=body.dcf_cashflows,
        discount_rate=body.discount_rate,
        terminal_growth=body.terminal_growth,
        secondary_discount=body.secondary_discount,
        external_reference=body.external_reference,
        method_weights=body.method_weights,
        manual_adjustments=body.manual_adjustments,
    )
    try:
        result = valuation.run_valuation(req)
    except valuation.ValuationInputError as exc:
        raise ValidationError(f"估值输入参数非法：{exc}") from exc  # G06：结构化 4xx，不是 500
    _audit_engine(request, "valuation", {"asset_id": body.asset_id})
    out: dict = {"result": _to_dict(result)}
    # FEAT-20261028-52 C2（R38/REQ-0025）：事后回填校准
    # 无 backfill → calibration_status 维持 not_calibrated（不冒充校准完成）。
    if body.calibration_backfill:
        try:
            calibration = valuation.compute_calibration(
                body.calibration_backfill.model_dump(), result, original_as_of=body.quality.as_of_date
            )
        except valuation.CalibrationInputError as exc:
            raise ValidationError(f"回填记录非法：{exc}") from exc
        out["calibration"] = calibration
    return out


# ---------- 流动性（REQ-0026—0028） ----------


class CashflowEventBody(BaseModel):
    event_id: str
    month: int = Field(ge=1, le=12)
    amount: float
    category: str = "other"
    certainty: str = Field(pattern="^(confirmed|probable)$")
    probability: float = Field(default=1.0, ge=0.0, le=1.0)  # G06：概率域 [0,1]
    description: str = ""
    revision: int = 0
    supersedes: str | None = None


class LiquidityBody(BaseModel):
    as_of_date: str
    starting_cash: float = 0.0
    events: list[CashflowEventBody] = Field(default_factory=list)
    liquidatable_assets: list[dict] = Field(default_factory=list)
    horizon_months: int = Field(default=12, ge=1)  # G06：期限 ≥1（0 个月是空计算非法）
    gap_threshold: float = 0.0


@router.post("/api/analysis/liquidity")
def run_liquidity_api(body: LiquidityBody, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:run")
    events = [
        liq.CashflowEvent(
            event_id=e.event_id,
            month=e.month,
            amount=e.amount,
            category=e.category,
            certainty=e.certainty,
            probability=e.probability,
            description=e.description,
            revision=e.revision,
            supersedes=e.supersedes,
        )
        for e in body.events
    ]
    # R38/W3：引擎层非有限数校验（NaN/±Inf 直调同契约）→ 422 结构化
    try:
        result = liq.run_liquidity(
            liq.LiquidityRequest(
                as_of_date=body.as_of_date,
                starting_cash=body.starting_cash,
                events=events,
                liquidatable_assets=body.liquidatable_assets,
                horizon_months=body.horizon_months,
                gap_threshold=body.gap_threshold,
            )
        )
    except liq.LiquidityInputError as exc:
        raise ValidationError(f"流动性输入参数非法：{exc}") from exc  # 422 结构化
    _audit_engine(request, "liquidity", {"events": len(body.events)})
    return {"result": _to_dict(result)}


class AlertTransitionBody(BaseModel):
    current_state: str
    target_state: str
    reason: str | None = None
    assignee: str | None = None
    verification_note: str | None = None
    alert_id: str | None = None  # R02/UX07：携带则持久化状态迁移；缺省保持纯校验（向后兼容）


@router.post("/api/analysis/alert-transition")
def alert_transition_api(body: AlertTransitionBody, request: Request) -> dict:
    """预警状态机迁移校验（REQ-0028）：非法跳跃拒绝；closed/reopened 需理由。

    R02/UX07：请求携带 alert_id 时持久化 AlertRow.state 并写审计；
    不携带时保持纯校验语义（既有测试/调用方兼容）。
    FEAT-20261028-52 W4（R38/ALERT-ACTION-EVIDENCE-LOSS）：携带 alert_id
    时持久化全流转证据字段——分派对象/分派时间/验证说明/验证时间/
    迁移元数据（操作者、来源/目标状态、理由、时间戳），读回与审计
    同源；六段流转后 assignee 与 verification_note 可从 DB 读回。
    """
    principal = current_principal(request)
    check_permission(principal, "alert:action")
    try:
        new_state = liq.transition_alert(
            body.current_state,
            body.target_state,
            reason=body.reason,
            assignee=body.assignee,
            verification_note=body.verification_note,
        )
    except liq.AlertTransitionError as exc:
        raise ValidationError(str(exc)) from exc
    if body.alert_id:
        with db_session() as session:
            alert = session.query(AlertRow).filter(
                AlertRow.tenant_id == "demo-tenant",
                AlertRow.id == body.alert_id).first()
            if alert is None:
                raise NotFoundError(f"预警 {body.alert_id} 不存在")
            # R05/N01：预警操作按所属客户做对象授权——客户详情 403 的主体不能处置该客户预警
            from ..access import check_client_access

            check_client_access(session, principal, alert.client_id)
            if alert.state != body.current_state:
                raise ConflictError(
                    f"预警 {body.alert_id} 当前状态为 {alert.state}，与请求 current_state={body.current_state} 不一致（并发修改，请刷新后重试）"
                )
            alert.state = new_state
            # W4：流转证据字段落库（分派/验证/迁移元数据，读回同源）
            now = utcnow().isoformat()
            if new_state == "assigned" and body.assignee:
                alert.assignee = body.assignee
                alert.assigned_at = now
            if body.verification_note:
                alert.verification_note = body.verification_note
                alert.verified_at = now
            try:
                prev_meta = json.loads(alert.transition_meta or "{}")
            except (TypeError, ValueError):
                prev_meta = {}
            prev_meta.setdefault("transitions", []).append(
                {
                    "from": body.current_state,
                    "to": new_state,
                    "reason": body.reason or "",
                    "actor": principal.username,
                    "assignee": body.assignee or "",
                    "verification_note": body.verification_note or "",
                    "at": now,
                }
            )
            alert.transition_meta = json.dumps(prev_meta, ensure_ascii=False)
            alert.updated_at = now
            session.add(alert)
            audit(
                session,
                actor=principal.username,
                action="alert.transition",
                entity_type="alert",
                entity_id=body.alert_id,
                old_ref=body.current_state,
                new_ref=new_state,
                reason=body.reason or "",
                payload_safe={
                    "assignee": body.assignee or alert.assignee,
                    "verification_note": body.verification_note or "",
                },
            )
            session.commit()
            return {
                "new_state": new_state,
                "alert_id": body.alert_id,
                "persisted": True,
                "assignee": alert.assignee,
                "verification_note": alert.verification_note,
            }
    _audit_engine(request, "alert_transition", {"to": body.target_state})
    return {"new_state": new_state}


# ---------- 批准产品资格映射（REQ-0029） ----------

# 批准产品清单（演示 reference 数据；正式清单走审批流，属 M4）
APPROVED_PRODUCTS: list[dict] = [
    {
        "product_id": "prod-money-market-1",
        "name": "现金管理类产品",
        "asset_class": "cash",
        "risk_level": "R1",
        "eligible_roles": ["conservative", "balanced", "growth"],
        "min_horizon_months": 1,
        "notes": "低风险流动性工具",
    },
    {
        "product_id": "prod-bond-fund-1",
        "name": "纯债基金",
        "asset_class": "fixed_income",
        "risk_level": "R2",
        "eligible_roles": ["conservative", "balanced", "growth"],
        "min_horizon_months": 6,
        "notes": "中短久期利率债为主",
    },
    {
        "product_id": "prod-equity-fund-1",
        "name": "沪深300指数增强",
        "asset_class": "equity",
        "risk_level": "R4",
        "eligible_roles": ["balanced", "growth"],
        "min_horizon_months": 24,
        "notes": "权益仓位不低于80%",
    },
    {
        "product_id": "prod-pe-fund-1",
        "name": "私募股权基金",
        "asset_class": "alternatives",
        "risk_level": "R5",
        "eligible_roles": ["growth"],
        "min_horizon_months": 60,
        "max_illiquid_ratio": 0.3,
        "notes": "非流动性资产；须满足非流动性上限约束",
    },
]


class EligibilityMappingBody(BaseModel):
    client_id: str
    risk_role: str = Field(pattern="^(conservative|balanced|growth)$")
    horizon_months: int = Field(ge=0)
    current_illiquid_ratio: float = Field(default=0.0, ge=0.0, le=1.0)


@router.get("/api/analysis/products")
def list_products(request: Request) -> dict:
    """批准产品清单（REQ-0029）：只有批准清单内产品可映射。"""
    principal = current_principal(request)
    check_permission(principal, "client:read")
    return {"products": APPROVED_PRODUCTS, "source": "reference-demo", "note": "演示清单；正式清单走审批流（M4）"}


@router.post("/api/analysis/product-eligibility")
def map_product_eligibility(body: EligibilityMappingBody, request: Request) -> dict:
    """产品资格映射（REQ-0029）：逐产品给出 eligible/不可售原因；不做自动下单。"""
    principal = current_principal(request)
    check_permission(principal, "analysis:run")
    results = []
    for p in APPROVED_PRODUCTS:
        reasons: list[str] = []
        if body.risk_role not in p["eligible_roles"]:
            reasons.append(f"风险角色 {body.risk_role} 不在产品适用范围 {p['eligible_roles']}")
        if body.horizon_months < p["min_horizon_months"]:
            reasons.append(f"期限 {body.horizon_months}月 < 产品要求 {p['min_horizon_months']}月")
        if p.get("max_illiquid_ratio") is not None and body.current_illiquid_ratio >= p["max_illiquid_ratio"]:
            reasons.append(
                f"非流动性占比 {body.current_illiquid_ratio:.0%} 已达产品上限 {p['max_illiquid_ratio']:.0%}"
            )
        results.append(
            {
                "product_id": p["product_id"],
                "name": p["name"],
                "asset_class": p["asset_class"],
                "risk_level": p["risk_level"],
                "eligible": not reasons,
                "reasons": reasons,
            }
        )
    _audit_engine(request, "product_eligibility", {"client_id": body.client_id})
    return {
        "client_id": body.client_id,
        "mapping_version": "approved-products-1",
        "items": results,
        "note": "映射结果为资格判断，不构成投资建议或自动下单",
    }


# ---------- 证据包与投委会备忘录（REQ-0030） ----------


class EvidencePackBody(BaseModel):
    client_id: str
    sections: list[str] = Field(
        default_factory=lambda: ["inputs", "versions", "numbers", "events", "reviews", "limitations"]
    )
    include_ic_memo: bool = True


@router.post("/api/analysis/evidence-pack")
def generate_evidence_pack(body: EvidencePackBody, request: Request) -> dict:
    """证据包（REQ-0030）：输入/版本/数值/事件/审核/局限汇总；缺项显式标注不补造。"""
    principal = current_principal(request)
    check_permission(principal, "analysis:run")
    settings = get_settings()
    pack: dict[str, Any] = {
        "client_id": body.client_id,
        "generated_at": utcnow().isoformat(),
        "generator": "evidence-pack-generation@1.0",
        "schema": "pba-evidence-pack-1",
    }
    for section in body.sections:
        if section == "inputs":
            pack["inputs"] = {
                "data_mode": settings.data_mode,
                "as_of": REF_AS_OF,
                "client_profile_status": "reference-synthetic（合成参考，非真实客户）",
            }
        elif section == "versions":
            pack["versions"] = {
                "engines": {
                    "saa": saa.ENGINE_VERSION,
                    "valuation": valuation.ENGINE_VERSION,
                    "liquidity": liq.ENGINE_VERSION,
                    "lookthrough": lookthrough.ENGINE_VERSION,
                },
                "model_mode": settings.model_mode,
            }
        elif section == "numbers":
            pack["numbers"] = {
                "note": "引用各引擎输出；本端点不重算，避免二次解释",
                "engine_refs": [
                    "POST /api/analysis/saa",
                    "POST /api/analysis/valuation",
                    "POST /api/analysis/liquidity",
                    "POST /api/analysis/lookthrough",
                ],
            }
        elif section == "events":
            with db_session() as session:
                events = (
                    session.query(AgentEventRow)
                    .order_by(AgentEventRow.seq.desc())
                    .limit(20)
                    .all()
                )
                pack["events"] = {
                    "recent_count": len(events),
                    "refs": [e.event_id for e in events],
                    "note": "最近 20 条 Agent 事件引用（可回放 /api/tasks/{id}/events）",
                }
        elif section == "reviews":
            pack["reviews"] = {
                "definition_pool": "见 /api/evaluation/expert-reviews（盲审匿名）",
                "artifact_pool": "同上；未裁决条目不计入通过",
                "business_effect": "not_established（无真实 B0/B4 配对）",
            }
        elif section == "limitations":
            pack["limitations"] = [
                "数据为合成参考（reference 模式），不代表真实客户",
                "业务效果（B0 vs B4）not_established：需真实影子试点",
                f"模型模式 {settings.model_mode}：非真实 LLM 输出" if settings.model_mode == "mock_llm" else "模型模式 real_llm",
            ]
    if body.include_ic_memo:
        pack["ic_memo"] = {
            "title": f"投委会备忘录：{body.client_id} 组合评估（演示）",
            "sections": ["背景与目标", "当前配置与约束", "引擎结果摘要", "风险与局限", "待决项"],
            "open_items": [
                "真实数据接入审批（M3）",
                "影子试点协议批准（M3）",
                "专家确认案例集建设（M2 进行中）",
            ],
            "note": "演示备忘录：内容引用证据包，不引入未建立结论",
        }
    _audit_engine(request, "evidence_pack", {"client_id": body.client_id})
    return pack
