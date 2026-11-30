"""工具层单元测试：确定性计算与规则引擎（评分、财务指标、合规一票否决）。

覆盖正常 / 边界 / 异常 / 一票否决场景，断言口径与《风险分级具体阈值规则》一致。
"""

import pytest

from agent import config, tools


def _metrics(company):
    return tools.calculate_financial_metrics(company)


class TestLoadCompanies:
    @staticmethod
    def test_load_returns_three_companies(companies):
        assert len(companies) == 3

    @staticmethod
    def test_find_company_hit(companies):
        assert tools.find_company(companies, "示例精密制造有限公司") is not None

    @staticmethod
    def test_find_company_miss(companies):
        assert tools.find_company(companies, "不存在的企业") is None


class TestFinancialMetrics:
    @staticmethod
    def test_low_company_metrics(low_company):
        m = _metrics(low_company)
        assert m["total_assets"] == 120000
        assert m["equity"] == 72000
        assert abs(m["debt_ratio"] - 0.4) < 1e-6
        assert m["current_ratio"] > 2.0
        assert m["net_margin"] > 0.08

    @staticmethod
    def test_medium_company_debt_ratio(medium_company):
        m = _metrics(medium_company)
        assert 0.7 < m["debt_ratio"] < 0.9

    @staticmethod
    def test_high_company_debt_ratio_above_redline(high_company):
        m = _metrics(high_company)
        assert m["debt_ratio"] > config.DEBT_RATIO_REDLINE

    @pytest.mark.parametrize(
        "assets,liabilities,expected",
        [
            (10000, 0, 0.0),     # 零负债
            (0, 1000, 0.0),      # 零资产边界
            (1000, 1000, 1.0),   # 资不抵债临界
            (1000, 2000, 2.0),   # 资不抵债
        ],
    )
    def test_debt_ratio_boundary(self, assets, liabilities, expected):
        company = {
            "financials": {
                "balance_sheet": [
                    {
                        "year": "2025",
                        "total_assets": assets,
                        "total_liabilities": liabilities,
                        "current_assets": 0,
                        "current_liabilities": 0,
                        "equity": assets - liabilities,
                    }
                ],
                "income": [{"year": "2025", "revenue": 100, "net_profit": 10}],
                "cashflow": [{"year": "2025", "operating": 10}],
            }
        }
        assert tools.calculate_financial_metrics(company)["debt_ratio"] == expected

    @staticmethod
    def test_negative_profit_net_margin():
        company = {
            "financials": {
                "balance_sheet": [
                    {
                        "year": "2025",
                        "total_assets": 10000,
                        "total_liabilities": 4000,
                        "current_assets": 5000,
                        "current_liabilities": 2000,
                        "equity": 6000,
                    }
                ],
                "income": [{"year": "2025", "revenue": 8000, "net_profit": -200}],
                "cashflow": [{"year": "2025", "operating": -500}],
            }
        }
        assert tools.calculate_financial_metrics(company)["net_margin"] < 0


class TestCreditScore:
    @staticmethod
    def test_breakdown_keys_match_weights(low_company):
        score_obj = tools.credit_score(low_company, _metrics(low_company))
        assert set(score_obj["breakdown"]) == set(config.SCORE_WEIGHTS)
        assert round(sum(score_obj["breakdown"].values()), 1) == score_obj["score"]

    @staticmethod
    def test_low_risk_score(low_company):
        score_obj = tools.credit_score(low_company, _metrics(low_company))
        assert score_obj["score"] == 96.0
        assert score_obj["score"] >= config.AUTO_APPROVE_SCORE
        assert score_obj["suggested_amount"] > 0

    @staticmethod
    def test_medium_risk_score(medium_company):
        score_obj = tools.credit_score(medium_company, _metrics(medium_company))
        assert score_obj["score"] == 63.0
        assert config.MANUAL_REVIEW_SCORE <= score_obj["score"] < config.AUTO_APPROVE_SCORE

    @staticmethod
    def test_high_risk_score(high_company):
        score_obj = tools.credit_score(high_company, _metrics(high_company))
        assert score_obj["score"] == 16.0
        assert score_obj["score"] < config.MANUAL_REVIEW_SCORE

    @staticmethod
    def test_pd_monotonic_with_score(low_company, high_company):
        low_pd = tools.credit_score(low_company, _metrics(low_company))["pd"]
        high_pd = tools.credit_score(high_company, _metrics(high_company))["pd"]
        assert high_pd > low_pd


class TestVetoCheck:
    @staticmethod
    def test_low_company_no_veto(low_company):
        assert tools.veto_check(low_company, _metrics(low_company)) == []

    @staticmethod
    def test_medium_company_no_veto(medium_company):
        assert tools.veto_check(medium_company, _metrics(medium_company)) == []

    @staticmethod
    def test_high_company_veto_rules(high_company):
        veto = tools.veto_check(high_company, _metrics(high_company))
        rules = [item["rule"] for item in veto]
        assert len(veto) == 6
        assert rules.count("财务造假") == 2
        for rule in ("失信惩戒", "财务造假", "重大风险", "欺诈嫌疑", "资不抵债"):
            assert rule in rules


class TestComplianceCheck:
    @staticmethod
    def test_low_company_pass(low_company):
        score_obj = tools.credit_score(low_company, _metrics(low_company))
        result = tools.compliance_check(low_company, 1000, score_obj)
        assert result["red_lines"] == []
        assert result["veto"] == []
        assert "debt_ratio" in result["metrics"]

    @staticmethod
    def test_high_company_red_lines(high_company):
        score_obj = tools.credit_score(high_company, _metrics(high_company))
        result = tools.compliance_check(high_company, 500, score_obj)
        assert len(result["red_lines"]) == 6
        assert len(result["veto"]) == 6

    @staticmethod
    def test_over_limit_warning(low_company):
        score_obj = tools.credit_score(low_company, _metrics(low_company))
        result = tools.compliance_check(low_company, config.MAX_LOAN + 1, score_obj)
        assert any("超过演示上限" in w for w in result["warnings"])


class TestLegalRisk:
    @staticmethod
    def test_low_company_no_flags(low_company):
        assert tools.query_legal_risk(low_company)["risk_flags"] == []

    @staticmethod
    def test_high_company_has_dishonest_flag(high_company):
        legal = tools.query_legal_risk(high_company)
        assert legal["dishonest"] is True
        assert any("失信被执行人" in f for f in legal["risk_flags"])


class TestFraudCheck:
    @staticmethod
    def test_low_company_no_fraud(low_company):
        assert tools.fraud_check(low_company, _metrics(low_company)) == []

    @staticmethod
    def test_high_company_fraud_flags(high_company):
        assert len(tools.fraud_check(high_company, _metrics(high_company))) > 0


class TestBusinessProfile:
    @staticmethod
    def test_profile_fields(low_company):
        profile = tools.query_business_profile(low_company)
        assert profile["credit_code"] == low_company["credit_code"]
        assert profile["actual_controller"] == low_company["actual_controller"]
        assert isinstance(profile["shareholding"], list)
