"""
企业贷后风险评估核心引擎
=========================
三层递进算法：
  Layer1 一票否决（硬止损）—— 任一命中直接判高风险，终止流程
  Layer2 多维打分（加权求和）—— 经营/信用/债项/行业/区域 五维
  Layer3 专家规则（弹性修正）—— 命中罚分 + 交叉风险加成

全部阈值/权重/规则来自 config/*.yaml，业务可例行调优而无需改代码。
最终分映射监管五级分类，输出可解释的 Markdown 评估报告。

用法：
  python core/engine.py ../../dataset/demo_normal.json       # 单个评估
  python core/engine.py ../../dataset/                       # 批量评估目录
"""

from __future__ import annotations

import json
import logging
import math
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import yaml

logger = logging.getLogger(__name__)


@dataclass
class ReportContext:
    """build_report 的输入参数封装，避免函数参数过多。"""

    data: dict
    comp: dict
    veto: dict
    scoring: dict
    expert: dict
    final_score: float
    cls: dict
    thresholds: dict


# ----------------------------------------------------------------------
# 路径与常量
# ----------------------------------------------------------------------
BASE_DIR = Path(__file__).resolve().parent.parent
CONFIG_DIR = BASE_DIR / "config"

# 评级序号，用于评级大小比较
RANK_ORDER = {"AAA": 1, "AA": 2, "A": 3, "BBB": 4, "BB": 5, "B": 6, "C": 7, "D": 8}

# 数据完备度模块定义：模块名 -> 关键字段清单（用于缺失检测）
COMPLETENESS_MODULES = {
    "企业画像": ["name", "credit_code", "industry_code", "ownership", "company_age", "region_name"],
    "司法信息": ["lawsuits", "executed_records", "asset_frozen", "frozen_amount"],
    "失信信息": ["is_dishonest", "key_person_dishonest", "important_shareholder_credit_flaw"],
    "经营异常": ["business_abnormal"],
    "税务信息": ["tax_credit_rating", "is_owing_tax"],
    "舆情信息": ["public_opinion"],
    "财务报表": ["debt_asset_ratio", "dscr", "current_ratio", "interest_coverage", "net_income", "operating_cf"],
    "抵质押信息": ["coverage_ratio", "value_decline", "collateral_type", "current_value"],
    "担保人信息": ["guarantee_type", "guarantor_rating", "related_guarantee_ratio"],
    "控股股东": ["controlling_person", "equity_pledge_ratio", "controlling_person_missing"],
    "贷款账户": ["five_level_class", "loan_balance", "credit_utilization_ratio"],
    "还款历史": ["overdue_count_6m", "max_overdue_days", "consecutive_normal_months"],
    "内部评级": ["current_rating", "rating_downgrade", "rating_consecutive_downgrade"],
    "现金流信息": ["deposit_decline_rate", "monthly_revenue_decline", "tax_payment_decline"],
    "同业融资": ["interbank_total_amount", "interbank_institution_count", "legal_rep_related_financing"],
    "个人征信": [
        "personal_overdue_5y",
        "current_principal_overdue",
        "current_interest_overdue",
        "credit_card_utilization",
    ],
    "短期债务": ["short_term_debt_amount", "short_term_debt_ratio", "working_capital"],
    "建筑物资产": ["building_asset_newness"],
    "本行融资": ["bank_total_financing", "bank_credit_used"],
    "行业宏观": ["industry_category", "industry_cycle", "industry_npl_ratio", "benchmark_deviation"],
    "区域宏观": ["region_category", "gov_debt_ratio", "population_trend"],
}


# ----------------------------------------------------------------------
# 工具函数
# ----------------------------------------------------------------------
def _safe_num(v: Any, default: float = 0.0) -> float:
    """安全转浮点，None/异常返回 default。"""
    try:
        if v is None:
            return default
        return float(v)
    except (TypeError, ValueError):
        return default


def _fmt(v: Any) -> str:
    """人类可读的值格式化。"""
    if v is None:
        return "缺失"
    if isinstance(v, bool):
        return "是" if v else "否"
    if isinstance(v, float):
        if math.isclose(v, 0.0):
            return "0"
        if abs(v) < 1:  # 比率类展示为百分比
            return f"{v * 100:.1f}%"
        return f"{v:.2f}"
    if isinstance(v, (list, dict)):
        return json.dumps(v, ensure_ascii=False)
    return str(v)


def rating_le(a: str, b: str) -> bool:
    """评级 a 是否 <= b（越差越大）。"""
    return RANK_ORDER.get(str(a), 9) >= RANK_ORDER.get(str(b), 9)


