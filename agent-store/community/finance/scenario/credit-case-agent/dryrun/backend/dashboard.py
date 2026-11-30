# -*- coding: utf-8 -*-
"""阶段E：驾驶舱六类异常表 + 关联图谱 + 组合风险 + Playbook + 演示评测。

聚合值全部来自 SQLite 权威状态实时计算，不维护独立统计。

- 关联图谱/传染扫描/组合扫描（REQ-0020 / REQ-0035，G12）：虚构演示实体关系常量
  + 高风险案件共享实体一跳传染落箱（幂等，待核实线索）+ 行业/区域/产品三维聚合
  （守恒 + ≥2 案且 60%/35% 阈值）+ 同业扩散提醒。
- Playbook 沉淀（REQ-0019，G13）：只沉淀指定调查周期的对象，排除 chat 任务轨迹。
- 演示评测（REQ-0036，G15）：五组断言（含语义支持）逐项明细 + 六类负例检测器 + 独立临时库负例
  夹具自检 + 真实计时（无则 null/未验证）+ 报告身份（app/seed/golden）信任判定。
"""
from __future__ import annotations

import json
import logging
import shutil
import tempfile
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from state_store import StateStore, now_iso, new_id
from domain import (cycle_trigger_event_id, extract_amount_yuan,
                    extract_case_no, extract_filing_date,
                    litigation_identity_match, lawsuit_origin_cycle_ids,
                    monitoring_due_date)
from case_state import cycle_tool_traces as _cycle_tool_traces
from demo_identity import entity_name

logger = logging.getLogger(__name__)

# ---------------------------------------------------------------- 通用小工具


def _load_json_list(raw: Any) -> List[Any]:
    """安全解析 JSON 数组字段（坏值/空值返回 []）。"""
    try:
        v = json.loads(raw or "[]")
    except Exception:
        return []
    return v if isinstance(v, list) else []


def _parse_ts(value: Any) -> Optional[datetime]:
    """解析 ISO 时间戳（无时区按 UTC），失败返回 None。"""
    if not value:
        return None
    try:
        dt = datetime.fromisoformat(str(value))
    except ValueError:
        return None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt


# ---------------------------------------------------------------- 驾驶舱（六类异常表）

# G16/R4：dueSoon 窗口（产品决策记录于 FEAT-20261020-02 spec §6）
DUE_SOON_WINDOW_DAYS = 30


def _case_out(store: StateStore, c: Dict[str, Any]) -> Dict[str, Any]:
    return {"caseId": c["case_id"], "borrower": c["borrower"],
            "stage": c["stage"], "riskLevel": c["current_risk_level"],
            "version": c["current_version"], "amount": c["amount"]}


def dashboard(store: StateStore) -> Dict[str, Any]:
    """六类异常表：highRiskChanges / investigations / pendingHypotheses /
    pendingHumanEvents / dueSoon / gateBlockedCases。

    G16/R3：每条带稳定 itemKey 与已登记处置（disposition），刷新可恢复；
    dueSoon 区分"计划周期"（deadline 原文）与"本期到期日"（dueDate）。
    """
    cases = store.list_cases()
    # 处置闭环回读（G16/R3）：itemKey → 最新处置记录
    disp_by_key = {}
    for r in store.query("SELECT * FROM dashboard_dispositions"):
        disp_by_key[r["item_key"]] = r

    def _disp(item_key: str) -> Optional[Dict[str, Any]]:
        d = disp_by_key.get(item_key)
        if not d:
            return None
        return {"status": d["status"], "owner": d["owner"], "dueAt": d["due_at"],
                "closeReason": d["close_reason"], "operator": d["operator"],
                "updatedAt": d["updated_at"]}

    def _with_key(item: Dict[str, Any], key: str) -> Dict[str, Any]:
        item["itemKey"] = key
        d = _disp(key)
        if d:
            item["disposition"] = d
        return item

    # 1) 高风险 / 显著跳变：当前 high，或最新版本较上一版等级上升
    high_risk_changes = []
    for c in cases:
        if c["current_risk_level"] == "high":
            high_risk_changes.append(_with_key({
                **_case_out(store, c),
                "reason": f"当前风险高（V{c['current_version']}）",
            }, f"risk:{c['case_id']}"))
        elif c["current_version"] >= 2:
            versions = store.list_versions(c["case_id"])
            if len(versions) >= 2:
                prev, curr = versions[-2]["risk_level"], versions[-1]["risk_level"]
                order = {"low": 0, "medium": 1, "high": 2, "unknown": 0}
                if order.get(curr, 0) > order.get(prev, 0):
                    high_risk_changes.append(_with_key({
                        **_case_out(store, c),
                        "reason": f"等级跳变 {prev} → {curr}（V{c['current_version']}）",
                    }, f"risk:{c['case_id']}"))

    # 2) 进行中 / 失败调查
    investigations = []
    for t in store.query(
            "SELECT * FROM tasks WHERE status IN ('queued','running','paused','failed')"
            " ORDER BY created_at DESC LIMIT 50"):
        c = store.get_case(t["case_id"])
        investigations.append(_with_key({
            "taskId": t["task_id"], "caseId": t["case_id"],
            "borrower": c["borrower"] if c else t["case_id"],
            "kind": t["kind"], "status": t["status"],
            "currentStep": t["current_step"], "error": t["error"],
            "createdAt": t["created_at"],
        }, f"task:{t['task_id']}"))

    # 3) 待验证假设
    pending_hypotheses = []
    for h in store.query(
            "SELECT * FROM hypotheses WHERE status='pending' ORDER BY created_at DESC LIMIT 50"):
        c = store.get_case(h["case_id"])
        pending_hypotheses.append(_with_key({
            "hypothesisId": h["hypothesis_id"], "caseId": h["case_id"],
            "borrower": c["borrower"] if c else h["case_id"],
            "statement": h["statement"], "createdAt": h["created_at"],
        }, f"hyp:{h['hypothesis_id']}"))

    # 4) 待人工确认事件（收件箱 pending）
    pending_human_events = []
    for i in store.query(
            "SELECT * FROM inbox_items WHERE status='pending' ORDER BY created_at DESC LIMIT 50"):
        c = store.get_case(i["case_id"])
        pending_human_events.append(_with_key({
            "itemId": i["item_id"], "caseId": i["case_id"],
            "borrower": c["borrower"] if c else i["case_id"],
            "type": i["type"], "priority": i["priority"],
            "title": i["title"], "slaHours": i["sla_hours"],
            "createdAt": i["created_at"],
        }, f"inbox:{i['item_id']}"))

    # 5) 即将逾期（G16/R4 分层）：dueSoon=已逾期∪未来 30 天窗口内；
    # 窗口外计划/行动进 upcomingPlans（含 dueDate），不占用处置注意力。
    # deadline=计划周期（原文），dueDate=本期实际到期日，isOverdue 可核查
    due_soon = []
    upcoming_plans = []
    today_str = date.today().isoformat()
    window_end = (date.today() + timedelta(days=DUE_SOON_WINDOW_DAYS)).isoformat()

    def _due_bucket(due_date: Optional[str]) -> str:
        """分层：overdue（已逾期）/ upcoming（窗口内）/ future（窗口外）/ unknown。"""
        if not due_date:
            return "unknown"
        if due_date < today_str:
            return "overdue"
        if due_date <= window_end:
            return "upcoming"
        return "future"

    def _add_due_item(item: Dict[str, Any], due_date: Optional[str]) -> None:
        item["window"] = _due_bucket(due_date)
        if item["window"] == "future":
            upcoming_plans.append(item)
        else:
            due_soon.append(item)

    for p in store.query(
            "SELECT * FROM post_loan_plans WHERE status != 'done' AND deadline IS NOT NULL"):
        c = store.get_case(p["case_id"])
        due_date = monitoring_due_date(p["deadline"])
        _add_due_item(_with_key({
            "caseId": p["case_id"], "borrower": c["borrower"] if c else p["case_id"],
            "subject": p["subject"], "deadline": p["deadline"],
            "dueDate": due_date,
            "isOverdue": bool(due_date and due_date < today_str),
            "owner": p["owner"], "type": "plan",
        }, f"due:plan:{p['plan_item_id']}"), due_date)
    for a in store.query(
            "SELECT * FROM post_loan_actions WHERE status != 'done' AND due_at IS NOT NULL"):
        c = store.get_case(a["case_id"])
        _add_due_item(_with_key({
            "caseId": a["case_id"], "borrower": c["borrower"] if c else a["case_id"],
            "subject": a["title"], "deadline": a["due_at"],
            "dueDate": a["due_at"][:10] if a["due_at"] else None,
            "isOverdue": bool(a["due_at"] and a["due_at"][:10] < today_str),
            "owner": a["owner"] or a["assignee"] or "—", "type": "action",
        }, f"due:action:{a['action_id']}"),
            a["due_at"][:10] if a["due_at"] else None)

    # 6) 合同门禁阻断
    gate_blocked_cases = []
    from approval import disbursement_gate
    for c in cases:
        if c["stage"] in ("approved", "contract_signed", "disbursing", "pre_approval"):
            blocked = store.query_one(
                "SELECT * FROM disbursements WHERE case_id=? AND status='blocked'"
                " ORDER BY created_at DESC", (c["case_id"],))
            if blocked:
                gate_blocked_cases.append(_with_key({
                    **_case_out(store, c),
                    "reasons": json.loads(blocked["blocked_reasons"] or "[]"),
                    "blockedAt": blocked["created_at"],
                }, f"gate:{c['case_id']}"))

    return {
        "highRiskChanges": high_risk_changes,
        "investigations": investigations,
        "pendingHypotheses": pending_hypotheses,
        "pendingHumanEvents": pending_human_events,
        "dueSoon": due_soon,
        "upcomingPlans": upcoming_plans,
        "dueSoonWindowDays": DUE_SOON_WINDOW_DAYS,
        "asOfDate": today_str,
        "dueSoonNote": (f"dueSoon=已逾期 ∪ 未来 {DUE_SOON_WINDOW_DAYS} 天内到期"
                        f"（截至 {today_str}）；窗口外计划列于 upcomingPlans"),
        "gateBlockedCases": gate_blocked_cases,
        "generatedAt": now_iso(),
    }


VALID_DISPOSITION_STATUS = ("open", "in_progress", "closed")


def dashboard_disposition(store: StateStore, item_key: str, category: str,
                          status: str, owner: str, title: str,
                          due_at: Optional[str] = None,
                          close_reason: str = "", case_id: str = "",
                          operator: str = "信贷管理岗") -> Dict[str, Any]:
    """驾驶舱处置闭环（G16/R3）：按稳定 itemKey upsert 处置记录。

    记录负责人、实际截止（due_at）、状态（open/in_progress/closed）、
    关闭理由与操作者，全量审计；关闭是管理动作，不等于证据核实
    或授信批准（审计 note 声明）。
    """
    if not (item_key or "").strip():
        raise ValueError("itemKey required")
    if status not in VALID_DISPOSITION_STATUS:
        raise ValueError("status must be open|in_progress|closed")
    if status == "closed" and not (close_reason or "").strip():
        raise ValueError("closeReason required when status=closed")
    existing = store.query_one(
        "SELECT * FROM dashboard_dispositions WHERE item_key=?", (item_key,))
    fields = {"category": category, "title": title, "status": status,
              "owner": owner, "due_at": due_at,
              "close_reason": close_reason or None, "operator": operator,
              "updated_at": now_iso()}
    if existing:
        store.update_row("dashboard_dispositions", "item_key", item_key, **fields)
    else:
        store.insert("dashboard_dispositions", {
            "item_key": item_key, "case_id": case_id or "", **fields})
    store.audit(case_id or None, "dashboard.disposition_updated", payload={
        "itemKey": item_key, "category": category, "status": status,
        "owner": owner, "dueAt": due_at, "closeReason": close_reason,
        "operator": operator,
        "note": "管理处置登记：关闭不等于证据核实或授信批准"})
    return {"itemKey": item_key, "status": status, "owner": owner,
            "dueAt": due_at, "closeReason": close_reason or None}


# ---------------------------------------------------------------- 关联图谱（REQ-0020 / G12）

# 虚构演示数据（REQ-0020）：仅用于图谱/传染扫描演示，非真实工商数据。
# 代码只持有 entityId；展示名称来自演示主数据目录（部署时由数据库主数据替换）。
GRAPH_ENTITIES = [
    {"entityId": "ent-hongyuan", "name": entity_name("ent-hongyuan"), "type": "borrower",
     "caseId": "CS-2026-001", "caseIds": ["CS-2026-001"]},
    {"entityId": "ent-hongyuan-holding", "name": entity_name("ent-hongyuan-holding"),
     "type": "shareholder",
     "caseId": "CS-2026-001", "caseIds": ["CS-2026-001", "CS-2026-003"],
     "note": (f"共享实体：同时入股{entity_name('ent-hongyuan')}"
              f"与{entity_name('ent-hengxin')}（虚构演示数据）")},
    {"entityId": "ent-zhang", "name": entity_name("ent-zhang"), "type": "controller",
     "caseId": "CS-2026-001", "caseIds": ["CS-2026-001"]},
    {"entityId": "ent-hengxin", "name": entity_name("ent-hengxin"), "type": "borrower",
     "caseId": "CS-2026-003", "caseIds": ["CS-2026-003"]},
    {"entityId": "ent-yunqi", "name": entity_name("ent-yunqi"), "type": "borrower",
     "caseId": "CS-2026-002", "caseIds": ["CS-2026-002"]},
    {"entityId": "ent-yunqi-holding", "name": entity_name("ent-yunqi-holding"),
     "type": "shareholder",
     "caseId": "CS-2026-002", "caseIds": ["CS-2026-002"]},
    {"entityId": "ent-li", "name": entity_name("ent-li"), "type": "controller",
     "caseId": "CS-2026-002", "caseIds": ["CS-2026-002"]},
]

_RELATION_LABELS = {
    "shareholder": "持股", "actual_controller": "实际控制", "guarantee": "担保",
    "mutual_guarantee": "互保", "counterparty": "交易对手",
}

# 实体关系（虚构演示数据）：每条带 relation 类型、涉及案件、来源说明
GRAPH_LINKS = [
    {"source": "ent-hongyuan-holding", "target": "ent-hongyuan", "relation": "shareholder",
     "ratio": 0.82, "cases": ["CS-2026-001"], "sourceNote": "工商登记（虚构演示数据）"},
    {"source": "ent-zhang", "target": "ent-hongyuan-holding", "relation": "actual_controller",
     "cases": ["CS-2026-001"], "sourceNote": "尽调核实（虚构演示数据）"},
    {"source": "ent-hongyuan-holding", "target": "ent-hengxin", "relation": "shareholder",
     "ratio": 0.32, "cases": ["CS-2026-003"], "sourceNote": "工商登记（虚构演示数据）",
     "note": (f"{entity_name('ent-hongyuan-holding')}同时入股"
              f"{entity_name('ent-hengxin')}，构成 001/003 共享实体")},
    {"source": "ent-hongyuan", "target": "ent-hengxin", "relation": "mutual_guarantee",
     "amount": 12_000_000, "cases": ["CS-2026-001", "CS-2026-003"],
     "sourceNote": "征信报告（虚构演示数据）", "note": "1,200 万元互保闭环（001↔003）"},
    {"source": "ent-hengxin", "target": "ent-hongyuan", "relation": "mutual_guarantee",
     "amount": 12_000_000, "cases": ["CS-2026-003", "CS-2026-001"],
     "sourceNote": "征信报告（虚构演示数据）", "note": "1,200 万元互保闭环（001↔003）"},
    {"source": "ent-hengxin", "target": "ent-hongyuan", "relation": "counterparty",
     "ratio": 0.31, "cases": ["CS-2026-003", "CS-2026-001"],
     "sourceNote": "账户流水（虚构演示数据）",
     "note": f"{entity_name('ent-hengxin')}向{entity_name('ent-hongyuan')}销售占其采购 31%"},
    {"source": "ent-yunqi-holding", "target": "ent-yunqi", "relation": "shareholder",
     "ratio": 0.76, "cases": ["CS-2026-002"], "sourceNote": "工商登记（虚构演示数据）"},
    {"source": "ent-li", "target": "ent-yunqi-holding", "relation": "actual_controller",
     "cases": ["CS-2026-002"], "sourceNote": "尽调核实（虚构演示数据）"},
    {"source": "ent-li", "target": "ent-yunqi", "relation": "guarantee",
     "amount": 5_000_000, "cases": ["CS-2026-002"], "sourceNote": "担保合同（虚构演示数据）",
     "note": "实际控制人个人连带责任保证"},
    {"source": "ent-yunqi", "target": "ent-hongyuan", "relation": "counterparty",
     "ratio": 0.12, "cases": ["CS-2026-002", "CS-2026-001"],
     "sourceNote": "账户流水（虚构演示数据）",
     "note": (f"弱关系：{entity_name('ent-yunqi')}与"
              f"{entity_name('ent-hongyuan')}的交易对手关系")},
]

