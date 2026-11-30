# -*- coding: utf-8 -*-
"""15 个 Case Agent Skills（确定性工具，openJiuwen LocalFunction 注册）。

固定技能清单（G06：数量与命名固定；FEAT-09/r4 增 3 个提交工具）：
  1 financial_analysis      9  litigation_check
  2 credit_report          10  list_cases
  3 cashflow_analysis      11  memory_save
  4 collateral_check       12  memory_recall
  5 repayment_capacity     13  submit_anomaly（r4 提交契约）
  6 policy_check           14  submit_hypothesis（r4 提交契约）
  7 related_party          15  record_finding（r4 提交契约）
  8 contract_read

契约：LLM 负责调用编排；工具内部全部确定性代码。
数据池按案件区分（各案事实与其借款人档案一致，禁止跨案套用）；
所有比例/金额叙述一律由调用方按案件 amount 动态计算，不写死。
"""
from __future__ import annotations

import functools
import json
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any, Dict, List, Optional

from domain import (CaseContext, TaskCancelled, validate_evidence_refs,
                    resolve_hypothesis_ref, declared_revenue_growth_gate)
import money_facts
import memory_layer

# memory 层同步接口要求在无事件循环的线程调用；工具可能在 SDK 事件循环线程
# 被执行（real/demo 的 LocalFunction 均在 agent 事件循环线程内同步执行），
# 故丢到独立线程池执行，避免 asyncio.run 冲突。
_MEM_POOL = ThreadPoolExecutor(max_workers=2, thread_name_prefix="memlayer")


# ---------------------------------------------------------------- demo 数据池（模拟外部数据源返回）

# R36/PARITY-05：CS-2026-005 为无资料对照案——**全部数据池均不含 005 键**，
# 各调查工具对 005 走"无数据"分支（{"error": "no xxx"}，不落证据不伪造）；
# litigation_check 无命中落"核查已执行无命中"证据（R8/G05 既有合法留痕，
# 属核查执行记录而非评估资料）。初查七因子保留 unknown 的干净对照依赖
# 此空数据池约束，勿为 005 补数据。


# FEAT-20261030：演示 Mock 数据按 Anthropic Skill 目录规范放在
# skills/<name>/assets/mock-data.json（资产随技能包一起迁移）。
# 本模块只加载为既有常量名，保持工具实现、测试导入与返回契约不变。
_SKILL_ASSET_CACHE: Dict[str, Dict[str, Any]] = {}


def _skill_assets(kebab: str) -> Dict[str, Any]:
    """加载技能自带资产（缓存；缺失时由调用方启动期暴露，不静默伪造）。"""
    cached = _SKILL_ASSET_CACHE.get(kebab)
    if cached is None:
        path = (Path(__file__).resolve().parent / "skills" / kebab
                / "assets" / "mock-data.json")
        cached = json.loads(path.read_text(encoding="utf-8"))
        _SKILL_ASSET_CACHE[kebab] = cached
    return cached


# R28/P2-a 增长口径注记：revenue_yoy_2025 = 2025 年同比增速；
# revenue_growth_total_3y = 2023→2025 累计增幅；revenue_cagr_3y =
# 2023→2025 三年复合增速（年化）。LLM 引用时按字段口径直述，
# 不得把同比值说成"三年增长"（R28 §5.2：19.52% 是 2025 同比，
# 非三年累计）。
FINANCIALS = _skill_assets("financial-analysis")["financials"]

COURT = _skill_assets("litigation-check")["court"]

TAX = _skill_assets("financial-analysis")["tax"]

CREDIT_REPORT = _skill_assets("credit-report")["creditReport"]


# R16/M01-PERIOD：流水期间确定性口径——工具提供解析后字段（起始/结束月、
# 首尾月份均计入的月数、关联往来占流入比），LLM 直接使用不自行推算
# （2025-07 ~ 2026-06 = 12 个月，非"跨年 14 个月"）。
# 期间解析/校验的计算真源：cashflow-analysis/scripts/cashflow_analysis.py；
# 此函数保留为既有测试导入的兼容入口（与脚本同口径）。
def _period_fields(period: str) -> Dict[str, Any]:
    """期间字符串 → 确定性期间字段（解析失败返回空集，不伪造）。"""
    try:
        start_s, end_s = [p.strip() for p in period.split("~")]
        sy, sm = int(start_s[:4]), int(start_s[5:7])
        ey, em = int(end_s[:4]), int(end_s[5:7])
        months = (ey - sy) * 12 + (em - sm) + 1  # 首尾月份均计入
        return {"periodStart": start_s, "periodEnd": end_s, "monthCount": months}
    except Exception:  # noqa: BLE001
        return {}


# R25/PARITY-ORACLE：快进快出交易结构特征（四类线索数据池齐备的既有
# 设计意图，此前缺失导致该线索只能靠泛词假绿）——大额资金短期集中转入
# 后随即转出，与经营规模不匹配。
# R28/P2-b 认识论口径：工具返回的是**观察特征与待核线索**，不是已证实
# 的事实——"无贸易背景/疑似空转"只能作为待核命题表述（核验出口=取到
# 购销合同/发票/物流单据则反驳；取不到则仍属证据不足，不得据此直接
# 证实资金空转）。数据本体见 cashflow-analysis/assets/mock-data.json。
ACCOUNT_FLOW = _skill_assets("cashflow-analysis")["accountFlow"]
FIELD_VISITS = _skill_assets("cashflow-analysis")["fieldVisits"]

COLLATERAL = _skill_assets("collateral-check")["collateral"]

REPAYMENT = _skill_assets("repayment-capacity")["repayment"]

POLICY = _skill_assets("policy-check")["policy"]
NEWS = _skill_assets("policy-check")["news"]