# ----------------------------------------------------------------------
# 派生字段计算
# ----------------------------------------------------------------------
def derive_fields(d: dict) -> dict:
    """计算评估所需的派生字段，原地合并入数据。"""
    d = dict(d)
    total_assets = _safe_num(d.get("total_assets"))
    short_term_debt_amount = _safe_num(d.get("short_term_debt_amount"))
    operating_cf = _safe_num(d.get("operating_cf"))
    net_income = _safe_num(d.get("net_income"))
    working_capital = _safe_num(d.get("working_capital"))
    fin_asset = _safe_num(d.get("financial_asset_balance"))
    interbank_total = _safe_num(d.get("interbank_total_amount"))

    # 现金短债比 = 金融资产余额 / 短期债务
    d["cash_short_debt_ratio"] = (fin_asset / short_term_debt_amount) if short_term_debt_amount else None
    # 营运资本比 = 营运资本 / 总资产
    d["working_capital_ratio"] = (working_capital / total_assets) if total_assets else None
    # 同业融资/总资产
    d["interbank_to_asset"] = (interbank_total / total_assets) if total_assets else None
    # 经营现金流/净利润
    d["ocf_to_netincome"] = (operating_cf / net_income) if net_income else None
    # 经营现金流是否为负
    d["operating_cf_negative"] = operating_cf < 0
    # 停工/恢复（由 business_abnormal 推断；真实场景由接口提供）
    # 注意："停工未恢复"含"恢复"二字，须先判断"未恢复"再判断"已恢复"
    abnormal = str(d.get("business_abnormal", "无"))
    d["is_suspended"] = "停工" in abnormal or "停产" in abnormal
    d["is_recovered"] = ("已恢复" in abnormal) or (
        "恢复" in abnormal and "未恢复" not in abnormal and "未" not in abnormal
    )
    # 押品可补充（默认 True，真实场景由接口提供）
    d.setdefault("collateral_supplementable", True)
    # 行业不良率综合分项取值
    d.setdefault("industry_npl_ratio", 0.0)
    d.setdefault("industry_revenue_decline", 0.0)
    d.setdefault("policy_financing_restriction", False)
    d.setdefault("prosperity_index", None)
    return d


# ======================================================================
# 规则安全求值
# ======================================================================
def _eval_condition(expr: str, ctx: dict) -> bool:
    """安全求值规则表达式。
    支持：比较运算、and/or/not、字段引用、辅助函数 rating_le()、len()。
    通过限制内置命名空间降低风险（适用于受控配置文件）。
    """
    safe_globals = {"__builtins__": {}, "len": len, "rating_le": rating_le, "abs": abs}
    try:
        return bool(eval(expr, safe_globals, ctx))  # noqa: S307 配置来源受控
    except Exception:
        # 字段缺失等导致无法判定时，视为未触发（保守不否决）
        return False


# ======================================================================
# 复合指标脚本（Layer2 中 type=composite 的细项）
# 每个返回 (score, detail_text) 用于可解释性
# ======================================================================
CompositeFn = Callable[[dict], tuple[float, str]]


def _operating_cf_logic(d: dict) -> tuple[float, str]:
    """经营现金流评分：连续负->90 / 为负->60 / OCF净利比<0.5->50 / <1.0->30 / ≥1.0->10。"""
    ocf = _safe_num(d.get("operating_cf"))
    ocf_ni = d.get("ocf_to_netincome")
    if ocf < 0:
        # 是否连续两年为负（简化：由字段 operating_cf_consecutive_negative 提供）
        if d.get("operating_cf_consecutive_negative"):
            return 90, f"经营现金流连续为负(≥2年)"
        return 60, f"经营现金流为负(={_fmt(ocf)})"
    if ocf_ni is not None and ocf_ni < 0.5:
        return 50, f"OCF/净利润={_fmt(ocf_ni)}<0.5"
    if ocf_ni is not None and ocf_ni < 1.0:
        return 30, f"OCF/净利润={_fmt(ocf_ni)}<1.0"
    return 10, f"OCF/净利润={_fmt(ocf_ni)}≥1.0"


def _overdue_logic(d: dict) -> tuple[float, str]:
    cnt = _safe_num(d.get("overdue_count_6m"))
    if cnt >= 3:
        return 90, f"近6月逾期{int(cnt)}次(≥3)"
    if cnt >= 2:
        return 65, f"近6月逾期{int(cnt)}次(≥2)"
    if cnt >= 1:
        return 45, f"近6月逾期{int(cnt)}次(≥1)"
    # 0 次看连续正常月数
    cons = _safe_num(d.get("consecutive_normal_months"))
    if cons >= 24:
        return 10, f"0次逾期，连续正常{int(cons)}月(≥24)"
    if cons >= 12:
        return 20, f"0次逾期，连续正常{int(cons)}月(≥12)"
    if cons >= 6:
        return 30, f"0次逾期，连续正常{int(cons)}月(≥6)"
    return 45, f"0次逾期，连续正常{int(cons)}月(<6)"


def _rating_change_logic(d: dict) -> tuple[float, str]:
    cons = _safe_num(d.get("rating_consecutive_downgrade"))
    if cons >= 2:
        return 90, f"连续降级{int(cons)}次(≥2)"
    if d.get("rating_downgrade"):
        return 60, "评级降级(1次)"
    return 20, "评级无降级"


def _interbank_ratio_bonus(d: dict) -> tuple[float, str]:
    """同业融资/总资产加分：>50% 加20分，否则0分。"""
    r = d.get("interbank_to_asset")
    if r is not None and r > 0.5:
        return 20, f"同业融资/总资产={_fmt(r)}>50% 加20分"
    return 0, f"同业融资/总资产={_fmt(r)}≤50%"


