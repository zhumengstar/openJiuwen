# -*- coding: utf-8 -*-
"""人工交互状态机（FEAT-20261026-46 / R31-HUMAN-WAIT-HANDSHAKE，REQ-0036@r2）。

持久化待答交互的生命周期与受权答复校验。合同（R31 §4.3）：
1. `__interaction__`（工具真实调用 request_human_review 触发）→ 落
   HumanInteractionRow(state=open)；任务进入 waiting——分析已完成的部分
   结果保留在事件链，但不冒充交互已恢复。
2. 只有持久化的有效答复（answer 端点：主体权限+客户授权+版本匹配+任务
   waiting 态）或明确取消（任务 cancel → interaction cancelled）能解除等待；
   模型 token / 心跳 / 回放不得解除。
3. 幂等：同主体同答复内容重复提交 → 返回既有答复（不重复计费/续接）；
   陈旧版本（version 不匹配）→ 显式拒绝；不同主体/不同内容的重复答复 →
   冲突拒绝（不能覆盖第一个答复）。
4. 等待中超期（expires_at 已过）→ 交互 expired（诚实失效，不复活）。
"""
from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone
from typing import Any

from ..db import AgentTaskRow, HumanInteractionRow, db_session, new_id, utcnow

# 待答交互默认截止（无显式配置时）：等待中不无限挂起，超期诚实失效
DEFAULT_EXPIRY_S = 30 * 24 * 3600


def _iso_now_plus(seconds: int) -> str:
    return (utcnow() + timedelta(seconds=seconds)).isoformat()


def _parse_iso(value: str | None) -> datetime | None:
    if not value:
        return None
    try:
        d = datetime.fromisoformat(str(value))
        if d.tzinfo is None:
            d = d.replace(tzinfo=timezone.utc)
        return d
    except ValueError:
        return None


def open_interaction_exists(task_id: str) -> bool:
    """任务是否存在 state=open 的待答交互（stream 等待判定/答复入口校验）。"""
    with db_session() as session:
        row = (
            session.query(HumanInteractionRow)
            .filter(
                HumanInteractionRow.tenant_id == "demo-tenant",
                HumanInteractionRow.task_id == task_id,
                HumanInteractionRow.state == "open",
            )
            .first()
        )
        return row is not None


def expire_overdue_interactions(session) -> int:
    """超期 open 交互 → expired（诚实失效，不复活）。

    在读路径（列表/校验）前惰性执行；返回本轮失效数量。
    过期不自动改任务状态——任务保持 waiting，等待用户决定重发/取消；
    这保证"超期诚实处理"（R31 §4.3.4）而不引入隐式自动行为。
    """
    now = utcnow()
    n = 0
    rows = session.query(HumanInteractionRow).filter(HumanInteractionRow.state == "open").all()
    for row in rows:
        exp = _parse_iso(row.expires_at)
        if exp is not None and exp < now:
            row.state = "expired"
            session.add(row)
            n += 1
    if n:
        session.commit()
    return n


def persist_interaction(task_id: str, run_id: str, payload: dict) -> HumanInteractionRow:
    """stream 层消费 `__interaction__` chunk：持久化待答交互（幂等 per tool_call_id）。

    payload 合同（rails.ParentBridgeRail）：
    {tool_call_id, tool, question, context, options, kind}
    同 tool_call_id 已有行 → 返回既有行（不重号；中断恢复/重放不重复落库）。
    """
    tool_call_id = str(payload.get("tool_call_id") or "")
    marker = f"tool_call_id={tool_call_id}"
    with db_session() as session:
        existing = None
        if tool_call_id:
            for row in (
                session.query(HumanInteractionRow)
                .filter(
                    HumanInteractionRow.tenant_id == "demo-tenant",
                    HumanInteractionRow.task_id == task_id,
                )
                .all()
            ):
                if marker in (row.context or ""):
                    existing = row
                    break
        if existing is not None:
            return existing
        row = HumanInteractionRow(
            interaction_id=new_id("itx"),
            tenant_id="demo-tenant",
            task_id=task_id,
            run_id=run_id,
            question=str(payload.get("question") or "请人工复核"),
            context=str(payload.get("context") or ""),
            options_json=json.dumps(list(payload.get("options") or []), ensure_ascii=False),
            state="open",
            version=1,
            expires_at=_iso_now_plus(DEFAULT_EXPIRY_S),
        )
        # 工具调用 ID 存进 context 尾部标记（同调用重放幂等判据），不新增列
        if tool_call_id:
            row.context = (row.context + " | " + marker) if row.context else marker
        session.add(row)
        session.commit()
        session.refresh(row)
        return row


