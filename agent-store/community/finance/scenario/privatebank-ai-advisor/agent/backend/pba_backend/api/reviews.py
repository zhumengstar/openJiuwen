# -*- coding: utf-8 -*-
"""业务复核 API（FEAT-20261020-11 R03/F05；FEAT-20261020-12 R05 §4.7 类型化决策）。

与 Agent 评测双池（FEAT-06）明确分离：本模块承载业务复核闭环——
分析结果生成材料草稿（输入+引擎版本+输出快照）→ 业务专家类型化决策
（accept 原样确认 / adjust 调整 / reject 拒绝 / request_more 补材料）→
冻结固化材料 hash → 发布员经报告链预览发布（demo 水印门禁沿用 reports.py）。
不预填专家通过；修订与冻结都有审计留痕。
"""
from __future__ import annotations

import hashlib
import json
import math

from fastapi import APIRouter, Request
from pydantic import BaseModel, Field

from ..access import check_client_access, filter_accessible_clients
from ..auth import audit, current_principal
from ..db import BusinessReviewRow, db_session, new_id, utcnow
from ..errors import ConflictError, ForbiddenError, NotFoundError, ValidationError
from ..exposure_state import resolve_exposure_state
from ..rbac import check_permission
from ..seed import seed_reference_data

router = APIRouter()

# FEAT-20261024-30（R23/SAA-ADJUST-CONSTRAINTS P1）：SAA 候选权重深路径模式
_SAA_WEIGHT_PATH = "outputs."

# FEAT-20261024-31（R24/SAA-CONSTRAINT-AUTHORITY）：送审权威约束绑定。
# 客户绑定 SAA 材料的约束来源必须是服务端授权快照，调用方 material 只作展示回传；
# 权威三列（类别上限/非流动上限/现金下限）与事实字段（当前持仓/不可售锁定）由
# 服务端在创建时核验并固化进 material.server_constraints（随 material_hash 冻结链）。
# 相对权威快照的放宽（cap 变大/floor 变小/事实不一致/键删除）一律拒绝，
# 缺证不能默认无约束 passed（评审反例：清空两组约束 → 100% 现金/固定另类清零）。


def _fnum(v, default=None):
    """有限数值解析：非法/NaN/Infinity 返回 default。"""
    try:
        f = float(v)
        return f if math.isfinite(f) else default
    except (TypeError, ValueError):
        return default


def _declared_constraints(material: dict) -> dict:
    """读取材料声明的约束三列（类别上限/非流动上限/现金下限）。

    effective_constraints 三列结构优先（cash_floor/illiquid_cap 取 effective 值；
    asset_class_limits 为扁平合并值）；缺失回落 inputs.constraints 请求值。
    返回 {"asset_class_limits": {k: float}, "illiquid_cap": float|None, "cash_floor": float|None}；
    未声明的维度保持 None/空（= 缺证，由调用方按权威值处理）。
    """
    req_cons = (material.get("inputs") or {}).get("constraints") or {}
    eff = material.get("effective_constraints") or {}
    out: dict = {"asset_class_limits": {}, "illiquid_cap": None, "cash_floor": None}
    if isinstance(eff.get("illiquid_cap"), dict):
        out["illiquid_cap"] = _fnum(eff["illiquid_cap"].get("effective"))
    elif req_cons.get("illiquid_cap") is not None:
        out["illiquid_cap"] = _fnum(req_cons.get("illiquid_cap"))
    if isinstance(eff.get("cash_floor"), dict):
        out["cash_floor"] = _fnum(eff["cash_floor"].get("effective"))
    elif req_cons.get("cash_floor") is not None:
        out["cash_floor"] = _fnum(req_cons.get("cash_floor"))
    src = eff.get("asset_class_limits") if isinstance(
        eff.get("asset_class_limits"), dict) else (
        req_cons.get("asset_class_limits") or {})
    for k, v in (src or {}).items():
        rv = _fnum(v.get("effective")) if isinstance(v, dict) else _fnum(v)
        if rv is not None:
            out["asset_class_limits"][k] = rv
    return out


def _server_constraint_violations(material: dict, snap: dict) -> list[str]:
    """材料自报约束相对服务端权威快照的放宽/伪造判定。

    只比较权威快照存在的维度；材料缺失该维度（被清空/删除键）= 缺证，
    缺证按权威值补全（在 _merge_server_constraints 中处理），但显式提交的
    放宽值在此直接拒绝。事实字段（current_weights/fixed_illiquid_weights）
    与权威不一致即拒，不区分方向（不能自报持仓事实）。
    """
    violations: list[str] = []
    tol = 1e-9

    auth_cons = snap.get("constraints") or {}
    req_cons = (material.get("inputs") or {}).get("constraints") or {}
    declared = _declared_constraints(material)

    # --- 类别上限（cap 类：声明 > 权威 = 放宽）---
    for k, av in (auth_cons.get("asset_class_limits") or {}).items():
        rv = declared["asset_class_limits"].get(k)
        auth_v = _fnum(av, 1.0)
        if rv is not None and rv > auth_v + tol:
            violations.append(f"asset_class_limits.{k} 材料 {rv:.4f} 高于权威值 {auth_v:.4f}（放宽客户硬约束）")

    # --- 非流动上限（cap 类）---
    auth_illiquid = _fnum(auth_cons.get("illiquid_cap"), 1.0)
    if declared["illiquid_cap"] is not None and declared["illiquid_cap"] > auth_illiquid + tol:
        violations.append(f"illiquid_cap 材料 {declared['illiquid_cap']:.4f} 高于权威值 {auth_illiquid:.4f}（放宽客户硬约束）")

    # --- 现金下限（floor 类：声明 < 权威 = 放宽）---
    auth_floor = _fnum(auth_cons.get("cash_floor"), 0.0)
    if declared["cash_floor"] is not None and declared["cash_floor"] < auth_floor - tol:
        violations.append(f"cash_floor 材料 {declared['cash_floor']:.4f} 低于权威值 {auth_floor:.4f}（放宽客户硬约束）")

    # --- 事实字段：自报与权威不一致即拒（分析口径 _strictness_violations 同语义）---
    for fact_key in ("current_weights", "fixed_illiquid_weights"):
        req_map = req_cons.get(fact_key) or {}
        auth_map = snap.get(fact_key) or {}
        for k, v in req_map.items():
            av = auth_map.get(k)
            if av is None:
                violations.append(f"{fact_key}.{k} 不在权威快照中（不能自报持仓事实）")
                continue
            rv = _fnum(v)
            if rv is None or abs(rv - float(av)) > 1e-6:
                violations.append(f"{fact_key}.{k} 材料 {v!r} 与权威快照 {float(av):.4f} 不一致")

    return violations


def _merge_server_constraints(material: dict, snap: dict) -> dict:
    """构造服务端权威约束底座（权威快照三列 + 材料请求收紧项单调交集）。

    语义与 analysis._intersect_constraints 一致：floor 取较大者、cap 取较小者；
    材料缺证（键被清空/删除）按权威值补全，不得静默解释成无约束。
    min/max_weights、transaction_cost_bps 等非权威底座字段保留材料请求值
    （这些维度权威快照不产出，请求只能表达自身约束）。

    FEAT-20261028-53（R39/C1-ADOPTION-CONSUMERS）：C1 约束字段（发行人/底层
    集中与可售限制）一并固化——underlying_limits/issuer_limits/tradable_only/
    asset_issuers 为材料声明的收紧型约束（材料缺证=该约束未声明，非无约束
    通过：_build_saa_constraints 按缺省空值处理，候选校验如实按声明值执行，
    "未知/缺字段不可标 verified" 由核验链保证）；asset_tradable/
    asset_underlyings 为持仓事实字段（权威快照 c1_inputs 覆盖，不自报）。
    此前这些字段在创建时被丢弃 → 专家调整把 equity 调到 30% 越过底层 20%
    上限仍 decision 200 → freeze 200，违反 REQ-0019。
    """
    auth_cons = snap.get("constraints") or {}
    req_cons = (material.get("inputs") or {}).get("constraints") or {}
    declared = _declared_constraints(material)

    auth_floor = _fnum(auth_cons.get("cash_floor"), 0.0)
    floor = auth_floor if declared["cash_floor"] is None else max(auth_floor, declared["cash_floor"])
    auth_illiquid = _fnum(auth_cons.get("illiquid_cap"), 1.0)
    illiquid = auth_illiquid if declared["illiquid_cap"] is None else min(auth_illiquid, declared["illiquid_cap"])

    limits = dict(auth_cons.get("asset_class_limits") or {})
    for k, rv in declared["asset_class_limits"].items():
        av = limits.get(k)
        if av is None:
            continue  # 权威无此键：请求自加类别限制（收紧）按请求值
        limits[k] = min(float(av), rv)

    # C1 收紧型约束：材料声明值固化（数值净化；非数值键丢弃并可诊断）
    c1_limits: dict[str, float] = {}
    for k, v in (req_cons.get("underlying_limits") or {}).items():
        fv = _fnum(v)
        if fv is not None:
            c1_limits[str(k)] = fv
    c1_issuers: dict[str, float] = {}
    for k, v in (req_cons.get("issuer_limits") or {}).items():
        fv = _fnum(v)
        if fv is not None:
            c1_issuers[str(k)] = fv
    # C1 事实字段：权威快照 c1_inputs 覆盖（请求自报不可信；与 analysis 同口径）
    c1_inputs = snap.get("c1_inputs") or {}
    axis_underlyings: dict[str, list[str]] = {}
    class_u = c1_inputs.get("class_underlyings") or {}
    if isinstance(class_u, dict):
        for k, v in class_u.items():
            if isinstance(v, list):
                axis_underlyings[str(k)] = [str(x) for x in v]
    asset_axis = (
        material.get("inputs") or {}).get(
        "cma",
        {}).get("asset_classes") or list(
            (snap.get("current_weights") or {}).keys())
    for k, v in (c1_inputs.get("asset_underlyings") or {}).items():
        if k in asset_axis and k not in axis_underlyings:
            axis_underlyings[k] = [str(x) for x in v]
    c1_map_issuers = {str(k): str(v) for k, v in (req_cons.get("asset_issuers") or {}).items() if isinstance(v, str)}
    # FEAT-20261029-54（R40/C1-WEIGHTED-EXPOSURE）：加权敞口矩阵随权威身份固化
    # （类别→底层市值加权占比 + 锁定最低敞口 + 未知构成类别），冻结/报告重推导
    # 与 API/Agent 同一合同，不各出口重算或退化为等分。
    # R41/C1：与 REST/Agent 同一转换器——假定均分/未知/缺失/显式 false 均不升级。
    exposure_state = resolve_exposure_state(c1_inputs)
    c1_exposure = exposure_state.underlying_exposure
    locked_exposure = exposure_state.locked_underlying_exposure

    return {
        "asset_class_limits": limits,
        "cash_floor": floor,
        "illiquid_cap": illiquid,
        "current_weights": dict(snap.get("current_weights") or {}),
        "fixed_illiquid_weights": dict(snap.get("fixed_illiquid_weights") or {}),
        "min_weights": dict(req_cons.get("min_weights") or {}),
        "max_weights": dict(req_cons.get("max_weights") or {}),
        "transaction_cost_bps": dict(req_cons.get("transaction_cost_bps") or {}),
        "underlying_limits": c1_limits,
        "issuer_limits": c1_issuers,
        "tradable_only": bool(req_cons.get("tradable_only")),
        "asset_issuers": c1_map_issuers,
        "asset_tradable": dict(c1_inputs.get("asset_tradable") or {}),
        "asset_underlyings": axis_underlyings,
        "underlying_exposure": c1_exposure,
        "locked_underlying_exposure": locked_exposure,
        "unknown_underlying_classes": list(exposure_state.unverified_classes),
        "assumed_equal_split_classes": list(exposure_state.assumed_equal_split_classes),
        "exposure_verified": exposure_state.adoptable,
        "exposure_matrix_version": c1_inputs.get("exposure_matrix_version") or "exposure-matrix-1",
        "source": "authoritative_snapshot",
        "snapshot_as_of": snap.get("as_of"),
    }


