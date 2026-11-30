# -*- coding: utf-8 -*-
"""案件九段状态聚合：GET /api/cases/{id}/state 的数据源。

G03 契约（REQ-0015）：
- 外层为 {snapshot, versions, recentEvents}
- snapshot 九段（部署版）：case / risk / evidence / anomalies / findings /
  decisions / approvalConditions / investigationPlans / investigationCycles
- 假设位于 risk.hypotheses；各对象集合采用 {items: []}
"""
from __future__ import annotations

import json
import logging
from typing import Any, Dict, List, Optional

from state_store import StateStore, now_iso
from domain import cycle_trigger_event_id
import money_facts

logger = logging.getLogger(__name__)


def _amount_projection(store: StateStore, case_id: str,
                       text: Optional[str]) -> Optional[Dict[str, Any]]:
    """MONEY-FACT-r1 读时投影：旧对象原文保留，附加金额核验状态。

    只有存在不一致/未核验/校验异常时才返回字段；不一致作为"待复核更正"
    提示（不自动改写历史对象），未核验标注为未核验。
    MONEY-FACT-r1 失败关闭：校验执行异常时不返回 None（否则读侧会当作
    "无金额问题"继续展示原文），改为显式 ERROR 投影阻断业务金额引用。
    """
    try:
        return money_facts.inspect_text((store, case_id), text)
    except Exception:  # noqa: BLE001
        return {"status": money_facts.ERROR,
                "message": "金额核验未完成，已阻断业务金额引用，请按证据核对",
                "issues": []}


def _load_list(raw: Optional[str]) -> List[Any]:
    if not raw:
        return []
    try:
        return json.loads(raw)
    except Exception:
        return []


def case_timeline(store: StateStore, case_id: str) -> List[Dict[str, Any]]:
    """从审计链重建案件里程碑（recentEvents 数据源，含种子事件）。"""
    rows = store.query(
        "SELECT * FROM audit_events WHERE case_id=? ORDER BY rowid", (case_id,)
    )
    timeline: List[Dict[str, Any]] = []
    for r in rows:
        et = r["event_type"]
        payload = _load_list(r["payload"])
        if et == "case.created":
            timeline.append({"t": r["created_at"][:10], "event": "案件受理",
                             "detail": payload.get("detail", "")})
        elif et == "case.event":
            timeline.append({"t": payload.get("t", r["created_at"][:10]),
                             "event": payload.get("event", et),
                             "detail": payload.get("detail", "")})
        elif et == "case.stage_changed":
            timeline.append({"t": r["created_at"], "event": "阶段变更",
                             "detail": payload.get("detail", "")})
        elif et == "task.started":
            timeline.append({"t": r["created_at"], "event": "调查开始",
                             "detail": f"触发方式：{payload.get('trigger', 'chat')}"})
        elif et == "task.completed":
            timeline.append({"t": r["created_at"], "event": "调查完成", "detail": "完成"})
        elif et == "version.landed":
            timeline.append({"t": r["created_at"], "event": "风险版本更新",
                             "detail": f"V{payload.get('version')} · {payload.get('reason', '')}"})
        elif et == "event.received":
            timeline.append({"t": r["created_at"], "event": "外部事件",
                             "detail": payload.get("detail", "")})
        elif et == "decision.made":
            timeline.append({"t": r["created_at"], "event": "决策",
                             "detail": payload.get("detail", "")})
        elif et == "disbursement.blocked":
            timeline.append({"t": r["created_at"], "event": "放款阻断",
                             "detail": payload.get("detail", "")})
        elif et == "disbursement.executed":
            timeline.append({"t": r["created_at"], "event": "放款执行",
                             "detail": payload.get("detail", "")})
        elif et == "contract.checked":
            timeline.append({"t": r["created_at"], "event": "合同比对",
                             "detail": payload.get("detail", "")})
    return timeline


