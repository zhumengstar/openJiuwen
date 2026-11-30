"""NBA 与正式行动闭环。"""

from __future__ import annotations

from datetime import UTC, datetime, timedelta
from decimal import Decimal

from sqlalchemy import func, select, update
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.core.errors import ConflictError, ForbiddenError, NotFoundError, UnprocessableEntityError
from app.core.ids import new_id
from app.db import models as m
from app.domain.enums import ActionStatus, StateStatus
from app.domain.policies import score_policy_from_row, select_active_policy
from app.domain.qualification import evaluate_action_qualification, evaluate_contract
from app.schemas.dto import ActionCreate
from app.security.authz import check_customer_access
from app.security.consent import evaluate_consent
from app.security.principal import ROLE_ADMIN, ROLE_LEAD, ROLE_RM, PrincipalContext
from app.services.audit import audit

BASIS_KINDS = {"intent", "attribute", "behavior", "metric", "unverified_legacy"}

# 业务类型必备依据：服务端强制合同，不由客户端自由省略）
# marketing/outbound_marketing：必须有意图依据（intent basis）；
# care/service/customer_service：合法无意图照护任务，不强制意图，但必须给出依据说明之一。
REQUIRED_BASIS_BY_ACTION: dict[str, set[str]] = {
    "marketing": {"intent"},
    "outbound_marketing": {"intent"},
    "product_pitch": {"intent"},
}


def _validate_basis_contract(action_type: str, basis: list[dict]) -> None:
    """服务端校验依据合同：业务类型的必备依据不能省略来放宽资格。"""
    required_kinds = REQUIRED_BASIS_BY_ACTION.get(action_type, set())
    if not required_kinds:
        return
    present = {item.get("kind", "") for item in (basis or [])}
    missing = required_kinds - present
    if missing:
        raise UnprocessableEntityError(f"action_type {action_type} requires basis kinds: {sorted(missing)}")


# 合法任务状态机
TRANSITIONS: dict[str, set[str]] = {
    ActionStatus.PENDING.value: {ActionStatus.CONTACTED.value, ActionStatus.CANCELLED.value},
    ActionStatus.CONTACTED.value: {ActionStatus.CONVERTED.value, ActionStatus.LOST.value, ActionStatus.CANCELLED.value},
    ActionStatus.CONVERTED.value: set(),
    ActionStatus.LOST.value: set(),
    ActionStatus.CANCELLED.value: set(),
}


def active_topics(session: Session, customer_id: str, now: datetime) -> set[str]:
    """当前有效意图主题：同一 state_key 以最新提交为权威，最新终止/复核版本遮蔽旧 active。"""
    now = to_utc(now)
    rows = (
        session.execute(
            select(m.State).where(
                m.State.customer_id == customer_id,
                m.State.state_type == "intent",
            )
        )
        .scalars()
        .all()
    )
    latest_by_key: dict[str, m.State] = {}
    for st in rows:
        cur = latest_by_key.get(st.state_key)
        if cur is None or st.commit_revision > cur.commit_revision:
            latest_by_key[st.state_key] = st
    out: set[str] = set()
    for state_key, st in latest_by_key.items():
        if st.status != StateStatus.ACTIVE.value:
            continue
        if st.valid_from is not None and now < to_utc(st.valid_from):
            continue
        if st.valid_to is not None and now >= to_utc(st.valid_to):
            continue
        out.add(state_key.split(":", 1)[-1])
    return out


def current_score(session: Session, customer_id: str) -> Decimal | None:
    proj = session.execute(
        select(m.ProfileProjection)
        .where(m.ProfileProjection.customer_id == customer_id)
        .order_by(m.ProfileProjection.generation.desc())
        .limit(1)
    ).scalar_one_or_none()
    if proj and proj.summary:
        raw = proj.summary.get("score")
        if raw is not None:
            return Decimal(str(raw))
    return None


def build_nba(session: Session, *, customer_id: str, now: datetime) -> list[dict]:
    """可解释 NBA；不是客户 State；LLM 只能润色不能放宽资格。

    输出候选集合与确定性裁决——
    - 全目录候选都返回：未激活主题的候选 eligible=False 并给出 excluded_reasons
      （不适合 ≠ 低优先级，被排除原因如实展示）；
    - 激活候选附 matched_reasons（命中的当前有效意图）、required_inputs、
      basis_refs（可追 state_key）、policy_version、input_revision、expires_at
      （依据意图的有效窗口终点；缺证据不强推）；
    - 依据有效期/授权在行动创建与 assist 实时重验，不消费本投影。
    """
    now = to_utc(now)
    topics = active_topics(session, customer_id, now)
    catalog = {
        "education_fund": ("教育金配置建议", "customer_service", "education_product"),
        "retirement": ("养老规划检视", "customer_service", "retirement_product"),
        "loan": ("融资需求跟进", "customer_service", "loan_product"),
        "wealth": ("资产配置回顾", "customer_service", "wealth_product"),
    }

    # 当前有效意图的窗口终点（expires_at 依据）
    intent_states = (
        session.execute(select(m.State).where(m.State.customer_id == customer_id, m.State.state_type == "intent"))
        .scalars()
        .all()
    )
    latest_by_key: dict[str, m.State] = {}
    for st in intent_states:
        cur = latest_by_key.get(st.state_key)
        if cur is None or st.commit_revision > cur.commit_revision:
            latest_by_key[st.state_key] = st
    expires_by_topic: dict[str, datetime | None] = {}
    for state_key, st in latest_by_key.items():
        topic = state_key.split(":", 1)[-1]
        if st.status == StateStatus.ACTIVE.value:
            expires_by_topic[topic] = st.valid_to

    # input_revision：客户级输入快照（候选解释可验证同一输入重算一致）
    from app.services.recompute import capture_input_revision

    input_revision = capture_input_revision(session, customer_id)

    out: list[dict] = []
    for topic, (title, purpose, product) in catalog.items():
        basis = [{"kind": "intent", "key": f"intent:{topic}"}]
        eligible = topic in topics
        expires_at = expires_by_topic.get(topic)
        if eligible:
            out.append(
                {
                    "recommendation_id": f"nba_{topic}_{customer_id}",
                    "candidate_id": f"cand_{topic}",
                    "type": "follow_up",
                    "goal": title,
                    "title": title,
                    "purpose": purpose,
                    "target_product": product,
                    "priority": "medium",
                    "eligible": True,
                    "matched_reasons": [f"存在当前有效意图 intent:{topic}"],
                    "excluded_reasons": [],
                    "required_inputs": [f"intent:{topic}"],
                    "basis": basis,
                    "basis_refs": [f"intent:{topic}"],
                    "policy_version": "R-NBA-score@v1",
                    "input_revision": input_revision,
                    "expires_at": expires_at.isoformat() if expires_at else None,
                    "reason": "active_intent_and_target_product_available",
                    "facts": [f"存在有效意图 {topic}"],
                    "inferences": ["客户可能有相关配置需求"],
                    "disclaimer": "建议不是客户 State，不替代正式风险测评",
                }
            )
        else:
            # 未激活候选：不适合 ≠ 低优先级；排除原因如实展示，不隐藏
            if topic in expires_by_topic:
                excluded = ["intent_no_longer_active"]
            else:
                excluded = ["no_active_intent"]
            out.append(
                {
                    "recommendation_id": f"nba_{topic}_{customer_id}",
                    "candidate_id": f"cand_{topic}",
                    "type": "follow_up",
                    "goal": title,
                    "title": title,
                    "purpose": purpose,
                    "target_product": product,
                    "priority": None,  # 被排除候选无优先级（不适合不是低优先）
                    "eligible": False,
                    "matched_reasons": [],
                    "excluded_reasons": excluded,
                    "required_inputs": [f"intent:{topic}"],
                    "basis": [],
                    "basis_refs": [],
                    "policy_version": "R-NBA-score@v1",
                    "input_revision": input_revision,
                    "expires_at": None,
                    "reason": excluded[0],
                    "facts": [],
                    "inferences": [],
                    "disclaimer": "建议不是客户 State，不替代正式风险测评",
                }
            )
    return out


