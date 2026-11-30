"""审计完整性：哈希链。不能声称密码学证明未实际实施。

修复：hash 材料统一 canonical 序列化——时间一律 UTC ISO（读回 naive 与写入
aware 归一化），context JSON 序列化后参与 hash（逐字段篡改可检出），key 顺序
稳定。旧链不重写：迁移后新记录按新规则校验，历史断链如实呈现。
"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.core.ids import canonical_json, short_hash
from app.db import models as m

# v2 hash 规则：UTC 时间 + context 参与；v1（旧记录）不含 context
HASH_VERSION = 2


def _hash_material(
    prev_hash: str,
    at: datetime,
    actor: str,
    action: str,
    target: str,
    reason: str,
    version: str,
    evidence_ref: str,
    trace_id: str,
    context: dict | None,
) -> str:
    """canonical 材料：时间归一 UTC ISO；context 稳定序列化参与 hash。"""
    return "|".join(
        [
            prev_hash,
            to_utc(at).isoformat() if at else "",
            actor,
            action,
            target,
            reason,
            version,
            evidence_ref,
            trace_id,
            canonical_json(context or {}),
        ]
    )


def audit(
    session: Session,
    *,
    at: datetime,
    actor: str,
    action: str,
    target: str = "",
    reason: str = "",
    version: str = "",
    evidence_ref: str = "",
    trace_id: str = "",
    context: dict | None = None,
) -> m.AuditLog:
    prev = session.execute(select(m.AuditLog).order_by(m.AuditLog.id.desc()).limit(1)).scalar_one_or_none()
    prev_hash = prev.entry_hash if prev else ""
    ctx = context or {}
    material = _hash_material(prev_hash, at, actor, action, target, reason, version, evidence_ref, trace_id, ctx)
    entry = m.AuditLog(
        at=to_utc(at),
        actor=actor,
        action=action,
        target=target,
        reason=reason,
        version=version,
        evidence_ref=evidence_ref,
        trace_id=trace_id,
        context=ctx,
        prev_hash=prev_hash,
        entry_hash=short_hash(material),
        hash_version=HASH_VERSION,
    )
    session.add(entry)
    return entry


def verify_chain(session: Session) -> dict:
    """校验审计链完整性（/api/audit/verify）。

    v2 记录：全字段（含 context）校验；v1 历史记录：按旧材料（不含 context）
    校验时间字段的归一化差异单列（serialization_diff），与真实篡改区分，
    不清空日志重建"全绿"。
    """
    rows = session.execute(select(m.AuditLog).order_by(m.AuditLog.id.asc())).scalars().all()
    prev_hash = ""
    broken: list[int] = []
    serialization_diff: list[int] = []
    for row in rows:
        hv = getattr(row, "hash_version", 1) or 1
        if hv >= 2:
            material = _hash_material(
                prev_hash,
                row.at,
                row.actor,
                row.action,
                row.target,
                row.reason,
                row.version,
                row.evidence_ref,
                row.trace_id,
                row.context or {},
            )
            if row.prev_hash != prev_hash or row.entry_hash != short_hash(material):
                broken.append(row.id)
        else:
            # v1：时间按归一化 UTC 校验（修复 SQLite naive/aware 表示差异导致的假断链）
            material_v1 = "|".join(
                [
                    prev_hash,
                    to_utc(row.at).isoformat() if row.at else "",
                    row.actor,
                    row.action,
                    row.target,
                    row.reason,
                    row.version,
                    row.evidence_ref,
                    row.trace_id,
                ]
            )
            if row.prev_hash != prev_hash:
                broken.append(row.id)
            elif row.entry_hash != short_hash(material_v1):
                # 材料不等可能是旧写入时区表示差异：尝试写入时原样 isoformat 复核
                raw_material = (
                    f"{prev_hash}|{row.at.isoformat()}|{row.actor}|{row.action}|{row.target}|"
                    f"{row.reason}|{row.version}|{row.evidence_ref}|{row.trace_id}"
                )
                if row.entry_hash == short_hash(raw_material):
                    serialization_diff.append(row.id)
                else:
                    broken.append(row.id)
        prev_hash = row.entry_hash
    return {
        "total": len(rows),
        "broken": broken,
        "serialization_diff": serialization_diff,
        "ok": not broken,
        "head": prev_hash,
        "hash_version": HASH_VERSION,
        "note": "v2 含 context 篡改检出；serialization_diff 为旧时区表示差异，非篡改",
    }
