"""客户 360 业务呈现层投影。

- build_business_summary：确定性业务摘要（summary_text + 逐条溯源 assertions），
  只读消费既有 State/证据裁决（query_states 同口径），LLM 只负责后续润色表达，
  不在此生成事实 ID/金融数值/核验状态。
- score_explain：确定性评分因子分解（factors/missing_fields/as_of），
  缺值不默认 0；与 compute_score 同一规则源。
- build_timeline：行为时间线聚合（结构化事件 + 纪要），三时间保留
  （occurred/received/state 生效）、speaker、合成标记、未知发生时间单列、
  稳定游标分页（按事件 id 游标，不假排序未知时间）。

权威链不变：本模块只读投影，不旁路 check_customer_access/query_states/
evaluate_consent；所有字段来自已裁决的 State/Evidence/Event 行。
"""

from __future__ import annotations

from datetime import datetime
from decimal import Decimal

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.db import models as m
from app.domain.scoring import RISK_ADJUST, TIER_BASE, compute_score
from app.security.authz import check_customer_access, redact_sensitive
from app.security.principal import PrincipalContext
from app.services.state_service import query_states

SUMMARY_METHOD_VERSION = "summary@v1"
SCORE_METHOD_VERSION = "score-tier-risk@v1"
TIMELINE_METHOD_VERSION = "timeline@v1"

# 断言名称中文映射——服务端权威 label，
# 前端"断言"列不再空白（与前端 stateKeyLabel 同口径；未映射键原样保留）。
STATE_KEY_LABELS = {
    "education_fund": "教育金",
    "retirement": "退休养老",
    "loan": "贷款融资",
    "wealth": "财富配置",
    "wealth_growth": "财富增值",
    "insurance_protection": "保险保障",
    "asset_allocation": "资产配置",
    "family_governance": "家族治理",
    "active_investor": "活跃投资者",
    "frequent_browser": "高频浏览",
    "dormant_user": "休眠用户",
    "big_spender": "大额消费",
    "channel_pref_mobile": "偏好移动渠道",
    "early_adopter": "尝新用户",
}


def state_key_label(state_key: str) -> str:
    """state_key → 中文可读名称（intent:/behavior: 前缀剥离后查表）。"""
    topic = state_key.split(":", 1)[-1] if ":" in state_key else state_key
    return STATE_KEY_LABELS.get(topic, state_key)


# 时间线默认游标分页
TIMELINE_PAGE_SIZE = 20
TIMELINE_MAX_PAGE = 100


def _require_customer_view(
    session: Session, principal: PrincipalContext, customer_id: str
) -> tuple[m.Subject, set[str]]:
    """统一客户门卫（不换出口扩权）：返回主体与裁剪字段集合。"""
    subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
    if subj is None:
        from app.core.errors import NotFoundError

        raise NotFoundError()
    decision = check_customer_access(
        principal,
        customer_owner=subj.owner,
        customer_org=subj.org,
        view="customer_service",
        purpose=principal.purpose,
    )
    if not decision.allow:
        from app.core.errors import NotFoundError

        raise NotFoundError()  # 与不存在同文案，避免资源枚举
    return subj, set(decision.pruned_fields or [])


