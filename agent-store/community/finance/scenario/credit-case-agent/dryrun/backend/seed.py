# -*- coding: utf-8 -*-
"""种子数据：四案金标档案 + 005 无资料对照案、政策包 2026.09、双场景预载（REQ-0037 / 评测 G07）。

主体标识约定：代码与接口以 caseId / entityId / 角色ID 引用主体；企业名称等
展示信息作为演示数据写入数据库。本文件中的企业、人员、金额、流水、司法与
政策事件均为虚构演示数据，不指向任何真实机构或个人；生产部署应由数据库中的
客户主数据替换，人员统一使用角色ID（如 RM-001 / APR-001），不写入真实姓名。

场景：
- case-story    ：九步黄金故事起点。主案 CS-2026-001 回 V0（current_version=0，
                  stage=investigating，无快照/证据/审批/合同/事件），其余案件仅基础档案
                  （CS-2026-005 为无资料对照案：工具数据池为空，初查七因子保留 unknown）。
- standard-demo ：预载状态浏览。主案多周期历史——周期1 首查（V1）、周期2 定向核实
                  （V2，假设 verified+falsified、findings、七因子）、周期3 增量（V3），
                  增量周期 trigger_event 为大额交易异常（非诉讼）；主案 stage=approved
                  （未放款，供演示放款门禁），预载“抵押率 ≤60%”审批条件与合同修订
                  75%→58% 历史。CS-2026-002 带历史 V1/V2；CS-2026-003/004/005 基础档案
                  （004 保留环评未通过事实 + 无资料 unknown V1 对照预载）；收件箱、
                  外部事件七类演示清单、示例 Playbook。

重置边界：
- seed(store, scenario)：全部重置。保留既有政策包（policy_packs 不删；
  仅空库时初始化 2026.09 六规则包）。
- reset_case(store, case_id, scenario=None)：单案重置。只清并重建该案全部关联行
  （tasks/evidence/anomalies/hypotheses/plans/findings/versions/inbox/events/
  contracts/decisions/disbursements/post_loan_* 等），不触碰其他案件与政策包。
  返回 {ok, caseId, version}（version 为重置后案件版本；基础档案案为 0）。
"""
from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass
from typing import Any, Dict, List, Optional

from state_store import StateStore, now_iso, new_id

# R35/P2-2：预载采用记录关联 plan-002-pb1 采用计划（装载/重置即重建，
# 老库不自动迁移——R35 §6 确认新种子代码不改写已有数据库）
# R36：新增第五案 CS-2026-005 无资料对照档案（两场景均仅基础档案）
SEED_VERSION = "2026.10.26-r36"

SCENARIOS = ("standard-demo", "case-story")

# ---------------------------------------------------------------- 四案金标档案（需求 13.1 / REQ-0037）
# stage 仅使用部署版八值枚举（5.1）：intake/investigating/awaiting_materials/
# approved/rejected/post_loan/watchlist/closed。总申请敞口 3,900 万。

CASES: List[Dict[str, Any]] = [
    {
        "caseId": "CS-2026-001",
        "borrower": "深圳市宏远精密制造有限公司",
        "industry": "制造业-精密装备",
        "region": "深圳",
        "product": "固定资产贷款",
        "amount": 20_000_000,
        "term": 36,
        "stage": "investigating",
        "owner": "信贷调查岗-RM-001",
        "summary": "中型精密装备制造企业，为扩产申请固定资产贷款 2000 万元，期限 3 年，以自有工业厂房抵押；收入以对公结算为主，本次用于二期产能扩建（背景简介，结论以调查落版为准）。",
        "agentRecommendation": "",
        "timeline": [
            {"t": "2026-08-28", "event": "案件受理",
             "detail": "中型精密装备制造企业，为扩产申请固定资产贷款 2000 万元，期限 3 年，以自有工业厂房抵押。"},
        ],
    },
    {
        "caseId": "CS-2026-002",
        "borrower": "广州启润贸易有限公司",
        "industry": "批发零售-电子元器件",
        "region": "广州",
        "product": "流动资金贷款",
        "amount": 5_000_000,
        "term": 12,
        "stage": "investigating",
        "owner": "信贷调查岗-RM-002",
        "summary": "小微电子元器件贸易企业，存量客户续贷 500 万元（流动资金贷款·续贷），上年合作无逾期，申请以存货质押增信；平台渠道集中度是主要观察点。",
        "agentRecommendation": "",
        "timeline": [
            {"t": "2026-09-02", "event": "案件受理",
             "detail": "存量续贷客户，申请流动资金贷款 500 万元，期限 12 个月，拟以电子元器件存货质押增信。"},
        ],
    },
    {
        "caseId": "CS-2026-003",
        "borrower": "深圳市恒信五金制品有限公司",
        "industry": "批发零售-五金制品",
        "region": "深圳",
        "product": "流动资金贷款",
        "amount": 8_000_000,
        "term": 12,
        "stage": "investigating",
        "owner": "信贷调查岗-RM-003",
        "summary": "中小五金制品批发企业，申请流动资金贷款 800 万元用于备货周转；与宏远精密存在 1200 万元互保（宏远关联担保簇），近一年经营性流水与盈利下滑。",
        "agentRecommendation": "待首查：重点关注与宏远精密 1,200 万元互保敞口及经营流水下滑的叠加影响",
        "timeline": [
            {"t": "2026-09-05", "event": "案件受理",
             "detail": "申请流动资金贷款 800 万元用于备货周转；征信显示与深圳市宏远精密制造有限公司存在 1,200 万元互保。"},
        ],
    },
    {
        "caseId": "CS-2026-004",
        "borrower": "佛山市宏达金属表面处理有限公司",
        "industry": "制造业-金属表面处理",
        "region": "佛山",
        "product": "流动资金贷款",
        "amount": 6_000_000,
        "term": 12,
        "stage": "investigating",
        "owner": "信贷调查岗-RM-004",
        "summary": "中小金属表面处理企业，申请流动资金贷款 600 万元用于环保设备改造与备料周转；2026 年上半年地方环保部门现场核查环评未通过、处于限期整改阶段（政策 blocking 负例）。",
        "agentRecommendation": "环评未通过（限期整改）为 blocking 政策命中，整改验收前不得批复；建议维持调查并跟踪整改验收证明",
        "timeline": [
            {"t": "2026-09-10", "event": "案件受理",
             "detail": "申请流动资金贷款 600 万元；地方环保部门现场核查环评未通过，限期整改中。"},
        ],
    },
    {
        "caseId": "CS-2026-005",
        "borrower": "惠州市朗越电子材料有限公司",
        "industry": "制造业-电子材料",
        "region": "惠州",
        "product": "流动资金贷款",
        "amount": 3_000_000,
        "term": 12,
        "stage": "investigating",
        "owner": "信贷调查岗-RM-005",
        "summary": "小微电子材料企业，申请流动资金贷款 300 万元用于原料备货（教学对照案：申报材料尚未报送，工具数据池为空，初查七因子保留未评估 unknown，不编造结论；材料补齐后自动恢复调查评估）。",
        "agentRecommendation": "",
        "timeline": [
            {"t": "2026-09-15", "event": "案件受理",
             "detail": "申请流动资金贷款 300 万元；受理时仅基础档案，财报/流水/征信等申报材料尚未报送。"},
        ],
    },
]

CASE_BY_ID = {c["caseId"]: c for c in CASES}

# ---------------------------------------------------------------- 政策包 2026.09 六规则（REQ-0034）
# 语义：
#   blacklist             blocking  必须明确 false；缺失转人工
#   industryCategory      warning   大类匹配 制造业/批发零售；其他提示
#   environmentalCompliance blocking 环评=通过/合格 有效；“未通过/不合格”不得因含正向词误过
#   taxStatus             warning   纳税状态=正常
#   socialSecurityArrears warning   社保欠缴=无
#   fixedAssetCollateral  blocking  固定资产贷款必须有抵押物（存在性≠足值性）
POLICY_RULES = [
    {
        "id": "blacklist",
        "name": "失信黑名单",
        "severity": "blocking",
        "dsl": {
            "fact": "policyFacts.blacklist",
            "op": "equals",
            "value": False,
            "scope": "all",
            "failResult": "hit",
            "detailTemplate": "黑名单标志={value}（要求：明确为否）",
        },
        "description": "policyFacts.blacklist 必须明确为 false；缺失转人工",
    },
    {
        "id": "industryCategory",
        "name": "行业大类",
        "severity": "warning",
        "dsl": {
            "fact": "policyFacts.industryCategory",
            "op": "in",
            "values": ["制造业", "批发零售"],
            "scope": "all",
            "failResult": "manual_review",
            "detailTemplate": "行业大类={value}（支持：制造业/批发零售）",
        },
        "description": "行业大类匹配制造业或批发零售；其他值给提示",
    },
    {
        "id": "environmentalCompliance",
        "name": "环评合规",
        "severity": "blocking",
        "dsl": {
            "fact": "policyFacts.environmentalCompliance",
            "op": "in",
            "values": ["通过", "合格"],
            "scope": "manufacturing",
            "failResult": "hit",
            "detailTemplate": "环评结论={value}（有效整值：通过/合格）",
        },
        "description": "制造业环评结论为“通过/合格”有效整值；“未通过/不合格”不得因包含正向词而误过",
    },
    {
        "id": "taxStatus",
        "name": "纳税状态",
        "severity": "warning",
        "dsl": {
            "fact": "policyFacts.taxStatus",
            "op": "equals",
            "value": "正常",
            "scope": "all",
            "failResult": "hit",
            "detailTemplate": "纳税状态={value}（要求：正常）",
        },
        "description": "纳税状态等于“正常”",
    },
    {
        "id": "socialSecurityArrears",
        "name": "社保欠缴",
        "severity": "warning",
        "dsl": {
            "fact": "policyFacts.socialSecurityArrears",
            "op": "equals",
            "value": "无",
            "scope": "all",
            "failResult": "hit",
            "detailTemplate": "社保欠缴={value}（要求：无）",
        },
        "description": "社保欠缴等于“无”",
    },
    {
        "id": "fixedAssetCollateral",
        "name": "固定资产抵押",
        "severity": "blocking",
        "dsl": {
            "fact": "policyFacts.fixedAssetCollateral",
            "op": "not_empty",
            "value": None,
            "scope": "fixed_asset_loan",
            "failResult": "hit",
            "detailTemplate": "抵押物={value}（固定资产贷款必须有抵押物）",
        },
        "description": "固定资产贷款必须有抵押物；存在性不代表足值性",
    },
]