def _basis_state_check(session: Session, customer_id: str, basis: list[dict], now: datetime) -> tuple[bool, list[dict]]:
    """检查依据实际 kind，不把所有依据都当 intent。"""
    now = to_utc(now)
    changed: list[dict] = []
    for item in basis or []:
        kind = item.get("kind", "intent")
        key = item.get("key", "")
        if kind not in BASIS_KINDS:
            changed.append({"key": key, "reason": "unknown_basis_kind", "kind": kind})
            continue
        if kind == "intent":
            st = session.execute(
                select(m.State)
                .where(m.State.customer_id == customer_id, m.State.state_key == key)
                .order_by(m.State.commit_revision.desc())
                .limit(1)
            ).scalar_one_or_none()
            if st is None or st.status != StateStatus.ACTIVE.value:
                changed.append({"key": key, "reason": "intent_basis_not_active", "status": getattr(st, "status", None)})
            elif st.valid_to is not None and now >= to_utc(st.valid_to):
                changed.append({"key": key, "reason": "intent_basis_expired"})
        elif kind == "metric":
            # metric 依据单独校验（不与其他 kind 混用）
            continue
        elif kind == "unverified_legacy":
            changed.append({"key": key, "reason": "legacy_unverified_basis_requires_manual"})
    return (not changed), changed


def create_action(
    session: Session,
    *,
    principal: PrincipalContext,
    payload: ActionCreate,
    now: datetime,
    is_drill: bool | None = None,
) -> tuple[m.Action, dict]:
    now = to_utc(now)
    subj = session.execute(select(m.Subject).where(m.Subject.id == payload.customer_id)).scalar_one_or_none()
    if subj is None:
        raise NotFoundError()

    roles = set(principal.roles)
    if not (roles & {ROLE_RM, ROLE_LEAD, ROLE_ADMIN}):
        raise ForbiddenError("role cannot create action")
    if ROLE_LEAD in roles and ROLE_RM not in roles and subj.owner not in principal.owner_scope:
        raise ForbiddenError("lead outside scope")
    # 正式行动创建也走统一
    # 客户门卫——即使 Consent 有效，范围外客户（如 RM 他人 book）仍须拒绝。

    decision = check_customer_access(
        principal, customer_owner=subj.owner, customer_org=subj.org, view="customer_service", purpose=principal.purpose
    )
    if not decision.allow:
        raise ForbiddenError(f"no access to customer ({decision.reason_code})")

    # 合法替代组/空组 schema 校验
    for group in payload.alternatives or []:
        if not group:
            raise UnprocessableEntityError("empty alternative group not allowed")

    # 服务端依据合同：业务类型必备依据不能省略来放宽资格
    _validate_basis_contract(payload.action_type, list(payload.basis or []))

    topics = active_topics(session, payload.customer_id, now)
    score_policy = score_policy_from_row(
        select_active_policy(
            list(session.execute(select(m.RulePolicy).where(m.RulePolicy.kind == "score_gate")).scalars().all()), now
        )
    )
    observed = None
    for item in payload.basis or []:
        if item.get("kind") == "metric" and item.get("observed_score") is not None:
            observed = Decimal(str(item["observed_score"]))
    cur_score = current_score(session, payload.customer_id)

    metric_required = any((item.get("kind") == "metric") for item in (payload.basis or []))
    target_product = payload.target_product or payload.product
    qual = evaluate_action_qualification(
        required=payload.required,
        alternatives=payload.alternatives,
        active_topics=topics,
        product=payload.product,
        action_product=target_product,
        observed_score=observed,
        current_score=cur_score,
        threshold=Decimal(str(score_policy.threshold)),
        metric_required=metric_required,
    )

    drill = payload.drill if is_drill is None else is_drill

    # 四维同意门禁（接收方/用途/action_scope/时刻）
    consents = session.execute(select(m.Consent).where(m.Consent.subject_id == payload.customer_id)).scalars().all()
    consent_decision = evaluate_consent(
        consents,
        subject_id=payload.customer_id,
        recipient=payload.recipient or principal.recipient or principal.actor_id,
        purpose=payload.purpose,
        action_type="marketing" if payload.action_type in {"marketing", "outbound_marketing"} else "care",
        at=now,
    )
    if not consent_decision.allow and not drill:
        raise ForbiddenError(f"consent denied: {consent_decision.reason_code}")

    if not qual.allow:
        # 正式入口同样拒绝，不只底层函数
        raise ForbiddenError(f"qualification failed: {qual.reason_code}")

    action = m.Action(
        id=new_id("act"),
        customer_id=payload.customer_id,
        action_type=payload.action_type,
        title=payload.title or f"行动-{payload.action_type}",
        owner=payload.owner or next(iter(principal.owner_scope), principal.actor_id),
        status=ActionStatus.PENDING.value,
        priority=payload.priority,
        due_at=to_utc(payload.due_at) if payload.due_at else now + timedelta(days=3),
        sla_hours=payload.sla_hours or 72,
        purpose=payload.purpose,
        recipient=payload.recipient or principal.recipient or principal.actor_id,
        required=list(payload.required or []),
        alternatives=[list(g) for g in (payload.alternatives or [])],
        basis=list(payload.basis or []),
        product=payload.product,
        target_product=target_product,
        observed_score=observed,
        policy_id=score_policy.policy_id,
        policy_version=score_policy.version,
        threshold=Decimal(str(score_policy.threshold)),
        policy_generation=score_policy.generation,
        generation=1,
        created_by=principal.actor_id,
        created_from="api",
        drill=drill,
        revision=1,
        created_at=now,
        updated_at=now,
    )
    session.add(action)
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="action.create",
        target=action.id,
        reason="created",
        version=f"policy:{score_policy.policy_id}@v{score_policy.version}",
        context={"qualification": qual.as_dict(), "drill": drill, "consent": consent_decision.as_dict()},
    )
    session.flush()
    return action, qual.as_dict()


