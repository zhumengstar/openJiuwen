# -*- coding: utf-8 -*-
"""客户与业务数据 API（REQ-0068 §14.2）：clients、alerts。

M0 提供骨架 + mock/reference 数据；analysis 场景入口在 FEAT-03/04 接入引擎。
G04：客户明细/清单/预警全部通过 ClientAccess 对象级授权过滤。
"""
from __future__ import annotations

from fastapi import APIRouter, Request

from ..access import check_client_access, filter_accessible_clients
from ..auth import current_principal
from ..config import get_settings
from ..db import AlertRow, ClientProfileRow, HoldingRow, db_session
from ..errors import NotFoundError
from ..rbac import check_permission
from ..seed import seed_reference_data

router = APIRouter()


# FEAT-20261020-11（R03/F02）：画像限制条款 key -> 结构化约束映射。
# 只映射已知且可核验的条款；无法结构化的保留原文并标记 unstructured，不静默丢弃。
RESTRICTION_BINDINGS = {
    "concentration_limit": "asset_class_cap",
    "illiquid_limit": "illiquid_cap",
    "cash_floor": "cash_floor",
    "existing_illiquid": "existing_illiquid_note",
}


def _parse_percent(text: str) -> float | None:
    """从限制条款文本提取百分比数值：'单资产类别不超过40%' -> 0.40。失败返回 None。"""
    import re

    m = re.search(r"(\d+(?:\.\d+)?)\s*%", str(text or ""))
    return float(m.group(1)) / 100.0 if m else None


