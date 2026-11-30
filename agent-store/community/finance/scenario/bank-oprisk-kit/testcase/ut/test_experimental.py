"""实验扩展模块（Logistic 回归 / 异常检测）测试"""

import numpy as np
import pytest
from oprisk_engine import (
    detect_anomalies,
    logistic_regression,
    score_severity_probability,
    sigmoid,
)


class TestSigmoid:
    """sigmoid 函数测试"""

    @staticmethod
    def test_sigmoid_center_and_monotonic():
        assert sigmoid(np.array([0.0]))[0] == pytest.approx(0.5)
        assert sigmoid(np.array([10.0]))[0] > 0.99
        assert sigmoid(np.array([-10.0]))[0] < 0.01


class TestLogisticRegression:
    """Logistic 回归测试"""

    @staticmethod
    def test_separable_data_high_accuracy():
        # 完全线性可分的数据：x>0 → y=1，x<0 → y=0
        x = np.linspace(-5, 5, 200)
        features_matrix = x.reshape(-1, 1)
        y = (x > 0).astype(int)
        model = logistic_regression(features_matrix, y, learning_rate=0.5, n_iterations=3000)
        assert model.accuracy > 0.95

    @staticmethod
    def test_score_severity_probability(sim_data):
        result = score_severity_probability(sim_data.loss_events, n_iterations=500)
        assert 0.0 <= result["accuracy"] <= 1.0
        assert result["n_features"] == 15  # 8 条线 + 7 事件类型
        assert len(result["top_features"]) > 0


class TestAnomalyDetection:
    """异常检测测试"""

    @staticmethod
    def test_iqr_detects_outlier():
        values = np.array([1.0, 2.0, 3.0, 4.0, 5.0, 100.0])
        result = detect_anomalies(values, method="iqr")
        assert result.n_anomalies >= 1
        assert 5 in result.indices  # 100.0 的索引

    @staticmethod
    def test_zscore_detects_outlier():
        values = np.array([10.0] * 50 + [1000.0])
        result = detect_anomalies(values, method="zscore")
        assert 50 in result.indices
        assert result.n_anomalies == 1
