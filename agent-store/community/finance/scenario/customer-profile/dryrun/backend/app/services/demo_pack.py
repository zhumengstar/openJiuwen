"""版本化演示样本包（REQ-0071/0046，r009/W4；r010 批 G1/G2/G3 收口）。

全部数据合成、显式装载（`python -m app.cli seed-demo`），不在启动时执行、
不重置业务库；重复装载幂等跳过，`--reset` 先清后装。

所有权合同（r010/G1，BUG-REBUILD-0015）：
- 本包全部可删除记录用版本常量标记（CLAIM_DETAIL/CONSENT_DETAIL/
  SOURCE_NS/DEMO_PACK_VERSION/created_from="demo_pack"），`remove_demo_pack`
  只删除精确匹配标记的记录，绝不按谓词名/固定客户+键宽匹配删除。
- 用户经公开 API 后建的同谓词主张、业务后续更新的水位、其他来源的
  授权一律保留；冲突时跳过删除并报告，不盲目删。
- 移除支持 dry_run：只统计影响清单不删除。

语义与时间合同（r010/G2，BUG-REBUILD-0008/0014/0015）：
- 每条样本一个业务时点 t，Evidence occurred/received、Event occurred/
  received、Assertion evidence_time 全部由同一 t 派生，不逐层重复扣减。
- "拒绝介绍"与"撤回需求"分离：拒绝介绍原话 → REJECT_PRESENTATION 断言 +
  NO_CHANGE 决策（reason=presentation_rejected_not_withdrawal，不撤回不刷
  TTL）；真正撤回原话 → WITHDRAW_NEED 断言 + REVOKE_EXPLICIT 决策——与主链
  reducer 合同一致，不为演示剧本改主链金标。
- State 落库对齐 recompute._apply_decision：wealth 历史 ACTIVE 行
  [t_wealth, t_wealth+30d]、INFERRED_VALID；REVOKED 行 valid_from=t_withdraw、
  valid_to=None（撤回时点起无限期遮蔽）、UNVERIFIED、prev_state_id 指向
  ACTIVE 行——同 key 前后版本演化可回放（as_of 早于撤回时点返回当时
  ACTIVE）。commit_revision 经 _next_commit_revision 全局递增。

行动合同（r010/G2）：S3 行动经真实服务入口（create_action →
transition_action → record_outcome）创建，产生 action.create/
action.transition/outcome.record 审计，公开 history 端点可回放；装载器
仅将 created_from 标记为 demo_pack 保持可识别。

CLI 时钟合同（r010/G3）：服务函数默认固定时钟 DEMO_PACK_BASE；CLI
seed-demo 默认固定时钟、`--clock now` 显式相对当天，跨两次执行固定时钟
可复现。

四组演示剧本（角色范围：主演示客户经理 / 团队长治理 / 合规只读，账号见
`app/data/demo_users.json`）：

- S1 需求变化（cust001，演示客户甲）：旧 intent:wealth_planning（12 天前证据，
  30 天窗口）→ 拒绝介绍对照（2 天前，REJECT_PRESENTATION，不撤回）→
  明确撤回（2 天前另一条，WITHDRAW_NEED → REVOKE_EXPLICIT + 负向水位）→
  intent:education_fund active（1 天前，30 天窗口）。展示：同 key 前后
  版本演化（wealth ACTIVE→REVOKED，as_of 回放）、拒绝介绍与撤回两种对照、
  C/S 窗口不同（提交时点 vs 业务有效窗口）、负向水位阻止更早肯定复活。
- S2 人企家社授权：seed 已有家庭（cust001-cust002 spouse_of）、企业
  （ent001 持股）、信托（arr001）与 granted data_share 同意；本包补一条
  已撤回的 data_share 对照（cust006 演示客户己）。展示：合法关系不自动授予
  财富访问（需 purpose+consent）；撤回后图谱/金额/上下文退出当前使用。
- S3 行动闭环：正式语义合成任务（cust001 教育金沟通，经真实入口
  pending → contacted → converted，带合成证据 Outcome 与审计历史）+ 一条
  drill 演练对照（KYC 核对，pending 保持）。展示：action_stats 分列证明
  演练与正式统计隔离（REQ-0046）；公开 history 可回放完整闭环。
- S4 治理纠错（demo_colleague_of 演示谓词）：待核验（超期 72h，供 SLA
  扫描升级）/ 争议 / 已分派（owner=次席演示客户经理）/ 取代链（旧 ACTIVE→SUPERSEDED
  关闭 known_to，新主张留 supersedes_id）。展示：五类队列计数、SLA 扫描、
  known_at 历史回放两个视图。
"""