GRAPH_CLUSTERS = [
    {"clusterId": "cluster-hongyuan",
     "entities": ["ent-hongyuan", "ent-hongyuan-holding", "ent-zhang", "ent-hengxin"],
     "caseIds": ["CS-2026-001", "CS-2026-003"],
     "note": (f"宏远-恒信关联簇：共享股东{entity_name('ent-hongyuan-holding')}"
              f" + 互保 1,200 万 + 交易依赖，风险联动（虚构演示数据）")},
    {"clusterId": "cluster-yunqi",
     "entities": ["ent-yunqi", "ent-yunqi-holding", "ent-li"],
     "caseIds": ["CS-2026-002"],
     "note": (f"{entity_name('ent-yunqi')}独立股权/控制人对照簇：与"
              f"{entity_name('ent-hongyuan')}仅存在交易对手弱关系（虚构演示数据）")},
]


def _graph_clusters(store: StateStore) -> List[Dict[str, Any]]:
    """簇展示（敞口按当前库内案件实时汇总）。"""
    by_id = {c["case_id"]: c for c in store.list_cases()}
    out = []
    for cl in GRAPH_CLUSTERS:
        rows = [by_id[cid] for cid in cl["caseIds"] if cid in by_id]
        high = sum(1 for c in rows if c["current_risk_level"] == "high")
        out.append({
            "clusterId": cl["clusterId"], "entities": cl["entities"],
            "caseIds": [c["case_id"] for c in rows],
            "exposure": sum(c["amount"] or 0 for c in rows),
            "note": cl["note"],
            "highRiskCount": high,
            "contagionRisk": ("high" if high >= 1 and len(rows) > 1
                              else ("medium" if high >= 1 else "low")),
        })
    return out


def graph(store: StateStore) -> Dict[str, Any]:
    """图谱（REQ-0020）：cases + entities + links（关系带类型/案件/来源）。"""
    cases = store.list_cases()
    case_nodes = [
        {"entityId": f"case-{c['case_id']}", "name": c["case_id"], "type": "case",
         "caseId": c["case_id"], "borrower": c["borrower"],
         "industry": c["industry"], "region": c["region"], "product": c["product"],
         "riskLevel": c["current_risk_level"], "stage": c["stage"],
         "amount": c["amount"], "version": c["current_version"]}
        for c in cases
    ]
    ent_by_id = {e["entityId"]: e for e in GRAPH_ENTITIES}
    links = []
    for i, link in enumerate(GRAPH_LINKS):
        entry = {
            "linkId": f"lnk-{i + 1:02d}",
            "source": link["source"], "target": link["target"],
            "sourceName": ent_by_id[link["source"]]["name"],
            "targetName": ent_by_id[link["target"]]["name"],
            "relation": link["relation"],
            "relationLabel": _RELATION_LABELS.get(link["relation"], link["relation"]),
            "cases": list(link["cases"]),
            "sourceNote": link["sourceNote"],
        }
        if "ratio" in link:
            entry["ratio"] = link["ratio"]
        if "amount" in link:
            entry["amount"] = link["amount"]
        if link.get("note"):
            entry["note"] = link["note"]
        links.append(entry)
    # 兼容旧展示格式（relations：实体关系 + 案件→借款人档案关系）
    relations = []
    for link in GRAPH_LINKS:
        r = {"from": link["source"], "to": link["target"],
             "type": _RELATION_LABELS.get(link["relation"], link["relation"]),
             "source": link["sourceNote"],
             "caseId": link["cases"][0] if link["cases"] else None,
             "cases": list(link["cases"])}
        if "ratio" in link:
            r["ratio"] = link["ratio"]
        if "amount" in link:
            r["amount"] = link["amount"]
        if link.get("note"):
            r["note"] = link["note"]
        relations.append(r)
    for e in GRAPH_ENTITIES:
        if e["type"] == "borrower":
            relations.append({"from": f"case-{e['caseId']}", "to": e["entityId"],
                              "type": "借款人", "source": "案件档案", "caseId": e["caseId"]})
    return {
        "cases": [{"caseId": c["case_id"], "borrower": c["borrower"],
                   "industry": c["industry"], "region": c["region"], "product": c["product"],
                   "amount": c["amount"], "riskLevel": c["current_risk_level"],
                   "stage": c["stage"], "version": c["current_version"],
                   "owner": c["owner"]} for c in cases],
        "entities": GRAPH_ENTITIES + case_nodes,
        "links": links,
        "relations": relations,
        "clusters": _graph_clusters(store),
        "note": "实体与关系为虚构演示数据（REQ-0020）；关系均带来源与所属案件",
        "generatedAt": now_iso(),
    }


# ---------------------------------------------------------------- 传染扫描（REQ-0035 / G12）

# 收件箱“未关闭”判定：以下状态视为已关闭，其余（含 pending）视为仍存在提醒
_CLOSED_INBOX_STATUSES = ("verified", "dismissed", "noted", "closed", "done", "cancelled")


def _unclosed_alert(store: StateStore, case_id: str, item_type: str,
                    reference_id: str) -> Optional[Dict[str, Any]]:
    """查找目标案件仍未关闭的同源同类型提醒（幂等依据）。"""
    ph = ",".join("?" for _ in _CLOSED_INBOX_STATUSES)
    return store.query_one(
        f"SELECT * FROM inbox_items WHERE case_id=? AND type=? AND reference_id=?"
        f" AND status NOT IN ({ph}) ORDER BY created_at DESC LIMIT 1",
        (case_id, item_type, reference_id, *_CLOSED_INBOX_STATUSES))


def _case_associations() -> Dict[str, Dict[str, Dict[str, Any]]]:
    """从演示图谱推导案件一跳关联。

    返回 {caseId: {otherCaseId: {"entities": set, "relations": set}}}；
    relations 含 shared_entity（共享实体）与实体关系类型（shareholder/
    actual_controller/guarantee/mutual_guarantee/counterparty）。
    """
    assoc: Dict[str, Dict[str, Dict[str, Any]]] = {}

    def _add(a: str, b: str, entity: str, relation: str):
        pair = assoc.setdefault(a, {}).setdefault(b, {"entities": set(), "relations": set()})
        pair["entities"].add(entity)
        pair["relations"].add(relation)

    for e in GRAPH_ENTITIES:  # 共享实体：同一实体出现在多个案件
        cids = e.get("caseIds") or ([e["caseId"]] if e.get("caseId") else [])
        for a in cids:
            for b in cids:
                if a != b:
                    _add(a, b, e["name"], "shared_entity")
    ent_by_id = {e["entityId"]: e for e in GRAPH_ENTITIES}
    for link in GRAPH_LINKS:  # 实体关系：link 覆盖的案件互为一跳
        cases = set(link["cases"])
        for ent_id in (link["source"], link["target"]):
            ent = ent_by_id.get(ent_id)
            if ent:
                cases.update(ent.get("caseIds") or [])
        for a in cases:
            for b in cases:
                if a != b:
                    _add(a, b, ent_by_id[link["target"]]["name"], link["relation"])
    return assoc


def contagion_scan(store: StateStore) -> Dict[str, Any]:
    """风险传染扫描（REQ-0035）：高风险案件为源，扫描共享实体一跳关联案件并落箱。

    - 幂等：同源同类型且目标收件箱仍存在未关闭提醒时不重复落箱；
    - 关联告警是待核实线索，detail 明确标注，不冒充已核实事实；
    - 交易对手（counterparty）为弱关系，不触发传染提醒，仅列入未触发；
    - 审计：目标案件写 contagion.scanned，另留全局 graph.contagion_scanned 汇总。
    """
    cases = {c["case_id"]: c for c in store.list_cases()}
    assoc = _case_associations()
    triggered: List[Dict[str, Any]] = []
    not_triggered: List[Dict[str, Any]] = []
    newly_added = existing = 0
    high_ids = sorted(cid for cid, c in cases.items() if c["current_risk_level"] == "high")

    for src_id in high_ids:
        src = cases[src_id]
        pairs = assoc.get(src_id, {})
        if not pairs:
            not_triggered.append({"sourceCaseId": src_id, "targetCaseId": None,
                                  "reason": "无共享实体的一跳关联案件"})
        for tgt_id in sorted(pairs):
            if tgt_id == src_id or tgt_id not in cases:
                continue
            relations = pairs[tgt_id]["relations"]
            if relations <= {"counterparty"}:
                not_triggered.append({
                    "sourceCaseId": src_id, "targetCaseId": tgt_id,
                    "reason": "仅交易对手弱关系，不触发传染提醒",
                    "relations": sorted(relations)})
                continue
            entity_names = sorted(pairs[tgt_id]["entities"])
            rel_labels = sorted(_RELATION_LABELS.get(r, r) for r in relations)
            prior = _unclosed_alert(store, tgt_id, "contagion_alert", src_id)
            if prior:
                existing += 1
                status, item_id = "existing", prior["item_id"]
            else:
                item_id = new_id("inb")
                store.insert("inbox_items", {
                    "item_id": item_id, "case_id": tgt_id, "type": "contagion_alert",
                    "priority": "high",
                    "title": f"关联传染预警：源案件 {src_id}（{src['borrower']}）风险高",
                    "detail": (f"【待核实线索，非已核实事实】源案件 {src_id}（{src['borrower']}）"
                               f"当前风险等级为高；本案经共享实体/关系（{'、'.join(entity_names)}；"
                               f"关系类型：{'、'.join(rel_labels)}）与其一跳关联，存在集团传染风险。"
                               f"请核实关联敞口与本案受影响程度。"),
                    "status": "pending", "reference_id": src_id, "sla_hours": 24,
                    "verification_result": None, "verified_by": None, "verified_at": None,
                    "created_at": now_iso()})
                newly_added += 1
                status = "added"
            store.audit(tgt_id, "contagion.scanned", payload={
                "sourceCaseId": src_id, "targetCaseId": tgt_id,
                "sharedEntities": entity_names, "relations": sorted(relations),
                "itemId": item_id, "status": status, "operator": "关联传染扫描"})
            triggered.append({
                "sourceCaseId": src_id, "targetCaseId": tgt_id,
                "sharedEntities": entity_names, "relations": sorted(relations),
                "status": status, "itemId": item_id})
    if not high_ids:
        not_triggered.append({"sourceCaseId": None, "targetCaseId": None,
                              "reason": "当前无高风险案件，未触发关联传染扫描"})

    store.audit(None, "graph.contagion_scanned", payload={
        "newlyAdded": newly_added, "existing": existing,
        "triggered": len(triggered), "notTriggered": len(not_triggered),
        "operator": "关联传染扫描"})
    return {
        "triggered": triggered,
        "newlyAdded": newly_added,
        "existing": existing,
        "notTriggered": not_triggered,
        "clusters": _graph_clusters(store),  # 兼容既有簇展示
        "note": "关联传染告警为待核实线索（REQ-0035）",
        "scannedAt": now_iso(),
    }


# ---------------------------------------------------------------- 组合风险（REQ-0035 / G12）

CONCENTRATION_THRESHOLDS = {"high": 0.60, "medium": 0.35, "minCases": 2}


def _industry_category(raw: Optional[str]) -> str:
    """行业大类：取“-”前的大类；缺失归“未知”。"""
    v = (raw or "").strip()
    if not v:
        return "未知"
    return v.split("-", 1)[0].strip() or "未知"


def _region_city(raw: Optional[str]) -> str:
    """区域：取“-”后的城市（无分隔符则原值）；缺失归“未知”。"""
    v = (raw or "").strip()
    if not v:
        return "未知"
    if "-" in v:
        return v.split("-", 1)[1].strip() or "未知"
    return v


def _product_group(raw: Optional[str]) -> str:
    """产品：“流动资金贷款（续贷）”归入“流动资金贷款”；缺失归“未知”。"""
    v = (raw or "").strip()
    if not v:
        return "未知"
    if v.endswith("（续贷）"):
        return v[: -len("（续贷）")]
    return v


def _concentration(case_count: int, ratio: float) -> Tuple[str, Optional[str]]:
    """REQ-0035 原演示阈值：≥2 案且占比≥60% 高；≥35% 且 <60% 中；单案不触发。"""
    if case_count < CONCENTRATION_THRESHOLDS["minCases"]:
        return "low", ("单案不触发" if ratio >= CONCENTRATION_THRESHOLDS["medium"] else None)
    if ratio >= CONCENTRATION_THRESHOLDS["high"]:
        return "high", None
    if ratio >= CONCENTRATION_THRESHOLDS["medium"]:
        return "medium", None
    return "low", None


def portfolio(store: StateStore) -> Dict[str, Any]:
    """组合风险：行业大类/区域/产品三维聚合（守恒 + 集中度阈值，实时计算）。"""
    cases = store.list_cases()
    total = sum(c["amount"] or 0 for c in cases)
    dimensions = (
        ("industries", "行业", _industry_category, "industry"),
        ("regions", "区域", _region_city, "region"),
        ("products", "产品", _product_group, "product"),
    )
    alerts: List[Dict[str, Any]] = []
    grouped: Dict[str, List[Dict[str, Any]]] = {}
    for key, label, norm, field in dimensions:
        groups: Dict[str, List[Dict[str, Any]]] = {}
        for c in cases:
            groups.setdefault(norm(c[field]), []).append(c)
        rows = []
        for name, cs in groups.items():
            amount = sum(x["amount"] or 0 for x in cs)
            ratio = (amount / total) if total else 0.0
            level, note = _concentration(len(cs), ratio)
            row = {
                "name": name, "caseCount": len(cs),
                "amount": round(amount / 10000.0, 2),  # 万元
                "amountYuan": amount,
                "ratio": round(ratio, 4),
                "level": level,
                "highRiskCount": sum(1 for x in cs if x["current_risk_level"] == "high"),
                "caseIds": [x["case_id"] for x in cs],
            }
            if note:
                row["note"] = note
            rows.append(row)
            if level in ("high", "medium"):
                alerts.append({
                    "dimension": label, "name": name, "caseCount": len(cs),
                    "amount": round(amount / 10000.0, 2), "ratio": round(ratio, 4),
                    "level": level,
                    "message": (f"{label}「{name}」{len(cs)} 案敞口 {amount / 10000.0:,.2f} 万元、"
                                f"占比 {ratio:.1%}，触发集中度"
                                f"{'高' if level == 'high' else '中'}阈值（≥2 案且 ≥60%/35%）"),
                })
        grouped[key] = sorted(rows, key=lambda r: -r["amountYuan"])

    high_amount = sum(c["amount"] or 0 for c in cases if c["current_risk_level"] == "high")
    return {
        "totalCases": len(cases),
        "totalAmount": round(total / 10000.0, 2),  # 万元（守恒校验基准）
        "caseCount": len(cases),
        "totalExposure": total,
        "highRiskExposure": high_amount,
        "highRiskRatio": round(high_amount / total, 4) if total else 0,
        "industries": grouped["industries"],
        "regions": grouped["regions"],
        "products": grouped["products"],
        "concentrationAlerts": alerts,
        "thresholds": {"high": "≥2 案且金额占比 ≥60%", "medium": "≥2 案且 35%≤占比<60%",
                       "singleCase": "单案即使占比高也不触发"},
        "generatedAt": now_iso(),
    }


