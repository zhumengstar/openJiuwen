"""完整流水线 - 端到端测试"""

import json

from portfolio_evaluator import evaluate_portfolio
from risk_engine import (
    calculate_portfolio_returns,
    decompose_risk,
    interpret_alpha,
    interpret_beta,
    rolling_capm,
    run_capm_regression,
)
from strategy_advisor import generate_rebalance_advice


class TestFullPipeline:
    """完整流水线：数据 → CAPM → 风险拆解 → 评分 → 建议"""

    @staticmethod
    def test_end_to_end(full_pipeline_data):
        """端到端测试：整个评估流程"""
        data = full_pipeline_data
        stock_returns = data["stock_returns"]
        benchmark_returns = data["benchmark_returns"]
        weights = data["weights"]

        # Step 1: 计算组合收益
        portfolio_returns = calculate_portfolio_returns(stock_returns, weights)
        assert len(portfolio_returns) > 200
        assert portfolio_returns.std() > 0

        # Step 2: CAPM回归
        capm = run_capm_regression(portfolio_returns, benchmark_returns, use_robust=True)
        assert capm.beta is not None
        assert capm.r_squared > 0
        # 组合Beta应在个股Beta范围内
        assert 0.5 < capm.beta < 1.5

        # Step 3: 风险拆解
        risk = decompose_risk(portfolio_returns, benchmark_returns, capm.beta, capm.residual_std)
        assert risk.total_volatility > 0
        assert abs(risk.systematic_ratio + risk.idiosyncratic_ratio - 1.0) < 0.02

        # Step 4: 组合评分
        score = evaluate_portfolio(
            alpha_annual=capm.alpha,
            beta=capm.beta,
            idiosyncratic_ratio=risk.idiosyncratic_ratio,
            r_squared=capm.r_squared,
            alpha_significant=capm.alpha_significant,
        )
        assert 0 <= score.total_score <= 100
        assert score.rating in ["优质组合", "合格组合", "需优化组合"]

        # Step 5: 调仓建议
        advice = generate_rebalance_advice(
            alpha_annual=capm.alpha,
            beta=capm.beta,
            idiosyncratic_ratio=risk.idiosyncratic_ratio,
            total_score=score.total_score,
        )
        assert advice.diagnosis is not None
        assert len(advice.to_dict()["strategies"]) == 3

    @staticmethod
    def test_rolling_window_pipeline(full_pipeline_data):
        """滚动窗口流水线"""
        data = full_pipeline_data
        portfolio_returns = calculate_portfolio_returns(data["stock_returns"], data["weights"])

        rolling_df = rolling_capm(
            portfolio_returns=portfolio_returns,
            benchmark_returns=data["benchmark_returns"],
            window=60,
            use_robust=True,
        )

        assert len(rolling_df) > 0
        assert "beta" in rolling_df.columns
        assert "alpha" in rolling_df.columns
        assert "r_squared" in rolling_df.columns

        # Beta应在合理范围
        assert rolling_df["beta"].mean() > 0.5
        assert rolling_df["beta"].mean() < 1.5

    @staticmethod
    def test_interpretations(full_pipeline_data):
        """解读函数覆盖"""
        data = full_pipeline_data
        portfolio_returns = calculate_portfolio_returns(data["stock_returns"], data["weights"])
        capm = run_capm_regression(portfolio_returns, data["benchmark_returns"])

        beta_interp = interpret_beta(capm.beta)
        assert "level" in beta_interp
        assert "description" in beta_interp

        alpha_interp = interpret_alpha(capm.alpha)
        assert "level" in alpha_interp
        assert "description" in alpha_interp

    @staticmethod
    def test_json_serialization(full_pipeline_data):
        """结果JSON序列化验证"""
        data = full_pipeline_data
        portfolio_returns = calculate_portfolio_returns(data["stock_returns"], data["weights"])
        capm = run_capm_regression(portfolio_returns, data["benchmark_returns"])
        risk = decompose_risk(portfolio_returns, data["benchmark_returns"], capm.beta)

        # 验证所有结果可JSON序列化
        json.dumps(capm.to_dict())
        json.dumps(risk.to_dict())

        score = evaluate_portfolio(capm.alpha, capm.beta, risk.idiosyncratic_ratio)
        json.dumps(score.to_dict())

        advice = generate_rebalance_advice(capm.alpha, capm.beta, risk.idiosyncratic_ratio)
        json.dumps(advice.to_dict())


