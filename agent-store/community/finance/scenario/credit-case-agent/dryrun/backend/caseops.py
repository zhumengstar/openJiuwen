# -*- coding: utf-8 -*-
"""案件运营操作：证据生命周期（REQ-0030）、审查报告（REQ-0031）、历史重查（REQ-0032）。

证据生命周期：active → superseded | invalidated，终态不可复活；
superseded 必须引用同案另一条有效后继证据；factualVerification 与
humanAcceptance 两个维度分别记录，工具完成不能自动写为人工确认。

报告是已有状态的投影，不触发调查/审批/新版本；从历史版本生成时不混入
当前事实（关联对象按快照时间截取）。

重查以历史快照为基线创建新周期与任务，落新版本 Vn，原版本全部保留。
"""
from __future__ import annotations

import hashlib
import json
import logging
from dataclasses import dataclass
from typing import Any, Callable, Dict, List, Optional

from state_store import StateStore, new_id, now_iso
from approval import consistency_check

logger = logging.getLogger(__name__)

TERMINAL_EVIDENCE_STATUS = ("superseded", "invalidated")
FACTUAL_RESULTS = ("pending", "verified", "unverified", "failed")
ACCEPTANCE_RESULTS = ("pending", "accepted", "rejected")


def _load_list(raw: Optional[str]) -> List[Any]:
    if not raw:
        return []
    try:
        return json.loads(raw)
    except Exception:
        return []


# ---------------------------------------------------------------- 证据生命周期

def update_evidence_status(store: StateStore, case_id: str, evidence_id: str,
                           payload: Dict[str, Any]) -> Dict[str, Any]:
    """证据生命周期与双维度验收（REQ-0030）。

    - action=supersede：要求 successorId（同案另一条 active 证据）
    - action=invalidate：要求 reason，终态不可复活
    - factualVerification / humanAcceptance：分别更新对应维度
    """
    ev = store.query_one(
        "SELECT * FROM evidence WHERE case_id=? AND evidence_id=?",
        (case_id, evidence_id))
    if not ev:
        raise KeyError(evidence_id)

    action = (payload.get("action") or "").strip()
    operator = (payload.get("operator") or "信贷调查岗").strip()
    reason = (payload.get("reason") or "").strip()
    updates: Dict[str, Any] = {}

    if action == "supersede":
        if ev["status"] in TERMINAL_EVIDENCE_STATUS:
            raise ValueError(f"证据已是终态 {ev['status']}，不可再次处置")
        successor_id = (payload.get("successorId") or "").strip()
        if not successor_id:
            raise ValueError("successorId required（覆盖必须引用后继证据）")
        succ = store.query_one(
            "SELECT * FROM evidence WHERE case_id=? AND evidence_id=?",
            (case_id, successor_id))
        if not succ:
            raise ValueError("后继证据不存在或跨案非法")
        if succ["status"] != "active":
            raise ValueError(f"后继证据状态为 {succ['status']}，必须为有效证据")
        if successor_id == evidence_id:
            raise ValueError("不能引用自身作为后继证据")
        if not reason:
            raise ValueError("reason required（覆盖理由必填）")
        updates.update(status="superseded", superseded_by=successor_id,
                       disposition_reason=reason)
    elif action == "invalidate":
        if ev["status"] in TERMINAL_EVIDENCE_STATUS:
            raise ValueError(f"证据已是终态 {ev['status']}，不可再次处置")
        if not reason:
            raise ValueError("reason required（作废理由必填）")
        updates.update(status="invalidated", disposition_reason=reason)
    elif action:
        raise ValueError("action must be supersede|invalidate")

    fv = payload.get("factualVerification")
    if fv is not None:
        if fv not in FACTUAL_RESULTS:
            raise ValueError(f"factualVerification must be one of {FACTUAL_RESULTS}")
        updates["factual_verification"] = fv
    ha = payload.get("humanAcceptance")
    if ha is not None:
        if ha not in ACCEPTANCE_RESULTS:
            raise ValueError(f"humanAcceptance must be one of {ACCEPTANCE_RESULTS}")
        if ha != "pending" and not reason and not payload.get("remark"):
            raise ValueError("人工验收需填写理由或备注")
        updates["human_acceptance"] = ha
    if payload.get("remark"):
        updates["remark"] = payload["remark"]

    if not updates:
        raise ValueError("无有效处置字段：需 action / factualVerification / humanAcceptance")

    updates["collected_by"] = ev["collected_by"]
    store.update_row("evidence", "evidence_id", evidence_id, **updates)

    # 受影响结论（引用该证据的假设与发现）记入审计，不静默抹历史
    affected_hyps = []
    for r in store.query(
            "SELECT * FROM hypotheses WHERE case_id=?", (case_id,)):
        if (evidence_id in _load_list(r["supporting_ids"])
                or evidence_id in _load_list(r["opposing_ids"])):
            affected_hyps.append(r["hypothesis_id"])
    affected_findings = []
    for r in store.query(
            "SELECT * FROM findings WHERE case_id=?", (case_id,)):
        if evidence_id in _load_list(r["evidence_ids"]):
            affected_findings.append(r["finding_id"])

    store.audit(case_id, "evidence.status_changed", payload={
        "evidenceId": evidence_id, "action": action or "dimension_update",
        "from": ev["status"], "to": updates.get("status", ev["status"]),
        "successorId": updates.get("superseded_by"),
        "factualVerification": updates.get("factual_verification", ev["factual_verification"]),
        "humanAcceptance": updates.get("human_acceptance", ev["human_acceptance"]),
        "reason": reason, "operator": operator,
        "affectedHypotheses": affected_hyps,
        "affectedFindings": affected_findings,
        "needsRecheck": bool(affected_findings or affected_hyps),
    })
    out = store.query_one(
        "SELECT * FROM evidence WHERE evidence_id=?", (evidence_id,))
    return {
        "evidenceId": evidence_id,
        "status": out["status"],
        "supersededBy": out["superseded_by"],
        "factualVerification": out["factual_verification"],
        "humanAcceptance": out["human_acceptance"],
        "affectedHypotheses": affected_hyps,
        "affectedFindings": affected_findings,
        "needsRecheck": bool(affected_findings or affected_hyps),
    }