def _bind_server_constraints(session, material: dict, client_id: str) -> tuple[dict, list[str]]:
    """SAA 客户绑定材料的创建时权威绑定。

    返回 (server_constraints, violations)：violations 非空时调用方必须 422 拒绝创建。
    - mode 非 client_bound：standalone 无可追溯客户身份，不能送审（422）；
    - material.as_of 与权威快照截止日期偏移：422（不能拿旧/错截止绕过锁定）；
    - 材料自报约束相对权威快照放宽/伪造：422；
    - 通过核验：服务端合并权威底座（缺证按权威值补全），固化进 material。
    """
    from .clients import build_constraint_snapshot_data

    mode = str(material.get("mode") or "")
    if mode != "client_bound":
        return {}, [
            "SAA 送审材料 mode 必须为 client_bound（绑定客户身份求解）；"
            "standalone 独立试算结果不代表客户实际组合，不能进入业务复核链"
        ]
    mat_client = str(material.get("client_id") or "")
    if not mat_client or mat_client != client_id:
        return {}, [
            f"材料 client_id={mat_client!r} 与复核 client_id={client_id!r} 不一致"
            "（材料身份与复核归属必须同客户绑定）"
        ]
    snap = build_constraint_snapshot_data(session, client_id)
    mat_as_of = str(material.get("as_of") or "")
    if mat_as_of[:10] != str(snap.get("as_of") or "")[:10]:
        return {}, [
            f"材料截止时点 {mat_as_of!r} 与客户权威快照 {snap.get('as_of')!r} 不一致"
            "（持仓/约束已更新或被篡改；请按当前截止重新求解送审）"
        ]
    violations = _server_constraint_violations(material, snap)
    if violations:
        return {}, violations
    return _merge_server_constraints(material, snap), []


def _material_hash(material: dict) -> str:
    return "sha256:" + hashlib.sha256(json.dumps(material, ensure_ascii=False,
                                      sort_keys=True).encode("utf-8")).hexdigest()


def _material_is_saa_client_bound(material: dict) -> bool:
    """FEAT-20261024-31：SAA 客户绑定材料判定（含候选 + mode=client_bound）。

    含候选但 mode 非 client_bound（standalone 冒充/缺 mode）在创建时由
    _bind_server_constraints 拒绝；本函数只判定"含候选的材料"以决定是否
    走权威绑定路径（含 standalone——绑定时报错而非跳过）。
    """
    return bool(_saa_candidates(material))


# ---------- FEAT-20261024-30（R23/SAA-ADOPTED-OUTPUT + SAA-ADJUST-CONSTRAINTS P1）----------
# 服务端权威的 SAA 采用对象构造与硬约束校验。
# 评审反例：现金+2%（总和102%）、−10%、120% 均能 decision→freeze→报告 frozen，
# 违反 REQ-0019（违反硬约束必须失败）与 AllocationProposal 合同（最终采用组合
# 必须是独立、完整、被校验的对象，消费者统一读取）。


def _saa_weight_path_parse(field_path: str) -> tuple[str, str] | None:
    """解析 SAA 候选权重深路径 outputs.candidate_N.weights.<asset>；非该模式返回 None。"""
    if not field_path.startswith(_SAA_WEIGHT_PATH):
        return None
    rest = field_path[len(_SAA_WEIGHT_PATH):]
    parts = rest.split(".")
    if len(parts) != 3 or parts[1] != "weights" or not parts[0].startswith("candidate_") or not parts[2]:
        return None
    return parts[0], parts[2]


def _saa_candidates(material: dict) -> dict:
    outs = material.get("outputs") or {}
    return {k: v for k, v in outs.items() if k.startswith("candidate_") and isinstance(v, dict)}


def _material_has_authoritative_constraints(material: dict) -> bool:
    """FEAT-20261025-32（R25 §3）：材料是否持有服务端权威约束身份。"""
    sc = material.get("server_constraints")
    return isinstance(sc, dict) and sc.get("source") == "authoritative_snapshot"


def _legacy_missing_authority_error(review_id: str) -> ValidationError:
    return ValidationError(
        f"业务复核 {review_id} 为升级前旧材料（无 server_constraints 权威约束身份）；"
        "新决策/冻结不得以缺证自报口径通过（REQ-0019/0021：缺证不能默认无约束 passed）。"
        "请先调用 POST /api/business-reviews/{review_id}/rebind-authority 按同客户同截止"
        "权威快照补证（材料自报约束须不放宽/不伪造），或重新送审"
    )


def _build_saa_constraints(material: dict) -> tuple:
    """从材料构造引擎口径约束（SAAConstraints, assets, asset_classes_map）。

    约束来源优先级（FEAT-20261024-31 R24/SAA-CONSTRAINT-AUTHORITY）：
    1. material.server_constraints——创建时服务端按权威快照核验并固化的
       约束底座（权威三列 ∩ 请求收紧项；缺证已按权威值补全）。decision/
       freeze/报告全部复用该已核验身份，不重新信任材料自报值；
    2. 旧材料（无 server_constraints，本 Feature 生效前创建）：
       - frozen/rejected 历史材料读取（报告重推导）沿用 inputs.constraints
         + effective_constraints 自报口径——不静默改写已冻结历史；
       - pending/revised 旧材料的新 decision/freeze 已由入口阻断
         （FEAT-20261025-32 R25 §3），本函数不再为其提供缺证放行路径。

    FEAT-20261025-32（R25/SAA-ZERO-CAP）：权威分支数值消费显式区分缺失与
    合法零值——cash_floor 缺失→0.0、illiquid_cap 缺失→1.0，显式 0.0 原样
    保留（不再以 `or` truthiness 把 0% 非流动上限静默放宽为默认 100%）。
    """
    from ..engines.saa import SAAConstraints

    server_cons = material.get("server_constraints")
    if isinstance(server_cons, dict) and server_cons.get("source") == "authoritative_snapshot":
        cons = SAAConstraints()
        cons.cash_floor = _fnum(server_cons.get("cash_floor"), 0.0)
        cons.illiquid_cap = _fnum(server_cons.get("illiquid_cap"), 1.0)
        cons.asset_class_limits = {
            k: float(v) for k, v in (server_cons.get("asset_class_limits") or {}).items() if v is not None
        }
        cons.min_weights = {k: float(v) for k, v in (server_cons.get("min_weights") or {}).items()}
        cons.max_weights = {k: float(v) for k, v in (server_cons.get("max_weights") or {}).items()}
        # 事实字段以权威快照为准（服务端固化，不可自报）
        cons.current_weights = {k: float(v) for k, v in (server_cons.get("current_weights") or {}).items()}
        cons.fixed_illiquid_weights = {k: float(v) for k, v in (
            server_cons.get("fixed_illiquid_weights") or {}).items()}
        cons.transaction_cost_bps = {k: float(v) for k, v in (server_cons.get("transaction_cost_bps") or {}).items()}
        # FEAT-20261028-53（R39/C1-ADOPTION-CONSUMERS）：C1 约束字段随
        # server_constraints 固化重建——决策/冻结/报告全部按同一生效合同校验
        # （专家调整越限 422 原子；_validate_candidate_constraints 已按引擎口径
        # 校验发行人/底层/可售，此前字段在重建器中被丢弃导致越限采用通过）。
        cons.underlying_limits = {k: float(v) for k, v in (server_cons.get("underlying_limits") or {}).items()}
        cons.issuer_limits = {k: float(v) for k, v in (server_cons.get("issuer_limits") or {}).items()}
        cons.tradable_only = bool(server_cons.get("tradable_only"))
        cons.asset_issuers = {str(k): str(v) for k, v in (server_cons.get("asset_issuers") or {}).items()}
        cons.asset_underlyings = {
            str(k): [str(x) for x in v]
            for k, v in (server_cons.get("asset_underlyings") or {}).items()
            if isinstance(v, list)
        }
        cons.asset_tradable = {str(k): bool(v) for k, v in (server_cons.get("asset_tradable") or {}).items()}
        # R40/C1-WEIGHTED-EXPOSURE：加权敞口矩阵（类别→底层市值占比）+ 锁定
        # 最低敞口 + 未知构成类别随权威身份重建——冻结/报告与求解同一合同。
        cons.underlying_exposure = {
            str(k): {str(u): float(f) for u, f in (v or {}).items() if isinstance(f, (int, float))}
            for k, v in (server_cons.get("underlying_exposure") or {}).items()
            if isinstance(v, dict)
        }
        cons.locked_underlying_exposure = {
            str(u): float(v) for u, v in (server_cons.get("locked_underlying_exposure") or {}).items()
            if isinstance(v, (int, float))
        }
        # R41/C1：未核验集合（含 assumed_equal_split）随权威身份重建；
        # 旧材料无 assumed 字段时按空处理，未知集合仍 fail-closed。
        cons.unknown_underlying_classes = [
            str(x) for x in (server_cons.get("unknown_underlying_classes") or []) if isinstance(x, str)
        ]
        cons.assumed_equal_split_classes = [
            str(x) for x in (server_cons.get("assumed_equal_split_classes") or []) if isinstance(x, str)
        ]
        # 资产类别映射：SAA 前端未传 asset_classes_map（资产即类别），映射恒等
        assets = list(
            material.get(
                "outputs",
                {}).get(
                "candidate_1",
                {}).get(
                "weights",
                {}).keys()) if _saa_candidates(material) else []
        return cons, assets, {}

    inputs = material.get("inputs") or {}
    req_cons = inputs.get("constraints") or {}
    eff = material.get("effective_constraints") or {}

    def _num(v, default):
        try:
            f = float(v)
            return f if math.isfinite(f) else default
        except (TypeError, ValueError):
            return default

    cons = SAAConstraints()
    # 权威生效值优先（effective_constraints 为三列生效值，authoritative/requested/effective）；
    # 旧材料无该结构时回退请求约束（引擎求解实际使用交集结果，二者在送审材料中同源）。
    if isinstance(eff.get("cash_floor"), dict):
        cons.cash_floor = _num(eff["cash_floor"].get("effective"), _num(req_cons.get("cash_floor"), 0.0))
    else:
        cons.cash_floor = _num(req_cons.get("cash_floor"), 0.0)
    if isinstance(eff.get("illiquid_cap"), dict):
        cons.illiquid_cap = _num(eff["illiquid_cap"].get("effective"), _num(req_cons.get("illiquid_cap"), 1.0))
    else:
        cons.illiquid_cap = _num(req_cons.get("illiquid_cap"), 1.0)
    limits = {}
    if isinstance(eff.get("asset_class_limits"), dict):
        for k, v in eff["asset_class_limits"].items():
            # 三列结构下值可能是 dict（authoritative/requested/effective）或直接数值
            if isinstance(v, dict):
                limits[k] = _num(v.get("effective"), None)
            else:
                limits[k] = _num(v, None)
    else:
        for k, v in (req_cons.get("asset_class_limits") or {}).items():
            limits[k] = _num(v, None)
    cons.asset_class_limits = {k: v for k, v in limits.items() if v is not None}
    cons.min_weights = {k: _num(v, 0.0) for k, v in (req_cons.get("min_weights") or {}).items()}
    cons.max_weights = {k: _num(v, 1.0) for k, v in (req_cons.get("max_weights") or {}).items()}
    cons.current_weights = {k: _num(v, 0.0) for k, v in (req_cons.get("current_weights") or {}).items()}
    cons.fixed_illiquid_weights = {k: _num(v, 0.0) for k, v in (req_cons.get("fixed_illiquid_weights") or {}).items()}
    cons.transaction_cost_bps = {k: _num(v, 0.0) for k, v in (req_cons.get("transaction_cost_bps") or {}).items()}
    # FEAT-20261028-53（R39/C1-ADOPTION-CONSUMERS）：旧材料（无 server_constraints）
    # 回退分支同口径保留 C1 声明——冻结历史重推导不追溯改写，但新决策/冻结已
    # 由入口阻断旧材料路径；此处保留是为了已冻结材料报告重推导的完整合同。
    cons.underlying_limits = {k: _num(v, None) for k, v in (req_cons.get("underlying_limits") or {}).items()}
    cons.underlying_limits = {k: v for k, v in cons.underlying_limits.items() if v is not None}
    cons.issuer_limits = {k: _num(v, None) for k, v in (req_cons.get("issuer_limits") or {}).items()}
    cons.issuer_limits = {k: v for k, v in cons.issuer_limits.items() if v is not None}
    cons.tradable_only = bool(req_cons.get("tradable_only"))
    cons.asset_issuers = {
        str(k): str(v) for k, v in (
            req_cons.get("asset_issuers") or {}).items() if isinstance(
            v, str)}
    cons.asset_underlyings = {
        str(k): [str(x) for x in v] for k, v in (req_cons.get("asset_underlyings") or {}).items() if isinstance(v, list)
    }
    cons.asset_tradable = {str(k): bool(v) for k, v in (req_cons.get("asset_tradable") or {}).items()}

    # 资产类别映射：SAA 前端未传 asset_classes_map（资产即类别），映射恒等
    assets = list(
        material.get(
            "outputs",
            {}).get(
            "candidate_1",
            {}).get(
                "weights",
            {}).keys()) if _saa_candidates(material) else []
    return cons, assets, {}


