"""纯状态归约与可回放 Decision。

Reducer 是纯函数：不调用网络/数据库/全局时钟。输入候选、旧 State/可信依据、完整度、政策与 as_of，
输出 DecisionType + 依据 + 理由 + 前状态/版本 + 新窗口。

业务规则要点：
- 按业务证据时间与可信同纪要顺序处理；不同来源同时矛盾且顺序未知进入复核，不按行 ID/到达先后/最高 confidence 选赢家。
- REJECT_PRESENTATION 不撤回需求、不刷新需求 TTL。
- 未知条件不执行当前变化；“现在”不自动解除条件。
- 撤回留负向水位，阻止更早迟到肯定复活；较早否定不覆盖较晚恢复。
- 未抽到/低分过滤/Top-K 丢失不是撤回证据。
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Any

from app.core.clock import to_utc
from app.domain.contracts import AssertionView, CandidateBatch, IntentPolicy, StateView
from app.domain.enums import AssertionType, DecisionType, StateStatus, VerificationStatus


@dataclass
class Decision:
    decision_type: str
    state_key: str
    reason: str
    basis: dict[str, Any]
    evidence_ids: list[str]
    prev_state_id: str | None
    prev_version: int | None
    new_window_from: datetime | None = None
    new_window_to: datetime | None = None
    new_status: str | None = None
    verification: str | None = None
    confidence: float | None = None
    replay_key: str = ""
    policy_version: str = ""


def _window(evidence_time: datetime, policy: IntentPolicy) -> tuple[datetime, datetime]:
    start = to_utc(evidence_time)
    # 标签目录 TTL 优先——注册标签带 ttl_hours 时按小时起算，
    # 覆盖政策默认 ttl_days（目录是标签级契约，比全局政策更具体）。
    if policy.tag_ttl_hours is not None:
        return start, start + timedelta(hours=policy.tag_ttl_hours)
    return start, start + timedelta(days=policy.ttl_days)


def _claim_bounded_window(
    evidence_time: datetime, policy: IntentPolicy, a: AssertionView
) -> tuple[datetime, datetime, bool]:
    """S 政策窗口消费客户明示 C 截止（单一权威时态判定）。

    - S 起点 = max(evidence_time, C.valid_from)：未来才生效的明示窗口不提前；
    - S 终点 = min(政策 TTL 终点, C.valid_to)：客户明确"仅到某日有效"时，
      S 窗口不越过该业务截止；C.valid_to 未知（None，含旧行 NULL=未知）
      保持政策 TTL——"C 长于 S"的合法不同窗仍由 TTL 收敛，S 不因 C 变长。
    - 返回 (start, end, claim_deadline_applied)：第三值标记终点是否被 C 截断，
      供 Decision.basis 说明截断来源（区别自然 TTL 到期与主动撤回）。

    调用方须对返回值做 `start < end` 终检——本函数
    各分量分别合法时，两个合法窗口（C 适用窗 × 复核 TTL 窗）的交集仍可能
    为空（如 C 起点晚于 TTL 终点，或起点恰等于终点=零长度）。空交集不是
    可发布窗口，由 ASSERT_NEED 分支按 no_effective_window 拒绝，不在此
    静默延长 TTL 或挪动复核起算点。
    """
    start, end = _window(evidence_time, policy)
    deadline_applied = False
    if a.valid_from is not None and to_utc(a.valid_from) > start:
        start = to_utc(a.valid_from)
    if a.valid_to is not None and to_utc(a.valid_to) < end:
        end = to_utc(a.valid_to)
        deadline_applied = True
    return start, end, deadline_applied


def _is_current_change(assertion: AssertionView) -> bool:
    """条件未证实且无独立当前断言 → 不执行当前变化（SEM-06）。"""
    if assertion.assertion_type == AssertionType.CONDITIONAL_CHANGE.value and not assertion.condition_resolved:
        return False
    return True


def reduce_batch(batch: CandidateBatch, policy: IntentPolicy | None = None) -> list[Decision]:
    policy = policy or IntentPolicy()
    as_of = to_utc(batch.as_of)
    decisions: list[Decision] = []

    prev_active = batch.existing_active
    prev_id = prev_active.id if prev_active else None
    prev_ver = prev_active.commit_revision if prev_active else None

    # 归约到「证据时间 +（同纪要可信内序）」排序的候选序列
    ordered = sorted(
        batch.assertions,
        key=lambda a: (to_utc(a.evidence_time) if a.evidence_time else as_of, a.sequence_no),
    )

    # 冲突检测：同一业务时点、不同来源、顺序未知 → review_due（SEM/TIME-02）
    conflicts = _detect_same_time_conflict(ordered, batch.source_order_known)
    if conflicts:
        decisions.append(
            Decision(
                decision_type=DecisionType.MARK_REVIEW_DUE.value,
                state_key=batch.state_key,
                reason="same_time_conflicting_sources_unknown_order",
                basis={"conflict_assertion_ids": [a.id for a in conflicts]},
                evidence_ids=[a.evidence_id for a in conflicts if a.evidence_id],
                prev_state_id=prev_id,
                prev_version=prev_ver,
                new_status=StateStatus.REVIEW_DUE.value,
                verification=prev_active.verification if prev_active else VerificationStatus.UNVERIFIED.value,
                replay_key=f"conflict:{batch.customer_id}:{batch.state_key}",
            )
        )
        return decisions

    for a in ordered:
        decision = _reduce_one(a, batch, policy, prev_active)
        if decision is None:
            continue
        decisions.append(decision)
        # 更新链路上下文
        if decision.decision_type == DecisionType.UPSERT_ACTIVE.value:
            prev_active = None  # 后续步骤基于最新窗口的简化处理
        if decision.new_status in {StateStatus.REVOKED.value, StateStatus.CORRECTED.value}:
            prev_active = None

    # 纠错：可证明旧误派生时按 CORRECT_INVALID 保留原因（SEM-15）
    if batch.correct_invalid_evidence and batch.coverage_complete and prev_id:
        decisions.append(
            Decision(
                decision_type=DecisionType.CORRECT_INVALID.value,
                state_key=batch.state_key,
                reason="proven_misderivation_not_customer_cancellation",
                basis=batch.correct_invalid_evidence,
                evidence_ids=list(batch.correct_invalid_evidence.get("evidence_ids", [])),
                prev_state_id=prev_id,
                prev_version=prev_ver,
                new_status=StateStatus.CORRECTED.value,
                replay_key=f"correct:{batch.customer_id}:{batch.state_key}",
            )
        )

    # 到期边界：as_of 越过 active 窗口上限 → EXPIRE（TIME-01）
    # 成因区分——S 终点被客户明示 C 截止收紧时（State.value 记录
    # claim_deadline_applied=True），EXPIRE 决策 reason 用
    # claim_deadline_elapsed，不与自然 TTL 到期/客户主动撤回混淆。
    if prev_active is not None and prev_active.valid_to is not None and as_of >= to_utc(prev_active.valid_to):
        prev_value = prev_active.value if isinstance(prev_active.value, dict) else {}
        deadline_applied = bool((prev_value or {}).get("claim_deadline_applied"))
        reason = "claim_deadline_elapsed" if deadline_applied else "valid_window_elapsed"
        decisions.append(
            Decision(
                decision_type=DecisionType.EXPIRE.value,
                state_key=batch.state_key,
                reason=reason,
                basis={
                    "valid_to": prev_active.valid_to.isoformat(),
                    "claim_deadline_applied": deadline_applied,
                },
                evidence_ids=[],
                prev_state_id=prev_id,
                prev_version=prev_ver,
                new_status=StateStatus.EXPIRED.value,
                replay_key=f"expire:{batch.customer_id}:{batch.state_key}",
            )
        )

    if not decisions:
        decisions.append(
            Decision(
                decision_type=DecisionType.NO_CHANGE.value,
                state_key=batch.state_key,
                reason="no_relevant_change",
                basis={"assertion_count": len(batch.assertions)},
                evidence_ids=[],
                prev_state_id=prev_id,
                prev_version=prev_ver,
                replay_key=f"nochange:{batch.customer_id}:{batch.state_key}",
            )
        )
    return decisions


def _detect_same_time_conflict(ordered: list[AssertionView], source_order_known: bool) -> list[AssertionView]:
    if source_order_known:
        return []
    by_time: dict[str, list[AssertionView]] = {}
    for a in ordered:
        if a.evidence_time is None:
            continue
        key = to_utc(a.evidence_time).isoformat()
        by_time.setdefault(key, []).append(a)
    for group in by_time.values():
        types = {a.assertion_type for a in group if a.assertion_type != AssertionType.NO_RELEVANT_ASSERTION.value}
        polarities = {a.polarity for a in group}
        if len(polarities) > 1 or (
            AssertionType.ASSERT_NEED.value in types and AssertionType.WITHDRAW_NEED.value in types
        ):
            # 同一业务时点冲突必须来自不同来源才算“顺序未知”（/STATE-07）：
            # 来源身份是（namespace, event）二元组——同一事件/纪要内 sequence_no
            # 给出可信片段顺序，不进入 review_due；同 namespace 不同事件与跨
            # namespace 一样都是顺序未知，同时点冲突一律复核，不按到达顺序裁决。
            identities = {(a.source_namespace, a.source_event_id) for a in group}
            if len(identities) > 1:
                return group
    return []


def _existing_basis_time(prev_active: StateView | None) -> datetime | None:
    """当前 active 的业务证据时间（从窗口推断；无窗口返回 None）。"""
    if prev_active is None:
        return None
    return prev_active.valid_from if prev_active.valid_from is not None else None


def _reduce_one(
    a: AssertionView, batch: CandidateBatch, policy: IntentPolicy, prev_active: StateView | None
) -> Decision | None:
    atype = a.assertion_type
    prev_id = prev_active.id if prev_active else None
    prev_ver = prev_active.commit_revision if prev_active else None
    evidence_ids = [a.evidence_id] if a.evidence_id else []
    replay_key = f"{a.id}:{batch.state_key}"

    # 第三方/助手不归本人
    if a.speaker != "customer" or a.subject_ref not in {"self", ""}:
        return Decision(
            decision_type=DecisionType.NO_CHANGE.value,
            state_key=batch.state_key,
            reason="third_party_not_self",
            basis={"speaker": a.speaker, "subject_ref": a.subject_ref},
            evidence_ids=evidence_ids,
            prev_state_id=prev_id,
            prev_version=prev_ver,
            replay_key=replay_key,
        )

    # 负向水位：更早的肯定不能复活（SEM-13）
    if batch.watermark is not None and a.evidence_time is not None:
        wm_time = to_utc(batch.watermark.basis_time)
        if atype == AssertionType.ASSERT_NEED.value and to_utc(a.evidence_time) <= wm_time:
            return Decision(
                decision_type=DecisionType.NO_CHANGE.value,
                state_key=batch.state_key,
                reason="blocked_by_negative_watermark",
                basis={"watermark_basis_time": batch.watermark.basis_time.isoformat()},
                evidence_ids=evidence_ids,
                prev_state_id=prev_id,
                prev_version=prev_ver,
                replay_key=replay_key,
            )

    if atype == AssertionType.NO_RELEVANT_ASSERTION.value or atype == AssertionType.UNRESOLVED.value:
        # 未抽到/处理失败不是撤回证据
        return Decision(
            decision_type=DecisionType.NO_CHANGE.value,
            state_key=batch.state_key,
            reason="no_evidence_of_withdrawal"
            if atype == AssertionType.NO_RELEVANT_ASSERTION.value
            else "unresolved_input",
            basis={"assertion_type": atype},
            evidence_ids=[],
            prev_state_id=prev_id,
            prev_version=prev_ver,
            replay_key=replay_key,
        )

    if atype == AssertionType.REJECT_PRESENTATION.value:
        # 拒绝介绍 ≠ 撤回需求，也不刷新 TTL
        return Decision(
            decision_type=DecisionType.NO_CHANGE.value,
            state_key=batch.state_key,
            reason="presentation_rejected_not_withdrawal",
            basis={"assertion_type": atype},
            evidence_ids=evidence_ids,
            prev_state_id=prev_id,
            prev_version=prev_ver,
            replay_key=replay_key,
        )

    if atype == AssertionType.UNCERTAIN_CHANGE.value:
        return Decision(
            decision_type=DecisionType.MARK_REVIEW_DUE.value,
            state_key=batch.state_key,
            reason="uncertain_change_requires_review",
            basis={"assertion_type": atype},
            evidence_ids=evidence_ids,
            prev_state_id=prev_id,
            prev_version=prev_ver,
            new_status=StateStatus.REVIEW_DUE.value,
            replay_key=replay_key,
        )

    if atype == AssertionType.CONDITIONAL_CHANGE.value and not _is_current_change(a):
        return Decision(
            decision_type=DecisionType.NO_CHANGE.value,
            state_key=batch.state_key,
            reason="condition_unproven_no_current_change",
            basis={"condition_text": a.condition_text},
            evidence_ids=evidence_ids,
            prev_state_id=prev_id,
            prev_version=prev_ver,
            replay_key=replay_key,
        )

    if atype == AssertionType.WITHDRAW_NEED.value:
        # 时间裁决：更早的否定不覆盖较晚的恢复。
        # 现有 active 的业务证据时间晚于本撤回时间 → 迟到否定不生效，记水位不撤状态。
        if a.evidence_time is not None and batch.existing_active is not None:
            existing_at = _existing_basis_time(batch.existing_active)
            if existing_at is not None and to_utc(a.evidence_time) < to_utc(existing_at):
                return Decision(
                    decision_type=DecisionType.NO_CHANGE.value,
                    state_key=batch.state_key,
                    reason="earlier_withdrawal_does_not_override_later_recovery",
                    basis={
                        "assertion_id": a.id,
                        "withdrawal_time": to_utc(a.evidence_time).isoformat(),
                        "existing_basis_time": to_utc(existing_at).isoformat(),
                    },
                    evidence_ids=evidence_ids,
                    prev_state_id=prev_id,
                    prev_version=prev_ver,
                    replay_key=replay_key,
                )
        return Decision(
            decision_type=DecisionType.REVOKE_EXPLICIT.value,
            state_key=batch.state_key,
            reason="explicit_customer_withdrawal",
            basis={"assertion_id": a.id, "evidence_time": a.evidence_time.isoformat() if a.evidence_time else None},
            evidence_ids=evidence_ids,
            prev_state_id=prev_id,
            prev_version=prev_ver,
            new_status=StateStatus.REVOKED.value,
            replay_key=replay_key,
        )

    if atype == AssertionType.ASSERT_NEED.value:
        if a.evidence_time is None:
            # 未知时间不补 now
            return Decision(
                decision_type=DecisionType.NO_CHANGE.value,
                state_key=batch.state_key,
                reason="unknown_evidence_time",
                basis={"assertion_id": a.id},
                evidence_ids=evidence_ids,
                prev_state_id=prev_id,
                prev_version=prev_ver,
                replay_key=replay_key,
            )
        # S 窗口消费 C 截止（单一权威时态判定）。已过期的明示
        # 需求不再作为当前有效 State——State/摘要/NBA/行动资格四出口都
        # 经同一 S 窗口裁决，无需各自再判 C。
        start, end, deadline_applied = _claim_bounded_window(a.evidence_time, policy, a)
        # Decision.basis 记录 C 独立时态窗口材料（回放可读出 C/S 不同窗）。
        # C 窗口未知时如实记录 None，不补 now 伪造。
        c_window = {
            "claim_valid_from": a.valid_from.isoformat() if a.valid_from else None,
            "claim_valid_to": a.valid_to.isoformat() if a.valid_to else None,
            "claim_known_from": a.known_from.isoformat() if a.known_from else None,
            "claim_known_to": a.known_to.isoformat() if a.known_to else None,
        }
        # 合法消费窗口必须非空（业务不变量，不是复制具体日期）。
        # C 适用窗与复核 TTL 窗交集为空时（C 起点晚于 TTL 终点，或起点恰
        # 等于终点=零长度），该窗口在任何时刻都不可能有效——不发布倒置/
        # 零长度 active S。合法 C 与证据材料保留在 NO_CHANGE basis 供回放
        # （不静默丢证据），成因与"截止更早已过期"（下方分支）区分。
        # 不静默延长 TTL、不把复核起算点挪到 C.valid_from——未来重新核验
        # 或预定激活如需新政策另行立项。
        if start >= end:
            return Decision(
                decision_type=DecisionType.NO_CHANGE.value,
                state_key=batch.state_key,
                reason="no_effective_window",
                basis={
                    "assertion_id": a.id,
                    "evidence_time": a.evidence_time.isoformat(),
                    "topic": a.topic,
                    "claim_temporal_window": c_window,
                    "state_window_policy": {
                        "from": start.isoformat(),
                        "to": end.isoformat(),
                        "policy": f"{policy.policy_id}@v{policy.version}",
                        "claim_deadline_applied": deadline_applied,
                        "claim_valid_to": a.valid_to.isoformat() if (deadline_applied and a.valid_to) else None,
                        # 空交集成因：C 起点在复核 TTL 终点之后（开始更晚），
                        # 与截止截断（claim_deadline_applied=True 且已过）分开。
                        "no_effective_window_reason": (
                            "claim_start_after_review_ttl" if a.valid_from is not None else "empty_policy_window"
                        ),
                        "policy_window_to": (a.evidence_time + timedelta(days=policy.ttl_days)).isoformat(),
                    },
                },
                evidence_ids=evidence_ids,
                prev_state_id=prev_id,
                prev_version=prev_ver,
                replay_key=replay_key,
            )
        # 已过明示截止的迟肯定不复活当前需求——需求已明确终止，
        # 不是客户撤回也不是自然 TTL 到期；历史 C/S 材料保留（NO_CHANGE
        # 决策 basis 携带窗口供回放），不伪造续期。
        if deadline_applied and end <= to_utc(batch.as_of):
            return Decision(
                decision_type=DecisionType.NO_CHANGE.value,
                state_key=batch.state_key,
                reason="claim_deadline_elapsed_not_current",
                basis={
                    "assertion_id": a.id,
                    "evidence_time": a.evidence_time.isoformat(),
                    "topic": a.topic,
                    "claim_temporal_window": c_window,
                    "state_window_policy": {
                        "from": start.isoformat(),
                        "to": end.isoformat(),
                        "policy": f"{policy.policy_id}@v{policy.version}",
                        "claim_deadline_applied": True,
                        "claim_valid_to": a.valid_to.isoformat() if a.valid_to else None,
                    },
                },
                evidence_ids=evidence_ids,
                prev_state_id=prev_id,
                prev_version=prev_ver,
                replay_key=replay_key,
            )
        return Decision(
            decision_type=DecisionType.UPSERT_ACTIVE.value,
            state_key=batch.state_key,
            reason="positive_assertion_inferred_valid",
            basis={
                "assertion_id": a.id,
                "evidence_time": a.evidence_time.isoformat(),
                "topic": a.topic,
                "claim_temporal_window": c_window,
                "state_window_policy": {
                    "from": start.isoformat(),
                    "to": end.isoformat(),
                    "policy": f"{policy.policy_id}@v{policy.version}",
                    # 截断来源标记——S 终点被客户明示截止收紧时如实
                    # 记录，自然 TTL 到期为 False。
                    "claim_deadline_applied": deadline_applied,
                    "claim_valid_to": a.valid_to.isoformat() if (deadline_applied and a.valid_to) else None,
                },
            },
            evidence_ids=evidence_ids,
            prev_state_id=prev_id,
            prev_version=prev_ver,
            new_window_from=start,
            new_window_to=end,
            new_status=StateStatus.ACTIVE.value,
            verification=VerificationStatus.INFERRED_VALID.value,
            confidence=float(a.confidence) if a.confidence is not None else None,
            replay_key=replay_key,
        )

    if atype == AssertionType.THIRD_PARTY_REPORT.value:
        return Decision(
            decision_type=DecisionType.NO_CHANGE.value,
            state_key=batch.state_key,
            reason="third_party_report_not_self_need",
            basis={"assertion_type": atype},
            evidence_ids=evidence_ids,
            prev_state_id=prev_id,
            prev_version=prev_ver,
            replay_key=replay_key,
        )

    return None
