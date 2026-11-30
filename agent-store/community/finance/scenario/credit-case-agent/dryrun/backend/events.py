# -*- coding: utf-8 -*-
"""阶段D：外部事件五类路由 + 增量调查触发 + 收件箱核实 + 贷后处置。

五类路由（REQ-0012）：
- dismissed   ：rejected/closed 案件只留痕
- auto_resumed：awaiting_materials 且事件为所需材料 → 恢复调查
- suppressed  ：24h 窗口内同类事件 → 抑制留痕
- duplicate   ：重复事件（dedupe_key 命中）→ isNew=false
- incremental ：正常存续案件 → 触发增量调查任务
"""
from __future__ import annotations

import json
from typing import Any, Dict, List, Optional

from state_store import StateStore, now_iso, new_id

# 事件类型 → 收件箱优先级 / 所需材料标记
EVENT_TYPE_META = {
    "lawsuit": {"priority": "high", "title": "重大诉讼",
                "inboxType": "judicial"},
    "transaction_anomaly": {"priority": "high", "title": "交易异常",
                            "inboxType": "market_signal"},
    "financial_report_update": {"priority": "medium", "title": "财报更新",
                                "inboxType": "borrower_request"},
    "guarantor_downgrade": {"priority": "high", "title": "担保人评级下调",
                            "inboxType": "external_risk_event"},
    "environmental_penalty": {"priority": "medium", "title": "环保处罚",
                              "inboxType": "regulatory_penalty"},
}

SUPPRESS_WINDOW_HOURS = 24
# 正常存续可触发增量调查的阶段
ACTIVE_STAGES = ("investigating", "pre_approval", "approved",
                 "contract_signed", "disbursing", "post_loan")


def deliver_event(store: StateStore, case_id: str, event_type: str, detail: str,
                  *, source_system: str = "模拟事件源", confidence: str = "medium",
                  occurred_at: Optional[str] = None,
                  dedupe_key: Optional[str] = None,
                  enqueue_incremental=None) -> Dict[str, Any]:
    """投递外部事件并按五类路由处理。

    enqueue_incremental(case_id, query) -> task_info：由 app 层注入 worker。
    返回 {eventId, isNew, routed, taskId?, inboxItemId?, suppressedEventId?}
    """
    if not store.get_case(case_id):
        raise KeyError(case_id)
    if event_type not in EVENT_TYPE_META:
        raise ValueError(f"event type must be one of {list(EVENT_TYPE_META)}")
    case = store.get_case(case_id)

    # 1) 重复事件：dedupe_key 命中 → isNew=false，不重复调查
    dk = dedupe_key or f"{case_id}:{event_type}:{detail[:64]}"
    dup = store.query_one(
        "SELECT * FROM external_events WHERE case_id=? AND dedupe_key=?",
        (case_id, dk))
    if dup:
        store.audit(case_id, "event.received", payload={
            "eventId": dup["event_id"], "type": event_type,
            "detail": detail[:80], "isNew": False, "routed": "duplicate",
            "note": "重复事件，不重复调查"})
        return {"eventId": dup["event_id"], "isNew": False, "routed": "duplicate"}

    event_id = new_id("ee")
    route = "pending"
    task_info = None
    inbox_item_id = None
    suppressed_of = None

    # 2) rejected/closed → dismissed 只留痕
    if case["stage"] in ("rejected", "closed"):
        route = "dismissed"
    else:
        # 3) 24h 窗口内同 type 事件 → suppressed
        recent = store.query_one(
            "SELECT * FROM external_events WHERE case_id=? AND type=?"
            " AND route='incremental' AND received_at >= datetime('now', ?)",
            (case_id, event_type, f"-{SUPPRESS_WINDOW_HOURS} hours"))
        if recent:
            route = "suppressed"
            suppressed_of = recent["event_id"]
        elif case["stage"] == "awaiting_materials" and event_type == "financial_report_update":
            # 4) 等待材料且收到所需财报 → auto_resumed
            # R17/B5：阶段枚举为 awaiting_materials（approval.ALL_STAGES），
            # 原 waiting_materials 拼写永不匹配 → 待补材料合法事件被路由
            # 为 pending，恢复调查不触发
            # R35：恢复=阶段回写 investigating + case.stage_changed 审计
            # （与 seed 预载段行为同构）。仅清 waiting_reason 不回阶段会使
            # 案件停留 awaiting_materials——该阶段不在 ACTIVE_STAGES，后续
            # 非财报事件将永久路由 pending，调查无法继续
            route = "auto_resumed"
            store.update_case(case_id, stage="investigating", waiting_reason="")
            store.audit(case_id, "case.stage_changed", payload={
                "from": "awaiting_materials", "to": "investigating",
                "detail": "材料齐备自动恢复调查（auto_resumed）"})
        elif case["stage"] in ACTIVE_STAGES:
            # 5) 正常存续 → 增量调查
            route = "incremental"

    store.insert("external_events", {
        "event_id": event_id, "case_id": case_id, "type": event_type,
        "detail": detail, "source_system": source_system, "confidence": confidence,
        "occurred_at": occurred_at or now_iso(), "received_at": now_iso(),
        "dedupe_key": dk, "route": route, "status": "received",
        "investigation_task_id": None, "delivered": 1, "inbox_item_id": None,
    })

    # 高优先级事件（或 auto_resumed）进收件箱
    meta = EVENT_TYPE_META[event_type]
    if route in ("incremental", "auto_resumed", "suppressed", "dismissed"):
        inbox_item_id = new_id("inb")
        store.insert("inbox_items", {
            "item_id": inbox_item_id, "case_id": case_id,
            "type": meta["inboxType"], "priority": meta["priority"],
            "title": f"{meta['title']}：{detail[:40]}",
            "detail": detail,
            "status": "pending" if route != "dismissed" else "noted",
            "reference_id": event_id, "sla_hours": 24 if meta["priority"] == "high" else 72,
            "verification_result": None, "created_at": now_iso(),
        })
        store.update_row("external_events", "event_id", event_id,
                         inbox_item_id=inbox_item_id)

    # 触发增量调查 / 自动恢复
    if route in ("incremental", "auto_resumed"):
        if enqueue_incremental is not None:
            # G05：query 完整携带事件事实（含金额等），供增量调查取数计算，
            # 不得截断导致金额丢失
            task_info = enqueue_incremental(
                case_id,
                f"外部事件触发增量调查：{meta['title']}（{detail}）")
            if task_info:
                store.update_row("external_events", "event_id", event_id,
                                 investigation_task_id=task_info["taskId"])
                # G11/G15/R5：周期来源锚点——事件触发创建的周期必须能直接
                # 回溯其触发事件（investigation_cycles.trigger_event_id），
                # 供周期投影与语义评测 origin 口径使用
                if task_info.get("cycleId"):
                    store.update_row("investigation_cycles", "cycle_id",
                                     task_info["cycleId"],
                                     trigger_event_id=event_id)
                # 高风险变化进入人工收件箱（关联任务）
                store.update_row("inbox_items", "item_id", inbox_item_id,
                                 reference_id=event_id)
        store.audit(case_id, "event.received", payload={
            "eventId": event_id, "type": event_type, "detail": detail[:80],
            "isNew": True, "routed": route,
            "taskId": task_info["taskId"] if task_info else None})
    elif route == "suppressed":
        store.audit(case_id, "event.suppressed", payload={
            "eventId": event_id, "type": event_type, "detail": detail[:80],
            "suppressedOf": suppressed_of,
            "note": f"{SUPPRESS_WINDOW_HOURS}h 窗口内同类事件，抑制但留痕"})
    elif route == "dismissed":
        store.audit(case_id, "event.dismissed", payload={
            "eventId": event_id, "type": event_type, "detail": detail[:80],
            "note": "案件已关闭/拒绝，只留痕"})

    return {"eventId": event_id, "isNew": True, "routed": route,
            "taskId": task_info["taskId"] if task_info else None,
            "inboxItemId": inbox_item_id,
            "suppressedOf": suppressed_of}