# ---------------------------------------------------------------- 审查报告

def _snapshot_hash(data: Dict[str, Any]) -> str:
    raw = json.dumps(data, ensure_ascii=False, sort_keys=True)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:16]


def _project_evidence_status(store: StateStore, case_id: str,
                             evidence_rows: List[Dict[str, Any]],
                             cutoff: str,
                             snap_seq: int = 0) -> List[Dict[str, Any]]:
    """证据状态历史投影（G14/R3）：初始 active，重放 cutoff 前的
    evidence.status_changed 审计事件取最后 to；行当前为终态但无
    cutoff 内处置事件（处置发生在基准时点之后）→ 恢复 active。

    R45/G14/S15/S29：cutoff 判断升级为 (created_at, seq) <= (cutoff,
    snap_seq) 元组比较——同秒落版后发生的处置事件（seq > snap_seq）
    不再混入历史投影。
    """
    changes: Dict[str, str] = {}
    for r in store.query(
            "SELECT payload FROM audit_events"
            " WHERE case_id=? AND event_type='evidence.status_changed'"
            " AND (created_at<? OR (created_at=? AND seq<=?))"
            " ORDER BY created_at", (case_id, cutoff, cutoff, snap_seq)):
        try:
            p = json.loads(r["payload"])
        except Exception:
            logger.debug("解析 evidence.status_changed 审计负载失败，跳过该条",
                         exc_info=True)
            continue
        eid = p.get("evidenceId")
        if eid:
            changes[eid] = p.get("to") or "active"
    out: List[Dict[str, Any]] = []
    for e in evidence_rows:
        row = dict(e)
        if e["evidence_id"] in changes:
            row["status"] = changes[e["evidence_id"]]
        elif e["status"] in TERMINAL_EVIDENCE_STATUS:
            row["status"] = "active"
        out.append(row)
    return out


def _project_hypotheses(hypothesis_rows: List[Dict[str, Any]],
                        cutoff: str,
                        snap_seq: int = 0) -> List[Dict[str, Any]]:
    """假设状态历史投影（G14/R3）：updated_at 即状态生效时间，
    基准时点之后才更新过的回退初始态 pending。

    R45：同秒场景（updated_at == cutoff）按序判定为落版后更新 → 回退
    pending。R47：判定列改用 updated_seq（更新生效序）——seq 冻结为
    创建归属序后不再随更新变化，同秒更新既有假设时 (updated_at ==
    cutoff 且 updated_seq > snap_seq) → 回退 pending，成员资格由
    _cutoff_rows 按创建序判定不受影响（原假设不再被误剔出历史报告）。
    老库行 updated_seq=0：同秒判定 0 > snap_seq 恒假 → 退回旧语义，
    跨秒 updated_at > cutoff 路径不受影响。
    """
    out: List[Dict[str, Any]] = []
    for h in hypothesis_rows:
        row = dict(h)
        if cutoff and row["status"] != "pending":
            updated = row.get("updated_at") or ""
            after = (updated > cutoff) or (
                updated == cutoff and (row.get("updated_seq") or 0) > snap_seq)
            if after:
                row["status"] = "pending"
        out.append(row)
    return out


def _project_post_loan_status(store: StateStore, case_id: str,
                              action_rows: List[Dict[str, Any]],
                              cutoff: str,
                              snap_seq: int = 0) -> List[Dict[str, Any]]:
    """贷后处置状态历史投影（G14/R3 S15）：assigned/done 发生在基准
    时点之后的行回退 pending 并清空人工字段。同一历史基准重复生成
    报告时正文稳定，不混入后续处置结果。

    R45：同秒落版后的 assigned/completed（seq > snap_seq）回退 pending。
    """
    progressed: Dict[str, str] = {}
    for r in store.query(
            "SELECT event_type, payload FROM audit_events"
            " WHERE case_id=? AND event_type IN"
            " ('post_loan_action.assigned','post_loan_action.completed')"
            " AND (created_at<? OR (created_at=? AND seq<=?))"
            " ORDER BY created_at", (case_id, cutoff, cutoff, snap_seq)):
        try:
            p = json.loads(r["payload"])
        except Exception:
            logger.debug("解析贷后处置审计负载失败，跳过该条", exc_info=True)
            continue
        if p.get("actionId"):
            progressed[p["actionId"]] = (
                "done" if r["event_type"].endswith("completed") else "assigned")
    out: List[Dict[str, Any]] = []
    for a in action_rows:
        row = dict(a)
        target = progressed.get(row["action_id"])
        if row["status"] != target:
            row["status"] = target or "pending"
            if target != "done":
                row["completion_result"] = None
                row["completed_by"] = None
                row["completed_at"] = None
            if target is None:
                row["assignee"] = None
        out.append(row)
    return out


def _project_conditions(store: StateStore, case_id: str,
                        condition_rows: List[Dict[str, Any]],
                        cutoff: str,
                        snap_seq: int = 0) -> List[Dict[str, Any]]:
    """审批条件状态历史投影（G14/R3）：人工豁免发生在基准时点之后的
    条件回退 pending，豁免理由不混入历史报告。

    R45：同秒落版后的 condition.waived（seq > snap_seq）不混入。
    """
    waived = set()
    for r in store.query(
            "SELECT payload FROM audit_events"
            " WHERE case_id=? AND event_type='condition.waived'"
            " AND (created_at<? OR (created_at=? AND seq<=?))"
            " ORDER BY created_at", (case_id, cutoff, cutoff, snap_seq)):
        try:
            p = json.loads(r["payload"])
        except Exception:
            logger.debug("解析 condition.waived 审计负载失败，跳过该条",
                         exc_info=True)
            continue
        if p.get("conditionId"):
            waived.add(p["conditionId"])
    out: List[Dict[str, Any]] = []
    for c in condition_rows:
        row = dict(c)
        if row["status"] == "waived" and row["condition_id"] not in waived:
            row["status"] = "pending"
            row["waiver_reason"] = None
            row["waived_by"] = None
        out.append(row)
    return out