RELATED_PARTY = _skill_assets("related-party")["relatedParty"]

CONTRACTS = _skill_assets("contract-read")["contracts"]


# ---------------------------------------------------------------- skill 实现

def _ev_out(ev: Dict[str, Any], data: Dict[str, Any]) -> str:
    """工具返回体附 evidenceId（r4 提交契约：submit_* 的证据引用需要
    工具返回的 evidenceId；调查工具原本只返回数据本身 → 模型无法引用）。

    保留原数据全部键，追加 evidenceId/hash/deduped（幂等重放时同 id）。
    """
    out = dict(data)
    out["evidenceId"] = ev["evidenceId"]
    out["evidenceDeduped"] = bool(ev.get("deduped"))
    return json.dumps(out, ensure_ascii=False)


# ---------------------------------------------------------------- FEAT-20261029-33 可移植技能包
# 计算与规范化真源在 skills/<name>/scripts/<name>.py（仅标准库、可独立 CLI 运行）。
# 本模块只承担适配职责：取数（数据池/状态库）、调用脚本 compute、证据落库与审计。
# 脚本失败时回退原数据，保持既有错误路径行为不变（等价性约束 C3）。

_SKILL_SCRIPT_MODS: Dict[str, Any] = {}


def _skill_script(kebab: str):
    """按技能名加载自包含脚本模块（缓存）。"""
    mod = _SKILL_SCRIPT_MODS.get(kebab)
    if mod is None:
        import importlib.util
        path = (Path(__file__).resolve().parent / "skills" / kebab
                / "scripts" / f"{kebab.replace('-', '_')}.py")
        spec = importlib.util.spec_from_file_location(
            "skill_script_" + kebab.replace("-", "_"), path)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        _SKILL_SCRIPT_MODS[kebab] = mod
    return mod


def _compute_or_raw(kebab: str, raw: Any, args: Dict[str, Any]) -> Any:
    """委托脚本计算；失败或异常时回退原数据。"""
    try:
        res = _skill_script(kebab).compute({"raw": raw, "args": args or {}})
    except Exception:  # noqa: BLE001
        return raw
    if isinstance(res, dict) and res.get("ok") and "data" in res:
        return res["data"]
    return raw


def _snake_kwargs(func):
    """把工具契约的 camelCase 入参映射为 snake_case 形参（对外 schema 不变）。"""
    @functools.wraps(func)
    def wrapper(ctx, *args, **kwargs):
        mapped = {}
        for key, value in kwargs.items():
            chars = []
            for ch in key:
                if ch.isupper():
                    chars.append("_")
                    chars.append(ch.lower())
                else:
                    chars.append(ch)
            mapped["".join(chars)] = value
        return func(ctx, *args, **mapped)
    return wrapper


@_snake_kwargs
def skill_financial_analysis(ctx: CaseContext, case_id: str,
                             focus: str = "growth_quality") -> str:
    """focus: growth_quality=三年财务 / tax_cross_check=增值税交叉核对。"""
    case = ctx.store.get_case(case_id)
    if not case:
        return json.dumps({"error": "case not found"}, ensure_ascii=False)
    if focus == "tax_cross_check":
        data = TAX.get(case_id)
        if not data:
            # R36/PARITY-05：无数据也是合法核查结果——工具执行留痕
            # （trace 是核查执行记录，"未取得资料"可追溯到实际核查）。
            # 注意 status 是第 4 参：no_data 不能计入"成功执行"集合
            # （_sync_plan_execution 只认 ok，计划项保持 planned 等材料）。
            ctx.trace_tool("financial_analysis",
                           {"caseId": case_id, "focus": focus},
                           "no data", "no_data")
            return json.dumps({"error": "no tax records"}, ensure_ascii=False)
        ctx.trace_tool("financial_analysis", {"caseId": case_id, "focus": focus}, "ok")
        data = _compute_or_raw("financial-analysis", data,
                               {"caseId": case_id, "focus": focus})
        ev = ctx.add_evidence(
            "tax", json.dumps(data, ensure_ascii=False),
            source_tool="financial_analysis", data_period="2025",
            original_source="增值税申报表", material_ref="增值税申报表2025.xlsx",
            confidence="high")
        return _ev_out(ev, data)
    data = FINANCIALS.get(case_id)
    if not data:
        ctx.trace_tool("financial_analysis",
                       {"caseId": case_id, "focus": focus},
                       "no data", "no_data")
        return json.dumps({"error": "no financials"}, ensure_ascii=False)
    ctx.trace_tool("financial_analysis", {"caseId": case_id, "focus": focus}, "ok")
    data = _compute_or_raw("financial-analysis", data,
                           {"caseId": case_id, "focus": focus})
    ev = ctx.add_evidence(
        "financial", json.dumps(data, ensure_ascii=False),
        source_tool="financial_analysis", data_period="2023-2025",
        original_source="企业财务报表", material_ref="财报2023-2025.pdf",
        confidence="high")
    return _ev_out(ev, data)


@_snake_kwargs
def skill_credit_report(ctx: CaseContext, case_id: str) -> str:
    data = CREDIT_REPORT.get(case_id)
    if not data:
        ctx.trace_tool("credit_report", {"caseId": case_id}, "no data", "no_data")
        return json.dumps({"error": "no credit report"}, ensure_ascii=False)
    ctx.trace_tool("credit_report", {"caseId": case_id}, "ok")
    data = _compute_or_raw("credit-report", data, {"caseId": case_id})
    ev = ctx.add_evidence(
        "credit_report", json.dumps(data, ensure_ascii=False),
        source_tool="credit_report", original_source="人行征信报告",
        material_ref="征信报告202609.pdf", confidence="high")
    return _ev_out(ev, data)