class TestAPIEndpoints:
    """Flask API 端点测试"""

    @staticmethod
    def test_health_endpoint(app_client):
        """健康检查接口"""
        resp = app_client.get("/api/health")
        assert resp.status_code == 200
        data = resp.get_json()
        assert data["status"] == "ok"
        assert data["service"] == "stock-risk-assessment"

    @staticmethod
    def test_synthetic_data_endpoint(app_client):
        """模拟数据生成接口"""
        resp = app_client.post(
            "/api/portfolio/synthetic", data=json.dumps({"n_stocks": 5, "n_days": 100}), content_type="application/json"
        )
        assert resp.status_code == 200
        data = resp.get_json()
        assert data["success"] is True
        assert len(data["dates"]) == 100

    @staticmethod
    def test_evaluate_endpoint(app_client):
        """组合评估接口"""
        payload = {
            "holdings": [
                {"symbol": "STOCK_1", "weight": 0.3},
                {"symbol": "STOCK_2", "weight": 0.25},
                {"symbol": "STOCK_3", "weight": 0.2},
                {"symbol": "STOCK_4", "weight": 0.15},
                {"symbol": "STOCK_5", "weight": 0.1},
            ],
            "window": 60,
            "use_robust": True,
            "use_synthetic": True,
        }
        resp = app_client.post("/api/portfolio/evaluate", data=json.dumps(payload), content_type="application/json")
        assert resp.status_code == 200
        data = resp.get_json()
        assert data["success"] is True
        assert "capm" in data
        assert "risk_decomposition" in data
        assert "score" in data
        assert "advice" in data
        # 验证核心字段
        assert data["capm"]["beta"] is not None
        assert data["score"]["total_score"] is not None
        assert data["score"]["rating"] in ["优质组合", "合格组合", "需优化组合"]

    @staticmethod
    def test_evaluate_missing_holdings(app_client):
        """缺少holdings参数应返回400"""
        resp = app_client.post("/api/portfolio/evaluate", data=json.dumps({}), content_type="application/json")
        assert resp.status_code == 400

    @staticmethod
    def test_report_endpoint(app_client):
        """控制台报告生成接口"""
        payload = {
            "holdings": [
                {"symbol": "STOCK_1", "weight": 0.5},
                {"symbol": "STOCK_2", "weight": 0.5},
            ],
            "format": "console",
            "use_synthetic": True,
        }
        resp = app_client.post("/api/portfolio/report", data=json.dumps(payload), content_type="application/json")
        assert resp.status_code == 200
        data = resp.get_json()
        assert data["success"] is True
        assert "股票组合风险评估报告" in data.get("report", "")

    @staticmethod
    def test_llm_analysis_endpoint(app_client):
        """大模型智能分析接口（未配置时回退规则建议）"""
        evaluate_payload = {
            "holdings": [
                {"symbol": "SYMB_A", "weight": 0.3},
                {"symbol": "SYMB_B", "weight": 0.3},
                {"symbol": "SYMB_C", "weight": 0.4},
            ],
            "window": 60,
            "use_robust": True,
            "use_synthetic": True,
        }
        eval_resp = app_client.post(
            "/api/portfolio/evaluate", data=json.dumps(evaluate_payload), content_type="application/json"
        )
        eval_json = eval_resp.get_json()
        assert eval_json["success"] is True

        resp = app_client.post(
            "/api/report/llm-analysis", data=json.dumps({"eval_result": eval_json}), content_type="application/json"
        )
        assert resp.status_code == 200
        data = resp.get_json()
        assert data["success"] is True
        assert data["source"] in ("llm", "fallback")
        assert data["analysis"]

    @staticmethod
    def test_llm_analysis_missing_eval_result(app_client):
        """缺少 eval_result 应返回 400"""
        resp = app_client.post("/api/report/llm-analysis", data=json.dumps({}), content_type="application/json")
        assert resp.status_code == 400