def build_business_summary(
    session: Session,
    *,
    principal: PrincipalContext,
    customer_id: str,
    now: datetime,
    as_of: datetime | None = None,
) -> dict:
    """确定性业务摘要：逐条断言可追（state_id/evidence_ids/窗口/核验状态）。

    - 只纳入当前有效 State（同 query_states 默认视图口径：最新提交权威 +
      active/review_due + 窗口覆盖 as_of）；过期/撤回/被遮蔽旧版本不进当前摘要。
    - verified 证据 ≠ 已确认需求：verification 维度照实展示（inferred_valid
      就写"有效推断"，不称"已确认"）。
    - 无模型时给确定性摘要文本；陈旧投影（stale）可展示但标 stale。
    """
    now = to_utc(now)
    subj, pruned = _require_customer_view(session, principal, customer_id)

    result = query_states(
        session,
        principal=principal,
        customer_id=customer_id,
        view="customer_service",
        as_of=as_of,
        include_history=False,
        now=now,
    )

    assertions: list[dict] = []
    intent_topics: list[str] = []
    behavior_keys: list[str] = []
    attribute_keys: list[str] = []
    # 意图 C 独立时态窗口随行展示——intent state 的 evidence_ids 是
    # Evidence 表 ID（evd…）；按 (evidence_id, topic) 关联断言行（ast…），
    # 取最新一条作为该意图的 C 窗口来源（同证据多断言时 topic 已收敛意图键）。
    intent_pairs: set[tuple[str, str]] = set()
    for st in result.states:
        if st.state_type == "intent":
            topic = st.state_key.split(":", 1)[-1]
            intent_pairs.update((ev_id, topic) for ev_id in (st.evidence_ids or []))
    claim_windows: dict[tuple[str, str], dict] = {}
    if intent_pairs:
        claim_rows = (
            session.execute(
                select(m.Assertion)
                .where(
                    m.Assertion.customer_id == customer_id,
                    m.Assertion.evidence_id.in_([p[0] for p in intent_pairs]),
                )
                .order_by(m.Assertion.created_at.desc())
            )
            .scalars()
            .all()
        )
        for cr in claim_rows:
            key = (cr.evidence_id or "", cr.topic)
            if key in intent_pairs and key not in claim_windows:
                claim_windows[key] = {
                    "claim_valid_from": cr.valid_from.isoformat() if cr.valid_from else None,
                    "claim_valid_to": cr.valid_to.isoformat() if cr.valid_to else None,
                    "claim_known_from": cr.known_from.isoformat() if cr.known_from else None,
                    "claim_known_to": cr.known_to.isoformat() if cr.known_to else None,
                    # 旧行 NULL→未知/迁移来源标注（不回填历史）
                    "claim_window_source": "migrated_unknown" if cr.valid_from is None else "extracted",
                }
    for st in result.states:
        item = {
            # 前后端同一 DTO 字段——state_type（前端 stateTypeLabel
            # 消费 state_type，不再只给 kind 造成"层"空列）。
            "kind": st.state_type,
            "state_type": st.state_type,
            # 断言名称 label——服务端权威中文映射，前端"断言"列
            # 读 row.label（此前只给 state_key 造成列空白）。
            "label": state_key_label(st.state_key),
            "subject_id": customer_id,
            "state_id": st.state_id,
            "claim_id": None,
            "evidence_ids": list(st.evidence_ids or []),
            "valid_from": st.valid_from.isoformat() if st.valid_from else None,
            "valid_to": st.valid_to.isoformat() if st.valid_to else None,
            "verification_status": st.verification,
            "state_key": st.state_key,
            "status": st.status,
            "reason": st.reason,
        }
        # 意图断言附 C 独立四窗口（C 到期≠S 到期，两窗口并存可分别读出）
        if st.state_type == "intent":
            topic = st.state_key.split(":", 1)[-1]
            matched = next(
                (claim_windows[(ev_id, topic)] for ev_id in (st.evidence_ids or []) if (ev_id, topic) in claim_windows),
                None,
            )
            if matched is not None:
                item.update(matched)
            else:
                item.update(
                    {
                        "claim_valid_from": None,
                        "claim_valid_to": None,
                        "claim_known_from": None,
                        "claim_known_to": None,
                        "claim_window_source": "migrated_unknown",
                    }
                )
        if pruned:
            item = redact_sensitive(item, pruned)
        assertions.append(item)
        if st.state_type == "intent":
            intent_topics.append(st.state_key.split(":", 1)[-1])
        elif st.state_type == "behavior":
            behavior_keys.append(st.state_key)
        else:
            attribute_keys.append(st.state_key)

    # 陈旧标志：最新投影 stale=true 时摘要标 stale，不阻止展示但不得作为
    # 当前建议依据（NBA/资格链各自实时重验，不消费本摘要）。
    proj = session.execute(
        select(m.ProfileProjection)
        .where(m.ProfileProjection.customer_id == customer_id)
        .order_by(m.ProfileProjection.generation.desc())
        .limit(1)
    ).scalar_one_or_none()
    stale = bool(proj.stale) if proj is not None else False
    projection_generation = proj.generation if proj is not None else None
    input_revision = proj.input_revision if proj is not None else ""

    # 确定性摘要文本（无模型路径）：只陈述已裁决事实与缺数据
    topic_labels = "、".join(sorted(intent_topics)) if intent_topics else "无当前有效意图"
    missing: list[str] = []
    if subj.aum is None:
        missing.append("aum")
    if subj.aum is not None and subj.aum_data_date is None:
        missing.append("aum_data_date")
    # 与 /score 同一缺数合同——compute_score None（任一因子缺失/字典外）
    # 时显示"无法计算"，字典外值同样不产生默认分。
    score = compute_score(subj)
    score_text = f"规则评分 {score}" if score is not None else "规则评分：缺官方分层/风险等级，无法计算"
    summary_text = (
        f"{subj.display_name}（{subj.official_tier or '未分层'}，风险 {subj.official_risk_level or '未知'}）："
        f"当前有效意图 {topic_labels}；{score_text}；"
        f"当前有效状态共 {len(result.states)} 条（意图 {len(intent_topics)}、行为 {len(behavior_keys)}、"
        f"属性 {len(attribute_keys)}）。"
        + ("；存在缺数据字段：" + "、".join(missing) if missing else "")
        + "。摘要由服务端确定性规则生成，逐条断言可溯源；不代表已核验需求。"
    )

    notes: list[str] = []
    if pruned:
        notes.append("sensitive_fields_pruned")
    if as_of is not None:
        notes.append("as_of=业务时点回放：按当时有效业务窗口返回版本；权限仍按当前查询主体裁决")
    if stale:
        notes.append("stale=最近投影标记陈旧：可展示但不得作为当前建议依据")

    return {
        "customer_id": customer_id,
        "summary_text": summary_text,
        "assertions": assertions,
        "verification_note": "verified 证据不等于已确认需求；核验维度按 State.verification 照实展示",
        "missing_fields": missing,
        "method_version": SUMMARY_METHOD_VERSION,
        "as_of": (as_of or now).isoformat(),
        "policy_version": result.policy_version,
        "derivation_version": result.derivation_version,
        "input_revision": input_revision,
        "projection_generation": projection_generation,
        "stale": stale,
        "generated_at": now.isoformat(),
        "notes": notes,
    }