def interaction_payload(row: HumanInteractionRow) -> dict:
    return {
        "interaction_id": row.interaction_id,
        "task_id": row.task_id,
        "run_id": row.run_id,
        "question": row.question,
        "context": row.context,
        "options": json.loads(row.options_json or "[]"),
        "state": row.state,
        "version": row.version,
        "answered_by": row.answered_by,
        "answer": row.answer,
        "answered_at": row.answered_at,
        "expires_at": row.expires_at,
        "created_at": row.created_at,
    }


class InteractionStateError(Exception):
    """交互状态机非法操作（调用方转 409/422）。"""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def apply_answer(
    session,
    interaction_id: str,
    *,
    answered_by: str,
    answer: str,
    version: int,
) -> HumanInteractionRow:
    """受权答复落库（在调用方 session 事务内执行；不提交）。

    校验（全部通过才写）：
    - 交互存在；
    - 超期惰性失效先行（open 且 expires_at 已过 → expired 后拒绝）；
    - state=answered → 幂等判定：同主体同内容返回既有（不重复写）；
      不同主体/内容 → 冲突拒绝；
    - state≠open/answered（cancelled/expired）→ 拒绝（迟到答复不复活）；
    - version 不匹配 → 陈旧答复拒绝（显式 409）。

    成功：state=answered、answered_by/answer/answered_at 留痕、version+1。
    调用方负责任务状态推进与审计提交。
    """
    row = session.get(HumanInteractionRow, interaction_id)
    if row is None or row.tenant_id != "demo-tenant":
        raise InteractionStateError("not_found", f"交互 {interaction_id} 不存在")
    # 惰性超期：校验前把过期的 open 失效
    exp = _parse_iso(row.expires_at)
    if row.state == "open" and exp is not None and exp < utcnow():
        row.state = "expired"
        session.add(row)
        session.commit()
    if row.state == "answered":
        if row.answered_by == answered_by and row.answer == answer:
            return row  # 幂等重试：返回既有答复
        raise InteractionStateError(
            "conflict",
            f"交互 {interaction_id} 已由 {row.answered_by} 答复（{row.answered_at}）；"
            "重复答复按幂等合同处理：同主体同内容幂等返回，不同主体/内容显式拒绝（409）",
        )
    if row.state in ("cancelled", "expired"):
        raise InteractionStateError(
            "conflict",
            f"交互 {interaction_id} 已 {row.state}（等待中取消/超期失效）；迟到答复不能复活交互",
        )
    if row.version != version:
        raise InteractionStateError(
            "stale_version",
            f"交互 {interaction_id} 当前版本 v{row.version}，请求携带 v{version}；"
            "陈旧答复（版本不匹配）显式拒绝，须按当前版本重新提交",
        )
    row.state = "answered"
    row.answered_by = answered_by
    row.answer = str(answer or "")
    row.answered_at = utcnow().isoformat()
    row.version = row.version + 1
    session.add(row)
    return row


def cancel_open_interactions(session, task_id: str) -> int:
    """任务取消时联动取消全部 open 交互（等待中取消 → 迟到答复不复活）。"""
    rows = (
        session.query(HumanInteractionRow)
        .filter(
            HumanInteractionRow.tenant_id == "demo-tenant",
            HumanInteractionRow.task_id == task_id,
            HumanInteractionRow.state == "open",
        )
        .all()
    )
    for row in rows:
        row.state = "cancelled"
        session.add(row)
    return len(rows)


def task_waiting_gate(session, task_id: str) -> bool:
    """任务是否因待答交互处于 waiting 语义（存在 open 交互且任务 state=waiting）。"""
    task = session.get(AgentTaskRow, task_id)
    if task is None or task.state != "waiting":
        return False
    row = (
        session.query(HumanInteractionRow)
        .filter(
            HumanInteractionRow.tenant_id == "demo-tenant",
            HumanInteractionRow.task_id == task_id,
            HumanInteractionRow.state == "open",
        )
        .first()
    )
    return row is not None


def all_open_answered(session, task_id: str) -> bool:
    """任务全部 open 交互已答复（答复后任务可续接执行）。"""
    rows = (
        session.query(HumanInteractionRow)
        .filter(
            HumanInteractionRow.tenant_id == "demo-tenant",
            HumanInteractionRow.task_id == task_id,
        )
        .all()
    )
    if not rows:
        return False
    return all(r.state in ("answered", "cancelled", "expired") for r in rows)
