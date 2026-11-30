"""统一 State 查询与覆盖声明。

API 和工具共用门卫：检查 owner/book、机构、purpose/recipient、Consent、窗口；列表/嵌套敏感值均裁剪。
响应含 as_of、policy/derivation 版本、scope、includes_history、pruned 说明。
"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import iso_cn, to_utc
from app.core.errors import NotFoundError
from app.db import models as m
from app.domain.enums import StateStatus
from app.schemas.dto import StateDecisionDTO, StateDTO, StateQueryResult
from app.security.authz import check_customer_access, redact_sensitive
from app.security.principal import PrincipalContext


def _to_state_dto(
    state: m.State,
    pruned: set[str],
    *,
    current_effective: bool | None = None,
    noncurrent_reason: str | None = None,
) -> StateDTO:
    value = redact_sensitive(state.value or {}, pruned)
    return StateDTO(
        state_id=state.id,
        state_type=state.state_type,
        state_key=state.state_key,
        value=value,
        status=state.status,
        verification=state.verification,
        confidence=float(state.confidence) if state.confidence is not None else None,
        evidence_ids=list(state.evidence_ids or []),
        valid_from=state.valid_from,
        valid_to=state.valid_to,
        as_of=state.as_of,
        # 三时钟：状态提交（计算成功）时间与查询 as_of 分开。
        created_at=state.created_at,
        display_from=iso_cn(state.valid_from),
        display_to=iso_cn(state.valid_to),
        reason=state.reason,
        # 后端裁决标记（同 key 最新提交为权威且为当前可消费版本）
        is_current_effective=current_effective,
        # 非当前确定性成因（与裁决同源；None=当前有效行或默认视图）
        noncurrent_reason=noncurrent_reason,
    )


def load_customer(session: Session, customer_id: str) -> m.Subject:
    subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
    if subj is None:
        raise NotFoundError()
    return subj


def query_states(
    session: Session,
    *,
    principal: PrincipalContext,
    customer_id: str,
    view: str = "customer_service",
    purpose: str | None = None,
    as_of: datetime | None = None,
    include_history: bool = False,
    now: datetime,
) -> StateQueryResult:
    now = to_utc(now)
    as_of_explicit = as_of is not None
    as_of = to_utc(as_of) if as_of else now
    purpose = purpose or principal.purpose
    subj = load_customer(session, customer_id)

    decision = check_customer_access(
        principal,
        customer_owner=subj.owner,
        customer_org=subj.org,
        view=view,
        purpose=purpose,
    )
    if not decision.allow:
        # 与「不存在」同文案，避免资源枚举（/错误合同）
        raise NotFoundError()

    rows = (
        session.execute(
            select(m.State)
            .where(m.State.customer_id == customer_id)
            .order_by(m.State.commit_revision.desc(), m.State.created_at.desc())
        )
        .scalars()
        .all()
    )

    # 当前态裁决：同一 state_key 以最新提交（commit_revision）
    # 为权威版本；最新版本为终止/复核记录时遮蔽旧 active——不能跳过终止行再采纳更旧
    # active。历史仍完整保留（include_history=true 可见），不靠删除修复。
    #
    # 显式 as_of 为业务时点回放——
    # 每个 state_key 先筛选业务窗口覆盖 as_of 的版本，再取其中 commit_revision
    # 最新。终止行按自身窗口参与遮蔽：撤回时刻之后的 as_of 仍被遮蔽（保持），
    # 但撤回时刻之前的历史时点应返回当时有效版本，不用最新 revoked 抹掉全部历史。
    # 当前查询（as_of=now）与原行为等价：最新窗口覆盖 now 的版本即最新提交。
    def _covers(st: m.State, moment: datetime) -> bool:
        if st.valid_from is not None and moment < to_utc(st.valid_from):
            return False
        if st.valid_to is not None and moment >= to_utc(st.valid_to):
            return False
        return True

    latest_by_key: dict[str, m.State] = {}
    for st in rows:
        cur = latest_by_key.get(st.state_key)
        if cur is None or st.commit_revision > cur.commit_revision:
            latest_by_key[st.state_key] = st
    asof_latest_by_key: dict[str, m.State] = {}
    for st in rows:
        if not _covers(st, as_of):
            continue
        cur = asof_latest_by_key.get(st.state_key)
        if cur is None or st.commit_revision > cur.commit_revision:
            asof_latest_by_key[st.state_key] = st

    states: list[StateDTO] = []
    for st in rows:
        if not include_history:
            # 显式 as_of：按覆盖窗口内最新版本裁决；缺省：最新提交为权威。
            authority = asof_latest_by_key if as_of_explicit else latest_by_key
            if authority.get(st.state_key) is not st:
                continue  # 非最新版本，仅历史视图返回
            # 终止/复核中的最新版本：revoked/corrected/expired 不作当前消费
            if st.status not in {StateStatus.ACTIVE.value, StateStatus.REVIEW_DUE.value}:
                continue
            # 时间窗口过滤：未生效/已到期不作当前消费
            if st.valid_from is not None and as_of < to_utc(st.valid_from):
                continue
            if st.valid_to is not None and as_of >= to_utc(st.valid_to):
                continue
            # 默认视图全部行即当前有效（裁决标记恒 True）
            states.append(_to_state_dto(st, decision.pruned_fields, current_effective=True))
            continue
        # 含历史视图：裁决标记与默认视图同口径——同 key 最新提交为
        # 权威，且该权威版本当前可消费（active/review_due 且窗口覆盖 as_of）
        # 才为 True；被遮蔽的历史行（含窗口未结束的旧 active）为 False。
        # 非当前确定性成因同源计算——revoked/expired/corrected 按
        # 本行 status（该行自身记录终止/撤回/纠错）；被遮蔽的旧 active/review_due
        # 行为 superseded（被同键较新版本取代，不是自然到期）；窗口未到为
        # future。与 is_current_effective 同一判定分支，不给两套口径。
        # 旧 active 行窗口已结束但 worker 尚未发布 EXPIRE 版本时，
        # 成因是"自然到期"不是"被取代"——仅当同键存在 commit_revision 更晚
        # 的版本时才 superseded；同键无更新版本且窗口已结束 → expired。
        # 不增加另一套模型时间计算，仅用本裁决分支已有事实。
        authority = asof_latest_by_key if as_of_explicit else latest_by_key
        effective = (
            authority.get(st.state_key) is st
            and st.status in {StateStatus.ACTIVE.value, StateStatus.REVIEW_DUE.value}
            and (st.valid_from is None or as_of >= to_utc(st.valid_from))
            and (st.valid_to is None or as_of < to_utc(st.valid_to))
        )
        if effective:
            noncurrent_reason = None
        elif st.status == StateStatus.REVOKED.value:
            noncurrent_reason = "revoked"
        elif st.status == StateStatus.EXPIRED.value:
            noncurrent_reason = "expired"
        elif st.status == StateStatus.CORRECTED.value:
            noncurrent_reason = "corrected"
        elif st.valid_from is not None and as_of < to_utc(st.valid_from):
            noncurrent_reason = "future"
        elif st.valid_to is not None and as_of >= to_utc(st.valid_to):
            # 本行窗口已结束：同键存在更晚提交版本=被取代（提交历史静态事实，
            # 与回放时点无关），否则=自然到期
            latest_row = latest_by_key.get(st.state_key)
            has_newer = latest_row is not None and (latest_row.commit_revision or 0) > (st.commit_revision or 0)
            noncurrent_reason = "superseded" if has_newer else "expired"
        else:
            # 窗口未结束且非终止状态却被遮蔽：同键存在更新版本（superseded）
            noncurrent_reason = "superseded"
        states.append(
            _to_state_dto(st, decision.pruned_fields, current_effective=effective, noncurrent_reason=noncurrent_reason)
        )

    decisions: list[StateDecisionDTO] = []
    if include_history:
        dec_rows = (
            session.execute(
                select(m.StateDecision)
                .where(m.StateDecision.customer_id == customer_id)
                .order_by(m.StateDecision.created_at.desc())
                .limit(100)
            )
            .scalars()
            .all()
        )
        decisions = [
            StateDecisionDTO(
                decision_id=d.id,
                decision_type=d.decision_type,
                state_key=d.state_key,
                reason=d.reason,
                basis=d.basis or {},
                prev_state_id=d.prev_state_id,
                new_window_from=d.new_window_from,
                new_window_to=d.new_window_to,
            )
            for d in dec_rows
        ]

    notes: list[str] = []
    if decision.pruned_fields:
        notes.append("sensitive_fields_pruned")
    if as_of_explicit:
        notes.append("as_of=业务时点回放：按当时有效业务窗口返回版本；权限仍按当前查询主体裁决")
    if not include_history:
        notes.append("include_history=false 仅表示当前视图未含历史，不代表历史不存在")

    # coverage 明确当前/历史计数与排除原因——
    # returned < state_rows 的差额是"历史版本过滤"（同 key 非权威版本或已
    # 终止/到期），不是数据缺失/授权裁剪；pruned 才是授权裁剪。模型据此
    # 不能把正常过滤误读为覆盖不全。
    # （R15-HISTORY-COVERAGE-EFFECTIVE-COUNT）：current_effective
    # 不得在含历史视图下误写为返回总行数——它与逐行 is_current_effective
    # 标记必须同源（默认视图返回行恒为当前有效；含历史视图按实际裁决
    # 标记统计），否则元数据与页面口径互相矛盾。
    # coverage 字段按查询模式
    # 语义化，模型不能再把"已返回的历史版本数"重复计入"被过滤数"——
    # - 默认视图（include_history=false）：historical_filtered=未返回的
    #   历史版本数（= state_rows - returned），excluded_by 说明原因；
    # - 含历史视图（include_history=true）：全部版本已返回，本次真正
    #   被过滤数为 0——historical_filtered 恒 0，另给 historical_returned
    #   （已随本响应返回的历史版本行数，= sum(is_current_effective=False)），
    #   不再借用同一字段表达两种相反语义。
    excluded = len(rows) - len(states)
    historical_returned = sum(1 for s in states if s.is_current_effective is False)
    coverage = {
        "state_rows": len(rows),
        "returned": len(states),
        "current_effective": sum(1 for s in states if s.is_current_effective),
        "historical_returned": historical_returned,
        "historical_filtered": excluded if not include_history else 0,
        "excluded_by": (["history_filter(非当前权威版本/终止/到期)"] if excluded and not include_history else []),
    }

    return StateQueryResult(
        customer_id=customer_id,
        as_of=as_of,
        policy_version="intent_ttl@r1",
        derivation_version=1,
        scope=f"owner={subj.owner};org={subj.org}",
        includes_history=include_history,
        pruned=sorted(decision.pruned_fields),
        coverage=coverage,
        states=states,
        decisions=decisions,
        notes=notes,
    )