def build_constraint_snapshot_data(session, client_id: str) -> dict:
    """FEAT-20261024-31（R24/SAA-CONSTRAINT-AUTHORITY）：约束快照核心（无请求版）。

    从画像限制条款 + 实际持仓构建结构化约束快照，与 get_client_constraint_snapshot
    同一数据口径；供 reviews.py 送审权威绑定复用（服务端权威，不信任请求自报）。
    调用方负责权限校验与客户存在性；本函数不写库、无副作用。
    """
    import json

    row = (
        session.query(ClientProfileRow)
        .filter(ClientProfileRow.tenant_id == "demo-tenant", ClientProfileRow.client_id == client_id)
        .first()
    )
    if row is None:
        raise NotFoundError(f"客户 {client_id} 不存在")
    holding_rows = (
        session.query(HoldingRow)
        .filter(HoldingRow.tenant_id == "demo-tenant", HoldingRow.client_id == client_id)
        .all()
    )
    holdings = [json.loads(h.payload or "{}") for h in holding_rows]

    profile = json.loads(row.payload or "{}").get("profile", {})
    restrictions = profile.get("restrictions", [])

    class_map = {"cash": "cash", "fixed_income": "bond", "equity": "equity", "alternatives": "alternatives"}
    totals = {"cash": 0.0, "bond": 0.0, "equity": 0.0, "alternatives": 0.0}
    total_mv = 0.0
    unknown_class_mv = 0.0
    unclassified_assets: list[str] = []
    fixed_illiquid: dict[str, float] = {}
    for h in holdings:
        cls = class_map.get(h.get("asset_class"))
        mv = (float(h.get("quantity") or 0)) * (float((h.get("price") or {}).get("amount") or 0))
        total_mv += mv
        if not cls:
            unknown_class_mv += mv
            unclassified_assets.append(str(h.get("asset_id") or "（无ID）"))
            continue
        totals[cls] += mv
        if h.get("illiquid") and h.get("tradable") is False:
            fixed_illiquid[cls] = fixed_illiquid.get(cls, 0.0) + mv
    current_weights = {k: (v / total_mv) if total_mv > 0 else 0.0 for k, v in totals.items()}
    fixed_illiquid_weights = {k: (v / total_mv) for k, v in fixed_illiquid.items() if total_mv > 0 and v > 0}
    unclassified_ratio = (unknown_class_mv / total_mv) if total_mv > 0 else 0.0
    # FEAT-20261028-52 C1（R38/REQ-0019）：发行人/底层/可售权威输入——
    # 从持仓 payload 提取，供 SAA client_bound 求解构建 C1 约束（服务端权威）。
    asset_tradable: dict[str, bool] = {}
    asset_underlyings: dict[str, list[str]] = {}
    # FEAT-20261028-53（R39/C1-AUTHORITATIVE-EXPOSURE-AXIS）：类别级底层映射——
    # 求解轴是类别名（cash/bond/equity/alternatives），产品级 asset_id 键在
    # 类别轴上未命中会把真实底层敞口算成 0（评审反例：fund-pe-01→pe-company-x
    # 19.84% 被归零后仍输出 suboptimal 候选）。按类别聚合该类别内全部产品的
    # 底层并集（类别是产品集合的权威分组，不是均分或改名）；未知敞口不归零。
    class_underlyings: dict[str, list[str]] = {}
    # 类别可售标志：类别内任一持仓不可售则该类别含不可售成分（供展示/诊断；
    # 求解级可售判定仍由 fund 级锁定量与 asset_tradable 权威覆盖）
    class_tradable: dict[str, bool] = {}
    for h in holdings:
        aid = str(h.get("asset_id") or "")
        cls = class_map.get(h.get("asset_class"))
        if not aid:
            continue
        asset_tradable[aid] = bool(h.get("tradable", True))
        if cls is not None and not class_tradable.get(cls, True):
            class_tradable[cls] = False
        if cls is not None:
            class_tradable.setdefault(cls, True)
            if not bool(h.get("tradable", True)):
                class_tradable[cls] = False
        refs = h.get("underlying_refs")
        if isinstance(refs, list) and refs:
            asset_underlyings[aid] = [str(u) for u in refs]
            if cls is not None:
                merged = class_underlyings.setdefault(cls, [])
                for u in refs:
                    u_str = str(u)
                    if u_str not in merged:
                        merged.append(u_str)
    # FEAT-20261029-54（R40/C1-WEIGHTED-EXPOSURE）：产品→底层加权敞口矩阵。
    # R39 的 class_underlyings 只保留"类别内底层并集"，求解时按底层数量均分，
    # 丢失产品金额/锁定来源/穿透系数——同类加 1 万元异底层产品即把原 19.84%
    # 锁定敞口摊薄成 9.9%。本矩阵按产品市值加权（同底层跨产品直接合并），
    # 并单独输出锁定最低敞口（不可售持仓市值/组合市值，绝对量不随类别权重
    # 缩放）；产品多底层且无显式权重时标注假定均分，unknown_underlying 计入
    # 未知市值——不伪造、不冒充已核验。
    class_exposures: dict[str, dict] = {}
    locked_underlying_mv: dict[str, float] = {}
    for h in holdings:
        cls = class_map.get(h.get("asset_class"))
        if cls is None:
            continue
        aid = str(h.get("asset_id") or "")
        mv = (float(h.get("quantity") or 0)) * (float((h.get("price") or {}).get("amount") or 0))
        entry = class_exposures.setdefault(
            cls,
            {"market_value": 0.0, "underlyings": {}, "unknown_market_value": 0.0, "assumed_product_weighting": False},
        )
        entry["market_value"] += mv
        is_locked = bool(h.get("illiquid")) and h.get("tradable") is False
        refs = h.get("underlying_refs")
        explicit = h.get("underlying_weights")
        if h.get("unknown_underlying"):
            entry["unknown_market_value"] += mv
            continue
        if isinstance(refs, list) and refs:
            if isinstance(explicit, dict) and explicit:
                total_frac = sum(
                    float(v) for v in explicit.values() if isinstance(v, (int, float)) and not isinstance(v, bool)
                )
                contrib = {
                    str(u): mv * (float(f) / total_frac if total_frac > 0 else 0.0)
                    for u, f in explicit.items()
                    if isinstance(f, (int, float)) and not isinstance(f, bool)
                }
            else:
                # 产品内多底层且无系数：显式等权假定（标注，不当作已核验）；
                # 单底层不存在分摊歧义，不标假定。
                if len(refs) > 1:
                    entry["assumed_product_weighting"] = True
                share = mv / len(refs)
                contrib = {str(u): share for u in refs}
        else:
            # 无底层映射：底层即求解轴类别自身（与引擎 _underlying_weights 同口径；
            # 直投资产的"底层"是类别名，不是产品 ID——沿用既有 equity/bond 限额口径）
            contrib = {cls: mv}
        for u, amount in contrib.items():
            entry["underlyings"][u] = entry["underlyings"].get(u, 0.0) + amount
            if is_locked:
                locked_underlying_mv[u] = locked_underlying_mv.get(u, 0.0) + amount

    class_exposure_payload: dict[str, dict] = {}
    for cls, entry in class_exposures.items():
        class_mv = entry["market_value"]
        unknown_mv = entry["unknown_market_value"]
        fractions = {
            u: (amount / class_mv) for u, amount in entry["underlyings"].items() if class_mv > 0
        }
        if unknown_mv > 0:
            completeness = "unknown"
        elif entry["assumed_product_weighting"]:
            completeness = "assumed_equal_split"
        else:
            completeness = "complete"
        class_exposure_payload[cls] = {
            "source": "holdings",
            "as_of": row.as_of,
            "basis": "market_value",
            "version": "exposure-matrix-1",
            "market_value": class_mv,
            "unknown_market_value": unknown_mv,
            "completeness": completeness,
            "verified": completeness == "complete",
            "underlyings": {u: round(v, 12) for u, v in fractions.items()},
        }
    locked_underlying_exposure = {
        u: (amount / total_mv) for u, amount in locked_underlying_mv.items() if total_mv > 0 and amount > 0
    }

    # FEAT-20261020-13 §4.5：未知类别质量警示（含资产清单/金额/占比），不阻塞读取
    unclassified_warning = None
    if unknown_class_mv > 0:
        unclassified_warning = (
            f"存在未分类资产（{', '.join(unclassified_assets)}）："
            f"合计 {unknown_class_mv:.2f} 万元（占组合 {unclassified_ratio:.2%}），"
            "已保留进总市值但未计入类别权重；请补齐资产主数据分类"
        )

    structured: list[dict] = []
    unstructured: list[dict] = []
    asset_class_limits: dict[str, float] = {}
    illiquid_cap = 1.0
    cash_floor = 0.0
    for r in restrictions:
        key, value, status = r.get("key", ""), r.get("value", ""), r.get("status", "")
        binding = RESTRICTION_BINDINGS.get(key)
        pct = _parse_percent(value) if key != "existing_illiquid" else None
        entry = {"key": key, "text": value, "status": status, "binding": binding}
        if binding == "asset_class_cap" and pct is not None:
            asset_class_limits = {k: pct for k in ("cash", "bond", "equity", "alternatives")}
            entry["structured"] = {"type": "asset_class_cap", "cap": pct}
            structured.append(entry)
        elif binding == "illiquid_cap" and pct is not None:
            illiquid_cap = pct
            entry["structured"] = {"type": "illiquid_cap", "cap": pct}
            structured.append(entry)
        elif binding == "cash_floor" and pct is not None:
            cash_floor = pct
            entry["structured"] = {"type": "cash_floor", "floor": pct}
            structured.append(entry)
        elif binding == "existing_illiquid_note":
            entry["structured"] = {"type": "note", "resolved_by": "fixed_illiquid_weights"}
            structured.append(entry)
        else:
            entry["structured"] = None
            unstructured.append(entry)

    return {
        "client_id": client_id,
        "as_of": row.as_of,
        "holdings_as_of": row.as_of,
        "current_weights": current_weights,
        "fixed_illiquid_weights": fixed_illiquid_weights,
        "total_market_value": total_mv,
        "unknown_class_mv": unknown_class_mv,
        "unclassified_ratio": unclassified_ratio,
        "unclassified_warning": unclassified_warning,
        "constraints": {
            "asset_class_limits": asset_class_limits,
            "illiquid_cap": illiquid_cap,
            "cash_floor": cash_floor,
        },
        "c1_inputs": {
            "asset_tradable": asset_tradable,
            "asset_underlyings": asset_underlyings,
            "class_underlyings": class_underlyings,
            "class_tradable": class_tradable,
            # R40：加权敞口矩阵（类别→底层占比，按产品市值）+ 锁定最低敞口
            # （底层→组合占比，不可售持仓绝对值）+ 敞口版本/来源/核验状态。
            "class_exposures": class_exposure_payload,
            "locked_underlying_exposure": locked_underlying_exposure,
            "exposure_matrix_version": "exposure-matrix-1",
            "exposure_basis": "market_value",
        },
        "structured_restrictions": structured,
        "unstructured_restrictions": unstructured,
        "cost_assumptions": None,
        "note": "结构化约束由授权后端从画像限制条款与实际持仓生成；未结构化条款需业务确认后才能参与求解",
    }


