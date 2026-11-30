"""持久队列、Outbox 与可靠重算。

- 来源接收与持久重算意图同事务；计算失败不要求重新写来源。
- 输入 revision 覆盖所有相关来源内容/版本、客户风险/资产/归属、规则/政策、状态已提交版本。
- 核心发布失败向上报告；commit 版本分配在同事务内原子保证单调。
"""

from __future__ import annotations

from dataclasses import dataclass, replace
from datetime import datetime, timedelta

from sqlalchemy import ColumnElement, false, func, select, update
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.core.ids import canonical_json, new_id, short_hash
from app.db import models as m
from app.domain.contracts import AssertionView, CandidateBatch, IntentPolicy, StateView, WatermarkView
from app.domain.enums import AssertionType, DecisionType, ExtractionStatus, StateStatus, VerificationStatus
from app.domain.policies import intent_policy_from_row, select_active_policy
from app.domain.reducer import reduce_batch
from app.services.audit import audit
from app.services.extraction import extract
from app.services.llm_extractor import build_model_extractor_port

MAX_ATTEMPTS = 5
BACKOFF_SECONDS = [1, 2, 5, 15, 60]
# 执行者租约时长——领取后允许的最长执行窗口；超时视为执行者死亡，
# 任务可被其他消费者重领（恢复语义）。同步入口与后台 worker 并存时同规则。
LEASE_SECONDS = 600


def _rows_affected(result: object) -> int:
    """条件 UPDATE 受影响行数（mypy stub 对 CursorResult.rowcount 不暴露，运行时存在）。"""
    return int(getattr(result, "rowcount", 0) or 0)


def _new_lease_owner() -> str:
    """执行者身份（本进程内唯一）——uuid 片段即可，无需跨进程协商。"""
    return f"worker-{new_id('own').split('_', 1)[-1][:12]}"


@dataclass
class RecomputeOutcome:
    job_id: str
    status: str
    published_states: int
    decisions: int
    error: str = ""


class StaleInputRevision(RuntimeError):
    """捕获—提交窗口内输入快照被并发提交改变，旧批结果拒绝发布。"""

    def __init__(self, captured: str, current: str) -> None:
        super().__init__(f"stale input revision: captured={captured} current={current}")


def capture_input_revision(session: Session, customer_id: str) -> str:
    """完整输入快照：来源内容/版本 + 客户风险/资产/归属 + 政策内容 + 状态已提交版本。

    政策快照含 params 内容与 content_hash：同版本 params 变化必须改变输入 revision。
    标签目录已参与归约
    （TTL 覆盖政策默认窗口），同样必须进入 revision 材料——范围收敛为
    该客户当前 state_keys 关联的 TagDefinition 决策字段（tag/status/
    ttl_hours/version/merged_into），无关标签变化不影响该客户 revision。
    """
    events = session.execute(
        select(m.Event.id, m.Event.content_hash, m.Event.received_at)
        .where(m.Event.customer_id == customer_id)
        .order_by(m.Event.id)
    ).all()
    subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
    policies = session.execute(
        select(
            m.RulePolicy.policy_id,
            m.RulePolicy.version,
            m.RulePolicy.status,
            m.RulePolicy.kind,
            m.RulePolicy.params,
            m.RulePolicy.content_hash,
        ).order_by(m.RulePolicy.policy_id, m.RulePolicy.version)
    ).all()
    states = session.execute(
        select(m.State.state_key, m.State.commit_revision)
        .where(m.State.customer_id == customer_id)
        .order_by(m.State.state_key)
    ).all()
    state_keys = sorted({s.state_key for s in states})
    tags = (
        session.execute(
            select(
                m.TagDefinition.tag,
                m.TagDefinition.status,
                m.TagDefinition.ttl_hours,
                m.TagDefinition.version,
                m.TagDefinition.merged_into,
            )
            .where(m.TagDefinition.tag.in_(state_keys))
            .order_by(m.TagDefinition.tag)
        ).all()
        if state_keys
        else []
    )
    material = {
        "events": [(e.id, e.content_hash, e.received_at.isoformat()) for e in events],
        "subject": None
        if subj is None
        else [
            subj.official_risk_level,
            str(subj.aum),
            subj.owner,
            subj.official_tier,
            subj.updated_at.isoformat(),
        ],
        "policies": [
            [p.policy_id, p.version, p.status, p.kind, dict(p.params or {}), p.content_hash] for p in policies
        ],
        "states": [list(s) for s in states],
        "tags": [list(t) for t in tags],
    }
    return short_hash(canonical_json(material))


def _next_commit_revision(session: Session, customer_id: str) -> int:
    current = session.execute(
        select(func.max(m.State.commit_revision)).where(m.State.customer_id == customer_id)
    ).scalar()
    return int(current or 0) + 1


def _active_state(session: Session, customer_id: str, state_key: str) -> m.State | None:
    """当前 active/review_due（供 Reducer existing_active）：以最新提交为权威，
    最新终止版本遮蔽旧 active，不跳过 revoked 再采纳更旧行。"""
    latest = session.execute(
        select(m.State)
        .where(
            m.State.customer_id == customer_id,
            m.State.state_key == state_key,
        )
        .order_by(m.State.commit_revision.desc(), m.State.created_at.desc())
        .limit(1)
    ).scalar_one_or_none()
    if latest is None or latest.status not in {StateStatus.ACTIVE.value, StateStatus.REVIEW_DUE.value}:
        return None
    return latest


def _get_watermark(session: Session, customer_id: str, state_key: str) -> m.Watermark | None:
    return session.execute(
        select(m.Watermark).where(m.Watermark.customer_id == customer_id, m.Watermark.state_key == state_key)
    ).scalar_one_or_none()