def _case_section(store: StateStore, case: Dict[str, Any]) -> Dict[str, Any]:
    case_id = case["case_id"]
    active_task_row = store.query_one(
        "SELECT * FROM tasks WHERE case_id=? AND status IN ('queued','running','paused')"
        " ORDER BY created_at DESC LIMIT 1", (case_id,),
    )
    active_task = None
    if active_task_row:
        active_task = {
            "taskId": active_task_row["task_id"],
            "status": active_task_row["status"],
            "kind": active_task_row["kind"],
            "progress": active_task_row["progress"],
            "currentStep": active_task_row["current_step"],
        }
    else:
        last = store.query_one(
            "SELECT * FROM tasks WHERE case_id=? ORDER BY created_at DESC LIMIT 1",
            (case_id,),
        )
        if last:
            active_task = {"taskId": last["task_id"], "status": last["status"],
                           "kind": last["kind"], "progress": 100,
                           "currentStep": last["current_step"]}
    pending_inbox = store.query_one(
        "SELECT COUNT(*) AS n FROM inbox_items WHERE case_id=? AND status='pending'",
        (case_id,),
    )["n"]
    return {
        "caseId": case["case_id"], "borrower": case["borrower"],
        "industry": case["industry"], "region": case["region"],
        "product": case["product"], "amount": case["amount"],
        "term": case["term"], "stage": case["stage"], "status": case["status"],
        "owner": case["owner"], "createdAt": case["created_at"],
        "updatedAt": case["updated_at"], "lastEventAt": case["last_event_at"],
        "activeTask": active_task,
        "pendingInboxCount": pending_inbox,
    }


def _risk_section(store: StateStore, case: Dict[str, Any]) -> Dict[str, Any]:
    case_id = case["case_id"]
    risk_level = case["current_risk_level"]
    risk_map = {"high": "高", "medium": "中", "low": "低", "unknown": "未评估"}
    latest_snapshot = store.get_version(case_id, case["current_version"]) \
        if case["current_version"] >= 1 else None
    state_json = latest_snapshot["state"] if latest_snapshot else {}
    # R14/REQ0042-SUMMARY：全文入口——经 version.landed 审计定位落版任务，
    # 前端跳转 GET /api/tasks/{taskId}/events 读取完整 text 事件；
    # 仅当该任务确实持久了 text 事件才返回（种子任务的审计带 task_id
    # 但没有 task_events，全文取不到时如实 None，前端隐藏入口）
    full_summary_source = None
    if case["current_version"] >= 1:
        landed = store.query_one(
            "SELECT task_id FROM audit_events WHERE case_id=?"
            " AND event_type='version.landed' AND version_id=?"
            " AND task_id IS NOT NULL ORDER BY rowid DESC",
            (case_id, case["current_version"]))
        if landed:
            has_text = store.query_one(
                "SELECT event_id FROM task_events WHERE task_id=?"
                " AND kind='text' LIMIT 1", (landed["task_id"],))
            if has_text:
                full_summary_source = {"taskId": landed["task_id"],
                                       "version": case["current_version"]}
    hypotheses = []
    for r in store.query(
            "SELECT * FROM hypotheses WHERE case_id=?"
            " ORDER BY created_at DESC LIMIT 12", (case_id,)):
        item = {
            "id": r["hypothesis_id"],
            "text": r["statement"],
            "status": r["status"],
            "verificationPlan": r["verification_plan"] or "",
            "supportingIds": _load_list(r["supporting_ids"]),
            "opposingIds": _load_list(r["opposing_ids"]),
            # R24/REQ0005-SOURCE-LINK：形成线索引用（提出依据）与核验依据分开
            "formationIds": _load_list(r["formation_ids"]),
            "cycleId": r["cycle_id"],
            "updatedAt": r["updated_at"],
        }
        # MONEY-FACT-r1：旧对象原文保留，附加金额核验状态（有疑点才出字段）
        proj = _amount_projection(
            store, case_id,
            f"{r['statement']}\n{r['verification_plan'] or ''}")
        if proj:
            item["amountVerification"] = proj
        hypotheses.append(item)
    summary_text = (f"{state_json.get('summary', case['summary']) or ''}\n"
                    f"{case['agent_recommendation'] or ''}")
    # V0 为案件背景档案（非调查结论），金额提示只针对已落版摘要/建议；
    # 避免把背景叙述当成“待更正业务结论”造成误导性警示。
    summary_proj = (_amount_projection(store, case_id, summary_text)
                    if case["current_version"] >= 1 else None)
    summary = state_json.get("summary", case["summary"])
    recommendation = case["agent_recommendation"]
    if summary_proj:
        # 历史摘要/建议金额确认不一致时，业务投影改用已核验句+待核提示；
        # 快照/案件原始字段不改写，原件仍可追溯。
        try:
            summary, _ = money_facts.sanitize_business_text(
                (store, case_id), summary or "")
            recommendation, _ = money_facts.sanitize_business_text(
                (store, case_id), recommendation or "")
        except Exception:  # noqa: BLE001
            # MONEY-FACT-r1 失败关闭：清洗不可用时不保留原文（否则错值
            # 直接回放给前端），改为可读阻断占位并显式 ERROR 状态。
            summary = "（金额核验未完成，摘要已阻断，请按证据核对）"
            recommendation = "（金额核验未完成，摘要已阻断，请按证据核对）"
            summary_proj = {"status": money_facts.ERROR,
                            "message": "金额核验未完成，已阻断业务金额引用，"
                                       "请按证据核对",
                            "issues": []}
    # MONEY-FACT-r1：风险因素 rationale 逐个读时投影（复制 dict，不回写库）
    factors: List[Dict[str, Any]] = []
    for factor in store.current_factors(case_id):
        item = dict(factor)
        rationale = item.get("rationale") or ""
        if rationale:
            try:
                factor_proj = money_facts.inspect_text(
                    (store, case_id), rationale)
            except Exception:  # noqa: BLE001
                factor_proj = {"status": money_facts.ERROR,
                               "message": "金额核验未完成"}
            if factor_proj:
                item["amountVerification"] = factor_proj
        factors.append(item)
    return {
        "riskLevel": risk_level,
        "riskLevelText": risk_map.get(risk_level, risk_level),
        "version": case["current_version"],
        "factors": factors,
        "agentRecommendation": recommendation,
        "summary": summary,
        "fullSummarySource": full_summary_source,
        "waitingReason": case["waiting_reason"],
        "openItems": state_json.get("openItems", []),
        "hypotheses": hypotheses,
        # MONEY-FACT-r1：历史版本摘要金额存疑时附核验状态（原文保留）
        **({"amountVerification": summary_proj} if summary_proj else {}),
    }