@router.get("/api/clients/{client_id}/constraint-snapshot")
def get_client_constraint_snapshot(client_id: str, request: Request) -> dict:
    """客户约束快照（R03/F02）：授权后端从画像限制条款 + 实际持仓形成结构化约束。

    返回：结构化约束（参与求解）、当前组合权重（current_weights）、不可售非流动锁定
    （fixed_illiquid_weights）、未结构化条款清单、成本假设（无资料则 null=未计成本）
    及来源与核验状态。前端 SAA 页选择客户后必须先取本快照再求解。
    """
    principal = current_principal(request)
    check_permission(principal, "client:read")
    seed_reference_data()
    with db_session() as session:
        check_client_access(session, principal, client_id)  # G04：对象级授权
        return build_constraint_snapshot_data(session, client_id)


def _client_payload(row: ClientProfileRow) -> dict:
    import json

    return {
        "tenant_id": row.tenant_id,
        "client_id": row.client_id,
        "display_name": row.display_name,
        "data_mode": row.data_mode,
        "as_of": row.as_of,
        "source_mode": get_settings().data_mode,
        **json.loads(row.payload or "{}"),
    }


@router.get("/api/clients")
def list_clients(request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "client:read")
    seed_reference_data()
    with db_session() as session:
        accessible = set(filter_accessible_clients(session, principal))
        rows = (
            session.query(ClientProfileRow)
            .filter(
                ClientProfileRow.tenant_id == "demo-tenant",
                ClientProfileRow.client_id.in_(accessible) if accessible else False,
            )
            .all()
        )
        return {
            "items": [_client_payload(r) for r in rows],
            "source_mode": get_settings().data_mode,
            "as_of": rows[0].as_of if rows else None,
        }