def _intent_policy(session: Session, at: datetime) -> IntentPolicy:
    rows = session.execute(select(m.RulePolicy).where(m.RulePolicy.kind == "intent_ttl")).scalars().all()
    row = select_active_policy(list(rows), at)
    return intent_policy_from_row(row)


class JobLeaseLost(RuntimeError):
    """执行期间任务所有权丢失（被重领/人工干预），旧执行者不得覆盖新状态。"""


class JobLeaseDenied(RuntimeError):
    """原子领取失败（他人已领/任务不可领取），本次不执行不计数。"""

    def __init__(self, job_id: str = "") -> None:
        super().__init__(f"lease denied: {job_id}")
        self.job_id = job_id


def claim_job(
    session: Session,
    job_id: str,
    now: datetime,
    *,
    owner: str = "",
    lease_seconds: int = LEASE_SECONDS,
) -> tuple[str, int] | None:
    """原子领取任务（条件 UPDATE 抢占）。

    可领取条件（与 _claimable 一致）：
    - pending/failed 且退避到期 且 租约空闲或过期：常规领取；
    - running 且租约已过期：执行者死亡后的恢复重领。

    满足时单语句置 running + 登记本执行者租约并原子自增 attempt；受影响
    行数为 0 即他人已领/条件不符，返回 None。条件 UPDATE 在 SQLite 上以
    单语句行级写锁保证互斥。

    领取在独立短事务内提交（先 rollback 结束外层读快照，UPDATE 后 commit
    立即可见）。返回 (lease_owner, attempt 快照)——其他执行者重领会再次
    自增并改写 lease_owner，终态条件写据此判定所有权已被推进。
    """
    now = to_utc(now)
    owner = owner or _new_lease_owner()
    session.rollback()  # 结束外层读快照，保证条件 UPDATE 能看到他人已提交的领取
    claimed = session.execute(
        update(m.RecomputeJob)
        .where(m.RecomputeJob.id == job_id, _claimable(now))
        .values(
            status="running",
            lease_owner=owner,
            lease_until=now + timedelta(seconds=lease_seconds),
            attempt=m.RecomputeJob.attempt + 1,
            updated_at=now,
        )
    )
    claimed_count = _rows_affected(claimed)
    if claimed_count == 0:
        session.rollback()
        return None
    row = session.execute(select(m.RecomputeJob.attempt).where(m.RecomputeJob.id == job_id)).first()
    session.commit()
    attempt = int(row[0]) if row else 0
    return owner, attempt


def _claimable(now: datetime) -> ColumnElement[bool]:
    """候选/可领取条件（run_worker 圈候选与 claim_job 条件 UPDATE 共用）。

    - pending/failed 且退避到期（**不按租约过滤**——SELECT 圈候选不做互斥，
      原子裁决在 claim 的条件 UPDATE：两个消费者都看到同一 pending 行时
      只有一个能领取成功，另一个收到 JobLeaseDenied）；
    - running 且租约已过期（或无租约的旧残留行）：执行者死亡后的恢复重领
      （LEASE_SECONDS 即最长执行窗口，超时视为执行者不再回来）。

    注意 pending/failed 分支不要求租约空闲：租约只在 running 期间有意义；
    failed 终态已由 _finalize_failed/_release_lease 清空租约，未清空的
    残留由 running+过期分支兜底。
    """
    retry_due = (m.RecomputeJob.next_retry_at.is_(None)) | (m.RecomputeJob.next_retry_at <= now)
    lease_expired = (m.RecomputeJob.lease_until.is_(None)) | (m.RecomputeJob.lease_until <= now)
    return (m.RecomputeJob.status.in_(["pending", "failed"]) & retry_due) | (
        (m.RecomputeJob.status == "running") & lease_expired
    )


def _release_lease(session: Session, job_id: str, owner: str, attempt_limit: int | None, now: datetime) -> bool:
    """提交时点所有权校验（终态条件写）。

    单语句条件 UPDATE：仅当任务行仍由本执行者持有（lease_owner 未被重领
    改写、attempt 未被其他执行者推进超过本执行者的推进幅度）时释放租约。
    返回 False 即他人已接管——调用方必须回滚本次全部派生写入（旧执行者
    不覆盖新发布）。条件在数据库行上原子判定，不受会话旧快照影响。
    """
    cond = [m.RecomputeJob.id == job_id, m.RecomputeJob.lease_owner == owner]
    if attempt_limit is not None:
        cond.append(m.RecomputeJob.attempt <= attempt_limit)
    released = session.execute(
        update(m.RecomputeJob).where(*cond).values(lease_owner="", lease_until=None, updated_at=now)
    )
    return _rows_affected(released) > 0


def _finalize_failed(
    session: Session,
    job_id: str,
    owner: str,
    now: datetime,
    *,
    error: str,
    attempt_limit: int | None,
) -> RecomputeOutcome:
    """失败终态条件写——仍持有所有权才落 failed/dead（含退避与租约释放）。

    attempt 已在领取时原子自增（每次执行恰好计一次），此处不再加——
    双重自增会使 MAX_ATTEMPTS 提前触顶。所有权已丢失（他人重领）→
    不改写任务行，返回 superseded；行写冲突（他人持写锁）→ 回滚，
    同样不改写他人状态——任务保持其已提交状态，过期租约由后续
    run_worker 恢复重领兜底。
    """
    try:
        row = session.execute(select(m.RecomputeJob.attempt).where(m.RecomputeJob.id == job_id)).first()
        attempt = int(row[0]) if row else 0
        if attempt >= MAX_ATTEMPTS:
            values: dict = {"status": "dead", "next_retry_at": None}
        else:
            delay = BACKOFF_SECONDS[min(attempt, len(BACKOFF_SECONDS) - 1)]
            values = {"status": "failed", "next_retry_at": now + timedelta(seconds=delay)}
        cond = [m.RecomputeJob.id == job_id, m.RecomputeJob.lease_owner == owner]
        if attempt_limit is not None:
            cond.append(m.RecomputeJob.attempt <= attempt_limit)
        res = session.execute(
            update(m.RecomputeJob)
            .where(*cond)
            .values(error=error, updated_at=now, lease_owner="", lease_until=None, **values)
        )
        if _rows_affected(res) == 0:
            return RecomputeOutcome(job_id, "superseded", 0, 0, "lease_lost_rollback")
        return RecomputeOutcome(job_id, str(values["status"]), 0, 0, error)
    except Exception:  # 行写冲突（他人持锁/已接管）：不改写他人状态
        session.rollback()
        return RecomputeOutcome(job_id, "superseded", 0, 0, "finalize_conflict_rollback")


