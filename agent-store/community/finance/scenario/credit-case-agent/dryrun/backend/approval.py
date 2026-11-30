# -*- coding: utf-8 -*-
"""阶段C：Policy-as-Code 评估 + 人工条件审批 + 合同一致性 + 放款门禁。

确定性规则引擎负责阈值比较与门禁判断；LLM 不参与数值判断。
所有状态迁移写 SQLite 并追加审计事件。
"""
from __future__ import annotations

import json
from typing import Any, Dict, List, Optional, Tuple

from state_store import StateStore, now_iso, new_id

# 案件政策事实（policyFacts；演示数据，由 seed 同源维护）
# REQ-0034：blacklist/industryCategory/environmentalCompliance/taxStatus/
#           socialSecurityArrears/fixedAssetCollateral
CASE_METRICS = {
    "CS-2026-001": {
        "policyFacts": {
            "blacklist": False,
            "industryCategory": "制造业",
            "environmentalCompliance": "通过",
            "taxStatus": "正常",
            "socialSecurityArrears": "无",
            "fixedAssetCollateral": "自有工业厂房（评估值 1.6 亿）",
        },
    },
    "CS-2026-002": {
        "policyFacts": {
            "blacklist": False,
            "industryCategory": "批发零售",
            "environmentalCompliance": "通过",
            "taxStatus": "正常",
            "socialSecurityArrears": "无",
            "fixedAssetCollateral": "应收账款质押（评估值 900 万）",
        },
    },
    "CS-2026-003": {
        "policyFacts": {
            "blacklist": False,
            "industryCategory": "批发零售",
            "environmentalCompliance": "通过",
            "taxStatus": "正常",
            "socialSecurityArrears": "无",
            "fixedAssetCollateral": "存货质押（评估值 500 万）",
        },
    },
    "CS-2026-004": {
        "policyFacts": {
            "blacklist": False,
            "industryCategory": "制造业",
            "environmentalCompliance": "未通过（限期整改）",
            "taxStatus": "正常",
            "socialSecurityArrears": "无",
            "fixedAssetCollateral": "生产设备抵押（评估值 350 万）",
        },
    },
}

# 部署版阶段枚举（REQ r2 5.1）：intake/investigating/awaiting_materials/approved/
# rejected/post_loan/watchlist/closed；合同核对与放款是 approved 阶段下的业务动作
ALL_STAGES = ("intake", "investigating", "awaiting_materials", "approved",
              "rejected", "post_loan", "watchlist", "closed")

STAGE_LABELS = {
    "intake": "受理", "investigating": "调查中", "awaiting_materials": "待补充材料",
    "approved": "已批准", "rejected": "已拒贷", "post_loan": "贷后监控",
    "watchlist": "观察名单", "closed": "已关闭",
}

# 合法阶段迁移（REQ-0032：非法迁移 422；拒贷/关闭可人工"重新评估"回 investigating）
STAGE_TRANSITIONS = {
    "intake": {"investigating", "rejected", "closed"},
    "investigating": {"awaiting_materials", "approved", "rejected", "watchlist", "closed"},
    "awaiting_materials": {"investigating", "approved", "rejected", "closed"},
    "approved": {"post_loan", "rejected", "closed", "investigating"},
    "rejected": {"investigating", "closed"},
    "post_loan": {"watchlist", "closed", "investigating"},
    "watchlist": {"post_loan", "closed", "investigating"},
    "closed": {"investigating"},
}

# 放款允许的前置阶段（approved 下的业务动作）
DISBURSE_ALLOWED_STAGES = ("approved",)


class GateError(Exception):
    """放款门禁/业务前置条件不满足。HTTP 422。"""

    def __init__(self, reasons: List[str]):
        self.reasons = reasons
        super().__init__("; ".join(reasons))


# ---------------------------------------------------------------- Policy-as-Code

# DSL 支持的运算符（REQ-0034：未知 op 不放行）
_DSL_OPS = {"equals", "in", "not_empty", "prefix"}


def _cmp(value: Any, operator: str, threshold: Any) -> Optional[bool]:
    """确定性数值/字符串比较（合同一致性矩阵用）。无法比较返回 None。"""
    try:
        if operator == "<=":
            return value <= threshold
        if operator == ">=":
            return value >= threshold
        if operator == "<":
            return value < threshold
        if operator == ">":
            return value > threshold
        if operator == "==":
            if isinstance(threshold, bool) or isinstance(value, bool):
                return bool(value) == bool(threshold)
            return value == threshold
        if operator == "!=":
            return value != threshold
    except TypeError:
        return None
    return None