def _interbank_count_bonus(d: dict) -> tuple[float, str]:
    """同业机构数加分：>5 加10分，否则0分。"""
    c = _safe_num(d.get("interbank_institution_count"))
    if c > 5:
        return 10, f"同业机构数={int(c)}>5 加10分"
    return 0, f"同业机构数={int(c)}≤5"


def _personal_overdue_logic(d: dict) -> tuple[float, str]:
    """个人征信评分：>5次或本金逾期->90 / ≥3次或利息逾期->60 / ≥1次->35 / 0次->10。"""
    cnt = _safe_num(d.get("personal_overdue_5y"))
    if cnt > 5 or d.get("current_principal_overdue"):
        return 90, f"近5年个人逾期{int(cnt)}次或本金逾期"
    if cnt >= 3 or d.get("current_interest_overdue"):
        return 60, f"近5年个人逾期{int(cnt)}次或利息逾期"
    if cnt >= 1:
        return 35, f"近5年个人逾期{int(cnt)}次"
    return 10, "近5年个人逾期0次"


def _credit_card_logic(d: dict) -> tuple[float, str]:
    """信用卡评分：套现->80 / 使用率>80%->50 / >50%->30 / ≤50%->10。"""
    if d.get("credit_card_cashout"):
        return 80, "信用卡套现"
    util = _safe_num(d.get("credit_card_utilization"))
    if util > 0.8:
        return 50, f"信用卡使用率={_fmt(util)}>80%"
    if util > 0.5:
        return 30, f"信用卡使用率={_fmt(util)}>50%"
    return 10, f"信用卡使用率={_fmt(util)}≤50%"


def _judicial_logic(d: dict) -> tuple[float, str]:
    """司法信用评分：失信->100 / 冻结->95 / 被执行->75；纳税D级额外+30；取最大值。"""
    triggered = []
    if d.get("is_dishonest"):
        triggered.append(100)
    if d.get("asset_frozen"):
        triggered.append(95)
    if d.get("executed_records"):
        triggered.append(75)
    base = max(triggered) if triggered else 10
    # 纳税评级 D 额外 +30
    tax = str(d.get("tax_credit_rating", ""))
    extra = 30 if tax == "D" else 0
    score = min(100, base + extra)
    parts = []
    if d.get("is_dishonest"):
        parts.append("失信->100")
    if d.get("asset_frozen"):
        parts.append("冻结->95")
    if d.get("executed_records"):
        parts.append("被执行->75")
    if extra:
        parts.append("纳税D级+30")
    detail = "；".join(parts) if parts else "无司法风险(基础10)"
    return score, detail


def _guarantor_logic(d: dict) -> tuple[float, str]:
    """担保人评级评分：失信->95 / ≤BB->70 / ≤A->40 / 其他->15。"""
    if d.get("guarantor_dishonest"):
        return 95, "担保人失信->95"
    rating = str(d.get("guarantor_rating", ""))
    if rating_le(rating, "BB"):
        return 70, f"担保人评级={rating}≤BB->70"
    if rating_le(rating, "A"):
        return 40, f"担保人评级={rating}≤A->40"
    return 15, f"担保人评级={rating}->15"


def _industry_cycle_logic(d: dict) -> tuple[float, str]:
    """行业周期景气评分：收缩且景气<40->85 / 收缩->60 / 扩张->15 / 平稳->35。"""
    cycle = str(d.get("industry_cycle", ""))
    prosperity = d.get("prosperity_index")
    if cycle == "收缩" and prosperity is not None and prosperity < 40:
        return 85, f"行业周期=收缩且景气指数={_fmt(prosperity)}<40->85"
    if cycle == "收缩":
        return 60, "行业周期=收缩->60"
    if cycle == "扩张":
        return 15, "行业周期=扩张->15"
    return 35, "行业周期=平稳->35"


def _industry_npl_logic(d: dict) -> tuple[float, str]:
    """行业不良率综合评分：不良率≥3%->80 / ≥2%->55 / ≥1%->35 / <1%->15；
    行业收入下降≥10% +20；政策融资限制 +25。"""
    npl = _safe_num(d.get("industry_npl_ratio"))
    if npl >= 0.03:
        base = 80
    elif npl >= 0.02:
        base = 55
    elif npl >= 0.01:
        base = 35
    else:
        base = 15
    extra = 0
    parts = [f"行业不良率={_fmt(npl)}->{base}"]
    rev_decline = _safe_num(d.get("industry_revenue_decline"))
    if rev_decline >= 0.10:
        extra += 20
        parts.append(f"行业收入下降={_fmt(rev_decline)}≥10% +20")
    if d.get("policy_financing_restriction"):
        extra += 25
        parts.append("政策融资限制 +25")
    score = min(100, base + extra)
    return score, "；".join(parts)