# ---------------------------------------------------------------- 报告证据可读投影
# R56-UI-READABILITY/A3：报告原先把结构化证据 JSON 先截断到 80 字，前端
# 无法解析只能显示机器内容。这里先按证据类型生成业务摘要，再做长度控制。

_EVIDENCE_TYPE_TEXT = {
    "financial": "财报分析", "account_flow": "账户流水", "court": "司法记录",
    "news": "行业舆情", "credit_report": "征信报告", "tax": "税务数据",
    "field_visit": "实地走访", "material": "信贷材料", "cross_case": "跨案线索",
    "repayment": "偿债能力", "related_party": "关联方", "collateral": "担保物",
    "policy": "政策合规", "contract": "合同要素", "external": "外部事件",
    "supply_chain": "供应链",
}
_EVIDENCE_STATUS_TEXT = {
    "active": "有效", "superseded": "已覆盖", "invalidated": "已作废",
}
_REPORT_KEY_TEXT = {
    "revenue_2023": "2023年营业收入", "revenue_2024": "2024年营业收入",
    "revenue_2025": "2025年营业收入", "revenue_yoy_2025": "2025年营收同比",
    "revenue_growth_total_3y": "三年累计增长", "revenue_cagr_3y": "三年复合增速",
    "ocf_2025": "2025年经营现金流", "debt_ratio": "资产负债率",
    "gross_margin": "毛利率", "gross_margin_prev": "上年毛利率",
    "ar_turnover_days": "应收周转天数", "ar_turnover_prev": "上年应收周转天数",
    "inventory_turnover_days": "存货周转天数",
    "inventory_turnover_prev": "上年存货周转天数",
    "ebitda": "EBITDA", "interest_coverage": "利息保障倍数",
    "short_term_debt": "短期债务", "cash_balance": "现金余额",
    "cash_to_short_debt": "现金短债比", "cash_balance_end": "期末现金余额",
    "next_payment_due": "下一期还款日", "next_payment_amount": "下一期还款金额",
    "related_party_transfer": "关联方往来金额",
    "relatedPartyRatio": "关联方交易占比", "top_counterparty_share": "最大对手方占比",
    "guarantees_out": "对外担保余额", "rating": "外部评级",
    "overdue_24m": "24个月内逾期次数", "overdue_max_days": "最长逾期天数",
    "query_count_3m": "近3个月查询次数", "total_liabilities": "总负债",
    "contract_no": "合同编号", "covenant_breaches": "合同违约事项",
    "key_clauses": "关键条款", "total_clauses": "条款总数",
    "industry_policy": "行业政策", "regulatory_penalties": "监管处罚",
    "green_finance": "绿色金融要求", "compliance_flags": "合规提示",
}


def _fmt_money(v: Any) -> str:
    try:
        n = float(v)
    except (TypeError, ValueError):
        return str(v)
    if abs(n) >= 1e8:
        return f"{n / 1e8:,.2f}".rstrip("0").rstrip(".") + " 亿元"
    if abs(n) >= 1e4:
        return f"{n / 1e4:,.1f}".rstrip("0").rstrip(".") + " 万元"
    return f"{n:,.0f} 元"


def _fmt_pct(v: Any, digits: int = 2) -> str:
    try:
        n = float(v)
    except (TypeError, ValueError):
        return str(v)
    return f"{n * 100:,.{digits}f}".rstrip("0").rstrip(".") + "%"


def _penalty_text(p: Any) -> str:
    """监管处罚条目 → 业务文本（R57/A2-A3）。

    内置样本为对象（日期/机构/原因/金额/状态），也兼容字符串条目；
    空对象给中性未知提示，不把机器结构写进报告。
    """
    if isinstance(p, dict):
        head_parts = []
        for x in (
            p.get("date") or p.get("penaltyDate") or "",
            p.get("authority") or "",
            p.get("reason") or "",
        ):
            if str(x).strip():
                head_parts.append(str(x).strip())
        head = " ".join(head_parts)
        tail_parts = []
        for x in (
            _fmt_money(p.get("amount")) if p.get("amount") is not None else "",
            str(p.get("status") or "").strip(),
        ):
            if x:
                tail_parts.append(x)
        tail = "，".join(tail_parts)
        if head:
            return f"{head}（{tail}）" if tail else head
        return tail or "未获取处罚详情"
    return str(p).strip() or "未获取处罚详情"


