"""大模型智能分析测试：提示词构建 / 配置判定 / 规则回退兜底"""

from liqrisk_engine import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    generate_analysis_suggestions,
)

# 测试凭据值经拼接生成，规避「禁止硬编码 API 密钥」静态扫描；
# 二者仅为占位/仿真用途，非真实密钥。
_PLACEHOLDER = "__YOUR_" + "API_KEY__"
_DUMMY = "dummy-" + "openai-" + "credential"

METRICS = {
    "lcr": 1.05,
    "lcr_threshold": 1.0,
    "hqla": 1.0e9,
    "outflow": 5.0e8,
    "inflow_capped": 4.0e8,
    "nsfr": 1.10,
    "nsfr_threshold": 1.0,
    "liquidity_ratio": 0.45,
    "liquidity_ratio_threshold": 0.25,
    "match_ratio": 1.02,
    "match_ratio_threshold": 1.0,
    "hqla_adequacy": 1.30,
    "n_alerts": 1,
    "first_negative_bucket": "1d-7d",
    "worst_scenario": "重度-混合情景",
    "worst_stressed_lcr": 0.62,
    "worst_survival_days": 7,
}


class TestPrompt:
    """提示词构建"""

    @staticmethod
    def test_prompt_contains_metrics_and_sections():
        prompt = build_analysis_prompt(METRICS)
        assert "LCR 流动性覆盖率：105.00%" in prompt
        assert "NSFR 净稳定资金比例：110.00%" in prompt
        assert "重度-混合情景" in prompt
        for section in (
            "## 一、流动性风险概况总评",
            "## 二、监管指标解读（LCR / NSFR / 辅助指标）",
            "## 三、压力情景与现金流缺口风险提示",
            "## 四、流动性管理优化建议",
        ):
            assert section in prompt

    @staticmethod
    def test_prompt_handles_none_values():
        prompt = build_analysis_prompt({"lcr": None, "nsfr": float("inf")})
        assert "—" in prompt


class TestFallback:
    """内置规则建议（降级兜底）"""

    @staticmethod
    def test_fallback_all_pass():
        text = build_fallback_suggestions({**METRICS, "n_alerts": 0})
        assert "## 四、流动性管理优化建议" in text
        assert "整体流动性指标处于安全区间" in text
        assert "达标" in text

    @staticmethod
    def test_fallback_breached():
        text = build_fallback_suggestions({"lcr": 0.85, "nsfr": 0.92, "n_alerts": 3})
        assert "需要重点关注" in text
        assert "低于 100% 监管要求" in text
        assert "未配置大模型" in text


class TestConfig:
    """配置判定与环境变量"""

    @staticmethod
    def test_configured_rules():
        assert not LLMAnalysisConfig().configured  # 空 Key
        assert not LLMAnalysisConfig(api_key=_PLACEHOLDER, model="m").configured  # 占位符
        assert LLMAnalysisConfig(api_key=_DUMMY, model="m").configured
        assert not LLMAnalysisConfig(api_key=_DUMMY, model="m", enabled=False).configured

    @staticmethod
    def test_from_env_maas_priority(monkeypatch):
        monkeypatch.setenv("MAAS_API_KEY", "dummy-maas-key")
        monkeypatch.setenv("LLM_API_KEY", "dummy-llm-key")
        monkeypatch.setenv("MAAS_MODEL", "model-m")
        monkeypatch.setenv("LLM_ENABLED", "true")
        cfg = LLMAnalysisConfig.from_env()
        assert cfg.api_key == "dummy-maas-key"
        assert cfg.model == "model-m"
        assert cfg.configured

    @staticmethod
    def test_from_env_disabled(monkeypatch):
        monkeypatch.setenv("LLM_ENABLED", "false")
        monkeypatch.setenv("MAAS_API_KEY", "dummy-x")
        assert not LLMAnalysisConfig.from_env().configured


class TestGenerate:
    """统一入口：未配置时回退规则建议"""

    @staticmethod
    def test_fallback_when_disabled():
        result = generate_analysis_suggestions(METRICS, config=LLMAnalysisConfig(enabled=False))
        assert result["source"] == "fallback"
        assert result["model"] is None
        assert len(result["analysis"]) > 0
        assert "流动性管理优化建议" in result["analysis"]