from __future__ import annotations

from datetime import UTC, datetime, timedelta

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import to_utc as to_utc_safe
from app.core.ids import new_id
from app.db import models as m
from app.domain.enums import (
    AssertionType,
    ClaimStatus,
    ConsentStatus,
    DecisionType,
    InformationClass,
    Polarity,
    StateStatus,
    VerificationStatus,
)
from app.services.demo_data import demo_owner_ids, demo_seed

# 演示账号来自数据文件（app/data/demo_*.json），本模块不硬编码用户名。
_WORKFLOW = demo_seed()["workflow"]
_PRIMARY_RM: str = _WORKFLOW["claim_submitter"]
_LEAD: str = _WORKFLOW["claim_verifier"]
_SECOND_RM: str = demo_owner_ids()[1]

DEMO_PACK_VERSION = "demo-20261020-r010"
DEMO_PACK_BASE = datetime(2026, 10, 20, 2, 0, tzinfo=UTC)  # 10:00 北京
SOURCE_NS = "demo-pack-20261020"
DEMO_PREDICATE = "demo_colleague_of"
# r010/G1：所有权标记常量——remove 仅按精确匹配删除，宽匹配会误删用户后建数据
CLAIM_DETAIL = f"{DEMO_PACK_VERSION} 演示关系"
CONSENT_DETAIL = f"{DEMO_PACK_VERSION} 演示同意"
FORMAL_OUTCOME_IDEM = f"{DEMO_PACK_VERSION}-s3-outcome-1"
# S1 装载时的水位锚定值（remove 据此判断水位是否仍属本包）
S1_WATERMARK_STATE_KEY = "intent:wealth_planning"

# S1 业务时点（单一权威时间源，全部时间由此派生，不再逐层扣减 days_ago）
T_WEALTH = DEMO_PACK_BASE - timedelta(days=12)  # 旧财富规划证据
T_REJECT = DEMO_PACK_BASE - timedelta(days=2, hours=3)  # 拒绝介绍对照（先于撤回）
T_WITHDRAW = DEMO_PACK_BASE - timedelta(days=2)  # 明确撤回
T_EDU = DEMO_PACK_BASE - timedelta(days=1)  # 教育金新证据
INTENT_TTL_DAYS = 30  # 与 seed 政策 intent_ttl@v1 一致

# r011/G3：业务时点四元组（wealth, reject, withdraw, edu），由每次调用
# 局部派生（fixed=模块常量、now=传入基准平移），不再修改模块全局 T_*。
_DemoTimes = tuple[datetime, datetime, datetime, datetime]


def _derive_times(*, now: datetime, clock_mode: str) -> _DemoTimes:
    """r011/G3：本次调用的局部业务时点——fixed 用模块常量（可复现），
    now 以传入基准平移；两种模式互不污染（不改全局状态）。"""
    if clock_mode == "now":
        base = to_utc_safe(now)
        return (
            base - timedelta(days=12),
            base - timedelta(days=2, hours=3),
            base - timedelta(days=2),
            base - timedelta(days=1),
        )
    return (T_WEALTH, T_REJECT, T_WITHDRAW, T_EDU)


def _evidence(session: Session, *, quote: str, t: datetime) -> m.Evidence:
    """证据：发生与接收均为业务时点 t（合成样本，无接收延迟）。"""
    ev = m.Evidence(
        id=new_id("evd"),
        customer_id="cust001",
        source_namespace=SOURCE_NS,
        source_version=1,
        content_hash=new_id("hash"),
        quote_text=quote,
        occurred_at=t,
        received_at=t,
        owner=_PRIMARY_RM,
        purpose="customer_service",
        custodian="cdp-demo",
        verified=True,
        created_at=t,
    )
    session.add(ev)
    return ev


def _event(session: Session, *, key: str, text: str, t: datetime) -> m.Event:
    evt = m.Event(
        id=new_id("evt"),
        customer_id="cust001",
        source_namespace=SOURCE_NS,
        source_event_id=key,
        event_type="conversation",
        channel="branch",
        payload={},
        raw_text=text,
        content_hash=new_id("hash"),
        occurred_at=t,
        received_at=t,
        recompute_status="succeeded",
        created_at=t,
    )
    session.add(evt)
    return evt


def _assertion(
    session: Session,
    *,
    event: m.Event,
    evidence: m.Evidence,
    topic: str,
    obj: str,
    assertion_type: str,
    polarity: str,
    t: datetime,
) -> m.Assertion:
    row = m.Assertion(
        id=new_id("ast"),
        customer_id="cust001",
        event_id=event.id,
        evidence_id=evidence.id,
        topic=topic,
        speaker="customer",
        subject_ref="self",
        predicate="need",
        object_ref=obj,
        polarity=polarity,
        assertion_type=assertion_type,
        condition_text="",
        condition_resolved=True,
        evidence_time=t,
        model_version=DEMO_PACK_VERSION,
        sequence_no=0,
        created_at=t,
    )
    session.add(row)
    return row


