"""显式合成 seed（REQ-0059、REQ-0066、REQ-0071）。

- 与迁移/启动分离；启动不自动补种。
- 覆盖：个人需求变化、家庭授权撤回、企业/法律安排、关系争议、正式行动闭环。
- 时间可控，不靠每日随机补 seed。
- 客户/法人/关系/授权数据来自 `app/data/demo_seed.json`（数据文件驱动），
  本模块不持有姓名、机构、证件号等字面量；其中的手机号为脱敏值，完整演示
  手机号只由本地不入库的 `scripts/init_demo_db_local.py` 初始化时回填。
"""

from __future__ import annotations

from datetime import UTC, datetime, timedelta
from decimal import Decimal

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.ids import new_id
from app.db import models as m
from app.domain.enums import ClaimStatus, InformationClass
from app.services.catalog import ensure_catalog
from app.services.demo_data import demo_seed, demo_users

SEED_BASE = datetime(2026, 10, 16, 1, 0, tzinfo=UTC)  # 2026-10-16 09:00 北京


def seed_accounts(session: Session, now: datetime | None = None) -> int:
    """把演示登录账号写入 demo_accounts（幂等：已存在则跳过）。"""
    now = now or SEED_BASE
    existing = set(session.execute(select(m.DemoAccount.username)).scalars().all())
    added = 0
    for username, spec in demo_users().items():
        if username in existing:
            continue
        session.add(
            m.DemoAccount(
                username=username,
                roles=list(spec["roles"]),
                org=spec["org"],
                owner_scope=list(spec["owner_scope"]),
                display=spec["display"],
                status="active",
                created_at=now,
                updated_at=now,
            )
        )
        added += 1
    session.flush()
    return added


def seed_all(session: Session, *, now: datetime | None = None, reset: bool = False) -> dict:
    now = now or SEED_BASE
    if reset:
        for table in reversed(m.Base.metadata.sorted_tables):
            session.execute(table.delete())
        session.flush()

    ensure_catalog(session, now)
    accounts = seed_accounts(session, now)

    existing = session.execute(select(m.Subject).where(m.Subject.subject_type == "PERSON")).scalars().all()
    if existing:
        return {"seeded": False, "customers": len(existing), "accounts": accounts}

    data = demo_seed()
    org = data.get("org", "")
    workflow = data["workflow"]

    persons: list[m.Subject] = []
    links: list[m.IdentityLink] = []
    for item in data["customers"]:
        subj = m.Subject(
            id=item["id"],
            subject_type="PERSON",
            display_name=item["display_name"],
            name_lower=item["display_name"].lower(),
            tenant="default",
            org=org,
            owner=item["owner"],
            gender=item["gender"],
            city=item["city"],
            official_risk_level=item["risk_level"],
            official_tier=item["tier"],
            aum=Decimal(item["aum"]),
            aum_currency="CNY",
            aum_data_date=now - timedelta(days=1),
            status="active",
            version=1,
            created_at=now,
            updated_at=now,
            extra={"demo": True},
        )
        session.add(subj)
        persons.append(subj)
        # 多渠道身份
        links.append(
            m.IdentityLink(
                id=new_id("idn"),
                subject_id=item["id"],
                id_type="id_card",
                id_value=item["id_card"],
                source="core_banking",
                confirmed=True,
                tenant="default",
                created_at=now,
            )
        )
        links.append(
            m.IdentityLink(
                id=new_id("idn"),
                subject_id=item["id"],
                id_type="mobile",
                id_value=item["mobile"],
                source="crm",
                confirmed=True,
                tenant="default",
                created_at=now,
            )
        )
    session.flush()  # 先落主体，满足 identity_links 外键
    session.add_all(links)
    session.flush()

    # 企业主体 + 法律安排（信托）
    legal_subjects: list[m.Subject] = []
    for ent in data["legal_entities"]:
        legal_subjects.append(
            m.Subject(
                id=ent["id"],
                subject_type="LEGAL_ENTITY",
                display_name=ent["display_name"],
                name_lower=ent["display_name"].lower(),
                tenant="default",
                org=org,
                owner=ent["owner"],
                official_tier=ent.get("official_tier"),
                status="active",
                created_at=now,
                updated_at=now,
                extra={**ent.get("extra", {}), "demo": True},
            )
        )
    for arr in data["legal_arrangements"]:
        legal_subjects.append(
            m.Subject(
                id=arr["id"],
                subject_type="LEGAL_ARRANGEMENT",
                display_name=arr["display_name"],
                name_lower=arr["display_name"].lower(),
                tenant="default",
                org=org,
                owner=arr["owner"],
                status="active",
                created_at=now,
                updated_at=now,
                extra={**arr.get("extra", {}), "demo": True},
            )
        )
    session.add_all(legal_subjects)
    session.flush()

    # 关系主张（含配偶/子女/父亲、一条争议、持股与信托）
    for rel in data["relations"]:
        _claim(
            session,
            rel["subject_id"],
            rel["predicate"],
            rel["object_id"],
            now,
            status=rel["status"],
            verified=rel["verified"],
            qualifiers=rel.get("qualifiers"),
            predicate_label=rel.get("predicate_label"),
            reverse=rel.get("reverse", False),
            workflow=workflow,
        )

    # 同意：家庭 data_share、营销、care（r003/X-CONSENT-ACTION-SCOPE）
    for cns in data["consents"]:
        session.add(
            m.Consent(
                id=new_id("cns"),
                subject_id=cns["subject_id"],
                recipient=cns["recipient"],
                purpose=cns["purpose"],
                action_scope=cns["action_scope"],
                status=cns["status"],
                valid_from=now + timedelta(days=cns["valid_from_days"]),
                valid_to=now + timedelta(days=cns["valid_to_days"]),
                granted_at=now + timedelta(days=cns["granted_at_days"]),
                source="branch",
                version=1,
                created_at=now,
            )
        )

    session.flush()
    subject_count = len(persons) + len(legal_subjects)
    return {"seeded": True, "customers": len(persons), "subjects": subject_count}