def _validate_saa_weights(adopted: dict, engine_weights: dict, cons, assets: list,
                          asset_classes_map: dict) -> list[str]:
    """完整采用向量的硬约束校验（与引擎 _validate_candidate_constraints 同口径+资产集完备）。

    返回违规清单；非空即 422（REQ-0019：违反硬约束必须失败）。
    """
    from ..engines.saa import _validate_candidate_constraints

    violations: list[str] = []
    # 资产集合完备性：采用向量必须与引擎候选同键集（不缺不多）
    if set(adopted.keys()) != set(engine_weights.keys()):
        missing = sorted(set(engine_weights.keys()) - set(adopted.keys()))
        extra = sorted(set(adopted.keys()) - set(engine_weights.keys()))
        violations.append(
            f"采用权重资产集合与候选不一致：缺 {missing or '无'} 多 {extra or '无'}；"
            "采用向量必须完整覆盖候选全部资产"
        )
        return violations
    violations.extend(_validate_candidate_constraints(adopted, assets, cons, asset_classes_map))
    return violations


def _recompute_saa_metrics(adopted: dict, material: dict) -> tuple[dict, str]:
    """按材料同源输入复算采用组合指标（R23 §3.3.4：调整后指标按相同输入版本复算）。

    FEAT-20261024-31（R24/SAA-CVAR-ORDER）：资产轴固定为 inputs.cma.asset_classes
    （与同次求解引擎 run_saa 一致），权重按资产名对齐该轴，不读采用字典插入序——
    同一组合仅改变 JSON 键顺序不再重放不同场景（评审反例：反序键 CVaR 9.109%→7.315%）。
    expected_return/volatility 由 CMA 解析式精确复算；cvar 按 inputs 的
    seed/n_scenarios/alpha 以引擎同口径（asset_classes 轴 mu/cov + default_rng
    multivariate_normal）重放场景矩阵复算；turnover/transaction_cost 按
    server_constraints（或旧材料 inputs.constraints）current_weights 推导。
    缺输入的指标标 not_recomputed，不复制原值冒充调整后结果。
    返回 (metrics, status)；status ∈ recomputed / partial_not_recomputed / not_recomputed。
    """
    import numpy as np

    inputs = material.get("inputs") or {}
    cma = inputs.get("cma") or {}
    # 资产轴：CMA 声明轴（引擎求解同轴）；无 CMA 轴时不可复算场景指标
    axis = [str(a) for a in (cma.get("asset_classes") or [])]
    metrics: dict = {}
    recomputed: list[str] = []

    def _finite_dict(d):
        return isinstance(d, dict) and d and all(isinstance(v, (int, float))
                                                 and not isinstance(v, bool) and math.isfinite(v) for v in d.values())

    if axis:
        try:
            # 权重按资产名对齐固定轴（插入序无关）；缺失资产按 0 防御
            # （资产集完备性已由向量校验保证，此处不额外拒绝）
            w = np.array([float(adopted.get(a, 0.0)) for a in axis])
            mu_v = np.array([float(cma["expected_returns"][a]) for a in axis])
            metrics["expected_return"] = float(w @ mu_v)
            vols = np.array([float(cma["volatilities"][a]) for a in axis])
            corr = np.array([[float(cma["correlation_matrix"][a][b]) for b in axis] for a in axis])
            cov = np.outer(vols, vols) * corr
            metrics["volatility"] = float(np.sqrt(w @ cov @ w))
            recomputed.extend(["expected_return", "volatility"])
            # CVaR：按同源 seed/n_scenarios/alpha 以 asset_classes 轴重放场景
            # （与引擎 _compute_metrics 同口径：default_rng(seed).multivariate_normal）
            alpha = float(inputs.get("alpha") or 0.95)
            n_scen = int(inputs.get("n_scenarios") or 0)
            seed = inputs.get("seed")
            if n_scen >= 1 and isinstance(seed, int):
                rng = np.random.default_rng(seed)
                rets = rng.multivariate_normal(mu_v, cov, size=n_scen)
                losses = -(rets @ w)
                var_cut = np.quantile(losses, alpha)
                tail = losses[losses >= var_cut - 1e-12]
                metrics["cvar"] = float(tail.mean()) if len(tail) else float(var_cut)
                recomputed.append("cvar")
        except (KeyError, TypeError, ValueError):
            pass  # CMA 不完整：解析指标不产出（不复制原值冒充）
    # 无 CMA 轴：解析指标与场景指标都无法按固定轴复算，诚实留空

    cons_obj, assets, _ = _build_saa_constraints(material)
    if cons_obj.current_weights:
        try:
            w0 = np.array([cons_obj.current_weights.get(a, 0.0) for a in axis])
            w = np.array([float(adopted.get(a, 0.0)) for a in axis])
            metrics["turnover"] = float(np.abs(w - w0).sum() / 2)
            cost = sum(abs(float(adopted.get(a, 0.0)) - cons_obj.current_weights.get(a, 0.0))
                       * (cons_obj.transaction_cost_bps.get(a, 0.0) / 10000.0) for a in axis)
            metrics["transaction_cost"] = float(cost)
            recomputed.extend(["turnover", "transaction_cost"])
        except (TypeError, ValueError):
            pass

    status = "recomputed" if len(recomputed) == 5 else ("partial_not_recomputed" if recomputed else "not_recomputed")
    return metrics, status


def _build_adopted_allocation(
    material: dict,
    selected_candidate_id: str,
    adopted_weights: dict | None,
    adjusted_assets: list[str],
) -> tuple[dict, list[str]]:
    """构造类型化 SAA 采用对象（R23/SAA-ADOPTED-OUTPUT）。

    adopted_weights=None 时 = engine 原值（accept 原样确认也明确选中候选与完整向量）。
    返回 (adopted_allocation, violations)；violations 非空时调用方必须拒绝（不落半个决策）。
    """
    candidates = _saa_candidates(material)
    if not candidates:
        return {}, ["材料无 SAA 候选，不能构造采用组合"]
    if selected_candidate_id not in candidates:
        return {}, [
            f"选中候选 {selected_candidate_id} 不在材料候选 {sorted(candidates.keys())} 中；"
            "多候选必须明确选择（accept 整包不能代替选择）"
        ]
    cand = candidates[selected_candidate_id]
    engine_weights = {
        k: float(v) for k, v in (
            cand.get("weights") or {}).items() if isinstance(
            v, (int, float)) and not isinstance(
                v, bool)}
    if not engine_weights:
        return {}, [f"候选 {selected_candidate_id} 无权重向量"]
    final_weights = dict(engine_weights) if adopted_weights is None else {
        k: float(v) for k, v in adopted_weights.items()}

    cons, assets, acm = _build_saa_constraints(material)
    violations = _validate_saa_weights(final_weights, engine_weights, cons, assets, acm)
    if violations:
        return {}, violations

    metrics, m_status = _recompute_saa_metrics(final_weights, material)
    # FEAT-20261025-32（R25 §3）：frozen 历史旧材料（无权威约束身份）的消费
    # 沿用自报口径重推导（不追溯改写），但必须显式标注"未按本版权威约束核验"，
    # 不冒充已核验通过。
    has_authority = _material_has_authoritative_constraints(material)
    constraint_check: dict = {
        "passed": True,
        "constraint_source": (
            "material.server_constraints(authoritative_snapshot)" if has_authority
            else "material.inputs.constraints+effective_constraints"
        ),
        "verified": has_authority,
    }
    if not has_authority:
        constraint_check["note"] = (
            "legacy 材料（无权威约束核验）：本材料为升级前冻结历史，"
            "未按本版权威约束（server_constraints/authoritative_snapshot）重新核验"
        )
    adopted = {
        "selected_candidate_id": selected_candidate_id,
        "engine_weights": engine_weights,
        "adopted_weights": final_weights,
        "adjusted_assets": sorted(set(adjusted_assets)),
        "metrics": metrics,
        "metrics_status": m_status,
        "constraint_check": constraint_check,
    }
    return adopted, []