@_snake_kwargs
def skill_cashflow_analysis(ctx: CaseContext, case_id: str) -> str:
    data = ACCOUNT_FLOW.get(case_id)
    if not data:
        ctx.trace_tool("cashflow_analysis", {"caseId": case_id}, "no data", "no_data")
        return json.dumps({"error": "no account flow"}, ensure_ascii=False)
    # R16/M01-PERIOD：期间/月数/比率由可移植脚本确定性提供并校验——
    # 声明值与期间字符串解析值不一致时以解析值为准（校验声明，不静默放行漂移）。
    # FEAT-20261029-33：计算真源在 skills/cashflow-analysis/scripts/。
    data = _compute_or_raw("cashflow-analysis", data, {"caseId": case_id})
    ctx.trace_tool("cashflow_analysis", {"caseId": case_id}, "ok")
    ev = ctx.add_evidence(
        "account_flow", json.dumps(data, ensure_ascii=False),
        source_tool="cashflow_analysis", data_period=data["period"],
        original_source="银行流水", material_ref="对公流水2025H2-2026H1.csv",
        confidence="high")
    return _ev_out(ev, data)


@_snake_kwargs
def skill_collateral_check(ctx: CaseContext, case_id: str) -> str:
    data = COLLATERAL.get(case_id)
    if not data:
        ctx.trace_tool("collateral_check", {"caseId": case_id}, "no data", "no_data")
        return json.dumps({"error": "no collateral records"}, ensure_ascii=False)
    ctx.trace_tool("collateral_check", {"caseId": case_id}, "ok")
    data = _compute_or_raw("collateral-check", data, {"caseId": case_id})
    ev = ctx.add_evidence(
        "collateral", json.dumps(data, ensure_ascii=False),
        source_tool="collateral_check", original_source="抵押评估报告/他项权证",
        material_ref="抵押评估报告202608.pdf", confidence="medium")
    return _ev_out(ev, data)


@_snake_kwargs
def skill_repayment_capacity(ctx: CaseContext, case_id: str) -> str:
    data = REPAYMENT.get(case_id)
    if not data:
        ctx.trace_tool("repayment_capacity", {"caseId": case_id}, "no data", "no_data")
        return json.dumps({"error": "no repayment data"}, ensure_ascii=False)
    ctx.trace_tool("repayment_capacity", {"caseId": case_id}, "ok")
    data = _compute_or_raw("repayment-capacity", data, {"caseId": case_id})
    ev = ctx.add_evidence(
        "repayment", json.dumps(data, ensure_ascii=False),
        source_tool="repayment_capacity", original_source="偿债能力测算表",
        material_ref="偿债测算202609.xlsx", confidence="medium")
    return _ev_out(ev, data)


@_snake_kwargs
def skill_policy_check(ctx: CaseContext, case_id: str) -> str:
    data = POLICY.get(case_id)
    if not data:
        ctx.trace_tool("policy_check", {"caseId": case_id}, "no data", "no_data")
        return json.dumps({"error": "no policy profile"}, ensure_ascii=False)
    ctx.trace_tool("policy_check", {"caseId": case_id}, "ok")
    data = _compute_or_raw("policy-check", data, {"caseId": case_id})
    ev = ctx.add_evidence(
        "policy", json.dumps(data, ensure_ascii=False),
        source_tool="policy_check", original_source="行内信贷政策/监管公示",
        confidence="medium")
    return _ev_out(ev, data)


@_snake_kwargs
def skill_related_party(ctx: CaseContext, case_id: str) -> str:
    data = RELATED_PARTY.get(case_id)
    if not data:
        ctx.trace_tool("related_party", {"caseId": case_id}, "no data", "no_data")
        return json.dumps({"error": "no related party records"}, ensure_ascii=False)
    ctx.trace_tool("related_party", {"caseId": case_id}, "ok")
    data = _compute_or_raw("related-party", data, {"caseId": case_id})
    ev = ctx.add_evidence(
        "related_party", json.dumps(data, ensure_ascii=False),
        source_tool="related_party", original_source="工商穿透+流水穿透",
        confidence="medium")
    return _ev_out(ev, data)


@_snake_kwargs
def skill_contract_read(ctx: CaseContext, case_id: str) -> str:
    data = CONTRACTS.get(case_id)
    if not data:
        ctx.trace_tool("contract_read", {"caseId": case_id}, "no data", "no_data")
        return json.dumps({"error": "no contract records"}, ensure_ascii=False)
    ctx.trace_tool("contract_read", {"caseId": case_id}, "ok")
    data = _compute_or_raw("contract-read", data, {"caseId": case_id})
    ev = ctx.add_evidence(
        "contract", json.dumps(data, ensure_ascii=False),
        source_tool="contract_read", original_source="授信合同",
        material_ref=f"{data['contract_no']}.pdf", confidence="high")
    return _ev_out(ev, data)


@_snake_kwargs
def skill_litigation_check(ctx: CaseContext, case_id: str) -> str:
    rows = COURT.get(case_id, [])
    ctx.trace_tool("litigation_check", {"caseId": case_id}, f"{len(rows)} cases")
    # FEAT-20261029-33：记录规范化由可移植脚本承担（计算真源），
    # 返回字段保持原样（records）以维持既有契约。
    normalized = _compute_or_raw("litigation-check", rows, {"caseId": case_id})
    if isinstance(normalized, dict) and isinstance(normalized.get("records"), list):
        rows = normalized["records"]
    # R8/G05：无命中也是合法核查结果——落"未检索到涉诉记录"证据，使
    # "未发现诉讼"判断可追溯到实际核查（无记录 → 身份不印证 → pending）。
    # content 为 dict（非 list），_litigation_records/语义评测只解析 list，
    # 诉讼身份匹配口径不受影响。
    if rows:
        ev = ctx.add_evidence(
            "court", json.dumps(rows, ensure_ascii=False),
            source_tool="litigation_check", original_source="中国裁判文书网/司法大数据")
    else:
        ev = ctx.add_evidence(
            "court",
            json.dumps({"caseId": case_id, "records": [],
                        "note": "司法数据源未检索到该企业涉诉记录（核查已执行，无命中）"},
                       ensure_ascii=False),
            source_tool="litigation_check", original_source="中国裁判文书网/司法大数据")
    return json.dumps({"evidenceId": ev["evidenceId"],
                       "evidenceDeduped": bool(ev.get("deduped")),
                       "records": rows}, ensure_ascii=False)