def verify_inbox_item(store: StateStore, case_id: str, item_id: str,
                      result: str, operator: str = "贷后管理岗") -> Dict[str, Any]:
    """人工核实收件箱事件：result ∈ confirmed / dismissed / needs_more"""
    row = store.query_one(
        "SELECT * FROM inbox_items WHERE case_id=? AND item_id=?", (case_id, item_id))
    if not row:
        raise KeyError(item_id)
    if result not in ("confirmed", "dismissed", "needs_more"):
        raise ValueError("result must be confirmed|dismissed|needs_more")
    store.update_row("inbox_items", "item_id", item_id,
                     status="verified", verification_result=result,
                     verified_by=operator, verified_at=now_iso())
    store.audit(case_id, "inbox.verified", payload={
        "itemId": item_id, "result": result, "operator": operator,
        "referenceId": row["reference_id"]})
    return {"itemId": item_id, "status": "verified", "result": result}


# ---------------------------------------------------------------- 贷后处置

DISPOSITION_TYPES = ("monitor", "alert", "disposition", "field_visit", "report",
                     "disposition_suggestion")


def suggest_disposition(store: StateStore, case_id: str, *, version_id: int,
                        risk_level: str = "high", event_id: Optional[str] = None,
                        finding_id: Optional[str] = None,
                        summary: str = "") -> Dict[str, Any]:
    """G09：增量调查落版为 high 后，自动创建贷后处置建议 + 审计事件。

    - post_loan_actions：type='disposition_suggestion'，title 引用版本与事件，
      source='agent'，status='pending'（后续由人工经既有 API 接受/调整/完成）
    - 审计：event_type='disposition.suggested'，payload 引用 versionId/eventId/findingId
    - 版本/事件/发现的完整关联写入审计 payload（表结构无 content 列，title 摘要引用）
    """
    if not store.get_case(case_id):
        raise KeyError(case_id)
    parts = [f"V{version_id} 落版为 {risk_level}"]
    if event_id:
        parts.append(f"触发事件 {event_id}")
    if finding_id:
        parts.append(f"关键发现 {finding_id}")
    title = f"贷后处置建议（{'；'.join(parts)}）"
    action_id = new_id("pla")
    pla_ts = now_iso()  # R45：处置建议取号
    store.insert("post_loan_actions", {
        "action_id": action_id, "case_id": case_id,
        "type": "disposition_suggestion", "title": title,
        "owner": "贷后管理岗", "due_at": None, "next_check_at": None,
        "status": "pending", "source": "agent", "assignee": None,
        "completion_result": None, "completed_by": None, "completed_at": None,
        "created_at": pla_ts,
        "seq": store.next_seq(case_id, pla_ts),
    })
    store.audit(case_id, "disposition.suggested", version_id=version_id, payload={
        "actionId": action_id, "type": "disposition_suggestion",
        "versionId": version_id, "eventId": event_id, "findingId": finding_id,
        "riskLevel": risk_level, "summary": (summary or "")[:300],
        "reference": {"versionId": version_id, "eventId": event_id,
                      "findingId": finding_id, "riskLevel": risk_level},
    })
    return {"actionId": action_id, "status": "pending", "title": title}


