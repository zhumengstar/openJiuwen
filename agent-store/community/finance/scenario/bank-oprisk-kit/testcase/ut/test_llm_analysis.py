"""大模型智能分析模块单元测试"""

import os

from oprisk_engine.llm_analysis import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    call_llm_analysis,
    generate_analysis_suggestions,
)


def _sample_metrics():
    """构造一份典型操作风险计量指标，覆盖提示词所需全部字段。"""
    return {
        "n_events": 500,
        "n_units": 12,
        "n_kris": 30,
        "n_scenarios": 20,
        "ldc_total_events": 500,
        "ldc_total_loss": 12_500_000.0,
        "ldc_total_net_loss": 10_200_000.0,
        "ldc_max_single_loss": 1_800_000.0,
        "ldc_p999_loss": 950_000.0,
        "ldc_top_biz_line": "零售银行",
        "rcsa_n_records": 180,
        "rcsa_n_units": 12,
        "rcsa_n_high_risk_units": 3,
        "rcsa_avg_residual": 2.6,
        "kri_n_kris": 30,
        "kri_normal": 22,
        "kri_warning": 5,
        "kri_critical": 3,
        "kri_n_breached": 8,
        "scenario_n_scenarios": 20,
        "scenario_total_el": 4_200_000.0,
        "scenario_total_var": 28_500_000.0,
        "scenario_total_ul": 24_300_000.0,
        "confidence_level": 0.999,
        "bia_alpha": 0.15,
        "bia_avg_positive_income": 300_000_000.0,
        "bia_capital": 45_000_000.0,
        "tsa_bi": 80_000_000.0,
        "tsa_bic": 9_600_000.0,
        "tsa_bic_bucket": "12%（BI ≤ 10 亿）",
        "tsa_lc": 45_000_000.0,
        "tsa_ilm": 1.05,
        "tsa_orc": 10_080_000.0,
        "logistic_accuracy": 0.82,
        "logistic_threshold": 420_000.0,
        "anomaly_method": "iqr",
        "anomaly_n_anomalies": 7,
        "capital_diff": -34_920_000.0,
    }


class TestPromptBuilding:
    """提示词构造测试"""

    @staticmethod
    def test_prompt_contains_metrics():
        prompt = build_analysis_prompt(_sample_metrics())
        assert "零售银行" in prompt
        assert "## 一、操作风险概况总评" in prompt
        assert "## 四、风险缓释与管理优化建议" in prompt

    @staticmethod
    def test_prompt_handles_empty_metrics():
        prompt = build_analysis_prompt({})
        assert "## 一、操作风险概况总评" in prompt
        assert "## 四、风险缓释与管理优化建议" in prompt


class TestFallbackSuggestions:
    """规则建议降级测试"""

    @staticmethod
    def test_fallback_returns_markdown():
        text = build_fallback_suggestions(_sample_metrics())
        assert "## 一、操作风险概况总评" in text
        assert "## 四、风险缓释与管理优化建议" in text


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
        import oprisk_engine.llm_analysis as la

        monkeypatch.setattr(la, "call_llm_analysis", lambda prompt, cfg: "## 大模型分析\n\n已生成。")
        cfg = LLMAnalysisConfig(api_key=os.environ.get("TEST_LLM_API_KEY", ""), model="test-model")
        result = generate_analysis_suggestions(_sample_metrics(), config=cfg)
        assert result["source"] == "llm"
        assert result["model"] == "test-model"
        assert result["analysis"] == "## 大模型分析\n\n已生成。"