# scope 解释：all=全案适用；manufacturing=仅制造业；fixed_asset_loan=仅固定资产贷款
def _scope_applies(scope: str, case: Dict[str, Any]) -> bool:
    if scope == "all":
        return True
    if scope == "manufacturing":
        return (case.get("industry") or "").startswith("制造业")
    if scope == "fixed_asset_loan":
        return (case.get("product") or "") == "固定资产贷款"
    return False


def _eval_dsl(fact_value: Any, op: str, value: Any, values: List[Any]) -> Optional[bool]:
    """执行 DSL 运算：True=pass / False=fail / None=不可判（data_missing）。"""
    if op == "equals":
        # 精确比较（布尔/字符串整值）；不做子串匹配
        if fact_value is None:
            return None
        return fact_value == value
    if op == "in":
        # 集合整值匹配；“未通过（限期整改）”不因包含“通过”而误过
        if fact_value is None:
            return None
        return fact_value in (values or [])
    if op == "not_empty":
        # 存在性检查：非空字符串或真值
        if fact_value is None:
            return None
        if isinstance(fact_value, str):
            return fact_value.strip() != ""
        return bool(fact_value)
    if op == "prefix":
        if not isinstance(fact_value, str):
            return None
        return any(fact_value.startswith(v) for v in (values or []) if isinstance(v, str))
    return None  # 未知运算符：不放行


def _load_pack(store: StateStore, pack_id: Optional[int]):
    if pack_id is None:
        pack = store.query_one(
            "SELECT * FROM policy_packs WHERE active=1 ORDER BY pack_id DESC")
    else:
        pack = store.query_one("SELECT * FROM policy_packs WHERE pack_id=?", (pack_id,))
    if not pack:
        raise KeyError("policy pack not found")
    return pack


def _compute_policy(store: StateStore, case_id: str, pack: Dict[str, Any]) -> Dict[str, Any]:
    """纯计算：案件事实 × 政策包规则 → hits。不写任何表（重放零副作用的基础）。"""
    case = store.get_case(case_id)
    if not case:
        raise KeyError(case_id)

    rules: List[Dict[str, Any]] = json.loads(pack["rules_json"])
    facts_all = CASE_METRICS.get(case_id, {})
    facts: Dict[str, Any] = facts_all.get("policyFacts", {})

    hits: List[Dict[str, Any]] = []
    for rule in rules:
        dsl = rule.get("dsl", {})
        rid = rule["id"]
        op = dsl.get("op", "")
        scope = dsl.get("scope", "all")
        fail_result = dsl.get("failResult", "hit")
        template = dsl.get("detailTemplate", "")
        expect = dsl.get("value")
        expect_values = dsl.get("values", [])

        # scope 过滤：不适用本案的规则跳过
        if not _scope_applies(scope, case):
            hits.append({
                "ruleId": rid, "result": "skip",
                "inputValue": None, "threshold": json.dumps(
                    {"op": op, "value": expect, "values": expect_values}, ensure_ascii=False),
                "detail": f"规则 {rid} 适用范围 {scope} 不含本案（{case.get('industry')}/{case.get('product')}）",
            })
            continue

        # 事实提取：dsl.fact 形如 policyFacts.xxx
        fact_key = dsl.get("fact", "").split(".", 1)[-1]
        fact_value = facts.get(fact_key)

        if op not in _DSL_OPS:
            ok, reason = None, "未知运算符，不放行"
        else:
            ok = _eval_dsl(fact_value, op, expect, expect_values)
            reason = "data_missing" if ok is None else ""

        if ok is True:
            result = "pass"
        elif ok is False:
            result = fail_result  # hit 或 manual_review
        else:
            result = "manual_review"  # 缺失/未知 → 转人工，不默认 pass

        detail = template.replace("{value}", str(fact_value)) if template else f"{fact_key}={fact_value}"
        if reason:
            detail = f"{detail}（{reason}）"
        if ok is False and result == "hit":
            detail = f"违反（{rule['name']}）：{detail}"

        hits.append({
            "ruleId": rid, "result": result,
            "inputValue": json.dumps(fact_value, ensure_ascii=False),
            "threshold": json.dumps({"op": op, "value": expect, "values": expect_values},
                                    ensure_ascii=False),
            "detail": detail,
        })

    high_hits = []
    for h in hits:
        if h["result"] != "hit":
            continue
        rule = next((r for r in rules if r["id"] == h["ruleId"]), {})
        if rule.get("severity") == "blocking":
            high_hits.append(h)
    return {
        "packId": pack["pack_id"], "version": pack["version"],
        "hits": hits, "highHitRules": [h["ruleId"] for h in high_hits],
    }