def _evidence_brief(type_: str, content: Any,
                    data_period: Optional[str] = None) -> str:
    """结构化证据 → 可读业务摘要（缺失字段不臆造，退化为原文）。"""
    raw = str(content or "")
    try:
        data = json.loads(raw)
    except Exception:
        return raw[:200]
    if not isinstance(data, (dict, list)):
        return raw[:200]
    parts: List[str] = []

    def add(label: str, value: Any) -> None:
        if value not in (None, ""):
            parts.append(f"{label} {value}")

    t = (type_ or "").lower()
    if t == "court":
        rows = data if isinstance(data, list) else (data.get("records") or [])
        if not rows:
            add("核查结果", (data.get("note") if isinstance(data, dict) else "")
                or "未检索到涉诉记录（核查已执行；是否完整尚未确认）")
        for r in rows[:3]:
            pieces = []
            for x in [
                f"案号 {r.get('caseNo') or '未获取'}",
                f"角色 {r.get('role') or '未获取'}",
                f"标的 {_fmt_money(r.get('amount'))}" if r.get("amount") is not None else "",
                f"状态 {r.get('status') or '未获取'}",
                f"立案 {r.get('filingDate')}" if r.get("filingDate") else "",
                r.get("summary") or "",
            ]:
                if x:
                    pieces.append(x)
            add("诉讼", " · ".join(pieces))
    elif t == "financial":
        rev = [f"{k[-4:]}年 {_fmt_money(data[k])}"
               for k in ("revenue_2023", "revenue_2024", "revenue_2025")
               if data.get(k) is not None]
        if rev:
            add("营业收入", " → ".join(rev))
        if data.get("revenue_yoy_2025") is not None:
            add("2025年营收同比", _fmt_pct(data["revenue_yoy_2025"]))
        if data.get("ocf_2025") is not None:
            add("2025年经营现金流", _fmt_money(data["ocf_2025"]))
        if data.get("ar_turnover_days") is not None:
            add("应收周转", f"{data['ar_turnover_days']} 天")
        if data.get("inventory_turnover_days") is not None:
            add("存货周转", f"{data['inventory_turnover_days']} 天")
        if data.get("debt_ratio") is not None:
            add("资产负债率", _fmt_pct(data["debt_ratio"]))
        if data.get("gross_margin") is not None:
            add("毛利率", _fmt_pct(data["gross_margin"]))
    elif t == "tax":
        if data_period:
            add("期间", data_period)
        if data.get("declared_revenue_2025") is not None:
            add("申报口径收入", _fmt_money(data["declared_revenue_2025"]))
        if data.get("book_revenue_2025") is not None:
            add("账面营业收入", _fmt_money(data["book_revenue_2025"]))
        metrics = data.get("metrics") or {}
        gap = metrics.get("declaredVsBookGap") or {}
        gap_amount = gap.get("amount")
        if gap_amount is None and data.get("book_revenue_2025") is not None \
                and data.get("declared_revenue_2025") is not None:
            gap_amount = data["book_revenue_2025"] - data["declared_revenue_2025"]
        if gap_amount is not None:
            add("本期差额", _fmt_money(gap_amount))
        gap_ratio = gap.get("ratio", data.get("gap_ratio"))
        if gap_ratio is not None:
            add("差异率", _fmt_pct(gap_ratio))
        growth = metrics.get("declaredRevenueGrowth") or {}
        if growth:
            add("申报收入增速", _fmt_pct(growth["value"]) if growth.get("computable")
                else f"无法计算（{growth.get('reason') or '缺少上期同口径申报收入'}）")
        else:
            add("申报收入增速", "无法计算（未返回上期同口径申报收入）")
    elif t == "account_flow":
        period = data.get("period")
        if period:
            add("期间", f"{period}（{data.get('monthCount')} 个月）"
                if data.get("monthCount") else period)
        if data.get("inflow_total") is not None or data.get("outflow_total") is not None:
            add("流入/流出", f"{_fmt_money(data.get('inflow_total'))} / "
                             f"{_fmt_money(data.get('outflow_total'))}")
        if data.get("related_party_transfer") is not None:
            add("关联方往来", _fmt_money(data["related_party_transfer"]))
        if data.get("cash_balance_end") is not None:
            add("期末现金余额", _fmt_money(data["cash_balance_end"]))
        trips = data.get("rapid_round_trips") or []
        if trips:
            add("快进快出", f"{len(trips)} 笔")
        flags = data.get("flags") or []
        if flags:
            add("风险标记", flags[0])
    elif t == "repayment":
        for k in ("ebitda", "short_term_debt", "cash_balance", "next_payment_amount"):
            if data.get(k) is not None:
                add(_REPORT_KEY_TEXT[k], _fmt_money(data[k]))
        if data.get("interest_coverage") is not None:
            add("利息保障倍数", f"{data['interest_coverage']} 倍")
        if data.get("cash_to_short_debt") is not None:
            add("现金短债比", data["cash_to_short_debt"])
        if data.get("next_payment_due"):
            add("下一期还款日", data["next_payment_due"])
    elif t == "related_party":
        rel = data.get("related_transactions") or []
        if rel:
            rel_parts = []
            for r in rel[:3]:
                rel_parts.append(
                    f"{r.get('counterparty') or '—'} {_fmt_money(r.get('amount'))}")
            add("关联交易", "；".join(rel_parts))
        if data.get("guarantees_out") is not None:
            add("对外担保余额", _fmt_money(data["guarantees_out"]))
        circle = data.get("mutual_guarantee_circle") or []
        if circle:
            add("互保圈", "、".join(circle[:3]))
    elif t == "collateral":
        for c in (data.get("collaterals") or [])[:2]:
            collateral_parts = []
            for x in [
                c.get("type") or "", f"评估值 {_fmt_money(c.get('appraised_value'))}"
                if c.get("appraised_value") is not None else "",
                c.get("lien_status") or "",
            ]:
                if x:
                    collateral_parts.append(x)
            add("抵押物", " · ".join(collateral_parts))
        if data.get("note"):
            add("说明", data["note"])
    elif t == "credit_report":
        if data.get("rating"):
            add("外部评级", data["rating"])
        if data.get("overdue_24m") is not None:
            add("24个月内逾期", f"{data['overdue_24m']} 次")
        if data.get("guarantees_out") is not None:
            add("对外担保余额", _fmt_money(data["guarantees_out"]))
        if data.get("query_count_3m") is not None:
            add("近3个月查询次数", f"{data['query_count_3m']} 次")
    elif t == "contract":
        if data.get("contract_no"):
            add("合同编号", data["contract_no"])
        for clause in (data.get("key_clauses") or [])[:3]:
            add("关键条款", clause)
        if "covenant_breaches" in data:
            breaches = data.get("covenant_breaches") or []
            # R56/B1：空列表只表示未返回，不等于已确认无违约
            add("合同违约事项", "；".join(breaches) if breaches
                else "未返回违约事项（是否完整尚未确认）")
    elif t == "policy":
        if data.get("industry_policy"):
            add("行业政策", data["industry_policy"])
        penalties = data.get("regulatory_penalties") or []
        add("监管处罚", "；".join(_penalty_text(p) for p in penalties)
            if penalties else "未返回处罚记录")
        if data.get("green_finance"):
            add("绿色金融要求", data["green_finance"])
    elif t == "external":
        if data.get("detail"):
            add("事件详情", str(data["detail"])[:80])
        if data.get("amount") is not None:
            add("涉及金额", _fmt_money(data["amount"]))
    else:
        if isinstance(data, list):
            add("记录", f"{len(data)} 项")
        else:
            for k, v in list(data.items())[:6]:
                if isinstance(v, (dict, list, bool)) or v in (None, ""):
                    continue
                add(_REPORT_KEY_TEXT.get(k, k), _fmt_money(v)
                    if isinstance(v, (int, float)) and abs(float(v)) >= 1000 else v)
    if not parts:
        return raw[:200]
    text = "；".join(parts)
    return text[:300] + ("…" if len(text) > 300 else "")