def _evidence_section(store: StateStore, case_id: str) -> Dict[str, Any]:
    rows = store.query(
        "SELECT * FROM evidence WHERE case_id=? ORDER BY created_at DESC LIMIT 50",
        (case_id,),
    )
    items = []
    for r in rows:
        items.append({
            "id": r["evidence_id"],
            "type": r["type"],
            "sourceType": r["source_type"],
            "sourceTool": r["source_tool"],
            "content": r["content"],
            "dataPeriod": r["data_period"],
            "originalSource": r["original_source"],
            "materialRef": r["material_ref"],
            "collectedBy": r["collected_by"],
            "confidence": r["confidence"],
            "hash": r["hash"],
            "status": r["status"],
            "supersededBy": r["superseded_by"],
            "dispositionReason": r["disposition_reason"],
            "factualVerification": r["factual_verification"],
            "humanAcceptance": r["human_acceptance"],
            "remark": r["remark"],
            "cycleId": r["cycle_id"],
            "createdAt": r["created_at"],
        })
    return {"items": items}


def _anomalies_section(store: StateStore, case_id: str) -> Dict[str, Any]:
    items = []
    for r in store.query(
            "SELECT * FROM anomalies WHERE case_id=?"
            " ORDER BY created_at DESC LIMIT 30", (case_id,)):
        item = {
            "id": r["anomaly_id"],
            "description": r["description"],
            "severity": r["severity"],
            "status": r["status"],
            "evidenceIds": _load_list(r["evidence_ids"]),
            "cycleId": r["cycle_id"],
            "createdAt": r["created_at"],
        }
        proj = _amount_projection(store, case_id, r["description"])
        if proj:
            item["amountVerification"] = proj
        items.append(item)
    return {"items": items}