def evaluate_policy(store: StateStore, case_id: str,
                    pack_id: Optional[int] = None) -> Dict[str, Any]:
    """正式政策评估：确定性计算并落 rule_hits + 审计（REQ-0034）。

    - scope 不适用的规则跳过（result=skip，不落 hit）；
    - 事实缺失 / 未知运算符 → data_missing → manual_review，不默认 pass；
    - failResult 决定未通过时的呈现（hit / manual_review）。
    """
    pack = _load_pack(store, pack_id)
    result = _compute_policy(store, case_id, pack)
    for h in result["hits"]:
        if h["result"] == "skip":
            continue
        ts = now_iso()  # R45：同秒各 hit 独立取号
        store.insert("rule_hits", {
            "hit_id": new_id("rh"), "case_id": case_id, "pack_id": pack["pack_id"],
            "rule_id": h["ruleId"],
            "input_value": h["inputValue"], "threshold": h["threshold"],
            "result": h["result"], "detail": h["detail"], "created_at": ts,
            "seq": store.next_seq(case_id, ts),
        })
    store.audit(case_id, "policy.checked", payload={
        "packId": pack["pack_id"], "version": pack["version"],
        "ruleCount": len(result["hits"]),
        "hitCount": sum(1 for h in result["hits"] if h["result"] == "hit"),
        "highHitRules": result["highHitRules"],
    })
    return result


def replay_policy(store: StateStore, case_id: str, pack_id: int) -> Dict[str, Any]:
    """模拟重放（REQ-0034/0008）：当前事实 × 选中政策版本，纯计算。

    零业务副作用：不写 rule_hits / decisions / 风险版本，只追加 policy.replayed 审计。
    """
    pack = _load_pack(store, pack_id)
    result = _compute_policy(store, case_id, pack)
    store.audit(case_id, "policy.replayed", payload={
        "packId": pack["pack_id"], "version": pack["version"],
        "hitRules": [h["ruleId"] for h in result["hits"] if h["result"] == "hit"],
        "note": "模拟重放：不改变正式命中、决定与风险状态",
    })
    return {"packId": pack["pack_id"], "version": pack["version"],
            "hits": result["hits"], "highHitRules": result["highHitRules"],
            "replayOnly": True}


def publish_policy_pack(store: StateStore, version: str, rules: List[Dict[str, Any]],
                        effective_from: Optional[str] = None, note: str = "",
                        operator: str = "政策管理岗") -> Dict[str, Any]:
    """发布新政策包：即时切换活跃包（旧包保留、active=0）。"""
    if not (version or "").strip():
        raise ValueError("version required")
    if not isinstance(rules, list) or not rules:
        raise ValueError("rules must be non-empty list")
    for i, r in enumerate(rules):
        if not isinstance(r, dict) or not r.get("id") or not r.get("name"):
            raise ValueError(f"rules[{i}] 缺少 id/name")
        dsl = r.get("dsl")
        if not isinstance(dsl, dict) or not dsl.get("fact") or not dsl.get("op"):
            raise ValueError(f"rules[{i}].dsl 缺少 fact/op")
    with store.tx() as conn:
        conn.execute("UPDATE policy_packs SET active=0 WHERE active=1")
    store.insert("policy_packs", {
        "version": version.strip(),
        "effective_from": effective_from or now_iso()[:10],
        "rules_json": json.dumps(rules, ensure_ascii=False),
        "note": note, "operator": operator, "active": 1, "created_at": now_iso(),
    })
    pack = store.query_one(
        "SELECT * FROM policy_packs WHERE version=? AND active=1 ORDER BY pack_id DESC",
        (version.strip(),))
    store.audit(None, "policy.published", payload={
        "packId": pack["pack_id"], "version": version, "ruleCount": len(rules),
        "operator": operator, "note": note})
    return {"packId": pack["pack_id"], "version": version, "active": True,
            "ruleCount": len(rules)}