def score_explain(
    session: Session,
    *,
    principal: PrincipalContext,
    customer_id: str,
    now: datetime,
    as_of: datetime | None = None,
) -> dict:
    """确定性评分解释：分项之和与总分关系可验证；缺值不默认 0。

    factors：tier_base（官方分层基础分）+ risk_adjust（风险等级调整），
    与 compute_score 同一 TIER_BASE/RISK_ADJUST 表；缺官方分层/风险等级
    时该因子不产生贡献且计入 missing_fields，不默认 0。
    启发式分只标"规则评分"（score_type=rule）。
    """
    now = to_utc(now)
    subj, pruned = _require_customer_view(session, principal, customer_id)

    factors: list[dict] = []
    missing_fields: list[str] = []
    total = Decimal("0")

    tier = subj.official_tier or ""
    if tier:
        base = TIER_BASE.get(tier)
        if base is not None:
            factors.append(
                {
                    "code": "tier_base",
                    "value": str(base),
                    "contribution": str(base),
                    "label": f"官方分层 {tier}",
                    "evidence_refs": ["subject.official_tier"],
                    "window": None,
                }
            )
            total += base
        else:
            missing_fields.append("official_tier_unknown_value")
    else:
        missing_fields.append("official_tier")

    risk = subj.official_risk_level or ""
    if risk:
        adjust = RISK_ADJUST.get(risk)
        if adjust is not None:
            factors.append(
                {
                    "code": "risk_adjust",
                    "value": str(adjust),
                    "contribution": str(adjust),
                    "label": f"风险等级 {risk} 调整",
                    "evidence_refs": ["subject.official_risk_level"],
                    "window": None,
                }
            )
            total += adjust
        else:
            missing_fields.append("official_risk_level_unknown_value")
    else:
        missing_fields.append("official_risk_level")

    # compute_score 同一缺数合同——任一因子缺失即不可计算（value=None），
    # 不以默认分冒充；限幅说明只在真发生限幅（computed 非 None 且 ≠ 分项和）时出现。
    computed = compute_score(subj)
    clamped = computed is not None and computed != total
    notes: list[str] = []
    if computed is None:
        notes.append("官方分层/风险等级缺失或字典外，规则评分不可计算（不采用无依据默认分）")
    elif clamped:
        notes.append("总分经 0~100 限幅，分项之和为 " + str(total))
    if missing_fields:
        notes.append("缺值不默认 0，如实列入 missing_fields")

    result = {
        "customer_id": customer_id,
        "score_type": "rule",
        "score_type_label": "规则评分",
        "value": str(computed) if computed is not None else None,
        "scale": "0-100",
        "method_version": SCORE_METHOD_VERSION,
        "factors": factors,
        "missing_fields": missing_fields,
        "as_of": (as_of or now).isoformat(),
        "generated_at": now.isoformat(),
        "notes": notes,
        # 前后端同一 DTO 字段——note（前端读 note，notes 数组保留）
        "note": "；".join(notes) if notes else "规则评分（tier_base + risk_adjust）；缺值不默认 0",
    }
    if pruned:
        result = redact_sensitive(result, pruned)
    return result