def process_job(
    session: Session,
    job: m.RecomputeJob,
    now: datetime,
    *,
    lease_owner: str = "",
    lease_attempt: int | None = None,
) -> RecomputeOutcome:
    """按任务 kind 分发可执行载荷：

    - recompute + source_event_id：事件驱动重算（主链）
    - recompute 无 source_event_id（Outcome 回流等）：客户级投影重算
    - boundary/state_ttl：State TTL 到期 → EXPIRE（无需 Event）
    - boundary/consent_expiry、boundary/review_due：客户级重算/复核

    未显式持有时进入即先原子领取（claim_job 条件 UPDATE 抢占），
    领取失败（他人已领/不可领取）抛 JobLeaseDenied 由调用方跳过——两个
    消费者 SELECT 到同一 pending 任务时只有一个能真正执行。执行收尾用
    终态条件写（_release_lease）在提交时点校验所有权：他人已接管则抛
    JobLeaseLost，本次全部派生写入回滚（旧执行者不覆盖新发布）。显式
    传入 lease_owner/lease_attempt 表示调用方已经领取（崩溃恢复/迟到
    执行者场景），不再重复领取。
    """
    now = to_utc(now)
    if not lease_owner:
        claimed = claim_job(session, job.id, now)
        if claimed is None:
            raise JobLeaseDenied(job.id)
        lease_owner, lease_attempt = claimed
        # 领取已独立提交：刷新 ORM 对象到领取后的行状态（claim 走 Core UPDATE，ORM 不感知）
        session.expire(job)
        job = session.execute(select(m.RecomputeJob).where(m.RecomputeJob.id == job.id)).scalar_one()
    # 仅登记本执行者身份（lease_owner 为空说明上游已置 running），attempt
    # 已在领取时原子自增，这里不再重复加——重复加会使终态条件写的 attempt 上限失真。
    if job.lease_owner != lease_owner:
        # 会话对象状态落后于领取提交（旧快照），以领取为准
        job.lease_owner = lease_owner
    job.status = "running"
    job.updated_at = now
    session.flush()

    try:
        if job.kind == "boundary" and job.boundary_kind == "state_ttl":
            outcome = _process_boundary_state_ttl(session, job, now)
        elif job.kind == "boundary":  # consent_expiry / review_due：客户级重算
            outcome = _process_customer_recompute(session, job, now)
        else:
            event = None
            outcome = None
            if job.source_event_id:
                event = session.execute(select(m.Event).where(m.Event.id == job.source_event_id)).scalar_one_or_none()
                if event is None:
                    # 显式指向不存在的事件：数据完整性故障，保留旧失败语义（REL-10）
                    # 失败必须带退避——next_retry_at 为空会使任务立即可被
                    # 重领（无退避自旋烧 attempt）。attempt 已在领取时自增。
                    job.status = "failed"
                    job.error = "source event missing"
                    job.updated_at = now
                    delay = BACKOFF_SECONDS[min(max(job.attempt, 1), len(BACKOFF_SECONDS) - 1)]
                    job.next_retry_at = now + timedelta(seconds=delay)
                    outcome = RecomputeOutcome(job.id, job.status, 0, 0, job.error)
                else:
                    outcome = _process_event_recompute(session, job, event, now)
            if event is None and outcome is None:
                # 未指定来源事件的任务（Outcome 回流等）：客户级投影重算，不算失败
                outcome = _process_customer_recompute(session, job, now)
        # 迟到提交防护：终态条件写校验所有权——他人已重领时本执行者
        # 回滚全部派生写入（含上面 flush 的任务行改动），不覆盖新发布。
        # attempt 上限 = 领取时快照（领取已自增，本执行者不得推进超过它）。
        # 通过后同步 ORM 对象租约字段——否则 commit 时 ORM flush 会用旧值
        # （本执行者）覆盖条件写已清空的租约。
        if not _release_lease(session, job.id, lease_owner, lease_attempt, now):
            raise JobLeaseLost(job.id)
        job.lease_owner = ""
        job.lease_until = None
    except StaleInputRevision as exc:
        # 捕获—提交窗口输入被并发改变：旧批结果拒绝，任务退避重试（新快照重新计算）
        session.rollback()
        outcome = _finalize_failed(
            session,
            job.id,
            lease_owner,
            now,
            error=f"{type(exc).__name__}: {exc}"[:500],
            attempt_limit=lease_attempt,
        )
    except JobLeaseLost:
        # 旧执行者放弃本次派生写入（回滚），不修改任务行（新执行者
        # 已接管）——尝试日志只记录本执行者视角结果，业务副作用唯一。
        session.rollback()
        outcome = RecomputeOutcome(job.id, "superseded", 0, 0, "lease_lost_rollback")
    except Exception as exc:  # 计算失败：不污染状态，记录可恢复
        session.rollback()
        outcome = _finalize_failed(
            session,
            job.id,
            lease_owner,
            now,
            error=f"{type(exc).__name__}: {exc}"[:500],
            attempt_limit=lease_attempt,
        )

    # 重算成功/失败真实计数（终态一次）
    from app.services.metrics import M_RECOMPUTE_FAIL, M_RECOMPUTE_OK, incr

    if outcome is None:  # pragma: no cover - 所有分支必须产出终态
        outcome = RecomputeOutcome(job.id, job.status, 0, 0, job.error)
    if outcome.status == "succeeded":
        incr(session, M_RECOMPUTE_OK, now=now)
    elif outcome.status == "superseded":
        pass  # 他人已接管（非失败），不虚增失败计数
    else:
        incr(session, M_RECOMPUTE_FAIL, now=now)
    return outcome


