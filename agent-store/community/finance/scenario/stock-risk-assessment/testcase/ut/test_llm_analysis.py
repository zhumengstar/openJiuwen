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
    """构造一份典型组合评估指标，覆盖提示词所需全部字段。"""
    return {
        "data_source": "synthetic",
        "n_stocks": 5,
        "alpha": 0.024,
        "beta": 1.08,
        "r_squared": 0.62,
        "alpha_significant": True,
        "beta_significant": True,
        "n_observations": 200,
        "regression_method": "Newey-West HAC",
        "total_volatility": 0.21,
        "systematic_volatility": 0.15,
        "systematic_ratio": 0.71,
        "idiosyncratic_volatility": 0.15,
        "idiosyncratic_ratio": 0.29,
        "market_volatility": 0.14,
        "total_score": 78,
        "rating": "合格组合",
        "rating_description": "整体风险收益匹配，小幅优化即可进一步提升",
        "alpha_score": 40.0,
        "beta_score": 30.0,
        "risk_stability_score": 8.0,
        "diagnosis": "组合整体评分正常，但 1 只个股存在风险信号。",
        "scenarios": [
            {
                "title": "组合层面：个股集中度风险突出",
                "score_impact": "中等",
                "description": "非系统性风险占比 29%，组合过度依赖少数个股。",
            },
        ],
        "warnings": ["组合 Beta 偏离 1.0 较远，请确认是否符合风险定位"],
        "concentration_hhi": 0.18,
        "max_single_weight": 0.30,
        "rolling": {
            "beta_mean": 1.05,
            "beta_latest": 1.08,
            "beta_trend": "上升",
            "beta_stability": "稳定",
            "alpha_mean": 0.02,
            "r_squared_mean": 0.60,
        },
        "stocks": [
            {
                "symbol": "SYMB_A",
                "name": "示例半导体A",
                "weight": 0.30,
                "alpha": 0.01,
                "beta": 1.35,
                "r_squared": 0.55,
                "idio_vol": 0.42,
                "total_vol": 0.50,
                "risk_contribution_pct": 38.0,
                "alpha_level": "一般",
                "beta_level": "偏高",
                "issues": ["Beta 偏高，放大市场波动"],
                "flag": "warn",
            },
            {
                "symbol": "SYMB_B",
                "name": "示例设备制造B",
                "weight": 0.20,
                "alpha": 0.05,
                "beta": 1.10,
                "r_squared": 0.60,
                "idio_vol": 0.28,
                "total_vol": 0.35,
                "risk_contribution_pct": 22.0,
                "alpha_level": "优秀",
                "beta_level": "适中",
                "issues": [],
                "flag": "normal",
            },
        ],
    }


class TestPromptBuilding:
    """提示词构造测试"""

    @staticmethod
    def test_prompt_contains_metrics():
        prompt = build_analysis_prompt(_sample_metrics())
        assert "1.08" in prompt
        assert "示例半导体A" in prompt
        assert "## 四、组合优化与风险管理建议" in prompt

    @staticmethod
    def test_prompt_handles_empty_metrics():
        prompt = build_analysis_prompt({})
        assert "## 一、组合表现总评" in prompt
        assert "## 四、组合优化与风险管理建议" in prompt


class TestFallbackSuggestions:
    """规则建议降级测试"""

    @staticmethod
    def test_fallback_returns_markdown():
        text = build_fallback_suggestions(_sample_metrics())
        assert "## 一、组合表现总评" in text
        assert "## 四、组合优化与风险管理建议" in text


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
