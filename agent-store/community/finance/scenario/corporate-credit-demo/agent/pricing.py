"""财务工作台：基于风险的转移定价 + 放款流动性风险评估。

本模块实现财务工作台（资金与流动性管理）的两类确定性量化逻辑，均不依赖大模型，
可复现、可审计，与 tools.py / risk_model.py 同属「领域确定性计算层」：

    1. transfer_pricing            —— 基于风险的贷款转移定价（FTP）
    2. liquidity_risk_assessment   —— 放款对银行流动性风险的评估

转移定价遵循银行资金转移定价（Funds Transfer Pricing）的通用拆解：

    转移定价 = 资金成本 + 运营成本 + 资本成本
              + 期望损失（EL = PD × LGD）
              + 非预期损失溢价（按 L1~L5 风险等级）
              + 期限流动性溢价

建议客户利率 = 转移定价 + 目标净利差。违约概率 PD 与风险等级由
``risk_model.score_company`` 输出的数据驱动 Logistic 评分卡提供。

流动性风险评估从「单笔集中度」「期限错配」「借款企业自身流动性」三个维度
打分，输出流动性等级（充足/关注/一般/紧张）与触发提示。
"""

import logging

from . import config

logger = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# 期限流动性溢价
# ---------------------------------------------------------------------------
def liquidity_premium(loan_term_months):
    """按期限计算流动性溢价（年化），期限越长错配越大，设上限。"""
    years = max(0, loan_term_months) / 12.0
    premium = years * config.LIQUIDITY_PREMIUM_PER_YEAR
    return min(premium, config.LIQUIDITY_PREMIUM_CAP)


# ---------------------------------------------------------------------------
# Step 1: 基于风险的转移定价（FTP）
# ---------------------------------------------------------------------------
def transfer_pricing(score_obj, loan_amount, loan_term_months):
    """基于风险的贷款转移定价。

    Args:
        score_obj: 风控评审输出的评分对象，含 ``model``（评分卡 pd / risk_level）。
        loan_amount: 贷款金额（万元）。
        loan_term_months: 贷款期限（月）。

    Returns:
        dict：各成本分项（年化）、转移定价、目标利差、建议客户利率与年利息成本。
    """
    model = (score_obj or {}).get("model", {}) or {}
    pd = float(model.get("pd", 0.0) or 0.0)
    risk_level = model.get("risk_level") or "L3"

    expected_loss = pd * config.LGD
    risk_spread = config.RISK_SPREAD.get(risk_level, config.RISK_SPREAD["L3"])
    term_premium = liquidity_premium(loan_term_months)

    cost_components = {
        "funding": config.FUNDING_COST_RATE,       # 资金成本
        "operating": config.OPERATING_COST_RATE,   # 运营成本
        "capital": config.CAPITAL_COST_RATE,       # 资本成本
        "expected_loss": expected_loss,            # 期望损失 EL=PD×LGD
        "risk_spread": risk_spread,                # 非预期损失溢价
        "liquidity": term_premium,                 # 期限流动性溢价
    }
    transfer_price = sum(cost_components.values())
    target_spread = config.TARGET_SPREAD_RATE
    recommended_rate = transfer_price + target_spread

    logger.info(
        "转移定价：pd=%.4f level=%s term=%d月 → 转移定价 %.2f%% / 建议利率 %.2f%%",
        pd, risk_level, loan_term_months, transfer_price * 100, recommended_rate * 100,
    )
    return {
        "loan_term_months": loan_term_months,
        "pd": pd,
        "risk_level": risk_level,
        "lgd": config.LGD,
        "cost_components": cost_components,
        "transfer_price": transfer_price,
        "target_spread": target_spread,
        "recommended_rate": recommended_rate,
        "annual_interest": loan_amount * recommended_rate,
    }


# ---------------------------------------------------------------------------
# Step 2: 放款对银行流动性风险的评估
# ---------------------------------------------------------------------------
def liquidity_risk_assessment(company, metrics, loan_amount, loan_term_months):
    """评估该笔放款对银行流动性的影响。

    从三个维度打分（满分 100，扣分制）：

      - 单笔集中度：贷款金额 / 银行流动性缓冲
      - 期限错配：贷款期限相对短期负债的错配程度
      - 借款企业自身流动性：流动比率与经营现金流

    Returns:
        dict：流动性等级、评分、集中度、触发提示与结论。
    """
    buffer = config.BANK_LIQUIDITY_BUFFER
    concentration = (loan_amount / buffer) if buffer else 0.0

    flags = []
    score = 100.0

    # 单笔集中度
    if concentration >= config.LIQUIDITY_CONC_ALERT:
        flags.append(f"单笔放款集中度过高：占流动性缓冲 {concentration:.1%}")
        score -= 40
    elif concentration >= config.LIQUIDITY_CONC_WARN:
        flags.append(f"单笔放款集中度偏高：占流动性缓冲 {concentration:.1%}")
        score -= 20

    # 期限错配
    if loan_term_months > config.LIQUIDITY_TERM_WARN:
        if loan_term_months >= config.LIQUIDITY_TERM_ALERT:
            flags.append(f"贷款期限 {loan_term_months} 个月，中长期资金占用加剧期限错配")
            score -= 25
        else:
            flags.append(f"贷款期限 {loan_term_months} 个月，与短期负债存在期限错配")
            score -= 15

    # 借款企业自身流动性
    if float(metrics.get("current_ratio", 1.0) or 1.0) < 1.0:
        flags.append("借款企业流动比率低于 1，自身短期流动性偏紧")
        score -= 15
    if float(metrics.get("operating_cashflow", 0.0) or 0.0) < 0:
        flags.append("借款企业经营现金流为负，还款来源对流动性构成压力")
        score -= 15

    score = max(0.0, min(100.0, score))

    if score >= 85:
        level = "充足"
        conclusion = "放款对银行流动性冲击有限，可按计划投放资金。"
    elif score >= 70:
        level = "关注"
        conclusion = "存在一定流动性占用，建议分批投放并预留流动性缓冲。"
    elif score >= 55:
        level = "一般"
        conclusion = "流动性压力上升，建议缩短期限、控制投放节奏并加强头寸监测。"
    else:
        level = "紧张"
        conclusion = "流动性风险显著，需评估资金来源与期限匹配后方可放款。"

    logger.info(
        "流动性评估：level=%s score=%.1f conc=%.1f%% term=%d月",
        level, score, concentration * 100, loan_term_months,
    )
    return {
        "level": level,
        "score": round(score, 1),
        "concentration_ratio": concentration,
        "loan_term_months": loan_term_months,
        "flags": flags,
        "conclusion": conclusion,
    }