def create_policy_exception(store: StateStore, case_id: str, rule_id: str,
                            reason: str, operator: str = "审批人") -> Dict[str, Any]:
    """案件政策例外：保留原命中，记录理由与操作者（REQ-0034）。"""
    if not store.get_case(case_id):
        raise KeyError(case_id)
    if not (rule_id or "").strip():
        raise ValueError("ruleId required")
    if not (reason or "").strip():
        raise ValueError("reason required")
    exception_id = new_id("pex")
    store.insert("policy_exceptions", {
        "exception_id": exception_id, "case_id": case_id, "rule_id": rule_id,
        "reason": reason, "operator": operator, "created_at": now_iso(),
    })
    store.audit(case_id, "policy.exception_granted", payload={
        "exceptionId": exception_id, "ruleId": rule_id, "reason": reason,
        "operator": operator, "note": "例外保留原命中轨迹"})
    return {"exceptionId": exception_id, "caseId": case_id, "ruleId": rule_id,
            "status": "granted"}


def list_policy_exceptions(store: StateStore, case_id: str) -> List[Dict[str, Any]]:
    rows = store.query(
        "SELECT * FROM policy_exceptions WHERE case_id=? ORDER BY created_at", (case_id,))
    return [
        {"exceptionId": r["exception_id"], "ruleId": r["rule_id"],
         "reason": r["reason"], "operator": r["operator"], "createdAt": r["created_at"]}
        for r in rows
    ]


# ---------------------------------------------------------------- 人工审批

VALID_APPROVAL_RESULTS = ("approve", "reject", "conditional_approve")


def submit_approval(store: StateStore, case_id: str, payload: Dict[str, Any],
                    ) -> Dict[str, Any]:
    """人工审批：approve / reject / conditional_approve + 结构化条件。

    LLM 建议与人工决定并列记录，不混字段。
    """
    case = store.get_case(case_id)
    if not case:
        raise KeyError(case_id)

    result = payload.get("result")
    if result not in VALID_APPROVAL_RESULTS:
        raise ValueError("result must be approve|reject|conditional_approve")
    human_actor = payload.get("actor") or "审批人"
    rationale = (payload.get("rationale") or "").strip()
    if not rationale:
        raise ValueError("rationale required（人工理由必填）")

    # 结构化条件（conditional_approve 时可附带；其余场景仅保留传入部分）
    # 条件 ID 序号基于本案已有条件递增，避免与预置/既往条件撞唯一键
    seq = 0
    for row in store.query(
        "SELECT condition_id FROM approval_conditions WHERE case_id=?", (case_id,)
    ):
        try:
            seq = max(seq, int(row["condition_id"].rsplit("-", 1)[1]))
        except (ValueError, IndexError):
            continue
    conditions: List[Dict[str, Any]] = []
    for i, c in enumerate(payload.get("conditions", []) or []):
        name = (c.get("name") or "").strip()
        field = (c.get("field") or "").strip()
        operator = c.get("operator") or "<="
        threshold = c.get("threshold")
        if not name or not field or threshold is None:
            raise ValueError(f"conditions[{i}] 缺少 name/field/threshold")
        if operator not in ("<=", ">=", "<", ">", "==", "!="):
            raise ValueError(f"conditions[{i}].operator 非法")
        category = c.get("category") or "compliance"
        seq += 1
        conditions.append({
            "conditionId": f"CD-{case_id[-3:]}-{seq:02d}",
            "category": category, "name": name, "field": field,
            "operator": operator, "threshold": str(threshold),
        })

    # 拒绝时直接置案件阶段（部署版枚举）
    new_stage = case["stage"]
    if result == "reject":
        new_stage = "rejected"
    elif result in ("approve", "conditional_approve"):
        if case["stage"] in ("intake", "investigating", "awaiting_materials"):
            new_stage = "approved"

    decision_id = new_id("dec")
    dec_ts = now_iso()  # R45：决策与条件同秒独立取号
    store.insert("decisions", {
        "decision_id": decision_id, "case_id": case_id,
        "decision_type": "approval", "result": result, "rationale": rationale,
        "human_actor": human_actor, "based_on_version": case["current_version"],
        "payload": json.dumps({
            "agentRecommendation": case["agent_recommendation"] or "",
            "conditions": conditions,
            "modelVsHuman": {
                "model": case["agent_recommendation"] or "（无模型建议）",
                "human": rationale,
            },
        }, ensure_ascii=False),
        "created_at": dec_ts,
        "seq": store.next_seq(case_id, dec_ts),
    })
    for c in conditions:
        c_ts = now_iso()
        store.insert("approval_conditions", {
            "condition_id": c["conditionId"], "case_id": case_id,
            "category": c["category"], "name": c["name"], "field": c["field"],
            "operator": c["operator"], "threshold": c["threshold"],
            "status": "pending", "created_at": c_ts,
            "seq": store.next_seq(case_id, c_ts),
        })
    if new_stage != case["stage"]:
        store.update_case(case_id, stage=new_stage)
        store.audit(case_id, "case.stage_changed", payload={
            "from": case["stage"], "to": new_stage, "detail": f"人工审批 {result}"})
    store.audit(case_id, "decision.made", payload={
        "decisionId": decision_id, "result": result, "actor": human_actor,
        "rationale": rationale, "conditionCount": len(conditions),
        "basedOnVersion": case["current_version"],
        "agentRecommendation": case["agent_recommendation"] or "",
    })
    return {"decisionId": decision_id, "result": result, "stage": new_stage,
            "conditions": conditions}