def _next_commit_revision(session: Session, customer_id: str) -> int:
    """与 recompute._next_commit_revision 同口径：客户内全局递增。"""
    from sqlalchemy import func

    current = session.execute(
        select(func.max(m.State.commit_revision)).where(m.State.customer_id == customer_id)
    ).scalar()
    return int(current or 0) + 1


def _state(
    session: Session,
    *,
    state_key: str,
    status: str,
    verification: str,
    valid_from: datetime,
    valid_to: datetime | None,
    revision: int,
    evidence_ids: list[str],
    reason: str,
    now: datetime,
    prev_state_id: str | None = None,
    asserted: bool = True,
) -> m.State:
    row = m.State(
        id=new_id("st"),
        customer_id="cust001",
        state_type="intent",
        state_key=state_key,
        value={"topic": state_key.split(":", 1)[1], "source": DEMO_PACK_VERSION, "asserted": asserted},
        status=status,
        verification=verification,
        evidence_ids=evidence_ids,
        prev_state_id=prev_state_id,
        valid_from=valid_from,
        valid_to=valid_to,
        as_of=now,
        source_version=DEMO_PACK_VERSION,
        commit_revision=revision,
        reason=reason,
        created_at=now,
    )
    session.add(row)
    return row


def _claim(
    session: Session,
    *,
    subject_id: str,
    object_id: str,
    status: str,
    now: datetime,
    updated_at: datetime | None = None,
    owner: str = _PRIMARY_RM,
    known_to: datetime | None = None,
    supersedes_id: str | None = None,
) -> m.RelationshipClaim:
    """演示主张：detail 固定为 CLAIM_DETAIL 版本常量（G1 所有权标记）。"""
    ev = m.Evidence(
        id=new_id("evd"),
        customer_id=subject_id,
        source_namespace=SOURCE_NS,
        source_version=1,
        content_hash=new_id("hash"),
        quote_text=f"{subject_id} --{DEMO_PREDICATE}--> {object_id}",
        occurred_at=now - timedelta(days=5),
        received_at=now - timedelta(days=5),
        owner=_PRIMARY_RM,
        purpose="customer_service",
        custodian="cdp-demo",
        verified=status == ClaimStatus.ACTIVE.value,
        created_at=now - timedelta(days=5),
    )
    session.add(ev)
    row = m.RelationshipClaim(
        id=new_id("democlm"),
        subject_id=subject_id,
        predicate=DEMO_PREDICATE,
        object_id=object_id,
        qualifiers={},
        information_class=InformationClass.DISPUTED.value
        if status == ClaimStatus.DISPUTED.value
        else InformationClass.FACT.value,
        status=status,
        evidence_id=ev.id,
        submitted_by=_PRIMARY_RM,
        verified_by=_LEAD if status in {ClaimStatus.ACTIVE.value, ClaimStatus.SUPERSEDED.value} else "",
        verified_at=now - timedelta(days=4)
        if status in {ClaimStatus.ACTIVE.value, ClaimStatus.SUPERSEDED.value}
        else None,
        owner=owner,
        share_with=[],
        sensitivity="low",
        valid_from=now - timedelta(days=5),
        known_from=now - timedelta(days=5),
        known_to=known_to,
        supersedes_id=supersedes_id,
        detail=CLAIM_DETAIL,
        created_at=now - timedelta(days=5),
        updated_at=updated_at or (now - timedelta(days=5)),
    )
    session.add(row)
    return row