def _assist_gate(
    session: Session,
    *,
    principal: PrincipalContext,
    action: m.Action,
    now: datetime,
) -> dict:
    """行动协助门禁的单一实现：依据/资格/指标/同意逐项重验。

    `assist_action`（生成时）与 `recheck_assist`（生成结束时）共用同一判定，
    避免"生成时一套、结束门禁另一套"的分叉。只读，不写 last_assist。
    """
    basis_ok, changed = _basis_state_check(session, action.customer_id, action.basis, now)

    score_policy = score_policy_from_row(
        select_active_policy(
            list(session.execute(select(m.RulePolicy).where(m.RulePolicy.kind == "score_gate")).scalars().all()), now
        )
    )
    topics = active_topics(session, action.customer_id, now)
    qual = evaluate_contract(action.required, action.alternatives, topics)
    metric_ok = True
    metric_gate = None
    if any(item.get("kind") == "metric" for item in (action.basis or [])):
        # 政策发布阈值以当前适用版本重验（ACT-Q-35）
        cur = current_score(session, action.customer_id)
        from app.domain.qualification import evaluate_metric_gate

        metric_ok, metric_gate = evaluate_metric_gate(
            product=action.product,
            action_product=action.target_product or action.product,
            observed_score=action.observed_score,
            current_score=cur,
            threshold=Decimal(str(score_policy.threshold)),
        )

    consents = session.execute(select(m.Consent).where(m.Consent.subject_id == action.customer_id)).scalars().all()
    consent_decision = evaluate_consent(
        consents,
        subject_id=action.customer_id,
        recipient=action.recipient,
        purpose=action.purpose,
        action_type="marketing" if action.action_type in {"marketing", "outbound_marketing"} else "care",
        at=now,
    )

    allow = basis_ok and qual.allow and metric_ok and consent_decision.allow
    reason = "basis_changed" if not basis_ok else qual.reason_code if not qual.allow else consent_decision.reason_code
    return {
        "allow": allow,
        "reason_code": "ok" if allow else reason,
        "basis_changed": not basis_ok,
        "changed_basis": changed,
        "consent": consent_decision.as_dict(),
        "qualification": qual.as_dict(),
        "metric_gate": metric_gate,
    }


def assist_action(
    session: Session,
    *,
    principal: PrincipalContext,
    action_id: str,
    now: datetime,
    draft_text: str = "",
) -> dict:
    """结束门禁：重验当前权限/状态/依据；生成期间撤权或依据变化不得继续输出。

    草稿来源如实区分——模型传入 `draft_text` 时记录
    `draft_source="llm"`（服务端在草稿产出后重验再落库），未传时返回服务端
    模板并记 `draft_source="template"`；不再把固定模板标成 AI 生成。
    """
    now = to_utc(now)
    action = _load_action(session, action_id)
    _require_action_governance(session, principal, action)
    subj = session.execute(select(m.Subject).where(m.Subject.id == action.customer_id)).scalar_one_or_none()
    if subj is None:
        raise NotFoundError()

    gate = _assist_gate(session, principal=principal, action=action, now=now)
    if not gate["allow"]:
        action.review_required = True
        action.basis_changed = bool(gate["basis_changed"])
        action.updated_at = now
        audit(
            session,
            at=now,
            actor=principal.actor_id,
            action="action.assist_blocked",
            target=action.id,
            reason=str(gate["reason_code"]),
        )
        session.flush()
        return {
            "action_id": action.id,
            "allow": False,
            "reason_code": gate["reason_code"],
            "basis_changed": gate["basis_changed"],
            "review_required": True,
            "changed_basis": gate["changed_basis"],
            "text": "",
            "draft_source": "",
            "consent": gate["consent"],
            "qualification": gate["qualification"],
            "metric_gate": gate["metric_gate"],
        }

    draft = draft_text.strip()
    draft_source = "llm" if draft else "template"
    text = draft or (
        f"【{action.title}】您好，根据您的需求（{action.product or '相关产品'}），"
        f"我们为您准备了配置要点，仅供参考，最终以正式风险测评为准。"
    )
    action.last_assist_at = now
    action.last_assist_text = text
    action.updated_at = now
    audit(
        session, at=now, actor=principal.actor_id, action="action.assist", target=action.id, reason="generated_not_sent"
    )
    session.flush()
    return {
        "action_id": action.id,
        "allow": True,
        "reason_code": "ok",
        "basis_changed": False,
        "review_required": False,
        "changed_basis": gate["changed_basis"],
        "text": text,
        "draft_source": draft_source,
        "consent": gate["consent"],
        "qualification": gate["qualification"],
        "metric_gate": gate["metric_gate"],
        "note": (
            "草稿来源=模型（服务端在生成结束时重验依据/资格/同意后记录），不等于已发送"
            if draft_source == "llm"
            else "草稿来源=服务端固定模板（非模型生成），不等于已发送"
        ),
    }