def list_conditions(store: StateStore, case_id: str) -> List[Dict[str, Any]]:
    rows = store.query(
        "SELECT * FROM approval_conditions WHERE case_id=? ORDER BY created_at", (case_id,))
    return [
        {"conditionId": r["condition_id"], "category": r["category"],
         "name": r["name"], "field": r["field"], "operator": r["operator"],
         "threshold": r["threshold"], "status": r["status"],
         "waiverReason": r["waiver_reason"], "waivedBy": r["waived_by"]}
        for r in rows
    ]


def waive_condition(store: StateStore, case_id: str, condition_id: str,
                    reason: str, operator: str) -> Dict[str, Any]:
    """人工豁免审批条件：记录操作者、理由并审计。"""
    row = store.query_one(
        "SELECT * FROM approval_conditions WHERE case_id=? AND condition_id=?",
        (case_id, condition_id))
    if not row:
        raise KeyError(condition_id)
    if not (reason or "").strip():
        raise ValueError("waive reason required")
    store.update_row("approval_conditions", "condition_id", condition_id,
                     status="waived", waiver_reason=reason, waived_by=operator)
    store.audit(case_id, "condition.waived", payload={
        "conditionId": condition_id, "reason": reason, "operator": operator})
    return {"conditionId": condition_id, "status": "waived"}


# ---------------------------------------------------------------- 合同与一致性

def create_contract_revision(store: StateStore, case_id: str, fields: Dict[str, Any],
                             operator: str = "合同管理岗",
                             reason: str = "") -> Dict[str, Any]:
    """新建合同修订（revision 递增）。fields 如 {"collateral_ratio": 0.58}。"""
    if not store.get_case(case_id):
        raise KeyError(case_id)
    if not isinstance(fields, dict) or not fields:
        raise ValueError("fields must be non-empty object")
    last = store.query_one(
        "SELECT MAX(revision) AS r FROM contracts WHERE case_id=?", (case_id,))
    revision = (last["r"] or 0) + 1
    contract_id = new_id("ct")
    ct_ts = now_iso()  # R45：合同修订取号
    store.insert("contracts", {
        "contract_id": contract_id, "case_id": case_id, "revision": revision,
        "fields_json": json.dumps(fields, ensure_ascii=False),
        "status": "active", "operator": operator, "reason": reason,
        "created_at": ct_ts,
        "seq": store.next_seq(case_id, ct_ts),
    })
    store.audit(case_id, "contract.revised", payload={
        "contractId": contract_id, "revision": revision, "fields": fields,
        "operator": operator, "reason": reason})
    return {"contractId": contract_id, "revision": revision, "fields": fields}


def latest_contract(store: StateStore, case_id: str) -> Optional[Dict[str, Any]]:
    row = store.query_one(
        "SELECT * FROM contracts WHERE case_id=? ORDER BY revision DESC LIMIT 1", (case_id,))
    if not row:
        return None
    return {"contractId": row["contract_id"], "revision": row["revision"],
            "fields": json.loads(row["fields_json"]), "status": row["status"],
            "operator": row["operator"], "reason": row["reason"],
            "createdAt": row["created_at"]}


