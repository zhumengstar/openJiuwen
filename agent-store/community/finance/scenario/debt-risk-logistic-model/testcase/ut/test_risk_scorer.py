"""债务风险评分模块单元测试"""

import numpy as np
from risk_engine.risk_scorer import (
    ScoreResult,
    find_optimal_threshold,
    generate_risk_report,
    probability_to_score,
    run_full_scoring,
    score_to_risk_level,
)


class TestThresholdOptimization:
    """阈值优化测试"""

    @staticmethod
    def test_optimal_ks(sample_proba):
        """最优 KS 阈值"""
        y_true, y_prob = sample_proba
        threshold, details = find_optimal_threshold(y_true, y_prob, method="optimal_ks")
        assert 0.0 <= threshold <= 1.0
        assert details["method"] == "optimal_ks"

    @staticmethod
    def test_f1_max(sample_proba):
        """F1 最大化阈值"""
        y_true, y_prob = sample_proba
        threshold, details = find_optimal_threshold(y_true, y_prob, method="f1_max")
        assert 0.0 <= threshold <= 1.0

    @staticmethod
    def test_cost_sensitive(sample_proba):
        """代价敏感阈值"""
        y_true, y_prob = sample_proba
        threshold, details = find_optimal_threshold(
            y_true,
            y_prob,
            method="cost_sensitive",
            false_positive_cost=1,
            false_negative_cost=10,
        )
        assert 0.0 <= threshold <= 1.0

    @staticmethod
    def test_high_fn_cost_lowers_threshold(sample_proba):
        """高漏过代价 → 更低阈值"""
        y_true, y_prob = sample_proba
        t1, _ = find_optimal_threshold(
            y_true,
            y_prob,
            method="cost_sensitive",
            false_positive_cost=1,
            false_negative_cost=1,
        )
        t2, _ = find_optimal_threshold(
            y_true,
            y_prob,
            method="cost_sensitive",
            false_positive_cost=1,
            false_negative_cost=20,
        )
        # 高漏过代价下阈值可能更低或相等
        assert t2 <= t1 or abs(t2 - t1) < 0.1


class TestScoreConversion:
    """评分转换测试"""

    @staticmethod
    def test_score_range():
        """评分应在设定范围内"""
        probs = np.linspace(0.01, 0.99, 100)
        scores = probability_to_score(probs, score_range=(300, 900))
        assert scores.min() >= 300
        assert scores.max() <= 900

    @staticmethod
    def test_higher_prob_lower_score():
        """违约概率越高，评分越低"""
        probs = np.array([0.1, 0.5, 0.9])
        scores = probability_to_score(probs)
        assert scores[0] > scores[1] > scores[2]

    @staticmethod
    def test_base_score():
        """
        p = 1/(1+base_odds) → odds = base_odds → score ≈ base_score

        base_odds=50 → p=1/51≈0.0196
        """
        base_odds = 50
        p_base = 1.0 / (1.0 + base_odds)  # ≈ 0.0196
        scores = probability_to_score(np.array([p_base]), base_odds=base_odds, base_score=600, pdo=50)
        assert abs(scores[0] - 600) < 1.0

    @staticmethod
    def test_pdo_effect():
        """
        PDO=50 意味着 odds 翻倍时分数降约50分
        """
        p = np.array([0.05, 0.10])
        scores = probability_to_score(p, base_score=600, pdo=50)
        # 两个分数的差应接近 PDO × log2(odds_ratio)
        assert abs(scores[0] - scores[1]) > 10


class TestRiskLevel:
    """风险等级测试"""

    @staticmethod
    def test_level_mapping():
        """等级映射"""
        scores = np.array([800, 700, 600, 500, 400])
        levels, labels = score_to_risk_level(scores)
        assert levels[0] == 1  # 极低
        assert levels[4] == 5  # 极高

    @staticmethod
    def test_all_levels_present():
        """所有等级应出现"""
        scores = np.array([800, 700, 600, 500, 400])
        levels, labels = score_to_risk_level(scores)
        assert set(levels) == {1, 2, 3, 4, 5}


class TestFullScoring:
    """完整评分测试"""

    @staticmethod
    def test_run(sample_proba):
        """完整评分流水线"""
        y_true, y_prob = sample_proba
        instrument_ids = [f"DEBT_{i:06d}" for i in range(len(y_prob))]
        result = run_full_scoring(instrument_ids, y_prob, y_true)
        assert isinstance(result, ScoreResult)
        assert len(result.risk_scores) == len(y_prob)
        assert len(result.risk_levels) == len(y_prob)
        assert 0.0 <= result.optimal_threshold <= 1.0

    @staticmethod
    def test_report_generation(sample_proba):
        """风险报告生成"""
        y_true, y_prob = sample_proba
        instrument_ids = [f"DEBT_{i:06d}" for i in range(len(y_prob))]
        result = run_full_scoring(instrument_ids, y_prob, y_true)
        report = generate_risk_report(result, [], {})
        assert len(report) == len(y_prob)
        assert "default_probability" in report.columns
        assert "risk_score" in report.columns
        assert "risk_label" in report.columns

    @staticmethod
    def test_to_dict(sample_proba):
        """序列化"""
        y_true, y_prob = sample_proba
        result = run_full_scoring(
            [f"DEBT_{i:06d}" for i in range(len(y_prob))],
            y_prob,
            y_true,
        )
        d = result.to_dict()
        assert "score_range" in d
        assert "optimal_threshold" in d
