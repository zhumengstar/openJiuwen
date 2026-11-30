"""信贷工具集：确定性计算层（领域小模型 + 规则引擎）。

本模块对应 AI 原生三层决策体系中的「领域小模型层」与「规则引擎层」：
  - 信用评分、财务指标计算等确定性量化，不走大模型（可复现、可审计）；
  - 合规刚性校验由规则引擎完成，保证监管红线不依赖模型输出。

所有金额单位统一为「万元」。
"""

import json
import logging
import os

from . import config, risk_model

logger = logging.getLogger(__name__)


def _clip(value, lo=0.0, hi=100.0):
    """截断到 [lo, hi] 区间。"""
    return max(lo, min(hi, value))


def load_companies():
    """加载 dataset/companies.json 中的模拟企业列表。"""
    path = config.COMPANIES_FILE
    if not os.path.isfile(path):
        raise FileNotFoundError(f"模拟企业数据集不存在：{path}")
    with open(path, encoding="utf-8") as fh:
        return json.load(fh)


def find_company(companies, name):
    """按企业名称查找，找不到返回 None。"""
    for company in companies:
        if company.get("name") == name:
            return company
    return None


# ---------------------------------------------------------------------------
# 工商信息采集
# ---------------------------------------------------------------------------
def query_business_profile(company):
    """梳理股权结构、实际控制人、分支机构与关联企业。"""
    return {
        "credit_code": company.get("credit_code"),
        "industry": company.get("industry"),
        "region": company.get("region"),
        "founded_year": company.get("founded_year"),
        "legal_rep": company.get("legal_rep"),
        "actual_controller": company.get("actual_controller"),
        "employees": company.get("employees"),
        "shareholding": company.get("shareholding", []),
        "branches": company.get("branches", []),
        "related_parties": company.get("related_parties", []),
    }


# ---------------------------------------------------------------------------
# 财务报表解析
# ---------------------------------------------------------------------------
def _latest(sheet_rows):
    """取排序后最新一期的行（已按年份升序存放）。"""
    if not sheet_rows:
        return {}
    return sheet_rows[-1]


def calculate_financial_metrics(company):
    """解析三大报表，计算偿债 / 盈利 / 营运能力指标。

    Returns:
        dict，含 debt_ratio、current_ratio、net_margin、revenue_growth、
        roe 以及最新一期资产负债表快照。
    """
    financials = company.get("financials", {})
    balance = financials.get("balance_sheet", [])
    income = financials.get("income", [])
    cashflow = financials.get("cashflow", [])

    latest_bs = _latest(balance)
    latest_is = _latest(income)

    total_assets = latest_bs.get("total_assets", 0) or 0
    total_liabilities = latest_bs.get("total_liabilities", 0) or 0
    current_assets = latest_bs.get("current_assets", 0) or 0
    current_liabilities = latest_bs.get("current_liabilities", 0) or 0
    equity = latest_bs.get("equity", 0) or 0

    debt_ratio = total_liabilities / total_assets if total_assets else 0.0
    current_ratio = current_assets / current_liabilities if current_liabilities else 0.0
    net_margin = latest_is.get("net_profit", 0) / latest_is.get("revenue", 1) if income else 0.0
    roe = latest_is.get("net_profit", 0) / equity if equity else 0.0

    revenue_growth = 0.0
    if len(income) >= 2:
        prev_rev = income[-2].get("revenue", 0) or 0
        cur_rev = latest_is.get("revenue", 0) or 0
        if prev_rev:
            revenue_growth = (cur_rev - prev_rev) / prev_rev

    metrics = {
        "latest_year": latest_bs.get("year", latest_is.get("year")),
        "total_assets": total_assets,
        "total_liabilities": total_liabilities,
        "current_assets": current_assets,
        "current_liabilities": current_liabilities,
        "equity": equity,
        "revenue": latest_is.get("revenue", 0),
        "net_profit": latest_is.get("net_profit", 0),
        "operating_cashflow": (_latest(cashflow).get("operating", 0) if cashflow else 0),
        "debt_ratio": debt_ratio,
        "current_ratio": current_ratio,
        "net_margin": net_margin,
        "revenue_growth": revenue_growth,
        "roe": roe,
    }
    return metrics