def consistency_check(store: StateStore, case_id: str, persist: bool = True) -> Dict[str, Any]:
    """审批条件 vs 合同要素逐项比对。

    状态：pending / matched / mismatch / missing / waived。
    黄金故事：抵押率条件 ≤60%，合同 75% → mismatch；修订 58% → matched。
    persist=False 时纯计算（读侧零业务写，G16：GET 门禁/浏览不产生 contract.checked 审计）。
    """
    if not store.get_case(case_id):
        raise KeyError(case_id)
    contract = latest_contract(store, case_id)
    conds = store.query(
        "SELECT * FROM approval_conditions WHERE case_id=? ORDER BY created_at", (case_id,))

    matrix: List[Dict[str, Any]] = []
    for c in conds:
        if c["status"] == "waived":
            matrix.append({
                "conditionId": c["condition_id"], "name": c["name"],
                "field": c["field"], "operator": c["operator"],
                "threshold": c["threshold"],
                "approvalValue": f"{c['operator']} {c['threshold']}",
                "contractValue": None, "status": "waived", "detail": "已人工豁免",
            })
            continue
        if contract is None:
            matrix.append({
                "conditionId": c["condition_id"], "name": c["name"],
                "field": c["field"], "operator": c["operator"],
                "threshold": c["threshold"],
                "approvalValue": f"{c['operator']} {c['threshold']}",
                "contractValue": None, "status": "missing", "detail": "合同不存在",
            })
            continue
        try:
            approval_threshold = float(c["threshold"])
        except (TypeError, ValueError):
            approval_threshold = c["threshold"]
        contract_value = contract["fields"].get(c["field"])
        if contract_value is None:
            matrix.append({
                "conditionId": c["condition_id"], "name": c["name"],
                "field": c["field"], "operator": c["operator"],
                "threshold": c["threshold"],
                "approvalValue": f"{c['operator']} {c['threshold']}",
                "contractValue": None, "status": "missing",
                "detail": f"合同缺少字段 {c['field']}",
            })
            continue
        ok = _cmp(contract_value, c["operator"], approval_threshold)
        status = "matched" if ok else "mismatch"
        detail = (f"合同 {c['field']}={contract_value}"
                  f" {'满足' if ok else '违反'} {c['operator']} {c['threshold']}")
        matrix.append({
            "conditionId": c["condition_id"], "name": c["name"],
            "field": c["field"], "operator": c["operator"],
            "threshold": c["threshold"],
            "approvalValue": f"{c['operator']} {c['threshold']}",
            "contractValue": contract_value, "status": status, "detail": detail,
        })
        if persist:
            store.insert("contract_comparisons", {
                "comparison_id": new_id("cc"), "case_id": case_id,
                "condition_id": c["condition_id"], "contract_revision": contract["revision"],
                "approval_value": str(c["threshold"]), "contract_value": str(contract_value),
                "result": status, "detail": detail, "created_at": now_iso(),
            })

    unmatched = [m for m in matrix if m["status"] == "mismatch"]
    if persist:
        store.audit(case_id, "contract.checked", payload={
            "contractRevision": contract["revision"] if contract else None,
            "total": len(matrix), "mismatch": len(unmatched),
            "detail": f"{len(matrix)} 项比对，{len(unmatched)} 项不一致" if matrix else "无条件可比对",
        })
    return {
        "contract": contract,
        "matrix": matrix,
        "mismatchCount": len(unmatched),
        "allMatched": bool(matrix) and not unmatched,
    }


# ---------------------------------------------------------------- 放款门禁

def disbursement_gate(store: StateStore, case_id: str, persist: bool = False) -> Tuple[bool, List[str]]:
    """确定性放款门禁检查（不执行放款）。

    - 审批已完成且不是拒绝；
    - 必要审批条件已满足或被合法豁免；
    - 合同一致性无未处理 mismatch；
    - 案件阶段允许放款。
    persist=False（默认）：纯读取，不落 contract_comparisons/contract.checked（G16）。
    """
    reasons: List[str] = []
    case = store.get_case(case_id)
    if not case:
        raise KeyError(case_id)

    # 1) 审批决定
    decision = store.query_one(
        "SELECT * FROM decisions WHERE case_id=? AND decision_type='approval'"
        " ORDER BY created_at DESC LIMIT 1", (case_id,))
    if not decision:
        reasons.append("审批未完成：无审批决定记录")
    elif decision["result"] == "reject":
        reasons.append("审批已拒绝：不得放款")

    # 2) 审批条件 + 3) 合同一致性（先比对：matched 视为满足，mismatch/missing 未满足）
    conds = store.query(
        "SELECT * FROM approval_conditions WHERE case_id=?", (case_id,))
    cc = consistency_check(store, case_id, persist=persist)
    status_by_cond = {m["conditionId"]: m["status"] for m in cc["matrix"]}
    unsatisfied = []
    for c in conds:
        if c["status"] == "waived":
            continue
        st = status_by_cond.get(c["condition_id"], "pending")
        if st != "matched":
            unsatisfied.append((c, st))
    if unsatisfied:
        reasons.append(
            "审批条件未满足：" + "、".join(
                f"{c['name']}（{c['field']} {c['operator']} {c['threshold']}，{st}）"
                for c, st in unsatisfied))
    if cc["mismatchCount"]:
        reasons.append(
            f"合同一致性存在 {cc['mismatchCount']} 项未处理不一致："
            + "、".join(f"{m['name']}（批复 {m['approvalValue']} vs 合同 {m['contractValue']}）"
                        for m in cc["matrix"] if m["status"] == "mismatch"))
    if cc["contract"] is None and conds:
        reasons.append("合同缺失：存在审批条件但无合同修订记录")

    # 4) 阶段
    if case["stage"] not in DISBURSE_ALLOWED_STAGES:
        reasons.append(f"案件阶段不允许放款：当前 {case['stage']}")

    return (not reasons), reasons