# ---------------------------------------------------------------- 七因子键（评测 G07 / REQ-0007）
SEVEN_FACTOR_KEYS = ("repayment_capacity", "cashflow", "collateral_coverage",
                     "related_party_contagion", "litigation", "policy_compliance",
                     "data_quality")

FACTOR_NAMES = {
    "repayment_capacity": "偿债能力",
    "cashflow": "经营现金流",
    "collateral_coverage": "担保覆盖",
    "related_party_contagion": "关联方传染",
    "litigation": "司法涉诉",
    "policy_compliance": "政策合规",
    "data_quality": "数据质量",
}


def _factor(key: str, level: str, score: int, rationale: str,
            evidence_ids: Optional[List[str]] = None,
            source_tool: Optional[str] = None) -> Dict[str, Any]:
    return {
        "factorKey": key, "name": FACTOR_NAMES[key], "level": level,
        "score": score, "confidence": "medium" if level == "medium" else "high",
        "rationale": rationale,
        "evidenceIds": evidence_ids or [],
        "sourceTool": source_tool,
    }


def _ev_hash(content: str) -> str:
    return hashlib.sha256(content.encode("utf-8")).hexdigest()[:16]


# ---------------------------------------------------------------- 通用行插入

def _insert_evidence(store: StateStore, case_id: str, cycle_id: str, run_id: str,
                     evidence_id: str, type_: str, content: str, *,
                     source_tool: str, created_at: str,
                     source_type: str = "tool",
                     data_period: Optional[str] = None,
                     original_source: Optional[str] = None,
                     material_ref: Optional[str] = None,
                     field_path: Optional[str] = None,
                     confidence: str = "medium",
                     factual_verification: str = "pending",
                     human_acceptance: str = "pending") -> str:
    store.insert("evidence", {
        "evidence_id": evidence_id, "case_id": case_id, "cycle_id": cycle_id,
        "run_id": run_id, "type": type_, "source_type": source_type,
        "source_tool": source_tool, "content": content, "data_period": data_period,
        "original_source": original_source, "material_ref": material_ref,
        "field_path": field_path, "collected_by": "Case Agent",
        "confidence": confidence, "hash": _ev_hash(content), "status": "active",
        "superseded_by": None, "disposition_reason": None,
        "factual_verification": factual_verification,
        "human_acceptance": human_acceptance, "remark": None,
        "created_at": created_at,
    })
    return evidence_id


def _insert_cycle(store: StateStore, case_id: str, cycle_id: str, kind: str,
                  created_at: str, finished_at: str, produced_version: int,
                  summary: str, trigger_event_id: Optional[str] = None) -> str:
    store.insert("investigation_cycles", {
        "cycle_id": cycle_id, "case_id": case_id, "kind": kind,
        "trigger_event_id": trigger_event_id, "status": "closed",
        "summary": summary, "produced_version": produced_version,
        "created_at": created_at, "finished_at": finished_at,
    })
    return cycle_id


def _insert_task(store: StateStore, case_id: str, task_id: str, run_id: str,
                 cycle_id: str, kind: str, query: str, created_at: str,
                 finished_at: str, trigger: str = "chat") -> None:
    store.insert("tasks", {
        "task_id": task_id, "case_id": case_id, "run_id": run_id,
        "cycle_id": cycle_id, "kind": kind, "trigger": trigger,
        "query": query, "status": "completed", "progress": 100,
        "current_step": "完成", "checkpoint": None, "error": None,
        "created_at": created_at, "started_at": created_at,
        "finished_at": finished_at,
    })


@dataclass
class VersionDraft:
    """落版输入：收敛过长形参列表（字段与旧位置参数一一对应）。"""

    reason: str
    risk_level: str
    summary: str
    factors: List[Dict[str, Any]]
    created_at: str


def _draft(reason: str, risk_level: str, summary: str,
           factors: List[Dict[str, Any]], created_at: str) -> VersionDraft:
    """构造落版输入（保持调用点可读）。"""
    return VersionDraft(reason, risk_level, summary, factors, created_at)


def _land_version(store: StateStore, case_id: str, cycle_id: str,
                  draft: VersionDraft,
                  open_items: Optional[List[str]] = None,
                  recommendation: Optional[str] = None,
                  run_id: Optional[str] = None,
                  task_id: Optional[str] = None) -> int:
    """落一个风险版本（快照 + 七因子 + 案件指针 + 审计）。"""
    reason = draft.reason
    risk_level = draft.risk_level
    summary = draft.summary
    factors = draft.factors
    created_at = draft.created_at
    case_row = store.get_case(case_id)
    state_json = {
        "summary": summary, "openItems": open_items or [],
        "cycleId": cycle_id, "factors": factors,
        # 固化落版时点阶段（G14/R3）：主案 V1/V2 落版时 investigating、
        # V3 落版前已 approved；版本基准报告按此投影，不读案件当前值
        "caseStage": case_row["stage"] if case_row else "",
    }
    version = store.land_version(case_id, reason, risk_level, state_json, factors)
    # 回填历史时间线：land_version 用 now_iso() 写快照 created_at，而种子
    # 证据/发现/异常均为回填的历史时间。快照不回填会导致版本基准报告的
    # cutoff（=快照 created_at）晚于后续周期的历史证据，R19 截断失效
    store.execute(
        "UPDATE case_snapshots SET created_at=? WHERE case_id=? AND version=?",
        (created_at, case_id, version))
    if recommendation is not None:
        store.update_case(case_id, agent_recommendation=recommendation)
    store.audit(case_id, "version.landed", run_id=run_id, task_id=task_id,
                version_id=version, payload={
                    "version": version, "reason": reason,
                    "riskLevel": risk_level, "cycleId": cycle_id,
                    "factorCount": len(factors), "landedAt": created_at,
                })
    return version


def _insert_external_event(store: StateStore, case_id: str, event_id: str,
                           type_: str, detail: str, *, route: str,
                           occurred_at: str, received_at: str,
                           dedupe_key: str, source_system: str = "模拟事件源",
                           confidence: str = "medium",
                           inbox_item_id: Optional[str] = None) -> str:
    store.insert("external_events", {
        "event_id": event_id, "case_id": case_id, "type": type_,
        "detail": detail, "source_system": source_system,
        "confidence": confidence, "occurred_at": occurred_at,
        "received_at": received_at, "dedupe_key": dedupe_key,
        "route": route, "status": "received",
        "investigation_task_id": None, "delivered": 1,
        "inbox_item_id": inbox_item_id,
    })
    store.audit(case_id, "event.received", payload={
        "eventId": event_id, "type": type_, "detail": detail[:80],
        "isNew": route != "duplicate", "routed": route,
    })
    return event_id


def _insert_inbox_item(store: StateStore, case_id: str, item_id: str,
                       type_: str, priority: str, title: str, detail: str,
                       *, created_at: str, status: str = "pending",
                       reference_id: Optional[str] = None,
                       sla_hours: int = 24,
                       verification_result: Optional[str] = None,
                       verified_by: Optional[str] = None,
                       verified_at: Optional[str] = None) -> str:
    store.insert("inbox_items", {
        "item_id": item_id, "case_id": case_id, "type": type_,
        "priority": priority, "title": title, "detail": detail,
        "status": status, "reference_id": reference_id,
        "sla_hours": sla_hours, "verification_result": verification_result,
        "verified_by": verified_by, "verified_at": verified_at,
        "created_at": created_at,
    })
    return item_id


def _insert_case(store: StateStore, c: Dict[str, Any]) -> None:
    ts = now_iso()
    store.insert("cases", {
        "case_id": c["caseId"], "borrower": c["borrower"], "industry": c["industry"],
        "region": c["region"], "product": c["product"], "amount": c["amount"],
        "term": c["term"], "stage": c["stage"], "status": "active",
        "owner": c["owner"], "current_version": 0, "current_risk_level": "unknown",
        "agent_recommendation": c.get("agentRecommendation", ""),
        "summary": c["summary"], "waiting_reason": None,
        "created_at": c["timeline"][0]["t"], "updated_at": ts,
        "last_event_at": ts,
    })
    store.audit(c["caseId"], "case.created", payload={
        "borrower": c["borrower"], "stage": c["stage"],
        "detail": c["timeline"][0]["detail"],
    })
    for t in c.get("timeline", [])[1:]:
        store.audit(c["caseId"], "case.event", payload={
            "t": t["t"], "event": t["event"], "detail": t["detail"],
        })


# ---------------------------------------------------------------- 清理

# 全量重置清理的表（policy_packs 除外——全部重置保留规则包）
_FULL_RESET_TABLES = (
    "audit_events", "case_snapshots", "risk_factors", "evidence", "anomalies",
    "hypotheses", "findings", "investigation_plans", "investigation_cycles",
    "tasks", "runs", "decisions", "approval_conditions", "contract_comparisons",
    "contracts", "disbursements", "external_events", "inbox_items", "rule_hits",
    "policy_exceptions", "post_loan_actions", "post_loan_plans",
    "dashboard_dispositions", "reports", "playbooks", "cases",
)

# 单案重置清理的表（按 case_id 过滤；playbooks 按 source_case_id）
_CASE_TABLES = (
    "audit_events", "case_snapshots", "risk_factors", "evidence", "anomalies",
    "hypotheses", "findings", "investigation_plans", "investigation_cycles",
    "tasks", "runs", "decisions", "approval_conditions", "contract_comparisons",
    "contracts", "disbursements", "external_events", "inbox_items", "rule_hits",
    "policy_exceptions", "post_loan_actions", "post_loan_plans",
    "dashboard_dispositions", "reports", "cases",
)