def recheck_assist(
    session: Session,
    *,
    principal: PrincipalContext,
    action_id: str,
    now: datetime,
) -> dict:
    """生成结束门禁：只读重验，返回此刻是否仍允许使用草稿。

    与 `assist_action` 共用 `_assist_gate`；不写 last_assist、不改行动状态，
    避免"结束重验"本身变成第二次写副作用。
    """
    now = to_utc(now)
    action = _load_action(session, action_id)
    _require_action_governance(session, principal, action)
    gate = _assist_gate(session, principal=principal, action=action, now=now)
    return {
        "action_id": action.id,
        "allow": gate["allow"],
        "reason_code": gate["reason_code"],
        "basis_changed": gate["basis_changed"],
    }


def transition_action(
    session: Session,
    *,
    principal: PrincipalContext,
    action_id: str,
    to_status: str,
    cancel_reason: str,
    now: datetime,
    expected_revision: int | None = None,
) -> m.Action:
    now = to_utc(now)
    action = _load_action(session, action_id)
    if to_status not in TRANSITIONS.get(action.status, set()):
        raise ConflictError(f"illegal transition {action.status} -> {to_status}", retry_safe=False)
    if to_status == ActionStatus.CANCELLED.value and not cancel_reason:
        raise UnprocessableEntityError("cancel requires reason")
    # 任务并发写乐观版本控制——
    # 客户端携带读到的 revision 提交，与本行当前 revision 不一致即 409
    # 冲突（另一并发迁移已推进版本），不静默覆盖他人状态变更。缺省不校验
    # 向后兼容既有调用方。revision 本身只增不改，比较语义稳定。
    if expected_revision is not None and expected_revision != action.revision:
        raise ConflictError(
            f"stale action revision: expected {expected_revision}, current {action.revision}",
            retry_safe=False,
        )
    # 统一授权门卫——任务归属 ∩
    # 客户当前归属。修正旧权限块：lead/admin 不再无条件放行（范围外
    # transition/cancel 同拒）；客户已转出（任务 owner 未变）后旧任务 ID
    # 不得继续执行。
    _require_action_governance(session, principal, action)
    # 执行门禁：激活/触达前重验当前依据与四维同意；
    # 依据已撤回的 pending 任务不得迁移 contacted。
    if to_status == ActionStatus.CONTACTED.value:
        basis_ok, _changed = _basis_state_check(session, action.customer_id, action.basis, now)
        if not basis_ok:
            raise ForbiddenError("basis_changed_cannot_proceed")
        consents = session.execute(select(m.Consent).where(m.Consent.subject_id == action.customer_id)).scalars().all()
        consent_decision = evaluate_consent(
            consents,
            subject_id=action.customer_id,
            recipient=action.recipient,
            purpose=action.purpose,
            action_type="marketing" if action.action_type in {"marketing", "outbound_marketing"} else "care",
            at=now,
        )
        if not consent_decision.allow and not action.drill:
            raise ForbiddenError(f"consent denied: {consent_decision.reason_code}")
    # 原子条件 UPDATE——
    # 旧实现"Python 内存比较 revision 后写状态"在真实并发下两请求都读到
    # 相同 revision，比较与写入非原子，双双通过（评审三组均双 200、双
    # rev3 覆盖）。修复：所有校验完成后，在数据库提交处以
    # UPDATE actions SET status=?, revision=revision+1, ... WHERE id=? AND
    # revision=? 条件推进；行未命中即并发胜者已推进版本，409 拒绝且
    # 本事务无任何副作用（状态/审计均未写）。携带 expected_revision 时
    # 条件即该值；缺省时条件为读到的当前值（当前会话内先到先得，向后
    # 兼容既有调用方不携带的合法单请求）。
    guard_revision = action.revision if expected_revision is None else expected_revision
    updated = session.execute(
        update(m.Action)
        .where(m.Action.id == action_id, m.Action.revision == guard_revision)
        .values(
            status=to_status,
            cancel_reason=cancel_reason or "",
            revision=guard_revision + 1,
            updated_at=now,
        )
    )
    rowcount: int = int(getattr(updated, "rowcount", 0) or 0)
    if rowcount != 1:
        current = session.execute(select(m.Action.revision).where(m.Action.id == action_id)).scalar()
        session.rollback()
        raise ConflictError(
            f"stale action revision: expected {guard_revision}, current {current}",
            retry_safe=False,
        )
    # ORM 对象与条件 UPDATE 结果同步（expire 后读回新值）
    session.expire(action)
    action = _load_action(session, action_id)
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="action.transition",
        target=action.id,
        reason=to_status,
        version=f"rev{action.revision}",
    )
    session.flush()
    return action


def assign_action(
    session: Session, *, principal: PrincipalContext, action_id: str, new_owner: str, now: datetime
) -> m.Action:
    """行动分派——lead 在 owner_scope 内改派负责人。

    - 仅 lead/admin 可分派；RM 不得自行转移责任（越权改派是治理动作）；
    - 分派目标必须在本 lead 的 owner_scope 内（admin 全量）；
    - （S-ACTION-ASSIGN-SOURCE-SCOPE）：原任务
      也在分派者范围内——目标负责人合法不等于可以抢走范围外原任务；
      与单条读写同一 `_require_action_access` 门卫，改派与治理同权；
    - 原任务客户当前归属重验——客户转出（任务 owner 未
      变）后不得靠旧任务继续治理（与 A2A 持续授权同口径）；admin 全量；
    - 终态任务（converted/lost/cancelled）不再改派。
    """
    now = to_utc(now)
    action = _load_action(session, action_id)
    roles = set(principal.roles)
    if not (roles & {ROLE_LEAD, ROLE_ADMIN}):
        raise ForbiddenError("action assignment requires lead or admin")
    # 原任务范围双重校验 + 客户归属维度合并为统一门卫：
    # 任务归属（负责人本人 / owner_scope 覆盖 / admin）∩ 客户当前归属；
    # admin 全量保持（治理动作非客户数据出口）。
    _require_action_governance(session, principal, action)
    new_owner = (new_owner or "").strip()
    if not new_owner:
        raise UnprocessableEntityError("assignee required")
    if ROLE_ADMIN not in roles and new_owner not in principal.owner_scope:
        raise ForbiddenError("assignee outside lead owner scope")
    if action.status not in {ActionStatus.PENDING.value, ActionStatus.CONTACTED.value}:
        raise ConflictError(f"action in terminal state {action.status} cannot be reassigned", retry_safe=False)
    old_owner = action.owner
    action.owner = new_owner
    action.revision += 1
    action.updated_at = now
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="action.assign",
        target=action.id,
        reason=new_owner,
        context={"from_owner": old_owner, "to_owner": new_owner},
    )
    session.flush()
    return action