COMPOSITE_SCRIPTS: dict[str, CompositeFn] = {
    "operating_cf_logic": _operating_cf_logic,
    "overdue_logic": _overdue_logic,
    "rating_change_logic": _rating_change_logic,
    "interbank_ratio_bonus": _interbank_ratio_bonus,
    "interbank_count_bonus": _interbank_count_bonus,
    "personal_overdue_logic": _personal_overdue_logic,
    "credit_card_logic": _credit_card_logic,
    "judicial_logic": _judicial_logic,
    "guarantor_logic": _guarantor_logic,
    "industry_cycle_logic": _industry_cycle_logic,
    "industry_npl_logic": _industry_npl_logic,
}


# ======================================================================
# 评分引擎
# ======================================================================
def _eval_metric(metric: dict, d: dict) -> tuple[float, str, str]:
    """评估单个细项指标。
    返回 (score, current_value_text, standard_text)
    """
    mtype = metric["type"]
    key = metric["key"]
    name = metric["name"]
    raw = d.get(key)
    cur = _fmt(raw)

    if mtype == "lookup":
        m = metric.get("map", {})
        score = m.get(str(raw), metric.get("default", 50))
        std = "/".join(f"{k}={v}" for k, v in m.items())
        return float(score), cur, std

    if mtype == "range_gte":
        val = _safe_num(raw)
        for br in metric["branches"]:
            if "gte" in br and val >= br["gte"]:
                return float(br["score"]), cur, _br_std(metric["branches"], "gte")
        # 无 gte 命中，取 else 兜底（表达最低档）
        for br in metric["branches"]:
            if br.get("else"):
                return float(br["score"]), cur, _br_std(metric["branches"], "gte")
        return 0.0, cur, _br_std(metric["branches"], "gte")

    if mtype == "range_lt":
        val = _safe_num(raw, default=float("inf"))
        for br in metric["branches"]:
            if "lt" in br and val < br["lt"]:
                return float(br["score"]), cur, _br_std(metric["branches"], "lt")
        # 无 lt 命中，取 else 兜底（表达最高档，如 DSCR≥1.5）
        for br in metric["branches"]:
            if br.get("else"):
                return float(br["score"]), cur, _br_std(metric["branches"], "lt")
        return 0.0, cur, _br_std(metric["branches"], "lt")

    if mtype == "composite":
        fn = COMPOSITE_SCRIPTS.get(metric["script"])
        if fn is None:
            return 50.0, cur, "复合脚本未实现"
        score, detail = fn(d)
        return float(score), detail, metric.get("desc", detail)

    return 0.0, cur, ""


def _br_std(branches: list, op: str) -> str:
    """把分支阈值拼成可读判定标准，优先使用 label；无 label 时用易读符号。"""
    # 操作符到易读符号的映射（避免 gte/lt 等技术化缩写暴露给业务人员）
    op_symbol = {"gte": "≥", "lt": "<"}
    sym = op_symbol.get(op, op)
    parts = []
    for br in branches:
        if br.get("else"):
            parts.append(f"{br.get('label', '其他')}->{br['score']}")
        elif "label" in br:
            parts.append(f"{br['label']}->{br['score']}")
        else:
            parts.append(f"{sym}{br[op]}->{br['score']}")
    return " / ".join(parts)


def score_dimensions(d: dict, cfg: dict) -> dict:
    """Layer2：五维度加权打分，返回结构化明细用于可解释报告。"""
    result = {"dimensions": [], "base_score": 0.0}
    total = 0.0
    for dim in cfg["dimensions"]:
        dim_score = 0.0
        sub_items_out = []
        for sub in dim["sub_items"]:
            metrics_out = []
            metric_scores = []
            for m in sub["metrics"]:
                score, cur, std = _eval_metric(m, d)
                metrics_out.append(
                    {
                        "name": m["name"],
                        "current": cur,
                        "standard": std,
                        "score": score,
                    }
                )
                metric_scores.append(score)
            sub_score = sum(metric_scores) / len(metric_scores) if metric_scores else 0
            sub_score = round(sub_score, 1)
            sub_items_out.append(
                {
                    "name": sub["name"],
                    "weight": sub["weight"],
                    "score": sub_score,
                    "metrics": metrics_out,
                }
            )
            dim_score += sub_score * sub["weight"]
        dim_score = round(dim_score, 1)
        result["dimensions"].append(
            {
                "key": dim["key"],
                "name": dim["name"],
                "weight": dim["weight"],
                "score": dim_score,
                "sub_items": sub_items_out,
            }
        )
        total += dim_score * dim["weight"]
    result["base_score"] = round(total, 1)
    return result


# ======================================================================
# Layer1 / Layer3
# ======================================================================
def check_veto(d: dict, rules_cfg: dict) -> dict:
    results = []
    hit = False
    for r in rules_cfg["veto_rules"]:
        triggered = _eval_condition(r["condition"], d)
        results.append(
            {
                "key": r["key"],
                "name": r["name"],
                "triggered": triggered,
                "current": _veto_current(r, d),
                "trigger_text": r["trigger_text"],
            }
        )
        if triggered:
            hit = True
    return {"hit": hit, "rules": results}


