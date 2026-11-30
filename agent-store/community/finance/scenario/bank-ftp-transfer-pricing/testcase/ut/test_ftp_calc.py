"""FTP 核心定价引擎单元测试"""

from ftp_engine.ftp_calc import (
    price_asset,
    price_liability,
    run_ftp_pricing,
)


class TestFtpPricing:
    """FTP 定价测试"""

    @staticmethod
    def test_liability_margin_definition(base_curve, deposit_row):
        """负债利差 = FTP 负债价格 − 合同利率"""
        r = price_liability(deposit_row, base_curve)
        assert r.side == "liability"
        assert abs(r.margin - (r.ftp_rate - r.contract_rate)) < 1e-12

    @staticmethod
    def test_asset_margin_definition(base_curve, amortizing_loan_row):
        """资产利差 = 合同利率 − FTP 资产价格"""
        r = price_asset(amortizing_loan_row, base_curve)
        assert r.side == "asset"
        assert abs(r.margin - (r.contract_rate - r.ftp_rate)) < 1e-12

    @staticmethod
    def test_liability_ftp_positive(base_curve, deposit_row):
        r = price_liability(deposit_row, base_curve)
        assert r.ftp_rate > 0
        assert r.curve_rate > 0
        assert r.term_years > 0

    @staticmethod
    def test_liability_ftp_above_contract(base_curve, deposit_row):
        """典型存款 FTP 价格应高于合同利率（正利差）"""
        r = price_liability(deposit_row, base_curve)
        assert r.ftp_rate > r.contract_rate
        assert r.margin > 0

    @staticmethod
    def test_asset_ftp_below_contract(base_curve, amortizing_loan_row):
        """典型贷款 FTP 成本应低于合同利率（正利差）"""
        r = price_asset(amortizing_loan_row, base_curve)
        assert r.ftp_rate < r.contract_rate
        assert r.margin > 0

    @staticmethod
    def test_term_matching_curve_rate(base_curve, deposit_row):
        """期限匹配法：1Y 存款的 curve_rate 应等于 1Y 曲线点 2.5%"""
        r = price_liability(deposit_row, base_curve, method="match_maturity")
        assert abs(r.curve_rate - 0.025) < 1e-9

    @staticmethod
    def test_cashflow_differs_for_amortizing(base_curve, amortizing_loan_row):
        """分期还本贷款：现金流拆分法与期限匹配法应得到不同结果"""
        mm = price_asset(amortizing_loan_row, base_curve, method="match_maturity")
        cf = price_asset(amortizing_loan_row, base_curve, method="cashflow")
        assert cf.curve_rate != mm.curve_rate

    @staticmethod
    def test_cashflow_equals_match_for_deposit(base_curve, deposit_row):
        """存款退化为期限匹配，两种方法 curve_rate 一致"""
        mm = price_liability(deposit_row, base_curve, method="match_maturity")
        cf = price_liability(deposit_row, base_curve, method="cashflow")
        assert abs(cf.curve_rate - mm.curve_rate) < 1e-12

    @staticmethod
    def test_collateral_reduces_asset_ftp(base_curve, amortizing_loan_row):
        """有抵质押 → FTP 资产成本低于无抵质押"""
        secured = amortizing_loan_row.copy()
        secured["collateral_flag"] = True
        unsecured = amortizing_loan_row.copy()
        unsecured["collateral_flag"] = False
        r_sec = price_asset(secured, base_curve)
        r_unsec = price_asset(unsecured, base_curve)
        assert r_sec.ftp_rate < r_unsec.ftp_rate

    @staticmethod
    def test_risk_level_increases_spread(base_curve, amortizing_loan_row):
        """客户风险等级越高，FTP 资产成本越高"""
        low = amortizing_loan_row.copy()
        low["customer_risk_level"] = 1
        high = amortizing_loan_row.copy()
        high["customer_risk_level"] = 5
        assert price_asset(high, base_curve).ftp_rate > price_asset(low, base_curve).ftp_rate

    @staticmethod
    def test_run_ftp_pricing_columns(base_curve, ftp_data):
        """run_ftp_pricing 应新增 FTP 相关列"""
        dep_ftp, loan_ftp = run_ftp_pricing(
            ftp_data.deposits,
            ftp_data.loans,
            base_curve,
        )
        for col in ("ftp_rate", "curve_rate", "spread", "margin", "spread_amount", "term_years"):
            assert col in dep_ftp.columns
            assert col in loan_ftp.columns
        assert len(dep_ftp) == len(ftp_data.deposits)
        assert len(loan_ftp) == len(ftp_data.loans)

    @staticmethod
    def test_spread_amount_sign(base_curve, deposit_row):
        """spread_amount = principal * margin * term，正利差为正"""
        r = price_liability(deposit_row, base_curve)
        assert r.spread_amount > 0
        assert abs(r.spread_amount - r.principal * r.margin * r.term_years) < 1e-3