# ---------------------------------------------------------------------------
# 信用评分（确定性量化，可复现）
# ---------------------------------------------------------------------------
def _controller_ratio(company):
    """实际控制人持股比例（用于股权清晰度判断）。"""
    controller = company.get("actual_controller")
    for holder in company.get("shareholding", []):
        if holder.get("holder") == controller:
            return holder.get("ratio", 0) or 0
    return 0.0


def _cashflow_series(company):
    """近三年经营现金流净额（按年份升序）。"""
    return [row.get("operating", 0) or 0 for row in company.get("financials", {}).get("cashflow", [])]


def _model_features(company, metrics):
    """从企业 + 财务指标提取 Logistic 评分卡所需特征向量。

    特征口径与 ``risk_model.FEATURE_ORDER`` 一一对应，均为确定性映射，
    不含大模型语义判断，保证数据驱动评分可复现可审计。
    """
    import datetime

    year_now = datetime.date.today().year
    equity = metrics["equity"]
    credit = company.get("credit", {})
    total_assets = metrics["total_assets"]

    guarantee_ratio = (credit.get("guarantee_amount", 0) or 0) / equity if equity else 0.0
    cashflow_ratio = metrics["operating_cashflow"] / total_assets if total_assets else 0.0

    return {
        "debt_ratio": metrics["debt_ratio"],
        "current_ratio": metrics["current_ratio"],
        "net_margin": metrics["net_margin"],
        "revenue_growth": metrics["revenue_growth"],
        "roe": metrics["roe"],
        "cashflow_ratio": cashflow_ratio,
        "company_age": max(0, year_now - (company.get("founded_year") or year_now)),
        "employees": company.get("employees") or 0,
        "controller_ratio": _controller_ratio(company),
        "guarantee_ratio": guarantee_ratio,
        "dishonest": 1 if company.get("dishonest") else 0,
        "litigation": 1 if company.get("litigation") else 0,
    }


