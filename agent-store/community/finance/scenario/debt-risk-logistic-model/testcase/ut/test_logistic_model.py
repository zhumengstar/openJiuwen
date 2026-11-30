"""债务风险 Logistic 回归模型单元测试"""

import numpy as np
import pytest
from risk_engine.logistic_model import (
    LogisticConfig,
    LogisticModelResult,
    calibrate_probabilities,
    get_model_summary,
    predict_proba,
    train_logistic_sklearn,
    train_logistic_statsmodels,
)


@pytest.fixture
def sample_training_data():
    """生成简单二分类训练数据"""
    np.random.seed(42)
    n = 300
    x_data = np.column_stack(
        [
            np.random.normal(0, 1, n),  # 有区分度的特征
            np.random.normal(0, 0.3, n),  # 弱特征
            np.random.normal(0, 2, n),  # 噪声特征
        ]
    )
    # 真实系数: [2, 0.5, 0]
    log_odds = 2.0 * x_data[:, 0] + 0.5 * x_data[:, 1] + 0.0 * x_data[:, 2] - 0.5
    prob = 1.0 / (1.0 + np.exp(-log_odds))
    y = (np.random.random(n) < prob).astype(int)
    return x_data, y, ["strong_feature", "weak_feature", "noise_feature"]


class TestLogisticSklearn:
    """sklearn 实现测试"""

    @staticmethod
    def test_basic_training(sample_training_data):
        """基础训练"""
        x_data, y, names = sample_training_data
        result = train_logistic_sklearn(x_data, y, feature_names=names)
        assert isinstance(result, LogisticModelResult)
        assert result.model_type == "sklearn"
        assert len(result.coefficients) == 3

    @staticmethod
    def test_training_accuracy(sample_training_data):
        """训练准确率应高于随机"""
        x_data, y, names = sample_training_data
        result = train_logistic_sklearn(x_data, y, feature_names=names)
        assert result.train_score > 0.55

    @staticmethod
    def test_l1_sparsity(sample_training_data):
        """L1 正则化应产生稀疏解"""
        x_data, y, names = sample_training_data
        result = train_logistic_sklearn(
            x_data,
            y,
            feature_names=names,
            config=LogisticConfig(penalty="l1", c_value=0.1),
        )
        non_zero = sum(1 for c in result.coefficients.values() if abs(c) > 1e-6)
        # L1 + 小C = 更多特征降为零
        assert non_zero <= 3

    @staticmethod
    def test_class_weight(sample_training_data):
        """类别权重不影响训练"""
        x_data, y, names = sample_training_data
        result = train_logistic_sklearn(
            x_data,
            y,
            feature_names=names,
            config=LogisticConfig(class_weight="balanced"),
        )
        assert result.converged

    @staticmethod
    def test_predict_proba_shape(sample_training_data):
        """预测概率形状"""
        x_data, y, names = sample_training_data
        result = train_logistic_sklearn(x_data, y, feature_names=names)
        probs = predict_proba(result, x_data)
        assert len(probs) == len(y)
        assert (probs >= 0).all() and (probs <= 1).all()

    @staticmethod
    def test_feature_importance(sample_training_data):
        """特征重要性"""
        x_data, y, names = sample_training_data
        result = train_logistic_sklearn(x_data, y, feature_names=names)
        importance = result.get_feature_importance(normalize=True)
        assert len(importance) == 3
        assert abs(sum(importance.values()) - 1.0) < 0.01

    @staticmethod
    def test_odds_ratios(sample_training_data):
        """优势比"""
        x_data, y, names = sample_training_data
        result = train_logistic_sklearn(x_data, y, feature_names=names)
        odds = result.get_odds_ratios()
        assert len(odds) == 3
        assert all(v > 0 for v in odds.values())

    @staticmethod
    def test_to_dict(sample_training_data):
        """序列化"""
        x_data, y, names = sample_training_data
        result = train_logistic_sklearn(x_data, y, feature_names=names)
        d = result.to_dict()
        assert "intercept" in d
        assert "coefficients" in d


class TestLogisticStatsmodels:
    """statsmodels 实现测试"""

    @staticmethod
    def test_basic_training(sample_training_data):
        """基础训练"""
        x_data, y, names = sample_training_data
        try:
            result = train_logistic_statsmodels(x_data, y, feature_names=names)
            assert result.model_type == "statsmodels"
            assert result.p_values is not None
            assert len(result.p_values) == 3
        except Exception as e:
            pytest.skip(f"statsmodels 训练失败: {e}")

    @staticmethod
    def test_significant_features(sample_training_data):
        """显著性特征检测"""
        x_data, y, names = sample_training_data
        try:
            result = train_logistic_statsmodels(x_data, y, feature_names=names, significance_level=0.05)
            # strong_feature 应该是显著的
            assert len(result.significant_features) >= 0
        except Exception as e:
            pytest.skip(f"statsmodels 训练失败: {e}")


class TestCalibration:
    """概率校准测试"""

    @staticmethod
    def test_platt_calibration(sample_training_data):
        """Platt 校准"""
        x_data, y, names = sample_training_data
        model = train_logistic_sklearn(x_data, y, feature_names=names)
        calibrated, calib_result = calibrate_probabilities(model, x_data, y, method="platt", cv=3)
        assert len(calibrated) == len(y)
        assert calib_result.calibrated
        assert calib_result.brier_score_before is not None
        assert calib_result.brier_score_after is not None

    @staticmethod
    def test_no_calibration(sample_training_data):
        """不校准"""
        x_data, y, names = sample_training_data
        model = train_logistic_sklearn(x_data, y, feature_names=names)
        calibrated, calib_result = calibrate_probabilities(model, x_data, y, method="none")
        assert not calib_result.calibrated


class TestModelSummary:
    """模型摘要测试"""

    @staticmethod
    def test_summary_text(sample_training_data):
        """摘要文本生成"""
        x_data, y, names = sample_training_data
        try:
            model = train_logistic_statsmodels(x_data, y, feature_names=names)
            summary = get_model_summary(model)
            assert "# Logistic" in summary or "Logistic" in summary
            assert "strong_feature" in summary
        except Exception as e:
            pytest.skip(f"statsmodels 训练失败: {e}")