def sla_scan(session: Session, *, principal: PrincipalContext, now: datetime) -> dict:
    """SLA 升级——超期未终结任务标记 review_required 并审计。

    （S-ACTION-SLA-SCOPE）：批量扫描与单条读写
    同权——lead 只扫描/升级本团队（owner_scope）任务，不批量修改团队外
    任务；admin 全量。客户归属维度叠加——客户已转出
    （任务 owner 未变）的任务不升级不计数（无越权计数）。
    """
    now = to_utc(now)
    roles = set(principal.roles)
    if not (roles & {ROLE_LEAD, ROLE_ADMIN}):
        raise ForbiddenError("sla scan requires lead or admin")
    q = select(m.Action).where(
        m.Action.status.in_([ActionStatus.PENDING.value, ActionStatus.CONTACTED.value]),
        m.Action.due_at < now,
    )
    if ROLE_ADMIN not in roles and principal.owner_scope:
        scope = list(principal.owner_scope) or [principal.actor_id]
        q = q.where(m.Action.owner.in_(scope) | (m.Action.owner == principal.actor_id))
    rows = list(session.execute(q).scalars().all())
    # 批量与单条同权——lead 扫描过滤客户已转出任务；
    # admin 全量保持。
    if ROLE_ADMIN not in roles:
        rows = [a for a in rows if _action_customer_ok(session, principal, a)]
    escalated = 0
    for action in rows:
        if action.review_required:
            continue
        action.review_required = True
        action.updated_at = now
        escalated += 1
        audit(
            session, at=now, actor=principal.actor_id, action="action.sla_escalate", target=action.id, reason="overdue"
        )
    session.flush()
    return {"overdue": len(rows), "escalated": escalated}


def _action_customer_ok(session: Session, principal: PrincipalContext, action: m.Action) -> bool:
    """行动治理客户归属维度。

    B 组退出条件"任务转出或客户归属变化后不能靠旧 task_id 继续
    治理"的客户维度接线：客户转出 book/机构（owner+org 离开范围）且任务
    owner 未变时，原团队 lead 不得继续改派/扫描该任务。与 A2A 持续授权
    （_require_run_access）同口径：check_customer_access 实时重验客户当前
    归属；assign/sla 是治理动作而非客户数据出口，admin 全量语义保持。
    """
    subj = session.execute(select(m.Subject).where(m.Subject.id == action.customer_id)).scalar_one_or_none()
    if subj is None:
        return False  # 缺主体上下文默认拒绝
    decision = check_customer_access(
        principal,
        customer_owner=subj.owner,
        customer_org=subj.org,
        view="customer_service",
        purpose=principal.purpose,
    )
    return decision.allow


def _require_action_access(principal: PrincipalContext, action: m.Action) -> None:
    """行动级统一门卫：读/写/回流均继承可信主体。

    只允许行动负责人本人、owner_scope 覆盖负责人的 lead/admin；
    审计角色只读不写——assist/outcome/transition 写操作不放行。
    """
    roles = set(principal.roles)
    if action.owner == principal.actor_id:
        return
    if "admin" in roles or ("lead" in roles and action.owner in principal.owner_scope):
        return
    raise ForbiddenError("no access to action for this principal")


def _require_action_governance(session: Session, principal: PrincipalContext, action: m.Action) -> None:
    """行动域统一授权。

    任务归属（`_require_action_access`：负责人本人 / owner_scope 覆盖的
    lead / admin）∩ 客户当前归属（`check_customer_access` 实时重验，与
    A2A 持续授权同口径）。客户转出（任务 owner 未变）后，旧任务 ID 不得
    继续读取/辅助/执行/反馈/回看；lead 不是全局修改权。admin 治理权限
    按原政策与客户明文权限分开，全量保持。
    """
    _require_action_access(principal, action)
    if "admin" in set(principal.roles):
        return
    if not _action_customer_ok(session, principal, action):
        raise ForbiddenError("no access to action customer for this principal")


def record_outcome(
    session: Session,
    *,
    principal: PrincipalContext,
    action_id: str,
    outcome_type: str,
    idempotency_key: str,
    source: str,
    occurred_at: datetime | None,
    manual: bool,
    evidence: dict | None,
    now: datetime,
) -> tuple[m.Outcome, bool]:
    now = to_utc(now)
    action = _load_action(session, action_id)
    _require_action_governance(session, principal, action)
    existing = session.execute(
        select(m.Outcome).where(m.Outcome.action_id == action_id, m.Outcome.idempotency_key == idempotency_key)
    ).scalar_one_or_none()
    if existing is not None:
        return existing, False  # 重复回流不重复转化

    outcome = m.Outcome(
        id=new_id("out"),
        action_id=action_id,
        customer_id=action.customer_id,
        source=source,
        idempotency_key=idempotency_key,
        outcome_type=outcome_type,
        occurred_at=to_utc(occurred_at) if occurred_at else now,
        evidence=evidence or {},
        manual=manual,
        created_at=now,
    )
    session.add(outcome)
    # Outcome 是对发生结果的有来源记录，不是绕过状态机的后门。
    # 状态迁移复用同一 TRANSITIONS 状态机：pending 不能经 Outcome 直接跳 converted/lost。
    if outcome_type == "converted":
        if action.status == ActionStatus.CONTACTED.value:
            action.status = ActionStatus.CONVERTED.value
        elif action.status == ActionStatus.PENDING.value:
            raise ConflictError(
                "converted outcome requires contacted first (pending cannot skip to converted)",
                retry_safe=False,
            )
    elif outcome_type == "lost":
        if action.status == ActionStatus.CONTACTED.value:
            action.status = ActionStatus.LOST.value
        elif action.status == ActionStatus.PENDING.value:
            raise ConflictError(
                "lost outcome requires contacted first (pending cannot skip to lost)",
                retry_safe=False,
            )
    action.updated_at = now

    # 结果事件使相关投影失效/重算（不自动取消长期需求）
    session.add(
        m.RecomputeJob(
            id=new_id("job"),
            customer_id=action.customer_id,
            dedupe_key=f"outcome:{outcome.id}",
            kind="recompute",
            input_revision="",
            status="pending",
            created_at=now,
            updated_at=now,
        )
    )
    session.add(
        m.OutboxEvent(
            id=new_id("obx"),
            aggregate_type="action",
            aggregate_id=action_id,
            event_type="outcome.recorded",
            payload={"outcome_id": outcome.id, "type": outcome_type, "manual": manual},
            status="pending",
            created_at=now,
        )
    )
    audit(session, at=now, actor=principal.actor_id, action="outcome.record", target=outcome.id, reason=outcome_type)
    session.flush()
    return outcome, True