def _process_boundary_state_ttl(session: Session, job: m.RecomputeJob, now: datetime) -> RecomputeOutcome:
    """State TTL 到期边界：EXPIRE 最新 active 版本（无需来源 Event）。"""
    # dedupe_key 形如 boundary:state_ttl:{state_id}
    state_id = job.dedupe_key.rsplit(":", 1)[-1]
    st = session.execute(select(m.State).where(m.State.id == state_id)).scalar_one_or_none()
    if st is None or st.status != StateStatus.ACTIVE.value:
        job.status = "succeeded"
        job.updated_at = now
        job.error = ""
        return RecomputeOutcome(job.id, job.status, 0, 0)
    if st.valid_to is None or now < to_utc(st.valid_to):
        # 尚未到期（重放/并发）：不重复入队也不误撤
        job.status = "succeeded"
        job.updated_at = now
        job.error = ""
        return RecomputeOutcome(job.id, job.status, 0, 0)

    # 同一 state_key 按最新提交版本裁决（/D-STATE-TTL）：
    # 旧版本 TTL 任务不能使新版本失效。若已存在更新提交版本（续期/重发布/已终止），
    # 该边界任务直接成功，不再生成遮蔽新版本的 EXPIRE。
    latest_id = session.execute(
        select(m.State.id)
        .where(
            m.State.customer_id == st.customer_id,
            m.State.state_key == st.state_key,
        )
        .order_by(m.State.commit_revision.desc(), m.State.created_at.desc())
        .limit(1)
    ).scalar_one_or_none()
    if latest_id is not None and latest_id != st.id:
        job.status = "succeeded"
        job.updated_at = now
        job.error = ""
        return RecomputeOutcome(job.id, job.status, 0, 0)

    customer_id = st.customer_id
    commit_rev = _next_commit_revision(session, customer_id)
    # 成因区分——C 截止截断的窗口到期 reason=claim_deadline_elapsed
    # （客户明示期限失效），自然 TTL 到期保持 valid_window_elapsed。
    deadline_applied = bool((st.value or {}).get("claim_deadline_applied"))
    expire_reason = "claim_deadline_elapsed" if deadline_applied else "valid_window_elapsed"
    expired = m.State(
        id=new_id("st"),
        customer_id=customer_id,
        state_type=st.state_type,
        state_key=st.state_key,
        value=dict(st.value or {}),
        status=StateStatus.EXPIRED.value,
        verification=st.verification,
        evidence_ids=list(st.evidence_ids or []),
        prev_state_id=st.id,
        valid_from=now,
        valid_to=None,
        as_of=now,
        source_version=st.source_version,
        rule_version=st.rule_version,
        derivation_version=st.derivation_version,
        commit_revision=commit_rev,
        reason=expire_reason,
        created_at=now,
    )
    session.add(expired)
    session.add(
        m.StateDecision(
            id=new_id("dec"),
            customer_id=customer_id,
            state_key=st.state_key,
            decision_type=DecisionType.EXPIRE.value,
            basis={
                "valid_to": st.valid_to.isoformat(),
                "boundary": "state_ttl",
                "claim_deadline_applied": deadline_applied,
            },
            reason=expire_reason,
            prev_state_id=st.id,
            prev_version=st.commit_revision,
            policy_version="boundary@v1",
            derivation_version=1,
            replay_key=f"expire:{customer_id}:{st.state_key}",
            created_at=now,
        )
    )
    _refresh_projection(session, customer_id, now, capture_input_revision(session, customer_id), "complete")
    job.status = "succeeded"
    job.updated_at = now
    job.error = ""
    audit(
        session,
        at=now,
        actor="system:boundary",
        action="state.expire",
        target=st.id,
        reason=expire_reason,
        trace_id=job.id,
        context={
            "state_key": st.state_key,
            "customer_id": customer_id,
            "claim_deadline_applied": deadline_applied,
        },
    )
    return RecomputeOutcome(job.id, job.status, 1, 1)


def _process_customer_recompute(session: Session, job: m.RecomputeJob, now: datetime) -> RecomputeOutcome:
    """无来源事件的客户级任务（Outcome 回流/同意到期/复核到期）：重算投影。"""
    customer_id = job.customer_id
    revision = capture_input_revision(session, customer_id)
    job.input_revision = revision
    _refresh_projection(session, customer_id, now, revision, "complete")
    job.status = "succeeded"
    job.updated_at = now
    job.error = ""
    session.add(
        m.OutboxEvent(
            id=new_id("obx"),
            aggregate_type="customer",
            aggregate_id=customer_id,
            event_type="profile.recomputed",
            payload={"customer_id": customer_id, "revision": revision, "decisions": 0},
            status="pending",
            created_at=now,
        )
    )
    audit(
        session,
        at=now,
        actor="system:recompute",
        action="profile.recompute",
        target=customer_id,
        reason="customer_level_no_event",
        version=revision,
        trace_id=job.id,
    )
    return RecomputeOutcome(job.id, job.status, 0, 0)