def credit_score(company, metrics):
    """基于五维评分模型计算信用评分、违约概率与建议额度。

    五维：主体资质(20) / 财务健康(30) / 信用司法(25) / 反欺诈(15) /
    合规投向(10)，满分 100；各维度得分累加即为总分，维度满分见
    ``config.SCORE_WEIGHTS``。

    Returns:
        dict，含 score(0-100)、pd、suggested_amount(万元)、breakdown(分维度得分)。
    """
    import datetime

    year_now = datetime.date.today().year
    equity = metrics["equity"]
    credit = company.get("credit", {})

    # ---- 主体资质（20）：成立年限 / 资本实力 / 股权清晰 / 经营状态 / 行业地位 ----
    founded = company.get("founded_year") or year_now
    age = max(0, year_now - founded)
    q_age = 4 if age >= 10 else (3 if age >= 5 else (1 if age >= 2 else 0))
    q_capital = 4 if equity >= 50000 else (2 if equity >= 10000 else 0)
    ctrl_ratio = _controller_ratio(company)
    q_equity_clear = 5 if ctrl_ratio >= 0.5 else (2 if ctrl_ratio >= 0.3 else 0)
    if company.get("dishonest"):
        q_status = 0
    elif company.get("administrative_penalties"):
        q_status = 2
    else:
        q_status = 4
    employees = company.get("employees") or 0
    q_position = 3 if employees >= 500 else (1 if employees >= 100 else 0)
    qualification = q_age + q_capital + q_equity_clear + q_status + q_position

    # ---- 财务健康（30）：偿债 / 盈利 / 营运 / 现金流质量 ----
    dr = metrics["debt_ratio"]
    f_debt = 6 if dr <= 0.5 else (3 if dr <= 0.7 else 0)
    cr = metrics["current_ratio"]
    f_current = 5 if cr >= 2.0 else (3 if cr >= 1.0 else 0)
    nm = metrics["net_margin"]
    f_margin = 6 if nm >= 0.08 else (3 if nm >= 0.03 else 0)
    cf_series = _cashflow_series(company)
    positive_now = bool(cf_series) and cf_series[-1] > 0
    prior_positive = positive_now and (len(cf_series) < 2 or cf_series[-2] > 0)
    if prior_positive:
        f_cashflow = 6
    elif positive_now:
        f_cashflow = 3
    else:
        f_cashflow = 0
    rg = metrics["revenue_growth"]
    f_growth = 4 if rg >= 0.15 else (2 if rg >= 0 else 0)
    turnover = metrics["revenue"] / metrics["total_assets"] if metrics["total_assets"] else 0
    f_turnover = 3 if turnover >= 1.5 else (1 if turnover >= 0.5 else 0)
    financial = f_debt + f_current + f_margin + f_cashflow + f_growth + f_turnover

    # ---- 信用司法（25）：征信逾期 / 对外担保 / 涉诉 / 行政处罚 / 负面舆情 ----
    c_overdue = 0 if credit.get("overdue") else 8
    guarantee_ratio = (credit.get("guarantee_amount", 0) or 0) / equity if equity else 0
    c_guarantee = 5 if guarantee_ratio < 0.2 else (3 if guarantee_ratio <= 0.5 else 0)
    c_litigation = 0 if company.get("litigation") else 6
    penalties = company.get("administrative_penalties", [])
    c_penalty = 3 if not penalties else (1 if len(penalties) == 1 else 0)
    news = company.get("negative_news", [])
    c_news = 3 if not news else (1 if len(news) == 1 else 0)
    credit_judicial = c_overdue + c_guarantee + c_litigation + c_penalty + c_news

    # ---- 反欺诈（15）：财务真实性 / 关联交易 / 主体真实性 / 多头借贷 ----
    af_financial = (
        5
        if metrics["operating_cashflow"] > 0
        and metrics["operating_cashflow"] >= metrics["net_profit"] * 0.5
        else 0
    )
    af_related = 0 if company.get("related_transactions") else 4
    af_entity = 3 if employees >= 100 else 0
    af_multi = 0 if credit.get("multi_lending") else 3
    anti_fraud = af_financial + af_related + af_entity + af_multi

    # ---- 合规投向（10）：行业准入 / 产品匹配 / 用途合规 ----
    if company.get("industry_restricted"):
        cp_industry = 0
    else:
        industry = company.get("industry", "")
        cp_industry = 5 if ("装备" in industry or "科技" in industry) else 3
    cp_product = 3  # 演示口径：产品资质默认匹配
    cp_usage = 2  # 演示口径：用途合规默认通过
    compliance = cp_industry + cp_product + cp_usage

    breakdown = {
        "qualification": qualification,
        "financial": financial,
        "credit_judicial": credit_judicial,
        "anti_fraud": anti_fraud,
        "compliance": compliance,
    }
    score = round(float(sum(breakdown.values())), 1)

    # 数据驱动违约概率：Logistic 评分卡（替代经验映射 PD）
    model_result = risk_model.score_company(_model_features(company, metrics))
    pd = model_result["pd"]

    # 建议额度：净资产 * 比例，再乘评分系数（0.5~1.0）
    factor = 0.5 + _clip(score, 0.0, 100.0) / 100.0 * 0.5
    raw_suggested = equity * config.MAX_LOAN_RATIO * factor
    suggested = _clip(raw_suggested, float(config.MIN_LOAN), float(config.MAX_LOAN))

    return {
        "score": score,
        "pd": round(pd, 4),
        "suggested_amount": round(suggested, 1),
        # 建议额度的完整计算口径，供前端“计算过程”与审计复核
        "suggested_amount_detail": {
            "equity": round(equity, 1),
            "ratio": config.MAX_LOAN_RATIO,
            "score_factor": round(factor, 4),
            "raw": round(raw_suggested, 1),
            "clipped": round(suggested, 1),
        },
        "breakdown": breakdown,
        "model": model_result,
    }


# ---------------------------------------------------------------------------
# 舆情 / 司法风险穿透
# ---------------------------------------------------------------------------
def query_legal_risk(company):
    """检索企业及实控人的涉诉、失信、行政处罚、负面舆情。"""
    risk_flags = []
    if company.get("dishonest"):
        risk_flags.append("企业或实控人被列入失信被执行人名单")

    litigation = company.get("litigation", [])
    for item in litigation:
        if item.get("role") == "被告" and item.get("amount", 0) > 500:
            risk_flags.append(f"重大涉诉：{item.get('title', '')}，涉案金额 {item.get('amount')} 万元")

    for item in company.get("administrative_penalties", []):
        risk_flags.append(f"行政处罚：{item}")

    for item in company.get("negative_news", []):
        risk_flags.append(f"负面舆情：{item}")

    return {
        "dishonest": company.get("dishonest"),
        "litigation": litigation,
        "administrative_penalties": company.get("administrative_penalties", []),
        "negative_news": company.get("negative_news", []),
        "risk_flags": risk_flags,
    }