def _seed_s1(session: Session, now: datetime, times: _DemoTimes) -> None:
    """S1 需求变化：单一时间源 + 拒绝介绍/撤回对照 + 同 key 前后版本。

    times 由本次调用局部派生（r011/G3：不修改模块全局 T_*）。"""
    t_wealth, t_reject, t_withdraw, t_edu = times
    ev_wealth = _evidence(session, quote="最近想做一笔财富规划配置", t=t_wealth)
    ev_reject = _evidence(session, quote="我不需要财富规划产品的介绍了，钱要留着给孩子上学用", t=t_reject)
    ev_withdraw = _evidence(session, quote="财富规划的需求我撤回，这笔钱要留着给孩子上学", t=t_withdraw)
    ev_edu = _evidence(session, quote="孩子明年上小学，需要开始准备教育金", t=t_edu)

    evt_wealth = _event(session, key="demo-s1-wealth", text=ev_wealth.quote_text, t=t_wealth)
    evt_reject = _event(session, key="demo-s1-reject", text=ev_reject.quote_text, t=t_reject)
    evt_withdraw = _event(session, key="demo-s1-withdraw", text=ev_withdraw.quote_text, t=t_withdraw)
    evt_edu = _event(session, key="demo-s1-education", text=ev_edu.quote_text, t=t_edu)

    _assertion(
        session,
        event=evt_wealth,
        evidence=ev_wealth,
        topic="wealth",
        obj="wealth_planning",
        assertion_type=AssertionType.ASSERT_NEED.value,
        polarity=Polarity.POSITIVE.value,
        t=t_wealth,
    )
    _assertion(
        session,
        event=evt_reject,
        evidence=ev_reject,
        topic="wealth",
        obj="wealth_planning",
        assertion_type=AssertionType.REJECT_PRESENTATION.value,
        polarity=Polarity.NEGATIVE.value,
        t=t_reject,
    )
    _assertion(
        session,
        event=evt_withdraw,
        evidence=ev_withdraw,
        topic="wealth",
        obj="wealth_planning",
        assertion_type=AssertionType.WITHDRAW_NEED.value,
        polarity=Polarity.NEGATIVE.value,
        t=t_withdraw,
    )
    _assertion(
        session,
        event=evt_edu,
        evidence=ev_edu,
        topic="education",
        obj="education_fund",
        assertion_type=AssertionType.ASSERT_NEED.value,
        polarity=Polarity.POSITIVE.value,
        t=t_edu,
    )

    rev = _next_commit_revision(session, "cust001")
    # wealth 历史 ACTIVE 行（对齐主链 _apply_decision UPSERT_ACTIVE）
    st_wealth = _state(
        session,
        state_key="intent:wealth_planning",
        status=StateStatus.ACTIVE.value,
        verification=VerificationStatus.INFERRED_VALID.value,
        valid_from=t_wealth,
        valid_to=t_wealth + timedelta(days=INTENT_TTL_DAYS),
        revision=rev,
        evidence_ids=[ev_wealth.id],
        reason="positive_assertion_inferred_valid",
        now=t_wealth,
    )
    rev += 1
    # wealth REVOKED 行：valid_from=撤回时点、valid_to=None（无限期遮蔽），
    # prev_state_id 指向 ACTIVE——as_of < t_withdraw 回放返回当时 ACTIVE。
    _state(
        session,
        state_key="intent:wealth_planning",
        status=StateStatus.REVOKED.value,
        verification=VerificationStatus.UNVERIFIED.value,
        valid_from=t_withdraw,
        valid_to=None,
        revision=rev,
        evidence_ids=[ev_withdraw.id],
        reason="explicit_customer_withdrawal",
        now=t_withdraw,
        prev_state_id=st_wealth.id,
        asserted=False,
    )
    rev += 1
    _state(
        session,
        state_key="intent:education_fund",
        status=StateStatus.ACTIVE.value,
        verification=VerificationStatus.INFERRED_VALID.value,
        valid_from=t_edu,
        valid_to=t_edu + timedelta(days=INTENT_TTL_DAYS),
        revision=rev,
        evidence_ids=[ev_edu.id],
        reason="positive_assertion_inferred_valid",
        now=t_edu,
    )

    # 四条 StateDecision：与主链 reducer 合同一致（类型/Decision/reason）
    session.add(
        m.StateDecision(
            id=new_id("dec"),
            customer_id="cust001",
            state_key="intent:wealth_planning",
            decision_type=DecisionType.UPSERT_ACTIVE.value,
            basis={"assertion_type": AssertionType.ASSERT_NEED.value, "polarity": Polarity.POSITIVE.value},
            reason="positive_assertion_inferred_valid",
            prev_state_id=None,
            new_window_from=t_wealth,
            new_window_to=t_wealth + timedelta(days=INTENT_TTL_DAYS),
            evidence_ids=[ev_wealth.id],
            policy_version=DEMO_PACK_VERSION,
            replay_key="cust001|intent:wealth_planning|r1",
            created_at=t_wealth,
        )
    )
    session.add(
        m.StateDecision(
            id=new_id("dec"),
            customer_id="cust001",
            state_key="intent:wealth_planning",
            # 拒绝介绍对照：NO_CHANGE，不撤回不刷 TTL（主链合同）
            decision_type=DecisionType.NO_CHANGE.value,
            basis={"assertion_type": AssertionType.REJECT_PRESENTATION.value},
            reason="presentation_rejected_not_withdrawal",
            prev_state_id=st_wealth.id,
            evidence_ids=[ev_reject.id],
            policy_version=DEMO_PACK_VERSION,
            replay_key="cust001|intent:wealth_planning|reject",
            created_at=t_reject,
        )
    )
    session.add(
        m.StateDecision(
            id=new_id("dec"),
            customer_id="cust001",
            state_key="intent:wealth_planning",
            decision_type=DecisionType.REVOKE_EXPLICIT.value,
            basis={"assertion_type": AssertionType.WITHDRAW_NEED.value, "polarity": Polarity.NEGATIVE.value},
            reason="explicit_customer_withdrawal",
            prev_state_id=st_wealth.id,
            new_window_from=t_withdraw,
            new_window_to=None,
            evidence_ids=[ev_withdraw.id],
            policy_version=DEMO_PACK_VERSION,
            replay_key="cust001|intent:wealth_planning|r2",
            created_at=t_withdraw,
        )
    )
    session.add(
        m.StateDecision(
            id=new_id("dec"),
            customer_id="cust001",
            state_key="intent:education_fund",
            decision_type=DecisionType.UPSERT_ACTIVE.value,
            basis={"assertion_type": AssertionType.ASSERT_NEED.value, "polarity": Polarity.POSITIVE.value},
            reason="positive_assertion_inferred_valid",
            new_window_from=t_edu,
            new_window_to=t_edu + timedelta(days=INTENT_TTL_DAYS),
            evidence_ids=[ev_edu.id],
            policy_version=DEMO_PACK_VERSION,
            replay_key="cust001|intent:education_fund|r1",
            created_at=t_edu,
        )
    )
    # 负向水位：basis_time=撤回证据时间，阻止更早肯定复活
    session.add(
        m.Watermark(
            id=new_id("wm"),
            customer_id="cust001",
            state_key=S1_WATERMARK_STATE_KEY,
            basis_time=t_withdraw,
            decision_type=DecisionType.REVOKE_EXPLICIT.value,
            updated_at=now,
        )
    )