def _veto_current(r: dict, d: dict) -> str:
    """生成一票否决的企业现状描述。"""
    k = r["key"]
    if k == "V1":
        return f"历史冻结记录数={len(d.get('history_frozen_records') or [])}"
    if k == "V2":
        return f"重要股东信用瑕疵={_fmt(d.get('important_shareholder_credit_flaw'))}"
    if k == "V3":
        return f"是否失信={_fmt(d.get('is_dishonest'))}"
    if k == "V4":
        return f"实控人失联={_fmt(d.get('controlling_person_missing'))}"
    if k == "V5":
        return f"停工={_fmt(d.get('is_suspended'))}, 已恢复={_fmt(d.get('is_recovered'))}"
    if k == "V6":
        return f"覆盖率={_fmt(d.get('coverage_ratio'))}, 可补充={_fmt(d.get('collateral_supplementable'))}"
    if k == "V7":
        return (
            f"担保方式={d.get('guarantee_type')}, 内部评级={d.get('current_rating')}, "
            f"资产负债率={_fmt(d.get('debt_asset_ratio'))}"
        )
    return ""


def apply_expert_rules(d: dict, rules_cfg: dict) -> dict:
    results = []
    triggered_count = 0
    penalty_sum = 0.0
    for r in rules_cfg["expert_rules"]:
        triggered = _eval_condition(r["condition"], d)
        results.append(
            {
                "key": r["key"],
                "name": r["name"],
                "triggered": triggered,
                "penalty": r["penalty"],
                "current": _expert_current(r, d),
                "trigger_text": r["desc"],
            }
        )
        if triggered:
            triggered_count += 1
            penalty_sum += r["penalty"]
    # 交叉加成
    cross_cfg = rules_cfg["cross"]
    cross_bonus = 0.0
    if triggered_count >= cross_cfg["cross_min"]:
        cross_bonus = (triggered_count - (cross_cfg["cross_min"] - 1)) * cross_cfg["cross_step"]
    return {
        "rules": results,
        "triggered_count": triggered_count,
        "penalty_sum": int(penalty_sum),
        "cross_bonus": int(cross_bonus),
        "total": int(penalty_sum + cross_bonus),
    }


def _expert_current(r: dict, d: dict) -> str:
    k = r["key"]
    if k == "E1":
        return f"DSCR={_fmt(d.get('dscr'))}"
    if k == "E2":
        return f"现金短债比={_fmt(d.get('cash_short_debt_ratio'))}"
    if k == "E3":
        return f"押品价值下跌={_fmt(d.get('value_decline'))}"
    if k == "E4":
        return f"股权质押比例={_fmt(d.get('equity_pledge_ratio'))}"
    if k == "E5":
        return f"法人关联融资={_fmt(d.get('legal_rep_related_financing'))}"
    if k == "E6":
        return f"纳税下降={_fmt(d.get('tax_payment_decline'))}, 连续降级={_fmt(d.get('rating_consecutive_downgrade'))}"
    if k == "E7":
        return f"营运资本比={_fmt(d.get('working_capital_ratio'))}"
    if k == "E8":
        return f"月收入下降率={_fmt(d.get('monthly_revenue_decline'))}"
    if k == "E9":
        return f"同业融资总额={_fmt(d.get('interbank_total_amount'))}"
    return ""


# ======================================================================
# 完备度评估
# ======================================================================
def assess_completeness(d: dict) -> dict:
    total_modules = len(COMPLETENESS_MODULES)
    complete = 0
    missing_detail = []
    for mod, fields in COMPLETENESS_MODULES.items():
        miss = [f for f in fields if d.get(f) is None]
        if not miss:
            complete += 1
        else:
            missing_detail.append({"module": mod, "missing": miss})
    rate = round(complete / total_modules * 100, 1)
    return {
        "rate": rate,
        "complete": complete,
        "total": total_modules,
        "missing": missing_detail,
        "reliable": rate >= 90.0,
    }


# ======================================================================
# 五级分类
# ======================================================================
def classify(score: float, cfg: dict) -> dict:
    for item in cfg["five_level"]:
        if score <= item["max"]:
            return {"level": item["level"], "has_risk": item["has_risk"]}
    last = cfg["five_level"][-1]
    return {"level": last["level"], "has_risk": last["has_risk"]}


# ======================================================================
# 报告生成
# ======================================================================
def _warn_icon(ok: bool) -> str:
    return "❌ 触发" if ok else "✅ 未触发"


def _ewarn(ok: bool) -> str:
    return "⚠️ 触发" if ok else "✅ 未触发"


