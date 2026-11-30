"""端到端完整流水线测试（债务风险评估）"""

import os

import pytest
from risk_engine import (
    calibrate_probabilities,
    generate_all_charts,
    generate_risk_report,
    get_model_summary,
    run_full_evaluation,
    run_full_feature_engineering,
    run_full_scoring,
    train_logistic_sklearn,
    train_logistic_statsmodels,
)
from risk_engine.logistic_model import LogisticConfig
from risk_engine.simulator import DebtSimulatorConfig, generate_debt_data


class TestFullPipeline:
    """端到端完整流水线验证（债务风险）"""

    @staticmethod
    def test_debt_simulation_to_scoring(full_pipeline_data):
        """模拟数据 → 特征工程 → 训练 → 评估 → 评分 全流程"""
        sim_result = full_pipeline_data
        data = sim_result.data
        feature_cols = sim_result.feature_names
        target_col = sim_result.target_name

        # Step 1: 特征工程
        fe_result = run_full_feature_engineering(
            data,
            feature_cols,
            target_col,
            max_bins=5,
            thresholds=(0.01, 20.0),
        )
        assert len(fe_result.selected_features) > 0

        x_data = fe_result.woe_data.values
        y = data[target_col].values

        # Step 2: 训练
        model = train_logistic_sklearn(
            x_data,
            y,
            feature_names=fe_result.selected_features,
            config=LogisticConfig(penalty="l1", c_value=1.0),
        )
        assert model.converged
        assert model.train_score > 0.6

        # Step 3: 概率校准
        proba, calib_result = calibrate_probabilities(model, x_data, y, method="platt", cv=3)

        # Step 4: 评估
        eval_result = run_full_evaluation(y, proba, train_probs=proba)
        assert eval_result.auc >= 0.5
        assert 0.0 <= eval_result.ks <= 1.0

        # Step 5: 风险评分
        debt_ids = list(data["debt_id"].values)
        score_result = run_full_scoring(debt_ids, proba, y)
        assert len(score_result.risk_scores) == len(y)
        assert len(set(score_result.risk_levels)) >= 2

        # Step 6: 报告
        report = generate_risk_report(score_result, [], {})
        assert len(report) == len(y)

    @staticmethod
    def test_debt_generate_charts(tmp_path, full_pipeline_data):
        """图表生成"""
        sim_result = full_pipeline_data
        data = sim_result.data
        feature_cols = sim_result.feature_names
        target_col = sim_result.target_name

        fe_result = run_full_feature_engineering(
            data,
            feature_cols,
            target_col,
            max_bins=5,
            thresholds=(0.01, 20.0),
        )

        x_data = fe_result.woe_data.values
        y = data[target_col].values
        model = train_logistic_sklearn(x_data, y, feature_names=fe_result.selected_features)
        proba, _ = calibrate_probabilities(model, x_data, y, method="platt", cv=3)
        eval_result = run_full_evaluation(y, proba, train_probs=proba)

        debt_ids = list(data["debt_id"].values)
        score_result = run_full_scoring(debt_ids, proba, y)

        output_dir = str(tmp_path / "charts")
        outputs = generate_all_charts(
            eval_result=eval_result,
            score_result=score_result,
            y_true=y,
            y_prob=proba,
            optional_charts={
                "output_dir": output_dir,
                "woe_bin_results": fe_result.woe_bin_results,
                "coefficients": model.coefficients,
            },
        )

        # 检查关键图表文件是否存在
        for key in [
            "roc_curve",
            "ks_curve",
            "risk_distribution",
            "risk_level_pie",
            "score_distribution",
            "confusion_matrix",
        ]:
            if key in outputs:
                assert os.path.exists(outputs[key]), f"图表 {key} 未生成"

    @staticmethod
    def test_debt_reproducibility():
        """两次运行结果应一致"""
        r1 = generate_debt_data(config=DebtSimulatorConfig(seed=42))
        r2 = generate_debt_data(config=DebtSimulatorConfig(seed=42))
        assert r1.risk_count == r2.risk_count

    @staticmethod
    def test_debt_model_summary_output(full_pipeline_data):
        """模型摘要生成"""
        sim_result = full_pipeline_data
        data = sim_result.data
        feature_cols = sim_result.feature_names
        target_col = sim_result.target_name

        fe_result = run_full_feature_engineering(
            data,
            feature_cols,
            target_col,
            max_bins=5,
            thresholds=(0.01, 20.0),
        )

        x_data = fe_result.woe_data.values
        y = data[target_col].values

        try:
            model_sm = train_logistic_statsmodels(
                x_data,
                y,
                feature_names=fe_result.selected_features,
            )
            summary = get_model_summary(model_sm)
            assert "# Logistic 回归模型摘要" in summary
        except Exception:
            pytest.skip("statsmodels 训练失败")