def _seed_s2(session: Session, now: datetime) -> None:
    """S2 人企家社授权：已撤回 data_share 对照（合法 granted 由 seed 提供）。"""
    session.add(
        m.Consent(
            id=new_id("cns"),
            subject_id="cust006",
            recipient=_PRIMARY_RM,
            purpose="family_governance",
            action_scope="data_share",
            status=ConsentStatus.REVOKED.value,
            valid_from=now - timedelta(days=90),
            valid_to=None,
            granted_at=now - timedelta(days=90),
            revoked_at=now - timedelta(days=1),
            source="branch",
            version=2,
            detail=CONSENT_DETAIL,
            created_at=now - timedelta(days=90),
        )
    )


def _seed_s3(session: Session, now: datetime) -> list[str]:
    """S3 行动闭环：经真实服务入口创建（create→transition→outcome），
    产生审计历史；返回装载的 action_id 列表（含演练）。"""
    from app.schemas.dto import ActionCreate
    from app.security.principal import build_principal
    from app.services.actions import create_action, record_outcome, transition_action

    principal = build_principal(
        actor_id=_PRIMARY_RM,
        roles=("rm",),
        org="branch_hd",
        owner_scope=(_PRIMARY_RM,),
        purpose="customer_service",
    )
    action_ids: list[str] = []

    # 正式任务：教育金方案沟通（care 不强制意图依据，但本包带 intent basis）
    formal, _ = create_action(
        session,
        principal=principal,
        payload=ActionCreate(
            customer_id="cust001",
            action_type="service",
            title="教育金方案沟通（演示）",
            purpose="customer_service",
            recipient=_PRIMARY_RM,
            basis=[{"kind": "intent", "key": "intent:education_fund"}],
            product="education_product",
            target_product="education_product",
            drill=False,
        ),
        now=now - timedelta(days=1),
    )
    formal.created_from = "demo_pack"
    action_ids.append(formal.id)

    transition_action(
        session,
        principal=principal,
        action_id=formal.id,
        to_status="contacted",
        cancel_reason="",
        now=now - timedelta(hours=6),
    )
    record_outcome(
        session,
        principal=principal,
        action_id=formal.id,
        outcome_type="converted",
        idempotency_key=FORMAL_OUTCOME_IDEM,
        source="demo_pack",
        occurred_at=now - timedelta(hours=6),
        manual=True,
        evidence={
            "source": "synthetic_call_record",
            "ref": "demo-s3-call-001",
            "note": "客户确认教育金方案（合成演示数据，非真实收益）",
        },
        now=now - timedelta(hours=6),
    )

    # drill 演练对照：KYC 核对（pending 保持，不混入正式统计）
    drill, _ = create_action(
        session,
        principal=principal,
        payload=ActionCreate(
            customer_id="cust001",
            action_type="service",
            title="KYC 信息核对（演练）",
            purpose="customer_service",
            recipient=_PRIMARY_RM,
            basis=[],
            drill=True,
        ),
        now=now - timedelta(hours=3),
        is_drill=True,
    )
    drill.created_from = "demo_pack"
    action_ids.append(drill.id)
    return action_ids