def build_report(ctx: ReportContext) -> str:
    """生成 Markdown 格式的评估报告。"""
    data = ctx.data
    comp = ctx.comp
    veto = ctx.veto
    scoring = ctx.scoring
    expert = ctx.expert
    final_score = ctx.final_score
    cls = ctx.cls
    thr = ctx.thresholds
    lines = []
    d = data

    # ---- 表头 ----
    lines.append("# 企业贷后风险评估报告\n")
    lines.append("| 项目 | 内容 |")
    lines.append("|------|------|")
    lines.append(f"| 企业名称 | {d.get('name', '')} |")
    lines.append(f"| 信用代码 | {d.get('credit_code', '')} |")
    lines.append(f"| 企业性质 | {d.get('ownership', '')} |")
    lines.append(f"| 所在区域 | {d.get('region_name', '')} |")
    now = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
    lines.append(f"| 评估时间 | {now} (UTC) |")
    lines.append(f"| 数据来源 | MCP采集（外部+行内） |")
    lines.append("")

    # ---- 一、数据完备度 ----
    lines.append("## 一、数据完备度评估\n")
    lines.append(f"- 完备率：**{comp['rate']}%**（{comp['complete']}/{comp['total']}模块）")
    if comp["reliable"]:
        lines.append("- ✅ 数据完备，评估结果可靠")
    else:
        lines.append("- ⚠️ 数据存在缺失，已尽力完成评估，结论存在数据缺失风险")
        for m in comp["missing"]:
            lines.append(f"  - {m['module']}：缺失 {', '.join(m['missing'])}")
    lines.append("")

    # ---- 二、一票否决 ----
    lines.append(f"## 二、一票否决规则检查（{len(veto['rules'])}条）\n")
    lines.append("| 序号 | 状态 | 规则名称 | 企业现状 | 触发条件 |")
    lines.append("|:---:|:---:|------|------|------|")
    for r in veto["rules"]:
        lines.append(
            f"| {r['key']} | {_warn_icon(r['triggered'])} | {r['name']} | {r['current']} | {r['trigger_text']} |"
        )
    lines.append("")
    if veto["hit"]:
        lines.append("> 命中一票否决规则，直接判定高风险，终止后续评分。\n")
        # 提前返回精简报告
        lines.append("## 五、风险判定\n")
        lines.append("| 项目 | 结果 |")
        lines.append("|------|------|")
        lines.append("| 触发层级 | Layer1 一票否决 |")
        lines.append("| 风险判定 | **有风险 ❌** |")
        lines.append("| 五级分类 | 损失 |")
        lines.append("| 预警信号 | 红色 |")
        lines.append("| 处置建议 | 紧急处置，上报风险管理部门 |")
        return "\n".join(lines)

    lines.append(f"> {len(veto['rules'])}条否决规则均未触发\n")

    # ---- 三、多维度评分 ----
    lines.append("## 三、多维度风险评分\n")
    for dim in scoring["dimensions"]:
        lines.append(f"### {dim['name']}（权重{int(dim['weight'] * 100)}%）- {dim['score']}分\n")
        lines.append("| 子指标 | 权重 | 评分 |")
        lines.append("|--------|:---:|:---:|")
        for s in dim["sub_items"]:
            lines.append(f"| {s['name']} | {int(s['weight'] * 100)}% | {s['score']} |")
        lines.append("")
        lines.append("**细项拆解：**\n")
        for s in dim["sub_items"]:
            lines.append(f"**{s['name']}\n")
            lines.append("| 细项 | 当前值/判定 | 判断标准 | 得分 |")
            lines.append("|------|------|------|:---:")
            for m in s["metrics"]:
                lines.append(f"| {m['name']} | {m['current']} | {m['standard']} | {m['score']} |")
            lines.append("")
    lines.append(f"**基础评分（加权）：{scoring['base_score']}分**\n")

    # ---- 四、专家规则修正 ----
    lines.append(f"## 四、专家规则修正（{len(expert['rules'])}条+交叉判定）\n")
    lines.append("| 序号 | 状态 | 规则名称 | 罚分 | 企业现状 | 触发条件 |")
    lines.append("|:---:|:---:|------|:---:|------|------|")
    for r in expert["rules"]:
        p = f"+{r['penalty']}" if r["triggered"] else "-"
        lines.append(
            f"| {r['key']} | {_ewarn(r['triggered'])} | {r['name']} | {p} | {r['current']} | {r['trigger_text']} |"
        )
    lines.append("")
    lines.append(f"交叉判定：触发{expert['triggered_count']}条规则，交叉加分{expert['cross_bonus']}\n")
    lines.append(f"**修正合计：+{expert['total']}分**（触发 {expert['triggered_count']}/{len(expert['rules'])} 条）\n")

    # ---- 五、风险判定 ----
    lines.append("## 五、风险判定\n")
    lines.append("| 项目 | 结果 |")
    lines.append("|------|------|")
    lines.append(f"| 触发层级 | Layer3 综合决策 |")
    lines.append(f"| 基础评分 | {scoring['base_score']} |")
    lines.append(f"| 专家修正 | +{expert['total']} |")
    lines.append(f"| 最终评分 | **{final_score}**（阈值 {thr['risk_threshold']}）|")
    risk_text = "**有风险 ❌**" if cls["has_risk"] else "**无风险 ✅**"
    lines.append(f"| 风险判定 | {risk_text} |")
    lines.append(f"| 五级分类 | {cls['level']} |")
    signal = (
        "红色"
        if cls["has_risk"] and final_score > thr["alert_red_score_from"]
        else ("黄色" if cls["has_risk"] else "绿色")
    )
    lines.append(f"| 预警信号 | {signal} |")
    advice = _advice(cls, final_score)
    lines.append(f"| 处置建议 | {advice} |")
    lines.append("")

    # ---- 六、评估结论 ----
    lines.append("## 六、评估结论\n")
    lines.append("### 综合评价\n")
    summary = _build_summary(BuildSummaryInput(d, scoring, expert, final_score, cls, thr))
    lines.append(summary + "\n")

    lines.append("### 关键风险提炼\n")
    lines.append("| 风险项 | 维度/规则 | 分值 | 说明 |")
    lines.append("|:---:|------|:---:|------|")
    # 维度风险 top2
    dims_sorted = sorted(scoring["dimensions"], key=lambda x: x["score"], reverse=True)
    for dim in dims_sorted[:2]:
        top_sub = max(dim["sub_items"], key=lambda x: x["score"])
        lines.append(f"| ⚠️ | {dim['name']} | {dim['score']}分 | {top_sub['name']}（{top_sub['score']}）贡献最大 |")
    # 触发的专家规则
    for r in expert["rules"]:
        if r["triggered"]:
            lines.append(f"| ⚠️ | {r['key']}_{r['name']} | +{r['penalty']}分 | {r['current']} |")
    if expert["cross_bonus"]:
        lines.append(f"| ⚠️ | 交叉风险 | +{expert['cross_bonus']}分 | 触发{expert['triggered_count']}条规则叠加 |")
    lines.append("")
    lines.append(
        f"专家修正+{expert['total']}分"
        + ("，推动最终评分超过阈值。" if cls["has_risk"] else "，最终评分未超阈值。")
        + "\n"
    )

    lines.append("### 判定逻辑\n")
    lines.append("| 层级 | 判定过程 |")
    lines.append("|:---:|------|")
    lines.append(f"| Layer1 一票否决 | {len(veto['rules'])}条均未触发 -> 进入维度评分 |")
    dim_parts = " + ".join(f"{dim['name']}{dim['score']}×{int(dim['weight'] * 100)}%" for dim in scoring["dimensions"])
    lines.append(f"| Layer2 维度评分 | 基础评分{scoring['base_score']}分（{dim_parts}）|")
    triggered_names = "，".join(f"{r['key']}_{r['name']}" for r in expert["rules"] if r["triggered"]) or "无"
    lines.append(
        f"| Layer3 专家规则 | 触发{expert['triggered_count']}条（{triggered_names}），修正+{expert['total']}分 |"
    )
    if cls["has_risk"]:
        final_judge = (
            f"{scoring['base_score']} + {expert['total']} = {final_score} > {thr['risk_threshold']} -> **有风险 ❌**"
        )
    else:
        final_judge = (
            f"{scoring['base_score']} + {expert['total']} = {final_score} ≤ {thr['risk_threshold']} -> **无风险 ✅**"
        )
    lines.append(f"| 最终判定 | {final_judge} |")
    lines.append("")

    lines.append("### 处置建议\n")
    lines.append(f"**{advice}**\n")
    focus = dims_sorted[0]
    lines.append(f"建议持续关注{focus['name']}（{focus['score']}分）。\n")

    return "\n".join(lines)


