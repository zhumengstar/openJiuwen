"""客户层盈利聚合 & EVA 单元测试"""

from ftp_engine import (
    CustomerProfitConfig,
    CustomerProfitResult,
    aggregate_customer_profit,
    run_ftp_pricing,
)


class TestCustomerProfit:
    """客户盈利聚合测试"""

    @staticmethod
    def priced(base_curve, ftp_data):
        return run_ftp_pricing(ftp_data.deposits, ftp_data.loans, base_curve)

    @staticmethod
    def test_aggregate_result_type(base_curve, ftp_data):
        dep_ftp, loan_ftp = TestCustomerProfit.priced(base_curve, ftp_data)
        result = aggregate_customer_profit(dep_ftp, loan_ftp)
        assert isinstance(result, CustomerProfitResult)
        assert "eva" in result.customer_profit.columns
        assert "net_income" in result.customer_profit.columns
        assert "avg_margin" in result.customer_profit.columns

    @staticmethod
    def test_net_income_consistency(base_curve, ftp_data):
        """客户净收益 = 存款净收益 + 贷款净收益"""
        dep_ftp, loan_ftp = TestCustomerProfit.priced(base_curve, ftp_data)
        result = aggregate_customer_profit(dep_ftp, loan_ftp)
        df = result.customer_profit
        sample = df.iloc[0]
        assert abs(sample["net_income"] - (sample["deposit_net_income"] + sample["loan_net_income"])) < 1.0

    @staticmethod
    def test_eva_definition(base_curve, ftp_data):
        """EVA = 净收益 − 资本成本"""
        dep_ftp, loan_ftp = TestCustomerProfit.priced(base_curve, ftp_data)
        result = aggregate_customer_profit(dep_ftp, loan_ftp)
        df = result.customer_profit
        sample = df.iloc[0]
        assert abs(sample["eva"] - (sample["net_income"] - sample["capital_cost"])) < 1.0

    @staticmethod
    def test_capital_cost_calculation(base_curve, ftp_data):
        """资本成本 = 贷款本金 × 资本占用系数 × 资本成本率"""
        cfg = CustomerProfitConfig(capital_ratio=0.10, capital_cost_rate=0.10)
        dep_ftp, loan_ftp = TestCustomerProfit.priced(base_curve, ftp_data)
        result = aggregate_customer_profit(dep_ftp, loan_ftp, cfg)
        df = result.customer_profit
        sample = df.iloc[0]
        expected = sample["loan_principal"] * 0.10 * 0.10
        assert abs(sample["capital_cost"] - expected) < 1.0

    @staticmethod
    def test_classification(base_curve, ftp_data):
        """分类逻辑：高价值 / 亏损 / 一般"""
        dep_ftp, loan_ftp = TestCustomerProfit.priced(base_curve, ftp_data)
        result = aggregate_customer_profit(dep_ftp, loan_ftp)
        assert result.high_value_customers["eva"].gt(0).all()
        assert result.loss_customers["eva"].lt(0).all()

    @staticmethod
    def test_summary_counts(base_curve, ftp_data):
        dep_ftp, loan_ftp = TestCustomerProfit.priced(base_curve, ftp_data)
        result = aggregate_customer_profit(dep_ftp, loan_ftp)
        s = result.summary()
        assert s["n_high_value"] == len(result.high_value_customers)
        assert s["n_loss"] == len(result.loss_customers)
        assert s["n_customers"] == len(result.customer_profit)

    @staticmethod
    def test_avg_margin_bounded(base_curve, ftp_data):
        """平均利差应在合理区间内"""
        dep_ftp, loan_ftp = TestCustomerProfit.priced(base_curve, ftp_data)
        result = aggregate_customer_profit(dep_ftp, loan_ftp)
        assert result.customer_profit["avg_margin"].between(-0.05, 0.05).all()
