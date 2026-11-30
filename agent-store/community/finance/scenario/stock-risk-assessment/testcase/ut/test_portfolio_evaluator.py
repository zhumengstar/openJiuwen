"""组合评估（100分制评分）- 单元测试"""

from portfolio_evaluator import evaluate_portfolio


class TestPortfolioEvaluator:
    """组合评分测试"""

    @staticmethod
    def test_excellent_portfolio():
        """优质组合：α>0, β合理, 低非系统风险"""
        score = evaluate_portfolio(
            alpha_annual=0.08,  # 8%年化超额
            beta=1.0,
            idiosyncratic_ratio=0.15,
            r_squared=0.75,
            alpha_significant=True,
        )
        assert score.total_score >= 80
        assert score.rating == "优质组合"
        assert score.alpha_score == 50

    @staticmethod
    def test_poor_portfolio():
        """劣质组合：α<0, β偏高, 高非系统风险"""
        score = evaluate_portfolio(
            alpha_annual=-0.05,
            beta=1.6,
            idiosyncratic_ratio=0.60,
            r_squared=0.40,
            alpha_significant=False,
        )
        assert score.total_score < 60
        assert score.rating == "需优化组合"

    @staticmethod
    def test_qualified_portfolio():
        """合格组合：α微弱正(不显著罚分), β合理, 高非系统风险拉低总分"""
        score = evaluate_portfolio(
            alpha_annual=0.003,  # 微弱正
            beta=1.1,  # 合理区间
            idiosyncratic_ratio=0.55,  # >50%，风险得分0
            alpha_significant=False,  # 不显著减10分
        )
        assert 60 <= score.total_score < 80
        assert score.rating == "合格组合"

    @staticmethod
    def test_alpha_negative_zero_score():
        """α<0时Alpha维度应为0分"""
        score = evaluate_portfolio(
            alpha_annual=-0.02,
            beta=1.0,
            idiosyncratic_ratio=0.20,
        )
        assert score.alpha_score == 0
        assert score.details["alpha_level"] == "较差"

    @staticmethod
    def test_beta_optimal_full_score():
        """β在0.8-1.2区间应得满分"""
        for beta in [0.8, 0.9, 1.0, 1.1, 1.2]:
            score = evaluate_portfolio(
                alpha_annual=0.05,
                beta=beta,
                idiosyncratic_ratio=0.20,
            )
            assert score.beta_score == 30, f"Beta={beta}得分={score.beta_score}"

    @staticmethod
    def test_beta_edge_half_score():
        """β在边缘区间应得15分"""
        for beta in [0.6, 1.4]:
            score = evaluate_portfolio(
                alpha_annual=0.05,
                beta=beta,
                idiosyncratic_ratio=0.20,
            )
            assert score.beta_score == 15, f"Beta={beta}得分={score.beta_score}"

    @staticmethod
    def test_risk_stability_full_score():
        """非系统风险<30%应得满分"""
        score = evaluate_portfolio(
            alpha_annual=0.05,
            beta=1.0,
            idiosyncratic_ratio=0.25,
        )
        assert score.risk_stability_score == 20

    @staticmethod
    def test_risk_stability_zero_score():
        """非系统风险>50%应得0分"""
        score = evaluate_portfolio(
            alpha_annual=0.05,
            beta=1.0,
            idiosyncratic_ratio=0.55,
        )
        assert score.risk_stability_score == 0

    @staticmethod
    def test_to_dict():
        """to_dict 序列化"""
        score = evaluate_portfolio(0.05, 1.0, 0.20, 0.60, True)
        d = score.to_dict()
        assert "total_score" in d
        assert d["total_score"] == 100  # 满分
        assert d["rating"] == "优质组合"