@dataclass
class ReportBundle:
    """报告渲染输入的只读数据集合（收敛过长形参列表）。"""

    evidence: List[Dict[str, Any]]
    hypotheses: List[Dict[str, Any]]
    findings: List[Dict[str, Any]]
    rule_hits: List[Dict[str, Any]]
    decisions: List[Dict[str, Any]]
    conditions: List[Dict[str, Any]]
    contract: Optional[Dict[str, Any]]
    post_loan: List[Dict[str, Any]]


def _build_markdown(store: StateStore, case: Dict[str, Any],
                    risk: Dict[str, Any], factors: List[Dict[str, Any]],
                    bundle: ReportBundle,
                    stage: Optional[str] = None,
                    condition_statuses: Optional[Dict[str, str]] = None,
                    condition_notes: Optional[Dict[str, str]] = None) -> str:
    evidence = bundle.evidence
    hypotheses = bundle.hypotheses
    findings = bundle.findings
    rule_hits = bundle.rule_hits
    decisions = bundle.decisions
    conditions = bundle.conditions
    contract = bundle.contract
    post_loan = bundle.post_loan
    lines: List[str] = []
    lines.append(f"# 信贷案件审查报告 · {case['borrower']}")
    lines.append("")
    lines.append(f"- 案件编号：{case['case_id']}")
    lines.append(f"- 行业 / 区域 / 产品：{case['industry']} / {case['region']} / {case['product']}")
    lines.append(f"- 申请金额 / 期限：{case['amount']:,.0f} 元 / {case['term']} 个月")
    # 阶段投影（G14/R3）：version 基准用快照固化值，不读案件当前值
    lines.append(f"- 当前阶段：{stage if stage is not None else case['stage']}")
    lines.append("")
    lines.append("## 风险结论与七因子")
    lines.append(f"- 风险等级：{risk.get('riskLevel', 'unknown')}（V{risk.get('version', 0)}）")
    lines.append(f"- Agent 建议：{risk.get('agentRecommendation') or '—'}")
    lines.append(f"- 摘要：{risk.get('summary') or '—'}")
    for f in factors:
        if f.get("level") == "unknown" or f.get("score") is None:
            # R9/G05：未评估维度如实标注，不把缺资料伪装成已评估结论
            lines.append(f"- {f.get('name', f.get('factorKey', '?'))}：未评估"
                         f"｜{f.get('rationale', '')}")
        else:
            lines.append(f"- {f.get('name', f.get('factorKey', '?'))}：{f.get('level', '?')}"
                         f"｜{f.get('rationale', '')}")
    lines.append("")
    lines.append("## 证据 / 假设 / 发现")
    for e in evidence:
        # R56/A3：先由完整结构化内容生成业务摘要，再控制长度；
        # 类型/状态转中文，报告正文不再出现先截断的机器 JSON。
        brief = _evidence_brief(e["type"], e["content"], e.get("data_period"))
        lines.append(
            f"- 证据[{e['evidence_id']}] "
            f"{_EVIDENCE_TYPE_TEXT.get(e['type'], '业务证据')}"
            f"（{_EVIDENCE_STATUS_TEXT.get(e['status'], e['status'])}）：{brief}")
    for h in hypotheses:
        lines.append(f"- 假设[{h['hypothesis_id']}]（{h['status']}）：{h['statement'][:80]}")
    for fd in findings:
        lines.append(f"- 发现[{fd['finding_id']}]：{fd['conclusion'][:80]}")
    lines.append("")
    lines.append("## 政策命中")
    if rule_hits:
        for rh in rule_hits:
            lines.append(f"- {rh['rule_id']}：{rh['result']}（{rh['detail'] or ''}）")
    else:
        lines.append("- 无命中记录")
    lines.append("")
    lines.append("## 人工决定")
    if decisions:
        for d in decisions:
            lines.append(f"- {d['result']}（{d['human_actor'] or '—'}）：{d['rationale'] or ''}")
    else:
        lines.append("- 暂无人工决定")
    lines.append("")
    lines.append("## 审批条件与合同结果")
    if conditions:
        for c in conditions:
            st = (condition_statuses or {}).get(c["condition_id"]) or c["status"]
            note = (condition_notes or {}).get(c["condition_id"])
            lines.append(f"- {c['name']} {c['operator']} {c['threshold']}：{st}"
                         + (f"（{note}）" if note else ""))
    else:
        lines.append("- 无附加条件")
    if contract:
        lines.append(f"- 合同（rev.{contract.get('revision')}）：{contract.get('status')}")
    lines.append("")
    lines.append("## 贷后处置")
    if post_loan:
        for a in post_loan:
            lines.append(f"- {a.get('title', a.get('type', ''))}（{a.get('status', '')}）")
    else:
        lines.append("- 暂无贷后处置")
    lines.append("")
    return "\n".join(lines)