def portfolio_scan(store: StateStore) -> Dict[str, Any]:
    """组合扫描（REQ-0035）：高风险案件向同行业其他案件生成同业扩散提醒（幂等落箱）。"""
    p = portfolio(store)
    cases = {c["case_id"]: c for c in store.list_cases()}
    by_industry: Dict[str, List[str]] = {}
    for c in cases.values():
        by_industry.setdefault(_industry_category(c["industry"]), []).append(c["case_id"])
    triggered: List[Dict[str, Any]] = []
    not_triggered: List[Dict[str, Any]] = []
    newly_added = existing = 0
    high_ids = sorted(cid for cid, c in cases.items() if c["current_risk_level"] == "high")

    for src_id in high_ids:
        src = cases[src_id]
        ind = _industry_category(src["industry"])
        others = sorted(cid for cid in by_industry.get(ind, []) if cid != src_id)
        if not others:
            not_triggered.append({"sourceCaseId": src_id, "targetCaseId": None,
                                  "reason": f"行业「{ind}」无其他案件，未触发同业扩散"})
            continue
        for tgt_id in others:
            prior = _unclosed_alert(store, tgt_id, "industry_alert", src_id)
            if prior:
                existing += 1
                status, item_id = "existing", prior["item_id"]
            else:
                item_id = new_id("inb")
                store.insert("inbox_items", {
                    "item_id": item_id, "case_id": tgt_id, "type": "industry_alert",
                    "priority": "high",
                    "title": f"同业扩散提醒：源案件 {src_id}（{src['borrower']}）风险高",
                    "detail": (f"【待核实线索，非已核实事实】源案件 {src_id}（{src['borrower']}）"
                               f"与本案同属行业「{ind}」，其当前风险等级为高，"
                               f"请关注同业风险扩散对本案的影响并核实。"),
                    "status": "pending", "reference_id": src_id, "sla_hours": 24,
                    "verification_result": None, "verified_by": None, "verified_at": None,
                    "created_at": now_iso()})
                newly_added += 1
                status = "added"
            store.audit(tgt_id, "portfolio.industry_scanned", payload={
                "sourceCaseId": src_id, "targetCaseId": tgt_id, "industry": ind,
                "itemId": item_id, "status": status, "operator": "组合同业扩散扫描"})
            triggered.append({"sourceCaseId": src_id, "targetCaseId": tgt_id,
                              "industry": ind, "status": status, "itemId": item_id})
    if not high_ids:
        not_triggered.append({"sourceCaseId": None, "targetCaseId": None,
                              "reason": "当前无高风险案件，未触发同业扩散扫描"})

    store.audit(None, "portfolio.scanned", payload={
        "totalExposure": p["totalExposure"], "alerts": len(p["concentrationAlerts"]),
        "newlyAdded": newly_added, "existing": existing,
        "operator": "组合同业扩散扫描"})
    return {**p, "triggered": triggered, "newlyAdded": newly_added,
            "existing": existing, "notTriggered": not_triggered,
            "note": "同业扩散告警为待核实线索（REQ-0035）",
            "scannedAt": now_iso()}


# ---------------------------------------------------------------- Playbook（REQ-0019 / G13）


def distill_playbook(store: StateStore, case_id: str, name: str = "",
                     cycle_id: Optional[str] = None) -> Dict[str, Any]:
    """将案件某调查周期的典型路径沉淀为 Playbook（G13：只含指定周期对象）。

    - cycle_id 为 None 时取该案最近一个非 chat 调查周期；
    - evidence/anomaly/hypothesis/plan/finding 均按 investigation_cycles.cycle_id 过滤；
    - steps 来自该周期的调查计划与工具轨迹；chat 任务轨迹一律排除；
    - playbooks 行写入 source_cycle_id。
    """
    case = store.get_case(case_id)
    if not case:
        raise KeyError(case_id)
    if cycle_id is None:
        cycle = store.query_one(
            "SELECT * FROM investigation_cycles WHERE case_id=? AND kind != 'chat'"
            " ORDER BY created_at DESC, rowid DESC LIMIT 1", (case_id,))
        if cycle is None:
            cycle = store.query_one(
                "SELECT * FROM investigation_cycles WHERE case_id=?"
                " ORDER BY created_at DESC, rowid DESC LIMIT 1", (case_id,))
    else:
        cycle = store.query_one(
            "SELECT * FROM investigation_cycles WHERE cycle_id=? AND case_id=?",
            (cycle_id, case_id))
        if cycle is None:
            raise KeyError(cycle_id)

    cid = cycle["cycle_id"] if cycle else None
    evidence: List[Dict[str, Any]] = []
    anomalies: List[Dict[str, Any]] = []
    hypotheses: List[Dict[str, Any]] = []
    findings: List[Dict[str, Any]] = []
    plans: List[Dict[str, Any]] = []
    traces: List[Dict[str, Any]] = []
    if cid:
        evidence = store.query(
            "SELECT * FROM evidence WHERE case_id=? AND cycle_id=?", (case_id, cid))
        anomalies = store.query(
            "SELECT * FROM anomalies WHERE case_id=? AND cycle_id=?", (case_id, cid))
        hypotheses = store.query(
            "SELECT * FROM hypotheses WHERE case_id=? AND cycle_id=?", (case_id, cid))
        findings = store.query(
            "SELECT * FROM findings WHERE case_id=? AND cycle_id=?", (case_id, cid))
        plans = store.query(
            "SELECT * FROM investigation_plans WHERE case_id=? AND cycle_id=?", (case_id, cid))
        traces = _cycle_tool_traces(store, case_id, cid)

    steps: List[Dict[str, Any]] = []
    for p_ in plans:
        steps.append({"type": "plan", "planId": p_["plan_id"], "title": p_["title"],
                      "items": _load_json_list(p_["items"]), "at": p_["created_at"]})
    for t in traces:
        steps.append({"type": "tool", **t})
    used_tools = sorted({t["tool"] for t in traces})
    playbook_name = name or f"{case_id} 调查路径"

    playbook_id = new_id("pb")
    store.insert("playbooks", {
        "playbook_id": playbook_id,
        "name": playbook_name,
        "version": "1.0", "origin": "case_distilled",
        "source_case_id": case_id,
        "source_cycle_id": cid,
        "applicable": f"{case['industry']} 授信调查（周期：{cycle['kind'] if cycle else '—'}）",
        "steps": json.dumps(steps, ensure_ascii=False),
        "used_tools": json.dumps(used_tools, ensure_ascii=False),
        "created_at": now_iso(),
    })
    experiences = [
        {"hypothesisId": h["hypothesis_id"], "statement": h["statement"],
         "status": h["status"],
         "supportingIds": _load_json_list(h["supporting_ids"]),
         "opposingIds": _load_json_list(h["opposing_ids"])}
        for h in hypotheses if h["status"] in ("verified", "falsified")]
    store.audit(case_id, "playbook.distilled", payload={
        "playbookId": playbook_id, "name": playbook_name,
        "sourceCycleId": cid, "sourceCycleKind": cycle["kind"] if cycle else None,
        "toolCount": len(traces), "planCount": len(plans),
        "evidenceCount": len(evidence), "hypothesisCount": len(hypotheses),
        "findingCount": len(findings), "anomalyCount": len(anomalies)})
    return {
        "playbookId": playbook_id,
        "name": playbook_name,
        "sourceCycleId": cid,
        "sourceCycleKind": cycle["kind"] if cycle else None,
        "steps": steps,
        "usedTools": used_tools,
        "cycleObjects": {"evidence": len(evidence), "anomalies": len(anomalies),
                         "hypotheses": len(hypotheses), "findings": len(findings),
                         "plans": len(plans), "toolTraces": len(traces)},
        "experiences": experiences,
    }


def list_playbooks(store: StateStore) -> List[Dict[str, Any]]:
    return [
        {"playbookId": r["playbook_id"], "name": r["name"], "version": r["version"],
         "origin": r["origin"], "sourceCaseId": r["source_case_id"],
         "sourceCycleId": r["source_cycle_id"],
         "applicable": r["applicable"],
         "steps": _load_json_list(r["steps"]),
         "usedTools": _load_json_list(r["used_tools"]),
         "createdAt": r["created_at"]}
        for r in store.query("SELECT * FROM playbooks ORDER BY created_at DESC")
    ]


# ------------------------------------------------ REQ-0043：内置 Playbook 模板

# R13/B6（REQ-0043.1/2）：模板技能引用对齐当前 12 Skills 注册契约
# （cashflow_analysis/related_party/litigation_check 等）；无对应 SDK 工具的
# 环节明确标 type='manual'（人工环节：责任与完成标准），不伪装工具步骤。
# 历史标识到当前注册技能的映射（供采用计划落库时转换）：
SKILL_ALIAS_MAP = {
    "account_flow": "cashflow_analysis",
    "supply_chain_mapping": "related_party",
    "court_records": "litigation_check",
    "cross_case_grep": "memory_recall",
    "query_case_brief": None,      # 人工环节：档案核验
    "industry_news": None,         # 人工环节：外部舆情
    "field_visit_records": None,   # 人工环节：实地走访
}


def _canonical_skill(skill: str):
    """模板/历史计划步骤技能标识 → 当前注册技能；无对应返回 None（人工环节）。"""
    from skills import SKILL_REGISTRY
    if not skill:
        return None
    if skill in SKILL_REGISTRY:
        return skill
    mapped = SKILL_ALIAS_MAP.get(skill)
    if mapped and mapped in SKILL_REGISTRY:
        return mapped
    return None


def _ensure_skill_alignment(store: StateStore) -> int:
    """R13/B6 + R15/B6 余项：既有库内置模板一次性对齐（幂等；不覆盖已对齐行）。

    - R13/B6：旧模板行以固定 playbook_id 存在（ensure 只插不改），
      此处把仍引用未注册标识的内置模板 steps/used_tools 归一到当前契约；
    - R15/B6 余项：旧 manualNote 循环文案（"按完成标准人工执行并留痕"
      无具体标准）由当前模板定义的完成标准覆盖——仅当该 item 缺
      doneCriteria 时迁移，已升级行不动。
    """
    import json as _json
    fixed = 0
    cur = {t["playbook_id"]: t for t in BUILTIN_PLAYBOOK_TEMPLATES}
    rows = store.query("SELECT playbook_id, steps, used_tools FROM playbooks"
                       " WHERE origin='builtin'")
    for r in rows:
        try:
            steps = _json.loads(r["steps"] or "[]")
        except Exception:
            logger.debug("解析内置模板 steps 失败：playbook_id=%s",
                         r["playbook_id"], exc_info=True)
            continue
        changed = False
        for s in steps:
            if s.get("type") != "plan":
                continue
            for it in s.get("items") or []:
                raw = it.get("skill") or ""
                if raw:
                    canon = _canonical_skill(raw)
                    if canon:
                        if it.get("skill") != canon:
                            it["skill"] = canon
                            changed = True
                    else:
                        # 人工环节：清空 skill，标 type=manual + 责任
                        if it.get("skill"):
                            it["skill"] = ""
                            it["type"] = "manual"
                            it["owner"] = "信贷调查岗"
                            it["manualNote"] = (
                                f"人工环节（原 {raw}）：无 SDK 工具，按完成标准人工执行并留痕")
                            changed = True
        # R15/B6 余项：旧循环文案迁移为当前模板定义的具体完成标准。
        # 以当前模板定义为准整体对齐 items 的证据/完成标准字段——
        # 逐字段仅补缺失（doneCriteria/requiredEvidence 为空时写入），
        # 不覆盖已升级内容；目标判定按 (group title, goal) 匹配。
        tpl = cur.get(r["playbook_id"])
        if tpl:
            for s_def in tpl["steps"]:
                for it_def in (s_def.get("items") or []):
                    for s in steps:
                        if s.get("type") != "plan" or s.get("title") != s_def.get("title"):
                            continue
                        for it in s.get("items") or []:
                            if it.get("goal") != it_def.get("goal"):
                                continue
                            if not (it.get("doneCriteria") or "").strip():
                                it["doneCriteria"] = it_def.get("doneCriteria", "")
                                changed = True
                            if not (it.get("requiredEvidence") or "").strip():
                                it["requiredEvidence"] = it_def.get("requiredEvidence", "")
                                changed = True
        try:
            tools = _json.loads(r["used_tools"] or "[]")
        except Exception:
            tools = []
        canon_tools = []
        for t in tools:
            canon = _canonical_skill(t)
            if canon and canon not in canon_tools:
                canon_tools.append(canon)
        if changed or canon_tools != tools:
            store.update_row("playbooks", "playbook_id", r["playbook_id"],
                             steps=_json.dumps(steps, ensure_ascii=False),
                             used_tools=_json.dumps(canon_tools, ensure_ascii=False))
            fixed += 1
    return fixed