def build_timeline(
    session: Session,
    *,
    principal: PrincipalContext,
    customer_id: str,
    now: datetime,
    limit: int = TIMELINE_PAGE_SIZE,
    cursor: str | None = None,
) -> dict:
    """行为时间线：结构化事件 + 纪要聚合，三时间保留，游标分页。

    - 三时间：occurred_at（业务发生）、received_at（系统接收）、
      state_valid_from（关联当前有效 State 的生效窗口起点；无关联为 null）。
    - 未知发生时间单列（unknown_occurred 区段），不与已知时间混合假排序。
    - 游标分页：按 event.id 字典序游标（稳定，不依赖时间排序）。
    - speaker：conversation 类事件 payload.speaker 照实展示（assistant/
      third_party 陈述不归客户本人）。
    - 合成标记：raw 来源即系统内合成演示数据（seed/demo）标 synthetic=true，
      与正式流程 is_drill 两维独立。
    """
    now = to_utc(now)
    subj, pruned = _require_customer_view(session, principal, customer_id)

    limit = max(1, min(int(limit or TIMELINE_PAGE_SIZE), TIMELINE_MAX_PAGE))

    q = select(m.Event).where(m.Event.customer_id == customer_id)
    if cursor:
        q = q.where(m.Event.id < cursor)
    # 游标仍按 event.id 字典序（稳定分页键），返回行按业务发生时间
    # 倒序（occurred_at 为 NULL 的行不混入 items，走 unknown_occurred 单列），
    # 页内排序口径显式可解释。
    rows = list(session.execute(q.order_by(m.Event.id.desc()).limit(limit + 1)).scalars().all())
    has_more = len(rows) > limit
    rows = rows[:limit]
    next_cursor = rows[-1].id if rows and has_more else None

    # 关联当前有效 State 的窗口起点（state 生效时间）
    state_result = query_states(
        session,
        principal=principal,
        customer_id=customer_id,
        view="customer_service",
        as_of=None,
        include_history=False,
        now=now,
    )
    valid_from_by_evidence: dict[str, str] = {}
    for st in state_result.states:
        vf = st.valid_from.isoformat() if st.valid_from else None
        for eid in st.evidence_ids or []:
            if eid:
                valid_from_by_evidence[eid] = vf or ""

    items: list[dict] = []
    unknown_occurred: list[dict] = []
    for ev in rows:
        speaker = str((ev.payload or {}).get("speaker", "") or "") or None
        synthetic = ev.source_namespace in {"seed", "demo", "seed_relation"} or bool((ev.payload or {}).get("demo"))
        item = {
            "event_id": ev.id,
            "event_type": ev.event_type,
            "source_namespace": ev.source_namespace,
            "channel": ev.channel or None,
            "speaker": speaker,
            "occurred_at": ev.occurred_at.isoformat() if ev.occurred_at else None,
            "received_at": ev.received_at.isoformat() if ev.received_at else None,
            "state_valid_from": valid_from_by_evidence.get(ev.evidence_id or "") or None,
            "is_marketing": bool(ev.is_marketing),
            "synthetic": synthetic,
            "evidence_id": ev.evidence_id,
            "recompute_status": ev.recompute_status,
            # 前后端同一 DTO 字段——raw_text/amount/currency
            # （前端"内容"列读 raw_text；交易金额在 payload）
            "raw_text": ev.raw_text or "",
            "amount": (ev.payload or {}).get("amount"),
            "currency": (ev.payload or {}).get("currency"),
        }
        if pruned:
            item = redact_sensitive(item, pruned)
        if ev.occurred_at is None:
            unknown_occurred.append(item)
        else:
            items.append(item)

    # 页内按业务发生时间倒序（同刻按 event.id 稳定）
    items.sort(key=lambda x: (x["occurred_at"] or "", x["event_id"]), reverse=True)

    return {
        "customer_id": customer_id,
        "items": items,
        "unknown_occurred": unknown_occurred,
        "unknown_occurred_note": "发生时间未知的事件单列，不与已知时间混合排序" if unknown_occurred else "",
        "limit": limit,
        "next_cursor": next_cursor,
        "has_more": has_more,
        "method_version": TIMELINE_METHOD_VERSION,
        "as_of": now.isoformat(),
        "note": "三时间分离：occurred_at=业务发生 / received_at=系统接收 / state_valid_from=关联状态生效；"
        "页内按业务发生时间倒序（未知发生时间单列不参与排序）；分页游标按 event.id 稳定",
    }
