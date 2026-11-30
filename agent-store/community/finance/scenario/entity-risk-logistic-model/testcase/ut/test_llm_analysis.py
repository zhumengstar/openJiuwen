"""大模型智能分析模块单元测试"""

import os

from risk_engine.llm_analysis import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    call_llm_analysis,
    generate_analysis_suggestions,
)


def _sample_metrics():
    """构造一份典型评估指标，覆盖提示词所需全部字段。"""
    return {
        "n_total": 5000,
        "n_risk": 750,
        "risk_pct": 15.0,
        "auc": 0.86,
        "ks": 0.42,
        "gini": 0.72,
        "precision": 0.61,
        "recall": 0.55,
        "f1": 0.58,
        "accuracy": 0.87,
        "psi": 0.03,
        "psi_desc": "稳定",
        "tn": 4100,
        "fp": 150,
        "fn": 340,
        "tp": 410,
        "optimal_threshold": 0.32,
        "score_mean": 612.0,
        "score_min": 520.0,
        "score_max": 690.0,
        "base_score": 600.0,
        "pdo": 20.0,
        "level_counts": {
            "极低风险": 1000,
            "低风险": 1500,
            "中风险": 1300,
            "高风险": 800,
            "极高风险": 400,
        },
        "high_risk_count": 1200,
        "high_risk_pct": 24.0,
        "top_features": [
            {"name": "asset_liability_ratio", "importance": 0.28, "coef": 1.5, "direction": "正向"},
        ],
        "iv_top": [{"name": "negative_announcements", "iv": 0.42}],
        "n_significant": 7,
        "n_features": 8,
        "n_iv_drop": 2,
        "n_vif_drop": 1,
        "calibration": {
            "brier_before": 0.12,
            "brier_after": 0.09,
            "ece_before": 0.08,
            "ece_after": 0.05,
        },
    }


class TestPromptBuilding:
    """提示词构造测试"""

    @staticmethod
    def test_prompt_contains_metrics():
        prompt = build_analysis_prompt(_sample_metrics())
        assert "0.86" in prompt
        assert "asset_liability_ratio" in prompt
        assert "## 四、模型优化与落地建议" in prompt

    @staticmethod
    def test_prompt_handles_empty_metrics():
        prompt = build_analysis_prompt({})
        assert "## 一、模型表现总评" in prompt
        assert "## 四、模型优化与落地建议" in prompt


class TestFallbackSuggestions:
    """规则建议降级测试"""

    @staticmethod
    def test_fallback_returns_markdown():
        text = build_fallback_suggestions(_sample_metrics())
        assert "## 一、模型表现总评" in text
        assert "## 四、模型优化与落地建议" in text


class TestCallLLM:
    """LLM 调用测试"""

    @staticmethod
    def test_unconfigured_returns_none():
        cfg = LLMAnalysisConfig(api_key="", model="test-model")
        assert call_llm_analysis("hi", cfg) is None

    @staticmethod
    def test_disabled_returns_none():
        cfg = LLMAnalysisConfig(api_key=os.environ.get("TEST_LLM_API_KEY", ""), model="test-model", enabled=False)
        assert call_llm_analysis("hi", cfg) is None


class TestGenerateSuggestions:
    """智能分析建议聚合测试"""

    @staticmethod
    def test_fallback_when_no_key():
        cfg = LLMAnalysisConfig(api_key="", model="test-model")
        result = generate_analysis_suggestions(_sample_metrics(), config=cfg)
        assert result["source"] == "fallback"
        assert result["model"] is None
        assert result["analysis"]

    @staticmethod
    def test_llm_when_mocked(monkeypatch):
        import risk_engine.llm_analysis as la

        monkeypatch.setattr(la, "call_llm_analysis", lambda prompt, cfg: "## 大模型分析\n\n已生成。")
        cfg = LLMAnalysisConfig(api_key=os.environ.get("TEST_LLM_API_KEY", ""), model="test-model")
        result = generate_analysis_suggestions(_sample_metrics(), config=cfg)
        assert result["source"] == "llm"
        assert result["model"] == "test-model"
        assert result["analysis"] == "## 大模型分析\n\n已生成。"