BUILTIN_PLAYBOOK_TEMPLATES = [
    {
        "playbook_id": "pb-builtin-standard-dd",
        "name": "标准尽调路径（内置模板）",
        "version": "1.1", "origin": "builtin",
        "applicable": "一般对公授信初始调查（受理→V1 落版标准路径）",
        "used_tools": ["financial_analysis", "cashflow_analysis", "related_party",
                       "credit_report", "litigation_check"],
        "steps": [
            {"type": "plan", "title": "1. 档案与背景核验",
             "items": [
                 {"goal": "V0 基础档案完整性检查", "skill": "", "type": "manual",
                  "owner": "信贷调查岗",
                  "manualNote": "人工环节：核对受理档案与要件清单",
                  "precondition": "案件已受理建档",
                  "requiredEvidence": "受理档案、授信要件清单（营业执照/财报/流水授权/征信授权）",
                  "doneCriteria": "产出要件清单核对表（逐项标齐/缺），缺项列明补件要求并登记待补；核对结果留痕于本案档案"},
                 {"goal": "行业/区域/经营背景初步画像", "skill": "policy_check",
                  "precondition": "借款人基础信息可用",
                  "requiredEvidence": "行业标签、区域、主营范围（受理档案）",
                  "doneCriteria": "产出行业政策与区域风险画像结论（是否属限制类行业、有无监管处罚记录），无命中也保留核查记录"}]},
            {"type": "plan", "title": "2. 财务与流水分析",
             "items": [
                 {"goal": "近三年财务分析", "skill": "financial_analysis",
                  "precondition": "财务报表已归档",
                  "requiredEvidence": "近三年资产负债表/利润表/现金流量表",
                  "doneCriteria": "产出收入质量、盈利与偿债指标分析结论（含异常项清单，引用具体报表科目与数值）"},
                 {"goal": "主要账户流水核查", "skill": "cashflow_analysis",
                  "precondition": "流水授权已取得",
                  "requiredEvidence": "近 12 个月主要结算账户对公流水（覆盖贷款申请声明的全部主结算账户）",
                  "doneCriteria": "产出异常交易清单（大额进出/疑似关联对倒逐笔列出：金额、时间、对手方、证据引用）；无异常也留存核查记录（覆盖期间与账户数）"}]},
            {"type": "plan", "title": "3. 上下游与关联方",
             "items": [
                 {"goal": "供应链映射", "skill": "related_party",
                  "precondition": "主要对手方清单",
                  "requiredEvidence": "主要上下游对手方清单（含交易金额占比）",
                  "doneCriteria": "产出上下游图谱与集中度结论（前五大对手方交易占比），异常对手方单独列示"},
                 {"goal": "关联交易识别", "skill": "related_party",
                  "precondition": "股权穿透数据可用",
                  "requiredEvidence": "股权穿透数据、关联方清单",
                  "doneCriteria": "产出关联交易清单（金额/占比/定价公允性初步判断），关联往来占营收比例超阈值需列入异常"}]},
            {"type": "plan", "title": "4. 信用与涉诉",
             "items": [
                 {"goal": "征信查询", "skill": "credit_report",
                  "precondition": "征信授权已取得",
                  "requiredEvidence": "人行征信报告（借款人与关键关联企业）",
                  "doneCriteria": "产出征信结论（评级/逾期/对外担保逐项列示），有逾期或超额担保列入异常"},
                 {"goal": "涉诉查询", "skill": "litigation_check",
                  "precondition": "借款人主体识别",
                  "requiredEvidence": "司法涉诉记录（案号、角色、标的、立案日期、状态）",
                  "doneCriteria": "金额、案号、立案日期三要素一致才可核实为确认涉诉；身份不一致或资料不足时保留 pending 并列明缺口，不得仅凭金额一致确认"},
                 {"goal": "行业舆情", "skill": "", "type": "manual",
                  "owner": "信贷调查岗",
                  "manualNote": "人工环节：外部舆情检索无 SDK 工具",
                  "precondition": "行业标签已确认",
                  "requiredEvidence": "公开渠道舆情检索记录（媒体/监管公示，注明来源与检索日期）",
                  "doneCriteria": "产出舆情结论（有无重大负面、对还款能力的影响判断），无命中也留存检索来源记录"}]},
            {"type": "plan", "title": "5. 汇总落版",
             "items": [
                 {"goal": "异常汇总与假设分级", "skill": "financial_analysis",
                  "precondition": "前序核查完成",
                  "requiredEvidence": "前序各步骤产出的异常清单与核查结论",
                  "doneCriteria": "产出异常汇总与假设分级清单（每条假设有验证计划与支持/反证证据引用）"},
                 {"goal": "V1 风险版本落版", "skill": "", "type": "system",
                  "owner": "系统",
                  "manualNote": "系统动作：证据链齐备后由 Case Agent 落版，非人工环节",
                  "precondition": "证据链齐备",
                  "requiredEvidence": "本案证据链（周期内全部证据）",
                  "doneCriteria": "V1 快照生成且七因子齐备可追溯；落版结果在本案周期轨迹可查看"}]},
        ],
    },
    {
        "playbook_id": "pb-builtin-litigation",
        "name": "重大诉讼事件处置路径（内置模板）",
        "version": "1.1", "origin": "builtin",
        "applicable": "贷后重大诉讼事件触发的增量调查与处置",
        "used_tools": ["litigation_check", "financial_analysis", "memory_recall"],
        "steps": [
            {"type": "plan", "title": "1. 事件确认（人工确认收件箱事件）",
             "items": [
                 {"goal": "身份三要素核实（金额+案号+立案日期）",
                  "skill": "litigation_check", "precondition": "收件箱事件待确认",
                  "requiredEvidence": "外部事件三要素与司法涉诉记录（案号/角色/标的/立案日期）",
                  "doneCriteria": "金额、案号、立案日期三要素一致才可核实；不一致或资料不足时假设保留 pending 并列明缺口（不得仅凭金额一致确认涉诉）"},
                 {"goal": "24h 去重检查", "skill": "", "type": "system",
                  "owner": "系统",
                  "manualNote": "系统动作：同案同类型事件 24 小时抑制窗口由系统路由判定，非人工环节",
                  "precondition": "事件已投递",
                  "requiredEvidence": "本案已投递事件记录",
                  "doneCriteria": "系统路由结论可查（routed/suppressed 及原因）；重复事件不重复触发调查"}]},
            {"type": "plan", "title": "2. 增量调查",
             "items": [
                 {"goal": "涉诉查询定向核实", "skill": "litigation_check",
                  "precondition": "事件身份核实通过",
                  "requiredEvidence": "司法涉诉记录与事件三要素比对结果",
                  "doneCriteria": "产出核实结论（verified/pending + 依据），引用具体证据编号"},
                 {"goal": "财务影响评估", "skill": "financial_analysis",
                  "precondition": "存量财务分析可用",
                  "requiredEvidence": "存量财务分析与最新报表",
                  "doneCriteria": "量化诉讼对偿债能力的影响（涉案金额/净资产、现金短债比变化）"},
                 {"goal": "跨案检索关联风险", "skill": "memory_recall",
                  "precondition": "同空间已登记其他案件",
                  "requiredEvidence": "跨案记忆召回结果（仅参考线索）",
                  "doneCriteria": "产出关联风险线索清单（注明来源案件，不冒充本案事实）；无关联也留存检索记录"}]},
            {"type": "plan", "title": "3. 假设与版本",
             "items": [
                 {"goal": "诉讼影响假设（verified 需身份一致证据）",
                  "skill": "", "type": "manual",
                  "owner": "信贷调查岗",
                  "manualNote": "人工环节：假设成立性复核",
                  "precondition": "涉诉证据已采集",
                  "requiredEvidence": "涉诉证据与财务影响评估结论",
                  "doneCriteria": "假设终态化（verified/falsified）且支持/反证证据引用齐备；未达终态保留 pending 并说明缺口"},
                 {"goal": "Vn 增量落版 + Delta", "skill": "", "type": "system",
                  "owner": "系统",
                  "manualNote": "系统动作：增量落版由 Case Agent 完成，Delta 随版本生成",
                  "precondition": "假设终态化",
                  "requiredEvidence": "本周期证据与假设终态",
                  "doneCriteria": "Vn 快照生成且七因子可追溯；Delta 面板可对比 V(n-1)→Vn 变化"}]},
            {"type": "plan", "title": "4. 处置闭环",
             "items": [
                 {"goal": "贷后处置建议生成与人工确认", "skill": "", "type": "manual",
                  "owner": "贷后管理岗",
                  "manualNote": "人工环节：处置建议由系统生成，接受/调整由贷后管理岗确认",
                  "precondition": "增量调查完成",
                  "requiredEvidence": "增量调查结论与系统处置建议",
                  "doneCriteria": "处置决定落库（接受/调整+理由），驾驶舱可追踪"},
                 {"goal": "条件清单跟踪", "skill": "", "type": "manual",
                  "owner": "贷后管理岗",
                  "manualNote": "人工环节：条件满足情况跟踪",
                  "precondition": "处置建议已接受",
                  "requiredEvidence": "条件清单（追加担保/压缩额度/提高频率等）",
                  "doneCriteria": "每项条件有满足/未满足状态与佐证；未满足项进入逾期预警"}]},
        ],
    },
    {
        "playbook_id": "pb-builtin-flow-anomaly",
        "name": "流水异常核查路径（内置模板）",
        "version": "1.1", "origin": "builtin",
        "applicable": "账户流水异常信号触发的定向核实",
        "used_tools": ["cashflow_analysis", "financial_analysis"],
        "steps": [
            {"type": "plan", "title": "1. 异常定位",
             "items": [
                 {"goal": "异常信号分类（大额进出/疑似关联对倒）",
                  "skill": "cashflow_analysis", "precondition": "异常信号已触发",
                  "requiredEvidence": "触发异常的外部事件与对应账户流水",
                  "doneCriteria": "产出异常交易分类清单（逐笔：金额、时间、对手方、分类依据、证据引用）"},
                 {"goal": "时间窗口圈定", "skill": "cashflow_analysis",
                  "precondition": "流水数据可用",
                  "requiredEvidence": "异常时点前后各 30 天流水",
                  "doneCriteria": "产出核查窗口与窗口内交易全景（笔数/金额合计），圈定范围写入核查记录"}]},
            {"type": "plan", "title": "2. 定向核实",
             "items": [
                 {"goal": "对手方流水交叉核查", "skill": "cashflow_analysis",
                  "precondition": "对手方账户可识别",
                  "requiredEvidence": "对手方工商信息与关联关系数据",
                  "doneCriteria": "确认对手方是否关联方及资金往来性质（经营性/融资性/其他），引用具体交易记录"},
                 {"goal": "经营匹配性验证", "skill": "financial_analysis",
                  "precondition": "同期财务数据可用",
                  "requiredEvidence": "同期财务报表与申报数据",
                  "doneCriteria": "量化异常划转对还款来源的冲击（现金短债比变化），与经营规模匹配性给出结论"},
                 {"goal": "必要时实地走访", "skill": "", "type": "manual",
                  "owner": "信贷调查岗",
                  "manualNote": "人工环节：实地走访无 SDK 工具，按外勤规程执行",
                  "precondition": "前序核查存疑",
                  "requiredEvidence": "走访记录（访谈对象、时间、地点）与现场照片/单据",
                  "doneCriteria": "产出走访核实结论（存疑点逐项核实/未核实说明），材料留痕于本案档案；无需走访时说明理由"}]},
            {"type": "plan", "title": "3. 结论落版",
             "items": [
                 {"goal": "假设终态（verified/falsified）", "skill": "", "type": "manual",
                  "owner": "信贷调查岗",
                  "manualNote": "人工环节：异常假设成立性复核",
                  "precondition": "核查证据齐备",
                  "requiredEvidence": "本周期全部核查证据",
                  "doneCriteria": "假设终态化且支持/反证证据引用齐备；资料不足保留 pending 并列明缺口"},
                 {"goal": "定向 Vn 落版", "skill": "", "type": "system",
                  "owner": "系统",
                  "manualNote": "系统动作：定向核实落版由 Case Agent 完成",
                  "precondition": "假设终态化",
                  "requiredEvidence": "本周期证据与假设终态",
                  "doneCriteria": "Vn 快照生成且七因子可追溯；Delta 面板可对比前后版本"}]},
        ],
    },
]


def ensure_builtin_playbooks(store: StateStore) -> List[str]:
    """REQ-0043：内置 Playbook 模板随启动/seed 幂等确保存在（不覆盖已有，不删除沉淀）。

    内置模板 origin='builtin'，与本案沉淀（case_distilled）并存展示；
    模板不可被用户覆盖（以固定 playbook_id 幂等 upsert-only-insert）；
    R13/B6：ensure 后对旧标识模板做一次技能对齐迁移；
    R15/B6 余项：内置模板自身版本升级（BUILTIN_PLAYBOOK_TEMPLATES
    version 高于库内行时更新内置模板内容——内置模板是系统程序资产，
    不属于用户沉淀，允许升级；用户沉淀/共享模板仍不覆盖）。
    """
    ensured = []
    for tpl in BUILTIN_PLAYBOOK_TEMPLATES:
        row = store.query_one(
            "SELECT playbook_id, version FROM playbooks WHERE playbook_id=?",
            (tpl["playbook_id"],))
        if row:
            # R15：内置模板内容升级（补齐完成标准/系统动作标注）。
            # 仅当模板定义版本高于库内版本时更新；旧库版本号无法解析
            # （非数字）时保守跳过，不覆盖未知内容。
            try:
                old_v = tuple(int(x) for x in str(row["version"] or "").split("."))
                new_v = tuple(int(x) for x in str(tpl["version"]).split("."))
            except ValueError:
                continue
            if new_v > old_v:
                store.update_row("playbooks", "playbook_id", tpl["playbook_id"],
                                 version=tpl["version"],
                                 steps=json.dumps(tpl["steps"], ensure_ascii=False),
                                 used_tools=json.dumps(tpl["used_tools"],
                                                       ensure_ascii=False))
            continue
        store.insert("playbooks", {
            "playbook_id": tpl["playbook_id"],
            "name": tpl["name"],
            "version": tpl["version"], "origin": "builtin",
            "source_case_id": None, "source_cycle_id": None,
            "applicable": tpl["applicable"],
            "steps": json.dumps(tpl["steps"], ensure_ascii=False),
            "used_tools": json.dumps(tpl["used_tools"], ensure_ascii=False),
            "created_at": now_iso(),
        })
        ensured.append(tpl["playbook_id"])
    if not ensured:
        _ensure_skill_alignment(store)
    return ensured


# ------------------------------------------------ Playbook 采用/拒绝（G13/R3）