def execute_disbursement(store: StateStore, case_id: str, *,
                         idempotency_key: Optional[str] = None,
                         operator: str = "放款操作岗") -> Dict[str, Any]:
    """执行放款：先过门禁；阻断时抛 GateError（HTTP 422）；幂等。"""
    case = store.get_case(case_id)
    if not case:
        raise KeyError(case_id)
    idem = idempotency_key or "default"

    # 幂等只针对已执行放款；blocked 记录不参与幂等复用（阻断后修复可重试）
    existing = store.query_one(
        "SELECT * FROM disbursements WHERE case_id=? AND idempotency_key=?"
        " AND status='executed'",
        (case_id, idem))
    if existing:
        return {"disbursementId": existing["disbursement_id"],
                "status": existing["status"], "idempotent": True}

    ok, reasons = disbursement_gate(store, case_id, persist=True)
    if not ok:
        did = new_id("dis")
        store.insert("disbursements", {
            "disbursement_id": did, "case_id": case_id,
            "idempotency_key": f"{idem}-blocked-{did[-6:]}",
            "status": "blocked", "amount": case["amount"], "operator": operator,
            "remark": "门禁阻断", "blocked_reasons": json.dumps(reasons, ensure_ascii=False),
            "created_at": now_iso(),
        })
        store.audit(case_id, "disbursement.blocked", payload={
            "disbursementId": did, "reasons": reasons})
        raise GateError(reasons)

    did = new_id("dis")
    store.insert("disbursements", {
        "disbursement_id": did, "case_id": case_id, "idempotency_key": idem,
        "status": "executed", "amount": case["amount"], "operator": operator,
        "remark": "门禁通过", "blocked_reasons": None, "created_at": now_iso(),
    })
    store.update_case(case_id, stage="post_loan")
    store.audit(case_id, "disbursement.executed", payload={
        "disbursementId": did, "amount": case["amount"], "operator": operator})
    store.audit(case_id, "case.stage_changed", payload={
        "from": case["stage"], "to": "post_loan", "detail": "放款执行，进入贷后"})
    # G09（REQ-0017）：放款后自动创建贷后监测计划（幂等）
    plan_count = _create_monitoring_plan(store, case_id)
    return {"disbursementId": did, "status": "executed", "idempotent": False,
            "monitoringPlanItems": plan_count}


# 贷后监测计划模板（REQ-0017：放款后自动创建）
MONITORING_PLAN_TEMPLATES = [
    ("季度财报与现金流监测", "最近四个季度财报及主要账户银行流水", "客户经理",
     "每季度末后 15 日内"),
    ("抵押物价值复估", "最新抵押物评估报告", "押品管理岗", "每年一次"),
    ("涉诉与征信监控", "人行征信报告、司法涉诉信息查询记录", "贷后管理岗", "每季度一次"),
]


def _create_monitoring_plan(store: StateStore, case_id: str) -> int:
    """放款后自动建监测计划；已有计划则幂等跳过。"""
    existing = store.query_one(
        "SELECT COUNT(*) AS n FROM post_loan_plans WHERE case_id=?", (case_id,))
    if existing and existing["n"]:
        return 0
    for subject, evidence, owner, frequency in MONITORING_PLAN_TEMPLATES:
        store.insert("post_loan_plans", {
            "plan_item_id": new_id("plp"), "case_id": case_id, "subject": subject,
            "required_evidence": evidence, "owner": owner, "deadline": frequency,
            "completion_criteria": f"{subject}：按期取得并核验{evidence}，异常须形成处置任务",
            "status": "pending", "created_at": now_iso(),
        })
    store.audit(case_id, "postloan.plan_created", payload={
        "items": len(MONITORING_PLAN_TEMPLATES),
        "subjects": [t[0] for t in MONITORING_PLAN_TEMPLATES],
        "source": "disbursement_auto"})
    return len(MONITORING_PLAN_TEMPLATES)


