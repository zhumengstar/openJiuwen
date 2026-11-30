"""治理词典与目录初始化。"""

from __future__ import annotations

from datetime import UTC, datetime

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.ids import short_hash
from app.db import models as m

DEFAULT_PREDICATES = [
    {
        "predicate": "father_of",
        "label_cn": "父亲",
        "direction": "directed",
        "inverse": "child_of",
        "allowed_subject_types": ["PERSON"],
        "allowed_fields": ["display_name"],
        "sensitivity": "medium",
        "requires_evidence": True,
        "requires_verification": True,
    },
    {
        "predicate": "child_of",
        "label_cn": "子女",
        "direction": "directed",
        "inverse": "father_of",
        "allowed_subject_types": ["PERSON"],
        "allowed_fields": ["display_name"],
        "sensitivity": "medium",
        "requires_evidence": True,
        "requires_verification": True,
    },
    {
        "predicate": "spouse_of",
        "label_cn": "配偶",
        "direction": "undirected",
        "inverse": "spouse_of",
        "allowed_subject_types": ["PERSON"],
        "allowed_fields": ["display_name"],
        "sensitivity": "sensitive",
        "requires_evidence": True,
        "requires_verification": True,
    },
    {
        "predicate": "owns_equity_of",
        "label_cn": "持股",
        "direction": "directed",
        "inverse": "held_by",
        "allowed_subject_types": ["PERSON", "LEGAL_ENTITY", "LEGAL_ARRANGEMENT"],
        "allowed_fields": ["ratio", "control_type", "valuation"],
        "sensitivity": "high",
        "requires_evidence": True,
        "requires_verification": True,
    },
    {
        "predicate": "employed_by",
        "label_cn": "任职于",
        "direction": "directed",
        "inverse": "employs",
        "allowed_subject_types": ["PERSON"],
        "allowed_fields": ["role", "tenure_from", "tenure_to"],
        "sensitivity": "low",
        "requires_evidence": True,
        "requires_verification": False,
    },
    {
        "predicate": "trustee_of",
        "label_cn": "受托角色",
        "direction": "directed",
        "inverse": "has_trustee",
        "allowed_subject_types": ["PERSON", "ORGANIZATION"],
        "allowed_fields": ["role"],
        "sensitivity": "high",
        "requires_evidence": True,
        "requires_verification": True,
    },
    {
        "predicate": "guarantees",
        "label_cn": "担保",
        "direction": "directed",
        "inverse": "guaranteed_by",
        "allowed_subject_types": ["PERSON", "LEGAL_ENTITY"],
        "allowed_fields": ["amount", "currency"],
        "sensitivity": "high",
        "requires_evidence": True,
        "requires_verification": True,
    },
    {
        "predicate": "refers",
        "label_cn": "推荐",
        "direction": "directed",
        "inverse": "referred_by",
        "allowed_subject_types": ["PERSON", "ORGANIZATION"],
        "allowed_fields": ["channel"],
        "sensitivity": "low",
        "requires_evidence": True,
        "requires_verification": False,
    },
    # Account/Asset/Contract/ContactPoint
    # 对象连接谓词——对象主体与 ProfessionalParty（人/组织角色）的连接。
    # 允许主体端为 PERSON/ORGANIZATION/LEGAL_ENTITY，对象端为对应对象类型。
    # 合法组合 = (主体端类型 + 对象端类型) 均落在 allowed_subject_types 内。
    {
        "predicate": "owns_account",
        "label_cn": "持有账户",
        "direction": "directed",
        "inverse": "account_held_by",
        "allowed_subject_types": ["PERSON", "ORGANIZATION", "LEGAL_ENTITY", "ACCOUNT"],
        "allowed_fields": ["account_type", "currency", "balance", "status"],
        "sensitivity": "high",
        "requires_evidence": True,
        "requires_verification": True,
    },
    {
        "predicate": "holds_asset",
        "label_cn": "持有资产",
        "direction": "directed",
        "inverse": "asset_held_by",
        "allowed_subject_types": ["PERSON", "ORGANIZATION", "LEGAL_ENTITY", "LEGAL_ARRANGEMENT", "ASSET"],
        "allowed_fields": ["asset_type", "valuation", "currency", "valuation_date"],
        "sensitivity": "high",
        "requires_evidence": True,
        "requires_verification": True,
    },
    {
        "predicate": "party_to_contract",
        "label_cn": "合同当事方",
        "direction": "directed",
        "inverse": "has_party",
        "allowed_subject_types": ["PERSON", "ORGANIZATION", "LEGAL_ENTITY", "CONTRACT"],
        "allowed_fields": ["role", "signed_at", "expires_at", "status"],
        "sensitivity": "high",
        "requires_evidence": True,
        "requires_verification": True,
    },
    {
        "predicate": "reachable_at",
        "label_cn": "联系方式归属",
        "direction": "directed",
        "inverse": "reaches",
        "allowed_subject_types": ["PERSON", "ORGANIZATION", "CONTACT_POINT"],
        "allowed_fields": ["channel", "verified", "last_contacted_at"],
        "sensitivity": "sensitive",
        "requires_evidence": False,
        "requires_verification": True,
    },
]

DEFAULT_POLICIES = [
    {
        "policy_id": "intent_ttl",
        "version": 1,
        "name": "意图状态 TTL 政策",
        "kind": "intent_ttl",
        "params": {"ttl_days": 30, "review_ttl_days": 14},
        "status": "active",
    },
    {
        "policy_id": "R-NBA-score",
        "version": 1,
        "name": "NBA 评分门槛政策",
        "kind": "score_gate",
        "params": {"threshold": 55, "generation": 1},
        "status": "active",
    },
]


def ensure_catalog(session: Session, now: datetime) -> None:
    now = now.astimezone(UTC)
    for spec in DEFAULT_PREDICATES:
        existing_predicate = session.execute(
            select(m.Predicate).where(m.Predicate.predicate == spec["predicate"])
        ).scalar_one_or_none()
        if existing_predicate is None:
            session.add(m.Predicate(id=f"pred_{spec['predicate']}", version=1, status="active", created_at=now, **spec))
    for spec in DEFAULT_POLICIES:
        existing_policy = session.execute(
            select(m.RulePolicy).where(
                m.RulePolicy.policy_id == spec["policy_id"], m.RulePolicy.version == spec["version"]
            )
        ).scalar_one_or_none()
        if existing_policy is None:
            session.add(
                m.RulePolicy(
                    id=f"pol_{spec['policy_id']}_v{spec['version']}",
                    content_hash=short_hash(str(spec)),
                    owner="governance",
                    approved_by="governance",
                    created_at=now,
                    **spec,
                )
            )
    session.flush()