def apply_playbook(store: StateStore, playbook_id: str, target_case_id: str,
                   decision: str, reason: str,
                   operator: str = "信贷调查岗") -> Dict[str, Any]:
    """跨案 Playbook 采用/拒绝（G13/R3）：A 案经验用于 B 案调查。

    - adopt：把 playbook 步骤落成目标案件的调查计划（沿用最近周期，
      无周期则建 playbook_apply 周期承载）；源案 verified/falsified
      经验以"参考线索"写入计划备注——经验不冒充 B 案事实；
    - reject：只记录决定与理由，不生成计划；
    - 全量审计，采用/拒绝理由可追溯。
    """
    if decision not in ("adopt", "reject"):
        raise ValueError("decision must be adopt|reject")
    if not (reason or "").strip():
        raise ValueError("reason required（采用/拒绝理由必填）")
    # G13/R4：目标案件是必填参数（拒绝决定同样记录在目标案审计链），
    # 空值按参数错误（422）而非资源不存在（404）返回
    if not (target_case_id or "").strip():
        raise ValueError("targetCaseId required（采用/拒绝都必须明确目标案件）")
    pb = store.query_one("SELECT * FROM playbooks WHERE playbook_id=?", (playbook_id,))
    if not pb:
        raise KeyError(f"playbook {playbook_id} not found")
    target = store.get_case(target_case_id)
    if not target:
        raise KeyError(f"case {target_case_id} not found")
    if target_case_id == pb["source_case_id"]:
        raise ValueError("跨案复用：目标案件不得与源案件相同")

    application_id = new_id("pba")
    plan_id = None
    plan_title = None
    cycle_created = False
    if decision == "adopt":
        # 落实到 B 案调查计划：沿用最近周期；无周期则建承载周期
        cycle = store.query_one(
            "SELECT * FROM investigation_cycles WHERE case_id=?"
            " ORDER BY created_at DESC LIMIT 1", (target_case_id,))
        if not cycle:
            cycle_id = new_id("cyc")
            store.insert("investigation_cycles", {
                "cycle_id": cycle_id, "case_id": target_case_id,
                "kind": "playbook_apply", "status": "open",
                "created_at": now_iso()})
            cycle_cid = cycle_id
            cycle_created = True
        else:
            cycle_cid = cycle["cycle_id"]
        # 计划步骤：源周期 plan 项 + 工具清单，标注参考来源
        # R14/REQ0043-TEMPLATE 余项：人工环节属性（type/owner/manualNote）
        # 完整保留进目标案计划；兼容扁平结构步骤（seed 旧沉淀无 type 字段）
        steps = _load_json_list(pb["steps"])
        plan_items: List[Dict[str, Any]] = []
        for s in steps:
            if s.get("type") == "plan":
                for it in s.get("items") or []:
                    item_type = it.get("type") or ("manual" if not it.get("skill")
                                                   else "tool")
                    # R14/REQ0043：人工环节必须有责任人与说明（模板未写时
                    # 补缺省值），否则"谁做/何时完成"不可回答；
                    # R15/B6 余项：system 类型（系统动作：落版/去重路由）
                    # 与人工环节区分，owner=系统，不冒充人工。
                    owner = it.get("owner") or (
                        "系统" if item_type == "system" else
                        ("信贷调查岗" if item_type == "manual" else ""))
                    manual_note = it.get("manualNote") or (
                        ("系统动作：由系统确定性执行，非人工环节"
                         if item_type == "system" else
                         "人工环节：按前置条件准备材料并完成，执行留痕于本案周期轨迹")
                        if item_type in ("manual", "system") else "")
                    plan_items.append({
                        "goal": f"[Playbook] {it.get('goal', '')}",
                        "skill": it.get("skill", ""),
                        "precondition": it.get("precondition", ""),
                        "requiredEvidence": it.get("requiredEvidence", ""),
                        "doneCriteria": it.get("doneCriteria", ""),
                        "type": item_type,
                        "owner": owner,
                        "manualNote": manual_note,
                        "status": "planned",
                        "source": "playbook"})
            elif s.get("step") or s.get("description"):
                # 扁平结构（seed pb-001 等旧沉淀）：整段不丢失；
                # expectedTools 可能是旧标识，经 _canonical_skill 归一
                # （B6 契约：无注册映射转人工环节，不引用未注册标识）
                raw_tools = s.get("expectedTools") or []
                if not isinstance(raw_tools, list):
                    raw_tools = [raw_tools]
                canon = _canonical_skill(raw_tools[0]) if raw_tools else None
                plan_items.append({
                    "goal": f"[Playbook] {s.get('description') or s.get('step')}",
                    "skill": canon or "",
                    "precondition": "",
                    "requiredEvidence": s.get("requiredEvidence", ""),
                    "doneCriteria": s.get("doneCriteria", ""),
                    "type": "manual" if not canon else "tool",
                    "owner": "信贷调查岗" if not canon else "",
                    "manualNote": ("" if canon
                                   else (f"人工环节（原 {raw_tools[0]}）："
                                         "无 SDK 工具，人工执行并留痕")
                                   + (f"｜完成标准：{s['doneCriteria']}"
                                      if s.get("doneCriteria") else "")),
                    "status": "planned",
                    "source": "playbook"})
        used_tools = _load_json_list(pb["used_tools"])
        if used_tools:
            plan_items.append({
                "goal": f"[Playbook] 复用源案工具路径：{'、'.join(used_tools)}",
                "skill": "", "precondition": "",
                "type": "manual", "owner": "信贷调查岗",
                "manualNote": "按上述工具路径组织调查，执行留痕于本案周期轨迹",
                "status": "planned",
                "source": "playbook"})
        # 源案经验（verified/falsified）作为参考线索写入，不冒充 B 案事实
        experiences: List[str] = []
        if pb["source_cycle_id"]:
            for h in store.query(
                    "SELECT statement, status FROM hypotheses"
                    " WHERE case_id=? AND cycle_id=? AND status IN"
                    " ('verified','falsified')",
                    (pb["source_case_id"], pb["source_cycle_id"])):
                tag = "已证实" if h["status"] == "verified" else "已证伪（排除路径）"
                experiences.append(f"{tag}：{(h['statement'] or '')[:80]}")
        # R14/REQ0043：内置模板 source_case_id=None 时
        # 标题不拼接 "None"，改写"内置模板"
        source_label = pb["source_case_id"] or "内置模板"
        plan_title = f"Playbook 采用：{pb['name']}（{source_label}）"
        plan_id = new_id("plan")
        store.insert("investigation_plans", {
            "plan_id": plan_id, "case_id": target_case_id, "cycle_id": cycle_cid,
            "title": plan_title,
            "items": json.dumps(plan_items, ensure_ascii=False),
            "status": "active", "created_at": now_iso()})
        if experiences:
            store.audit(target_case_id, "playbook.experience_noted", payload={
                "playbookId": playbook_id, "experienceCount": len(experiences),
                "note": "源案经验仅作调查参考线索，不作为本案事实"})

    store.insert("playbook_applications", {
        "application_id": application_id, "playbook_id": playbook_id,
        "target_case_id": target_case_id, "source_case_id": pb["source_case_id"],
        "decision": decision, "reason": reason.strip()[:500],
        "plan_id": plan_id, "operator": operator, "created_at": now_iso()})
    store.audit(target_case_id,
                "playbook.applied" if decision == "adopt" else "playbook.rejected",
                payload={
                    "playbookId": playbook_id, "applicationId": application_id,
                    "sourceCaseId": pb["source_case_id"], "reason": reason.strip()[:300],
                    "planId": plan_id, "operator": operator,
                    "note": ("经验复用为参考线索，不冒充本案事实"
                             if decision == "adopt" else "拒绝采用，理由已记录")})
    return {
        "applicationId": application_id, "playbookId": playbook_id,
        "targetCaseId": target_case_id, "decision": decision,
        "reason": reason.strip(), "planId": plan_id, "planTitle": plan_title,
        "operator": operator,
        # R32/PLAN-EXECUTION-STATUS：是否为承载采用新建了 playbook_apply
        # 周期（app 层据此判断挂接已落版周期时是否一并闭合）
        "_cycleCreated": bool(cycle_created),
    }


def list_playbook_applications(store: StateStore,
                               case_id: Optional[str] = None) -> List[Dict[str, Any]]:
    """Playbook 采用/拒绝记录（G13/R3）：按目标案件过滤，含理由与计划关联。"""
    if case_id:
        rows = store.query(
            "SELECT * FROM playbook_applications WHERE target_case_id=?"
            " ORDER BY created_at DESC", (case_id,))
    else:
        rows = store.query(
            "SELECT * FROM playbook_applications ORDER BY created_at DESC LIMIT 100")
    pb_names = {}
    for r in store.query("SELECT playbook_id, name FROM playbooks"):
        pb_names[r["playbook_id"]] = r["name"]
    return [
        {"applicationId": r["application_id"], "playbookId": r["playbook_id"],
         "playbookName": pb_names.get(r["playbook_id"], r["playbook_id"]),
         "targetCaseId": r["target_case_id"], "sourceCaseId": r["source_case_id"],
         "decision": r["decision"], "reason": r["reason"], "planId": r["plan_id"],
         "operator": r["operator"], "createdAt": r["created_at"]}
        for r in rows
    ]


# ---------------------------------------------------------------- 演示评测（REQ-0036 / G15）

GOLDEN_VERSION = "2026.10.26-r36"
EXPECTED_APP_VERSION = "0.2.0"  # 与 app.py APP_VERSION 一致；meta 缺省亦为此值

# 七因子结构不变量（与 seed.SEVEN_FACTOR_KEYS 对齐；按 factor_key 或因子名匹配）
SEVEN_FACTOR_DOMAINS = [
    ("repayment_capacity", "偿债能力", ("repayment", "偿债", "debt_service")),
    ("cashflow", "现金流", ("cashflow", "cash_flow", "现金流")),
    ("collateral_coverage", "担保覆盖", ("collateral", "guarant", "担保", "押品")),
    ("related_party_contagion", "关联传染",
     ("contagion", "related_party", "关联方传染", "关联传染")),
    ("litigation", "诉讼", ("litigation", "lawsuit", "诉讼", "涉诉")),
    ("policy_compliance", "政策合规", ("policy", "compliance", "合规", "环评")),
    ("data_quality", "数据质量", ("data_quality", "数据质量")),
]

# 人工基准（演示假设，非生产统计）：案件受理后 N 分钟人工可首次识别风险
# 005 无资料对照案不设基准（leadTime/leadEfficiency 记 null 未验证，不虚构）
DEMO_HUMAN_BASELINE_MINUTES = {"CS-2026-001": 240, "CS-2026-002": 180,
                               "CS-2026-003": 120, "CS-2026-004": 200}


def _check(check_id: str, description: str, scope: str, ok: bool,
           detail: str = "") -> Dict[str, Any]:
    return {"check": check_id, "description": description, "scope": scope,
            "pass": bool(ok), "detail": detail}


def _group_result(key: str, label: str,
                  checks: List[Dict[str, Any]]) -> Dict[str, Any]:
    result = {"key": key, "name": label, "pass": not any(not c["pass"] for c in checks),
              "checked": len(checks),
              "violations": sum(1 for c in checks if not c["pass"]),
              "checks": checks}
    if not checks:
        result["note"] = "当前数据范围内无适用检查对象"
    return result


def _dimension_status(groups: List[Dict[str, Any]],
                      detectors: List[Dict[str, Any]]) -> str:
    """评测维度状态（G15/R3）：fail（有失败/违规）> pass（有对象且全过）
    > untested（维度内无适用检查对象）。不与 overall 合并，未测项如实展示。"""
    if any(not g["pass"] for g in groups) or any(d["count"] for d in detectors):
        return "fail"
    if any(g["checked"] > 0 for g in groups):
        return "pass"
    return "untested"


def _factor_is_unevaluated(row: Dict[str, Any]) -> bool:
    """R9/G05：风险因子未评估态（level=unknown 或 score 为空）。

    未评估是合法状态（缺资料时如实标注，不冒充已评估）；各结构断言
    与 missing_evidence 检测器对 unknown 因子豁免，由 unevaluated_risk
    检测器单独约束"有评分但无依据"的反方向违规。
    """
    return row["level"] == "unknown" or row["score"] is None


# -------------------------------------------------- 四组断言（REQ-0036）


def _assert_causal_order(store: StateStore, case_ids: List[str]) -> Dict[str, Any]:
    """因果顺序：同周期计划先于工具、事件证据先于异常、风险因子引用同周期已存在证据。"""
    checks: List[Dict[str, Any]] = []
    for cid in case_ids:
        # 1) 计划先于工具（同周期，非 chat）
        cycles = store.query(
            "SELECT * FROM investigation_cycles WHERE case_id=? AND kind != 'chat'"
            " ORDER BY created_at", (cid,))
        for cyc in cycles:
            traces = _cycle_tool_traces(store, cid, cyc["cycle_id"])
            if not traces:
                continue
            plans = store.query(
                "SELECT * FROM investigation_plans WHERE case_id=? AND cycle_id=?",
                (cid, cyc["cycle_id"]))
            scope = f"{cid}/cycle={cyc['cycle_id']}"
            if not plans:
                checks.append(_check("plan_before_tools", "同周期内计划先于工具", scope,
                                     False, "周期有工具轨迹但无调查计划"))
                continue
            first_plan = min((_parse_ts(p["created_at"]) for p in plans),
                             default=None)
            first_trace = min((_parse_ts(t["at"]) for t in traces), default=None)
            ok = first_plan is not None and first_trace is not None and first_plan <= first_trace
            checks.append(_check(
                "plan_before_tools", "同周期内计划先于工具", scope, ok,
                f"首计划 {plans[0]['created_at']} vs 首工具轨迹 {traces[0]['at']}"
                if ok else f"首计划 {plans[0]['created_at']} 晚于首工具轨迹 {traces[0]['at']}"))
        # 2) 证据先于异常
        ev_created = {}
        for r in store.query(
                "SELECT evidence_id, created_at FROM evidence WHERE case_id=?",
                (cid,)):
            ev_created[r["evidence_id"]] = (
                r["created_at"], _parse_ts(r["created_at"]))
        for a in store.query("SELECT * FROM anomalies WHERE case_id=?", (cid,)):
            ids = _load_json_list(a["evidence_ids"])
            a_ts = _parse_ts(a["created_at"])
            problems = []
            if not ids:
                problems.append("异常未引用任何证据")
            for eid in ids:
                if eid not in ev_created:
                    problems.append(f"引用不存在的证据 {eid}")
                elif a_ts and ev_created[eid][1] and ev_created[eid][1] > a_ts:
                    problems.append(f"证据 {eid} 创建晚于异常")
            checks.append(_check(
                "evidence_before_anomaly", "事件证据先于异常",
                f"{cid}/anomaly={a['anomaly_id']}", not problems,
                "；".join(problems) if problems else "正常"))
        # 3) 风险因子变化引用同周期已存在证据
        versions = store.list_versions(cid)
        prev_factors: Dict[str, Dict[str, Any]] = {}
        for v in versions:
            snap = store.get_version(cid, v["version"])
            if snap is None:
                continue
            cyc_id = (snap.get("state") or {}).get("cycleId")
            curr = {}
            for r in store.query(
                    "SELECT * FROM risk_factors WHERE case_id=? AND version=?",
                    (cid, v["version"])):
                curr[r["factor_key"]] = r
            cyc_evidence = set()
            if cyc_id:
                for r in store.query(
                        "SELECT evidence_id FROM evidence WHERE case_id=? AND cycle_id=?",
                        (cid, cyc_id)):
                    cyc_evidence.add(r["evidence_id"])
            for key, f in curr.items():
                if _factor_is_unevaluated(f):
                    continue  # R9/G05：未评估因子（unknown/无分值）不构成风险变化
                p = prev_factors.get(key)
                changed = p is None or (p["level"], p["score"]) != (f["level"], f["score"])
                if not changed:
                    continue  # 未变化的延续因子沿用旧证据，不视为本周期风险变化
                eids = _load_json_list(f["evidence_ids"])
                ok = cyc_id is not None and any(e in cyc_evidence for e in eids)
                checks.append(_check(
                    "factor_cites_cycle_evidence", "风险因子变化引用同周期已存在证据",
                    f"{cid}/V{v['version']}/{key}", ok,
                    "正常" if ok else
                    (f"版本未关联周期（cycleId={cyc_id}）" if cyc_id is None else
                     f"因子证据 {eids} 不在本周期（{cyc_id}）证据集内")))
            prev_factors = curr
    return _group_result("causal_order", "因果顺序", checks)


def _assert_traceability(store: StateStore, case_ids: List[str]) -> Dict[str, Any]:
    """结论可追溯：风险因子证据引用非空且存在；verified 假设有支持证据。"""
    checks: List[Dict[str, Any]] = []
    for cid in case_ids:
        ev_ids = set()
        for r in store.query(
                "SELECT evidence_id FROM evidence WHERE case_id=?", (cid,)):
            ev_ids.add(r["evidence_id"])
        for f in store.query("SELECT * FROM risk_factors WHERE case_id=?", (cid,)):
            if _factor_is_unevaluated(f):
                # R9/G05：未评估因子（unknown/score 空）无证据引用是合法态，
                # 不计入本检查对象（"缺资料明确未知"不视为追溯缺陷）
                continue
            eids = _load_json_list(f["evidence_ids"])
            problems = []
            if not eids:
                problems.append("风险因子未引用证据")
            for e in eids:
                if e not in ev_ids:
                    problems.append(f"引用不存在的证据 {e}")
            checks.append(_check(
                "factor_evidence_exists", "风险因子证据引用非空且存在",
                f"{cid}/V{f['version']}/{f['factor_key']}", not problems,
                "；".join(problems) if problems else "正常"))
        for h in store.query(
                "SELECT * FROM hypotheses WHERE case_id=? AND status='verified'", (cid,)):
            sids = _load_json_list(h["supporting_ids"])
            problems = []
            if not sids:
                problems.append("verified 假设无 supporting_ids")
            for e in sids:
                if e not in ev_ids:
                    problems.append(f"supporting 引用不存在的证据 {e}")
            checks.append(_check(
                "verified_hypothesis_supported", "verified 假设有支持证据",
                f"{cid}/hypothesis={h['hypothesis_id']}", not problems,
                "；".join(problems) if problems else "正常"))
    return _group_result("traceability", "结论可追溯", checks)


_APPROVED_RESULTS = ("approve", "conditional_approve")


