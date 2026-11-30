"""指标、告警与可观测。"""

from __future__ import annotations

from datetime import datetime, timedelta

from sqlalchemy import func, select
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.core.ids import new_id
from app.db import models as m

# 分类计数名
M_401 = "auth_401"
M_403 = "authz_403"
M_422 = "validation_422"
M_5XX = "server_5xx"
M_AI_OK = "ai_run_ok"
M_AI_FAIL = "ai_run_fail"
M_INGEST = "ingest_ok"
M_RECOMPUTE_OK = "recompute_ok"
M_RECOMPUTE_FAIL = "recompute_fail"
M_LLM_CALL = "llm_call"


def bucket_name(now: datetime) -> str:
    return to_utc(now).strftime("%Y-%m-%dT%H:00")


def incr(session: Session, name: str, *, now: datetime, amount: int = 1) -> None:
    b = bucket_name(now)
    row = session.execute(
        select(m.MetricCounter).where(m.MetricCounter.bucket == b, m.MetricCounter.name == name)
    ).scalar_one_or_none()
    if row is None:
        session.add(
            m.MetricCounter(
                id=new_id("met"),
                bucket=b,
                name=name,
                value=amount,
                window_start=to_utc(now),
                updated_at=to_utc(now),
            )
        )
    else:
        row.value += amount
        row.updated_at = to_utc(now)


def open_alert(session: Session, *, key: str, reason: str, now: datetime, severity: str = "warning") -> m.Alert:
    now = to_utc(now)
    row = session.execute(select(m.Alert).where(m.Alert.key == key)).scalar_one_or_none()
    if row is None:
        row = m.Alert(
            id=new_id("alr"),
            key=key,
            status="open",
            severity=severity,
            reason=reason,
            count=1,
            opened_at=now,
            last_seen_at=now,
        )
        session.add(row)
        return row
    if row.status == "resolved":
        row.status = "open"
        row.opened_at = now
        row.reason = f"recurrence: {reason}"
    row.count += 1
    row.last_seen_at = now
    return row


def resolve_alert(session: Session, *, key: str, now: datetime) -> None:
    row = session.execute(select(m.Alert).where(m.Alert.key == key)).scalar_one_or_none()
    if row is not None and row.status == "open":
        row.status = "resolved"
        row.resolved_at = to_utc(now)


def metrics_summary(session: Session, *, now: datetime, hours: int = 24) -> dict:
    """修复：真滑动窗口（now-hours, now]；分母/时延可对账；样本不足不报 P95。"""
    now = to_utc(now)
    since = now - timedelta(hours=hours)
    # 滑动窗口：桶粒度为小时，取 window_start 落入窗口内的桶求和；
    # 跨界桶不计入（避免高估），边界为保守近似并注明
    rows = session.execute(
        select(m.MetricCounter.name, func.sum(m.MetricCounter.value))
        .where(m.MetricCounter.window_start >= since)
        .group_by(m.MetricCounter.name)
    ).all()
    counters = {name: value for name, value in rows}

    # AI 运行分母与时延（真滑动窗口）：成功/失败分开，样本 <20 不报 P95
    ai_rows = session.execute(
        select(m.AIRun.status, func.count(), func.avg(m.AIRun.duration_ms))
        .where(m.AIRun.started_at >= since)
        .group_by(m.AIRun.status)
    ).all()
    ai_runs_by_status = {status: {"count": cnt, "avg_ms": avg} for status, cnt, avg in ai_rows}
    # 失败类型化对账——AI 运行分母与 provider 故障分母分开
    ai_cat_rows = session.execute(
        select(m.AIRun.error_category, func.count()).where(m.AIRun.started_at >= since).group_by(m.AIRun.error_category)
    ).all()
    ai_runs_by_category = {cat or "": cnt for cat, cnt in ai_cat_rows}
    durations = (
        session.execute(
            select(m.AIRun.duration_ms)
            .where(m.AIRun.started_at >= since, m.AIRun.duration_ms.is_not(None))
            .order_by(m.AIRun.duration_ms)
        )
        .scalars()
        .all()
    )
    p95 = None
    if len(durations) >= 20:  # 样本不足不报 P95
        p95 = durations[max(0, int(len(durations) * 0.95) - 1)]

    # 三时钟与队列事实对账（ENG-03）
    pending_jobs = session.execute(
        select(func.count()).select_from(m.RecomputeJob).where(m.RecomputeJob.status.in_(["pending", "failed"]))
    ).scalar()
    dead_jobs = session.execute(
        select(func.count()).select_from(m.RecomputeJob).where(m.RecomputeJob.status == "dead")
    ).scalar()
    pending_outbox = session.execute(
        select(func.count()).select_from(m.OutboxEvent).where(m.OutboxEvent.status == "pending")
    ).scalar()
    active_states = session.execute(
        select(func.count()).select_from(m.State).where(m.State.status == "active")
    ).scalar()

    alerts = session.execute(select(m.Alert.status, func.count()).group_by(m.Alert.status)).all()

    return {
        "window_hours": hours,
        "window_since": since.isoformat(),
        "counters": counters,
        "ai_runs": {
            "by_status": ai_runs_by_status,
            "by_error_category": ai_runs_by_category,
            "total": sum(v["count"] for v in ai_runs_by_status.values()),
            "p95_ms": p95,
            "p95_note": "样本<20不报" if p95 is None else "",
        },
        "queue": {"pending_jobs": pending_jobs, "dead_jobs": dead_jobs, "pending_outbox": pending_outbox},
        "states": {"active": active_states},
        "alerts": {status: cnt for status, cnt in alerts},
        # tracing 状态摘要附带——
        # noop 明示（未配外部导出的合同）/local 捕获统计；不出域。
        "tracing": _tracing_summary_safe(),
        "note": "滑动窗口按 started_at 过滤；AI 分母含 finished/failed/cancelled 全部终态",
    }


def _tracing_summary_safe() -> dict:
    """tracing 摘要（metrics 附带；异常时降级为 noop 语义不炸 metrics）。"""
    try:
        from app.services.tracing import tracing_status

        return tracing_status()
    except Exception:  # noqa: BLE001 —— metrics 不能因 tracing 失败整体 500
        return {"mode": "noop", "spans": 0, "note": "tracing unavailable; treated as noop"}