def _seed_s4(session: Session, now: datetime) -> None:
    """S4 治理纠错：演示谓词 + 超期待核验/争议/分派/取代链。"""
    # 谓词幂等：remove 因被用户主张引用而跳过删除时，重装不得 UNIQUE 冲突
    pred = session.execute(select(m.Predicate).where(m.Predicate.predicate == DEMO_PREDICATE)).scalar_one_or_none()
    if pred is None:
        session.add(
            m.Predicate(
                id=new_id("pred"),
                predicate=DEMO_PREDICATE,
                label_cn="同事关系（演示谓词）",
                direction="directed",
                allowed_subject_types=["PERSON"],
                allowed_fields=[],
                sensitivity="low",
                requires_evidence=False,
                requires_verification=False,
                version=1,
                status="active",
                owner=_PRIMARY_RM,
                approved_by=_LEAD,
                created_at=now,
            )
        )
    session.flush()
    # 待核验且超期 72h：lead SLA 扫描可升级
    _claim(
        session,
        subject_id="cust004",
        object_id="cust005",
        status=ClaimStatus.PENDING_VERIFICATION.value,
        now=now,
        updated_at=now - timedelta(hours=72),
    )
    # 争议中
    _claim(session, subject_id="cust007", object_id="cust008", status=ClaimStatus.DISPUTED.value, now=now)
    # 已分派给次席演示客户经理的待核验
    _claim(
        session,
        subject_id="cust010",
        object_id="cust009",
        status=ClaimStatus.PENDING_VERIFICATION.value,
        now=now,
        owner=_SECOND_RM,
    )
    # 取代链：旧 ACTIVE → SUPERSEDED（known_to 关闭），新主张留 supersedes_id
    old_claim = _claim(
        session,
        subject_id="cust011",
        object_id="cust012",
        status=ClaimStatus.SUPERSEDED.value,
        now=now,
        known_to=now - timedelta(days=1),
    )
    _claim(
        session,
        subject_id="cust011",
        object_id="cust013",
        status=ClaimStatus.ACTIVE.value,
        now=now,
        supersedes_id=old_claim.id,
    )


def _demo_pack_loaded(session: Session) -> bool:
    """本包是否已装载：以本包事件命名空间为锚（幂等检查）。"""
    existing = session.execute(
        select(m.Event.id).where(m.Event.source_namespace == SOURCE_NS).limit(1)
    ).scalar_one_or_none()
    return existing is not None


def _watermark_conflict(session: Session) -> m.Watermark | None:
    """r012/G2：水位冲突预检——返回冲突水位（非 None 即冲突）。

    水位仍属本包装载值（basis_time 等于本包 REVOKED State 的 valid_from
    且 decision_type=REVOKE_EXPLICIT，与 remove_demo_pack 第 6 步同锚定）
    时不构成冲突——reset 可安全清理本包自身水位；只有被后来业务更新过
    的水位（不属于本包）才拒绝装载。
    """
    wm = session.execute(
        select(m.Watermark).where(
            m.Watermark.customer_id == "cust001",
            m.Watermark.state_key == S1_WATERMARK_STATE_KEY,
        )
    ).scalar_one_or_none()
    if wm is None:
        return None
    still_ours = (
        wm.decision_type == DecisionType.REVOKE_EXPLICIT.value
        and session.execute(
            select(m.State.id)
            .where(
                m.State.customer_id == "cust001",
                m.State.state_key == S1_WATERMARK_STATE_KEY,
                m.State.status == StateStatus.REVOKED.value,
                m.State.source_version == DEMO_PACK_VERSION,
                m.State.valid_from == wm.basis_time,
            )
            .limit(1)
        ).scalar_one_or_none()
        is not None
    )
    return None if still_ours else wm