def _advice(cls: dict, score: float) -> str:
    if cls["level"] == "损失":
        return "紧急处置，上报风险管理部门"
    if cls["level"] == "可疑":
        return "重点监控，制定风险化解方案，适时压缩授信"
    if cls["level"] == "次级":
        return "加强贷后监控，要求增补风险缓释措施"
    if cls["level"] == "关注":
        return "持续关注，定期复核关键风险指标"
    return "常规贷后管理，按期复查"


@dataclass
class BuildSummaryInput:
    d: dict
    scoring: dict
    expert: dict
    final_score: float
    cls: dict
    thr: dict


def _build_summary(inp: BuildSummaryInput) -> str:
    """生成评估结论的综合评价：概括企业基本面+高风险维度+专家规则命中情况。"""
    d = inp.d
    scoring = inp.scoring
    expert = inp.expert
    final_score = inp.final_score
    cls = inp.cls
    thr = inp.thr
    risk = "有风险 ❌" if cls["has_risk"] else "无风险 ✅"
    risk_thr = thr["risk_threshold"]
    parts = [
        f"该企业最终评分**{final_score}分**，"
        + (f"超过风险阈值{risk_thr}分，判定" if cls["has_risk"] else f"未超风险阈值{risk_thr}分，判定")
        + f"**{risk}**。"
    ]

    # 企业基本面概括
    age = d.get("company_age")
    own = d.get("ownership")
    dar = d.get("debt_asset_ratio")
    dscr = d.get("dscr")
    basics = []
    if age is not None:
        basics.append(f"成立{int(age)}年")
    if own:
        basics.append(str(own))
    dar_warn = thr["debt_asset_warn"]
    dscr_warn = thr["dscr_warn"]
    if dar is not None and dar >= dar_warn:
        basics.append(f"资产负债率{_fmt(dar)}（超{int(dar_warn * 100)}%警戒线，财务结构偏紧）")
    elif dar is not None:
        basics.append(f"资产负债率{_fmt(dar)}（财务结构尚可）")
    if dscr is not None and dscr < dscr_warn:
        basics.append(f"DSCR {_fmt(dscr)}（低于{dscr_warn}安全线，偿债能力不足）")
    elif dscr is not None:
        basics.append(f"DSCR {_fmt(dscr)}（偿债能力良好）")
    if basics:
        parts.append("企业" + "，".join(basics) + "。")

    # 高风险维度概括
    dims_sorted = sorted(scoring["dimensions"], key=lambda x: x["score"], reverse=True)
    if cls["has_risk"] and dims_sorted[0]["score"] >= thr["weak_dim_score"]:
        weak_parts = "；".join(
            f"{s['name']}偏弱" for s in dims_sorted[0]["sub_items"] if s["score"] >= thr["weak_sub_score"]
        )
        parts.append(f"主要风险集中于{dims_sorted[0]['name']}（{dims_sorted[0]['score']}分），{weak_parts}。")
    # 专家规则命中概括
    triggered = [r for r in expert["rules"] if r["triggered"]]
    if triggered:
        keys = "、".join(r["name"] for r in triggered[:4])
        tail = "，是推升最终评分超阈值的关键因素。" if cls["has_risk"] else "。"
        parts.append(f"专家规则命中{len(triggered)}项（{keys}），修正+{expert['total']}分{tail}")
    return "".join(parts)