def _process_event_recompute(session: Session, job: m.RecomputeJob, event: m.Event, now: datetime) -> RecomputeOutcome:
    """事件驱动主链：抽取 → 候选 → Reducer → 发布。

    发布唯一性三层保证（不依赖事件级"已抽取即拒绝"）：
    1. ingest 来源幂等：同键同内容不建新 Event/job；
    2. claim 原子领取：同一 job 行只有一个执行者（claim_job 条件 UPDATE）；
    3. 状态机：succeeded/dead 不再进入候选（_claimable 不含终态）。
    同事件的独立重算任务（运维/测试手工建 job、失败重试）是合法路径，
    不用"同事件已有 ExtractionRun"拒绝——那会误伤 重试与重算语义；
    其发布收敛由 commit_revision 单调 + _active_state 最新版本遮蔽保证。
    """
    customer_id = event.customer_id
    revision = capture_input_revision(session, customer_id)

    # 上下文主题：唯一的当前活跃意图，用于无主题的模糊变化（SEM-09）。
    # 经共享裁决取当前 active（最新终止版本遮蔽旧 active），不直接 SQL 筛 status。
    from app.services.actions import active_topics as _current_active_topics

    active_topic_set = _current_active_topics(session, customer_id, now)
    context_topic = next(iter(active_topic_set)) if len(active_topic_set) == 1 else None
    event_speaker_pre = str((event.payload or {}).get("speaker", "") or "")

    # 抽取前先提交读侧准备（revision 捕获/幂等兜底/上下文主题）并
    # 结束事务——LLM 抽取可能耗时数秒，期间不持任何读快照或写锁（行已被
    # claim 为 running+租约保护，其他消费者不会领取）。关键：抽取后重开的事务
    # 必须是新快照，重验才能看到抽取窗口内其他会话的真实提交（若抽取期间
    # 保持读事务打开，快照隔离会遮蔽并发写入，重验将恒通过而保护失效）。
    job.input_revision = revision
    session.flush()
    session.commit()

    result = extract(
        customer_id=customer_id,
        text=event.raw_text,
        occurred_at=event.occurred_at,
        event_id=event.id,
        source_id=event.accepted_source_id,
        context_topic=context_topic,
        model_port=build_model_extractor_port(),
    )
    # 抽取后重开新事务（新快照）并重新加载行；重验读取当前已提交状态
    session.expire_all()
    job = session.execute(select(m.RecomputeJob).where(m.RecomputeJob.id == job.id)).scalar_one()
    event = session.execute(select(m.Event).where(m.Event.id == event.id)).scalar_one()
    # 并发保护：抽取可能耗时（模型主链），提交前重验输入快照；
    # 捕获后政策/事件/状态被并发提交改变 → 本批结果过期，拒绝发布（重试将取到新快照）。
    current_revision = capture_input_revision(session, customer_id)
    if current_revision != revision:
        raise StaleInputRevision(revision, current_revision)
    # 事件级 speaker：conversations 来源的 assistant/third_party 陈述
    # 不归客户本人。仅覆盖规则降级产出的默认 customer；模型候选自带 speaker 已保留。
    event_speaker = event_speaker_pre
    if event_speaker in {"assistant", "third_party"}:
        for dto in result.assertions:
            if dto.speaker == "customer":
                dto.speaker = event_speaker
                dto.subject_ref = "assistant" if event_speaker == "assistant" else "third_party"
    run = m.ExtractionRun(
        id=result.run_id,
        customer_id=customer_id,
        event_id=event.id,
        input_manifest=result.input_manifest,
        source_hashes=result.source_hashes,
        status=result.status,
        quality=result.quality,
        coverage=result.coverage,
        failed_sources=result.failed_sources,
        unprocessed_sources=result.unprocessed_sources,
        truncated_sources=result.truncated_sources,
        abstentions=result.abstentions,
        model_version=result.model_version,
        rule_version=result.rule_version,
        prompt_version=result.prompt_version,
        created_at=now,
    )
    session.add(run)

    assertion_rows: list[m.Assertion] = []
    by_topic: dict[str, list[AssertionView]] = {}
    for dto in result.assertions:
        # 意图 C 独立时态窗口落库。缺省语义：
        # - valid_from：候选/规则未给出 → evidence_time（适用从发生时点起）；
        # - valid_to：未明示截止 → NULL（未知，不伪造）；
        # - known_from：系统获知时点 → 事件 received_at（迟到获知不改写证据时间）；
        # - known_to：获知窗口结束未知 → NULL。
        c_valid_from = dto.valid_from if dto.valid_from is not None else dto.evidence_time
        c_known_from = event.received_at
        row = m.Assertion(
            id=dto.assertion_id,
            customer_id=customer_id,
            extraction_run_id=result.run_id,
            event_id=event.id,
            evidence_id=event.evidence_id,
            topic=dto.topic,
            speaker=dto.speaker,
            subject_ref=dto.subject_ref,
            predicate=dto.predicate,
            object_ref=dto.object_ref,
            polarity=dto.polarity,
            assertion_type=dto.assertion_type,
            condition_text=dto.condition_text,
            condition_resolved=dto.condition_resolved,
            confidence=dto.confidence,
            evidence_time=dto.evidence_time,
            valid_from=c_valid_from,
            valid_to=dto.valid_to,
            known_from=c_known_from,
            known_to=None,
            model_version=result.model_version,
            rule_version=result.rule_version,
            prompt_version=result.prompt_version,
            sequence_no=dto.sequence_no,
            created_at=now,
        )
        session.add(row)
        assertion_rows.append(row)
        if dto.topic:
            by_topic.setdefault(dto.topic, []).append(
                AssertionView(
                    id=dto.assertion_id,
                    topic=dto.topic,
                    speaker=dto.speaker,
                    subject_ref=dto.subject_ref,
                    predicate=dto.predicate,
                    object_ref=dto.object_ref,
                    polarity=dto.polarity,
                    assertion_type=dto.assertion_type,
                    condition_text=dto.condition_text,
                    condition_resolved=dto.condition_resolved,
                    confidence=dto.confidence,
                    evidence_id=event.evidence_id or "",
                    evidence_time=dto.evidence_time,
                    valid_from=c_valid_from,
                    valid_to=dto.valid_to,
                    known_from=c_known_from,
                    known_to=None,
                    sequence_no=dto.sequence_no,
                    source_namespace=event.source_namespace,
                    source_event_id=event.id,
                )
            )

    base_policy = _intent_policy(session, now)
    published = 0
    total_decisions = 0
    commit_rev = _next_commit_revision(session, customer_id)

    for topic, assertions in by_topic.items():
        state_key = f"intent:{topic}"
        # 注册目录中 active 标签带 ttl_hours 时，
        # 该 intent 键的有效窗口按标签 TTL 起算，覆盖政策默认 ttl_days。
        policy = base_policy
        tag_row = session.execute(
            select(m.TagDefinition).where(m.TagDefinition.tag == state_key, m.TagDefinition.status == "active")
        ).scalar_one_or_none()
        if tag_row is not None and tag_row.ttl_hours:
            policy = replace(base_policy, tag_ttl_hours=int(tag_row.ttl_hours))
        existing = _active_state(session, customer_id, state_key)
        wm = _get_watermark(session, customer_id, state_key)

        # 跨来源同时点冲突裁决。与本批不同 namespace 的未决断言合并进本批，
        # 一正一负且顺序未知 → review_due，不按处理先后选赢家。
        # 同 namespace 的历史断言内序可信，不算跨来源冲突。
        other_source: list[AssertionView] = []
        same_time_cond: ColumnElement[bool] = (
            m.Assertion.evidence_time == event.occurred_at if event.occurred_at else false()
        )
        rows = (
            session.execute(
                select(m.Assertion)
                .where(
                    m.Assertion.customer_id == customer_id,
                    m.Assertion.topic == topic,
                    m.Assertion.assertion_type.in_(["ASSERT_NEED", "WITHDRAW_NEED", "UNCERTAIN_CHANGE"]),
                    m.Assertion.evidence_time.is_not(None),
                    same_time_cond,
                )
                .order_by(m.Assertion.created_at.desc())
                .limit(50)
            )
            .scalars()
            .all()
        )
        seen_ids = {a.id for a in assertions}
        for r in rows:
            if r.id in seen_ids:
                continue
            # 取该历史断言的来源事件：只有"同一事件"内 sequence_no 才给出可信顺序；
            # 同 namespace 不同事件的同时点断言顺序未知，并入裁决。
            hist_event = (
                session.execute(select(m.Event).where(m.Event.id == r.event_id)).scalar_one_or_none()
                if r.event_id
                else None
            )
            if hist_event is not None and r.event_id == event.id:
                continue  # 同一事件重算：内序可信（sequence_no），不并入冲突裁决
            hist_ns = hist_event.source_namespace if hist_event else ""
            other_source.append(
                AssertionView(
                    id=r.id,
                    topic=r.topic,
                    speaker=r.speaker,
                    subject_ref=r.subject_ref,
                    predicate=r.predicate,
                    object_ref=r.object_ref,
                    polarity=r.polarity,
                    assertion_type=r.assertion_type,
                    condition_text=r.condition_text,
                    condition_resolved=r.condition_resolved,
                    confidence=float(r.confidence) if r.confidence is not None else None,
                    evidence_id=r.evidence_id or "",
                    evidence_time=r.evidence_time,
                    # 历史断言四窗口照实携带（旧行 NULL=未知，不伪造）
                    valid_from=r.valid_from,
                    valid_to=r.valid_to,
                    known_from=r.known_from,
                    known_to=r.known_to,
                    sequence_no=r.sequence_no,
                    source_namespace=hist_ns,
                    source_event_id=r.event_id or "",
                )
            )

        merged = list(assertions) + other_source
        source_order_known = not other_source

        # 历史误派生识别——当前 active S 存在
        # 且本批覆盖完整时，若本批断言把既有 S 的证据来源重新判为
        # THIRD_PARTY_REPORT（经理/第三方建议转述）或无客户正向断言且
        # 存在明确否认语义，则构造 correct_invalid_evidence（CORRECT_INVALID
        # 留理由，不伪称客户主动撤回）。不满足识别条件时 None（保持原行为）。
        correct_evidence: dict | None = None
        if existing is not None and result.status == ExtractionStatus.COMPLETE.value:
            evidence_ids = [a.evidence_id for a in merged if a.evidence_id]
            has_third_party_report = any(a.assertion_type == AssertionType.THIRD_PARTY_REPORT.value for a in merged)
            has_customer_assert = any(
                a.assertion_type == AssertionType.ASSERT_NEED.value and a.speaker == "customer" for a in merged
            )
            if has_third_party_report and not has_customer_assert:
                correct_evidence = {
                    "misderivation_kind": "manager_advice_reported_as_customer_need",
                    "note": (
                        "历史 active S 的证据被重判为第三方/经理建议转述（THIRD_PARTY_REPORT），"
                        "非客户本人已表达需求；按 CORRECT_INVALID 保留误派生原因，"
                        "不视为客户主动撤回"
                    ),
                    "evidence_ids": evidence_ids,
                    "source_assertion_ids": [a.id for a in merged if a.evidence_id],
                }

        batch = CandidateBatch(
            customer_id=customer_id,
            state_key=state_key,
            state_type="intent",
            assertions=tuple(merged),
            existing_active=None
            if existing is None
            else StateView(
                id=existing.id,
                state_key=existing.state_key,
                status=existing.status,
                verification=existing.verification,
                valid_from=existing.valid_from,
                valid_to=existing.valid_to,
                commit_revision=existing.commit_revision,
                value=existing.value,
            ),
            watermark=None if wm is None else WatermarkView(wm.basis_time, wm.decision_type),
            coverage_complete=result.status == ExtractionStatus.COMPLETE.value,
            as_of=now,
            source_order_known=source_order_known,
            correct_invalid_evidence=correct_evidence,
        )
        decisions = reduce_batch(batch, policy)
        for dec in decisions:
            total_decisions += 1
            session.add(
                m.StateDecision(
                    id=new_id("dec"),
                    customer_id=customer_id,
                    state_key=state_key,
                    decision_type=dec.decision_type,
                    basis=dec.basis,
                    reason=dec.reason,
                    prev_state_id=dec.prev_state_id,
                    prev_version=dec.prev_version,
                    new_window_from=dec.new_window_from,
                    new_window_to=dec.new_window_to,
                    evidence_ids=dec.evidence_ids,
                    policy_version=f"{policy.policy_id}@v{policy.version}",
                    derivation_version=1,
                    replay_key=dec.replay_key,
                    created_at=now,
                )
            )
            published += _apply_decision(session, customer_id, state_key, dec, commit_rev, now, existing, event)
            # （S-MEMORY-FULL-CORRECTION-CONTROL）：
            # 同批次每个 Decision 递增 commit_revision——Reducer 决策顺序即
            # 发布顺序，后写遮蔽先写；纠正/撤回不被同 revision 的先写 ACTIVE
            # 在投影/查询中遮蔽（query_states/_refresh_projection 按 revision
            # 取最新，平局消失）。
            commit_rev += 1

    # 投影：同一事务发布
    _refresh_projection(session, customer_id, now, revision, result.status)

    event.recompute_status = "succeeded"
    job.status = "succeeded"
    job.updated_at = now
    job.error = ""

    session.add(
        m.OutboxEvent(
            id=new_id("obx"),
            aggregate_type="customer",
            aggregate_id=customer_id,
            event_type="profile.recomputed",
            payload={"customer_id": customer_id, "revision": revision, "decisions": total_decisions},
            status="pending",
            created_at=now,
        )
    )
    audit(
        session,
        at=now,
        actor="system:recompute",
        action="profile.recompute",
        target=customer_id,
        reason="succeeded",
        version=revision,
        trace_id=job.id,
        context={"published_states": published, "decisions": total_decisions},
    )
    return RecomputeOutcome(job.id, job.status, published, total_decisions)