def _findings_section(store: StateStore, case_id: str) -> Dict[str, Any]:
    items = []
    for r in store.query(
            "SELECT * FROM findings WHERE case_id=?"
            " ORDER BY created_at DESC LIMIT 30", (case_id,)):
        item = {
            "id": r["finding_id"],
            "hypothesisId": r["hypothesis_id"],
            "conclusion": r["conclusion"],
            "evidenceIds": _load_list(r["evidence_ids"]),
            "cycleId": r["cycle_id"],
            "createdAt": r["created_at"],
        }
        proj = _amount_projection(store, case_id, r["conclusion"])
        if proj:
            item["amountVerification"] = proj
        items.append(item)
    return {"items": items}


def _decisions_section(store: StateStore, case_id: str) -> Dict[str, Any]:
    rows = store.query(
        "SELECT * FROM decisions WHERE case_id=? ORDER BY created_at DESC LIMIT 30",
        (case_id,),
    )
    items = []
    for r in rows:
        items.append({
            "id": r["decision_id"],
            "decisionType": r["decision_type"],
            "result": r["result"],
            "rationale": r["rationale"],
            "humanActor": r["human_actor"],
            "basedOnVersion": r["based_on_version"],
            "correctionOf": r["correction_of"],
            "payload": _load_list(r["payload"]),
            "createdAt": r["created_at"],
        })
    return {"items": items}


def _conditions_section(store: StateStore, case_id: str) -> Dict[str, Any]:
    rows = store.query(
        "SELECT * FROM approval_conditions WHERE case_id=?", (case_id,),
    )
    items = []
    for r in rows:
        items.append({
            "conditionId": r["condition_id"],
            "category": r["category"],
            "name": r["name"],
            "field": r["field"],
            "operator": r["operator"],
            "threshold": r["threshold"],
            "status": r["status"],
            "waiverReason": r["waiver_reason"],
            "waivedBy": r["waived_by"],
        })
    return {"items": items}


def _plans_section(store: StateStore, case_id: str) -> Dict[str, Any]:
    rows = store.query(
        "SELECT * FROM investigation_plans WHERE case_id=? ORDER BY created_at DESC LIMIT 20",
        (case_id,),
    )
    items = []
    for r in rows:
        items.append({
            "id": r["plan_id"],
            "title": r["title"],
            "items": _load_list(r["items"]),
            "status": r["status"],
            "cycleId": r["cycle_id"],
            "createdAt": r["created_at"],
        })
    return {"items": items}


def cycle_tool_traces(store: StateStore, case_id: str,
                      cycle_id: str) -> List[Dict[str, Any]]:
    """归集某调查周期的工具轨迹（audit_events tool.trace），排除 chat 任务轨迹。

    周期归属：payload.cycleId 优先，其次 task_id→tasks.cycle_id /
    run_id→runs.investigation_cycle_id（兼容历史轨迹）。
    """
    rows = store.query(
        "SELECT * FROM audit_events WHERE case_id=? AND event_type='tool.trace'"
        " ORDER BY rowid", (case_id,))
    tasks_by_id = {}
    for t in store.query(
            "SELECT task_id, cycle_id, kind FROM tasks WHERE case_id=?",
            (case_id,)):
        tasks_by_id[t["task_id"]] = t
    runs_by_id = {}
    for r in store.query(
            "SELECT run_id, investigation_cycle_id FROM runs WHERE case_id=?",
            (case_id,)):
        runs_by_id[r["run_id"]] = r
    traces: List[Dict[str, Any]] = []
    for r in rows:
        try:
            payload = json.loads(r["payload"] or "{}")
        except Exception:
            payload = {}
        task = tasks_by_id.get(r["task_id"]) if r["task_id"] else None
        run = runs_by_id.get(r["run_id"]) if r["run_id"] else None
        cyc = (payload.get("cycleId")
               or (task["cycle_id"] if task else None)
               or (run["investigation_cycle_id"] if run else None))
        if cyc != cycle_id:
            continue
        if task and task.get("kind") == "chat":
            continue  # chat 任务工具轨迹不进入调查因果与沉淀
        if not payload.get("tool"):
            continue
        traces.append({"tool": payload.get("tool"),
                       "args": payload.get("args") or {},
                       "status": payload.get("status", "ok"),
                       "summary": payload.get("resultSummary", ""),
                       "taskId": r["task_id"], "traceId": r["event_id"],
                       "at": r["created_at"]})
    return traces