@_snake_kwargs
def skill_list_cases(ctx: CaseContext, keyword: str = "") -> str:
    like = f"%{keyword}%" if keyword else "%"
    rows = ctx.store.query(
        "SELECT case_id, borrower, industry, product, amount, stage,"
        " current_version, current_risk_level FROM cases"
        " WHERE case_id LIKE ? OR borrower LIKE ? ORDER BY case_id LIMIT 50",
        (like, like))
    ctx.trace_tool("list_cases", {"keyword": keyword}, f"{len(rows)} cases")
    # FEAT-20261029-33：行 → 契约字段规范化由可移植脚本承担；过滤仍在 SQL。
    items = _compute_or_raw("list-cases", rows, {"keyword": keyword})
    return json.dumps(items, ensure_ascii=False)


@_snake_kwargs
def skill_memory_save(ctx: CaseContext, case_id: str, content: str,
                      tags: List[str] = None) -> str:
    """沉淀本案经验/结论到语义记忆（tags 建议含 cycleId / playbookId）。"""
    tags = list(tags or [])
    # R19/B2：副作用前控制检查——已取消上下文不进入线程池提交，
    # 直接抛 TaskCancelled（控制信号经 LocalFunction 边界传播，
    # 不把取消任务的经验写入语义记忆）。
    if getattr(ctx, "cancelled", False):
        raise TaskCancelled()
    # FEAT-20261029-33：content/tags 规范化由可移植脚本承担；校验失败回退原值
    # （保持既有「空内容仍放行到 memory 层」的行为，不新增拒绝路径）。
    norm = _compute_or_raw("memory-save", {"content": content, "tags": tags},
                           {"caseId": case_id, "content": content, "tags": tags})
    if isinstance(norm, dict):
        content = norm.get("content", content)
        tags = norm.get("tags", tags)
    ws = getattr(ctx, "workspace", "business")
    # MONEY-FACT-r1（承 R41/R43 金额保真主题）：记忆是事实沉淀层——
    # 不一致/未核验/校验异常均拒绝保存；统一走 money_facts 事实绑定
    # 精确核对（不再只识别 10/100 倍缩写）。
    report = money_facts.validate_text(ctx, content, None)
    if money_facts.has_blocking_issue(report, allow_unverified=False):
        issues = report.get("issues") or [{"status": report.get("status"),
                                           "reason": report.get("error")}]
        ctx.store.audit(ctx.case_id, "memory.amount_mismatch",
                        run_id=ctx.run_id, task_id=ctx.task_id,
                        payload={"cycleId": ctx.cycle_id,
                                 "reason": "amount_scale_mismatch",
                                 "status": report.get("status"),
                                 "mismatches": issues[:3],
                                 "contentPreview": (content or "")[:120]})
        ctx.trace_tool("memory_save", {"caseId": case_id, "tags": tags,
                                       "contentLen": len(content or "")},
                       "amount_mismatch_rejected")
        return json.dumps({
            "saved": False, "caseId": case_id, "tags": tags,
            "reason": _amount_gate_reason(issues)
                      + "；请按证据字段原值改写后重新沉淀",
        }, ensure_ascii=False)
    # R53/Q1 申报口径增速一致性门（memory 出口）：无上期同口径申报收入
    # 时，不得把 vat 字段变动率作为申报收入增速沉淀（避免经冷召回反复
    # 传播）；拒绝留痕 memory.declared_growth_mismatch。
    dg = _declared_growth_gate_fail(ctx, content, None)
    if dg:
        ctx.store.audit(ctx.case_id, "memory.declared_growth_mismatch",
                        run_id=ctx.run_id, task_id=ctx.task_id,
                        payload={"cycleId": ctx.cycle_id,
                                 "reason": "declared_growth_basis_missing",
                                 "claims": dg["claims"],
                                 "contentPreview": (content or "")[:120]})
        ctx.trace_tool("memory_save", {"caseId": case_id, "tags": tags,
                                       "contentLen": len(content or "")},
                       "declared_growth_rejected")
        return json.dumps({
            "saved": False, "caseId": case_id, "tags": tags,
            "reason": dg["reason"],
        }, ensure_ascii=False)
    # R37：镜像写 + audit 留痕与业务提交状态分开（memory 仍是召回层）
    fut = _MEM_POOL.submit(memory_layer.save_case_memory, case_id, content,
                           tags, ws, ctx.store)
    try:
        saved = bool(fut.result(timeout=30))
    except Exception:  # noqa: BLE001
        saved = False
    ctx.trace_tool("memory_save", {"caseId": case_id, "tags": tags,
                                   "contentLen": len(content or "")},
                   "ok" if saved else "degraded")
    return json.dumps({"saved": saved, "caseId": case_id, "tags": tags},
                      ensure_ascii=False)


