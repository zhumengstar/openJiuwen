# -*- coding: utf-8 -*-
"""Reference/Mock 种子数据（REQ-0015：reference 模式 = 固定参考，显式标识）。"""
from __future__ import annotations

import json
from typing import Any

from . import skill_paths
from .db import AlertRow, ClientAccess, ClientProfileRow, HoldingRow, db_session

SEEDED = False

REF_AS_OF = "2026-10-01T00:00:00+08:00"


def _load_skill_asset(skill: str, filename: str) -> dict[str, Any]:
    """读取 Skill 自带的参考数据（Anthropic Skill 布局：``assets/`` 放素材）。

    FEAT-20261029-55 L6：Mock/参考数据随核心 Skill 分发，宿主只保留加载与落库逻辑。
    """
    path = skill_paths.skill_dir(skill) / "assets" / filename
    if not path.is_file():
        raise FileNotFoundError(
            f"参考数据缺失：{path}。Skill 应自包含 assets/{filename}；"
            f"若使用外部 Skill 包（{skill_paths.SKILLS_DIR_ENV}），请确认包内包含该文件。"
        )
    return json.loads(path.read_text(encoding="utf-8"))


# 客户画像随「客户信息完整性」Skill 分发
REFERENCE_CLIENTS: list[dict[str, Any]] = _load_skill_asset(
    "client-information-completeness", "reference-clients.json"
)["clients"]

# 持仓随「组合持仓穿透」Skill 分发（客户B 非流动性≈39.6%，约束冲突演示；
# 总市值 1010 = 现金100+固收510+另类400；现金行必须带 asset_class，不能被聚合器漏计）
REFERENCE_HOLDINGS: list[dict[str, Any]] = _load_skill_asset(
    "portfolio-holdings-lookthrough", "reference-holdings.json"
)["holdings"]

# 告警随「流动性告警分诊」Skill 分发
REFERENCE_ALERTS: list[dict[str, Any]] = _load_skill_asset(
    "liquidity-alert-triage", "reference-alerts.json"
)["alerts"]


def seed_reference_data() -> None:
    """幂等写入 reference 种子（reference 模式固定参考数据，REQ-0015）。

    FEAT-20261020-11（R04 §6.4）：逐表回填而非全有全无——
    旧库已有 ClientProfileRow 但缺 ClientAccess 授权行时（R04 观察到 reviewer01 授权 0），
    启动时自动补齐合成客户对 reviewer/expert/publisher 的显式授权，不删既有数据。
    """
    global SEEDED
    if SEEDED:
        return
    with db_session() as session:
        existing_clients = {(r.tenant_id, r.client_id) for r in session.query(ClientProfileRow).all()}
        for c in REFERENCE_CLIENTS:
            if (c["tenant_id"], c["client_id"]) not in existing_clients:
                session.add(
                    ClientProfileRow(
                        id=f"{c['tenant_id']}:{c['client_id']}",
                        tenant_id=c["tenant_id"],
                        client_id=c["client_id"],
                        display_name=c["display_name"],
                        data_mode=c["data_mode"],
                        as_of=c["as_of"],
                        payload=json.dumps({"profile": c["profile"]}, ensure_ascii=False),
                    )
                )
        # G04：种子合成客户对 reviewer/expert/publisher 显式授权（演示基线）；
        # 新建客户默认无授权，需要显式 grant_client_access。
        existing_access = {(r.tenant_id, r.client_id, r.role) for r in session.query(ClientAccess).all()}
        for c in REFERENCE_CLIENTS:
            for role in ("reviewer", "expert", "publisher"):
                key = (c["tenant_id"], c["client_id"], role)
                if key not in existing_access:
                    session.add(
                        ClientAccess(
                            tenant_id=c["tenant_id"],
                            client_id=c["client_id"],
                            role=role,
                            granted_by="seed"))
        existing_holdings = {(r.tenant_id, r.client_id, r.asset_id) for r in session.query(HoldingRow).all()}
        for h in REFERENCE_HOLDINGS:
            key = ("demo-tenant", h["client_id"], h["asset_id"])
            if key not in existing_holdings:
                session.add(
                    HoldingRow(
                        id=f"demo-tenant:{h['client_id']}:{h['asset_id']}",
                        tenant_id="demo-tenant",
                        client_id=h["client_id"],
                        account_id=h["account_id"],
                        asset_id=h["asset_id"],
                        payload=json.dumps(h, ensure_ascii=False),
                        as_of=REF_AS_OF,
                    )
                )
        # R08 §3.4（R07§4.4）：运行库数据修订——只升级"明确版本的合成 seed 记录"
        # （demo-tenant + seed 资产 + 数量/价格与 seed 版本一致且缺 asset_class 的行），
        # 补齐 asset_class；不覆盖真实/人工数据（人工改动行数量价格不同，不匹配），
        # 幂等可重放、有审计（audit seed.upgrade）。不清库、不删数据。
        upgraded = []
        for h in REFERENCE_HOLDINGS:
            rows = (
                session.query(HoldingRow)
                .filter(
                    HoldingRow.tenant_id == "demo-tenant",
                    HoldingRow.client_id == h["client_id"],
                    HoldingRow.asset_id == h["asset_id"],
                )
                .all()
            )
            for r in rows:
                try:
                    payload = json.loads(r.payload or "{}")
                except Exception:  # noqa: BLE001
                    continue
                seed_qty = float(h.get("quantity") or 0)
                seed_price = float((h.get("price") or {}).get("amount") or 0)
                old_qty = float(payload.get("quantity") or 0)
                old_price = float((payload.get("price") or {}).get("amount") or 0)
                unclassified = not payload.get("asset_class") and bool(h.get("asset_class"))
                qty_same = abs(old_qty - seed_qty) < 1e-9
                price_same = abs(old_price - seed_price) < 1e-9
                if unclassified and qty_same and price_same:
                    payload["asset_class"] = h["asset_class"]
                    r.payload = json.dumps(payload, ensure_ascii=False)
                    session.add(r)
                    upgraded.append(f"{r.id}→{h['asset_class']}")
        if upgraded:
            from .auth import audit as _audit

            for u in upgraded:
                _audit(
                    session,
                    actor="seed-upgrade",
                    action="seed.upgrade",
                    entity_type="holding",
                    entity_id=u.split("→")[0],
                    new_ref=u.split("→")[1],
                    reason="R08 运行库合成 seed 记录幂等升级（补 asset_class）")
        existing_alerts = {r.id for r in session.query(AlertRow).all()}
        for a in REFERENCE_ALERTS:
            if a["id"] not in existing_alerts:
                session.add(
                    AlertRow(
                        id=a["id"],
                        tenant_id="demo-tenant",
                        client_id=a["client_id"],
                        category=a["category"],
                        severity=a["severity"],
                        state=a["state"],
                        data_cutoff=a["data_cutoff"],
                        rule_version=a["rule_version"],
                        payload=json.dumps(a, ensure_ascii=False),
                    )
                )
        session.commit()
    SEEDED = True