def seed_demo_pack(
    session: Session, *, now: datetime | None = None, reset: bool = False, clock_mode: str = "fixed"
) -> dict:
    """装载四组演示场景；依赖 seed 客户主档，重复装载幂等跳过。

    clock_mode="fixed"（默认）：业务时点由模块常量（T_*，基于
    DEMO_PACK_BASE）派生，跨两次执行可复现，适合自动验收；
    clock_mode="now"：业务时点整体平移到当天（now 为基准），适合现场演示
    新鲜度；两种模式样本内部相对时序一致。业务时点由本次调用局部派生
    （r011/G3：不修改模块全局 T_*，同进程模式切换互不污染）。

    r012/G2（BUG-REBUILD-0015，原子性）：冲突预检在任何副作用（含
    reset 的 remove）之前——被拒绝时原包与后来业务内容均不变，调用方
    commit 不会提交任何删除。
    """
    now = now or DEMO_PACK_BASE
    # r011/G2 + r012/G2：已有非本包水位的 (customer_id, state_key) 唯一键时，
    # 在任何写入/删除前明确拒绝（原子，不留半包、不先删后拒）；
    # 本包自身装载值的水位不算冲突（reset 语义：先清后装可清理本包残留）。
    existing_wm = _watermark_conflict(session)
    if existing_wm is not None:
        return {
            "seeded": False,
            "version": DEMO_PACK_VERSION,
            "conflict": "watermark_exists",
            "detail": (
                "later business watermark exists for intent:wealth_planning; "
                "run seed-demo --remove first or confirm merge policy"
            ),
        }
    if reset:
        remove_demo_pack(session)
    if _demo_pack_loaded(session):
        return {"seeded": False, "version": DEMO_PACK_VERSION, "note": "demo pack already loaded"}
    cust001 = session.execute(select(m.Subject).where(m.Subject.id == "cust001")).scalar_one_or_none()
    if cust001 is None:
        return {
            "seeded": False,
            "version": DEMO_PACK_VERSION,
            "reason": "customers missing; run `python -m app.cli seed` first",
        }

    times = _derive_times(now=now, clock_mode=clock_mode)
    _seed_s1(session, now, times)
    _seed_s2(session, now)
    action_ids = _seed_s3(session, now)
    _seed_s4(session, now)

    session.flush()
    return {
        "seeded": True,
        "version": DEMO_PACK_VERSION,
        "clock_mode": clock_mode,
        "base": now.isoformat(),
        "actions": action_ids,
        "scenarios": ["S1 需求变化", "S2 人企家社授权", "S3 行动闭环", "S4 治理纠错"],
    }