def _apply_decision(
    session: Session,
    customer_id: str,
    state_key: str,
    dec,
    commit_rev: int,
    now: datetime,
    existing: m.State | None,
    event: m.Event,
) -> int:
    """应用决策到 State 表。返回新增/更新 state 数。"""
    dtype = dec.decision_type

    if dtype == DecisionType.UPSERT_ACTIVE.value:
        new_state = m.State(
            id=new_id("st"),
            customer_id=customer_id,
            state_type="intent",
            state_key=state_key,
            value={
                "topic": state_key.split(":", 1)[-1],
                "asserted": True,
                # C 截止截断标记随 State 携带——到期边界扫描生成
                # EXPIRE 决策时据此区分 claim_deadline_elapsed 与自然 TTL。
                "claim_deadline_applied": bool(
                    (dec.basis or {}).get("state_window_policy", {}).get("claim_deadline_applied")
                ),
            },
            status=StateStatus.ACTIVE.value,
            verification=dec.verification or VerificationStatus.INFERRED_VALID.value,
            confidence=dec.confidence,
            evidence_ids=dec.evidence_ids,
            prev_state_id=dec.prev_state_id,
            valid_from=dec.new_window_from,
            valid_to=dec.new_window_to,
            as_of=now,
            source_version=event.source_namespace,
            rule_version="intent-rules-v1",
            derivation_version=1,
            commit_revision=commit_rev,
            reason=dec.reason,
            created_at=now,
        )
        session.add(new_state)
        return 1

    if dtype in {DecisionType.REVOKE_EXPLICIT.value, DecisionType.EXPIRE.value, DecisionType.CORRECT_INVALID.value}:
        status = {
            DecisionType.REVOKE_EXPLICIT.value: StateStatus.REVOKED.value,
            DecisionType.EXPIRE.value: StateStatus.EXPIRED.value,
            DecisionType.CORRECT_INVALID.value: StateStatus.CORRECTED.value,
        }[dtype]
        new_state = m.State(
            id=new_id("st"),
            customer_id=customer_id,
            state_type="intent",
            state_key=state_key,
            value={"topic": state_key.split(":", 1)[-1], "asserted": False},
            status=status,
            verification=VerificationStatus.UNVERIFIED.value,
            evidence_ids=dec.evidence_ids,
            prev_state_id=dec.prev_state_id,
            valid_from=now,
            valid_to=None,
            as_of=now,
            source_version=event.source_namespace,
            rule_version="intent-rules-v1",
            derivation_version=1,
            commit_revision=commit_rev,
            reason=dec.reason,
            created_at=now,
        )
        session.add(new_state)
        # 撤回/纠错留负向水位，阻止更早肯定复活
        basis_time = now
        if dec.basis.get("evidence_time"):
            from app.core.clock import parse_iso

            basis_time = parse_iso(dec.basis["evidence_time"])
        wm = _get_watermark(session, customer_id, state_key)
        if wm is None:
            wm = m.Watermark(
                id=new_id("wm"),
                customer_id=customer_id,
                state_key=state_key,
                basis_time=basis_time,
                decision_type=dtype,
                updated_at=now,
            )
            session.add(wm)
        else:
            # SQLite DateTime 读回 naive：统一 aware 再比较，避免 offset-naive/aware TypeError
            from app.core.clock import to_utc as _to_utc

            wm.basis_time = max(_to_utc(wm.basis_time), basis_time)
            wm.decision_type = dtype
            wm.updated_at = now
        return 1

    if dtype == DecisionType.MARK_REVIEW_DUE.value:
        new_state = m.State(
            id=new_id("st"),
            customer_id=customer_id,
            state_type="intent",
            state_key=state_key,
            value={"topic": state_key.split(":", 1)[-1], "review": True},
            status=StateStatus.REVIEW_DUE.value,
            verification=existing.verification if existing else VerificationStatus.UNVERIFIED.value,
            evidence_ids=dec.evidence_ids,
            prev_state_id=dec.prev_state_id,
            valid_from=existing.valid_from if existing else now,
            valid_to=existing.valid_to if existing else None,
            as_of=now,
            source_version=event.source_namespace,
            rule_version="intent-rules-v1",
            derivation_version=1,
            commit_revision=commit_rev,
            reason=dec.reason,
            created_at=now,
        )
        session.add(new_state)
        return 1

    return 0