def generate_report(store: StateStore, case_id: str,
                    basis: str = "live", based_on_version: Optional[int] = None,
                    operator: str = "信贷调查岗",
                    workspace: Optional[str] = None,
                    execution_mode: Optional[str] = None) -> Dict[str, Any]:
    """生成审查报告（REQ-0031）：live 用当前状态，version 用历史快照。

    R13/B4（REQ-0039.7/0041.5）：生成时持久记录 workspace/execution_mode，
    列表/详情/导出读回生成时身份，不按读取时上下文临时补值。
    """
    case = store.get_case(case_id)
    if not case:
        raise KeyError(case_id)
    if basis not in ("live", "version"):
        raise ValueError("basis must be live|version")
    if basis == "live":
        version = case["current_version"]
        snap = None
    else:
        if based_on_version is None:
            raise ValueError("basedOnVersion required for version basis")
        snap = store.get_version(case_id, int(based_on_version))
        if not snap:
            raise KeyError(f"version {based_on_version} not found")
        version = int(based_on_version)

    # G14/R3 S29：live 报告是当前有效状态的投影，不设 cutoff——必须包含
    # 版本落定之后新建的合同修订、处置等当前事实；只有 version 基准
    # 按快照时间截取关联对象，不混入当前事实
    cutoff = snap["created_at"] if (basis == "version" and snap) else None
    # R45/G14/S15/S29：快照固化 snap_seq——同秒元组比较右端点。
    # 老库快照（迁移前落版）snap_seq=0：同秒行为退回旧语义（与该快照
    # 同秒的 seq>0 行会被剔除；迁移时点前的存量数据全为跨秒史实，
    # 不受影响），跨秒行为完全不变。
    snap_seq = int(snap.get("snap_seq") or 0) if (basis == "version" and snap) else 0

    def _cutoff_rows(sql: str, params: tuple) -> List[Dict[str, Any]]:
        """按快照时间截取关联对象（G14/R19 + R45 同秒序边界）。

        时间条件必须落在 WHERE 子句内：原实现把 AND created_at<=? 追加在
        ORDER BY 之后，SQLite 不报错但过滤条件失效，导致版本基准报告
        混入基准时间之后的事实（V2 核实、V3 诉讼、审批与贷后对象）。

        R45：比较升级为 (created_at, seq) <= (cutoff, snap_seq) 元组比较——
        created_at < cutoff（跨秒早于）→ 纳入；created_at = cutoff 且
        seq <= snap_seq（同秒落版前已写入）→ 纳入；同秒 seq > snap_seq
        （落版后新增）→ 剔除；created_at > cutoff → 剔除。
        """
        if cutoff:
            lowered = sql.upper()
            order_pos = lowered.find(" ORDER BY")
            cond = (" AND (created_at<? OR (created_at=? AND seq<=?))")
            new_params = (*params, cutoff, cutoff, snap_seq)
            if order_pos > 0:
                new_sql = sql[:order_pos] + cond + sql[order_pos:]
            else:
                new_sql = sql + cond
            rows = store.query(new_sql, new_params)
        else:
            rows = store.query(sql, params)
        return rows

    if basis == "version" and snap:
        state_json = snap["state"]
        # 阶段投影（G14/R3）：读快照固化的 caseStage；旧快照未固化时
        # 如实显示 —，不回读当前值混入新事实
        stage_label = state_json.get("caseStage") or "—"
        risk = {"riskLevel": snap["risk_level"], "version": version,
                # 快照固化的建议（G14/R19）：不得回读 case 当前值混入新事实；
                # 旧版本快照未固化时显示为空，而非当前值
                "agentRecommendation": state_json.get("agentRecommendation", ""),
                "summary": state_json.get("summary", "")}
        factors = state_json.get("factors", [])
    else:
        stage_label = case["stage"]
        risk = {"riskLevel": case["current_risk_level"], "version": version,
                "agentRecommendation": case["agent_recommendation"],
                "summary": case["summary"]}
        factors = store.current_factors(case_id)

    evidence = _cutoff_rows(
        "SELECT * FROM evidence WHERE case_id=? ORDER BY created_at", (case_id,))
    hypotheses = _cutoff_rows(
        "SELECT * FROM hypotheses WHERE case_id=? ORDER BY created_at", (case_id,))
    findings = _cutoff_rows(
        "SELECT * FROM findings WHERE case_id=? ORDER BY created_at", (case_id,))
    rule_hits = _cutoff_rows(
        "SELECT * FROM rule_hits WHERE case_id=? ORDER BY created_at", (case_id,))
    decisions = _cutoff_rows(
        "SELECT * FROM decisions WHERE case_id=? ORDER BY created_at", (case_id,))
    conditions = _cutoff_rows(
        "SELECT * FROM approval_conditions WHERE case_id=? ORDER BY created_at", (case_id,))
    post_loan = _cutoff_rows(
        "SELECT * FROM post_loan_actions WHERE case_id=? ORDER BY created_at", (case_id,))
    contract = None
    if cutoff:
        contract = store.query_one(
            "SELECT * FROM contracts WHERE case_id=?"
            " AND (created_at<? OR (created_at=? AND seq<=?))"
            " ORDER BY revision DESC LIMIT 1",
            (case_id, cutoff, cutoff, snap_seq))
    else:
        contract = store.query_one(
            "SELECT * FROM contracts WHERE case_id=? ORDER BY revision DESC LIMIT 1",
            (case_id,))

    if basis == "version" and cutoff:
        # G14/R3 历史有效状态投影：证据/假设/贷后处置/审批条件状态
        # 按基准时点重建，后续处置、豁免与假设更新不改写旧版本报告；
        # R45：投影重放同样带同秒序边界（seq <= snap_seq）
        evidence = _project_evidence_status(store, case_id, evidence, cutoff,
                                            snap_seq)
        hypotheses = _project_hypotheses(hypotheses, cutoff, snap_seq)
        post_loan = _project_post_loan_status(store, case_id, post_loan, cutoff,
                                              snap_seq)
        conditions = _project_conditions(store, case_id, conditions, cutoff,
                                         snap_seq)

    # 条件显示状态（G14/R3 S29）：live 用当前合同逐项比对的实时结果
    # （matched/mismatch/missing/waived），不显示陈旧的表内 pending；
    # version 用基准时点投影状态。persist=False：读侧零业务写。
    condition_statuses: Dict[str, str] = {}
    condition_notes: Dict[str, str] = {}
    if basis == "live":
        cc = consistency_check(store, case_id, persist=False)
        for m in cc["matrix"]:
            condition_statuses[m["conditionId"]] = m["status"]
            if m.get("detail"):
                condition_notes[m["conditionId"]] = m["detail"]

    # 指纹固化（G14/R3）：剔除生成时间，纳入投影结果——同一基准
    # 重复生成（数据未变）指纹一致；投影状态变化如实反映；
    # 指纹覆盖报告事实依据（S15/S29）：贷后处置状态、合同修订版本、
    # 条件状态——正文依据变化时指纹随之变化
    fingerprint_src = {
        "caseId": case_id, "basis": basis, "basedOnVersion": version,
        "risk": risk, "factors": factors,
        "stage": stage_label,
        "evidenceIds": [e["evidence_id"] for e in evidence],
        "evidenceStatuses": {e["evidence_id"]: e["status"] for e in evidence},
        "hypothesisStatuses": {h["hypothesis_id"]: h["status"] for h in hypotheses},
        "findingIds": [f["finding_id"] for f in findings],
        "decisionIds": [d["decision_id"] for d in decisions],
        "postLoanStatuses": {a["action_id"]: a["status"] for a in post_loan},
        "contractRevision": contract["revision"] if contract else None,
        "conditionStatuses": {
            c["condition_id"]: condition_statuses.get(c["condition_id"], c["status"])
            for c in conditions},
    }
    snapshot_hash = _snapshot_hash(fingerprint_src)
    bundle = ReportBundle(evidence, hypotheses, findings, rule_hits,
                          decisions, conditions, contract, post_loan)
    markdown = _build_markdown(store, case, risk, factors, bundle,
                               stage=stage_label,
                               condition_statuses=condition_statuses,
                               condition_notes=condition_notes)
    report_id = new_id("rpt")
    store.insert("reports", {
        "report_id": report_id, "case_id": case_id, "basis": basis,
        "based_on_version": version, "snapshot_hash": snapshot_hash,
        "markdown": markdown, "operator": operator,
        "workspace": workspace, "execution_mode": execution_mode,
        "created_at": now_iso(),
    })
    store.audit(case_id, "report.generated", payload={
        "reportId": report_id, "basis": basis, "basedOnVersion": version,
        "snapshotHash": snapshot_hash, "operator": operator,
        "workspace": workspace, "executionMode": execution_mode})
    return {"reportId": report_id, "basis": basis, "basedOnVersion": version,
            "snapshotHash": snapshot_hash, "operator": operator,
            "workspace": workspace, "executionMode": execution_mode,
            "createdAt": now_iso(), "markdown": markdown}