def remove_demo_pack(session: Session, *, dry_run: bool = False) -> dict:
    """按所有权标记精确清除演示样本（r010/G1，BUG-REBUILD-0015）。

    只删除可证明属于本包的记录；用户后建的同谓词主张、业务更新的水位、
    其他来源授权一律保留。聚合数据被后续业务更新时跳过删除并报告冲突
    （skipped_conflicts），不盲目删。dry_run=True 只统计影响清单——
    全部删除路径（含 Evidence）受同一保护，不产生任何写副作用（r011/G1）。
    """
    removed = {
        "claims": 0,
        "claim_evidence": 0,
        "predicate": 0,
        "actions": 0,
        "outcomes": 0,
        "consents": 0,
        "watermarks": 0,
        "states": 0,
        "decisions": 0,
        "assertions": 0,
        "events": 0,
        "evidence": 0,
    }
    conflicts: list[dict] = []

    def _del(obj) -> None:
        if not dry_run:
            session.delete(obj)

    # 1) 演示主张：仅 detail == CLAIM_DETAIL（版本常量精确匹配）；
    #    用户经公开 API 创建的同谓词主张（detail 为用户输入）保留。
    demo_claims = (
        session.execute(select(m.RelationshipClaim).where(m.RelationshipClaim.detail == CLAIM_DETAIL)).scalars().all()
    )
    claim_evidence_ids = [c.evidence_id for c in demo_claims if c.evidence_id]
    for c in demo_claims:
        _del(c)
    removed["claims"] = len(demo_claims)

    # 2) 演示谓词：删除前检查无其他（非本包 detail）主张引用；有引用跳过并报告
    pred = session.execute(select(m.Predicate).where(m.Predicate.predicate == DEMO_PREDICATE)).scalar_one_or_none()
    if pred is not None:
        other_refs = (
            session.execute(
                select(m.RelationshipClaim.id)
                .where(m.RelationshipClaim.predicate == DEMO_PREDICATE, m.RelationshipClaim.detail != CLAIM_DETAIL)
                .limit(1)
            )
            .scalars()
            .all()
        )
        if other_refs:
            conflicts.append(
                {
                    "type": "predicate",
                    "id": pred.id,
                    "reason": "referenced_by_non_demo_claims",
                    "refs": other_refs,
                }
            )
        else:
            _del(pred)
            removed["predicate"] = 1

    # 3) 主张证据：随本包主张删除（按 id 精确取回）
    for ev_id in claim_evidence_ids:
        ev = session.get(m.Evidence, ev_id)
        if ev is not None:
            _del(ev)
            removed["claim_evidence"] += 1

    # 4) 行动与结果：仅 created_from == "demo_pack"（服务入口装载标记）
    actions = session.execute(select(m.Action).where(m.Action.created_from == "demo_pack")).scalars().all()
    for a in actions:
        for outcome in session.execute(select(m.Outcome).where(m.Outcome.action_id == a.id)).scalars():
            # r027/测试污染修复：record_outcome 为每条结果创建 pending 重算 job
            # （dedupe outcome:{id}）。卸载时同步清理，否则 demo 时间(10-19)的
            # pending job 排在队列最老，挤占 /api/events 同步 run_worker(limit=5)
            # 的批次，后续测试新事件不被处理（recompute_status=pending 假象）。
            job = session.execute(
                select(m.RecomputeJob).where(m.RecomputeJob.dedupe_key == f"outcome:{outcome.id}")
            ).scalar_one_or_none()
            if job is not None:
                _del(job)
                removed["recompute_jobs"] = removed.get("recompute_jobs", 0) + 1
            _del(outcome)
            removed["outcomes"] += 1
        _del(a)
        removed["actions"] += 1

    # 5) 撤回 Consent：仅 detail == CONSENT_DETAIL（精确常量，修复残留→重装积 2 条）
    consents = session.execute(select(m.Consent).where(m.Consent.detail == CONSENT_DETAIL)).scalars().all()
    for cns in consents:
        _del(cns)
    removed["consents"] = len(consents)

    # 6) 负向水位：仅当本包 REVOKED State 存在且水位仍等于装载值时删除；
    #    后续业务更新过则跳过并报告冲突（值锚定，不按固定客户+键宽删）
    demo_revoked = (
        session.execute(
            select(m.State).where(
                m.State.customer_id == "cust001",
                m.State.state_key == S1_WATERMARK_STATE_KEY,
                m.State.status == StateStatus.REVOKED.value,
                m.State.source_version == DEMO_PACK_VERSION,
            )
        )
        .scalars()
        .all()
    )
    if demo_revoked:
        wm = session.execute(
            select(m.Watermark).where(
                m.Watermark.customer_id == "cust001",
                m.Watermark.state_key == S1_WATERMARK_STATE_KEY,
            )
        ).scalar_one_or_none()
        if wm is not None:
            still_ours = (
                to_utc_safe(wm.basis_time) == to_utc_safe(demo_revoked[0].valid_from)
                and wm.decision_type == DecisionType.REVOKE_EXPLICIT.value
            )
            if still_ours:
                _del(wm)
                removed["watermarks"] = 1
            else:
                conflicts.append(
                    {
                        "type": "watermark",
                        "id": wm.id,
                        "reason": "updated_by_later_business",
                        "basis_time": wm.basis_time.isoformat() if wm.basis_time else None,
                    }
                )

    # 7) State/Decision/Assertion/Event/Evidence：按版本标记（主链既有口径）
    states = session.execute(select(m.State).where(m.State.source_version == DEMO_PACK_VERSION)).scalars().all()
    for st in states:
        _del(st)
    removed["states"] = len(states)
    decisions = (
        session.execute(select(m.StateDecision).where(m.StateDecision.policy_version == DEMO_PACK_VERSION))
        .scalars()
        .all()
    )
    for d in decisions:
        _del(d)
    removed["decisions"] = len(decisions)
    assertions = (
        session.execute(select(m.Assertion).where(m.Assertion.model_version == DEMO_PACK_VERSION)).scalars().all()
    )
    for ast in assertions:
        _del(ast)
    removed["assertions"] = len(assertions)
    events = session.execute(select(m.Event).where(m.Event.source_namespace == SOURCE_NS)).scalars().all()
    for e in events:
        _del(e)
    removed["events"] = len(events)
    # r011/G1（BUG-REBUILD-0015）：Evidence 不再走批量 SQL delete（绕过
    # dry_run 保护的预览副作用反例）——改按行 ORM 删除走 _del；数量在删除
    # 前统计（r010 版在删除后统计，dry-run 会错报 0）。
    demo_evidence = session.execute(select(m.Evidence).where(m.Evidence.source_namespace == SOURCE_NS)).scalars().all()
    removed["evidence"] = len(demo_evidence)
    for ev in demo_evidence:
        _del(ev)

    if not dry_run:
        session.flush()
    total = sum(removed.values())
    return {
        "removed": total,
        "detail": removed,
        "skipped_conflicts": conflicts,
        "dry_run": dry_run,
        "version": DEMO_PACK_VERSION,
    }