@_snake_kwargs
def skill_memory_recall(ctx: CaseContext, case_id: str, query: str,
                        top_k: int = 5) -> str:
    """召回本案记忆 + 跨案参考线索（跨案条目带 case_id，仅供参照不作为本案事实）。

    R42 缺口 B：召回层金额保真标注透传——错值 hit 携带
    supersededByEvidence + correctionNote（旧错值不再以"当前可用
    事实"身份进入模型上下文，引用前须按工具原值核对）。
    """
    ws = getattr(ctx, "workspace", "business")
    # FEAT-20261029-33：top_k 归一（1..50，缺省 5）由可移植脚本承担；
    # 入参非法时脚本失败回退原值，不新增拒绝路径。
    norm = _compute_or_raw("memory-recall", {"query": query, "topK": top_k},
                           {"caseId": case_id, "query": query, "topK": top_k})
    if isinstance(norm, dict):
        top_k = norm.get("topK", top_k)
    # R37：冷案惰性重建（store 传入供镜像读 + audit 留痕）
    case_fut = _MEM_POOL.submit(memory_layer.recall_case_memory,
                                case_id, query, top_k, ws, ctx.store)
    cross_fut = _MEM_POOL.submit(memory_layer.recall_cross_case,
                                 query, top_k, case_id, ws, ctx.store)
    try:
        case_hits = case_fut.result(timeout=30)
    except Exception:  # noqa: BLE001
        case_hits = []
    try:
        cross_hits = cross_fut.result(timeout=30)
    except Exception:  # noqa: BLE001
        cross_hits = []
    n_flagged = sum(1 for h in case_hits if h.get("supersededByEvidence"))
    ctx.trace_tool("memory_recall", {"caseId": case_id, "query": query[:60],
                                     "topK": top_k},
                   f"{len(case_hits)} case hits / {len(cross_hits)} cross"
                   f" hits / {n_flagged} amount-flagged")
    # MONEY-FACT-r1：金额未核验/已更正的召回项不得作为本案有效事实进入
    # caseMemories，隔离到 supersededMemories 并显式提示先按证据核对。
    usable_memories = [h for h in case_hits if h.get("usableAsFact") is not False]
    superseded_memories = [
        {**h, "note": "金额未核验/已更正，不得作为本案有效事实，引用前须按证据核对"}
        for h in case_hits if h.get("usableAsFact") is False]
    if superseded_memories:
        try:
            ctx.store.audit(
                ctx.case_id, "memory.recall_blocked_amount",
                run_id=ctx.run_id, task_id=ctx.task_id,
                payload={"cycleId": ctx.cycle_id, "caseId": case_id,
                         "count": len(superseded_memories)})
        except Exception:  # noqa: BLE001
            # 审计留痕失败不阻断召回（业务返回已隔离，失败仅降级留痕）
            pass
    return json.dumps({
        "caseMemories": usable_memories,
        "supersededMemories": superseded_memories,
        "crossCaseMemories": [
            {**h, "note": "他案参考线索，不得作为本案事实"}
            for h in cross_hits],
    }, ensure_ascii=False)


def _amount_gate_fail(ctx: CaseContext, kind: str, text: str,
                      evidence_ids: List[str],
                      allow_unverified: bool = False,
                      extra_fields: Optional[Dict[str, str]] = None
                      ) -> List[Dict[str, Any]]:
    """MONEY-FACT-r1 工具通道金额事实门。

    统一委托 money_facts：不一致（任何非等值，不再只识别 10/100 倍）与
    校验异常阻断；未核验按出口契约处理——假设/异常候选可保留为待核对象
    并留痕 amount.unverified，Finding/记忆等已核验出口同样阻断。
    extra_fields：同一对象其他承载金额的字段（如 verification_plan）一起
    过门，避免“statement 合规、计划里写错值”的旁路。
    返回阻断问题列表（空 = 通过）。
    """
    try:
        if extra_fields:
            fields = {"statement": text, **extra_fields}
            report = money_facts.validate_fields(ctx, fields, evidence_ids)
        else:
            report = money_facts.validate_text(ctx, text, evidence_ids)
    except Exception as e:  # noqa: BLE001
        report = {"status": money_facts.ERROR,
                  "error": f"金额校验执行异常：{str(e)[:160]}"}
    if money_facts.has_blocking_issue(report, allow_unverified):
        return report.get("issues") or [{
            "status": money_facts.ERROR,
            "reason": report.get("error") or "金额校验异常"}]
    if report.get("status") == money_facts.UNVERIFIED:
        try:
            ctx.store.audit(ctx.case_id, "amount.unverified",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id, "kind": kind,
                                     **money_facts.audit_payload(report),
                                     "preview": (text or "")[:120]})
        except Exception:  # noqa: BLE001
            pass
    return []


def _amount_reason_key(mismatches: List[Dict[str, Any]]) -> str:
    """阻断问题 → 结构化拒绝原因键（R66-UI-SUBMISSION-SUMMARY）。

    只做归类，不改判定：MISMATCH → amount_scale_mismatch，
    UNVERIFIED → amount_unverified（格式/口径无法绑定），其余按异常。
    """
    statuses = {str(mm.get("status") or "") for mm in (mismatches or [])}
    if money_facts.MISMATCH in statuses:
        return "amount_scale_mismatch"
    if money_facts.UNVERIFIED in statuses:
        return "amount_unverified"
    return "amount_gate_error"


def _audit_candidate_rejected(ctx: CaseContext, kind: str, reason: str,
                              summary: str, detail: str = None,
                              rejected_refs: List[str] = None) -> None:
    """R66 §6.2：工具通道候选拒绝纳入既有 candidate.rejected 归集。

    与 `validate_evidence_refs` / 最终 JSON 收口同一事件类型与字段
    （cycleId/kind/reason/summary），使周期"提交完整性"能看到工具层
    拒绝，不再出现"工具明确拒绝但页面显示全部候选已受理"。
    只留痕，不写权威状态、不改业务判定。
    """
    payload: Dict[str, Any] = {
        "cycleId": ctx.cycle_id, "kind": kind, "reason": reason,
        "summary": (summary or "")[:120],
    }
    if detail:
        payload["detail"] = str(detail)[:300]
    if rejected_refs:
        payload["rejectedRefs"] = list(rejected_refs)
    ctx.store.audit(ctx.case_id, "candidate.rejected", run_id=ctx.run_id,
                    task_id=ctx.task_id, payload=payload)


