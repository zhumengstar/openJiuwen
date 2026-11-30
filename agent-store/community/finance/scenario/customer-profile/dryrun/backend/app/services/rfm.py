"""RFM/生命周期参数化计算框架。

评审裁决：
- RFM 是真实缺口，M0 明确规则承担 RFM/生命周期（原文）；
- 生产窗口/金额范围未定：参数化框架先推进，不凭空发布生产阈值；
- 显式 as_of/时区、R/F/M 窗口、事件类型与去重、金额币种/本人或家庭范围、
  生命周期映射、policy_id/version/effective_at/Owner；
- 测试夹具可传具体参数，标成合成测试政策，不冒充生产阈值；
- 生产未配置时诚实报未配置/不可算，不默认为 0 或假生命周期。

政策参数 schema（kind=rfm_config）：
- recency_days / frequency_days / monetary_days：R/F/M 三窗口（天）；
- event_types：参与事件类型列表（去重口径=同 customer+type）；
- amount_field：金额口径字段名（payload 键）；
- currency：币种声明（信息性）；
- family_scope：本人或家庭（self|family）——family 需授权家庭范围；
- lifecycle_map：R/F/M 分档映射 → 生命周期阶段（synthetic 示例）。

计算口径（可手算）：
- R = as_of - 最近一次参与事件 occurred_at（天）；
- F = 窗口内去重参与事件数（同 customer 同 event_type 只计一次）；
- M = 窗口内参与事件金额合计（amount 缺失计 0 并标注 missing_amount 计数）；
- 分档：政策 bins 参数给出每维分档边界（升序列表），值落到 bin 索引；
- 生命周期：lifecycle_map 按 "R{r}F{f}M{m}" 键查表；无命中 → "unmapped"
  （诚实未映射，不默认编造阶段）；
- 无政策（active 窗口覆盖 as_of）→ {"status": "not_configured"}，R/F/M
  均不可算、不默认 0、不发布假生命周期。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from decimal import Decimal

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.db import models as m
from app.security.principal import PrincipalContext, require_principal

RFM_KIND = "rfm_config"
RFM_POLICY_ID = "rfm-default"


@dataclass(frozen=True)
class RfmConfig:
    """解析后的 RFM 参数（RulePolicy kind=rfm_config 消费方）。"""

    policy_id: str
    version: int
    recency_days: int
    frequency_days: int
    monetary_days: int
    event_types: tuple[str, ...]
    amount_field: str
    currency: str
    family_scope: str
    bins: dict[str, tuple[float, ...]]
    lifecycle_map: dict[str, str]
    status: str = "active"

    def bin_index(self, dimension: str, value: float) -> int:
        """值落到分档索引（bins 升序边界；小于首边界=0）。"""
        edges = self.bins.get(dimension, ())
        idx = 0
        for edge in edges:
            if value >= edge:
                idx += 1
        return idx


def rfm_config_from_row(row) -> RfmConfig | None:
    """RulePolicy 行 → RfmConfig；参数缺失/非法返回 None（不消费）。"""
    if row is None:
        return None
    params = row.params or {}
    try:
        cfg = RfmConfig(
            policy_id=row.policy_id,
            version=row.version or 1,
            recency_days=int(params["recency_days"]),
            frequency_days=int(params["frequency_days"]),
            monetary_days=int(params["monetary_days"]),
            event_types=tuple(str(t) for t in params.get("event_types", [])),
            amount_field=str(params.get("amount_field", "")),
            currency=str(params.get("currency", "CNY")),
            family_scope=str(params.get("family_scope", "self")),
            bins={k: tuple(float(x) for x in v) for k, v in dict(params.get("bins", {})).items()},
            lifecycle_map={str(k): str(v) for k, v in dict(params.get("lifecycle_map", {})).items()},
            status=str(row.status or ""),
        )
    except (KeyError, TypeError, ValueError):
        return None
    if min(cfg.recency_days, cfg.frequency_days, cfg.monetary_days) < 1:
        return None
    if not cfg.event_types:
        return None
    # 政策参数 family_scope 非法（非 self|family）→
    # 不消费该政策（返回 None，诚实 not_configured 而不是静默改口径）。
    if cfg.family_scope not in {"self", "family"}:
        return None
    return cfg


def _select_rfm_policy(session: Session, now):
    """当前适用 RFM 政策（active 且窗口覆盖 now）；无 → None。

    同 kind 多条 active 政策并存（不同 policy_id）
    时，先按最高版本、再按 created_at 最新裁决——测试/演示场景下后配置
    的合成政策不应被先前的无关政策遮蔽（select_active_policy 在 version
    相同时取首个 candidate，SQL 无 order by 顺序不稳定）。
    """
    rows = (
        session.execute(select(m.RulePolicy).where(m.RulePolicy.kind == RFM_KIND, m.RulePolicy.status == "active"))
        .scalars()
        .all()
    )
    at = to_utc(now)
    # 先行过滤窗口内候选（与 select_active_policy 同口径）
    in_window = []
    for r in rows:
        after_start = r.effective_from is None or at >= to_utc(r.effective_from)
        before_end = r.effective_to is None or at < to_utc(r.effective_to)
        if after_start and before_end:
            in_window.append(r)
    if not in_window:
        return None
    best = max(in_window, key=lambda r: (r.version or 1, r.created_at or datetime.min.replace(tzinfo=UTC)))
    return rfm_config_from_row(best)


@dataclass
class RfmResult:
    """R/F/M 计算结果（可手算复核）。"""

    customer_id: str
    as_of: str
    policy: dict
    recency_days: float | None = None
    frequency: int | None = None
    monetary: str | None = None
    missing_amount_events: int = 0
    currency_mismatch_events: int = 0
    monetary_by_currency: dict[str, str] = field(default_factory=dict)
    considered_events: int = 0
    r_bin: int | None = None
    f_bin: int | None = None
    m_bin: int | None = None
    lifecycle: str | None = None
    lifecycle_key: str | None = None
    notes: list[str] = field(default_factory=list)

    def as_dict(self) -> dict:
        return {
            "customer_id": self.customer_id,
            "as_of": self.as_of,
            "policy": self.policy,
            "status": "computed",
            "recency_days": self.recency_days,
            "frequency": self.frequency,
            "monetary": self.monetary,
            "missing_amount_events": self.missing_amount_events,
            "currency_mismatch_events": self.currency_mismatch_events,
            "monetary_by_currency": self.monetary_by_currency or None,
            "considered_events": self.considered_events,
            "bins": {"R": self.r_bin, "F": self.f_bin, "M": self.m_bin},
            "lifecycle": self.lifecycle,
            "lifecycle_key": self.lifecycle_key,
            "notes": self.notes,
        }


def compute_rfm(
    session: Session,
    *,
    customer_id: str,
    as_of,
    family_scope: str | None = None,
    principal: PrincipalContext | None = None,
) -> dict:
    """计算单客户 RFM 与生命周期（确定性，不交模型）。

    - 未配置政策 → not_configured（不默认 0、不发布假生命周期）；
    - 事件口径：occurred_at 已知的事件（未知发生时间不补 now）；
    - family_scope 传入时覆盖政策口径；family 需家庭授权（撤回成员退出）；
    - 手算可复核：R=as_of-最近事件天；F=窗口去重事件数；M=窗口金额和。
    - family 范围成员逐个经四维
      Consent 裁决（data_share，接收方/用途/窗口真实裁决），并按当前
      调用者 principal 裁剪；成员事件无权访问 → 记 notes
      （amount_excluded_members），不越权汇总其金额。
    - 缺 Principal 默认拒绝——
      family_scope=family 且 principal=None 直接 AuthError（401），
      不再默认回退 system:rfm 系统身份聚合；合法系统作业显式传
      服务 Principal（可审计）。
    - 升级为**统一入口
      身份守卫**——复用 `require_principal`（app/security/principal.py）
      在查询任何客户数据前拒绝 None 与空 actor，**与 family_scope 及
      政策配置无关**（反例 F1-missing-context-self/None：
      principal=None + self/默认scope 仍 computed 100.00；空 actor
      三组同漏）。合法系统作业显式传可审计服务 Principal；无需身份
      的纯数值计算不由本函数承担（本函数是查库服务入口合同）。
    """
    at = to_utc(as_of)
    # 显式非法 family_scope 拒绝——API 层已 422，服务
    # 层同口径防御（直接调用者传非法值同样 ValueError，不静默退回 self
    # 也不静默扩权 family）。
    if family_scope is not None and family_scope not in {"self", "family"}:
        raise ValueError(f"family_scope must be 'self' or 'family', got: {family_scope}")
    # 统一入口身份守卫——复用
    # require_principal（与 check_customer_access 同一守卫源），在进入
    # 任何客户数据查询/聚合前拒绝 None 与空 actor，不按 family_scope
    # 叠局部 if（收口计划："compute_rfm 在查询客户数据前复用
    # require_principal 等守卫，拒 None/空actor，不依赖 scope"）。
    # 两处局部 AuthError if（显式 family + 政策默认 family）由
    # 本统一守卫取代——覆盖 self/family/默认全部路径。
    agg_principal: PrincipalContext = require_principal(principal)
    cfg = _select_rfm_policy(session, at)
    if cfg is None:
        return {
            "customer_id": customer_id,
            "as_of": at.isoformat(),
            "status": "not_configured",
            "note": "当前无适用 rfm_config 政策（active 且窗口覆盖 as_of）；R/F/M 不可算，不默认 0，不发布生命周期",
        }
    scope = family_scope or cfg.family_scope
    customer_ids = [customer_id]
    notes: list[str] = []
    if scope == "family":
        # 家庭范围：当前有效家庭关系且 data_share 授权的成员（撤回即退出）
        from app.security.authz import check_customer_access
        from app.security.consent import evaluate_consent

        # principal 已由入口统一守卫 require_principal 校验
        # （None/空actor 全 scope 拒绝），此处 agg_principal 必非 None——
        # 的政策默认 family 局部 if 由统一守卫取代。
        family_claims = (
            session.execute(
                select(m.RelationshipClaim).where(
                    m.RelationshipClaim.subject_id == customer_id,
                    m.RelationshipClaim.predicate.in_(["spouse_of", "child_of", "father_of"]),
                    m.RelationshipClaim.status == "ACTIVE",
                )
            )
            .scalars()
            .all()
        )
        allowed_members: list[str] = []
        unauthorized_members: list[str] = []
        # 成员聚合用**实际调用者**
        # 作为 data_share 接收方与用途裁决——principal.recipient（缺省回退
        # actor_id）/principal.purpose（缺省回退 customer_service）。
        # 不写死 recipient="system:rfm"（只授权系统作业服务主体时，真实
        # RM 调用反而拿不到本人/同域成员授权数据；且 system:rfm 从未真实
        # 获批）。principal 已由 入口统一守卫校验——此处
        # agg_principal 必非 None。
        recipient = str(agg_principal.recipient or agg_principal.actor_id)
        purpose = str(agg_principal.purpose or "customer_service")
        for claim in family_claims:
            # 成员级门卫——当前调用者对该成员无访问权（book/org/
            # 视图/用途）则不计入（不越权汇总范围外成员金额）
            member_subj = session.execute(select(m.Subject).where(m.Subject.id == claim.object_id)).scalar_one_or_none()
            if member_subj is None:
                unauthorized_members.append(claim.object_id)
                continue
            member_decision = check_customer_access(
                agg_principal,
                customer_owner=member_subj.owner,
                customer_org=member_subj.org,
                view="family",
                purpose=agg_principal.purpose,
            )
            if not member_decision.allow:
                unauthorized_members.append(claim.object_id)
                continue
            consents = session.execute(select(m.Consent).where(m.Consent.subject_id == claim.object_id)).scalars().all()
            decision = evaluate_consent(
                consents,
                subject_id=claim.object_id,
                recipient=recipient,
                purpose=purpose,
                action_type="data_share",
                at=at,
            )
            if decision.allow:
                allowed_members.append(claim.object_id)
        customer_ids = [customer_id, *allowed_members]
        notes.append(f"family_scope：本人+授权成员 {len(allowed_members)} 人")
        if unauthorized_members:
            notes.append(f"{len(unauthorized_members)} 名成员未获当前调用者访问授权（不计入，不越权汇总）")
    events = (
        session.execute(
            select(m.Event).where(
                m.Event.customer_id.in_(customer_ids),
                m.Event.event_type.in_(cfg.event_types),
            )
        )
        .scalars()
        .all()
    )
    # occurred_at 已知的事件（未知发生时间不补 now）；类型窄化显式化
    typed: list[tuple[m.Event, datetime]] = [(e, to_utc(e.occurred_at)) for e in events if e.occurred_at is not None]
    considered = [(e, ts) for e, ts in typed if ts <= at]
    result = RfmResult(
        customer_id=customer_id,
        as_of=at.isoformat(),
        policy={"policy_id": cfg.policy_id, "version": cfg.version, "family_scope": scope},
        considered_events=len(considered),
        notes=notes,
    )
    if not considered:
        # 无参与事件：三值不可算（不默认 0），lifecycle=insufficient_data
        result.lifecycle = "insufficient_data"
        result.notes.append("窗口内无参与事件（occurred_at 已知）；R/F/M 不可算")
        return result.as_dict()
    # R：最近一次参与事件距 as_of 的天数
    last = max(ts for _, ts in considered)
    result.recency_days = round((at - last).total_seconds() / 86400.0, 3)
    # F：frequency_days 窗口内去重（customer+type）事件数

    # - 同类型多笔真实交易各自计数（不再把"频次"算成事件类型数——
    #   customer+type 去重只压同一来源重复记录，不压同类型多笔）；
    # - 去重键=来源稳定键：source_ref 存在时用 (source, source_ref)，
    #   否则退回 (customer_id, type, occurred_at)——同一来源对同一单的
    #   重复上报只计一次（真正重复来源去重）。
    freq_window_start = at - timedelta(days=cfg.frequency_days)
    freq_events = [e for e, ts in considered if ts >= freq_window_start]
    dedupe_keys: set[tuple] = set()
    for e in freq_events:
        src = str(e.source_namespace or "")
        src_ref = str((e.payload or {}).get("source_ref") or e.source_event_id or "")
        if src and src_ref:
            dedupe_keys.add((src, src_ref))
        else:
            dedupe_keys.add((e.customer_id, e.event_type, e.occurred_at.isoformat() if e.occurred_at else ""))
    result.frequency = len(dedupe_keys)
    # M：monetary_days 窗口内金额合计（amount_field 缺失计 0 并计数）
    # 币种不一致不直接相加——只合计政策声明
    # 币种（cfg.currency）的事件；其它币种单独计数（currency_mismatch_events）
    # 并按币种分组列出，不冒充同币种总额。
    mon_window_start = at - timedelta(days=cfg.monetary_days)
    total = Decimal(0)
    by_currency: dict[str, str] = {}
    for e, ts in considered:
        if ts < mon_window_start:
            continue
        payload = e.payload or {}
        amount = payload.get(cfg.amount_field) if cfg.amount_field else None
        if amount is None:
            result.missing_amount_events += 1
            continue
        event_currency = str(payload.get("currency", cfg.currency) or cfg.currency)
        try:
            value = Decimal(str(amount))
        except (ArithmeticError, ValueError):
            result.missing_amount_events += 1
            continue
        if event_currency != cfg.currency:
            prev = by_currency.get(event_currency)
            by_currency[event_currency] = str((Decimal(prev) if prev else Decimal(0)) + value)
            result.currency_mismatch_events += 1
            continue
        total += value
        prev = by_currency.get(event_currency)
        by_currency[event_currency] = str((Decimal(prev) if prev else Decimal(0)) + value)
    result.monetary = str(total)
    if by_currency:
        result.monetary_by_currency = by_currency
    # 分档 + 生命周期映射
    result.r_bin = cfg.bin_index("R", float(result.recency_days))
    result.f_bin = cfg.bin_index("F", float(result.frequency))
    result.m_bin = cfg.bin_index("M", float(total))
    key = f"R{result.r_bin}F{result.f_bin}M{result.m_bin}"
    result.lifecycle_key = key
    result.lifecycle = cfg.lifecycle_map.get(key, "unmapped")
    if result.lifecycle == "unmapped":
        result.notes.append(f"生命周期键 {key} 未在政策 lifecycle_map 定义（诚实未映射，不默认编造）")
    if result.missing_amount_events:
        result.notes.append(f"{result.missing_amount_events} 条事件缺失金额字段（按 0 计入并计数，不冒充真实金额）")
    if result.currency_mismatch_events:
        result.notes.append(
            f"{result.currency_mismatch_events} 条事件币种与政策声明币种 {cfg.currency} 不一致（未混入合计，按币种另列 monetary_by_currency）"
        )
    return result.as_dict()
