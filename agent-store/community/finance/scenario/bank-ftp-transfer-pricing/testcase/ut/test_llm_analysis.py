"""大模型智能分析模块单元测试"""

import os

from ftp_engine.llm_analysis import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    call_llm_analysis,
    generate_analysis_suggestions,
)


def _sample_metrics():
    """构造一份典型 FTP 分析指标，覆盖提示词所需全部字段。"""
    return {
        "n_customers": 200,
        "n_deposits": 300,
        "n_loans": 250,
        "deposit_principal": 120_000_000.0,
        "loan_principal": 100_000_000.0,
        "deposit_avg_ftp_rate": 0.022,
        "deposit_avg_contract_rate": 0.015,
        "deposit_avg_margin": 0.007,
        "loan_avg_ftp_rate": 0.038,
        "loan_avg_contract_rate": 0.052,
        "loan_avg_margin": 0.014,
        "amortizing_count": 60,
        "method_diff_bps": -8.5,
        "capital_ratio": 0.10,
        "capital_cost_rate": 0.10,
        "n_high_value": 120,
        "n_loss": 35,
        "total_net_income": 2_500_000.0,
        "total_eva": 1_600_000.0,
        "concentration": 0.62,
        "scenarios": {
            "up": {"bps": 50.0, "transition_count": 12, "profit_to_loss": 9, "loss_to_profit": 3},
            "down": {"bps": -50.0, "transition_count": 8, "profit_to_loss": 2, "loss_to_profit": 6},
        },
        "batch": {
            "n_scenarios": 12,
            "rate_bps_min": -50,
            "rate_bps_max": 50,
            "risk_delta_min": -1,
            "risk_delta_max": 1,
            "worst_name": "升息50bps×风险上迁1级",
            "worst_eva_change": -1_800_000.0,
            "best_name": "降息50bps×风险下迁1级",
            "best_eva_change": 1_200_000.0,
        },
    }


class TestPromptBuilding:
    """提示词构造测试"""

    @staticmethod
    def test_prompt_contains_metrics():
        prompt = build_analysis_prompt(_sample_metrics())
        assert "200 个客户" in prompt
        assert "现金流拆分法相对期限匹配法" in prompt
        assert "## 四、定价与盈利优化建议" in prompt

    @staticmethod
    def test_prompt_handles_empty_metrics():
        prompt = build_analysis_prompt({})
        assert "## 一、FTP 定价总评" in prompt
        assert "## 四、定价与盈利优化建议" in prompt


class TestFallbackSuggestions:
    """规则建议降级测试"""

    @staticmethod
    def test_fallback_returns_markdown():
        text = build_fallback_suggestions(_sample_metrics())
        assert "## 一、FTP 定价总评" in text
        assert "## 四、定价与盈利优化建议" in text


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
        import ftp_engine.llm_analysis as la

        monkeypatch.setattr(la, "call_llm_analysis", lambda prompt, cfg: "## 大模型分析\n\n已生成。")
        cfg = LLMAnalysisConfig(api_key=os.environ.get("TEST_LLM_API_KEY", ""), model="test-model")
        result = generate_analysis_suggestions(_sample_metrics(), config=cfg)
        assert result["source"] == "llm"
        assert result["model"] == "test-model"
        assert result["analysis"] == "## 大模型分析\n\n已生成。"