def _amount_gate_reason(mismatches: List[Dict[str, Any]]) -> str:
    """阻断问题 → 模型可见的修正指引（保留既有"量级不符"措辞）。"""
    parts = []
    for mm in (mismatches or [])[:3]:
        expected = mm.get("expected") or []
        if expected:
            exp = "、".join(
                f"{e.get('label') or e.get('metricKey')} "
                f"{money_facts.format_money(money_facts.Decimal(e['value']))}"
                f"（{e.get('evidenceId')}）" for e in expected[:2])
        else:
            exp = ""
        parts.append(f"{mm.get('phrase') or mm.get('reason')}"
                     + (f" 应为 {exp}" if exp else "")
                     + (f"（{mm.get('reason')}）" if mm.get("reason") else ""))
    detail = "；".join(parts)
    return ("金额量级与证据锚点不符（数值精确核对失败），请按工具返回原值"
            "改写后重提：" + detail) if detail else "金额量级与证据锚点不符"


def _declared_growth_gate_fail(ctx: CaseContext, text: str,
                               evidence_ids: Optional[List[str]]) -> Dict[str, Any]:
    """R53/Q1 申报口径增速一致性门（工具通道，fail-safe）。

    无上期同口径申报收入时拒绝“申报收入/申报口径增速 X%”表述；返回
    None（通过/无相关表述）或拒绝信息（含对模型可见的修正指引）。
    """
    try:
        return declared_revenue_growth_gate(ctx, text, evidence_ids)
    except Exception:  # noqa: BLE001
        return None


@_snake_kwargs
def skill_submit_anomaly(ctx: CaseContext, case_id: str, description: str,
                         evidence_ids: List[str] = None,
                         severity: str = "medium") -> str:
    """提交结构化异常候选（r4 §26.3.2）：经证据引用校验后入权威库。

    evidence_ids 中失效/异案/串空间引用被剔除（audit candidate.rejected
    留痕）；剔除后仍有有效证据才提交 add_anomaly，返回结果对模型可见
    （提交失败可修正重提）。
    """
    if getattr(ctx, "cancelled", False):
        raise TaskCancelled()
    # FEAT-20261029-33：description/severity 规范化（severity 归一为
    # high/medium/low）由可移植脚本承担；脚本失败回退原值，证据引用
    # 仍由 validate_evidence_refs 判定（剔除留痕语义不变）。
    norm = _compute_or_raw("submit-anomaly",
                           {"description": description, "severity": severity},
                           {"caseId": case_id, "description": description,
                            "evidenceIds": evidence_ids, "severity": severity})
    if isinstance(norm, dict):
        description = norm.get("description", description)
        severity = norm.get("severity", severity)
    valid, rejected = validate_evidence_refs(
        ctx, evidence_ids, "submit_anomaly", description)
    if not valid:
        return json.dumps({
            "accepted": False, "reason": "无有效证据引用（已剔除："
            + "；".join(rejected) + "），请用工具返回的 evidenceId 重试",
        }, ensure_ascii=False)
    # MONEY-FACT-r1：异常候选为待核对象——不一致/异常阻断，未核验保留
    # 但留痕 amount.unverified（不冒充已核验金额）。
    mm = _amount_gate_fail(ctx, "anomaly", description, valid,
                           allow_unverified=True)
    if mm:
        _audit_candidate_rejected(ctx, "anomaly", _amount_reason_key(mm),
                                  description, _amount_gate_reason(mm),
                                  rejected)
        return json.dumps({
            "accepted": False, "reason": _amount_gate_reason(mm),
            "evidenceIds": valid, "rejectedRefs": rejected or None,
        }, ensure_ascii=False)
    dg = _declared_growth_gate_fail(ctx, description, valid)
    if dg:
        _audit_candidate_rejected(ctx, "anomaly",
                                  "declared_growth_basis_missing",
                                  description, dg["reason"], rejected)
        return json.dumps({
            "accepted": False, "reason": dg["reason"],
            "declaredGrowthClaims": dg["claims"],
            "evidenceIds": valid, "rejectedRefs": rejected or None,
        }, ensure_ascii=False)
    aid = ctx.add_anomaly(description, valid, severity=severity)
    return json.dumps({
        "accepted": True, "anomalyId": aid, "evidenceIds": valid,
        "rejectedRefs": rejected or None,
    }, ensure_ascii=False)