def _ensure_policy_pack(store: StateStore) -> None:
    """全部重置/单案重置保留既有政策包；仅在空库时初始化 2026.09 六规则包。"""
    row = store.query_one("SELECT COUNT(*) AS n FROM policy_packs")
    if row and row["n"] > 0:
        return
    store.insert("policy_packs", {
        "pack_id": 1, "version": "2026.09", "effective_from": "2026-09-01",
        "rules_json": json.dumps(POLICY_RULES, ensure_ascii=False),
        "note": "全行中型企业授信政策基线", "operator": "政策管理岗",
        "active": 1, "created_at": now_iso(),
    })


# ================================================================
# standard-demo：CS-2026-001 主案多周期（V1 首查 / V2 定向核实 / V3 流水异常增量）
# ================================================================

def _demo_case_001(store: StateStore) -> None:
    cid = "CS-2026-001"
    c1, c2, c3 = "cyc-001-1", "cyc-001-2", "cyc-001-3"
    t1, t2, t3 = "task-001-c1", "task-001-c2", "task-001-c3"
    r1, r2, r3 = "run-001-c1", "run-001-c2", "run-001-c3"

    # ---- 周期 1：首查（initial，V1）----
    _insert_cycle(store, cid, c1, "initial", "2026-08-30T09:00:00",
                  "2026-08-30T11:40:00", 1, "首次尽职调查：收入真实性存疑（V1）")
    _insert_task(store, cid, t1, r1, c1, "initial",
                 "开展首次尽职调查", "2026-08-30T09:00:00", "2026-08-30T11:40:00")
    _insert_evidence(store, cid, c1, r1, "ev-001-101", "financial",
                     "2023-2025 三年财报：营收 2.86 亿→3.18 亿→3.80 亿"
                     "（2025 同比 +19.52%，2023→2025 累计 +32.9%），"
                     "但经营现金流 2025 年 -863.2 万；应收周转 96→128 天、存货周转 104→143 天，"
                     "资产负债率 68%，收入增长与现金流、周转指标严重背离。",
                     source_tool="financial_analysis", data_period="2023-2025",
                     original_source="企业财务报表", material_ref="财报2023-2025.pdf",
                     confidence="high", created_at="2026-08-30T09:20:00")
    _insert_evidence(store, cid, c1, r1, "ev-001-102", "tax",
                     "增值税申报表 2025：申报口径收入 3.30 亿 vs 账面收入 3.80 亿，"
                     "差异 5,000 万（差异率 13.2%），超出合理阈值。",
                     source_tool="tax_records", data_period="2025",
                     original_source="增值税申报表", material_ref="增值税申报表2025.xlsx",
                     confidence="high", created_at="2026-08-30T09:45:00")
    _insert_evidence(store, cid, c1, r1, "ev-001-103", "account_flow",
                     "对公流水 2025-07~2026-06：流入 3.98 亿 / 流出 4.02 亿，"
                     "关联方大额往来 6,100 万，期末现金余额 580 万，对短期债务覆盖不足。",
                     source_tool="account_flow", data_period="2025-07~2026-06",
                     original_source="银行流水", material_ref="对公流水2025H2-2026H1.csv",
                     confidence="high", created_at="2026-08-30T10:10:00")
    _insert_evidence(store, cid, c1, r1, "ev-001-104", "credit_report",
                     "人行征信报告：外部评级 BBB，24 个月内逾期 2 次（最长 27 天），"
                     "对外担保余额 6,800 万，近 3 个月机构查询 9 次。",
                     source_tool="credit_report", original_source="人行征信报告",
                     material_ref="征信报告202608.pdf", confidence="high",
                     created_at="2026-08-30T10:35:00")
    _insert_evidence(store, cid, c1, r1, "ev-001-105", "court",
                     "司法核查：未结诉讼（2026）粤0305民初1234号，借款人为被告，"
                     "标的 320 万元，买卖合同纠纷，2026-06-11 立案，现处审理中。",
                     source_tool="court_records", original_source="中国裁判文书网/司法大数据",
                     field_path="lawsuit.caseNo/amount/stage/filedAt",
                     created_at="2026-08-30T11:00:00")
    _insert_evidence(store, cid, c1, r1, "ev-001-106", "field_visit",
                     "实地走访 2026-08-29（客户经理-RM-001）：厂区产能利用率约六成，"
                     "成品库存明显高于上次走访，企业表示下游回款放缓。",
                     source_tool="field_visit_records", source_type="human",
                     original_source="实地走访记录", material_ref="走访记录20260829.docx",
                     created_at="2026-08-30T11:20:00")
    for aid, desc, sev, evs in [
        ("an-001-1", "营收 2025 同比 +19.52%（2023→2025 累计 +32.9%）但经营现金流 -863.2 万、应收与存货周转同步恶化，"
                     "疑收入确认激进或虚增收入、利润含金量差。", "high",
         ["ev-001-101", "ev-001-102"]),
        ("an-001-2", "账面收入 3.80 亿 vs 增值税申报口径 3.30 亿，差异率 13.2%，超合理阈值。",
         "high", ["ev-001-102"]),
        ("an-001-3", "关联方大额往来 6,100 万、期末现金 580 万，对短债覆盖不足，资金链紧张。",
         "medium", ["ev-001-103"]),
    ]:
        store.insert("anomalies", {
            "anomaly_id": aid, "case_id": cid, "cycle_id": c1,
            "evidence_ids": json.dumps(evs, ensure_ascii=False),
            "severity": sev, "description": desc, "status": "open",
            "created_at": "2026-08-30T11:25:00",
        })
    # 首查假设（周期 2 定向核实其中两条；第三条留待流水异常增量周期验证）
    for hid, stmt, plan in [
        ("hyp-001-1",
         "假设：营收高增长与现金流背离源于收入确认激进或虚增收入，需以增值税申报表、"
         "审计底稿与期后回款核实收入真实性。",
         "调取增值税申报表与账面收入交叉核对；抽样期后回款；访谈 CFO。"),
        ("hyp-001-2",
         "假设：现金流恶化主因下游行业性回款放缓（外部因素），并非自身收入质量问题。",
         "访谈下游客户与行业对标；核查期后回款结构与客户构成。"),
        ("hyp-001-3",
         "假设：关联方大额往来（6,100 万）疑涉体外资金循环，需核查对手方与交易背景。",
         "调取关联方清单与往来凭证；核查对手方工商与担保关系。"),
    ]:
        store.insert("hypotheses", {
            "hypothesis_id": hid, "case_id": cid, "cycle_id": c1,
            "statement": stmt, "status": "pending", "verification_plan": plan,
            "supporting_ids": "[]", "opposing_ids": "[]",
            "created_at": "2026-08-30T11:30:00", "updated_at": "2026-08-30T11:30:00",
        })
    store.insert("investigation_plans", {
        "plan_id": "plan-001-1", "case_id": cid, "cycle_id": c1,
        "title": "宏远精密首查计划（V1）",
        "items": json.dumps([
            {"step": 1, "action": "财报与税务口径交叉核对",
             "expectedTools": ["financial_analysis", "tax_records"], "status": "done"},
            {"step": 2, "action": "现金流与关联方往来核查",
             "expectedTools": ["account_flow"], "status": "done"},
            {"step": 3, "action": "征信与司法涉诉核验",
             "expectedTools": ["credit_report", "court_records"], "status": "done"},
            {"step": 4, "action": "实地走访核产能与库存",
             "expectedTools": ["field_visit_records"], "status": "done"},
        ], ensure_ascii=False),
        "status": "completed", "created_at": "2026-08-30T09:05:00",
    })
    v1_factors = [
        _factor("repayment_capacity", "medium", 62,
                "资产负债率 68%，偿债覆盖率约 0.93，短债覆盖紧张。",
                ["ev-001-101", "ev-001-104"], "financial_analysis"),
        _factor("cashflow", "high", 78,
                "经营现金流 -863.2 万且趋势恶化，期末现金 580 万覆盖不足。",
                ["ev-001-101", "ev-001-103"], "account_flow"),
        _factor("collateral_coverage", "low", 35,
                "自有工业厂房评估值 1.6 亿，对 2,000 万敞口覆盖充足。",
                ["ev-001-101"], "financial_analysis"),
        _factor("related_party_contagion", "medium", 60,
                "关联方往来 6,100 万、对外担保 6,800 万，传染敞口需关注。",
                ["ev-001-103", "ev-001-104"], "account_flow"),
        _factor("litigation", "medium", 52,
                "未结诉讼 320 万（被告），占授信 16%，可控但需跟踪。",
                ["ev-001-105"], "court_records"),
        _factor("policy_compliance", "low", 22,
                "黑名单/纳税/社保核验未见异常，涉诉为已知存量事项。",
                ["ev-001-102", "ev-001-104"], "credit_report"),
        _factor("data_quality", "medium", 55,
                "账面与申报口径收入差异 13.2%，财报可信度受损。",
                ["ev-001-101", "ev-001-102"], "tax_records"),
    ]
    _land_version(store, cid, c1, _draft("初始调查", "medium",
                  "首查完成：营收高增长与现金流、税务口径、周转指标交叉背离，收入真实性存疑；"
                  "存在未结诉讼与关联方大额往来。综合风险中等偏高，建议定向核实收入真实性后再上会。",
                  v1_factors, "2026-08-30T11:40:00"),
                  open_items=["增值税口径差异 5,000 万待解释", "期后回款结构待抽样"],
                  recommendation="有条件推进：先定向核实收入真实性，再上会审议",
                  run_id=r1, task_id=t1)
    store.audit(cid, "task.completed", run_id=r1, task_id=t1, version_id=1,
                payload={"version": 1, "evidenceCount": 6})

    # ---- 周期 2：定向核实（targeted，V2，假设 verified + falsified）----
    _insert_cycle(store, cid, c2, "targeted", "2026-09-08T09:30:00",
                  "2026-09-08T12:10:00", 2, "定向核实：收入真实性（V2）")
    _insert_task(store, cid, t2, r2, c2, "targeted",
                 "定向核实现金流与收入真实性疑点", "2026-09-08T09:30:00",
                 "2026-09-08T12:10:00")
    _insert_evidence(store, cid, c2, r2, "ev-001-201", "tax",
                     "税务复核：申报口径与账面差异 5,000 万中，仅约 800 万可由跨期确认解释，"
                     "其余 4,200 万无合同、发货与回款凭证支持。",
                     source_tool="tax_records", data_period="2025",
                     original_source="增值税申报表", material_ref="税务复核工作底稿.xlsx",
                     confidence="high", factual_verification="verified",
                     human_acceptance="accepted", created_at="2026-09-08T10:00:00")
    _insert_evidence(store, cid, c2, r2, "ev-001-202", "field_visit",
                     "CFO 访谈 2026-09-08：承认部分收入为发出商品提前确认，"
                     "主要客户期后回款率仅 61%。",
                     source_tool="field_visit_records", source_type="human",
                     original_source="实地走访记录", material_ref="CFO访谈记录20260908.docx",
                     factual_verification="verified", human_acceptance="accepted",
                     created_at="2026-09-08T10:50:00")
    _insert_evidence(store, cid, c2, r2, "ev-001-203", "account_flow",
                     "期后回款抽样：2025Q4 大额应收 12 笔中 5 笔期后 90 天未回款，"
                     "合计 1,860 万；下游同行业客户回款账期未见普遍延长。",
                     source_tool="account_flow", data_period="2026-01~2026-08",
                     original_source="银行流水", confidence="high",
                     factual_verification="verified", human_acceptance="accepted",
                     created_at="2026-09-08T11:30:00")
    # 定向核实结论：hyp-001-1 → verified（支持证据充分）
    store.execute(
        "UPDATE hypotheses SET status='verified',"
        " supporting_ids=?, opposing_ids=?, updated_at=? WHERE hypothesis_id=?",
        (json.dumps(["ev-001-201", "ev-001-202", "ev-001-203"], ensure_ascii=False),
         "[]", "2026-09-08T12:00:00", "hyp-001-1"))
    # G11/R8：核验动作留痕（与运行时 update_hypothesis 同款审计，
    # 周期 verifiedHypotheses/inheritedHypotheses 归集依赖此事件）
    store.audit(cid, "hypothesis.updated", run_id=r2, task_id=t2,
                payload={"hypothesisId": "hyp-001-1", "status": "verified",
                         "cycleId": c2})
    store.execute(
        "UPDATE hypotheses SET status='falsified',"
        " supporting_ids=?, opposing_ids=?, updated_at=? WHERE hypothesis_id=?",
        (json.dumps(["ev-001-106"], ensure_ascii=False),
         json.dumps(["ev-001-202", "ev-001-203"], ensure_ascii=False),
         "2026-09-08T12:00:00", "hyp-001-2"))
    store.audit(cid, "hypothesis.updated", run_id=r2, task_id=t2,
                payload={"hypothesisId": "hyp-001-2", "status": "falsified",
                         "cycleId": c2})
    store.insert("findings", {
        "finding_id": "fnd-001-1", "case_id": cid, "cycle_id": c2,
        "hypothesis_id": "hyp-001-1",
        "conclusion": "证实：收入确认激进——税务口径差异中 4,200 万无凭证支持，CFO 承认提前确认收入，"
                      "期后回款率仅 61%，收入真实性疑点固化。",
        "evidence_ids": json.dumps(["ev-001-201", "ev-001-202", "ev-001-203"],
                                   ensure_ascii=False),
        "created_at": "2026-09-08T12:05:00",
    })
    store.insert("findings", {
        "finding_id": "fnd-001-2", "case_id": cid, "cycle_id": c2,
        "hypothesis_id": "hyp-001-2",
        "conclusion": "证伪：现金流恶化并非下游行业性回款放缓——同期同业客户回款账期未见普遍延长，"
                      "主因自身收入质量差与激进确认。",
        "evidence_ids": json.dumps(["ev-001-202", "ev-001-203"], ensure_ascii=False),
        "created_at": "2026-09-08T12:05:00",
    })
    store.insert("investigation_plans", {
        "plan_id": "plan-001-2", "case_id": cid, "cycle_id": c2,
        "title": "收入真实性定向核实计划（V2）",
        "items": json.dumps([
            {"step": 1, "action": "增值税口径差异逐笔解释",
             "expectedTools": ["tax_records"], "status": "done"},
            {"step": 2, "action": "期后回款抽样核查",
             "expectedTools": ["account_flow"], "status": "done"},
            {"step": 3, "action": "CFO 访谈确认确认政策",
             "expectedTools": ["field_visit_records"], "status": "done"},
        ], ensure_ascii=False),
        "status": "completed", "created_at": "2026-09-08T09:35:00",
    })
    v2_factors = [
        _factor("repayment_capacity", "high", 70,
                "收入虚增证实后按重述口径测算，偿债覆盖降至约 0.78。",
                ["ev-001-201", "ev-001-203"], "tax_records"),
        _factor("cashflow", "high", 82,
                "期后回款率仅 61%，经营现金流真实性恶化，压力为真。",
                ["ev-001-203", "ev-001-202"], "account_flow"),
        _factor("collateral_coverage", "low", 35,
                "厂房评估 1.6 亿覆盖充足，维持首查基线。",
                ["ev-001-101"], "financial_analysis"),
        _factor("related_party_contagion", "medium", 60,
                "关联往来与对外担保规模维持首查基线，暂无新增传导证据。",
                ["ev-001-103", "ev-001-104"], "account_flow"),
        _factor("litigation", "medium", 52,
                "未结诉讼 320 万（被告）维持基线，无新增涉诉。",
                ["ev-001-105"], "court_records"),
        _factor("policy_compliance", "low", 22,
                "合规事实核验未见异常，维持基线。",
                ["ev-001-102", "ev-001-104"], "credit_report"),
        _factor("data_quality", "high", 68,
                "4,200 万收入无凭证支持，财报质量不可信。",
                ["ev-001-201", "ev-001-202"], "tax_records"),
    ]
    _land_version(store, cid, c2, _draft("定向核实：收入真实性", "high",
                  "定向核实完成：税务口径差异无法合理解释，CFO 承认提前确认收入，"
                  "收入真实性疑点固化，风险等级上调为高。建议压缩敞口并追加担保后有条件批准。",
                  v2_factors, "2026-09-08T12:10:00"),
                  open_items=["4,200 万无凭证收入待企业书面解释"],
                  recommendation="谨慎推进：压缩敞口 30% 并追加担保后有条件批准",
                  run_id=r2, task_id=t2)
    store.audit(cid, "task.completed", run_id=r2, task_id=t2, version_id=2,
                payload={"version": 2, "evidenceCount": 3})

    # ---- 人工条件审批（基于 V2）与合同修订历史 ----
    store.insert("decisions", {
        "decision_id": "dec-001-01", "case_id": cid, "decision_type": "approval",
        "result": "conditional_approve",
        "rationale": "收入真实性疑点已定向核实并固化，抵押厂房覆盖充足；"
                     "同意有条件批准：抵押率 ≤60%，放款前须完成合同一致性核对。",
        "human_actor": "审批人-APR-001", "based_on_version": 2,
        "payload": json.dumps({
            "agentRecommendation": "谨慎推进：压缩敞口 30% 并追加担保后有条件批准",
            "conditions": [{
                "conditionId": "CD-001-01", "category": "compliance",
                "name": "抵押率上限", "field": "collateral_ratio",
                "operator": "<=", "threshold": "0.6",
            }],
            "modelVsHuman": {
                "model": "谨慎推进：压缩敞口 30% 并追加担保后有条件批准",
                "human": "同意有条件批准：抵押率 ≤60%，放款前完成合同一致性核对",
            },
        }, ensure_ascii=False),
        "created_at": "2026-09-15T14:00:00",
    })
    store.insert("approval_conditions", {
        "condition_id": "CD-001-01", "case_id": cid, "category": "compliance",
        "name": "抵押率上限", "field": "collateral_ratio", "operator": "<=",
        "threshold": "0.6", "status": "pending", "waiver_reason": None,
        "waived_by": None, "created_at": "2026-09-15T14:00:00",
    })
    store.audit(cid, "decision.made", payload={
        "decisionId": "dec-001-01", "result": "conditional_approve",
        "actor": "审批人-APR-001", "rationale": "同意有条件批准：抵押率 ≤60%",
        "conditionCount": 1, "basedOnVersion": 2})
    store.update_case(cid, stage="approved")
    store.audit(cid, "case.stage_changed", payload={
        "from": "investigating", "to": "approved",
        "detail": "人工审批 conditional_approve"})

    store.insert("contracts", {
        "contract_id": "ct-001-r1", "case_id": cid, "revision": 1,
        "fields_json": json.dumps({"collateral_ratio": 0.75}, ensure_ascii=False),
        "status": "superseded", "operator": "合同管理岗",
        "reason": "初始担保合同（抵押率 75%，超批复上限 60%）",
        "created_at": "2026-09-18T10:00:00",
    })
    store.audit(cid, "contract.revised", payload={
        "contractId": "ct-001-r1", "revision": 1,
        "fields": {"collateral_ratio": 0.75}, "operator": "合同管理岗",
        "reason": "初始担保合同"})
    store.insert("contract_comparisons", {
        "comparison_id": "cc-001-r1", "case_id": cid,
        "condition_id": "CD-001-01", "contract_revision": 1,
        "approval_value": "0.6", "contract_value": "0.75",
        "result": "mismatch",
        "detail": "合同 collateral_ratio=0.75 违反 <= 0.6（75% > 60%，一致性未通过）",
        "created_at": "2026-09-18T10:05:00",
    })
    store.audit(cid, "contract.checked", payload={
        "contractRevision": 1, "total": 1, "mismatch": 1,
        "detail": "1 项比对，1 项不一致"})

    store.insert("contracts", {
        "contract_id": "ct-001-r2", "case_id": cid, "revision": 2,
        "fields_json": json.dumps({"collateral_ratio": 0.58}, ensure_ascii=False),
        "status": "active", "operator": "合同管理岗",
        "reason": "按批复修订抵押率 75%→58%，通过一致性核对",
        "created_at": "2026-09-22T15:30:00",
    })
    store.audit(cid, "contract.revised", payload={
        "contractId": "ct-001-r2", "revision": 2,
        "fields": {"collateral_ratio": 0.58}, "operator": "合同管理岗",
        "reason": "按批复修订抵押率 75%→58%"})
    store.insert("contract_comparisons", {
        "comparison_id": "cc-001-r2", "case_id": cid,
        "condition_id": "CD-001-01", "contract_revision": 2,
        "approval_value": "0.6", "contract_value": "0.58",
        "result": "matched",
        "detail": "合同 collateral_ratio=0.58 满足 <= 0.6（一致性通过，可进入放款门禁）",
        "created_at": "2026-09-22T15:35:00",
    })
    store.audit(cid, "contract.checked", payload={
        "contractRevision": 2, "total": 1, "mismatch": 0,
        "detail": "1 项比对，0 项不一致"})

    # ---- 周期 3：增量（incremental，V3，trigger=大额交易异常事件）----
    _insert_external_event(
        store, cid, "EE-001-02", "transaction_anomaly",
        "监管账户预警：2026-09-24 单日向关联互保方深圳市恒信五金制品有限公司转出 1,850 万元"
        "（备注“货款”但无对应购销合同），占授信 92.5%。",
        route="incremental", occurred_at="2026-09-24T16:40:00",
        received_at="2026-09-25T09:15:00",
        dedupe_key="CS-2026-001:transaction_anomaly:20260924-1850",
        confidence="high")
    _insert_cycle(store, cid, c3, "incremental", "2026-09-25T09:20:00",
                  "2026-09-25T11:50:00", 3,
                  "大额交易异常触发增量调查：单日 1,850 万划转至互保关联方（V3）",
                  trigger_event_id="EE-001-02")
    _insert_task(store, cid, t3, r3, c3, "incremental",
                 "外部事件触发增量调查：交易异常（单日 1,850 万转出至互保关联方）",
                 "2026-09-25T09:20:00", "2026-09-25T11:50:00", trigger="event")
    _insert_evidence(store, cid, c3, r3, "ev-001-301", "account_flow",
                     "监管账户流水复核：2026-09-24 单日转出 1,850 万至深圳市恒信五金制品有限公司"
                     "（互保关联方），备注“货款”但无对应购销合同与物流单据；同日回流 300 万，"
                     "差额 1,550 万滞留对方账户。",
                     source_tool="account_flow", data_period="2026-09",
                     original_source="银行流水", material_ref="监管账户流水202609.xlsx",
                     confidence="high", factual_verification="verified",
                     human_acceptance="accepted", created_at="2026-09-25T10:00:00")
    _insert_evidence(store, cid, c3, r3, "ev-001-302", "supply_chain",
                     "关联对手方核查：恒信五金与借款人存在 1,200 万元互保，近三个月借款人对其采购"
                     "占比升至 31%，与“货款”备注明显不符，疑资金体外循环。",
                     source_tool="supply_chain_mapping", original_source="采购/销售合同台账",
                     factual_verification="verified", human_acceptance="accepted",
                     created_at="2026-09-25T10:40:00")
    _insert_evidence(store, cid, c3, r3, "ev-001-303", "financial",
                     "现金流压力测算：扣除异常划转后可用现金约 430 万，短期债务覆盖率降至 0.21，"
                     "下一期还款来源受损。",
                     source_tool="financial_analysis", data_period="2026-09",
                     original_source="企业财务报表", confidence="high",
                     factual_verification="verified", human_acceptance="accepted",
                     created_at="2026-09-25T11:20:00")
    store.insert("anomalies", {
        "anomaly_id": "an-001-4", "case_id": cid, "cycle_id": c3,
        "evidence_ids": json.dumps(["ev-001-301", "ev-001-302"],
                                   ensure_ascii=False),
        "severity": "high",
        "description": "单日 1,850 万大额转出至互保关联方恒信五金且无交易背景，"
                       "疑资金挪用/体外循环。",
        "status": "open", "created_at": "2026-09-25T11:30:00",
    })
    store.insert("hypotheses", {
        "hypothesis_id": "hyp-001-4", "case_id": cid, "cycle_id": c3,
        "statement": "假设：1,850 万异常划转构成对互保方恒信五金的变相资金支持，"
                     "将与互保代偿风险叠加放大集团传染。",
        "status": "pending",
        "verification_plan": "调取购销合同与物流单据；约谈实际控制人；核查恒信同期资金流向。",
        "supporting_ids": json.dumps(["ev-001-301", "ev-001-302"],
                                     ensure_ascii=False),
        "opposing_ids": "[]",
        "created_at": "2026-09-25T11:35:00", "updated_at": "2026-09-25T11:35:00",
    })
    # 首查遗留假设 hyp-001-3（关联方体外循环）在增量周期被证实
    store.execute(
        "UPDATE hypotheses SET status='verified',"
        " supporting_ids=?, updated_at=? WHERE hypothesis_id=?",
        (json.dumps(["ev-001-301", "ev-001-302"], ensure_ascii=False),
         "2026-09-25T11:40:00", "hyp-001-3"))
    store.audit(cid, "hypothesis.updated", run_id=r3, task_id=t3,
                payload={"hypothesisId": "hyp-001-3", "status": "verified",
                         "cycleId": c3})
    store.insert("findings", {
        "finding_id": "fnd-001-3", "case_id": cid, "cycle_id": c3,
        "hypothesis_id": "hyp-001-3",
        "conclusion": "证实：关联方体外循环成立——1,850 万无贸易背景划转至互保方恒信五金，"
                      "资金链风险与互保代偿风险叠加。",
        "evidence_ids": json.dumps(["ev-001-301", "ev-001-302"], ensure_ascii=False),
        "created_at": "2026-09-25T11:45:00",
    })
    store.insert("investigation_plans", {
        "plan_id": "plan-001-3", "case_id": cid, "cycle_id": c3,
        "title": "流水异常增量核查计划（V3）",
        "items": json.dumps([
            {"step": 1, "action": "监管账户流水明细复核",
             "expectedTools": ["account_flow"], "status": "done"},
            {"step": 2, "action": "异常交易对手方关联核查",
             "expectedTools": ["supply_chain_mapping"], "status": "done"},
            {"step": 3, "action": "款项用途与合同依据核验（约谈实际控制人）",
             "expectedTools": ["field_visit_records"], "status": "pending"},
        ], ensure_ascii=False),
        "status": "active", "created_at": "2026-09-25T09:25:00",
    })
    v3_factors = [
        _factor("repayment_capacity", "high", 74,
                "异常划转后可用现金 430 万，短债覆盖 0.21，偿债来源受损。",
                ["ev-001-303", "ev-001-301"], "financial_analysis"),
        _factor("cashflow", "high", 88,
                "1,850 万异常划转叠加期后回款疲弱，流动性风险骤升。",
                ["ev-001-301", "ev-001-303"], "account_flow"),
        _factor("collateral_coverage", "low", 35,
                "厂房覆盖充足，维持基线；但处置周期长，缓释见效慢。",
                ["ev-001-101"], "financial_analysis"),
        _factor("related_party_contagion", "high", 84,
                "无贸易背景划转互保方恒信五金，体外循环证实，传染敞口显著上调。",
                ["ev-001-301", "ev-001-302"], "supply_chain_mapping"),
        _factor("litigation", "medium", 52,
                "未结诉讼维持基线（320 万，被告），本轮增量未涉新增诉讼。",
                ["ev-001-105"], "court_records"),
        _factor("policy_compliance", "medium", 45,
                "资金用途合规存疑：大额划转无交易背景，贷款用途管控承压。",
                ["ev-001-301"], "account_flow"),
        _factor("data_quality", "high", 68,
                "财报可信度受损维持 V2 判定，收入类数据需重述。",
                ["ev-001-201", "ev-001-202"], "tax_records"),
    ]
    _land_version(store, cid, c3, _draft("增量调查：大额交易异常", "high",
                  "增量调查确认（触发事件：大额交易异常）：单日 1,850 万无贸易背景划转至互保方"
                  "恒信五金，体外循环与互保代偿风险叠加，短债覆盖降至 0.21。风险维持高，"
                  "建议暂缓新增用信并冻结异常账户，处置建议已推送贷后。",
                  v3_factors, "2026-09-25T11:50:00"),
                  open_items=["1,850 万划转用途待企业书面说明", "实际控制人约谈待安排"],
                  recommendation="加强管控：暂缓新增用信，冻结异常划转通道，启动贷后处置预案",
                  run_id=r3, task_id=t3)
    store.audit(cid, "task.completed", run_id=r3, task_id=t3, version_id=3,
                payload={"version": 3, "evidenceCount": 3})

    # ---- 收件箱（含待人工确认事件）----
    _insert_inbox_item(
        store, cid, "INB-001-01", "market_signal", "high",
        "交易异常：单日大额转出 1,850 万至互保关联方恒信五金",
        "监管账户预警：2026-09-24 单日转出 1,850 万元（占授信 92.5%），备注“货款”"
        "但无对应购销合同；已触发增量调查并落 V3，请人工确认是否冻结该划转通道。",
        created_at="2026-09-25T09:20:00", reference_id="EE-001-02", sla_hours=24)
    _insert_inbox_item(
        store, cid, "INB-001-02", "market_signal", "medium",
        "交易异常：季度大额关联往来汇总复核（已核实）",
        "季度复核：关联方往来 6,100 万已完成人工核实，确认与生产经营相关部分约 2,400 万，"
        "其余保持关注。",
        created_at="2026-09-12T10:00:00", status="verified",
        reference_id=None, sla_hours=72, verification_result="confirmed",
        verified_by="PL-001", verified_at="2026-09-13T09:30:00")

    # ---- 示例 Playbook（源自周期 3 流水异常路径）----
    store.insert("playbooks", {
        "playbook_id": "pb-001-flow-anomaly", "name": "流水异常核查 Playbook",
        "version": "1.0", "origin": "case_distilled", "source_case_id": cid,
        "source_cycle_id": c3,
        "applicable": "监管账户大额异常进出的流水复核与对手方核查（涉诉之外的交易类增量事件）",
        "steps": json.dumps([
            {"step": 1, "description": "流水明细复核",
             "requiredEvidence": "监管账户流水对账单",
             "doneCriteria": "异常交易的金额/时间/对手方核实清楚",
             "expectedTools": ["account_flow"], "completedTools": ["account_flow"]},
            {"step": 2, "description": "异常交易对手核查",
             "requiredEvidence": "工商与关联方数据",
             "doneCriteria": "确认对手方是否关联方及资金往来性质",
             "expectedTools": ["supply_chain_mapping"],
             "completedTools": ["supply_chain_mapping"]},
            {"step": 3, "description": "现金流压力测算",
             "requiredEvidence": "现金流量表与短债计划",
             "doneCriteria": "量化异常划转对还款来源的冲击",
             "expectedTools": ["financial_analysis"],
             "completedTools": ["financial_analysis"]},
        ], ensure_ascii=False),
        "used_tools": json.dumps(["account_flow", "supply_chain_mapping",
                                  "financial_analysis"], ensure_ascii=False),
        "created_at": "2026-09-25T12:00:00",
    })
    store.audit(cid, "playbook.distilled", payload={
        "playbookId": "pb-001-flow-anomaly", "name": "流水异常核查 Playbook",
        "cycleId": c3, "toolCount": 3})
    store.update_case(cid, last_event_at="2026-09-25T12:00:00")