def create_post_loan_action(store: StateStore, case_id: str, action_type: str,
                            title: str, *, owner: str = "贷后管理岗",
                            source: str = "agent",
                            due_at: Optional[str] = None) -> Dict[str, Any]:
    """创建贷后处置任务（Agent 建议 or 人工）。"""
    if not store.get_case(case_id):
        raise KeyError(case_id)
    if action_type not in DISPOSITION_TYPES:
        raise ValueError(f"action type must be one of {DISPOSITION_TYPES}")
    if not (title or "").strip():
        raise ValueError("title required")
    action_id = new_id("pla")
    pla_ts = now_iso()  # R45：处置任务取号
    store.insert("post_loan_actions", {
        "action_id": action_id, "case_id": case_id, "type": action_type,
        "title": title, "owner": owner, "due_at": due_at,
        "next_check_at": None, "status": "pending", "source": source,
        "assignee": None, "completion_result": None, "completed_by": None,
        "completed_at": None, "created_at": pla_ts,
        "seq": store.next_seq(case_id, pla_ts),
    })
    store.audit(case_id, "post_loan_action.created", payload={
        "actionId": action_id, "type": action_type, "title": title,
        "owner": owner, "source": source})
    return {"actionId": action_id, "status": "pending"}


def assign_post_loan_action(store: StateStore, case_id: str, action_id: str,
                            assignee: str) -> Dict[str, Any]:
    """人工接受/调整处置建议：指派责任人。"""
    row = store.query_one(
        "SELECT * FROM post_loan_actions WHERE case_id=? AND action_id=?",
        (case_id, action_id))
    if not row:
        raise KeyError(action_id)
    if not (assignee or "").strip():
        raise ValueError("assignee required")
    store.update_row("post_loan_actions", "action_id", action_id,
                     assignee=assignee, status="assigned")
    store.audit(case_id, "post_loan_action.assigned", payload={
        "actionId": action_id, "assignee": assignee,
        "humanOverride": True})
    return {"actionId": action_id, "assignee": assignee, "status": "assigned"}


def complete_post_loan_action(store: StateStore, case_id: str, action_id: str,
                              result: str, operator: str = "贷后管理岗") -> Dict[str, Any]:
    """完成处置：记录结果，审计闭环。"""
    row = store.query_one(
        "SELECT * FROM post_loan_actions WHERE case_id=? AND action_id=?",
        (case_id, action_id))
    if not row:
        raise KeyError(action_id)
    if not (result or "").strip():
        raise ValueError("completion result required")
    store.update_row("post_loan_actions", "action_id", action_id,
                     status="done", completion_result=result,
                     completed_by=operator, completed_at=now_iso())
    store.audit(case_id, "post_loan_action.completed", payload={
        "actionId": action_id, "result": result, "operator": operator,
        "dispositionCompleted": True})
    return {"actionId": action_id, "status": "done", "result": result}


def list_post_loan_actions(store: StateStore, case_id: str) -> List[Dict[str, Any]]:
    rows = store.query(
        "SELECT * FROM post_loan_actions WHERE case_id=? ORDER BY created_at",
        (case_id,))
    return [
        {"actionId": r["action_id"], "type": r["type"], "title": r["title"],
         "owner": r["owner"], "dueAt": r["due_at"], "status": r["status"],
         "source": r["source"], "assignee": r["assignee"],
         "completionResult": r["completion_result"],
         "completedBy": r["completed_by"], "completedAt": r["completed_at"],
         "createdAt": r["created_at"]}
        for r in rows
    ]


def list_external_events(store: StateStore, case_id: str) -> List[Dict[str, Any]]:
    rows = store.query(
        "SELECT * FROM external_events WHERE case_id=? ORDER BY rowid DESC",
        (case_id,))
    return [
        {"eventId": r["event_id"], "type": r["type"], "detail": r["detail"],
         "sourceSystem": r["source_system"], "confidence": r["confidence"],
         "route": r["route"], "taskId": r["investigation_task_id"],
         "inboxItemId": r["inbox_item_id"], "dedupeKey": r["dedupe_key"],
         "receivedAt": r["received_at"]}
        for r in rows
    ]