def list_disbursements(store: StateStore, case_id: str) -> List[Dict[str, Any]]:
    rows = store.query(
        "SELECT * FROM disbursements WHERE case_id=? ORDER BY created_at", (case_id,))
    return [
        {"disbursementId": r["disbursement_id"], "status": r["status"],
         "amount": r["amount"], "operator": r["operator"], "remark": r["remark"],
         "blockedReasons": json.loads(r["blocked_reasons"] or "[]"),
         "createdAt": r["created_at"]}
        for r in rows
    ]


def list_decisions(store: StateStore, case_id: str) -> List[Dict[str, Any]]:
    rows = store.query(
        "SELECT * FROM decisions WHERE case_id=? ORDER BY created_at DESC", (case_id,))
    return [
        {"decisionId": r["decision_id"], "result": r["result"],
         "rationale": r["rationale"], "humanActor": r["human_actor"],
         "basedOnVersion": r["based_on_version"], "correctionOf": r["correction_of"],
         "decisionType": r["decision_type"],
         "payload": json.loads(r["payload"] or "{}"), "createdAt": r["created_at"]}
        for r in rows
    ]


def correct_decision(store: StateStore, case_id: str, decision_id: str,
                     payload: Dict[str, Any]) -> Dict[str, Any]:
    """决策更正（REQ-0032）：追加更正记录（correctionOf），原决定保留。"""
    case = store.get_case(case_id)
    if not case:
        raise KeyError(case_id)
    orig = store.query_one(
        "SELECT * FROM decisions WHERE case_id=? AND decision_id=?",
        (case_id, decision_id))
    if not orig:
        raise KeyError(decision_id)
    result = payload.get("result")
    if result not in VALID_APPROVAL_RESULTS:
        raise ValueError("result must be approve|reject|conditional_approve")
    rationale = (payload.get("rationale") or "").strip()
    if not rationale:
        raise ValueError("rationale required（更正理由必填）")
    operator = payload.get("actor") or "审批人"
    new_dec_id = new_id("dec")
    # 服务端按最新有效版本记录 basedOnVersion，不盲信前端旧值
    corr_ts = now_iso()  # R45：更正决策取号
    store.insert("decisions", {
        "decision_id": new_dec_id, "case_id": case_id,
        "decision_type": "approval_correction", "result": result,
        "rationale": rationale, "human_actor": operator,
        "based_on_version": case["current_version"], "correction_of": decision_id,
        "payload": json.dumps({
            "originalDecisionId": decision_id, "originalResult": orig["result"],
            "originalRationale": orig["rationale"],
            "conditions": payload.get("conditions", []) or [],
        }, ensure_ascii=False),
        "created_at": corr_ts,
        "seq": store.next_seq(case_id, corr_ts),
    })
    store.audit(case_id, "decision.corrected", payload={
        "decisionId": new_dec_id, "correctionOf": decision_id,
        "originalResult": orig["result"], "newResult": result,
        "actor": operator, "rationale": rationale,
        "basedOnVersion": case["current_version"]})
    return {"decisionId": new_dec_id, "correctionOf": decision_id,
            "result": result, "basedOnVersion": case["current_version"]}


def set_case_stage(store: StateStore, case_id: str, new_stage: str,
                   operator: str = "信贷管理岗", reason: str = "") -> Dict[str, Any]:
    """阶段迁移（REQ-0032）：后端验证合法迁移，非法 422。"""
    case = store.get_case(case_id)
    if not case:
        raise KeyError(case_id)
    if new_stage not in ALL_STAGES:
        raise ValueError(f"unknown stage: {new_stage}")
    if new_stage == case["stage"]:
        raise ValueError(f"stage already {new_stage}")
    allowed = STAGE_TRANSITIONS.get(case["stage"], set())
    if new_stage not in allowed:
        raise ValueError(
            f"非法阶段迁移：{STAGE_LABELS.get(case['stage'], case['stage'])} → "
            f"{STAGE_LABELS.get(new_stage, new_stage)}（允许："
            + "、".join(STAGE_LABELS.get(s, s) for s in sorted(allowed)) + "）")
    if not (reason or "").strip():
        raise ValueError("reason required（迁移理由必填）")
    old = case["stage"]
    store.update_case(case_id, stage=new_stage)
    store.audit(case_id, "case.stage_changed", payload={
        "from": old, "to": new_stage, "operator": operator, "reason": reason})
    return {"caseId": case_id, "stage": new_stage,
            "stageLabel": STAGE_LABELS.get(new_stage, new_stage)}