# ================================================================
# standard-demo：CS-2026-002 股权独立对照案（历史 V1/V2）
# ================================================================

def _demo_case_002(store: StateStore) -> None:
    cid = "CS-2026-002"
    c1, c2 = "cyc-002-1", "cyc-002-2"
    t1, t2 = "task-002-c1", "task-002-c2"
    r1, r2 = "run-002-c1", "run-002-c2"

    # ---- 周期 1：首查（initial，V1）----
    _insert_cycle(store, cid, c1, "initial", "2026-09-04T09:00:00",
                  "2026-09-04T10:40:00", 1, "续贷首查：平台渠道集中度（V1）")
    _insert_task(store, cid, t1, r1, c1, "initial",
                 "开展续贷首次尽职调查", "2026-09-04T09:00:00",
                 "2026-09-04T10:40:00")
    _insert_evidence(store, cid, c1, r1, "ev-002-101", "financial",
                     "2023-2025 财报：营收 9,650 万（三年 +24%），经营现金流 80 万（趋平），"
                     "前五大客户占比 46%（其中单一头部电商平台占 38%），资产负债率 55%。",
                     source_tool="financial_analysis", data_period="2023-2025",
                     original_source="企业财务报表", material_ref="财报2023-2025.pdf",
                     confidence="high", created_at="2026-09-04T09:30:00")
    _insert_evidence(store, cid, c1, r1, "ev-002-102", "account_flow",
                     "对公流水 2025H2-2026H1：回款高度集中于单一平台结算（T+45），"
                     "存货周转 6.2 次/年，经营性资金周转依赖平台账期。",
                     source_tool="account_flow", data_period="2025H2-2026H1",
                     original_source="银行流水", material_ref="对公流水2025H2-2026H1.csv",
                     confidence="high", created_at="2026-09-04T09:55:00")
    _insert_evidence(store, cid, c1, r1, "ev-002-103", "credit_report",
                     "人行征信：无逾期记录，存量贷款 2 笔均正常还款，外部评级 A-。",
                     source_tool="credit_report", original_source="人行征信报告",
                     material_ref="征信报告202609.pdf", confidence="high",
                     created_at="2026-09-04T10:20:00")
    store.insert("anomalies", {
        "anomaly_id": "an-002-1", "case_id": cid, "cycle_id": c1,
        "evidence_ids": json.dumps(["ev-002-102"], ensure_ascii=False),
        "severity": "medium",
        "description": "单一平台回款占比 38%，渠道集中度过高，平台政策变化将直接冲击经营现金流。",
        "status": "open", "created_at": "2026-09-04T10:25:00",
    })
    store.insert("hypotheses", {
        "hypothesis_id": "hyp-002-1", "case_id": cid, "cycle_id": c1,
        "statement": "假设：续贷期内平台费率与账期波动将直接冲击经营现金流，"
                     "需评估渠道多元化进展以判断缓释能力。",
        "status": "pending",
        "verification_plan": "核查近 6 个月平台费率与账期变化；实地走访核渠道拓展。",
        "supporting_ids": "[]", "opposing_ids": "[]",
        "created_at": "2026-09-04T10:30:00", "updated_at": "2026-09-04T10:30:00",
    })
    store.insert("investigation_plans", {
        "plan_id": "plan-002-1", "case_id": cid, "cycle_id": c1,
        "title": "启润贸易续贷首查计划（V1）",
        "items": json.dumps([
            {"step": 1, "action": "财报与渠道结构分析",
             "expectedTools": ["financial_analysis"], "status": "done"},
            {"step": 2, "action": "回款集中度流水核查",
             "expectedTools": ["account_flow"], "status": "done"},
            {"step": 3, "action": "征信与存量合作核验",
             "expectedTools": ["credit_report"], "status": "done"},
        ], ensure_ascii=False),
        "status": "completed", "created_at": "2026-09-04T09:05:00",
    })
    v1_factors = [
        _factor("repayment_capacity", "low", 30,
                "存量合作无逾期、评级 A-，偿债记录良好。",
                ["ev-002-101", "ev-002-103"], "credit_report"),
        _factor("cashflow", "medium", 48,
                "经营现金流 80 万趋平，回款依赖平台 T+45 结算。",
                ["ev-002-101", "ev-002-102"], "account_flow"),
        _factor("collateral_coverage", "medium", 50,
                "拟以电子元器件存货质押，评估值待第三方确认。",
                ["ev-002-101"], "financial_analysis"),
        _factor("related_party_contagion", "low", 18,
                "股权与关联结构独立，未发现对外担保与集团传染敞口。",
                ["ev-002-103"], "credit_report"),
        _factor("litigation", "low", 12,
                "司法核查无涉诉记录。",
                ["ev-002-103"], "credit_report"),
        _factor("policy_compliance", "low", 20,
                "黑名单/纳税/社保核验无异常。",
                ["ev-002-103"], "credit_report"),
        _factor("data_quality", "low", 25,
                "财报口径清晰，与流水、征信交叉勾稽一致。",
                ["ev-002-101", "ev-002-102"], "financial_analysis"),
    ]
    _land_version(store, cid, c1, _draft("初始调查", "medium",
                  "续贷首查完成：经营稳健、还款记录良好，但单一平台渠道集中度 38% 是核心变量，"
                  "存货质押增信方案待评估。综合风险中等。",
                  v1_factors, "2026-09-04T10:40:00"),
                  recommendation="可续贷：核实渠道多元化进展后再定增信方案",
                  run_id=r1, task_id=t1)
    store.audit(cid, "task.completed", run_id=r1, task_id=t1, version_id=1,
                payload={"version": 1, "evidenceCount": 3})

    # ---- 周期 2：定向核实（targeted，V2）----
    _insert_cycle(store, cid, c2, "targeted", "2026-09-12T09:30:00",
                  "2026-09-12T11:20:00", 2, "定向核实：平台费率与渠道多元化（V2）")
    _insert_task(store, cid, t2, r2, c2, "targeted",
                 "定向核实平台费率变化与渠道多元化进展", "2026-09-12T09:30:00",
                 "2026-09-12T11:20:00")
    _insert_evidence(store, cid, c2, r2, "ev-002-201", "account_flow",
                     "平台费率核查：2026Q2 起平台服务费率上调 2.1 个百分点，"
                     "结算账期由 T+45 延长至 T+60，测算年化利润侵蚀约两成。",
                     source_tool="account_flow", data_period="2026Q2-Q3",
                     original_source="平台结算单", material_ref="平台费率对账单2026Q2Q3.xlsx",
                     confidence="high", factual_verification="verified",
                     human_acceptance="accepted", created_at="2026-09-12T10:10:00")
    _insert_evidence(store, cid, c2, r2, "ev-002-202", "field_visit",
                     "实地走访 2026-09-12：仓库备货正常、周转有序；企业已开通两条二级分销渠道"
                     "（合计收入占比 11%），渠道多元化初见成效。",
                     source_tool="field_visit_records", source_type="human",
                     original_source="实地走访记录", material_ref="走访记录20260912.docx",
                     factual_verification="verified", human_acceptance="accepted",
                     created_at="2026-09-12T10:50:00")
    store.execute(
        "UPDATE hypotheses SET status='verified',"
        " supporting_ids=?, opposing_ids=?, updated_at=? WHERE hypothesis_id=?",
        (json.dumps(["ev-002-201"], ensure_ascii=False),
         json.dumps(["ev-002-202"], ensure_ascii=False),
         "2026-09-12T11:10:00", "hyp-002-1"))
    store.audit(cid, "hypothesis.updated", run_id=r2, task_id=t2,
                payload={"hypothesisId": "hyp-002-1", "status": "verified",
                         "cycleId": c2})
    store.insert("findings", {
        "finding_id": "fnd-002-1", "case_id": cid, "cycle_id": c2,
        "hypothesis_id": "hyp-002-1",
        "conclusion": "证实：平台费率上行与账期拉长将压缩续贷期内经营现金流（约两成）；"
                      "但二级渠道增长（占比 11%）可部分对冲，渠道风险可控。",
        "evidence_ids": json.dumps(["ev-002-201", "ev-002-202"], ensure_ascii=False),
        "created_at": "2026-09-12T11:15:00",
    })
    store.insert("investigation_plans", {
        "plan_id": "plan-002-2", "case_id": cid, "cycle_id": c2,
        "title": "平台渠道风险定向核实计划（V2）",
        "items": json.dumps([
            {"step": 1, "action": "平台费率与账期变化核查",
             "expectedTools": ["account_flow"], "status": "done"},
            {"step": 2, "action": "渠道多元化实地走访",
             "expectedTools": ["field_visit_records"], "status": "done"},
        ], ensure_ascii=False),
        "status": "completed", "created_at": "2026-09-12T09:35:00",
    })
    v2_factors = [
        # 分数 30→32 的变化由本周期费率证据驱动：引用 ev-002-201（cyc-002-2）
        # 满足 factor_cites_cycle_evidence；ev-002-103 为维持性基线引用
        _factor("repayment_capacity", "low", 32,
                "偿债记录良好维持基线，费率冲击规模有限。",
                ["ev-002-201", "ev-002-103"], "credit_report"),
        _factor("cashflow", "medium", 55,
                "平台费率 +2.1pct、账期 T+45→T+60，现金流年化承压（约两成）。",
                ["ev-002-201"], "account_flow"),
        _factor("collateral_coverage", "medium", 50,
                "存货质押方案维持，待第三方评估确认。",
                ["ev-002-101"], "financial_analysis"),
        _factor("related_party_contagion", "low", 20,
                "渠道依赖仍集中（38%），但二级渠道占比升至 11%，缓释初现。",
                ["ev-002-201", "ev-002-202"], "field_visit_records"),
        _factor("litigation", "low", 12,
                "无涉诉记录，维持基线。",
                ["ev-002-103"], "credit_report"),
        _factor("policy_compliance", "low", 20,
                "合规核验无异常，维持基线。",
                ["ev-002-103"], "credit_report"),
        _factor("data_quality", "low", 25,
                "证据勾稽一致，维持基线。",
                ["ev-002-201", "ev-002-202"], "account_flow"),
    ]
    _land_version(store, cid, c2, _draft("定向核实：平台渠道风险", "medium",
                  "定向核实完成：平台费率上行与账期拉长对现金流形成明显压制，"
                  "但渠道多元化初见成效且偿债记录良好，综合风险维持中等。"
                  "建议续贷额度维持 500 万并加存货质押动态监控。",
                  v2_factors, "2026-09-12T11:20:00"),
                  recommendation="可续贷：额度维持 500 万，存货质押动态监控，关注平台政策变化",
                  run_id=r2, task_id=t2)
    store.audit(cid, "task.completed", run_id=r2, task_id=t2, version_id=2,
                payload={"version": 2, "evidenceCount": 2})

    # ---- 外部事件：新财报到达（incremental）----
    _insert_external_event(
        store, cid, "EE-002-01", "financial_report_update",
        "核心系统提示：借款企业报送 2026 年三季度报表，营收 7,120 万（同比 -6.3%），"
        "应收账款周转天数升至 98 天，关注渠道分流对回款的影响。",
        route="incremental", occurred_at="2026-09-28T16:00:00",
        received_at="2026-09-29T08:30:00",
        dedupe_key="CS-2026-002:financial_report_update:2026Q3")
    _insert_inbox_item(
        store, cid, "INB-002-01", "borrower_request", "medium",
        "财报更新：2026 年三季度报表到达",
        "三季度营收同比 -6.3%、应收周转天数升至 98 天；已按增量事件受理，"
        "请人工确认是否发起增量调查。",
        created_at="2026-09-29T08:30:00", reference_id="EE-002-01", sla_hours=72)
    store.update_case(cid, last_event_at="2026-09-29T08:30:00")