def _refresh_projection(session: Session, customer_id: str, now: datetime, revision: str, status: str) -> None:
    states = (
        session.execute(
            select(m.State).where(m.State.customer_id == customer_id).order_by(m.State.commit_revision.desc())
        )
        .scalars()
        .all()
    )
    # 当前态裁决与查询出口一致：最新终止版本遮蔽旧 active
    latest_by_key: dict[str, m.State] = {}
    for s in states:
        latest_by_key.setdefault(s.state_key, s)
    active = [
        s
        for s in states
        if latest_by_key.get(s.state_key) is s and s.status in {StateStatus.ACTIVE.value, StateStatus.REVIEW_DUE.value}
    ]
    subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
    score = None
    if subj is not None:
        from app.domain.scoring import compute_score

        # 缺数合同同口径——compute_score None 时投影 score=None
        # （current_score 消费者据此按"分数未知"处理，不兜底默认分）。
        computed = compute_score(subj)
        score = str(computed) if computed is not None else None
    generation = (
        session.execute(
            select(func.max(m.ProfileProjection.generation)).where(m.ProfileProjection.customer_id == customer_id)
        ).scalar()
        or 0
    ) + 1
    session.add(
        m.ProfileProjection(
            id=new_id("prj"),
            customer_id=customer_id,
            generation=generation,
            as_of=now,
            input_revision=revision,
            stale=status != ExtractionStatus.COMPLETE.value,
            quality="ok" if status == ExtractionStatus.COMPLETE.value else status,
            summary={"intents": [{"key": s.state_key, "status": s.status} for s in active], "score": score},
            state_ids=[s.id for s in active],
            created_at=now,
        )
    )


