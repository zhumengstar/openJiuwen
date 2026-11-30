"""抵质押物风险管理：押品准入、估值、抵押率、覆盖率与处置测算的单元测试。"""

from agent import agents, collateral


class TestAppraiseItem:
    @staticmethod
    def test_eligible_house():
        item = {
            "type": "房产",
            "description": "厂房",
            "declared_value": 10000,
            "ownership_verified": True,
            "registration_status": "已登记",
            "encumbrance": "无",
        }
        detail = collateral.appraise_item(item)
        assert detail["eligible"] is True
        assert detail["prohibited"] is False
        assert detail["appraised_value"] == 8500.0  # 10000 × 0.85

    @staticmethod
    def test_prohibited_type():
        item = {
            "type": "受限流通股权",
            "declared_value": 3000,
            "ownership_verified": True,
            "registration_status": "已登记",
        }
        detail = collateral.appraise_item(item)
        assert detail["prohibited"] is True
        assert detail["eligible"] is False
        assert detail["appraised_value"] == 0.0

    @staticmethod
    def test_unverified_ownership():
        item = {
            "type": "房产",
            "declared_value": 10000,
            "ownership_verified": False,
            "registration_status": "已登记",
        }
        detail = collateral.appraise_item(item)
        assert detail["eligible"] is False
        assert any("权属" in f for f in detail["flags"])

    @staticmethod
    def test_unregistered():
        item = {
            "type": "应收账款",
            "declared_value": 8000,
            "ownership_verified": True,
            "registration_status": "未登记",
        }
        detail = collateral.appraise_item(item)
        assert detail["eligible"] is False
        assert any("登记" in f for f in detail["flags"])


class TestAssessCollateral:
    @staticmethod
    def test_low_company_sufficient(low_company):
        result = collateral.assess_collateral(low_company, 1000)
        assert result["level"] == "充足"
        assert result["coverage_ratio"] >= 1.2
        assert result["eligible_value"] > 0
        assert result["prohibited_hits"] == []

    @staticmethod
    def test_high_company_prohibited(high_company):
        result = collateral.assess_collateral(high_company, 1000)
        assert result["level"] == "禁入"
        assert result["eligible_value"] == 0
        assert "受限流通股权" in result["prohibited_hits"]

    @staticmethod
    def test_coverage_monotonic_with_loan(low_company):
        small = collateral.assess_collateral(low_company, 1000)
        big = collateral.assess_collateral(low_company, 30000)
        assert big["coverage_ratio"] < small["coverage_ratio"]
        assert big["ltv"] > small["ltv"]


class TestRunCollateral:
    @staticmethod
    def test_run_collateral_returns_assessment(low_company, make_state):
        result = agents.run_collateral(make_state(), low_company, 1000)
        assert "assessment" in result
        assert "opinion" in result
        assert result["assessment"]["level"] == "充足"