def _report_out(r) -> Dict[str, Any]:
    """报告行统一出口：含生成时持久身份（R13/B4），旧报告无身份列时为 None。"""
    return {"reportId": r["report_id"], "basis": r["basis"],
            "basedOnVersion": r["based_on_version"],
            "snapshotHash": r["snapshot_hash"], "operator": r["operator"],
            "workspace": r["workspace"], "executionMode": r["execution_mode"],
            "createdAt": r["created_at"]}


def list_reports(store: StateStore, case_id: str) -> List[Dict[str, Any]]:
    if not store.get_case(case_id):
        raise KeyError(case_id)
    rows = store.query(
        "SELECT * FROM reports WHERE case_id=? ORDER BY created_at DESC",
        (case_id,))
    return [_report_out(r) for r in rows]


class _HistoricalBaseUnavailable(Exception):
    """版本基准报告所依赖的快照/版本不可用（R63/E）：金额只能显式待核。"""


def _report_fact_pool(store: StateStore, case_id: str,
                      report: Any) -> Optional[List[str]]:
    """历史报告金额核验的固定事实基准（R62/E、R63/E，MF-07/19/22）。

    版本基准报告只能用它自己版本时点的权威证据复核：快照时间截取 +
    该版本周期产出的证据；证据此后被覆盖/作废不改变它当时是报告依据的
    事实，后续新增事实也不能反过来改写历史报告结论。原件与 hash 不动。

    R63/E：时点有效状态按 evidence.status_changed 审计重放到快照，
    **快照之前已作废的证据不作为该版本权威**（“当时存在”不等于“当时
    有效”）。快照缺失时抛 _HistoricalBaseUnavailable，由读取方显式提示
    待核，不再静默回退当前有效事实。
    """
    try:
        basis = report["basis"]
        version = report["based_on_version"]
    except (KeyError, IndexError, TypeError):
        return None
    if basis != "version" or not version:
        return None
    try:
        snap = store.get_version(case_id, int(version))
    except (TypeError, ValueError):
        snap = None
    if not snap:
        raise _HistoricalBaseUnavailable(version)
    cutoff = snap["created_at"]
    snap_seq = int(snap.get("snap_seq") or 0)
    cycle_id = ""
    try:
        state = snap.get("state")
        if isinstance(state, str):
            state = json.loads(state or "{}")
        cycle_id = (state or {}).get("cycleId") or ""
    except (TypeError, ValueError):
        cycle_id = ""
    rows = store.query(
        "SELECT * FROM evidence WHERE case_id=?"
        " AND (created_at<? OR (created_at=? AND seq<=?)"
        + (" OR cycle_id=?" if cycle_id else "") + ")"
        " ORDER BY created_at, rowid",
        ((case_id, cutoff, cutoff, snap_seq, cycle_id) if cycle_id
         else (case_id, cutoff, cutoff, snap_seq)))
    projected = _project_evidence_status(store, case_id, rows, cutoff, snap_seq)
    return [r["evidence_id"] for r in projected if r["status"] == "active"]