def run_worker(session: Session, now: datetime, limit: int = 20) -> list[RecomputeOutcome]:
    """处理 pending/failed 且到期的任务；重启后恢复收敛。

    候选 SELECT 圈定 pending/failed 到期行（**不按租约过滤**——
    互斥不靠 SELECT，claim 的条件 UPDATE 才是原子裁决点：两个消费者都
    SELECT 到同一 pending 任务时只有一个领取成功，另一个收到 JobLeaseDenied
    跳过）以及 running+租约过期的死亡恢复行。同一批次内逐个处理，前一个
    任务的 commit 不影响后续候选的领取（每个 process_job 自带独立 claim 事务）。
    """
    now = to_utc(now)
    jobs = (
        session.execute(select(m.RecomputeJob).where(_claimable(now)).order_by(m.RecomputeJob.created_at).limit(limit))
        .scalars()
        .all()
    )
    session.rollback()  # 结束候选查询的读快照，process_job 内 claim 才能取到行级写锁
    results: list[RecomputeOutcome] = []
    for job in jobs:
        try:
            results.append(process_job(session, job, now))
            session.commit()
        except JobLeaseDenied:
            # 他人已领取：本消费者跳过（本次不执行不计数）
            session.rollback()
    return results


def scan_boundaries(session: Session, now: datetime) -> int:
    """边界扫描：State TTL、同意到期、复核到期 → 持久去重入队。"""
    now = to_utc(now)
    enqueued = 0

    def _enqueue(dedupe_key: str, customer_id: str, boundary_kind: str) -> None:
        nonlocal enqueued
        exists = session.execute(
            select(m.RecomputeJob).where(m.RecomputeJob.dedupe_key == dedupe_key).limit(1)
        ).scalar_one_or_none()
        if exists:
            return
        session.add(
            m.RecomputeJob(
                id=new_id("job"),
                customer_id=customer_id,
                dedupe_key=dedupe_key,
                kind="boundary",
                boundary_kind=boundary_kind,
                input_revision="",
                status="pending",
                created_at=now,
                updated_at=now,
            )
        )
        enqueued += 1

    # 1) State TTL：active 且 valid_to 已过
    due_states = (
        session.execute(
            select(m.State)
            .where(
                m.State.status == StateStatus.ACTIVE.value,
                m.State.valid_to.is_not(None),
                m.State.valid_to <= now,
            )
            .limit(200)
        )
        .scalars()
        .all()
    )
    for st in due_states:
        _enqueue(f"boundary:state_ttl:{st.id}", st.customer_id, "state_ttl")

    # 2) 同意到期：granted 且 valid_to 已过：同意边界接入扫描）
    due_consents = (
        session.execute(
            select(m.Consent)
            .where(
                m.Consent.status == "granted",
                m.Consent.valid_to.is_not(None),
                m.Consent.valid_to <= now,
            )
            .limit(200)
        )
        .scalars()
        .all()
    )
    for c in due_consents:
        _enqueue(f"boundary:consent_expiry:{c.id}", c.subject_id, "consent_expiry")

    session.flush()
    return enqueued