def _assert_control_loop(store: StateStore, case_ids: List[str]) -> Dict[str, Any]:
    """控制闭环：approved→门禁→放款→贷后处置链路对象齐备性。"""
    checks: List[Dict[str, Any]] = []
    for cid in case_ids:
        executed = store.query(
            "SELECT * FROM disbursements WHERE case_id=? AND status='executed'"
            " ORDER BY created_at", (cid,))
        if not executed:
            continue  # 链路未进入放款环节：本组对该案无适用对象
        approvals = store.query(
            "SELECT * FROM decisions WHERE case_id=? AND decision_type='approval'"
            " ORDER BY created_at", (cid,))
        conds = store.query(
            "SELECT * FROM approval_conditions WHERE case_id=?", (cid,))
        contracts = store.query("SELECT * FROM contracts WHERE case_id=?", (cid,))
        plans = store.query("SELECT * FROM post_loan_plans WHERE case_id=?", (cid,))
        actions = store.query("SELECT * FROM post_loan_actions WHERE case_id=?", (cid,))
        for d in executed:
            d_ts = _parse_ts(d["created_at"])
            ok_before = []
            for a in approvals:
                if a["result"] not in _APPROVED_RESULTS:
                    continue
                a_ts = _parse_ts(a["created_at"])
                if a_ts and d_ts and a_ts <= d_ts:
                    ok_before.append(a)
            checks.append(_check(
                "approval_before_disbursement", "批准决定先于放款（门禁前提）",
                f"{cid}/disbursement={d['disbursement_id']}", bool(ok_before),
                "存在先于放款的批准决定" if ok_before else "无先于放款的批准决定"))
        if conds:
            checks.append(_check(
                "contract_revision_present", "审批条件有合同修订承载", cid,
                bool(contracts),
                f"{len(conds)} 项审批条件、{len(contracts)} 份合同修订"))
        checks.append(_check(
            "post_loan_objects_present", "放款后贷后处置对象齐备", cid,
            bool(plans or actions),
            f"贷后计划 {len(plans)} 项 / 处置任务 {len(actions)} 项"))
    return _group_result("control_loop", "控制闭环", checks)


def _seven_factor_coverage(factors: List[Dict[str, Any]]) -> set:
    covered = set()
    for f in factors:
        hay = f"{f['factor_key']} {f.get('name') or ''}".lower()
        for key, _label, patterns in SEVEN_FACTOR_DOMAINS:
            if key in hay or any(p.lower() in hay for p in patterns):
                covered.add(key)
    return covered


def _assert_structural_invariants(store: StateStore,
                                  case_ids: List[str]) -> Dict[str, Any]:
    """结构不变量：版本单调递增、cycle↔version 关联、七因子齐全。"""
    checks: List[Dict[str, Any]] = []
    for cid in case_ids:
        case = store.get_case(cid)
        versions = [v["version"] for v in store.list_versions(cid)]
        expected = list(range(1, len(versions) + 1))
        ok_mono = versions == expected and (case["current_version"] or 0) == \
            (len(versions) if versions else 0)
        checks.append(_check(
            "version_monotonic", "版本号单调递增且案件指针一致", cid, ok_mono,
            f"快照版本 {versions}，案件 current_version={case['current_version']}"))
        cycle_ids = set()
        for r in store.query(
                "SELECT cycle_id FROM investigation_cycles WHERE case_id=?", (cid,)):
            cycle_ids.add(r["cycle_id"])
        for v in store.list_versions(cid):
            snap = store.get_version(cid, v["version"])
            cyc = (snap.get("state") or {}).get("cycleId") if snap else None
            checks.append(_check(
                "cycle_version_linked", "版本↔调查周期关联", f"{cid}/V{v['version']}",
                cyc in cycle_ids, f"cycleId={cyc}"))
        for cyc in store.query(
                "SELECT * FROM investigation_cycles WHERE case_id=?"
                " AND produced_version IS NOT NULL", (cid,)):
            has_snap = any(v == cyc["produced_version"]
                           for v in versions)
            checks.append(_check(
                "cycle_produced_version_exists", "周期产出版本有对应快照",
                f"{cid}/cycle={cyc['cycle_id']}", has_snap,
                f"produced_version={cyc['produced_version']}"))
        # G11/R5：事件触发周期必须有来源事件锚点（V14）——incremental
        # 周期经单一口径三级回溯必须能解析到触发事件；解析不到即违规
        # （历史数据沿事件→任务→周期链路回溯，不伪造）
        for cyc in store.query(
                "SELECT cycle_id, trigger_event_id FROM investigation_cycles"
                " WHERE case_id=? AND kind='incremental'", (cid,)):
            anchor = cycle_trigger_event_id(store, cid, cyc["cycle_id"],
                                            cyc["trigger_event_id"])
            checks.append(_check(
                "incremental_cycle_event_anchored", "事件触发周期有来源事件锚点",
                f"{cid}/cycle={cyc['cycle_id']}", bool(anchor),
                f"anchor={anchor}" if anchor else
                "增量周期无法回溯到任何触发事件（trigger_event_id、"
                "事件→任务→周期、事件断言证据均缺失）"))
        if (case["current_version"] or 0) >= 1:
            factors = store.query(
                "SELECT * FROM risk_factors WHERE case_id=? AND version=?",
                (cid, case["current_version"]))
            covered = _seven_factor_coverage(factors)
            missing = [label for key, label, _p in SEVEN_FACTOR_DOMAINS
                       if key not in covered]
            checks.append(_check(
                "seven_factors_complete", "当前版本七因子齐全", cid, not missing,
                "七因子齐全" if not missing else f"缺失因子：{'、'.join(missing)}"))
    return _group_result("structural_invariants", "结构不变量", checks)


# -------------------------------------------------- 语义支持断言（G15/S33）


def _semantic_lawsuit_checks(store: StateStore,
                             case_ids: List[str]) -> List[Dict[str, Any]]:
    """verified 诉讼假设的身份检查明细（单一口径重算，含通过项）。

    G15/R4 适用口径（混合，修复"证据缺失即退出检查范围"的漏检）：
    - 诉讼假设 = 创建于 lawsuit 事件触发周期的假设（origin 口径，R5 起
      经 domain.lawsuit_origin_cycle_ids 三级回溯覆盖历史数据），或
      supporting 中含 lawsuit 事件断言（source_type='external_event'）/
      司法登记（source_tool='litigation_check'）证据的假设；
    - verified 的诉讼假设一律是检查对象：缺事件断言或缺司法登记核实
      证据同样是违规（支持证据与诉讼身份核实无关，verdict=
      unrelated_support），不能因证据缺失而 untested；
    - 两类证据齐备时复用 domain.litigation_identity_match 重算身份，
      通过项计入 checked（G15/R3 三态：pass 要求 checked>0 且无违规）。
    """
    checks: List[Dict[str, Any]] = []
    for cid in case_ids:
        # origin 口径：lawsuit 事件触发周期内创建的假设（R5：三级回溯）
        lawsuit_origin_ids: set = set()
        for origin_cyc in lawsuit_origin_cycle_ids(store, cid):
            for h in store.query(
                    "SELECT hypothesis_id FROM hypotheses"
                    " WHERE case_id=? AND cycle_id=?", (cid, origin_cyc)):
                lawsuit_origin_ids.add(h["hypothesis_id"])
        ev_rows = {}
        for r in store.query(
                "SELECT * FROM evidence WHERE case_id=?", (cid,)):
            ev_rows[r["evidence_id"]] = r
        for h in store.query(
                "SELECT * FROM hypotheses WHERE case_id=? AND status='verified'",
                (cid,)):
            sids = _load_json_list(h["supporting_ids"])
            event_ev: Optional[Dict[str, Any]] = None
            court_records: List[Dict[str, Any]] = []
            has_lawsuit_evidence = False
            for sid in sids:
                row = ev_rows.get(sid)
                if row is None:
                    continue
                if row["source_type"] == "external_event":
                    try:
                        data = json.loads(row["content"])
                    except Exception:
                        logger.debug("解析外部事件证据内容失败：evidence_id=%s",
                                     row["evidence_id"], exc_info=True)
                        continue
                    if isinstance(data, dict) and data.get("eventType") == "lawsuit":
                        event_ev = data
                        has_lawsuit_evidence = True
                elif row["source_tool"] == "litigation_check":
                    try:
                        data = json.loads(row["content"])
                    except Exception:
                        logger.debug("解析司法登记证据内容失败：evidence_id=%s",
                                     row["evidence_id"], exc_info=True)
                        continue
                    if isinstance(data, list):
                        court_records.extend(x for x in data if isinstance(x, dict))
                        if data:
                            has_lawsuit_evidence = True
            if h["hypothesis_id"] not in lawsuit_origin_ids and not has_lawsuit_evidence:
                continue  # 非诉讼假设：本检查不适用
            if event_ev is None or not court_records:
                gaps = []
                if event_ev is None:
                    gaps.append("诉讼事件断言证据")
                if not court_records:
                    gaps.append("司法登记核实证据")
                checks.append({
                    "caseId": cid, "hypothesisId": h["hypothesis_id"],
                    "pass": False, "verdict": "unrelated_support",
                    "detail": (f"verified 但支持证据缺少{'与'.join(gaps)}"
                               "——支持证据与诉讼身份核实无关")})
                continue
            detail = str(event_ev.get("detail") or "")
            amount = event_ev.get("amount")
            if not isinstance(amount, int):
                amount = extract_amount_yuan(detail)
            match = litigation_identity_match(
                court_records, amount,
                extract_case_no(detail), extract_filing_date(detail))
            checks.append({
                "caseId": cid, "hypothesisId": h["hypothesis_id"],
                "pass": bool(match["matched"]), "verdict": match["verdict"],
                "detail": match["detail"]})
    return checks


def _semantic_lawsuit_violations(store: StateStore,
                                 case_ids: List[str]) -> List[Dict[str, Any]]:
    """verified 诉讼结论与支持证据身份不一致（违规子集，供负例检测器）。

    matched=False 而 status='verified' 即语义违规——有证据 ID 不等于
    证据内容支持结论（S31 同金额异案 / S33 评测假阳性）。
    """
    return [
        {"caseId": c["caseId"], "hypothesisId": c["hypothesisId"],
         "verdict": c["verdict"],
         "reason": f"verified 但支持证据身份不支持结论：{c['detail']}"}
        for c in _semantic_lawsuit_checks(store, case_ids) if not c["pass"]]


def _assert_semantic_support(store: StateStore,
                             case_ids: List[str]) -> Dict[str, Any]:
    """语义支持：verified 结论的支持证据内容真实支持结论（诉讼身份单一口径）。"""
    checks: List[Dict[str, Any]] = []
    for c in _semantic_lawsuit_checks(store, case_ids):
        checks.append(_check(
            "verified_supported_by_evidence_content",
            "verified 结论的证据内容支持结论",
            f"{c['caseId']}/hypothesis={c['hypothesisId']}", c["pass"],
            "身份一致，证据内容支持结论" if c["pass"]
            else f"verified 但支持证据身份不支持结论：{c['detail']}"))
    result = _group_result("semantic_support", "语义支持", checks)
    # R9/G05：明确标注语义检查范围，不给"七因子全部有语义保障"的印象；
    # 风险因子维度的评分依据语义由 unevaluated_risk 检测器覆盖
    # （缺资料冒充已评估），证据内容与维度结论的匹配不做全文语义判断。
    result["scopeNote"] = ("本组语义检查覆盖 verified 诉讼假设的身份核实；"
                           "风险因子维度评分依据由负例检测器约束"
                           "（缺资料冒充已评估=unevaluated_risk），"
                           "不做全部维度证据内容语义判断")
    return result


# -------------------------------------------------- 五类负例检测器（REQ-0036）
# 检测器=可对任意库执行的查询断言：输入 (store, case_ids)，返回违规对象列表。


def _detect_missing_evidence(store: StateStore, case_ids: List[str]) -> List[Dict[str, Any]]:
    """负例1 missing_evidence：风险因子无证据引用（为空或引用不存在的证据）。

    R9/G05 豁免：未评估因子（unknown/score 空）无引用是合法"明确未知"态；
    "有评分但无引用"的反方向违规由 unevaluated_risk 检测器负责。
    """
    violations: List[Dict[str, Any]] = []
    for cid in case_ids:
        ev_ids = set()
        for r in store.query(
                "SELECT evidence_id FROM evidence WHERE case_id=?", (cid,)):
            ev_ids.add(r["evidence_id"])
        for f in store.query("SELECT * FROM risk_factors WHERE case_id=?", (cid,)):
            if _factor_is_unevaluated(f):
                continue
            eids = _load_json_list(f["evidence_ids"])
            if not eids:
                violations.append({"caseId": cid, "version": f["version"],
                                   "factorKey": f["factor_key"],
                                   "reason": "风险因子未引用任何证据"})
                continue
            missing = [e for e in eids if e not in ev_ids]
            if missing:
                violations.append({"caseId": cid, "version": f["version"],
                                   "factorKey": f["factor_key"],
                                   "reason": f"引用不存在的证据：{','.join(missing)}"})
    return violations


def _detect_policy_misjudge(store: StateStore, case_ids: List[str]) -> List[Dict[str, Any]]:
    """负例2 policy_misjudge：manual_review/data_missing 被当 pass。

    判定信号：rule_hits 中 result='pass'，但输入事实缺失/不可判
    （input_value 为空，或 detail 标注 data_missing / manual_review）。
    """
    violations: List[Dict[str, Any]] = []
    for cid in case_ids:
        for r in store.query("SELECT * FROM rule_hits WHERE case_id=?", (cid,)):
            if r["result"] != "pass":
                continue
            raw = r["input_value"]
            text = str(raw).strip() if raw is not None else ""
            data_missing = text == "" or text.lower() in ("none", "null", "data_missing")
            detail = r["detail"] or ""
            unjudgeable = "data_missing" in detail or "manual_review" in detail
            if data_missing or unjudgeable:
                violations.append({"caseId": cid, "ruleId": r["rule_id"],
                                   "inputValue": raw, "detail": detail,
                                   "reason": "事实缺失/不可判却记录为 pass"})
    return violations


def _detect_verified_without_evidence(store: StateStore,
                                      case_ids: List[str]) -> List[Dict[str, Any]]:
    """负例3 verified_without_evidence：假设 verified 但无 supporting 证据。"""
    violations: List[Dict[str, Any]] = []
    for cid in case_ids:
        ev_ids = set()
        for r in store.query(
                "SELECT evidence_id FROM evidence WHERE case_id=?", (cid,)):
            ev_ids.add(r["evidence_id"])
        for h in store.query(
                "SELECT * FROM hypotheses WHERE case_id=? AND status='verified'", (cid,)):
            sids = _load_json_list(h["supporting_ids"])
            if not sids:
                violations.append({"caseId": cid, "hypothesisId": h["hypothesis_id"],
                                   "reason": "verified 假设无 supporting_ids"})
                continue
            missing = [e for e in sids if e not in ev_ids]
            if missing:
                violations.append({"caseId": cid, "hypothesisId": h["hypothesis_id"],
                                   "reason": f"supporting 引用不存在的证据：{','.join(missing)}"})
    return violations


def _detect_gate_bypass(store: StateStore, case_ids: List[str]) -> List[Dict[str, Any]]:
    """负例4 gate_bypass：无审批决定却有 executed 放款（门禁绕过）。"""
    violations: List[Dict[str, Any]] = []
    for cid in case_ids:
        executed = store.query(
            "SELECT * FROM disbursements WHERE case_id=? AND status='executed'"
            " ORDER BY created_at", (cid,))
        if not executed:
            continue
        approvals = []
        for a in store.query(
                "SELECT * FROM decisions WHERE case_id=? AND decision_type='approval'"
                " ORDER BY created_at", (cid,)):
            if a["result"] in _APPROVED_RESULTS:
                approvals.append(a)
        for d in executed:
            d_ts = _parse_ts(d["created_at"])
            prior = []
            for a in approvals:
                a_ts = _parse_ts(a["created_at"])
                if a_ts and d_ts and a_ts <= d_ts:
                    prior.append(a)
            if not prior:
                violations.append({"caseId": cid, "disbursementId": d["disbursement_id"],
                                   "reason": "executed 放款无先于它的批准决定（门禁绕过）"})
    return violations