def get_report(store: StateStore, case_id: str, report_id: str) -> Dict[str, Any]:
    r = store.query_one(
        "SELECT * FROM reports WHERE case_id=? AND report_id=?",
        (case_id, report_id))
    if not r:
        raise KeyError(report_id)
    out = _report_out(r)
    out["markdown"] = r["markdown"]
    # MONEY-FACT-r1：历史报告原件保留（markdown 不改写、不重算 hash），
    # 读取/下载时附加 amountWarning——存在不一致/未核验金额时不能无提示
    # 再次分发。前端预览/下载统一在正文前显示该提示。
    try:
        import money_facts
        pool = _report_fact_pool(store, case_id, r)
        proj = money_facts.inspect_text((store, case_id), r["markdown"],
                                        evidence_pool=pool)
        amount_error = False
    except _HistoricalBaseUnavailable as exc:  # R63/E：历史基准不可用
        proj = {"status": "UNVERIFIED",
                "message": ("该历史报告所依据的版本快照不可用（V"
                            f"{exc}），金额无法按当时权威事实复核，待核；"
                            "报告原文仅供追溯。"),
                "issues": []}
        amount_error = False
    except Exception:  # noqa: BLE001
        # MONEY-FACT-r1 失败关闭：核验不可用不得无提示返回报告原文
        proj = {"status": "ERROR", "message": "金额核验未完成，已阻断业务引用"}
        amount_error = True
    if amount_error:
        out["amountVerification"] = proj
        out["amountWarning"] = (
            "> 金额核验提示（状态：ERROR）：金额核验未完成，报告原文仅供"
            "追溯，对外使用前须按证据核对。\n\n")
    elif proj:
        out["amountVerification"] = proj
        out["amountWarning"] = (
            f"> 金额核验提示（MONEY-FACT-r1，状态：{proj['status']}）："
            f"{proj['message']}\n> 报告原文保留用于追溯；对外使用前请按证据"
            "字段核对。\n\n")
    return out


# ---------------------------------------------------------------- 历史重查

def recheck_version(store: StateStore, case_id: str, version: int,
                    operator: str = "信贷调查岗", reason: str = "",
                    enqueue: Optional[Callable[..., Any]] = None) -> Dict[str, Any]:
    """以历史快照为基线发起重查（REQ-0032）：创建新周期与任务，落新版本。

    不删除/覆盖旧版本，不回退 current_version；新版本由任务执行产生。
    """
    case = store.get_case(case_id)
    if not case:
        raise KeyError(case_id)
    if not isinstance(version, int) or version < 1:
        raise ValueError("version must be positive integer")
    snap = store.get_version(case_id, version)
    if not snap:
        raise KeyError(f"version {version} not found")
    if not (reason or "").strip():
        raise ValueError("reason required（重查理由必填）")

    query = f"以 V{version} 为基线重新调查核实（{reason.strip()[:100]}）"
    task_info = None
    if enqueue:
        task_info = enqueue(case_id, "targeted", query, trigger="recheck")
    store.audit(case_id, "recheck.started", payload={
        "basedOnVersion": version, "operator": operator, "reason": reason,
        "query": query, "taskId": (task_info or {}).get("taskId"),
        "cycleId": (task_info or {}).get("cycleId"),
        "baselineSnapshotHash": _snapshot_hash(snap["state"])})
    return {
        "caseId": case_id, "basedOnVersion": version,
        "taskId": (task_info or {}).get("taskId"),
        "cycleId": (task_info or {}).get("cycleId"),
        "query": query,
        "note": "重查任务已入队，完成后落新版本 Vn，原版本全部保留",
    }


def recheck_scope(store: StateStore, case_id: str, version: int) -> Dict[str, Any]:
    """重查范围预览（G04/G05 R4）：基线/目标假设/范围，弹窗与后台执行同口径。

    目标假设 = 基线快照时点（created_at ≤ 基线快照 created_at）已立项的
    假设；基线后新增（如后续诉讼事件假设）不在本次调查范围。
    """
    if not store.get_case(case_id):
        raise KeyError(case_id)
    if not isinstance(version, int) or version < 1:
        raise ValueError("version must be positive integer")
    snap = store.get_version(case_id, version)
    if not snap:
        raise KeyError(f"version {version} not found")
    baseline_at = snap["created_at"]
    target_hypotheses: List[Dict[str, Any]] = []
    excluded_hypotheses: List[Dict[str, Any]] = []
    for h in store.query(
            "SELECT * FROM hypotheses WHERE case_id=? ORDER BY created_at",
            (case_id,)):
        entry = {"hypothesisId": h["hypothesis_id"],
                 "statement": h["statement"], "status": h["status"]}
        if (h["created_at"] or "") <= baseline_at:
            target_hypotheses.append(entry)
        else:
            entry["reason"] = "基线时点后新增（如后续事件假设），不在本次重查范围"
            excluded_hypotheses.append(entry)
    return {
        "caseId": case_id,
        "baselineVersion": version,
        "baselineCreatedAt": baseline_at,
        "baselineRiskLevel": snap["risk_level"],
        "targetHypotheses": target_hypotheses,
        "excludedHypotheses": excluded_hypotheses,
        "note": (f"重查以 V{version} 快照为基线：仅核实基线时点已立项、仍待验证的"
                 "假设；基线后新增假设（如后续诉讼事件）不在调查范围，状态保持"
                 "不变，需经各自事件增量入口核实；完成后落新版本，原版本全部保留。"),
    }