@_snake_kwargs
def skill_submit_hypothesis(ctx: CaseContext, case_id: str, statement: str,
                            verification_plan: str = "",
                            evidence_ids: List[str] = None) -> str:
    """提交结构化假设候选（r4 §26.3.2）：可证伪命题 + 验证计划。

    statement 必须是可证伪命题；同周期同陈述幂等（domain.add_hypothesis
    既有语义）。evidence_ids 仅作形成线索记录，校验规则与异常一致。
    """
    if getattr(ctx, "cancelled", False):
        raise TaskCancelled()
    if not statement or len(statement.strip()) < 8:
        return json.dumps({
            "accepted": False,
            "reason": "假设陈述过短，须为可证伪命题（含待验证的具体事实）",
        }, ensure_ascii=False)
    # FEAT-20261029-33：statement/verification_plan 规范化由可移植脚本承担；
    # 长度门保留在上方（既有语义先于脚本），脚本失败回退原值。
    norm = _compute_or_raw("submit-hypothesis",
                           {"statement": statement,
                            "verificationPlan": verification_plan},
                           {"caseId": case_id, "statement": statement,
                            "verificationPlan": verification_plan,
                            "evidenceIds": evidence_ids})
    if isinstance(norm, dict):
        statement = norm.get("statement", statement)
        verification_plan = norm.get("verificationPlan", verification_plan)
    valid, rejected = validate_evidence_refs(
        ctx, evidence_ids, "submit_hypothesis", statement)
    # MONEY-FACT-r1：假设（含 pending）同样受金额事实约束——不一致阻断，
    # 未核验保留但留痕（形成线索不等于已核实事实）。
    mm = _amount_gate_fail(ctx, "hypothesis", statement, valid,
                           allow_unverified=True,
                           extra_fields={"verificationPlan":
                                         verification_plan or ""})
    if mm:
        _audit_candidate_rejected(ctx, "hypothesis", _amount_reason_key(mm),
                                  statement, _amount_gate_reason(mm),
                                  rejected)
        return json.dumps({
            "accepted": False, "reason": _amount_gate_reason(mm),
            "evidenceIds": valid, "rejectedRefs": rejected or None,
        }, ensure_ascii=False)
    dg = _declared_growth_gate_fail(
        ctx, f"{statement}\n{verification_plan or ''}", valid)
    if dg:
        _audit_candidate_rejected(ctx, "hypothesis",
                                  "declared_growth_basis_missing",
                                  statement, dg["reason"], rejected)
        return json.dumps({
            "accepted": False, "reason": dg["reason"],
            "declaredGrowthClaims": dg["claims"],
            "evidenceIds": valid, "rejectedRefs": rejected or None,
        }, ensure_ascii=False)
    # R24/REQ0005-SOURCE-LINK：形成线索引用随对象落库（与核验依据分开）
    hid = ctx.add_hypothesis(statement, verification_plan=verification_plan or None,
                             formation_ids=valid)
    return json.dumps({
        "accepted": True, "hypothesisId": hid, "status": "pending",
        "formationIds": valid, "rejectedRefs": rejected or None,
    }, ensure_ascii=False)


@_snake_kwargs
def skill_record_finding(ctx: CaseContext, case_id: str, conclusion: str,
                         hypothesis_statement: str = "",
                         evidence_ids: List[str] = None,
                         hypothesis_id: str = "") -> str:
    """记录结构化 Finding（r4 §26.3.2）：结论 + 引用假设/证据。

    R51/P2-1：关联假设优先用原 hypothesis_id（同案校验），ID 缺省或
    本案不存在该 ID 时回退 hypothesis_statement 原文精确匹配；两者都
    解析不到则留空关联并返回缺口说明（不伪造关联）。Finding 可表达
    "当前调查评估及待核事项"，不要求所有假设已证实。
    """
    if getattr(ctx, "cancelled", False):
        raise TaskCancelled()
    # FEAT-20261029-33：conclusion/hypothesis_statement 规范化由可移植脚本
    # 承担；脚本失败回退原值（"无有效证据引用"拒绝路径保持不变）。
    norm = _compute_or_raw("record-finding",
                           {"conclusion": conclusion,
                            "hypothesisStatement": hypothesis_statement,
                            "hypothesisId": hypothesis_id},
                           {"caseId": case_id, "conclusion": conclusion,
                            "hypothesisStatement": hypothesis_statement,
                            "hypothesisId": hypothesis_id,
                            "evidenceIds": evidence_ids})
    if isinstance(norm, dict):
        conclusion = norm.get("conclusion", conclusion)
        hypothesis_statement = norm.get("hypothesisStatement", hypothesis_statement)
        hypothesis_id = norm.get("hypothesisId", hypothesis_id)
    valid, rejected = validate_evidence_refs(
        ctx, evidence_ids, "record_finding", conclusion)
    if not valid:
        return json.dumps({
            "accepted": False, "reason": "无有效证据引用（已剔除："
            + "；".join(rejected) + "），请用工具返回的 evidenceId 重试",
        }, ensure_ascii=False)
    # MONEY-FACT-r1：Finding 是已核验结论出口——不一致/未核验/异常均阻断
    mm = _amount_gate_fail(ctx, "finding", conclusion, valid,
                           allow_unverified=False)
    if mm:
        _audit_candidate_rejected(ctx, "finding", _amount_reason_key(mm),
                                  conclusion, _amount_gate_reason(mm),
                                  rejected)
        return json.dumps({
            "accepted": False, "reason": _amount_gate_reason(mm),
            "evidenceIds": valid, "rejectedRefs": rejected or None,
        }, ensure_ascii=False)
    dg = _declared_growth_gate_fail(ctx, conclusion, valid)
    if dg:
        _audit_candidate_rejected(ctx, "finding",
                                  "declared_growth_basis_missing",
                                  conclusion, dg["reason"], rejected)
        return json.dumps({
            "accepted": False, "reason": dg["reason"],
            "declaredGrowthClaims": dg["claims"],
            "evidenceIds": valid, "rejectedRefs": rejected or None,
        }, ensure_ascii=False)
    hid, gap = resolve_hypothesis_ref(ctx, hypothesis_statement or "",
                                      hypothesis_id=hypothesis_id or None)
    fid = ctx.add_finding(conclusion, hypothesis_id=hid, evidence_ids=valid)
    return json.dumps({
        "accepted": True, "findingId": fid,
        "hypothesisId": hid, "hypothesisGap": gap,
        "evidenceIds": valid, "rejectedRefs": rejected or None,
    }, ensure_ascii=False)