def action_stats(session: Session, *, drill: bool | None = None) -> dict:
    """正式/演练统计分离；空正式库合法显示 0/样本不足。"""
    q = select(m.Action.status, func.count()).group_by(m.Action.status)
    if drill is not None:
        q = q.where(m.Action.drill == drill)
    rows = session.execute(q).all()
    counts = {status: 0 for status in [s.value for s in ActionStatus]}
    for status, cnt in rows:
        counts[status] = cnt
    total = sum(counts.values())
    funnel = {
        "created": total,
        "contacted": counts.get("contacted", 0) + counts.get("converted", 0) + counts.get("lost", 0),
        "converted": counts.get("converted", 0),
        "lost": counts.get("lost", 0),
    }
    sample_sufficient = total >= 5
    return {
        "scope": "drill" if drill else "formal" if drill is not None else "all",
        "counts": counts,
        "funnel": funnel,
        "sample_sufficient": sample_sufficient,
        "note": "" if sample_sufficient else "样本不足，不报告转化率",
        "conversion_rate": (funnel["converted"] / funnel["contacted"])
        if sample_sufficient and funnel["contacted"]
        else None,
    }


def _load_action(session: Session, action_id: str) -> m.Action:
    action = session.execute(select(m.Action).where(m.Action.id == action_id)).scalar_one_or_none()
    if action is None:
        raise NotFoundError()
    return action


def _outcome_origin(outcome: m.Outcome) -> str:
    """单条 Outcome 的结果来源维度。

    与行动流程维度（drill：正式/演练）完全独立：
    - real：人工记录且来源未标注合成（manual=True、source 非 demo/synthetic）；
    - synthetic：source 或 evidence.source 标注 demo_pack/synthetic*（合成演示回执）；
    - unknown：非人工记录且无来源标注——按未知呈现，不默认真实。

    来源判定与结果类型绑定。
    _outcome_origin 仅描述单条 Outcome 自身的来源；消费方（漏斗）只把
    与被观测业务阶段对应的结果类型（converted Outcome）用于行动 origin
    归属——普通 feedback 不得创造或重标真实转化。
    """
    src = str(outcome.source or "")
    ev_src = str((outcome.evidence or {}).get("source", "") or "")
    if src.startswith(("demo", "synthetic")) or ev_src.startswith(("demo", "synthetic")):
        return "synthetic"
    if outcome.manual and src:
        return "real"
    return "unknown"