# ================================================================
# standard-demo：CS-2026-003 关联担保簇案（基础档案 + 宏远风险传导类演示事件）
# ================================================================

def _demo_case_003(store: StateStore) -> None:
    cid = "CS-2026-003"
    # 诉讼事件（互保方宏远被诉 → 对恒信构成传染事件）
    _insert_external_event(
        store, cid, "EE-003-01", "lawsuit",
        "司法推送：互保方深圳市宏远精密制造有限公司因设备采购合同纠纷被列为被告"
        "（标的 890 万，2026-09-22 立案），关注互保代偿传导风险。",
        route="incremental", occurred_at="2026-09-22T10:30:00",
        received_at="2026-09-26T09:00:00",
        dedupe_key="CS-2026-003:lawsuit:COURT-SZ-2026-8900",
        confidence="high")
    _insert_inbox_item(
        store, cid, "INB-003-01", "judicial", "high",
        "重大诉讼：互保方宏远精密被诉 890 万",
        "互保方深圳市宏远精密制造有限公司新增买卖合同纠纷被诉（标的 890 万），"
        "与本案 1,200 万互保敞口直接相关，请人工确认代偿风险评估安排。",
        created_at="2026-09-26T09:00:00", reference_id="EE-003-01", sla_hours=24)
    # 担保人评级下调（incremental）
    _insert_external_event(
        store, cid, "EE-003-02", "guarantor_downgrade",
        "评级机构通报：担保人深圳市宏远精密制造有限公司外部评级由 BBB 下调至 BB"
        "（展望负面），关注其代偿能力变化。",
        route="incremental", occurred_at="2026-09-26T15:00:00",
        received_at="2026-09-26T15:20:00",
        dedupe_key="CS-2026-003:guarantor_downgrade:BBB-to-BB",
        confidence="high")
    _insert_inbox_item(
        store, cid, "INB-003-02", "external_risk_event", "high",
        "担保人评级下调：宏远精密 BBB→BB",
        "担保人宏远精密外部评级下调至 BB（展望负面），本案互保与担保敞口需重估，"
        "请人工确认后续核查安排。",
        created_at="2026-09-26T15:20:00", reference_id="EE-003-02", sla_hours=24)
    # 重复事件（同 dedupeKey 重复投递 → duplicate，不重复调查）
    _insert_external_event(
        store, cid, "EE-003-03", "guarantor_downgrade",
        "（重复投递样例）评级机构同一通报经第二渠道再次推送：担保人宏远精密评级 BBB→BB；"
        "系统按 dedupeKey 命中识别为重复事件（isNew=false），不再重复触发调查。",
        route="duplicate", occurred_at="2026-09-26T15:00:00",
        received_at="2026-09-26T18:05:00",
        dedupe_key="CS-2026-003:guarantor_downgrade:BBB-to-BB")
    # 24 小时窗口内同类事件（suppressed，抑制留痕）
    _insert_external_event(
        store, cid, "EE-003-04", "guarantor_downgrade",
        "（抑制样例）市场资讯渠道推送：宏远精密被列入评级观察名单（24 小时窗口内同类事件），"
        "系统抑制留痕（suppressed），不重复触发增量调查。",
        route="suppressed", occurred_at="2026-09-27T09:40:00",
        received_at="2026-09-27T09:45:00",
        dedupe_key="CS-2026-003:guarantor_downgrade:watchlist-20260927")
    store.update_case(cid, last_event_at="2026-09-27T09:45:00")