def _execution_status(statuses: List[str]) -> Optional[str]:
    """周期执行状态（R51/P2-2）：以关联任务的权威状态计算。

    开放周期只表示"周期未闭合"，不等于任务正在执行；无关联任务时返回
    None，由消费方按周期自身状态（开放/已完成）另行表述。
    """
    if not statuses:
        return None
    for active in ("running", "queued", "paused", "interrupted"):
        if active in statuses:
            return active
    if "failed" in statuses:
        return "failed"
    if all(s == "completed" for s in statuses):
        return "completed"
    if all(s == "cancelled" for s in statuses):
        return "cancelled"
    return statuses[0]


def _cycles_section(store: StateStore, case_id: str) -> Dict[str, Any]:
    """调查周期段（G11/R3 增强）：真实工具轨迹、产出版本风险等级与小结、
    触发事件、显式续接假设（本周期 Finding 引用但创建于其他周期）；
    G11/R4：归集本周期核验假设（audit hypothesis.updated，含继承与本周期
    新增），H1/H2 的来源引用、核验动作、证据与最终状态完整可追溯。
    R50 §6.2：归集本周期 candidate.rejected——执行完成与候选提交完整性
    并列展示，避免"任务 completed"被误解为核验全部成功。"""
    findings = store.query("SELECT * FROM findings WHERE case_id=?", (case_id,))
    hyp_by_id = {}
    for h in store.query(
            "SELECT * FROM hypotheses WHERE case_id=?", (case_id,)):
        hyp_by_id[h["hypothesis_id"]] = h
    events_by_id = {}
    for e in store.query(
            "SELECT * FROM external_events WHERE case_id=?", (case_id,)):
        events_by_id[e["event_id"]] = e
    task_cycle = {}
    for t in store.query(
            "SELECT task_id, cycle_id FROM tasks WHERE case_id=?", (case_id,)):
        task_cycle[t["task_id"]] = t["cycle_id"]
    # R51/P2-2：周期执行状态取关联任务权威状态（开放周期≠任务执行中）
    task_status_by_cycle: Dict[str, List[str]] = {}
    for t in store.query(
            "SELECT cycle_id, status FROM tasks WHERE case_id=?", (case_id,)):
        if t["cycle_id"]:
            task_status_by_cycle.setdefault(t["cycle_id"], []).append(
                t["status"])
    # R50 §6.2：候选拒绝事件按周期归集（payload.cycleId 优先，兼容
    # task_id → tasks.cycle_id；每条含 audit 事件 ID 供页面跳转核对）
    rejections_by_cycle: Dict[str, List[Dict[str, Any]]] = {}
    for r in store.query(
            "SELECT * FROM audit_events WHERE case_id=?"
            " AND event_type='candidate.rejected' ORDER BY rowid DESC",
            (case_id,)):
        try:
            pl = json.loads(r["payload"] or "{}")
        except Exception:
            pl = {}
        cyc_id = pl.get("cycleId") or task_cycle.get(r["task_id"])
        if not cyc_id:
            continue
        rejections_by_cycle.setdefault(cyc_id, []).append({
            "auditEventId": r["event_id"],
            "kind": pl.get("kind"),
            "reason": pl.get("reason") or "",
            "detail": pl.get("detail") or "",
            "summary": pl.get("summary") or pl.get("statement") or "",
            "verdict": pl.get("verdict"),
            "hypothesisId": pl.get("hypothesisId"),
            "rejectedRefs": pl.get("rejectedRefs") or [],
            "at": r["created_at"],
        })
    # audit 归集：本周期内发生过的 hypothesis.updated（payload.cycleId 优先，
    # 兼容旧数据回退 task_id → tasks.cycle_id 关联）
    updated_by_cycle: Dict[str, Dict[str, Dict[str, Any]]] = {}
    for r in store.query(
            "SELECT payload, task_id FROM audit_events"
            " WHERE case_id=? AND event_type='hypothesis.updated'"
            " ORDER BY rowid", (case_id,)):
        try:
            pl = json.loads(r["payload"])
        except Exception:
            logger.debug("解析 hypothesis.updated 审计负载失败，跳过该条",
                         exc_info=True)
            continue
        hid = pl.get("hypothesisId")
        cyc_id = pl.get("cycleId") or task_cycle.get(r["task_id"])
        if not hid or not cyc_id or hid not in hyp_by_id:
            continue
        updated_by_cycle.setdefault(cyc_id, {})[hid] = pl
    items: List[Dict[str, Any]] = []
    for r in store.query(
            "SELECT * FROM investigation_cycles WHERE case_id=?"
            " ORDER BY created_at DESC LIMIT 20", (case_id,)):
        cyc_id = r["cycle_id"]
        tool_traces = cycle_tool_traces(store, case_id, cyc_id)
        version_risk = None
        version_summary = None
        if r["produced_version"]:
            snap = store.get_version(case_id, r["produced_version"])
            if snap:
                version_risk = snap["risk_level"]
                version_summary = (snap.get("state") or {}).get("summary", "")
        # G11/R5：周期来源锚点三级回溯（domain.cycle_trigger_event_id
        # 单一口径：直接锚点 → 周期任务反查事件 → 同周期事件断言证据
        # 匹配；历史数据可沿既有链路回溯，解析不到不伪造）
        trigger = None
        trigger_anchor = None
        anchor_id = cycle_trigger_event_id(store, case_id, cyc_id,
                                           r["trigger_event_id"])
        if anchor_id and anchor_id in events_by_id:
            ev_row = events_by_id[anchor_id]
            trigger = {"eventId": ev_row["event_id"],
                       "eventType": ev_row["type"],
                       "detail": (ev_row["detail"] or "")[:120],
                       "receivedAt": ev_row["received_at"]}
            trigger_anchor = ("cycle_trigger_event_id"
                              if anchor_id == r["trigger_event_id"]
                              else "backfill")
        inherited: List[Dict[str, Any]] = []
        seen: set = set()
        # 来源1：本周期核验动作（audit），含创建于其他周期的继承假设
        for hid, _pl in (updated_by_cycle.get(cyc_id) or {}).items():
            if hid in seen:
                continue
            h = hyp_by_id.get(hid)
            if not h:
                continue
            seen.add(hid)
            inherited.append({
                "id": h["hypothesis_id"], "text": h["statement"],
                "status": h["status"], "originCycleId": h["cycle_id"],
                "verifiedInCycle": h["status"]})
        # 来源2（回退）：本周期 Finding 引用但创建于其他周期
        for fd in findings:
            hid = fd["hypothesis_id"]
            if not hid or fd["cycle_id"] != cyc_id or hid in seen:
                continue
            h = hyp_by_id.get(hid)
            if not h or h["cycle_id"] == cyc_id:
                continue
            seen.add(hid)
            inherited.append({
                "id": h["hypothesis_id"], "text": h["statement"],
                "status": h["status"], "originCycleId": h["cycle_id"],
                "verifiedInCycle": (fd["conclusion"] or "")[:120]})
        # 本周期核验假设明细（G11/R4：验证/证伪段数据源）
        verified_hypotheses: List[Dict[str, Any]] = []
        for hid, pl in (updated_by_cycle.get(cyc_id) or {}).items():
            h = hyp_by_id.get(hid)
            if not h:
                continue
            verified_hypotheses.append({
                "id": h["hypothesis_id"], "text": h["statement"],
                "status": h["status"], "originCycleId": h["cycle_id"],
                "origin": ("本周期新增" if h["cycle_id"] == cyc_id
                           else f"继承自 {h['cycle_id'][:10]}"),
                "supportingIds": _load_list(h["supporting_ids"]),
                "opposingIds": _load_list(h["opposing_ids"]),
                "updatedAt": h["updated_at"],
            })
        # G11/G15/R6：顶层 triggerEventId 返回已解析 ID（与嵌套
        # triggerEvent.eventId 同源一致），历史周期经 backfill 回溯后
        # 顶层不再为 null；anchor 标注权威字段/backfill 来源不变
        cycle_rejections = rejections_by_cycle.get(cyc_id, [])
        cycle_task_statuses = task_status_by_cycle.get(cyc_id, [])
        items.append({
            "id": cyc_id,
            "kind": r["kind"],
            "status": r["status"],
            # R51/P2-2：执行状态按关联任务计算；无任务时 None（页面表述为
            # 周期状态，避免把"周期开放"读成"任务执行中"）
            "executionStatus": _execution_status(cycle_task_statuses),
            "executionTaskCount": len(cycle_task_statuses),
            "triggerEventId": anchor_id,
            "triggerEvent": trigger,
            "triggerAnchor": trigger_anchor,
            "summary": r["summary"] or version_summary or "",
            "producedVersion": r["produced_version"],
            "versionRiskLevel": version_risk,
            "versionSummary": version_summary,
            "toolTraces": tool_traces,
            "toolCount": len(tool_traces),
            "inheritedHypotheses": inherited,
            "verifiedHypotheses": verified_hypotheses,
            # R50 §6.2 / R66 §6.2：执行状态与候选提交完整性分列。
            # submissionComplete 仅表示"本周期未记录任何候选拒绝事件"
            # （含证据引用剔除、工具提交的金额/申报口径拒绝与最终 JSON
            # 收口拒绝），不表示候选语义正确或全部候选均已受理；正文
            # 清洗留痕不属候选提交，不计入本汇总。
            "candidateRejections": cycle_rejections[:20],
            "candidateRejectedCount": len(cycle_rejections),
            "submissionComplete": len(cycle_rejections) == 0,
            "createdAt": r["created_at"],
            "finishedAt": r["finished_at"],
        })
    return {"items": items}


