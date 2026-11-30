"""Consent 是带范围的决策，不是一个布尔。

输入主体、接收方、purpose、行动类型、访问时刻；输出
allow、decision_state、reason_code、consent_id/version、窗口、policy 及限制。
"""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass, field
from datetime import datetime

from app.core.clock import to_utc

# 用于营销（对外触达）的行动类型
MARKETING_ACTIONS = {"marketing", "outbound_marketing", "product_pitch"}
CARE_ACTIONS = {"care", "service", "customer_service"}

# 先按本次行动的 action_scope 限定适用集合再裁决。
# scope 之间不互相替代：data_share 授权不满足 care/marketing 行动，
# marketing 撤回不覆盖 care，care 自身撤回后不得被其他 scope 的记录复活。
ACTION_SCOPE_ALIASES = {
    "care": "care",
    "service": "care",
    "customer_service": "care",
    "marketing": "marketing",
    "outbound_marketing": "marketing",
    "product_pitch": "marketing",
    "data_share": "data_share",
}


@dataclass
class ConsentDecision:
    allow: bool
    decision_state: str
    reason_code: str
    consent_id: str = ""
    consent_version: int | None = None
    window_from: datetime | None = None
    window_to: datetime | None = None
    policy: str = "consent-v1"
    restrictions: list[str] = field(default_factory=list)

    def as_dict(self) -> dict:
        return {
            "allow": self.allow,
            "decision_state": self.decision_state,
            "reason_code": self.reason_code,
            "consent_id": self.consent_id,
            "consent_version": self.consent_version,
            "window_from": self.window_from.isoformat() if self.window_from else None,
            "window_to": self.window_to.isoformat() if self.window_to else None,
            "policy": self.policy,
            "restrictions": list(self.restrictions),
        }


def _window_state(consent, at: datetime) -> tuple[str, str]:
    """返回 (state, reason)。窗口半开 [from, to)。"""
    if consent.status == "revoked":
        return "revoked", "revoked"
    if consent.status == "unconfirmed":
        return "unconfirmed", "unconfirmed"
    if consent.status == "conflict":
        return "conflict", "conflict"
    vf = consent.valid_from
    vt = consent.valid_to
    if vf is not None and at < to_utc(vf):
        return "not_yet_valid", "not_yet_valid"
    if vt is not None and at >= to_utc(vt):
        return "expired", "expired"
    return "granted", "ok"


def evaluate_consent(
    consents: Sequence,
    *,
    subject_id: str,
    recipient: str,
    purpose: str,
    action_type: str,
    at: datetime,
) -> ConsentDecision:
    """对候选 consent 行求决策。冲突不得宽松 OR 放行。

    （X-CONSENT-CARE-REVOKED/X-CONSENT-ACTION-SCOPE）：裁决分两步——
    1. 先限定本次主体/recipient/purpose/action_scope 的适用集合
       （all ∩ 本次行动 base scope；data_share/marketing/care 互不替代）；
    2. 再在适用集合内按最新时序（撤回时间>授权时间>创建时间，版本次级）裁决：
       最新为 revoked/expired → 拒绝；最新为 granted → 允许。
    跨 scope 的授权/撤回不参与本次行动的裁决，不因例外回退历史 grant。
    """
    at = to_utc(at)
    candidates = [c for c in consents if c.subject_id == subject_id and c.action_scope]
    if not candidates:
        return ConsentDecision(False, "unconfirmed", "no_consent")

    # 只看与本次 recipient/purpose/action 相关的
    related = [c for c in candidates if c.recipient in (recipient, "") and c.purpose in (purpose, "")]
    if not related:
        # 原因细分：接收方/purpose 不匹配
        has_recipient = any(c.recipient == recipient for c in candidates)
        has_purpose = any(c.purpose == purpose for c in candidates)
        if not has_recipient:
            return ConsentDecision(False, "unconfirmed", "recipient_mismatch")
        if not has_purpose:
            return ConsentDecision(False, "unconfirmed", "purpose_mismatch")
        return ConsentDecision(False, "unconfirmed", "no_matching_scope")

    base_scope = ACTION_SCOPE_ALIASES.get(action_type, action_type)
    applicable_scopes = {base_scope, "all"}
    related = [c for c in related if (c.action_scope or "") in applicable_scopes]
    if not related:
        if action_type in CARE_ACTIONS:
            return ConsentDecision(False, "unconfirmed", "no_care_consent", policy="consent-v1")
        return ConsentDecision(
            False, "unconfirmed", "action_scope_mismatch", restrictions=["action_scope"], policy="consent-v1"
        )

    states = []
    for c in related:
        state, reason = _window_state(c, at)
        states.append((c, state, reason))

    # 冲突：同范围既有 granted 又有 revoked/conflict
    granted = [s for s in states if s[1] == "granted"]
    conflict = [s for s in states if s[1] == "conflict"]
    revoked = [s for s in states if s[1] in {"revoked", "expired"}]

    if conflict:
        c, _, _ = conflict[0]
        return ConsentDecision(False, "conflict", "conflict", c.id, c.version, c.valid_from, c.valid_to)

    # 适用集合内按最新时序裁决，不做宽松 OR。
    # 最新记录是 revoked/expired → 拒绝（旧 grant 不放行）；
    # 最新记录是 granted → 允许（新授权恢复，不永久锁死）。
    def _recency(item) -> tuple:
        c = item[0]

        # revoked 用撤回时间；expired 用自然结束边界 valid_to，不补查询时刻 at——
        # 否则无 revoked_at 的旧 expired 永远"最新"，遮蔽其后重新授权的新 grant。
        # granted 用授权时间；版本号作次级排序。
        if item[1] == "revoked":
            stamp = c.revoked_at or c.valid_to or c.granted_at or c.created_at
        elif item[1] == "expired":
            stamp = c.valid_to or c.granted_at or c.created_at
        else:
            stamp = c.granted_at or c.created_at
        return (to_utc(stamp) if stamp is not None else at, c.version or 0)

    if granted and revoked:
        latest_granted = max(granted, key=_recency)
        latest_revoked = max(revoked, key=_recency)
        if _recency(latest_revoked) >= _recency(latest_granted):
            c, state, reason = latest_revoked
            return ConsentDecision(False, state, reason, c.id, c.version, c.valid_from, c.valid_to)
        c, _, _ = latest_granted
        return ConsentDecision(True, "granted", "ok", c.id, c.version, c.valid_from, c.valid_to)

    if granted:
        c, _, _ = granted[-1]
        return ConsentDecision(True, "granted", "ok", c.id, c.version, c.valid_from, c.valid_to)

    if revoked:
        c, state, reason = revoked[-1]
        return ConsentDecision(False, state, reason, c.id, c.version, c.valid_from, c.valid_to)

    c, state, reason = states[0]
    return ConsentDecision(False, state, reason, c.id, c.version, c.valid_from, c.valid_to)