# ================================================================
# standard-demo：CS-2026-004 环评负例（基础档案 + 关闭案件迟到事件演示样例）
# ================================================================

def _demo_case_004(store: StateStore) -> None:
    cid = "CS-2026-004"
    c1 = "cyc-004-1"
    t1, r1 = "task-004-c1", "run-004-c1"

    # ---- 周期 1：首查（initial，V1）——无资料案保留 unknown 对照（R34 §7 顺序 2）----
    # 教学段②条件二：非主案存在 level='unknown' 因子行。材料缺口如实
    # 记录（不编造结论）：环评整改验收材料未取得 → 七因子全 unknown、
    # current_risk_level=unknown，缺资料明确"未评估"，不冒充已评估
    _insert_cycle(store, cid, c1, "initial", "2026-09-12T09:00:00",
                  "2026-09-12T09:50:00", 1, "无资料案首查：核心材料未取得，保留 unknown（V1）")
    _insert_task(store, cid, t1, r1, c1, "initial",
                 "开展首查（环评整改验收材料未取得）", "2026-09-12T09:00:00",
                 "2026-09-12T09:50:00")
    _insert_evidence(store, cid, c1, r1, "ev-004-101", "field_visit",
                     "材料缺口记录：环评整改验收证明、整改后环保监测报告及近一期财报"
                     "均未取得；本案核心评估维度（环保合规/现金流/偿债能力）无可用资料，"
                     "各维度保持未评估（unknown），不编造结论。",
                     source_tool="field_visit_records", source_type="human",
                     original_source="调查材料清单", material_ref="材料缺口清单20260912.docx",
                     created_at="2026-09-12T09:30:00")
    v1_factors = [
        _factor("repayment_capacity", "unknown", None,
                "资料未取得，未评估，不编造结论。", [], None),
        _factor("cashflow", "unknown", None,
                "资料未取得，未评估，不编造结论。", [], None),
        _factor("collateral_coverage", "unknown", None,
                "资料未取得，未评估，不编造结论。", [], None),
        _factor("related_party_contagion", "unknown", None,
                "资料未取得，未评估，不编造结论。", [], None),
        _factor("litigation", "unknown", None,
                "资料未取得，未评估，不编造结论。", [], None),
        _factor("policy_compliance", "unknown", None,
                "资料未取得，未评估，不编造结论（环评未通过事实由政策评估 blocking 呈现）。",
                [], None),
        _factor("data_quality", "unknown", None,
                "资料未取得，未评估，不编造结论。", [], None),
    ]
    # _land_version 落 current_risk_level=unknown；案件进入待补充材料阶段
    # （教学段②条件三前提：auto_resumed 事件需 awaiting_materials 阶段产生）
    _land_version(store, cid, c1, _draft("无资料案首查（材料未取得）", "unknown",
                  "首查完成：环评整改验收材料与核心财务资料未取得，七个风险维度均保持"
                  "未评估（unknown）；已转待补充材料阶段，材料齐备后恢复调查。",
                  v1_factors, "2026-09-12T09:50:00"),
                  open_items=["环评整改验收证明", "整改后环保监测报告", "近一期财务报表"],
                  recommendation="待补充材料：环评整改验收证明与财务资料齐备后恢复调查评估",
                  run_id=r1, task_id=t1)
    store.audit(cid, "task.completed", run_id=r1, task_id=t1, version_id=1,
                payload={"version": 1, "evidenceCount": 1})

    # ---- 补材料恢复链：awaiting_materials → 财报事件 auto_resumed ----
    # 教学段②条件三：route='auto_resumed' 事件（材料补齐后自动恢复调查）
    store.update_case(cid, stage="awaiting_materials",
                      waiting_reason="待补充环评整改验收材料与财务资料")
    store.audit(cid, "case.stage_changed", payload={
        "from": "investigating", "to": "awaiting_materials",
        "detail": "首查材料缺口，转待补充材料（waiting_reason 留痕）"})
    _insert_external_event(
        store, cid, "EE-004-02", "financial_report_update",
        "企业报送补充材料：2026 年 1-8 月财务报表及环评整改阶段监测数据"
        "（材料齐备，案件自 awaiting_materials 自动恢复调查）。",
        route="auto_resumed", occurred_at="2026-09-15T10:00:00",
        received_at="2026-09-15T10:05:00",
        dedupe_key="CS-2026-004:financial_report_update:2026-supplement")
    _insert_inbox_item(
        store, cid, "INB-004-01", "borrower_request", "medium",
        "材料补齐：财报与环评监测数据已报送",
        "企业补报 2026 年 1-8 月财报与环评整改监测数据；案件已自动恢复调查"
        "（auto_resumed），请人工确认后续核查安排。",
        created_at="2026-09-15T10:05:00", reference_id="EE-004-02", sla_hours=72)
    # auto_resumed 复原阶段与等待理由（与 events.deliver_event 运行时行为
    # 一致：route 命中即清空 waiting_reason、回 investigating 继续调查）
    store.update_case(cid, stage="investigating", waiting_reason="")
    store.audit(cid, "case.stage_changed", payload={
        "from": "awaiting_materials", "to": "investigating",
        "detail": "材料齐备自动恢复调查（auto_resumed）"})

    # ---- 关闭案件的迟到事件（dismissed 只留痕）演示样例 ----
    # 演示清单条目，说明该类事件在案件已 rejected/closed 时的预期路由。
    _insert_external_event(
        store, cid, "EE-004-01", "environmental_penalty",
        "（关闭案件迟到事件样例）环保部门复查通知：限期整改期满未通过验收。"
        "若案件已拒贷/关闭（rejected/closed），此类迟到事件只留痕（dismissed），"
        "不触发增量调查；本案当前仍处调查中，环评未通过事实由政策评估 blocking 呈现。",
        route="dismissed", occurred_at="2026-09-20T10:00:00",
        received_at="2026-09-20T10:10:00",
        dedupe_key="CS-2026-004:environmental_penalty:recheck-202609")
    store.update_case(cid, last_event_at="2026-09-20T10:10:00")