def _cycles_section_old(store: StateStore, case_id: str) -> Dict[str, Any]:
    rows = store.query(
        "SELECT * FROM investigation_cycles WHERE case_id=? ORDER BY created_at DESC LIMIT 20",
        (case_id,),
    )
    items = []
    for r in rows:
        items.append({
            "id": r["cycle_id"],
            "kind": r["kind"],
            "status": r["status"],
            "triggerEventId": r["trigger_event_id"],
            "summary": r["summary"],
            "producedVersion": r["produced_version"],
            "createdAt": r["created_at"],
            "finishedAt": r["finished_at"],
        })
    return {"items": items}


def case_state(store: StateStore, case_id: str) -> Optional[Dict[str, Any]]:
    """G03 标准结构：外层 {snapshot, versions, recentEvents}。"""
    case = store.get_case(case_id)
    if not case:
        return None

    snapshot = {
        "case": _case_section(store, case),
        "risk": _risk_section(store, case),
        "evidence": _evidence_section(store, case_id),
        "anomalies": _anomalies_section(store, case_id),
        "findings": _findings_section(store, case_id),
        "decisions": _decisions_section(store, case_id),
        "approvalConditions": _conditions_section(store, case_id),
        "investigationPlans": _plans_section(store, case_id),
        "investigationCycles": _cycles_section(store, case_id),
    }
    versions = [
        {"version": v["version"], "reason": v["reason"],
         "riskLevel": v["risk_level"], "createdAt": v["created_at"]}
        for v in store.list_versions(case_id)
    ]
    return {
        "snapshot": snapshot,
        "versions": versions,
        "recentEvents": case_timeline(store, case_id),
        "generatedAt": now_iso(),
    }