@router.get("/api/clients/{client_id}")
def get_client(client_id: str, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "client:read")
    seed_reference_data()
    with db_session() as session:
        row = (
            session.query(ClientProfileRow)
            .filter(ClientProfileRow.tenant_id == "demo-tenant", ClientProfileRow.client_id == client_id)
            .first()
        )
        if row is None:
            raise NotFoundError(f"客户 {client_id} 不存在")
        check_client_access(session, principal, client_id)  # G04：对象级授权
        return _client_payload(row)


@router.get("/api/clients/{client_id}/holdings")
def get_client_holdings(client_id: str, request: Request) -> dict:
    """客户持仓（R02/UX03/05/06：当前组合权重与另类资产列表数据源）。

    G04：对象级授权；返回 as_of 与持仓 payload（含数量/价格/单位/可售/非流动标志）。
    """
    principal = current_principal(request)
    check_permission(principal, "client:read")
    seed_reference_data()
    with db_session() as session:
        row = (
            session.query(ClientProfileRow)
            .filter(ClientProfileRow.tenant_id == "demo-tenant", ClientProfileRow.client_id == client_id)
            .first()
        )
        if row is None:
            raise NotFoundError(f"客户 {client_id} 不存在")
        check_client_access(session, principal, client_id)  # G04：对象级授权
        holdings = (
            session.query(HoldingRow)
            .filter(HoldingRow.tenant_id == "demo-tenant", HoldingRow.client_id == client_id)
            .all()
        )
        import json

        return {
            "client_id": client_id,
            "as_of": row.as_of,
            "items": [json.loads(h.payload or "{}") for h in holdings],
        }


@router.get("/api/alerts")
def list_alerts(request: Request, client_id: str | None = None) -> dict:
    principal = current_principal(request)
    check_permission(principal, "alert:read")
    seed_reference_data()
    with db_session() as session:
        accessible = set(filter_accessible_clients(session, principal))
        if client_id:
            check_client_access(session, principal, client_id)  # G04：预警按客户对象过滤
        q = session.query(AlertRow).filter(AlertRow.tenant_id == "demo-tenant")
        if client_id:
            q = q.filter(AlertRow.client_id == client_id)
        else:
            q = q.filter(AlertRow.client_id.in_(accessible) if accessible else False)
        rows = q.all()
        import json

        # FEAT-20261028-52 W4：读回同源——流转证据字段（assignee/
        # verification_note 等）随清单透出，与 transition 写入同源。
        return {
            "items": [
                json.loads(r.payload or "{}")
                | {
                    "id": r.id,
                    "state": r.state,
                    "assignee": r.assignee,
                    "assigned_at": r.assigned_at,
                    "verification_note": r.verification_note,
                    "verified_at": r.verified_at,
                    "updated_at": r.updated_at,
                }
                for r in rows
            ]
        }