# ================================================================
# standard-demo：Playbook 跨案复用种子（教学段③采用/拒绝记录）
# ================================================================

def _demo_playbook_applications(store: StateStore) -> None:
    """教学段③：standard-demo 预载一条采用记录（沿用 pb-001-flow-anomaly
    → 目标案 CS-2026-002），沿用源案 001 周期 3 沉淀。

    R35/P2-2（PRELOAD-ADOPTION-PLAN）：adopt 决定必须落地目标案调查计划
    （与运行时 dashboard.apply_playbook adopt 分支同构——"采用"说明方法
    如何进入目标案，不把采用当执行完成）。计划项镜像 apply_playbook 对
    扁平结构 steps 的转换：goal=[Playbook] 前缀 + 归一 skill + type/owner
    /manualNote 补缺省 + status='planned' + source='playbook'，另附
    "复用源案工具路径"人工项；不复制源案事实（无源案证据 id/结论）。
    """
    # 采用计划（apply_playbook 同款结构；承载周期沿用目标案最近周期
    # cyc-002-1——002 已有 V1/V2 历史周期，采用挂最近周期与运行时一致）
    plan_items = [
        {"goal": "[Playbook] 流水明细复核", "skill": "cashflow_analysis",
         "precondition": "", "requiredEvidence": "监管账户流水对账单",
         "doneCriteria": "异常交易的金额/时间/对手方核实清楚",
         "type": "tool", "owner": "", "manualNote": "",
         "status": "planned", "source": "playbook"},
        {"goal": "[Playbook] 异常交易对手核查", "skill": "related_party",
         "precondition": "", "requiredEvidence": "工商与关联方数据",
         "doneCriteria": "确认对手方是否关联方及资金往来性质",
         "type": "tool", "owner": "", "manualNote": "",
         "status": "planned", "source": "playbook"},
        {"goal": "[Playbook] 现金流压力测算", "skill": "financial_analysis",
         "precondition": "", "requiredEvidence": "现金流量表与短债计划",
         "doneCriteria": "量化异常划转对还款来源的冲击",
         "type": "tool", "owner": "", "manualNote": "",
         "status": "planned", "source": "playbook"},
        {"goal": "[Playbook] 复用源案工具路径：account_flow、"
                 "supply_chain_mapping、financial_analysis",
         "skill": "", "precondition": "", "requiredEvidence": "",
         "doneCriteria": "",
         "type": "manual", "owner": "信贷调查岗",
         "manualNote": "按上述工具路径组织调查，执行留痕于本案周期轨迹",
         "status": "planned", "source": "playbook"},
    ]
    store.insert("investigation_plans", {
        "plan_id": "plan-002-pb1", "case_id": "CS-2026-002",
        "cycle_id": "cyc-002-1",
        "title": "Playbook 采用：流水异常核查 Playbook（CS-2026-001）",
        "items": json.dumps(plan_items, ensure_ascii=False),
        "status": "active", "created_at": "2026-09-26T10:00:00",
    })
    store.insert("playbook_applications", {
        "application_id": "pba-001-flow-to-002", "playbook_id": "pb-001-flow-anomaly",
        "target_case_id": "CS-2026-002", "source_case_id": "CS-2026-001",
        "decision": "adopt",
        "reason": "002 续贷场景存在平台回款集中风险，参考 001 流水异常核查路径"
                  "（流水复核→对手方核查→现金流压力测算）组织调查。",
        "plan_id": "plan-002-pb1", "operator": "信贷调查岗-RM-002",
        "created_at": "2026-09-26T10:00:00",
    })
    store.audit("CS-2026-002", "playbook.applied", payload={
        "playbookId": "pb-001-flow-anomaly",
        "applicationId": "pba-001-flow-to-002", "sourceCaseId": "CS-2026-001",
        "reason": "002 续贷场景存在平台回款集中风险，参考 001 流水异常核查路径"
                  "（流水复核→对手方核查→现金流压力测算）组织调查。",
        "planId": "plan-002-pb1", "operator": "信贷调查岗-RM-002",
        "note": "经验复用为参考线索，不冒充本案事实"})