# ======================================================================
# 主引擎
# ======================================================================
class RiskEngine:
    def __init__(self, scoring_path: str | Path = None, rules_path: str | Path = None):
        self.scoring_cfg = self._load(scoring_path or CONFIG_DIR / "scoring.yaml")
        self.rules_cfg = self._load(rules_path or CONFIG_DIR / "rules.yaml")
        self.thresholds = self._report_thresholds()

    def _report_thresholds(self) -> dict:
        """报告文案阈值：risk_threshold 与 report_thresholds 均取自 scoring.yaml，不在代码中硬编码。"""
        thr = dict(self.scoring_cfg["report_thresholds"])
        thr["risk_threshold"] = self.scoring_cfg["risk_threshold"]
        return thr

    @staticmethod
    def _load(path: Path) -> dict:
        with open(path, encoding="utf-8") as f:
            return yaml.safe_load(f)

    def evaluate(self, data: dict) -> dict:
        """完整评估流程，返回结构化结果 + 报告文本。"""
        d = derive_fields(data)
        comp = assess_completeness(d)
        veto = check_veto(d, self.rules_cfg)

        # Layer1 命中 -> 直接高风险
        if veto["hit"]:
            cls = {"level": "损失", "has_risk": True}
            ctx = ReportContext(
                data=data,
                comp=comp,
                veto=veto,
                scoring={"dimensions": [], "base_score": 0},
                expert={"rules": [], "triggered_count": 0, "total": 0},
                final_score=100.0,
                cls=cls,
                thresholds=self.thresholds,
            )
            report = build_report(ctx)
            return {
                "final_score": 100.0,
                "classification": cls,
                "report": report,
                "completeness": comp,
                "veto_hit": True,
            }

        scoring = score_dimensions(d, self.scoring_cfg)
        expert = apply_expert_rules(d, self.rules_cfg)
        final_score = min(self.rules_cfg["score_cap"], scoring["base_score"] + expert["total"])
        final_score = round(final_score, 1)
        cls = classify(final_score, self.scoring_cfg)
        ctx = ReportContext(
            data=data,
            comp=comp,
            veto=veto,
            scoring=scoring,
            expert=expert,
            final_score=final_score,
            cls=cls,
            thresholds=self.thresholds,
        )
        report = build_report(ctx)
        return {
            "final_score": final_score,
            "classification": cls,
            "report": report,
            "completeness": comp,
            "veto_hit": False,
            "base_score": scoring["base_score"],
            "expert_total": expert["total"],
        }

    def evaluate_file(self, path: str | Path) -> str:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
        return self.evaluate(data)["report"]


# ----------------------------------------------------------------------
# CLI
# ----------------------------------------------------------------------
def _run_cli() -> int:
    import sys

    if len(sys.argv) < 2:
        logger.warning("用法: python core/engine.py <data.json|data_dir>")
        return 0
    target = Path(sys.argv[1])
    engine = RiskEngine()
    files = [target] if target.is_file() else sorted(target.glob("*.json"))
    for fp in files:
        result = engine.evaluate(json.loads(fp.read_text(encoding="utf-8")))
        logger.info("=" * 70)
        logger.info("文件: %s", fp.name)
        logger.info(
            "最终评分: %s  分类: %s  风险: %s",
            result["final_score"],
            result["classification"]["level"],
            "有" if result["classification"]["has_risk"] else "无",
        )
        logger.info("=" * 70)
        # 可选：写报告到文件
        out = fp.with_suffix(".report.md")
        out.write_text(result["report"], encoding="utf-8")
        logger.info("报告已生成: %s", out)
    return 0


if __name__ == "__main__":
    sys.exit(_run_cli())