def action_funnel_by_type(
    session: Session,
    *,
    principal: PrincipalContext,
    drill: bool | None = None,
    window_days: int = 30,
    now: datetime | None = None,
    min_sample: int = 5,
    outcome_origin: str | None = None,
) -> dict:
    """按行动类型分组漏斗。

    合同：
    - 每阶段口径/去重实体/统计窗口/分母显式声明，可手工复算；
    - 正式/演练（drill）与真实/合成（outcome_origin）是两个独立过滤维度：
      前者按行动流程（Action.drill），后者按结果证据来源（Outcome）；
      未指定维度时不按该维度过滤（scope 如实标注 all）；
    - 小样本（<min_sample）隐藏比率，只展示 n 和缺数据原因；
    - "相关性对照，非因果推断"常显；无随机/准实验不写 uplift/ROI；
    - 列表按 principal 过滤（与 list_actions 同权：RM 本人/lead 范围/admin
      全量；客户转出任务不计入），不泄漏跨册聚合。
    - 重复回流经 idempotency_key 去重（record_outcome 幂等），
      转化计数不重复；outcome_origin=unknown 不默认真实。
    """
    now = to_utc(now) if now else datetime.now(UTC)
    window_start = now - timedelta(days=max(1, int(window_days)))
    if outcome_origin is not None and outcome_origin not in {"real", "synthetic", "unknown"}:
        raise UnprocessableEntityError(f"outcome_origin must be one of real/synthetic/unknown, got {outcome_origin!r}")
    # 统计按授权和窗口聚合全体合格样本，不复用
    # list_actions 的 limit(200) 列表分页上限（205 条同类型只数到 200 的静默
    # 截断不再发生）。行级客户归属过滤语义与 list_actions 一致。
    q = select(m.Action).order_by(m.Action.created_at.desc())
    roles = set(principal.roles)
    if "auditor" in roles and not (roles & {"rm", "lead", "admin"}):
        q = q.where(m.Action.owner == "__none__")
    elif "rm" in roles and "lead" not in roles and "admin" not in roles:
        scope = list(principal.owner_scope) or [principal.actor_id]
        q = q.where(m.Action.owner.in_(scope))
    elif "lead" in roles and principal.owner_scope:
        scope = list(principal.owner_scope)
        q = q.where(m.Action.owner.in_(scope) | (m.Action.owner == principal.actor_id))
    rows = list(session.execute(q).scalars().all())
    if "admin" not in roles:
        rows = [a for a in rows if _action_customer_ok(session, principal, a)]
    if drill is not None:
        rows = [a for a in rows if a.drill == drill]
    rows = [a for a in rows if to_utc(a.created_at) >= window_start]

    # 真实/合成维度按 Outcome 证据来源判定——converted 有来源标注
    # 合成的行动在 origin=synthetic 才计入；无 outcome 的行动三档均计入
    # （其结果来源未发生，不因过滤而丢失 created 阶段事实）。
    # 来源与结果类型绑定——
    # 漏斗 converted 阶段只由 converted Outcome 的来源判定行动归属；
    # 普通 feedback/lost 等非转化结果不重标行动 origin（合成转化行动上
    # 追加真实普通反馈不得把该行动计入 real converted）。
    # 同一来源归属判定复用于
    # by_origin 三档分组——对 outcome_origin 过滤前的基础行集，按
    # real/synthetic/unknown 分别套用与显式 outcome_origin=X 过滤完全
    # 一致的 kept 判定，一次调用即返回三档分组，不另建第二套统计逻辑。
    base_rows = rows
    outcome_rows: dict[str, list[m.Outcome]] = {}
    if base_rows:
        outs = (
            session.execute(select(m.Outcome).where(m.Outcome.action_id.in_([a.id for a in base_rows]))).scalars().all()
        )
        for outcome in outs:
            outcome_rows.setdefault(outcome.action_id, []).append(outcome)

    def _rows_for_origin(bucket_rows: list[m.Action], origin: str) -> list[m.Action]:
        """与显式 outcome_origin=origin 过滤档完全一致的 kept 判定（同一归因逻辑复用）。"""
        kept: list[m.Action] = []
        for a in bucket_rows:
            outs = outcome_rows.get(a.id, [])
            if not outs:
                # 无结果回流：created 阶段事实保留（contacted/lost 亦按状态口径）
                kept.append(a)
                continue
            # 有结果回流：按转化结果（converted Outcome）的来源判定该行动
            # 是否属于所选维度；普通反馈不参与归属判定。
            converted_outs = [outcome for outcome in outs if outcome.outcome_type == "converted"]
            if not converted_outs:
                # 无转化结果（仅 feedback/lost 等反馈）：converted 事实未发生，
                # 行动本身无转化来源可言，三档 origin 过滤均不计入 converted
                # 归属；但 created 阶段事实不因非转化反馈丢失。
                kept.append(a)
                continue
            if origin in {_outcome_origin(outcome) for outcome in converted_outs}:
                kept.append(a)
        return kept

    if outcome_origin is not None:
        rows = _rows_for_origin(base_rows, outcome_origin)

    def _build_groups(bucket_rows: list[m.Action]) -> list[dict]:
        groups: dict[str, dict] = {}
        for a in bucket_rows:
            t = a.action_type or "unknown"
            g = groups.setdefault(
                t, {"created": 0, "contacted": 0, "feedback": 0, "converted": 0, "lost": 0, "_customers": set()}
            )
            g["created"] += 1
            g["_customers"].add(a.customer_id)
            if a.status in ("contacted", "feedback", "converted", "lost"):
                g["contacted"] += 1
            # feedback 阶段=已回流的
            # outcome_type=feedback 反馈（去重口径：同 action 多次反馈只计
            # 一次——阶段语义"有反馈"，不数次数；不与 converted 混算）。
            outs = outcome_rows.get(a.id, [])
            if any(outcome.outcome_type == "feedback" for outcome in outs):
                g["feedback"] += 1
            if a.status == "converted":
                g["converted"] += 1
            if a.status == "lost":
                g["lost"] += 1
        out: list[dict] = []
        for t, g in sorted(groups.items()):
            n = g["created"]
            out.append(
                {
                    "action_type": t,
                    "stages": {
                        "created": g["created"],
                        "contacted": g["contacted"],
                        "feedback": g["feedback"],
                        "converted": g["converted"],
                        "lost": g["lost"],
                    },
                    "unique_customers": len(g["_customers"]),
                    # 小样本隐藏比率：只展示 n 和缺数据原因
                    "conversion_rate": (g["converted"] / g["contacted"])
                    if (n >= min_sample and g["contacted"])
                    else None,
                    "feedback_rate": (g["feedback"] / g["contacted"]) if (n >= min_sample and g["contacted"]) else None,
                    "sample_sufficient": n >= min_sample,
                    "note": "" if n >= min_sample else f"样本不足（n={n}<{min_sample}），隐藏比率，仅展示计数",
                }
            )
        return out

    out_groups = _build_groups(rows)
    # 三档分组始终基于 outcome_origin 过滤前的基础行集计算——
    # 未指定过滤时即主结果的三来源切面；显式过滤 outcome_origin=X 时
    # by_origin[X] 与主结果同口径（同一 kept 判定、同一基础行集），可对照。
    by_origin: dict[str, dict] = {}
    for origin in ("real", "synthetic", "unknown"):
        origin_groups = _build_groups(_rows_for_origin(base_rows, origin))
        by_origin[origin] = {
            "outcome_origin": origin,
            "groups": origin_groups,
            "groups_total": len(origin_groups),
        }

    result = {
        "scope": "drill" if drill else "formal" if drill is not None else "all",
        # 两维独立口径显式回显——drill（正式/演练流程）与
        # outcome_origin（真实/合成结果来源）各自独立筛选，未指定即 all。
        "outcome_origin": outcome_origin if outcome_origin is not None else "all",
        "dimensions_note": (
            "两个独立维度：drill=行动流程（正式/演练，Action.drill）；"
            "outcome_origin=结果证据来源（real=人工记录且未标注合成；"
            "synthetic=source/evidence.source 标注合成演示；unknown=来源未知，"
            "不默认真实）。converted 只统计有 Outcome 回流的行动，"
            "重复回流经 idempotency_key 去重。"
            "行动 origin 归属只由转化结果（outcome_type=converted 的"
            " Outcome）来源判定——普通 feedback/lost 不参与归属、不得重标"
            "真实转化；同一行动并存多个不同来源的 converted Outcome 时，"
            "该行动在多个 origin 档各计一次（去重实体仍为行动行，跨档"
            "重叠以 all 档总数为上限）。"
            "by_origin 携带 real/synthetic/unknown 三档分组，"
            "与分别传 outcome_origin=X 的过滤档完全同口径（同一来源归属"
            "判定），一次调用即可完成三档统计；三档合计可能大于 all 档"
            "总数（跨档重叠），不得直接相加。"
        ),
        "by_origin": by_origin,
        "window": {
            "days": max(1, int(window_days)),
            "start": window_start.isoformat(),
            "end": now.isoformat(),
            "stage_basis": "created_at 落窗；contacted/converted/lost 按 status 当前值口径",
        },
        "dedup": "实体=行动行（去重客户数单独列 unique_customers）",
        "denominators": "converted 率分母=contacted（非 created）；样本不足隐藏比率",
        "groups": out_groups,
        "groups_total": len(out_groups),
        "attribution_note": "相关性对照，非因果推断：漏斗只描述行动与反馈的时序共现，"
        "不证明行动导致转化；无随机/准实验设计，不报告 uplift/ROI。",
        "bias_note": "存在暴露与选择偏差：触达样本非随机；回流窗口未对齐人群不并排比较。",
    }
    # 权威数字表由服务端按返回结构确定性生成——
    # 模型抄录/汇总不再是数字真源；最终答案以此表逐格为准。
    result["authoritative_markdown"] = render_funnel_authoritative_markdown(result)
    return result


