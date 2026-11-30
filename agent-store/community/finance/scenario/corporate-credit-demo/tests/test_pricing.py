"""财务工作台：基于风险的转移定价与放款流动性风险评估的单元测试。

覆盖 pricing.transfer_pricing 的单调性与结构完整性，以及
pricing.liquidity_risk_assessment 的集中度 / 期限错配敏感性。
"""

import pytest

from agent import pricing
from agent import tools


def _score_obj(company):
    metrics = tools.calculate_financial_metrics(company)
    return tools.credit_score(company, metrics)


def _metrics(company):
    return tools.calculate_financial_metrics(company)


# ---------------------------------------------------------------------------
# 转移定价
# ---------------------------------------------------------------------------
def test_transfer_pricing_structure(low_company):
    sobj = _score_obj(low_company)
    result = pricing.transfer_pricing(sobj, 1000, 12)

    assert set(result) >= {
        "cost_components", "transfer_price", "target_spread",
        "recommended_rate", "annual_interest",
    }
    comps = result["cost_components"]
    for name in ("funding", "operating", "capital",
                 "expected_loss", "risk_spread", "liquidity"):
        assert comps[name] >= 0
    # 建议利率必须高于保本的转移定价
    assert result["recommended_rate"] >= result["transfer_price"]


def test_transfer_pricing_risk_monotonic(low_company, high_company):
    """风险越高（PD 越大），转移定价与建议利率应更高。"""
    low_price = pricing.transfer_pricing(_score_obj(low_company), 1000, 12)
    high_price = pricing.transfer_pricing(_score_obj(high_company), 1000, 12)

    assert low_price["pd"] <= high_price["pd"]
    assert high_price["transfer_price"] >= low_price["transfer_price"]
    assert high_price["recommended_rate"] >= low_price["recommended_rate"]


def test_transfer_pricing_term_premium(low_company):
    """期限越长，流动性溢价越高，建议利率越高。"""
    sobj = _score_obj(low_company)
    short = pricing.transfer_pricing(sobj, 1000, 6)
    long_ = pricing.transfer_pricing(sobj, 1000, 60)
    assert long_["cost_components"]["liquidity"] > short["cost_components"]["liquidity"]
    assert long_["recommended_rate"] > short["recommended_rate"]


# ---------------------------------------------------------------------------
# 放款流动性风险评估
# ---------------------------------------------------------------------------
def test_liquidity_concentration_monotonic(low_company):
    """贷款金额越大，集中度越高，评分越低。"""
    m = _metrics(low_company)
    small = pricing.liquidity_risk_assessment(low_company, m, 100, 12)
    large = pricing.liquidity_risk_assessment(low_company, m, 60000, 12)

    assert large["concentration_ratio"] > small["concentration_ratio"]
    assert large["score"] < small["score"]


def test_liquidity_level_sufficient_for_small_loan(low_company):
    """低风险企业小额短期贷款 → 流动性充足，且无触发提示。"""
    m = _metrics(low_company)
    result = pricing.liquidity_risk_assessment(low_company, m, 1000, 12)
    assert result["level"] == "充足"
    assert result["score"] >= 85
    assert result["flags"] == []


def test_liquidity_term_mismatch_flags(low_company):
    """中长期贷款应触发期限错配提示，评分下降。"""
    m = _metrics(low_company)
    short = pricing.liquidity_risk_assessment(low_company, m, 1000, 12)
    long_ = pricing.liquidity_risk_assessment(low_company, m, 1000, 60)
    assert long_["score"] < short["score"]
    assert any("期限" in f for f in long_["flags"])


def test_liquidity_stress_level_for_huge_concentration(low_company):
    """极端集中度应判定为「紧张」。"""
    m = _metrics(low_company)
    result = pricing.liquidity_risk_assessment(low_company, m, 60000, 60)
    assert result["level"] == "紧张"
    assert result["concentration_ratio"] >= 0.25