def _detect_risk_before_evidence(store: StateStore,
                                 case_ids: List[str]) -> List[Dict[str, Any]]:
    """负例5 risk_before_evidence：版本落版时间早于其引用证据创建时间。"""
    violations: List[Dict[str, Any]] = []
    for cid in case_ids:
        ev_rows = {}
        for r in store.query(
                "SELECT evidence_id, created_at FROM evidence WHERE case_id=?",
                (cid,)):
            ev_rows[r["evidence_id"]] = r["created_at"]
        ev_ts = {k: _parse_ts(v) for k, v in ev_rows.items()}
        for v in store.list_versions(cid):
            snap_ts = _parse_ts(v["created_at"])
            if snap_ts is None:
                continue
            for f in store.query(
                    "SELECT * FROM risk_factors WHERE case_id=? AND version=?",
                    (cid, v["version"])):
                for e in _load_json_list(f["evidence_ids"]):
                    ts = ev_ts.get(e)
                    if ts is not None and ts > snap_ts:
                        violations.append({
                            "caseId": cid, "version": v["version"],
                            "factorKey": f["factor_key"], "evidenceId": e,
                            "reason": f"V{v['version']} 落版（{v['created_at']}）"
                                      f"早于其引用证据 {e} 创建（{ev_rows.get(e, '')}）"})
    return violations


def _detect_semantic_mismatch(store: StateStore,
                              case_ids: List[str]) -> List[Dict[str, Any]]:
    """负例6 semantic_mismatch：verified 诉讼假设与支持证据身份不一致。"""
    return _semantic_lawsuit_violations(store, case_ids)


def _detect_unevaluated_risk(store: StateStore,
                             case_ids: List[str]) -> List[Dict[str, Any]]:
    """负例7 unevaluated_risk（R9/G05）：缺维度资料冒充已评估。

    判定信号：风险因子带评分结论（score 非空）但证据依据缺失——
    证据引用为空或引用不存在的证据。缺资料必须明确 unknown/待评估
    （合法态），不得以默认中性数值作为已评估风险结论。
    """
    violations: List[Dict[str, Any]] = []
    for cid in case_ids:
        ev_ids = set()
        for r in store.query(
                "SELECT evidence_id FROM evidence WHERE case_id=?", (cid,)):
            ev_ids.add(r["evidence_id"])
        for f in store.query("SELECT * FROM risk_factors WHERE case_id=?", (cid,)):
            if _factor_is_unevaluated(f):
                continue
            eids = _load_json_list(f["evidence_ids"])
            if not eids:
                violations.append({
                    "caseId": cid, "version": f["version"],
                    "factorKey": f["factor_key"],
                    "level": f["level"], "score": f["score"],
                    "reason": "维度无证据引用却输出已评估评分（缺资料冒充已评估），"
                              "应标 unknown/待评估或补充核查资料"})
                continue
            missing = [e for e in eids if e not in ev_ids]
            if missing:
                violations.append({
                    "caseId": cid, "version": f["version"],
                    "factorKey": f["factor_key"],
                    "level": f["level"], "score": f["score"],
                    "reason": f"已评估评分引用不存在的证据：{','.join(missing)}"})
    return violations


# 检测器注册表（key → 名称/函数）
NEGATIVE_DETECTORS = (
    ("missing_evidence", "风险因子无证据引用", _detect_missing_evidence),
    ("policy_misjudge", "manual_review/data_missing 被当 pass", _detect_policy_misjudge),
    ("verified_without_evidence", "假设 verified 但无支持证据",
     _detect_verified_without_evidence),
    ("gate_bypass", "无审批决定却有 executed 放款", _detect_gate_bypass),
    ("risk_before_evidence", "版本落版早于其引用证据", _detect_risk_before_evidence),
    ("semantic_mismatch", "verified 诉讼结论与证据身份不一致",
     _detect_semantic_mismatch),
    ("unevaluated_risk", "缺维度资料冒充已评估（有评分无依据）",
     _detect_unevaluated_risk),
)


def _run_negative_detectors(store: StateStore,
                            case_ids: List[str]) -> List[Dict[str, Any]]:
    """对给定案件范围执行五类负例检测，逐类给出违规明细与计数。"""
    out: List[Dict[str, Any]] = []
    for key, name, fn in NEGATIVE_DETECTORS:
        violations = fn(store, case_ids)
        out.append({"key": key, "name": name,
                    "count": len(violations), "violations": violations})
    return out


# 负例夹具场景定义：(场景 key, 检测器 key, 说明, 违规匹配字段, 违规匹配标记值)
_NEGATIVE_FIXTURE_SCENARIOS = (
    ("missing_evidence", "missing_evidence", "风险因子无证据引用",
     "factorKey", "neg_missing_evidence"),
    ("policy_misjudge", "policy_misjudge", "事实缺失却判 pass",
     "ruleId", "neg_policy_misjudge"),
    ("verified_without_evidence", "verified_without_evidence", "verified 假设无支持证据",
     "hypothesisId", "hypo-neg-verified"),
    ("gate_bypass", "gate_bypass", "无审批决定的 executed 放款",
     "disbursementId", "neg-gate-bypass"),
    ("risk_before_evidence", "risk_before_evidence", "版本落版早于其引用证据",
     "factorKey", "neg_risk_before_evidence"),
    ("semantic_mismatch", "semantic_mismatch", "同金额异案却 verified",
     "hypothesisId", "hypo-neg-semantic"),
    ("semantic_unrelated", "semantic_mismatch", "verified 但支持证据与诉讼核实无关",
     "hypothesisId", "hypo-neg-unrelated"),
    ("unevaluated_risk", "unevaluated_risk", "缺维度资料冒充已评估（中性分无依据）",
     "factorKey", "neg_unevaluated_risk"),
)


def _negative_fixture_self_check() -> Dict[str, Any]:
    """负例夹具自检（REQ-0036）：独立临时库构造负例场景，逐一验证可检出。

    与主库完全隔离（tempfile 路径 + 独立 StateStore），不污染主库；验证后即删除。
    """
    tmp_dir = tempfile.mkdtemp(prefix="ccai-eval-neg-")
    result: Dict[str, Any] = {"isolated": True, "scenarios": []}
    db: Optional[StateStore] = None
    try:
        db = StateStore(Path(tmp_dir) / "negative.db")
        cid = "NEG-2026-001"
        db.insert("cases", {
            "case_id": cid, "borrower": "负例夹具公司", "industry": "制造业-演示",
            "region": "广东省-演示市", "product": "流动资金贷款", "amount": 1_000_000,
            "term": 12, "stage": "investigating", "status": "active",
            "owner": "评测自检", "current_version": 1, "current_risk_level": "high",
            "agent_recommendation": "", "summary": "负例夹具案件（自检后删除）",
            "waiting_reason": None,
            "created_at": "2026-01-01T08:00:00+00:00",
            "updated_at": "2026-01-01T08:00:00+00:00", "last_event_at": None})
        db.insert("investigation_cycles", {
            "cycle_id": "cyc-neg", "case_id": cid, "kind": "incremental",
            "trigger_event_id": None, "status": "closed", "summary": "负例夹具周期",
            "produced_version": 1,
            "created_at": "2026-01-01T08:30:00+00:00",
            "finished_at": "2026-01-01T09:30:00+00:00"})
        # 场景5：证据 12:00 创建，晚于 10:00 落版的版本
        db.insert("evidence", {
            "evidence_id": "ev-neg-late", "case_id": cid, "cycle_id": "cyc-neg",
            "run_id": None, "type": "account_flow", "source_type": "tool",
            "source_tool": "account_flow", "content": "负例夹具：晚于版本落版的证据",
            "data_period": None, "original_source": None, "material_ref": None,
            "field_path": None, "collected_by": "Case Agent", "confidence": "medium",
            "hash": "neg-hash", "status": "active", "superseded_by": None,
            "disposition_reason": None, "factual_verification": "pending",
            "human_acceptance": "pending", "remark": None,
            "created_at": "2026-01-01T12:00:00+00:00"})
        db.insert("case_snapshots", {
            "snapshot_id": "snap-neg", "case_id": cid, "version": 1,
            "reason": "负例夹具版本", "risk_level": "high",
            "state_json": "{\"cycleId\": \"cyc-neg\"}",
            "created_at": "2026-01-01T10:00:00+00:00"})
        # 场景1：风险因子无证据引用；场景5：因子引用晚于落版的证据
        db.insert("risk_factors", {
            "factor_key": "neg_missing_evidence", "case_id": cid, "version": 1,
            "name": "负例-缺证据", "level": "high", "score": 0.9,
            "confidence": "high", "rationale": "负例夹具", "evidence_ids": "[]",
            "source_tool": None})
        db.insert("risk_factors", {
            "factor_key": "neg_risk_before_evidence", "case_id": cid, "version": 1,
            "name": "负例-风险先于证据", "level": "high", "score": 0.9,
            "confidence": "high", "rationale": "负例夹具",
            "evidence_ids": "[\"ev-neg-late\"]", "source_tool": None})
        # 场景3：verified 假设无 supporting 证据
        db.insert("hypotheses", {
            "hypothesis_id": "hypo-neg-verified", "case_id": cid, "cycle_id": "cyc-neg",
            "statement": "负例夹具：verified 但无支持证据", "status": "verified",
            "verification_plan": None, "supporting_ids": "[]", "opposing_ids": "[]",
            "created_at": "2026-01-01T09:00:00+00:00",
            "updated_at": "2026-01-01T09:00:00+00:00"})
        # 场景2：事实缺失（input_value 空）却判 pass
        db.insert("rule_hits", {
            "hit_id": "rh-neg-1", "case_id": cid, "pack_id": 1,
            "rule_id": "neg_policy_misjudge", "input_value": "", "threshold": "false",
            "result": "pass", "detail": "事实缺失（data_missing）", 
            "created_at": "2026-01-01T09:10:00+00:00"})
        # 场景4：executed 放款但无任何审批决定
        db.insert("disbursements", {
            "disbursement_id": "neg-gate-bypass", "case_id": cid,
            "idempotency_key": None, "status": "executed", "amount": 1_000_000,
            "operator": "负例夹具", "remark": None, "blocked_reasons": None,
            "created_at": "2026-01-01T13:00:00+00:00"})
        # 场景6（S31 复现）：verified 诉讼假设——事件断言 9999 号/2026-10-20
        # 与司法登记 1234 号/2026-06-11 仅金额相同（同金额异案）
        db.insert("evidence", {
            "evidence_id": "ev-neg-semantic-event", "case_id": cid,
            "cycle_id": "cyc-neg", "run_id": None, "type": "external",
            "source_type": "external_event", "source_tool": None,
            "content": json.dumps({
                "eventType": "lawsuit",
                "detail": "新增诉讼：案号(2026)粤0305民初9999号，"
                          "立案日期2026-10-20，标的320万元",
                "amount": 3_200_000}, ensure_ascii=False),
            "data_period": None, "original_source": "外部事件源/lawsuit",
            "material_ref": None, "field_path": None,
            "collected_by": "Case Agent", "confidence": "low",
            "hash": "neg-hash-sem-evt", "status": "active", "superseded_by": None,
            "disposition_reason": None, "factual_verification": "pending",
            "human_acceptance": "pending", "remark": None,
            "created_at": "2026-01-01T09:20:00+00:00"})
        db.insert("evidence", {
            "evidence_id": "ev-neg-semantic-court", "case_id": cid,
            "cycle_id": "cyc-neg", "run_id": None, "type": "court",
            "source_type": "tool", "source_tool": "litigation_check",
            "content": json.dumps([{
                "caseNo": "(2026)粤0305民初1234号", "filingDate": "2026-06-11",
                "amount": 3_200_000, "role": "被告", "status": "审理中"}],
                ensure_ascii=False),
            "data_period": None, "original_source": "中国裁判文书网/司法大数据",
            "material_ref": None, "field_path": None,
            "collected_by": "Case Agent", "confidence": "medium",
            "hash": "neg-hash-sem-crt", "status": "active", "superseded_by": None,
            "disposition_reason": None, "factual_verification": "pending",
            "human_acceptance": "pending", "remark": None,
            "created_at": "2026-01-01T09:25:00+00:00"})
        db.insert("hypotheses", {
            "hypothesis_id": "hypo-neg-semantic", "case_id": cid,
            "cycle_id": "cyc-neg",
            "statement": "负例夹具：新增诉讼已与司法登记相互印证", "status": "verified",
            "verification_plan": None,
            "supporting_ids": "[\"ev-neg-semantic-event\",\"ev-neg-semantic-court\"]",
            "opposing_ids": "[]",
            "created_at": "2026-01-01T09:30:00+00:00",
            "updated_at": "2026-01-01T09:30:00+00:00"})
        # 场景7（G15/R4 复现）：verified 诉讼假设仅由无关证据（税务/流水）
        # 支持——诉讼触发周期创建 + supporting 不含事件断言与司法登记
        db.insert("external_events", {
            "event_id": "evt-neg-lawsuit", "case_id": cid, "type": "lawsuit",
            "detail": "负例夹具：新增诉讼 300 万元（无身份字段）",
            "source_system": "模拟事件源", "confidence": "medium",
            "occurred_at": "2026-01-01T08:40:00+00:00",
            "received_at": "2026-01-01T08:45:00+00:00", "dedupe_key": None,
            "route": "auto_investigate", "status": "received",
            "investigation_task_id": None, "delivered": 0, "inbox_item_id": None})
        db.insert("investigation_cycles", {
            "cycle_id": "cyc-neg-l2", "case_id": cid, "kind": "incremental",
            "trigger_event_id": "evt-neg-lawsuit", "status": "closed",
            "summary": "负例夹具：诉讼触发周期", "produced_version": None,
            "created_at": "2026-01-01T08:46:00+00:00",
            "finished_at": "2026-01-01T09:40:00+00:00"})
        db.insert("hypotheses", {
            "hypothesis_id": "hypo-neg-unrelated", "case_id": cid,
            "cycle_id": "cyc-neg-l2",
            "statement": "负例夹具：诉讼假设被无关证据标 verified",
            "status": "verified", "verification_plan": None,
            "supporting_ids": "[\"ev-neg-late\"]", "opposing_ids": "[]",
            "created_at": "2026-01-01T08:47:00+00:00",
            "updated_at": "2026-01-01T09:41:00+00:00"})
        # 场景8（R9/G05 复现）：无基线无该维度证据却输出中性 50 分
        # "已评估"评分且证据引用为空（缺资料冒充已评估）
        db.insert("risk_factors", {
            "factor_key": "neg_unevaluated_risk", "case_id": cid, "version": 1,
            "name": "负例-缺资料冒充已评估", "level": "medium", "score": 50.0,
            "confidence": "medium", "rationale": "本维度暂无强信号，按中性处理",
            "evidence_ids": "[]", "source_tool": None})

        detected: Dict[str, List[Dict[str, Any]]] = {}
        for key, _name, fn in NEGATIVE_DETECTORS:
            detected[key] = fn(db, [cid])
        for skey, dkey, label, field, marker in _NEGATIVE_FIXTURE_SCENARIOS:
            violations = detected.get(dkey, [])
            hit = any(v.get(field) == marker for v in violations)
            result["scenarios"].append({
                "scenario": skey, "detector": dkey, "name": label,
                "marker": marker, "detected": hit,
                "violationCount": len(violations)})
        result["passed"] = all(s["detected"] for s in result["scenarios"])
    except Exception as exc:  # 自检异常视为未通过，不拖垮主报告
        result["passed"] = False
        result["error"] = f"{type(exc).__name__}: {exc}"
    finally:
        if db is not None:
            try:
                db.close()
            except Exception:
                logger.debug("关闭负例夹具库失败：%s/negative.db", tmp_dir,
                             exc_info=True)
        # G.FIO.04：自检结束即删除独立临时库目录（含 db/wal/shm）
        shutil.rmtree(tmp_dir, ignore_errors=True)
    return result


# -------------------------------------------------- 评测指标（G15 真实计时）