def _resolve_selected_candidate(material: dict, requested: str) -> tuple[str, list[str]]:
    """决策请求的选中候选（R23 §3.3.2：多候选不能用"accept 整包"代替选择）。

    返回 (selected_candidate_id, 错误清单)：显式请求须在材料候选中；
    单候选材料可缺省（=唯一候选）；多候选缺省是错误。
    """
    candidates = _saa_candidates(material)
    if requested:
        if requested in candidates:
            return requested, []
        return "", [f"选中候选 {requested} 不在材料候选 {sorted(candidates.keys())} 中"]
    if len(candidates) == 1:
        return next(iter(candidates)), []
    return "", [
        f"材料含 {len(candidates)} 个候选 {sorted(candidates.keys())}，必须明确选择"
        "（accept 携带 selected_candidate_id；adjust 的 selected_candidate_id 已指明候选）"
    ]


def _adopted_cache_differences(cached: dict, rebuilt: dict) -> list[str]:
    """R40/FROZEN-ADOPTED-CACHE-DIVERGENCE：修订缓存与权威重建采用对象的差异。

    冻结必须让"唯一最终来源"（材料+修订重推导）成为被 hash 覆盖的内容；
    仅调用重建函数而不写回，会把矛盾/陈旧缓存随 revision 冻成"已核验"。
    """
    if not isinstance(cached, dict) or not cached:
        return ["adopted_allocation 缺失（未写入权威重建对象）"]
    diffs: list[str] = []
    if str(cached.get("selected_candidate_id") or "") != str(rebuilt.get("selected_candidate_id") or ""):
        diffs.append(
            f"selected_candidate_id 缓存 {
                cached.get('selected_candidate_id')!r} ≠ 权威 {
                rebuilt.get('selected_candidate_id')!r}"
        )
    cw = cached.get("adopted_weights") or {}
    rw = rebuilt.get("adopted_weights") or {}
    if set(cw.keys()) != set(rw.keys()):
        diffs.append("adopted_weights 资产集合与权威重建不一致")
    else:
        for k, v in rw.items():
            try:
                if abs(float(cw.get(k)) - float(v)) > 1e-9:
                    diffs.append(f"adopted_weights.{k} 缓存 {cw.get(k)} ≠ 权威 {v}")
            except (TypeError, ValueError):
                diffs.append(f"adopted_weights.{k} 缺失或非数值")
    cm = cached.get("metrics") or {}
    for k, v in (rebuilt.get("metrics") or {}).items():
        try:
            if abs(float(cm.get(k)) - float(v)) > 1e-9:
                diffs.append(f"metrics.{k} 缓存 {cm.get(k)} ≠ 权威 {v}")
        except (TypeError, ValueError):
            diffs.append(f"metrics.{k} 缺失或非数值")
    cached_verified = (cached.get("constraint_check") or {}).get("verified")
    rebuilt_verified = (rebuilt.get("constraint_check") or {}).get("verified")
    if bool(cached_verified) != bool(rebuilt_verified):
        diffs.append(f"constraint_check.verified 缓存 {cached_verified!r} ≠ 权威 {rebuilt_verified!r}")
    return diffs


def _weights_match(current: dict, expected: dict) -> bool:
    """权重向量比对：键集一致 + 数值容差（expected_original 并发守卫）。"""
    if not isinstance(expected, dict) or set(expected.keys()) != set(current.keys()):
        return False
    for k, v in current.items():
        try:
            if abs(float(v) - float(expected[k])) > 1e-9 * max(1.0, abs(float(v))):
                return False
        except (TypeError, ValueError):
            return False
    return True


def _rebuild_saa_adopted(material: dict, revision: dict) -> tuple[dict | None, list[str]]:
    """从材料+修订服务端重推导 SAA 采用对象（freeze 复核与报告权威解析共用）。

    返回 (adopted, violations)：非 SAA 材料 (None, [])；不可推导/校验失败 (None, violations)。
    覆盖三种修订形态：weights（FEAT-30 完整向量）、field（FEAT-29 遗留单字段权重
    深路径——替换构造完整向量再校验；指标深路径不可推导）、as_is（accept）。
    """
    if not _saa_candidates(material):
        return None, []
    revision = revision or {}
    if revision.get("decision") not in ("accept", "adjust"):
        return None, ["修订决策不是 accept/adjust，无法推导采用组合"]
    fa = revision.get("final_adopted") or {}
    mode = fa.get("mode")
    if mode == "weights":
        selected = str(fa.get("selected_candidate_id") or "")
        adopted_w = revision.get("new_value")
        if not isinstance(adopted_w, dict) or not adopted_w:
            return None, ["修订 new_value 不是完整权重向量，无法推导采用组合"]
        # 绑定版本守卫（R23 §4.2.4）：决策时的引擎原值（original_value）必须仍与材料
        # 当前候选一致——decision 后材料被行级篡改在此被拦下，不重推一个"看似合法"
        # 的采用对象盖在篡改材料上。
        original = revision.get("original_value")
        cands = _saa_candidates(material)
        cand_now = (cands.get(selected) or {}).get("weights") or {}
        if not _weights_match({k: float(v) for k, v in cand_now.items() if isinstance(v, (int, float))}, original):
            return None, [
                f"修订绑定的引擎原值与材料候选 {selected} 当前权重不一致"
                "（材料可能已被篡改或更新），不能在当前材料上固化该修订"
            ]
        return _build_adopted_allocation(material, selected, adopted_w, revision.get("adjusted_assets") or [])
    if mode == "field":
        # FEAT-29 遗留形态：单字段权重深路径 → 其余资产保持引擎原值构造完整向量；
        # 指标深路径不可推导（指标必须按采用权重复算，不复制原值冒充）
        p = _saa_weight_path_parse(str(fa.get("field_path") or ""))
        if p is None:
            return None, [
                f"SAA 修订路径 {fa.get('field_path')} 不是权重深路径"
                "（指标不可直接调整，须按采用权重复算），无法推导采用组合"
            ]
        cid, asset = p
        cands = _saa_candidates(material)
        cw = {k: float(v) for k, v in ((cands.get(cid) or {}).get("weights") or {}).items()
              if isinstance(v, (int, float)) and not isinstance(v, bool)}
        if asset not in cw:
            return None, [f"材料候选 {cid} 无资产 {asset}（材料与修订不一致）"]
        try:
            new_v = float(revision.get("new_value"))
        except (TypeError, ValueError):
            return None, ["修订 new_value 非数值，无法推导采用组合"]
        cw[asset] = new_v
        return _build_adopted_allocation(material, cid, cw, [asset])
    if mode == "as_is":
        selected = str((revision.get("adopted_allocation") or {}).get("selected_candidate_id") or "")
        selected, errs = _resolve_selected_candidate(material, selected)
        if errs:
            return None, errs
        return _build_adopted_allocation(material, selected, None, [])
    return None, [f"修订 final_adopted.mode={mode} 未知，无法推导采用组合"]


def _fmt_num(v, unit: str = "", pct: bool = False) -> str | None:
    """R32/DEMO-MATERIAL-PRESENTATION：展示投影精度归一。

    - 百分比：小数比率 → xx.x%（如 0.6666666667 → 66.7%）
    - 金额/数值：长浮点 → 常规格式（千分位，≤2 位小数），非数字原样返回。
    原始值仍保留在 material 本体（derived_view 不回写冻结产物）。
    """
    if v is None:
        return None
    if pct:
        try:
            return f"{float(v) * 100:.1f}%"
        except (TypeError, ValueError):
            return str(v)
    if isinstance(v, bool):
        return str(v)
    if isinstance(v, (int, float)):
        f = float(v)
        if f == int(f) and abs(f) < 1e15:
            return f"{int(f):,}{unit}"
        return f"{f:,.2f}{unit}"
    return str(v)


_RANGE_NATURE_CN = {
    "not_statistical": "方法分歧范围，非统计置信区间",
    "method_divergence": "方法分歧范围，非统计置信区间",
}


def _output_summary_projection(material: dict) -> dict:
    """FEAT-20261026-46（R31/DEMO-MATERIAL-PRESENTATION）：输出摘要展示投影。

    只读投影（不修改 material 快照/hash），按材料类型提取首屏关键数值：
    - 估值类（outputs.methods/range/weighted_central）：方法值/分歧区间；
    - 流动性演示（outputs.in_window + beyond_horizon）：缺口/覆盖率/窗口外事件。
    R32 §7：金额/百分比带单位与合理精度；not_statistical 转业务说明；
    流动性演示（scenario=beyond_horizon_replay）标注 presentation_type=
    liquidity，前端据此显示"流动性"而非"估值"。
    受权详情仍走材料本体（projection 仅摘要，authority=derived_view）。
    """
    out = (material or {}).get("outputs") or {}
    summary: dict = {"authority": "derived_view", "items": []}
    scenario = (material or {}).get("scenario") or ""
    if scenario == "beyond_horizon_replay":
        summary["presentation_type"] = "liquidity"
    # ---- 估值类：方法值 + 区间（可比/退出倍数/DCF 等适用方法）----
    if "weighted_central" in out or "range_low" in out:
        items = []
        for m in out.get("methods", []):
            if isinstance(m, dict) and m.get("applicable"):
                items.append({
                    "label": m.get("method", m.get("name", "")),
                    "value": _fmt_num(m.get("value"), " 万元"),
                })
        summary["items"] = items
        summary["weighted_central"] = _fmt_num(out.get("weighted_central"), " 万元")
        summary["range"] = [
            _fmt_num(out.get("range_low"), " 万元"),
            _fmt_num(out.get("range_high"), " 万元"),
        ]
        range_nature = out.get("range_nature", "")
        summary["range_nature"] = range_nature
        # R32 §7：技术标记转业务说明（原始值保留在本体）
        summary["range_nature_cn"] = _RANGE_NATURE_CN.get(range_nature, range_nature or "")
        quality = out.get("quality_flags") or []
        summary["quality_flag_count"] = len(quality)
        return summary
    # ---- 流动性演示：in_window 引擎结果 + 窗口外事件 ----
    in_window = out.get("in_window")
    if isinstance(in_window, dict):
        cf12 = in_window.get("cashflow_12m") or {}
        items = [
            {"label": "最大缺口（万元）", "value": _fmt_num(in_window.get("max_gap_amount"), " 万元")},
            {"label": "首次缺口月", "value": in_window.get("first_gap_month")},
            {"label": "12月现金流覆盖率", "value": _fmt_num(cf12.get("coverage"), "", pct=True)},
        ]
        beyond = (material.get("inputs") or {}).get("beyond_horizon_input") or []
        if beyond:
            items.append({"label": "窗口外事件数", "value": len(beyond)})
            first = beyond[0]
            if isinstance(first, dict) and first.get("original_month") and first.get("month"):
                items.append({
                    "label": "窗口外回款",
                    "value": (
                        f"第{first.get('original_month')}月→第{first.get('month')}月 "
                        f"{_fmt_num(first.get('amount'), ' 万元')}"
                    ),
                })
        summary["items"] = [i for i in items if i.get("value") is not None]
        return summary
    return summary