# ---------------------------------------------------------------- 注册表（15 个固定名，顺序即清单顺序）

SKILL_REGISTRY = {
    "financial_analysis": {
        "description": "解析企业三年财务数据（growth_quality）或增值税申报交叉核对（tax_cross_check），评估收入质量、现金流与周转",
        "params": {
            "caseId": {"type": "string", "description": "案件编号，如 CS-2026-001"},
            "focus": {"type": "string", "description": "分析重点：growth_quality / tax_cross_check / debt_structure"},
        },
        "required": ["caseId"],
        "func": skill_financial_analysis,
    },
    "credit_report": {
        "description": "调取人行征信报告：评级、逾期、对外担保",
        "params": {"caseId": {"type": "string"}},
        "required": ["caseId"],
        "func": skill_credit_report,
    },
    "cashflow_analysis": {
        "description": "调取对公账户流水，识别资金异动与期末现金覆盖",
        "params": {"caseId": {"type": "string"}},
        "required": ["caseId"],
        "func": skill_cashflow_analysis,
    },
    "collateral_check": {
        "description": "核查抵押/质押物：评估值、权证状态、抵押率与重复抵押",
        "params": {"caseId": {"type": "string"}},
        "required": ["caseId"],
        "func": skill_collateral_check,
    },
    "repayment_capacity": {
        "description": "偿债能力测算：EBITDA、利息保障倍数、现金短债比、下一期还款覆盖",
        "params": {"caseId": {"type": "string"}},
        "required": ["caseId"],
        "func": skill_repayment_capacity,
    },
    "policy_check": {
        "description": "政策合规检查：行业投向、监管处罚、绿色信贷要求",
        "params": {"caseId": {"type": "string"}},
        "required": ["caseId"],
        "func": skill_policy_check,
    },
    "related_party": {
        "description": "关联交易核查：关联往来、对外担保、互保圈、上下游图谱",
        "params": {"caseId": {"type": "string"}},
        "required": ["caseId"],
        "func": skill_related_party,
    },
    "contract_read": {
        "description": "阅读授信合同关键条款与财务承诺，识别违约事项",
        "params": {"caseId": {"type": "string"}},
        "required": ["caseId"],
        "func": skill_contract_read,
    },
    "litigation_check": {
        "description": "查询司法涉诉记录：案号、角色、标的、状态",
        "params": {"caseId": {"type": "string"}},
        "required": ["caseId"],
        "func": skill_litigation_check,
    },
    "list_cases": {
        "description": "列出案件清单与当前阶段/风险版本（调查起点）",
        "params": {
            "keyword": {"type": "string", "description": "案件编号或借款人关键词，可空"},
        },
        "required": [],
        "func": skill_list_cases,
    },
    "memory_save": {
        "description": "沉淀本案经验/结论到语义记忆（tags 建议含 cycleId / playbookId）",
        "params": {
            "caseId": {"type": "string"},
            "content": {"type": "string", "description": "要沉淀的事实/结论/经验（自然语言）"},
            "tags": {"type": "array", "items": {"type": "string"},
                     "description": "标签，如 [cycleId, kind, playbookId]"},
        },
        "required": ["caseId", "content"],
        "func": skill_memory_save,
    },
    "memory_recall": {
        "description": "召回本案语义记忆（已验证事实/已证伪假设）与跨案参考线索（跨案条目带 case_id 标记）",
        "params": {
            "caseId": {"type": "string"},
            "query": {"type": "string", "description": "召回查询（自然语言）"},
            "topK": {"type": "integer", "description": "返回条数，默认5"},
        },
        "required": ["caseId", "query"],
        "func": skill_memory_recall,
    },
    "submit_anomaly": {
        "description": "提交结构化异常候选（经证据引用校验后入权威库）：发现异常时调用，evidence_ids 用工具返回的 evidenceId",
        "params": {
            "caseId": {"type": "string"},
            "description": {"type": "string", "description": "异常描述（具体事实与信号）"},
            "evidenceIds": {"type": "array", "items": {"type": "string"},
                            "description": "支撑该异常的证据 ID 列表"},
            "severity": {"type": "string", "description": "high / medium / low"},
        },
        "required": ["caseId", "description", "evidenceIds"],
        "func": skill_submit_anomaly,
    },
    "submit_hypothesis": {
        "description": "提交结构化假设候选（可证伪命题 + 验证计划，状态 pending）：提出待验证判断时调用",
        "params": {
            "caseId": {"type": "string"},
            "statement": {"type": "string", "description": "可证伪的假设命题（具体待验证事实）"},
            "verificationPlan": {"type": "string", "description": "验证计划（用什么工具/材料核实）"},
            "evidenceIds": {"type": "array", "items": {"type": "string"},
                            "description": "形成该假设的线索证据 ID（可空）"},
        },
        "required": ["caseId", "statement"],
        "func": skill_submit_hypothesis,
    },
    "record_finding": {
        "description": "记录结构化 Finding（调查结论 + 引用假设/证据）：调查收口时调用，可表达当前评估与待核事项",
        "params": {
            "caseId": {"type": "string"},
            "conclusion": {"type": "string", "description": "调查结论（含待核事项）"},
            "hypothesisId": {"type": "string",
                             "description": "关联假设的原 hypothesis_id（优先；同案校验，"
                                            "不存在时回退 hypothesis_statement 原文匹配）"},
            "hypothesisStatement": {"type": "string", "description": "关联假设的陈述原文（无 hypothesis_id 时按此精确匹配；无关联留空）"},
            "evidenceIds": {"type": "array", "items": {"type": "string"},
                            "description": "支撑结论的证据 ID 列表"},
        },
        "required": ["caseId", "conclusion", "evidenceIds"],
        "func": skill_record_finding,
    },
}