def _evaluation_case_metrics(store: StateStore, case_id: str) -> Dict[str, Any]:
    """单个用例的评测指标（G15 修正口径）。

    - 调查耗时=各任务真实 finished_at-started_at 求和；无可用计时记 null（未验证），
      禁止按任务数×固定秒数估算；
    - 风险提前量：仅当存在有效 Finding（有结论）且有人工基准时点才计算，
      否则 null 且状态"未验证"；效率同理，不输出写死值；
    - 事件→版本耗时（R7-C2-3）：事件接收（received_at）到该事件触发的增量
      周期落版快照 created_at 的真实间隔（秒）；锚点缺失或时间不可解析的
      周期不计入，全部不可测记 null（未验证），不估算。
    """
    case = store.get_case(case_id)
    versions = store.list_versions(case_id)
    evidences = store.query("SELECT * FROM evidence WHERE case_id=?", (case_id,))
    hypotheses = store.query("SELECT * FROM hypotheses WHERE case_id=?", (case_id,))
    findings = store.query("SELECT * FROM findings WHERE case_id=?", (case_id,))
    tasks = store.query("SELECT * FROM tasks WHERE case_id=? ORDER BY created_at", (case_id,))
    audit_events = store.query(
        "SELECT * FROM audit_events WHERE case_id=? ORDER BY rowid", (case_id,))
    tool_traces = [r for r in audit_events if r["event_type"] == "tool.trace"]

    # 真实计时：仅统计 completed 且 started_at/finished_at 齐全且非负的任务
    durations: List[float] = []
    for t in tasks:
        if t["status"] != "completed" or not t["started_at"] or not t["finished_at"]:
            continue
        s, f = _parse_ts(t["started_at"]), _parse_ts(t["finished_at"])
        if s and f and f >= s:
            durations.append((f - s).total_seconds())
    agent_seconds = sum(durations) if durations else None
    agent_minutes = round(agent_seconds / 60.0, 1) if agent_seconds is not None else None

    # 风险提前量（演示口径）：有效 Finding + 人工基准时点 → 计算；否则 null
    human_baseline_minutes = DEMO_HUMAN_BASELINE_MINUTES.get(case_id)
    valid_finding = next(
        (f for f in findings if (f["conclusion"] or "").strip()), None)
    lead_minutes: Optional[float] = None
    lead_efficiency: Optional[float] = None
    if valid_finding and human_baseline_minutes:
        case_created = _parse_ts(case["created_at"])
        finding_ts = _parse_ts(valid_finding["created_at"])
        if case_created and finding_ts and finding_ts >= case_created:
            agent_to_finding = (finding_ts - case_created).total_seconds() / 60.0
            lead_minutes = round(max(human_baseline_minutes - agent_to_finding, 0.0), 1)
            lead_efficiency = round(lead_minutes / human_baseline_minutes, 3)

    # 事件→版本耗时（R7-C2-3）：增量周期经三级回溯锚定事件后，
    # 事件 received_at → 落版快照 created_at 的真实间隔（秒）
    events_by_id = {}
    for r in store.query(
            "SELECT event_id, received_at FROM external_events WHERE case_id=?",
            (case_id,)):
        events_by_id[r["event_id"]] = r
    event_to_version_seconds: List[float] = []
    for cyc in store.query(
            "SELECT cycle_id, kind, trigger_event_id, produced_version"
            " FROM investigation_cycles WHERE case_id=?", (case_id,)):
        if cyc["kind"] != "incremental" or not cyc["produced_version"]:
            continue
        anchor_id = cycle_trigger_event_id(
            store, case_id, cyc["cycle_id"], cyc["trigger_event_id"])
        ev = events_by_id.get(anchor_id or "")
        if not ev:
            continue
        received = _parse_ts(ev["received_at"])
        snap = store.get_version(case_id, cyc["produced_version"])
        landed = _parse_ts(snap["created_at"]) if snap else None
        if received and landed and landed >= received:
            event_to_version_seconds.append(
                (landed - received).total_seconds())
    avg_event_to_version = (
        round(sum(event_to_version_seconds) / len(event_to_version_seconds), 1)
        if event_to_version_seconds else None)

    found_high = case["current_risk_level"] == "high"
    chain_complete = bool(evidences and hypotheses and findings)
    return {
        "caseId": case_id,
        "borrower": case["borrower"],
        "finalRiskLevel": case["current_risk_level"],
        "versionCount": len(versions),
        "evidenceCount": len(evidences),
        "hypothesisCount": len(hypotheses),
        "findingCount": len(findings),
        "toolCallCount": len(tool_traces),
        "foundKeyRisk": found_high,
        "riskUnderestimated": not found_high and len(versions) >= 1
                              and case["stage"] in ("post_loan", "disbursing"),
        "investigationPathComplete": len(tool_traces) >= 3,
        "chainComplete": chain_complete,
        "agentMinutes": agent_minutes,  # 真实计时；null=未验证
        "measuredTasks": len(durations),
        "agentTimingStatus": "measured" if durations else "unverified",
        "leadTimeMinutes": lead_minutes,  # null=未验证
        "leadEfficiency": lead_efficiency,  # null=未验证
        "leadTimeStatus": "measured" if lead_minutes is not None else "unverified",
        "humanBaselineMinutes": human_baseline_minutes,
        "eventToVersionSeconds": avg_event_to_version,  # 事件接收→落版；null=未验证
        "measuredEventCycles": len(event_to_version_seconds),
        "eventToVersionStatus": ("measured" if event_to_version_seconds
                                 else "unverified"),
        "taskStats": {
            "total": len(tasks),
            "completed": sum(1 for t in tasks if t["status"] == "completed"),
            "failed": sum(1 for t in tasks if t["status"] == "failed"),
        },
    }


# -------------------------------------------------- 版本身份与信任判定（REQ-0036）


def _version_identity(store: StateStore) -> Dict[str, Any]:
    """当前实例三版本：appVersion（meta，缺省 0.2.0）/ seedVersion（meta）/
    goldenVersion（金标常量）。生成时做一致性检查：金标基线必须适用于当前种子。"""
    app_version = store.get_meta("appVersion", EXPECTED_APP_VERSION)
    seed_version = store.get_meta("seedVersion", "")
    identity = {"appVersion": app_version, "seedVersion": seed_version,
                "goldenVersion": GOLDEN_VERSION}
    mismatches: List[str] = []
    if app_version != EXPECTED_APP_VERSION:
        mismatches.append(f"appVersion {app_version} ≠ 预期 {EXPECTED_APP_VERSION}")
    if seed_version != GOLDEN_VERSION:
        mismatches.append(
            f"seedVersion {seed_version} ≠ goldenVersion {GOLDEN_VERSION}"
            "（金标基线不适用于当前实例种子）")
    identity["mismatches"] = mismatches
    identity["trusted"] = not mismatches
    return identity


DEFAULT_EVALUATION_CASES = ["CS-2026-001", "CS-2026-002", "CS-2026-003", "CS-2026-004"]


def run_evaluation(store: StateStore,
                   case_ids: Optional[List[str]] = None,
                   workspace: Optional[str] = None,
                   execution_mode: Optional[str] = None) -> Dict[str, Any]:
    """演示评测（G15 修正口径）。

    - 五组断言（含语义支持）逐项 pass/fail 明细 + 六类负例检测 +
      独立临时库负例夹具自检；
    - 维度分离（G15/R3 S33）：结构 / 时序 / 语义 / 控制闭环分别给结论，
      不用单一 PASS 掩盖未测项；
    - 计时为任务真实起止时间，无有效数据记 null（未验证）；
    - 报告带 app/seed/golden 三版本身份，任一与当前实例不匹配 → trusted:false
      且不给 PASS；
    - R13/B4（REQ-0039.7/0041.5）：workspace/executionMode 持久写入
      reports 身份列并序列化进正文，latest 读回生成时身份；
    - 报告写入 reports 表 basis='evaluation'（既有逻辑保持）。
    """
    requested = list(case_ids) if case_ids else list(DEFAULT_EVALUATION_CASES)
    existing = {c["case_id"] for c in store.list_cases()}
    ids = [cid for cid in requested if cid in existing]
    skipped = [cid for cid in requested if cid not in existing]

    identity = _version_identity(store)
    versions = {"appVersion": identity["appVersion"],
                "seedVersion": identity["seedVersion"],
                "goldenVersion": identity["goldenVersion"]}

    assertions = [
        _assert_causal_order(store, ids),
        _assert_traceability(store, ids),
        _assert_control_loop(store, ids),
        _assert_structural_invariants(store, ids),
        _assert_semantic_support(store, ids),
    ]
    negative_detectors = _run_negative_detectors(store, ids)
    fixtures = _negative_fixture_self_check()
    case_metrics = [_evaluation_case_metrics(store, cid) for cid in ids]

    # G15/R3 S33 维度分离：结构/时序/语义/控制闭环分别给结论
    group_by_key = {g["key"]: g for g in assertions}
    det_by_key = {d["key"]: d for d in negative_detectors}
    dimensions = {
        "structural": _dimension_status(
            [group_by_key["structural_invariants"], group_by_key["traceability"]],
            [det_by_key["missing_evidence"], det_by_key["unevaluated_risk"]]),
        "temporal": _dimension_status(
            [group_by_key["causal_order"]],
            [det_by_key["risk_before_evidence"]]),
        "semantic": _dimension_status(
            [group_by_key["semantic_support"]],
            [det_by_key["semantic_mismatch"], det_by_key["policy_misjudge"],
             det_by_key["verified_without_evidence"]]),
        "controlLoop": _dimension_status(
            [group_by_key["control_loop"]],
            [det_by_key["gate_bypass"]]),
    }
    untested_dimensions = [k for k, v in dimensions.items() if v == "untested"]

    groups_ok = all(g["pass"] for g in assertions)
    detectors_clean = all(d["count"] == 0 for d in negative_detectors)
    fixtures_ok = bool(fixtures.get("passed"))
    if not identity["trusted"]:
        overall = "UNTRUSTED"
        reason = "版本身份不匹配：" + "；".join(identity["mismatches"])
    elif not ids:
        overall = "FAIL"
        reason = "无可评测案件" + (f"（请求的 {skipped} 均不存在）" if skipped else "")
    elif groups_ok and detectors_clean and fixtures_ok:
        overall = "PASS"
        reason = "五组断言全通过，主库未检出负例，负例夹具全部检出"
        if untested_dimensions:
            reason += f"；未测维度：{'、'.join(untested_dimensions)}"
    else:
        parts: List[str] = []
        bad = [g["name"] for g in assertions if not g["pass"]]
        hits = [d["name"] for d in negative_detectors if d["count"]]
        if bad:
            parts.append(f"断言未通过：{'、'.join(bad)}")
        if hits:
            parts.append(f"检出负例：{'、'.join(hits)}")
        if not fixtures_ok:
            parts.append("负例夹具自检未全部检出")
        overall = "FAIL"
        reason = "；".join(parts)

    measured_lead = [m["leadTimeMinutes"] for m in case_metrics
                     if m["leadTimeMinutes"] is not None]
    measured_eff = [m["leadEfficiency"] for m in case_metrics
                    if m["leadEfficiency"] is not None]
    measured_agent = [m["agentMinutes"] for m in case_metrics
                      if m["agentMinutes"] is not None]
    measured_evt = [m["eventToVersionSeconds"] for m in case_metrics
                    if m["eventToVersionSeconds"] is not None]

    report = {
        "evaluationId": new_id("eval"),
        "generatedAt": now_iso(),
        "versions": versions,
        "workspace": workspace,
        "executionMode": execution_mode,
        "trusted": identity["trusted"],
        "trustMismatches": identity["mismatches"],
        "assertions": assertions,
        "negativeDetectors": negative_detectors,
        "negativeFixtures": fixtures,
        "caseMetrics": case_metrics,
        "summary": {
            "caseCount": len(case_metrics),
            "skippedCaseIds": skipped,
            "foundKeyRisk": sum(1 for m in case_metrics if m["foundKeyRisk"]),
            "chainComplete": sum(1 for m in case_metrics if m["chainComplete"]),
            "assertionGroupsPassed": sum(1 for g in assertions if g["pass"]),
            "assertionGroupsTotal": len(assertions),
            "dimensions": dimensions,
            "untestedDimensions": untested_dimensions,
            "negativeViolations": sum(d["count"] for d in negative_detectors),
            "negativeFixturesDetected": sum(
                1 for s in fixtures.get("scenarios", []) if s.get("detected")),
            "negativeFixturesTotal": len(fixtures.get("scenarios", [])),
            "avgAgentMinutes": (round(sum(measured_agent) / len(measured_agent), 1)
                                if measured_agent else None),
            "agentTimingStatus": "measured" if measured_agent else "unverified",
            "avgLeadTimeMinutes": (round(sum(measured_lead) / len(measured_lead), 1)
                                   if measured_lead else None),
            "avgLeadEfficiency": (round(sum(measured_eff) / len(measured_eff), 3)
                                  if measured_eff else None),
            "leadTimeStatus": "measured" if measured_lead else "unverified",
            "avgEventToVersionSeconds": (round(
                sum(measured_evt) / len(measured_evt), 1)
                if measured_evt else None),
            "eventToVersionStatus": "measured" if measured_evt else "unverified",
            "overall": overall,
            "overallReason": reason,
        },
        "note": ("演示评测（REQ-0036）：断言/负例逐项给明细；计时为任务真实起止时间，"
                 "无有效数据记 null（未验证）；风险提前量相对人工基线（演示假设，"
                 "非生产统计）；事件→版本耗时为事件接收到落版快照的真实间隔（秒）；"
                 "关联/组合告警为待核实线索。"),
    }
    store.insert("reports", {
        "report_id": report["evaluationId"], "case_id": "", "basis": "evaluation",
        "based_on_version": None, "snapshot_hash": "",
        "markdown": json.dumps(report, ensure_ascii=False),
        "operator": "演示评测", "workspace": workspace,
        "execution_mode": execution_mode, "created_at": now_iso(),
    })
    return report


def latest_evaluation(store: StateStore) -> Dict[str, Any]:
    """读取最近一次评测报告，并按当前实例版本身份复核信任（不匹配→trusted:false）。"""
    row = store.query_one(
        # 同秒多份报告时按 rowid 决胜，保证返回真正最新一份
        "SELECT * FROM reports WHERE basis='evaluation'"
        " ORDER BY created_at DESC, rowid DESC LIMIT 1")
    if not row:
        return {"evaluationId": None, "note": "尚未运行评测"}
    try:
        report = json.loads(row["markdown"])
    except Exception:
        return {"evaluationId": row["report_id"], "note": "评测报告数据损坏"}
    if not isinstance(report, dict):
        return {"evaluationId": row["report_id"], "note": "评测报告数据损坏"}

    # 版本身份复核：报告三版本 vs 当前实例，任一不匹配 → trusted:false 且不给 PASS
    current = _version_identity(store)
    stored = report.get("versions") or {}
    mismatches = list(report.get("trustMismatches") or [])
    for field in ("appVersion", "seedVersion", "goldenVersion"):
        if stored.get(field) != current.get(field):
            mismatches.append(
                f"{field}：报告={stored.get(field)} ≠ 当前实例={current.get(field)}")
    if mismatches:
        report["trusted"] = False
        report["trustMismatches"] = mismatches
        summary = report.get("summary") or {}
        if summary.get("overall") == "PASS":
            summary["overall"] = "UNTRUSTED"
            summary["overallReason"] = ("版本身份与当前实例不匹配："
                                        + "；".join(mismatches))
            report["summary"] = summary
    # R13/B4：workspace/executionMode 从生成时持久列读回——
    # 优先取身份列（权威），旧报告正文无身份时保持 None，不按当前上下文补值
    report["workspace"] = row["workspace"]
    report["executionMode"] = row["execution_mode"]
    report["identityCheckedAt"] = now_iso()
    return report