_DEMO_CASE_LOADERS = {
    "CS-2026-001": _demo_case_001,
    "CS-2026-002": _demo_case_002,
    "CS-2026-003": _demo_case_003,
    "CS-2026-004": _demo_case_004,
}


# ================================================================
# 对外 API
# ================================================================

def seed(store: StateStore, scenario: str = "standard-demo") -> Dict[str, Any]:
    """按场景全部重建种子数据（保留既有政策包；空库时初始化 2026.09 六规则包）。

    scenario: standard-demo（预载状态浏览） | case-story（九步故事从零起点）
    """
    if scenario not in SCENARIOS:
        raise ValueError(f"scenario must be one of {SCENARIOS}")
    ts = now_iso()
    with store.tx() as conn:
        for table in _FULL_RESET_TABLES:
            conn.execute(f"DELETE FROM {table}")
        conn.execute("DELETE FROM playbooks")
        # R34/S2：全量 seed 清采用记录（_FULL_RESET_TABLES 不含该表，
        # 跨场景重放（standard→case-story→standard）时幂等）
        conn.execute("DELETE FROM playbook_applications")

    _ensure_policy_pack(store)

    for c in CASES:
        _insert_case(store, c)

    if scenario == "standard-demo":
        for loader in _DEMO_CASE_LOADERS.values():
            loader(store)
        # 教学段③（R34 §7 顺序 2）：Playbook 采用/拒绝种子记录
        _demo_playbook_applications(store)

    store.set_meta("seedVersion", SEED_VERSION)
    store.set_meta("scenario", scenario)
    store.audit(None, "seed.reset", payload={
        "scenario": scenario, "seedVersion": SEED_VERSION, "ts": ts,
        "cases": len(CASES)})
    return {"ok": True, "seedVersion": SEED_VERSION, "scenario": scenario,
            "cases": len(CASES)}


def reset_case(store: StateStore, case_id: str,
               scenario: Optional[str] = None) -> Dict[str, Any]:
    """单案重置：只清并重建该案全部关联行，不触碰其他案件与政策包。

    - scenario 缺省时沿用库内当前场景（meta.scenario，缺省 standard-demo）；
    - 重建后该案回到该场景下的种子态：
      * case-story：基础档案（V0）；
      * standard-demo：CS-2026-001 重建多周期 V3 预载、CS-2026-002 重建 V1/V2、
        CS-2026-003/004 重建基础档案与演示事件/收件箱；
    - 该案无运行中任务由路由层保证（运行任务冲突返回 409），此处不做检查。
    """
    if case_id not in CASE_BY_ID:
        raise KeyError(case_id)
    if scenario is None:
        scenario = store.get_meta("scenario", "standard-demo") or "standard-demo"
    if scenario not in SCENARIOS:
        raise ValueError(f"scenario must be one of {SCENARIOS}")

    with store.tx() as conn:
        for table in _CASE_TABLES:
            conn.execute(f"DELETE FROM {table} WHERE case_id=?", (case_id,))
        conn.execute("DELETE FROM playbooks WHERE source_case_id=?", (case_id,))
        # R34/S2：采用/拒绝记录按目标案清理（004 夹具不产生采用记录，
        # 但单案重置目标案含 002 时须一并重建，避免孤儿 application 行）
        conn.execute("DELETE FROM playbook_applications WHERE target_case_id=?",
                     (case_id,))

    _ensure_policy_pack(store)
    _insert_case(store, CASE_BY_ID[case_id])
    if scenario == "standard-demo":
        loader = _DEMO_CASE_LOADERS.get(case_id)
        if loader:
            loader(store)
        # 教学段③：采用/拒绝种子记录随 standard-demo 单案重置重建
        # （目标案 002 重置后仍保留跨案复用记录；非目标案重置幂等跳过）
        if case_id == "CS-2026-002":
            _demo_playbook_applications(store)

    store.audit(None, "seed.case_reset", payload={
        "caseId": case_id, "scenario": scenario, "seedVersion": SEED_VERSION})
    case = store.get_case(case_id)
    return {"ok": True, "caseId": case_id,
            "version": case["current_version"] if case else 0}