def _review_payload(row: BusinessReviewRow) -> dict:
    material = json.loads(row.material or "{}")
    return {
        "id": row.id,
        "client_id": row.client_id,
        "asset_id": row.asset_id,
        "source_type": row.source_type,
        "title": row.title,
        "state": row.state,
        "purpose_tag": row.purpose_tag or "business",
        "material": material,
        "material_hash": row.material_hash or None,
        "output_summary": _output_summary_projection(material),
        "created_by": row.created_by,
        "expert": row.expert or None,
        "revision": json.loads(row.revision_payload or "{}") or None,
        "created_at": row.created_at,
        "updated_at": row.updated_at,
    }


class CreateReviewRequest(BaseModel):
    """创建业务复核：material 为分析结果快照（前端从引擎输出组装，服务端固化）。"""

    client_id: str = Field(min_length=1)
    asset_id: str = ""
    source_type: str = Field(pattern="^(valuation|saa)$")
    title: str = Field(min_length=1, max_length=200)
    material: dict = Field(default_factory=dict)


@router.post("/api/business-reviews")
def create_review(body: CreateReviewRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:run")
    seed_reference_data()  # 与 clients.py 一致：空库惰性补种子，客户校验才能命中
    # FEAT-20261025-37（R26 §4.1）：用途标签惰性迁移（幂等）。注意：演示场景
    # seed 不挂业务写路径——被 422 拒绝的创建请求不得有持久化副作用（R31
    # 拒绝原子性），演示场景走 admin 管理端点显式重建。
    tag_technical_rows()
    material = body.material or {}
    # FEAT-20261024-31（R24/SAA-CONSTRAINT-AUTHORITY）：SAA 材料（含候选）创建时
    # 必须绑定服务端权威约束——核对客户/截止/约束来源，放宽或伪造 422 拒绝；
    # 缺证按权威值补全固化进 material.server_constraints（随 material_hash 冻结）。
    # 估值材料（无候选）不涉及约束来源，行为不变。
    if body.source_type == "saa" and _material_is_saa_client_bound(material):
        with db_session() as session:
            check_client_access(session, principal, body.client_id)  # G04：对象级授权
            server_cons, violations = _bind_server_constraints(session, material, body.client_id)
        if violations:
            raise ValidationError(
                "SAA 送审材料未通过服务端权威约束核验（REQ-0019/0021：约束来源"
                "必须与服务端授权快照一致，缺证不能默认无约束通过）："
                f"{'；'.join(violations[:8])}"
            )
        material = dict(material)
        material["server_constraints"] = server_cons
    with db_session() as session:
        check_client_access(session, principal, body.client_id)  # G04：对象级授权
        row = BusinessReviewRow(
            id=new_id("brv"),
            client_id=body.client_id,
            asset_id=body.asset_id,
            source_type=body.source_type,
            title=body.title,
            state="pending",
            material=json.dumps(material, ensure_ascii=False),
            created_by=principal.username,
        )
        session.add(row)
        audit(
            session,
            actor=principal.username,
            action="business_review.create",
            entity_type="business_review",
            entity_id=row.id,
            new_ref=body.source_type)
        session.commit()
        return {"review": _review_payload(row)}


@router.get("/api/business-reviews")
def list_reviews(
    request: Request,
    state: str | None = None,
    client_id: str | None = None,
    purpose: str | None = None,
) -> dict:
    """复核清单（R05/N01）：先按客户对象授权过滤再返回——
    未授权客户不能经无 client_id 的全量清单读取材料/修订。

    FEAT-20261025-37（R26 §4.1）purpose 过滤口径：
    - 缺省（含旧客户端无参调用）：排除 technical_test——技术冒烟行不进客户工作台
      计数/待办/列表（前缀改名不是过滤，评审明示）；
    - purpose=technical_test：显式包含技术行（管理视图核对历史）；
    - purpose=business / business_demo：只看对应口径。
    business_demo（合成演示）默认包含在业务口径中，前端以标签区分。
    """
    principal = current_principal(request)
    check_permission(principal, "analysis:read")
    if purpose not in (None, "", "business", "business_demo", "technical_test", "all"):
        raise ValidationError("purpose 参数取值：business / business_demo / technical_test / all（缺省=业务口径，排除技术行）")
    tag_technical_rows()  # FEAT-37：列表读取也触发惰性迁移（幂等），旧库打开即生效
    with db_session() as session:
        accessible = set(filter_accessible_clients(session, principal))
        q = session.query(BusinessReviewRow).filter(BusinessReviewRow.tenant_id == "demo-tenant")
        if purpose in (None, "", "business"):
            q = q.filter(BusinessReviewRow.purpose_tag.in_(["business", "business_demo", ""]))
        elif purpose == "all":
            pass
        else:
            q = q.filter(BusinessReviewRow.purpose_tag == purpose)
        if state:
            q = q.filter(BusinessReviewRow.state == state)
        if client_id:
            check_client_access(session, principal, client_id)
            q = q.filter(BusinessReviewRow.client_id == client_id)
        else:
            q = q.filter(BusinessReviewRow.client_id.in_(accessible) if accessible else False)
        rows = q.order_by(BusinessReviewRow.created_at.desc()).limit(200).all()
        return {"items": [_review_payload(r) for r in rows]}


@router.get("/api/business-reviews/{review_id}")
def get_review(review_id: str, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:read")
    with db_session() as session:
        row = session.get(BusinessReviewRow, review_id)
        if row is None:
            raise NotFoundError(f"业务复核 {review_id} 不存在")
        check_client_access(session, principal, row.client_id)
        return _review_payload(row)


class ReviewDecisionRequest(BaseModel):
    """专家类型化决策（R05 §4.7，REQ-0034 修订留痕）：

    - accept：原结果正确，原样确认后可冻结（不再被迫改一个字符串）
    - adjust：调整具体字段；服务端校验 field_path 存在、expected_original 与材料一致、
      新值为数值且区间关系合法（range_low ≤ range_high）
    - reject：材料不可用/结论错误，终态
    - request_more：需补充材料，复核保持 pending（不可冻结）

    FEAT-20261024-30（R23/SAA-ADJUST-CONSTRAINTS + SAA-ADOPTED-OUTPUT）：
    SAA 材料走类型化采用组合合同——
    - new_weights（可选）：SAA 完整采用权重向量（{asset: w}）。提供时 mode=weights，
      服务端在写库前做引擎同口径硬约束校验（归一/上下界/现金下限/类别与非流动上限/
      锁定权重），并构造 adopted_allocation（selected_candidate_id + engine_weights +
      adopted_weights + 复算指标）随修订进入冻结 hash；非法 422 原子不变。
    - expected_weights（可选）：并发守卫——决策发起时专家看到的完整候选权重向量，
      服务端与材料当前候选比对，不一致 422（材料可能已更新）。
    - selected_candidate_id（可选）：SAA 多候选必须明确选择（单候选可缺省）；
      accept 也固化选中候选与完整采用向量，不能用"整包确认"代替选择。
    """

    decision: str = Field(pattern="^(accept|adjust|reject|request_more)$")
    reason: str = Field(min_length=1)
    field_path: str = ""  # adjust 必填，如 outputs.weighted_central
    expected_original: str = ""  # adjust 必填：专家看到的旧值（服务端与材料比对）
    new_value: str = ""  # adjust 必填：数值
    unit: str = ""  # 如 CNY wan_yuan
    evidence_refs: list[str] = Field(default_factory=list)
    # FEAT-20261024-30：SAA 采用组合（其余 source_type 忽略）
    new_weights: dict[str, float] | None = None  # 完整采用权重向量 {asset: w}
    expected_weights: dict[str, float] | None = None  # 并发守卫：决策时的候选权重向量
    selected_candidate_id: str = ""  # SAA 候选选择（多候选必填）


def _resolve_material_path(material: dict, path: str):
    """按点路径解析材料字段；返回 (值, 是否存在)。"""
    node = material
    for part in path.split("."):
        if not isinstance(node, dict) or part not in node:
            return None, False
        node = node[part]
    return node, True


def _value_matches(current, expected: str) -> bool:
    """旧值比对：数值按容差比较，其余按字符串相等。"""
    if isinstance(current, bool) or not isinstance(current, (int, float)):
        return str(current) == str(expected).strip()
    try:
        return abs(float(current) - float(expected)) <= 1e-9 * max(1.0, abs(float(current)))
    except (TypeError, ValueError):
        return False


@router.post("/api/business-reviews/{review_id}/decision")
def submit_decision(review_id: str, body: ReviewDecisionRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "expert-review:submit")
    with db_session() as session:
        row = session.get(BusinessReviewRow, review_id)
        if row is None:
            raise NotFoundError(f"业务复核 {review_id} 不存在")
        check_client_access(session, principal, row.client_id)
        if row.state != "pending":
            raise ConflictError(f"业务复核 {review_id} 状态为 {row.state}，只有 pending 可提交专家决策")
        material = json.loads(row.material or "{}")
        # ---------- FEAT-20261025-32（R25 §3 P1）----------
        # 旧缺证材料出口收口：SAA 材料（含候选）在 pending/revised 状态下若无
        # server_constraints 权威身份，accept/adjust 决策一律阻断——缺证不能默认
        # 无约束 passed（评审反例：100% 现金/另类清零 → decision→freeze→报告
        # frozen 全通过）。reject/request_more 不阻断（引导补证/终止属合法流转）。
        if (
            row.source_type == "saa"
            and _saa_candidates(material)
            and row.state in ("pending", "revised")
            and not _material_has_authoritative_constraints(material)
            and body.decision in ("accept", "adjust")
        ):
            raise _legacy_missing_authority_error(review_id)
        decision_payload: dict = {
            "decision": body.decision,
            "reason": body.reason,
            "evidence_refs": body.evidence_refs,
            "unit": body.unit or None,
            "expert": principal.username,
            "at": utcnow().isoformat(),
        }
        # ---------- FEAT-20261024-30（R23/SAA-ADJUST-CONSTRAINTS + SAA-ADOPTED-OUTPUT）----------
        # SAA 材料：类型化采用组合路径（完整向量/原样确认），校验全部在写库前完成
        # （失败 422 原子不变——材料/状态/修订/引用一个都不落半个决策）。
        saa_material = row.source_type == "saa" and bool(_saa_candidates(material))
        if saa_material and body.decision in ("accept", "adjust"):
            selected, sel_errs = _resolve_selected_candidate(material, body.selected_candidate_id)
            if sel_errs:
                raise ValidationError("；".join(sel_errs))
            cand_weights = {
                k: float(v) for k, v in
                ((material["outputs"].get(selected) or {}).get("weights") or {}).items()
                if isinstance(v, (int, float)) and not isinstance(v, bool)
            }
            # 并发守卫：决策发起时的候选权重向量与材料当前一致（材料可能已更新）
            if body.expected_weights is not None and not _weights_match(cand_weights, body.expected_weights):
                raise ValidationError(
                    "expected_weights 与材料候选当前权重不一致；材料可能已更新，请刷新后重提"
                )
            if body.decision == "accept":
                # 原样确认也固化选中候选与完整采用向量（R23 §3.3.2）
                adopted, violations = _build_adopted_allocation(material, selected, None, [])
                if violations:
                    raise ValidationError(
                        f"原样确认候选 {selected} 未通过硬约束校验（材料候选本身违规）："
                        f"{'；'.join(violations)}"
                    )
                decision_payload["selected_candidate_id"] = selected
                decision_payload["final_adopted"] = {"mode": "as_is", "selected_candidate_id": selected}
                decision_payload["adopted_allocation"] = adopted
            else:
                # adjust：完整采用向量（new_weights）或遗留单字段深路径
                if body.new_weights is not None:
                    if body.field_path or body.expected_original or body.new_value != "":
                        raise ValidationError(
                            "SAA 调整提交 new_weights（完整权重向量）时不能同时携带"
                            " field_path/expected_original/new_value（两种 adjust 形态互斥）"
                        )
                    nw = body.new_weights
                    if not all(
                        isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)
                        for v in nw.values()
                    ):
                        raise ValidationError("new_weights 的所有权重必须是有限数值（拒绝 NaN/Infinity）")
                    adopted, violations = _build_adopted_allocation(
                        material, selected, nw,
                        [a for a in nw if abs(float(nw[a]) - cand_weights.get(a, 0.0)) > 1e-12],
                    )
                    if violations:
                        raise ValidationError(
                            f"调整后权重向量未通过硬约束校验（REQ-0019：违反硬约束必须失败）：{'；'.join(violations)}"
                        )
                    decision_payload["selected_candidate_id"] = selected
                    decision_payload["original_value"] = cand_weights
                    decision_payload["new_value"] = {k: float(v) for k, v in nw.items()}
                    decision_payload["adjusted_assets"] = adopted["adjusted_assets"]
                    decision_payload["adopted_allocation"] = adopted
                    decision_payload["final_adopted"] = {
                        "mode": "weights",
                        "selected_candidate_id": selected,
                        "weights": {k: float(v) for k, v in nw.items()},
                        "unit": body.unit or "ratio",
                    }
                else:
                    # 遗留单字段深路径（FEAT-29 形态，前端已逐步迁移到 new_weights）：
                    # 替换构造完整向量并做同样的硬约束校验
                    if not body.field_path or not body.expected_original or body.new_value == "":
                        raise ValidationError(
                            "SAA adjust 必须携带 new_weights（完整权重向量）或"
                            " field_path/expected_original/new_value（单字段）"
                        )
                    p = _saa_weight_path_parse(body.field_path)
                    if p is None:
                        raise ValidationError(
                            f"SAA 调整路径 {body.field_path} 非法：须为 outputs.candidate_N.weights.<asset>"
                            "（指标不可直接调整，须调整权重后按采用权重复算）"
                        )
                    cid, asset = p
                    if cid != selected:
                        raise ValidationError(
                            f"调整路径候选 {cid} 与 selected_candidate_id={selected} 不一致"
                        )
                    current, ok = _resolve_material_path(material, body.field_path)
                    if not ok:
                        raise ValidationError(f"材料中不存在字段 {body.field_path}；请以材料快照的实际字段提交")
                    if not _value_matches(current, body.expected_original):
                        raise ValidationError(
                            f"expected_original={body.expected_original!r} 与材料当前值 {current!r} 不一致；材料可能已更新，请刷新后重提"
                        )
                    try:
                        new_v = float(body.new_value)
                    except (TypeError, ValueError) as exc:
                        raise ValidationError("new_value 必须是数值（权重字段不接受自由文本）") from exc
                    if not math.isfinite(new_v):
                        raise ValidationError(
                            f"new_value 必须是有限数值（拒绝 {body.new_value!r}：NaN/Infinity 不是合法权重）"
                        )
                    full_vec = dict(cand_weights)
                    full_vec[asset] = new_v
                    adopted, violations = _build_adopted_allocation(material, selected, full_vec, [asset])
                    if violations:
                        raise ValidationError(
                            f"调整后权重向量未通过硬约束校验（REQ-0019：违反硬约束必须失败）：{'；'.join(violations)}"
                        )
                    decision_payload["selected_candidate_id"] = selected
                    decision_payload["field_path"] = body.field_path
                    decision_payload["original_value"] = current
                    decision_payload["new_value"] = new_v
                    decision_payload["adopted_allocation"] = adopted
                    decision_payload["final_adopted"] = {
                        "mode": "field",
                        "field_path": body.field_path,
                        "value": new_v,
                        "unit": body.unit or "ratio",
                    }
        elif body.decision == "adjust":
            if not body.field_path or not body.expected_original or body.new_value == "":
                raise ValidationError("adjust 决策必须携带 field_path、expected_original 与 new_value")
            current, ok = _resolve_material_path(material, body.field_path)
            if not ok:
                raise ValidationError(f"材料中不存在字段 {body.field_path}；请以材料快照的实际字段提交")
            if not _value_matches(current, body.expected_original):
                raise ValidationError(
                    f"expected_original={body.expected_original!r} 与材料当前值 {current!r} 不一致；材料可能已更新，请刷新后重提"
                )
            try:
                new_v = float(body.new_value)
            except (TypeError, ValueError) as exc:
                raise ValidationError("new_value 必须是数值（金额/区间字段不接受自由文本）") from exc
            # R06 §4.3：数值域硬校验——NaN/Infinity 不是合法金额/区间值，
            # float() 转换成功不等于可入库（类型化 ≠ 放行非有限数）
            if not math.isfinite(new_v):
                raise ValidationError(
                    f"new_value 必须是有限数值（拒绝 {body.new_value!r}：NaN/Infinity 不是合法金额/区间值）"
                )
            # 区间关系：调整一侧时与材料另一侧比对（下界不得高于上界）
            if body.field_path.endswith("range_low"):
                other, ok2 = _resolve_material_path(material, body.field_path.replace("range_low", "range_high"))
                if ok2 and isinstance(other, (int, float)) and new_v > float(other):
                    raise ValidationError(f"range_low={new_v} 高于材料 range_high={other}，区间关系不合法")
            if body.field_path.endswith("range_high"):
                other, ok2 = _resolve_material_path(material, body.field_path.replace("range_high", "range_low"))
                if ok2 and isinstance(other, (int, float)) and new_v < float(other):
                    raise ValidationError(f"range_high={new_v} 低于材料 range_low={other}，区间关系不合法")
            decision_payload.update(
                {
                    "field_path": body.field_path,
                    "original_value": current,
                    "new_value": new_v,
                    "final_adopted": {
                        "mode": "field",
                        "field_path": body.field_path,
                        "value": new_v,
                        "unit": body.unit or None,
                    },
                }
            )
        elif body.decision == "accept":
            decision_payload["final_adopted"] = {"mode": "as_is"}
        # request_more：保持 pending，等待补材料后重新决策；reject：终态
        if body.decision in ("accept", "adjust"):
            row.state = "revised"
        elif body.decision == "reject":
            row.state = "rejected"
        # request_more：state 保持 pending
        row.expert = principal.username
        row.revision_payload = json.dumps(decision_payload, ensure_ascii=False)
        row.updated_at = utcnow().isoformat()
        session.add(row)
        audit(
            session, actor=principal.username, action="business_review.decide", entity_type="business_review",
            entity_id=review_id, old_ref=str(decision_payload.get("original_value", "")),
            new_ref=str(decision_payload.get("new_value", body.decision)), reason=body.reason,
        )
        session.commit()
        return {"review": _review_payload(row)}


class FreezeRequest(BaseModel):
    note: str = ""


@router.post("/api/business-reviews/{review_id}/freeze")
def freeze_review(review_id: str, body: FreezeRequest, request: Request) -> dict:
    """冻结材料：固化 material_hash；此后发布员可从本材料创建报告草稿走报告链。

    FEAT-20261024-30（R23/SAA-ADJUST-CONSTRAINTS §4.2.4）：SAA 材料冻结前重推导
    采用对象并复跑硬约束校验——decision 后材料被行级篡改（权重改非法、候选被换）
    在冻结口被拦下，非法采用组合不能固化成"已冻结"材料。
    """
    principal = current_principal(request)
    check_permission(principal, "expert-review:submit")
    with db_session() as session:
        row = session.get(BusinessReviewRow, review_id)
        if row is None:
            raise NotFoundError(f"业务复核 {review_id} 不存在")
        check_client_access(session, principal, row.client_id)
        if row.state != "revised":
            raise ConflictError(f"业务复核 {review_id} 状态为 {row.state}，只有 revised（专家已修订）可冻结")
        material = json.loads(row.material or "{}")
        revision = json.loads(row.revision_payload or "{}") or {}
        # FEAT-20261025-32（R25 §3 P1）：旧缺证材料不得新冻结（缺证修订不能固化
        # 成"已冻结"材料）；需先 rebind-authority 补证。
        if row.source_type == "saa" and _saa_candidates(
                material) and not _material_has_authoritative_constraints(material):
            raise _legacy_missing_authority_error(review_id)
        # SAA：服务端重推导采用对象（与 decision 时同一构造函数），失败拒绝冻结
        if row.source_type == "saa" and _saa_candidates(material):
            if revision.get("decision") not in ("accept", "adjust"):
                raise ValidationError(
                    f"业务复核 {review_id} 的修订决策为 {revision.get('decision')}，无采用组合可固化，不能冻结"
                )
            adopted, violations = _rebuild_saa_adopted(material, revision)
            if violations or adopted is None:
                raise ValidationError(
                    "冻结前重校验采用组合未通过（REQ-0019：违反硬约束的材料不能冻结）："
                    f"{'；'.join(violations) or '无法从修订推导采用组合'}"
                )
            # R40/FROZEN-ADOPTED-CACHE-DIVERGENCE：把权威重建对象写回修订再算
            # hash——此前只调用重建、返回对象未保存，矛盾/陈旧派生缓存会随
            # revision 冻成"已核验"。差异留痕并完整替换（GET/hash 对账同一来源）。
            cache_diffs = _adopted_cache_differences(revision.get("adopted_allocation"), adopted)
            revision = dict(revision)
            revision["adopted_allocation"] = adopted
            if cache_diffs:
                revision["adopted_cache_reconciliation"] = {
                    "detected_at": utcnow().isoformat(),
                    "resolution": "authoritative_rebuild_replaced",
                    "differences": cache_diffs,
                }
                audit(
                    session, actor=principal.username, action="business_review.freeze_cache_reconciled",
                    entity_type="business_review", entity_id=review_id,
                    old_ref="cached_adopted_allocation", new_ref="authoritative_rebuild",
                    reason="；".join(cache_diffs[:5]),
                )
            # 始终持久化被 hash 覆盖的同一 revision（GET 读回与 hash 对账同源）
            row.revision_payload = json.dumps(revision, ensure_ascii=False)
            # 重校验一致：重推导对象随修订一起进入冻结 hash（revision 内含 adopted_allocation）
        # 冻结材料 = 原始快照 + 专家类型化决策，hash 覆盖两者；
        # 冻结同时固化审核者、时间与最终采用值（revision_payload 内含 final_adopted/adopted_allocation）
        frozen_material = {"snapshot": material, "revision": revision}
        row.state = "frozen"
        row.material_hash = _material_hash(frozen_material)
        row.updated_at = utcnow().isoformat()
        session.add(row)
        audit(
            session, actor=principal.username, action="business_review.freeze", entity_type="business_review",
            entity_id=review_id, new_ref=row.material_hash, reason=body.note,
        )
        session.commit()
        return {"review": _review_payload(row)}


class RebindAuthorityRequest(BaseModel):
    note: str = ""


@router.post("/api/business-reviews/{review_id}/rebind-authority")
def rebind_authority(review_id: str, body: RebindAuthorityRequest, request: Request) -> dict:
    """FEAT-20261025-32（R25 §3）：旧缺证材料按权威快照显式补证。

    评审关闭条件（§3.2）：合法旧材料有可解释的补证/重新送审路径——
    服务端按同客户同截止权威快照核验（复用创建时 _bind_server_constraints
    同规则：as_of 一致、自报约束不放宽/不伪造、缺证按权威值补全），通过后
    固化 material.server_constraints（原身份不变，审计 action 留痕）。
    补证后 decision/freeze 恢复且按权威校验。

    - frozen/rejected 终态 409：已冻结历史内容/hash 不改写（不追溯）；
    - 非 SAA 材料 422（无约束身份可补）。
    """
    principal = current_principal(request)
    check_permission(principal, "expert-review:submit")
    with db_session() as session:
        row = session.get(BusinessReviewRow, review_id)
        if row is None:
            raise NotFoundError(f"业务复核 {review_id} 不存在")
        check_client_access(session, principal, row.client_id)
        if row.state in ("frozen", "rejected"):
            raise ConflictError(
                f"业务复核 {review_id} 已终态 {row.state}，已冻结历史内容/hash 不可改写；"
                "如需按权威约束重新核验请重新送审创建新材料"
            )
        material = json.loads(row.material or "{}")
        if not (row.source_type == "saa" and _saa_candidates(material)):
            raise ValidationError("只有 SAA 材料（含候选）存在权威约束身份可补证")
        if _material_has_authoritative_constraints(material):
            raise ConflictError(f"业务复核 {review_id} 已持有权威约束身份（server_constraints），无需补证")
        server_cons, violations = _bind_server_constraints(session, material, row.client_id)
        if violations:
            raise ValidationError(
                "旧材料按权威快照补证未通过（材料自报约束相对权威快照放宽/伪造，"
                "或截止时点不一致）："
                f"{'；'.join(violations[:8])}；请修正材料后重试或重新送审"
            )
        material = dict(material)
        material["server_constraints"] = server_cons
        row.material = json.dumps(material, ensure_ascii=False)
        row.updated_at = utcnow().isoformat()
        session.add(row)
        audit(
            session, actor=principal.username, action="business_review.rebind_authority",
            entity_type="business_review", entity_id=review_id,
            new_ref=server_cons.get("snapshot_as_of") or "authoritative_snapshot",
            reason=body.note or "按同客户同截止权威快照补证 server_constraints",
        )
        session.commit()
        return {"review": _review_payload(row)}


class RejectRequest(BaseModel):
    reason: str = Field(min_length=1)


@router.post("/api/business-reviews/{review_id}/reject")
def reject_review(review_id: str, body: RejectRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "expert-review:submit")
    with db_session() as session:
        row = session.get(BusinessReviewRow, review_id)
        if row is None:
            raise NotFoundError(f"业务复核 {review_id} 不存在")
        check_client_access(session, principal, row.client_id)
        if row.state in ("frozen", "rejected"):
            raise ConflictError(f"业务复核 {review_id} 已终态 {row.state}，不能拒绝")
        old = row.state
        row.state = "rejected"
        row.updated_at = utcnow().isoformat()
        session.add(row)
        audit(
            session,
            actor=principal.username,
            action="business_review.reject",
            entity_type="business_review",
            entity_id=review_id,
            old_ref=old,
            new_ref="rejected",
            reason=body.reason)
        session.commit()
        return {"review": _review_payload(row)}


# ---------- FEAT-20261025-37（R26 §4.1）：用途标签迁移与合成演示场景 ----------

_PURPOSE_TAGGED = False


def tag_technical_rows() -> int:
    """一次性迁移：把标题以 [技术样例] 开头的存量行标 technical_test。

    只改 purpose_tag 列，不改写 title/material/material_hash/审计——
    历史/冻结内容原样保留（评审建议 2：不为整理展示删除历史或重写专家意见）。
    幂等：已标注的行不重复处理。
    """
    global _PURPOSE_TAGGED
    if _PURPOSE_TAGGED:
        return 0
    n = 0
    with db_session() as session:
        rows = (
            session.query(BusinessReviewRow)
            .filter(BusinessReviewRow.tenant_id == "demo-tenant")
            .all()
        )
        for r in rows:
            if (r.purpose_tag or "business") != "business":
                continue
            if str(r.title or "").lstrip().startswith("[技术样例]"):
                r.purpose_tag = "technical_test"
                session.add(r)
                n += 1
        if n:
            for r in rows:
                if r.purpose_tag == "technical_test":
                    audit(
                        session, actor="migration-r37", action="business_review.purpose_tag",
                        entity_type="business_review", entity_id=r.id,
                        old_ref="business", new_ref="technical_test",
                        reason="R26 §4.1：技术冒烟行按用途标签隔离（仅标注，内容/hash 不变）",
                    )
            session.commit()
    _PURPOSE_TAGGED = True
    return n


def _replay_saa_demo(session, client_id: str, requested: dict) -> tuple[dict, list[str]]:
    """FEAT-20261025-38 S5（R27/DEMO-SEED-LINEAGE）：真实引擎重放 SAA 演示。

    与 /api/analysis/saa 同一业务服务：权威快照 → 放宽校验 → 单调交集 →
    saa.run_saa 真实求解；返回 (material 片段, violations)。候选由引擎产出
    （后验约束验证已内置），不手填数字冒充引擎产出。
    """
    from .analysis import _authoritative_constraints, _intersect_constraints, _strictness_violations
    from .clients import build_constraint_snapshot_data
    from ..agent.tools import _APPROVED_CMA
    from ..engines import saa as saa_engine

    snap = build_constraint_snapshot_data(session, client_id)
    if float(snap.get("unknown_class_mv") or 0.0) > 0:
        return {}, [f"客户 {client_id} 存在未分类敞口，client_bound 重放需完整分类口径"]
    violations = _strictness_violations(requested, snap)
    if violations:
        return {}, violations
    authoritative = _authoritative_constraints(snap)
    merged, _effective = _intersect_constraints(authoritative, requested, requested)
    try:
        result = saa_engine.run_saa(
            saa_engine.SAARequest(
                cma=_APPROVED_CMA,
                constraints=saa_engine.SAAConstraints(**merged),
                alpha=0.95,
                n_scenarios=200,
                seed=42,
                iterations=400,
            )
        )
    except saa_engine.CMAValidationError as exc:
        return {}, [f"CMA 校验失败：{exc}"]
    if not result.candidates:
        return {}, [f"引擎无可行候选（{result.solver_status}）：{'；'.join(result.infeasibility_reasons[:3])}"]
    outputs = {}
    for i, cand in enumerate(result.candidates, start=1):
        outputs[f"candidate_{i}"] = {
            "weights": {k: round(float(v), 6) for k, v in cand.weights.items()},
            "expected_return": round(float(cand.expected_return), 6),
            "volatility": round(float(cand.volatility), 6),
            "cvar": round(float(cand.cvar), 6),
            "binding_constraints": list(cand.binding_constraints),
        }
    material = {
        "mode": "client_bound",
        "client_id": client_id,
        "as_of": snap.get("as_of"),
        "engine_version": saa_engine.ENGINE_VERSION,
        "inputs": {
            "cma": _APPROVED_CMA,
            "alpha": 0.95,
            "n_scenarios": 200,
            "seed": 42,
            "constraints": {k: v for k, v in requested.items() if v not in (None, {})},
        },
        "solver_status": result.solver_status,
        "outputs": outputs,
        "lineage": {
            "generator": "engine-replay",
            "replayed_by": "seed-demo-r38",
            "engine_version": saa_engine.ENGINE_VERSION,
            "seed": 42,
            "alpha": 0.95,
            "n_scenarios": 200,
        },
    }
    return material, []


def _replay_liquidity_demo(client_id: str) -> tuple[dict, list[str]]:
    """S5：真实引擎重放流动性演示（第 13 月窗口外回款，R21 beyond_horizon 口径）。

    场景：期初现金 100；第 12 月刚性支出 150（confirmed）；原定第 12 月回款
    100 延迟 1 月落第 13 月（窗口外）。引擎真实计算缺口/覆盖率；窗口外
    事件以独立引擎调用验证不入窗口指标。材料为估值类（无 SAA 候选）。
    """
    import dataclasses as _dc

    from ..engines import liquidity as liq_engine

    try:
        result = liq_engine.run_liquidity(
            liq_engine.LiquidityRequest(
                as_of_date="2026-10-01",
                starting_cash=100.0,
                events=[
                    liq_engine.CashflowEvent(
                        event_id="pay",
                        month=12,
                        amount=-150.0,
                        category="capital_call",
                        certainty="confirmed")],
                horizon_months=12,
            )
        )
    except Exception as exc:  # noqa: BLE001
        return {}, [f"流动性引擎执行失败：{exc}"]
    # 窗口外回款：真实引擎独立试算（month=13 超窗口，引擎不计入12月指标）
    try:
        beyond = liq_engine.run_liquidity(
            liq_engine.LiquidityRequest(
                as_of_date="2026-10-01",
                starting_cash=0.0,
                events=[
                    liq_engine.CashflowEvent(
                        event_id="receipt",
                        month=13,
                        amount=100.0,
                        category="exit",
                        certainty="confirmed")],
                horizon_months=12,
            )
        )
    except Exception as exc:  # noqa: BLE001
        return {}, [f"流动性引擎（窗口外）执行失败：{exc}"]

    def _asdict(o):
        if _dc.is_dataclass(o) and not isinstance(o, type):
            return {k: _asdict(v) for k, v in _dc.asdict(o).items()}
        return o

    material = {
        "engine_version": liq_engine.ENGINE_VERSION,
        "client_id": client_id,
        "scenario": "beyond_horizon_replay",
        "inputs": {
            "as_of_date": "2026-10-01",
            "starting_cash": 100.0,
            "events": [{"event_id": "pay", "month": 12, "amount": -150.0, "certainty": "confirmed"}],
            "beyond_horizon_input": [
                {"event_id": "receipt", "original_month": 12, "month": 13, "amount": 100.0, "certainty": "confirmed"}
            ],
        },
        "outputs": {
            "in_window": _asdict(result),
            "beyond_horizon_month13_inflow": 100.0,
            "beyond_horizon_engine_check": {
                "engine_version": liq_engine.ENGINE_VERSION,
                "window_12m_metrics": _asdict(beyond).get("cashflow_12m"),
            },
        },
        "lineage": {
            "generator": "engine-replay",
            "replayed_by": "seed-demo-r38",
            "engine_version": liq_engine.ENGINE_VERSION,
        },
        "note": "合成演示：第 13 月 PE 回款落在12个月窗口外（R21 beyond_horizon），"
        "窗口外流入不进入覆盖率分子（引擎真实重放，非手填数字）。",
    }
    return material, []


def _replay_valuation_demo(client_id: str) -> tuple[dict, list[str]]:
    """S5（R27/DEMO-SEED-LINEAGE）：真实引擎重放估值方法分歧演示。

    场景：同一 PE 基金资产，可比法（revenue 倍数）与退出倍数法结果
    分歧 → 引擎真实计算各方法值/加权中枢/区间（range_nature=方法分歧
    驱动，非统计口径）。修订 R27 指出的旧演示"手填 168/214 与汇总
    902.36 缺可复算链、版本写 valuation-1 而当前为 valuation-2"——
    本重放版本/数值均由当前引擎产出，保留完整输入可复算。
    """
    import dataclasses as _dc

    from ..engines import valuation as val_engine

    try:
        quality = val_engine.check_quality(
            asset_id="fund-pe-demo-01",
            nav_date="2026-09-30",
            as_of_date="2026-10-24",
            max_nav_age_days=90,
            has_financials=True,
            has_cashflow=True,
            has_terms=True,
            has_market_price=False,
        )
        result = val_engine.run_valuation(
            val_engine.ValuationRequest(
                asset_id="fund-pe-demo-01",
                quality=quality,
                book_value=300.0,
                comps=[{"metric": "revenue", "multiple": 2.0, "metric_value": 500,
                        "metric_value_low": 450, "metric_value_high": 550}],
                exit_multiple=3.0,
                exit_metric_value=400,
                entry_cost=300,
                dcf_cashflows=[{"period": 1, "amount": 50}, {"period": 2, "amount": 60}],
                discount_rate=0.1,
                secondary_discount=0.2,
            )
        )
    except Exception as exc:  # noqa: BLE001
        return {}, [f"估值引擎执行失败：{exc}"]

    def _asdict(o):
        if _dc.is_dataclass(o) and not isinstance(o, type):
            return {k: _asdict(v) for k, v in _dc.asdict(o).items()}
        return o

    methods = [_asdict(m) if isinstance(m, dict) else m.to_dict() for m in result.methods]
    applicable = [m for m in methods if m.get("applicable")]
    if len(applicable) < 2:
        return {}, ["估值方法分歧演示需至少两个适用方法可比，引擎重放结果不满足"]
    material = {
        "engine_version": val_engine.ENGINE_VERSION,
        "client_id": client_id,
        "asset_id": "fund-pe-demo-01",
        "scenario": "method_divergence_replay",
        "inputs": {
            "asset_id": "fund-pe-demo-01",
            "book_value": 300.0,
            "quality": {
                "nav_date": "2026-09-30",
                "as_of_date": "2026-10-24",
                "max_nav_age_days": 90,
                "has_financials": True,
                "has_cashflow": True,
                "has_terms": True,
                "has_market_price": False,
            },
            "comps": [
                {
                    "metric": "revenue",
                    "multiple": 2.0,
                    "metric_value": 500,
                    "metric_value_low": 450,
                    "metric_value_high": 550,
                }
            ],
            "exit_multiple": 3.0,
            "exit_metric_value": 400,
            "entry_cost": 300,
            "dcf_cashflows": [{"period": 1, "amount": 50}, {"period": 2, "amount": 60}],
            "discount_rate": 0.1,
            "secondary_discount": 0.2,
        },
        "outputs": {
            "methods": methods,
            "weighted_central": result.weighted_central,
            "range_low": result.range_low,
            "range_high": result.range_high,
            "range_drivers": list(result.range_drivers),
            "range_nature": result.range_nature,
            "quality_flags": list(result.quality_flags),
            "needs_expert_review": result.needs_expert_review,
        },
        "lineage": {
            "generator": "engine-replay",
            "replayed_by": "seed-demo-r38",
            "engine_version": val_engine.ENGINE_VERSION,
        },
        "note": "合成演示：可比法与退出倍数法估值分歧（range_nature=方法分歧驱动，"
        "非统计区间），全部数值由当前估值引擎按留存输入重放产出，可复算。",
    }
    return material, []


def seed_demo_reviews() -> int:
    """可重建的合成演示场景（R26 §4.1 建议 3，幂等；FEAT-20261025-38 S5 重放生成）。

    FEAT-20261025-38 S5（R27/DEMO-SEED-LINEAGE）：数值由当前真实引擎按
    同客户/截止/CMA/约束重放生成，保存完整输入、实际版本与结果引用
    （lineage）；SAA 演示至少一个合法原始候选可走确认→冻结→报告链
    （引擎后验约束验证内置，候选必然合法）。
    - 名称讲业务问题，不按测试批次展示；purpose_tag=business_demo；
    - 明确"合成演示"（title 前缀），不冒充真人专家参与、不计入真实 B0/B4 效果；
    - pending 状态待专家处理——专家调整/确认走正常业务决策链，不预填结论。
    已存在（按 demo_review_id 判重）则跳过，不重复创建。引擎重放失败
    （无可行候选/约束不可满足）诚实跳过并留审计，不手填数字兜底冒充引擎产出。
    """
    demos = [
        {
            "demo_review_id": "brv-demo-saa-expert-adjust",
            "client_id": "synthetic-client-a",
            "asset_id": "",
            "source_type": "saa",
            "title": "（合成演示）战略配置候选：引擎重放基准组合（专家可调整）",
            "replay": "saa",
            "requested": {"cash_floor": 0.2, "illiquid_cap": 0.3},
        },
        {
            "demo_review_id": "brv-demo-valuation-method-divergence",
            "client_id": "synthetic-client-b",
            "asset_id": "fund-pe-demo-01",
            "source_type": "valuation",
            "title": "（合成演示）估值方法分歧：可比法与退出倍数（引擎重放）",
            "replay": "valuation",
            "requested": None,
        },
        {
            "demo_review_id": "brv-demo-liquidity-out-of-window",
            "client_id": "synthetic-client-b",
            "asset_id": "",
            "source_type": "valuation",
            "title": "（合成演示）现金流窗口外回款：第13月到账的再配置（引擎重放）",
            "replay": "liquidity",
            "requested": None,
        },
    ]
    created = 0
    with db_session() as session:
        existing = {r.id for r in session.query(BusinessReviewRow).all()}
        for d in demos:
            if d["demo_review_id"] in existing:
                continue
            if d["replay"] == "saa":
                material, violations = _replay_saa_demo(session, d["client_id"], d["requested"] or {})
            elif d["replay"] == "valuation":
                material, violations = _replay_valuation_demo(d["client_id"])
            else:
                material, violations = _replay_liquidity_demo(d["client_id"])
            if violations:
                # 引擎重放失败：不落半个演示（诚实跳过，不手填兜底冒充引擎产出）
                audit(
                    session, actor="seed-demo-r38", action="business_review.demo_replay_failed",
                    entity_type="business_review", entity_id=d["demo_review_id"],
                    reason="；".join(violations[:4]),
                )
                continue
            # S5：SAA 演示材料同样绑定服务端权威约束（与真实送审同链路）
            if d["source_type"] == "saa" and _saa_candidates(material):
                server_cons, bind_violations = _bind_server_constraints(session, material, d["client_id"])
                if bind_violations:
                    audit(
                        session, actor="seed-demo-r38", action="business_review.demo_replay_failed",
                        entity_type="business_review", entity_id=d["demo_review_id"],
                        reason="权威绑定失败：" + "；".join(bind_violations[:4]),
                    )
                    continue
                material = dict(material)
                material["server_constraints"] = server_cons
            row = BusinessReviewRow(
                id=d["demo_review_id"],
                client_id=d["client_id"],
                asset_id=d["asset_id"],
                source_type=d["source_type"],
                title=d["title"],
                state="pending",
                material=json.dumps(material, ensure_ascii=False),
                created_by="seed-demo-r38",
                purpose_tag="business_demo",
            )
            session.add(row)
            audit(
                session, actor="seed-demo-r38", action="business_review.create",
                entity_type="business_review", entity_id=row.id, new_ref="business_demo",
                reason="R27/DEMO-SEED-LINEAGE：真实引擎重放生成（可重建；不冒充真人专家）",
            )
            created += 1
        if created:
            session.commit()
    return created


@router.post("/api/business-reviews/seed-demos")
def seed_demos_endpoint(request: Request) -> dict:
    """FEAT-20261025-37（R26 §4.1 建议 3）+ S5（R27/DEMO-SEED-LINEAGE）：
    admin 显式重建合成演示场景（当前真实引擎重放生成）。

    演示场景是展示数据，不属于业务写路径（拒绝原子性：被 422 拒绝的
    创建请求不得有持久化副作用）。幂等：已存在（按 demo_review_id 判重）
    跳过，不重复创建、不改写既有行。
    """
    principal = current_principal(request)
    if principal.role != "admin":
        raise ForbiddenError("合成演示场景重建仅限 admin（管理视图）")
    created = seed_demo_reviews()
    return {"created": created, "demo_review_ids": [
        "brv-demo-saa-expert-adjust",
        "brv-demo-valuation-method-divergence",
        "brv-demo-liquidity-out-of-window",
    ]}