# ---------------------------------------------------------------------------
# 反欺诈核验
# ---------------------------------------------------------------------------
def fraud_check(company, metrics):
    """识别关联交易、资金空转、虚假财报、多头借贷等欺诈特征。"""
    flags = []
    if company.get("related_transactions"):
        flags.append("存在大额关联交易，需核查资金空转与虚增营收风险")
    if metrics["revenue"] > 0 and metrics["operating_cashflow"] < metrics["net_profit"] * 0.3:
        flags.append("经营现金流明显低于净利润，营收真实性存疑")
    if company.get("credit", {}).get("multi_lending"):
        flags.append("存在多头借贷特征，需核查整体债务水平")
    if company.get("negative_news") and any("造假" in n or "虚增" in n for n in company["negative_news"]):
        flags.append("负面舆情涉及财务造假 / 虚增营收")
    return flags


# ---------------------------------------------------------------------------
# 合规刚性校验（规则引擎）
# ---------------------------------------------------------------------------
def veto_check(company, metrics):
    """一票否决规则集：命中任意一条直接判定高风险（拒绝）。"""
    veto = []
    if company.get("industry_restricted"):
        veto.append({"rule": "合规红线", "detail": "所属行业属监管禁入 / 限制类投向"})
    if company.get("dishonest"):
        veto.append({"rule": "失信惩戒", "detail": "企业或实控人被列入失信被执行人名单"})

    # 财务造假：经营现金流与净利润严重背离，或负面舆情涉造假
    if metrics["revenue"] > 0 and metrics["operating_cashflow"] < metrics["net_profit"] * 0.5:
        veto.append({"rule": "财务造假", "detail": "经营现金流与净利润严重背离，财报真实性存疑"})
    if any("造假" in n or "虚增" in n for n in company.get("negative_news", [])):
        veto.append({"rule": "财务造假", "detail": "负面舆情涉及财务造假 / 虚增营收"})

    # 重大风险：单笔涉诉金额超过净资产 30%
    equity = metrics["equity"]
    for item in company.get("litigation", []):
        if equity and item.get("amount", 0) > equity * 0.3:
            veto.append({"rule": "重大风险", "detail": f"涉诉金额 {item.get('amount')} 万元超过净资产 30%"})
            break

    # 欺诈嫌疑：关联交易叠加多头借贷，或疑似空壳企业
    if company.get("related_transactions") and company.get("credit", {}).get("multi_lending"):
        veto.append({"rule": "欺诈嫌疑", "detail": "大额关联交易叠加多头借贷，疑似关联套贷"})
    if (company.get("employees") or 0) < 50:
        veto.append({"rule": "欺诈嫌疑", "detail": "在册员工极少，疑似空壳企业"})

    # 资不抵债：资产负债率触及红线
    if metrics["debt_ratio"] > config.DEBT_RATIO_REDLINE:
        veto.append({
            "rule": "资不抵债",
            "detail": (
                f"资产负债率 {metrics['debt_ratio']:.1%} 超过红线 "
                f"{config.DEBT_RATIO_REDLINE:.0%}，资不抵债风险"
            ),
        })
    return veto


def compliance_check(company, loan_amount, score_obj):
    """执行监管合规与行内政策的刚性校验与一票否决。

    Returns:
        dict：``red_lines`` 为禁止性事项文本（含一票否决项），``veto`` 为
        结构化一票否决明细，``warnings`` 为提示性事项。
    """
    metrics = calculate_financial_metrics(company)
    veto = veto_check(company, metrics)
    red_lines = [item["detail"] for item in veto]

    warnings = []
    if loan_amount > config.MAX_LOAN:
        warnings.append(f"申请金额超过演示上限 {config.MAX_LOAN} 万元")
    if score_obj["suggested_amount"] > 0 and loan_amount > score_obj["suggested_amount"] * 1.5:
        warnings.append(
            f"申请金额 {loan_amount} 万元显著高于模型建议额度 "
            f"{score_obj['suggested_amount']:.0f} 万元"
        )

    return {"red_lines": red_lines, "veto": veto, "warnings": warnings, "metrics": metrics}