def _claim(
    session: Session,
    subject_id: str,
    predicate: str,
    object_id: str,
    now: datetime,
    *,
    status: str,
    verified: bool,
    workflow: dict,
    qualifiers: dict | None = None,
    predicate_label: str | None = None,
    reverse: bool = False,
) -> m.RelationshipClaim:
    if reverse and predicate_label:
        predicate = predicate_label
    pred = session.execute(select(m.Predicate).where(m.Predicate.predicate == predicate)).scalar_one_or_none()
    submitter = workflow["claim_submitter"]
    # 需要证据
    ev = m.Evidence(
        id=new_id("evd"),
        customer_id=subject_id,
        source_namespace="seed_relation",
        source_version=1,
        content_hash="seed",
        quote_text=f"{subject_id} --{predicate}--> {object_id}",
        occurred_at=now - timedelta(days=5),
        received_at=now,
        owner=workflow["evidence_owner"],
        purpose="customer_service",
        custodian="cdp-app",
        verified=verified,
        created_at=now,
    )
    session.add(ev)
    claim = m.RelationshipClaim(
        id=new_id("clm"),
        subject_id=subject_id,
        predicate=predicate,
        object_id=object_id,
        qualifiers=qualifiers or {},
        information_class=InformationClass.DISPUTED.value
        if status == ClaimStatus.DISPUTED.value
        else InformationClass.FACT.value,
        status=status,
        evidence_id=ev.id,
        submitted_by=submitter,
        verified_by=workflow["claim_verifier"] if verified else "",
        verified_at=now if verified else None,
        owner=submitter,
        share_with=[],
        sensitivity=(pred.sensitivity if pred else "low"),
        valid_from=now - timedelta(days=5),
        valid_to=None,
        known_from=now - timedelta(days=5),
        detail="synthetic seed relation",
        created_at=now,
        updated_at=now,
    )
    session.add(claim)
    return claim


def demo_events(session: Session, *, dry_run: bool = False) -> list[dict]:
    """可展示的价值样本模板（不含真实写入）。"""
    return [
        {"customer": "cust001", "text": "我想给孩子准备教育金，孩子明年上小学", "type": "conversation"},
        {"customer": "cust001", "text": "我不需要教育金产品的介绍", "type": "conversation"},
        {"customer": "cust002", "text": "我希望做养老规划", "type": "conversation"},
        {"customer": "cust009", "text": "想了解一下资产配置", "type": "conversation"},
    ]