def render_funnel_authoritative_markdown(result: dict) -> str:
    """把漏斗返回结构渲染成确定性 Markdown 表。

    只消费本函数入参中的结构化计数，不做任何再计算/再归因：
    - `groups` = 主结果（未分来源，或按显式 outcome_origin 过滤后的结果）；
    - `by_origin` = real/synthetic/unknown 三档分别的计数（跨档可重叠）。
    """
    scope = str(result.get("scope") or "all")
    window = result.get("window") or {}
    days = window.get("days", "")
    lines = [
        "### 权威统计表（服务端按工具返回结构生成，逐格以此为准；模型不得自行汇总或改写数字）",
        "",
        "| 来源档 | 行动类型 | 创建 | 触达 | 反馈 | 转化 | 流失 | 去重客户数 |",
        "|---|---|---|---|---|---|---|---|",
    ]
    stage_keys = ("created", "contacted", "feedback", "converted", "lost")

    def _row(label: str, group: dict) -> str:
        stages = group.get("stages") or {}
        cells = [str(stages.get(key, 0)) for key in stage_keys]
        return (
            "| "
            + " | ".join(
                [label, str(group.get("action_type") or "unknown"), *cells, str(group.get("unique_customers", 0))]
            )
            + " |"
        )

    for group in result.get("groups") or []:
        lines.append(_row("全部（不分来源）", group))

    for origin in ("real", "synthetic", "unknown"):
        block = (result.get("by_origin") or {}).get(origin) or {}
        groups = block.get("groups") or []
        if not groups:
            lines.append(f"| {origin} | （空组：该档无行动） | 0 | 0 | 0 | 0 | 0 | 0 |")
            continue
        for group in groups:
            lines.append(_row(origin, group))

    totals = {}
    for origin in ("real", "synthetic", "unknown"):
        block = (result.get("by_origin") or {}).get(origin) or {}
        acc = dict.fromkeys(stage_keys, 0)
        for group in block.get("groups") or []:
            for key in stage_keys:
                acc[key] += int((group.get("stages") or {}).get(key, 0) or 0)
        totals[origin] = acc

    def _total_line(origin: str) -> str:
        acc = totals[origin]
        return (
            f"- {origin} 合计（各类型相加）：创建 {acc['created']}、触达 {acc['contacted']}、"
            f"反馈 {acc['feedback']}、转化 {acc['converted']}、流失 {acc['lost']}"
        )

    lines.extend(
        [
            "",
            f"口径：scope={scope}；window={days} 天；outcome_origin={result.get('outcome_origin') or 'all'}。",
            _total_line("real"),
            _total_line("synthetic"),
            _total_line("unknown"),
            "说明：三档存在跨档重叠，不得把三档相加当作总数；空组就是 0（不是未查询）。"
            "反馈不等于转化；正式/演练与真实/合成是两个独立维度。"
            "该表是相关性对照，不是因果推断。",
        ]
    )
    return "\n".join(lines)


def list_actions(
    session: Session,
    *,
    principal: PrincipalContext | None = None,
    status: str | None = None,
    owner: str | None = None,
    customer_id: str | None = None,
    overdue: bool | None = None,
    now: datetime | None = None,
) -> list[m.Action]:
    q = select(m.Action).order_by(m.Action.created_at.desc())
    # 行动列表按可信主体过滤——RM 只见本人负责行动，
    # lead 按团队 owner_scope，admin 全量；审计角色经营客户为 0 时列表为空。
    if principal is not None:
        roles = set(principal.roles)
        if "auditor" in roles and not (roles & {"rm", "lead", "admin"}):
            q = q.where(m.Action.owner == "__none__")  # 审计无业务行动经营权
        elif "rm" in roles and "lead" not in roles and "admin" not in roles:
            scope = list(principal.owner_scope) or [principal.actor_id]
            q = q.where(m.Action.owner.in_(scope))
        elif "lead" in roles and principal.owner_scope:
            scope = list(principal.owner_scope)
            q = q.where(m.Action.owner.in_(scope) | (m.Action.owner == principal.actor_id))
    if status:
        q = q.where(m.Action.status == status)
    if owner:
        q = q.where(m.Action.owner == owner)
    if customer_id:
        q = q.where(m.Action.customer_id == customer_id)
    if overdue:
        # 超期筛选——未终结（pending/contacted）且 due_at 已过。
        moment = to_utc(now) if now is not None else datetime.now(UTC)
        q = q.where(
            m.Action.status.in_([ActionStatus.PENDING.value, ActionStatus.CONTACTED.value]),
            m.Action.due_at < moment,
        )
    rows = list(session.execute(q.limit(200)).scalars().all())
    # 客户当前归属行级过滤——客户已
    # 转出（任务 owner 未变）的旧任务不再进入 RM/lead 列表（私有标题/
    # 产品/依据/政策不披露）；admin 全量、auditor 空列表语义保持。
    if principal is not None and "admin" not in set(principal.roles):
        rows = [a for a in rows if _action_customer_ok(session, principal, a)]
    return rows
