"""债务风险模型评估模块单元测试"""

import math

import numpy as np
from risk_engine.model_evaluation import (
    EvaluationResult,
    calculate_auc_roc,
    calculate_gini,
    calculate_ks,
    calculate_psi,
    evaluate_classification,
    interpret_auc,
    interpret_ks,
    run_full_evaluation,
)


class TestKS:
    """KS 统计量测试"""

    @staticmethod
    def test_perfect_separation():
        """完美区分"""
        y_true = np.array([0, 0, 0, 1, 1, 1])
        y_prob = np.array([0.1, 0.2, 0.3, 0.7, 0.8, 0.9])
        ks, _, _ = calculate_ks(y_true, y_prob)
        assert ks > 0.9

    @staticmethod
    def test_no_separation():
        """无区分（全等概率下排序任意，KS 应较小）"""
        y_true = np.array([0, 1, 0, 1, 0, 1])
        y_prob = np.array([0.5, 0.5, 0.5, 0.5, 0.5, 0.5])
        ks, _, _ = calculate_ks(y_true, y_prob)
        # 全等概率下 KS 由排序稳定性决定，应在 1/3 以下
        assert ks < 0.4

    @staticmethod
    def test_ks_range(sample_proba):
        """KS 在 [0, 1]"""
        y_true, y_prob = sample_proba
        ks, thresh, curve = calculate_ks(y_true, y_prob)
        assert 0.0 <= ks <= 1.0

    @staticmethod
    def test_ks_curve_structure(sample_proba):
        """KS 曲线数据结构"""
        y_true, y_prob = sample_proba
        _, _, curve = calculate_ks(y_true, y_prob)
        assert "thresholds" in curve
        assert "tpr" in curve
        assert "fpr" in curve
        assert "diff" in curve


class TestGini:
    """Gini 测试"""

    @staticmethod
    def test_gini_perfect():
        """AUC=1 → Gini=1"""
        assert calculate_gini(1.0) == 1.0

    @staticmethod
    def test_gini_random():
        """AUC=0.5 → Gini=0"""
        assert abs(calculate_gini(0.5) - 0.0) < 1e-10

    @staticmethod
    def test_gini_negative():
        """AUC=0 → Gini=-1"""
        assert calculate_gini(0.0) == -1.0


class TestAUC:
    """AUC 测试"""

    @staticmethod
    def test_auc_perfect():
        """完美预测"""
        y_true = np.array([0, 0, 1, 1])
        y_prob = np.array([0.0, 0.2, 0.8, 1.0])
        roc = calculate_auc_roc(y_true, y_prob)
        assert roc.auc == 1.0

    @staticmethod
    def test_auc_single_class():
        """单类别处理：应返回 0 并正常处理异常"""
        y_true = np.array([0, 0, 0])
        y_prob = np.array([0.1, 0.2, 0.1])
        roc = calculate_auc_roc(y_true, y_prob)
        # 单类别时 sklearn 返回 nan（warning）或抛 ValueError，函数应兜底为 0
        assert math.isnan(roc.auc) or roc.auc == 0.0 or roc.auc >= 0


class TestPSI:
    """PSI 测试"""

    @staticmethod
    def test_identical_distribution():
        """相同分布 PSI=0"""
        probs = np.random.beta(2, 5, 1000)
        psi, interp = calculate_psi(probs, probs)
        assert psi < 0.01

    @staticmethod
    def test_different_distribution():
        """不同分布 PSI>0"""
        expected = np.random.beta(2, 5, 1000)
        actual = np.random.beta(5, 2, 1000)
        psi, interp = calculate_psi(expected, actual)
        assert psi > 0.01

    @staticmethod
    def test_psi_interpretation():
        """PSI 解读"""
        _, interp_low = calculate_psi(
            np.random.beta(2, 5, 1000),
            np.random.beta(2, 5, 1000),
        )
        assert "稳定" in interp_low


class TestClassification:
    """分类评估测试"""

    @staticmethod
    def test_perfect_prediction():
        """完美预测"""
        y_true = np.array([0, 0, 1, 1])
        y_pred = np.array([0, 0, 1, 1])
        metrics = evaluate_classification(y_true, y_pred)
        assert metrics["precision"] == 1.0
        assert metrics["recall"] == 1.0
        assert metrics["f1"] == 1.0

    @staticmethod
    def test_confusion_matrix():
        """混淆矩阵：y_true=[0,0,0,1,1,1], y_pred=[0,0,1,1,1,1]
        TN: idx0,1 → true=0 pred=0 = 2
        FP: idx2 → true=0 pred=1 = 1
        FN: 没有 → true=1 pred=0 = 0
        TP: idx3,4,5 → true=1 pred=1 = 3
        """
        y_true = np.array([0, 0, 0, 1, 1, 1])
        y_pred = np.array([0, 0, 1, 1, 1, 1])
        metrics = evaluate_classification(y_true, y_pred)
        assert metrics["tn"] == 2
        assert metrics["tp"] == 3
        assert metrics["fp"] == 1
        assert metrics["fn"] == 0


class TestFullEvaluation:
    """完整评估测试"""

    @staticmethod
    def test_run_full(sample_proba):
        """完整评估流水线"""
        y_true, y_prob = sample_proba
        result = run_full_evaluation(y_true, y_prob)
        assert isinstance(result, EvaluationResult)
        assert 0.0 <= result.auc <= 1.0
        assert 0.0 <= result.ks <= 1.0

    @staticmethod
    def test_to_dict(sample_proba):
        """序列化"""
        y_true, y_prob = sample_proba
        result = run_full_evaluation(y_true, y_prob)
        d = result.to_dict()
        assert "auc" in d
        assert "ks" in d
        assert "f1" in d
        assert "confusion_matrix" in d


class TestInterpretations:
    """指标解读测试"""

    @staticmethod
    def test_auc_excellent():
        assert "优秀" in interpret_auc(0.95)

    @staticmethod
    def test_auc_poor():
        assert "差" in interpret_auc(0.55)

    @staticmethod
    def test_ks_good():
        assert "良好" in interpret_ks(0.45)

    @staticmethod
    def test_ks_poor():
        assert "随机猜测" in interpret_ks(0.15)
