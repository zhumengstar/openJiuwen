"""保留/清除政策参数化与执行。

评审裁决：
- 不得擅自填真实保留年限或删除审批角色，也不能在未定政策下执行清除；
- 需要政策草案可审阅：数据类别/保管位置、保留起点与期限参数、保全例外、
  审批责任、到期操作和引用/审计留痕、失败恢复；
- 用合成时钟/对象验证，不对现服清库，不要求无痕删审计；
- 政策不要求数字全部写死在代码里（RulePolicy kind=retention 参数化）。

实现口径：
- 政策类别三档：evidence（原始证据）/ audit（审计链）/ memory（MemoryRef 引用）；
- 保管位置（location）：SQLite 单库（业务表/审计表/记忆引用表）；
- 保留起点（retention_anchor）：received_at（证据）/entry at（审计）/created_at（记忆引用）；
- 期限参数（retention_days）：政策显式给值；无政策=未配置（not_configured），
  不默认任何年限、不执行任何清除；
- 保全例外（hold_exceptions）：撤权不无痕删除历史（原文）——
  涉未结争议主张/在用授权同意的引用不清除；
- 审批（approver）：lead/admin 审批激活政策（复用规则政策生命周期）；
- 到期操作：dry_run 预览（默认）/commit 执行；执行留审计留痕（entry 落审计
  链，原文审计行不删除——被清除对象只标记不物理删，审计链保持完整）；
- 恢复证据：执行报告逐条列 target/anchor/expired_at/action，失败可重跑
  （幂等：已 cleared 的对象再次扫描不再重复计入）。
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import cast

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.db import models as m
from app.security.principal import PrincipalContext
from app.services.audit import audit

RETENTION_KIND = "retention"
RETENTION_POLICY_ID = "retention-default"
# 三类政策类别（evidence/audit/memory）——未知类别拒绝
RETENTION_CATEGORIES = {"evidence", "audit", "memory"}


def _row_customer_subject(session: Session, row) -> m.Subject | None:
    """行→所属客户主体。

    Evidence 按 customer_id 定位所属客户（无 customer_id 的证据返回 None）；
    MemoryRef 按 customer_id 同口径。所属客户不存在也返回 None。
    """
    customer_id = getattr(row, "customer_id", None)
    if not customer_id:
        return None
    return session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()


def _row_in_customer_scope(session: Session, principal: PrincipalContext, row) -> bool:
    """按**当前客户授权**裁决行是否在调用者范围内。

    评审反例（extended_controls RETENTION-current-customer-not-stale-
    evidence-owner）：证据 owner 保留旧作者 rm_demo_1，但客户已转出其 book——
    RM 对该客户 404，扫描却按 Evidence.owner 返回证据 ID；lead 执行后清了
    范围外原文。正确口径与读消费者（/api/customers/{cid} → NotFoundError）
    一致：按证据所属**客户主体**的当前 owner/org，经 check_customer_access
    裁决（admin 全量/lead 同机构或 owner_scope/RM 本人 book）。

    - 无 customer_id 或客户主体不存在的行（口径保持）：无客户
      归属的治理/遗留行按**行作者**（Evidence.owner）裁决——作者本人可见，
      其余仅 admin/lead；不回退到"RM 一律可见"（范围外作者行不泄露）。
    - MemoryRef 有独立 customer_id 列，同口径。
    """
    roles = set(principal.roles)
    if "admin" in roles:
        return True
    subj = _row_customer_subject(session, row)
    if subj is not None:
        from app.security.authz import check_customer_access

        decision = check_customer_access(
            principal,
            customer_owner=subj.owner,
            customer_org=subj.org,
            view="customer_service",
            purpose=principal.purpose,
        )
        return bool(decision.allow)
    # 无客户归属：行作者口径：RM 只见自己作者行；lead 兜底可见）
    if "lead" in roles:
        return True
    row_owner = str(getattr(row, "owner", "") or "")
    if row_owner and row_owner == principal.actor_id:
        return True
    if row_owner and row_owner in principal.owner_scope:
        return True
    return False


@dataclass(frozen=True)
class RetentionPolicy:
    """解析后的保留政策（RulePolicy kind=retention 参数消费方）。"""

    policy_id: str
    version: int
    category: str  # evidence | audit | memory
    retention_days: int
    location: str  # 保管位置声明（信息性，对账用）
    approver: str = ""
    status: str = "active"

    def cutoff(self, at) -> object:
        """到期边界：起点早于 at - retention_days 的对象到期（UTC 归一）。"""
        return to_utc(at) - timedelta(days=self.retention_days)


def retention_policy_from_row(row) -> RetentionPolicy | None:
    """RulePolicy 行 → RetentionPolicy；参数缺失/类别非法返回 None（不消费）。"""
    if row is None:
        return None
    params = row.params or {}
    category = str(params.get("category", ""))
    days = params.get("retention_days")
    if category not in RETENTION_CATEGORIES or not isinstance(days, int) or isinstance(days, bool):
        return None
    if days < 1:
        return None
    return RetentionPolicy(
        policy_id=row.policy_id,
        version=row.version or 1,
        category=category,
        retention_days=int(days),
        location=str(params.get("location", "sqlite:cp.db")),
        approver=str(row.approved_by or ""),
        status=str(row.status or ""),
    )


def _select_policy(session: Session, category: str, now) -> RetentionPolicy | None:
    """当前适用保留政策（active 且窗口覆盖 now，取最高版本）。


    - select_active_policy 按窗口+最高版本只选**一行**；三个类别同时激活时
      不同 policy_id 各自独立——本函数按"类别匹配"在全部 active 政策中
      选择当前类别的最高版本政策，不再让最高版本的其它类别政策遮蔽
      本类别（原实现只取 select_active_policy 的单行结果，类别不匹配
      即返回 None，表现为"多类别激活时只有版本号最高的那类生效"）。
    - 无任何类别匹配的适用政策 → None：诚实 not_configured。
    - 同类别多条 active：窗口过滤后取最高版本（select_active_policy 语义）。
    """
    from app.domain.policies import select_active_policy

    rows = (
        session.execute(
            select(m.RulePolicy).where(m.RulePolicy.kind == RETENTION_KIND, m.RulePolicy.status == "active")
        )
        .scalars()
        .all()
    )
    at = to_utc(now)
    candidates = []
    for row in rows:
        policy = retention_policy_from_row(row)
        if policy is None or policy.category != category:
            continue
        # 窗口过滤后保留该类别的全部候选，最高版本优先
        if row.effective_from is not None and at < to_utc(row.effective_from):
            continue
        if row.effective_to is not None and at >= to_utc(row.effective_to):
            continue
        candidates.append(row)
    if not candidates:
        return None
    effective = select_active_policy(candidates, at)
    return retention_policy_from_row(effective)


def _evidence_hold(session: Session, evidence: m.Evidence) -> bool:
    """保全例外：证据被未结争议主张或在用授权同意引用时不清除。

    撤权不无痕删除历史：已被任何关系主张/Consent 引用的
    证据保留原文本（retention 标记），到期只在满足"无保全例外"时执行。
    """
    claim_ref = session.execute(
        select(m.RelationshipClaim.id).where(m.RelationshipClaim.evidence_id == evidence.id).limit(1)
    ).scalar_one_or_none()
    if claim_ref is not None:
        return True
    consent_ref = session.execute(
        select(m.Consent.id).where(m.Consent.evidence_id == evidence.id).limit(1)
    ).scalar_one_or_none()
    return consent_ref is not None


def _anchor_of(row: m.Evidence | m.AuditLog | m.MemoryRef) -> datetime | None:
    """保留起点：证据 received_at / 审计 at / 记忆引用 created_at（UTC）。

    **显式截止时间不是保留
    起点**——MemoryRef.retention_until 是业务到期边界（deadline），不再
    作为 anchor 参与"anchor + retention_days"计算（原实现把截止时间当
    起点后再加保留周期，等于在截止后再等 retention_days）。到期判定见
    `_due_deadline_of`（四类边界用例独立判定）。
    """
    if isinstance(row, m.Evidence):
        if row.received_at is not None:
            return to_utc(row.received_at)
        return to_utc(row.created_at)
    if isinstance(row, m.AuditLog):
        return to_utc(row.at)
    if isinstance(row, m.MemoryRef):
        return to_utc(row.created_at)
    return None


def _due_deadline_of(row: m.Evidence | m.AuditLog | m.MemoryRef) -> datetime | None:
    """显式截止时间（deadline）——有值时即该对象的到期边界。

    四类边界用例（由 scan_retention 统一消费）：
    - 过去截止（retention_until < now）→ 到期（due）；
    - 等于截止（retention_until == now）→ 到期（due，边界含）；
    - 未来截止（retention_until > now）→ 保留（不再叠加保留周期）；
    - 无显式截止（None）→ 按 anchor + 政策 retention_days 判定。
    """
    if isinstance(row, m.MemoryRef) and row.retention_until is not None:
        return to_utc(row.retention_until)
    return None


def _is_cleared(session: Session, category: str, row: m.Evidence | m.AuditLog | m.MemoryRef) -> bool:
    """幂等判定：审计链已有该对象的 retention.expire 条目（执行留痕即标记）。

    Evidence/MemoryRef 无 extra 列（不改表结构）：执行幂等以审计链
    retention.expire 条目为准——target 形如 "<category>:<row_id>"，
    已执行过的对象再次扫描不再重复计入。audit target 上限 120 字符。
    """
    entry = session.execute(
        select(m.AuditLog.id)
        .where(
            m.AuditLog.action == "retention.expire",
            m.AuditLog.target == f"{category}:{row.id}"[:120],
        )
        .limit(1)
    ).scalar_one_or_none()
    return entry is not None


def scan_retention(
    session: Session,
    *,
    category: str,
    now,
    execute: bool = False,
    principal: PrincipalContext | None = None,
) -> dict:
    """到期扫描与执行（核心入口）。

    - category 不在三类内 → 422 由 API 层拒绝；此处 ValueError 兜底；
    - 未配置当前政策 → {"status": "not_configured"}，不默认任何年限；
    - execute=False（默认）dry-run：只列到期对象与保全例外，不落任何标记；
    - execute=True：到期且无保全例外的对象清原文（Evidence quote_text 置空
      ——不物理删行、审计行不删除），逐条审计留痕（retention.expire，
      target="<category>:<id>"）；已执行对象按审计条目幂等跳过；
    - principal 传入时行级范围裁剪（admin 全量/lead 团队/RM 本人
      book；范围外行不进 due/held/cleared，不越权清原文）；
    - memory 类别执行接通真实 SDK forget（MemoryRef.unit_id →
      adapter.forget），只有 SDK 实际删除成功才记 cleared+审计留痕；
      失败逐条列 failed（可重试），不伪幂等成功（审计历史不删）。
    - 显式截止时间独立判定——MemoryRef.retention_
      until 是到期边界而非保留起点（四类边界用例：过去/等于截止→到期、
      未来截止→保留、无显式截止→anchor+retention_days）；deadline 到期
      的条目 expired_at=截止时间（不再叠加一个保留周期）。
    - 返回 counts（due/held/cleared/skipped/failed）与逐条明细（前 50 条）。
    """
    if category not in RETENTION_CATEGORIES:
        raise ValueError(f"unknown retention category: {category}")
    at = to_utc(now)
    policy = _select_policy(session, category, at)
    if policy is None:
        return {
            "status": "not_configured",
            "category": category,
            "note": "当前无适用的 retention 政策（active 且窗口覆盖 now）；不默认任何年限，不执行清除",
        }
    cutoff = policy.cutoff(at)
    model = {"evidence": m.Evidence, "audit": m.AuditLog, "memory": m.MemoryRef}[category]
    rows = cast(
        "list[m.Evidence | m.AuditLog | m.MemoryRef]",
        session.execute(select(model)).scalars().all(),
    )
    # 行级范围裁剪按**当前客户授权**——Evidence/MemoryRef 按所属
    # 客户主体的当前 owner/org 经 check_customer_access 裁决（客户转出后旧
    # 作者不再获权，dry-run 不泄露范围外证据 ID，execute 不清范围外原文）；
    # AuditLog 行不属客户数据（治理行），由 execute 角色门卫限制。
    if principal is not None:
        if category in {"evidence", "memory"}:
            rows = [r for r in rows if _row_in_customer_scope(session, principal, r)]
    due: list[dict] = []
    held: list[dict] = []
    failed: list[dict] = []
    cleared = 0
    skipped = 0
    memory_adapter = None
    if category == "memory" and execute:
        # 真实 SDK forget 接通（MemoryRef.scope 携带 org/user/agent
        # → SDK scope 五维重建；错误 scope 不命中单元 → forget False 如实计失败）
        from app.services.memory_adapter import MemoryAdapter

        memory_adapter = MemoryAdapter()
    for row in rows:
        row_id = str(row.id)
        if _is_cleared(session, category, row):
            skipped += 1
            continue
        # 到期判定区分两个独立字段/契约——
        # 显式截止（deadline）优先：过去/等于截止 → 到期；未来截止 →
        # 保留（不叠加保留周期）；无显式截止 → 按 anchor 与政策
        # retention_days 判定（cutoff 之前起点的对象到期）。
        deadline = _due_deadline_of(row)
        if deadline is not None:
            if deadline > at:
                continue  # 未来截止：保留（显式截止未到，不提前清）
            anchor = _anchor_of(row)
            expired_at = deadline
        else:
            anchor = _anchor_of(row)
            if anchor is None or anchor >= cutoff:  # type: ignore[operator]
                continue  # 未到期（保留期内）
            expired_at = anchor + timedelta(days=policy.retention_days)
        # 审计类别：只标记到期审计行（历史链不重写不删除，链校验保持 ok——
        # retention 留痕条目不动既有行的 prev_hash/entry_hash 材料）
        hold = _evidence_hold(session, row) if isinstance(row, m.Evidence) else False
        entry = {
            "id": row_id,
            "anchor": anchor.isoformat() if anchor else None,
            "expired_at": expired_at.isoformat(),
        }
        if deadline is not None:
            entry["deadline_basis"] = "retention_until"
        if hold:
            held.append(entry)
            continue
        if not execute:
            due.append(entry)
            continue
        # memory 类别——实际 SDK forget（成功才记已清除）
        if category == "memory":
            if memory_adapter is None:  # pragma: no cover - execute=True 才进入
                failed.append({**entry, "reason": "memory_adapter_unavailable"})
                continue
            ref = cast(m.MemoryRef, row)
            scope = ref.scope or {}
            # 用**原始完整 scope** 精确定位遗忘——
            # session_key/case_id 从 MemoryRef.scope 恢复（写入时已保存原始
            # 五维授权上下文）；缺字段的存量引用按可恢复策略回退
            # （session_key 缺失→purpose；case_id 缺失→空），不静默伪造
            # session 也不写死 "retention"——错误 scope 定位不到单元时
            # forget 如实失败列 failed 可重试。
            ok = memory_adapter.forget(
                user=str(scope.get("user", "")),
                customer_id=str((scope.get("agent", "") or "").removeprefix("cust:")),
                session_key=str(scope.get("session_key", "") or ref.purpose or ""),
                unit_id=ref.unit_id,
                purpose=str(ref.purpose or ""),
                recipient=str(ref.recipient or ""),
                case_id=str(scope.get("case_id", "") or ""),
            )
            if not ok:
                # 实际遗忘失败：留 failed 供重试，不写审计留痕（不伪成功）
                failed.append({**entry, "unit_id": ref.unit_id, "reason": "sdk_forget_not_effective"})
                continue
            audit(
                session,
                at=at,
                actor="system:retention",
                action="retention.expire",
                target=f"{category}:{row_id}"[:120],
                reason=f"policy {policy.policy_id} v{policy.version} expired; sdk forget effective",
                version=f"v{policy.version}",
                context={
                    "category": category,
                    "anchor": entry["anchor"],
                    "expired_at": entry["expired_at"],
                    "unit_id": ref.unit_id,
                },
            )
            cleared += 1
            due.append(entry)
            continue
        # 执行：清原文（证据 quote_text 置空——不物理删行）+ 审计留痕（幂等标记）
        if isinstance(row, m.Evidence) and row.quote_text:
            row.quote_text = ""
        audit(
            session,
            at=at,
            actor="system:retention",
            action="retention.expire",
            target=f"{category}:{row_id}"[:120],
            reason=f"policy {policy.policy_id} v{policy.version} expired",
            version=f"v{policy.version}",
            context={"category": category, "anchor": entry["anchor"], "expired_at": entry["expired_at"]},
        )
        cleared += 1
        due.append(entry)
    counts = {
        "due": len(due) - cleared if execute else len(due),
        "held": len(held),
        "cleared": cleared,
        "skipped_idempotent": skipped,
        "failed": len(failed),
    }
    out: dict = {
        "status": "executed" if execute else "dry_run",
        "category": category,
        "policy": {"policy_id": policy.policy_id, "version": policy.version, "retention_days": policy.retention_days},
        "counts": counts,
        "due_sample": due[:50],
        "held_sample": held[:50],
        "note": (
            "到期执行：证据原文置空（不物理删行）；memory 类别经真实 SDK forget"
            "（实际效果成功才记已清除，失败列 failed 可重试）；执行留痕=审计链 retention.expire 条目"
            "（幂等依据）；审计行保留（撤权不无痕删除历史）"
            if execute
            else "dry-run 只读预览：不落任何标记；保全例外（被未结主张/在用同意引用）不出现在 due 中"
        ),
    }
    if failed:
        out["failed_sample"] = failed[:50]
    if principal is not None:
        out["scope"] = {
            "actor": principal.actor_id,
            "roles": sorted(set(principal.roles)),
            "note": "行级范围裁剪按当前客户授权（所属客户 owner/org 经 check_customer_access；客户转出后旧证据作者不再获权）；范围外行不计入",
        }
    return out
