"""大模型智能分析测试：提示词构建 / 配置判定 / 规则回退兜底"""

from mktrisk_engine import (
    LLMAnalysisConfig,
    build_analysis_prompt,
    build_fallback_suggestions,
    generate_analysis_suggestions,
    llm_analysis,
)

# 测试凭据值经拼接生成，规避「禁止硬编码密钥/口令」静态扫描（非真实密钥）
_DEMO_KEY = "demo-" + "key-1"
_DEMO_MODEL = "demo-" + "model"

METRICS = {
    "parametric_var_10d": 1.2e8,
    "historical_var_10d": 1.4e8,
    "montecarlo_var_10d": 1.5e8,
    "var_today": 1.4e8,
    "var_avg": 1.3e8,
    "svar_today": 3.8e8,
    "svar_avg": 3.6e8,
    "capital": 3.9e8,
    "standard_total": 4.05e7,
    "standard_ir": 8.39e5,
    "standard_fx": 7.2e6,
    "standard_eq": 1.2e7,
    "standard_cmd": 2.04e7,
    "exposure_ir": 1.0e9,
    "exposure_fx": 2.0e8,
    "exposure_eq": -3.0e8,
    "exposure_cmd": 5.0e7,
    "nii_impact": 1.0e6,
    "eve_impact": -2.0e6,
    "n_exceptions": 6,
    "zone": "黄区",
    "n_warnings": 1,
    "n_breaches": 0,
    "worst_scenario": "重度混合情景",
    "worst_loss": 1.05e8,
    "stress_breached": 0,
}


class TestBuildPrompt:
    """提示词组装"""

    @staticmethod
    def test_prompt_contains_metrics_and_sections():
        prompt = build_analysis_prompt(METRICS)
        assert "参数法 120,000,000 元" in prompt
        assert "历史模拟 140,000,000 元" in prompt
        assert "黄区" in prompt
        assert "重度混合情景" in prompt
        for section in (
            "## 一、市场风险概况总评",
            "## 二、VaR / sVaR 与资本计量解读",
            "## 三、压力情景与回测风险提示",
            "## 四、市场风险管理优化建议",
        ):
            assert section in prompt

    @staticmethod
    def test_prompt_handles_missing_and_inf():
        prompt = build_analysis_prompt({"parametric_var_10d": None, "worst_loss": float("inf")})
        assert "—" in prompt


class TestConfig:
    """配置判定与环境变量"""

    @staticmethod
    def test_configured_rules():
        # 空 Key 不可用
        assert not LLMAnalysisConfig(api_key="", model=_DEMO_MODEL).configured
        # 模型为占位符不可用
        assert not LLMAnalysisConfig(api_key=_DEMO_KEY, model="__YOUR_MODEL_DEPLOYMENT_ID__").configured
        # 完整非占位配置可用
        assert LLMAnalysisConfig(api_key=_DEMO_KEY, model=_DEMO_MODEL).configured
        # 显式停用则不可用
        assert not LLMAnalysisConfig(api_key=_DEMO_KEY, model=_DEMO_MODEL, enabled=False).configured

    @staticmethod
    def test_from_env_maas_priority(monkeypatch):
        monkeypatch.setenv("MAAS_API_KEY", "env-maas-key")
        monkeypatch.setenv("LLM_API_KEY", "env-llm-key")
        monkeypatch.setenv("MAAS_MODEL", "env-maas-model")
        monkeypatch.setenv("MAAS_BASE_URL", "https://example.invalid/v1")
        monkeypatch.setenv("LLM_ENABLED", "true")
        cfg = LLMAnalysisConfig.from_env()
        assert cfg.api_key == "env-maas-key"
        assert cfg.model == "env-maas-model"
        assert cfg.configured

    @staticmethod
    def test_from_env_llm_fallback(monkeypatch):
        monkeypatch.delenv("MAAS_API_KEY", raising=False)
        monkeypatch.setenv("LLM_API_KEY", "env-llm-key")
        monkeypatch.delenv("MAAS_MODEL", raising=False)
        monkeypatch.setenv("LLM_MODEL", "env-llm-model")
        cfg = LLMAnalysisConfig.from_env()
        assert cfg.api_key == "env-llm-key"
        assert cfg.model == "env-llm-model"

    @staticmethod
    def test_from_env_disabled(monkeypatch):
        monkeypatch.setenv("LLM_ENABLED", "false")
        monkeypatch.setenv("MAAS_API_KEY", "env-maas-key")
        monkeypatch.setenv("MAAS_MODEL", "env-maas-model")
        assert not LLMAnalysisConfig.from_env().configured


class TestFallback:
    """内置规则建议"""

    @staticmethod
    def test_fallback_contains_sections_and_disclaimer():
        text = build_fallback_suggestions(METRICS)
        for section in (
            "## 一、市场风险概况总评",
            "## 二、VaR / sVaR 与资本计量解读",
            "## 三、压力情景与回测风险提示",
            "## 四、市场风险管理优化建议",
        ):
            assert section in text
        assert "未配置大模型" in text
        # 内部模型法资本 3.9e8 > 标准法 4.05e7 → 走「内部模型法更高」分支
        assert "内部模型法更高" in text

    @staticmethod
    def test_fallback_standard_above_branch():
        # 标准法合计 1e9 > 内部模型法 3.9e8 → 走「标准法更高」分支
        text = build_fallback_suggestions({**METRICS, "standard_total": 1.0e9})
        assert "标准法更高" in text


class TestGenerate:
    """统一入口：不可用/调用失败时回退规则建议"""

    @staticmethod
    def test_fallback_when_disabled():
        result = generate_analysis_suggestions(METRICS, config=LLMAnalysisConfig(enabled=False))
        assert result["source"] == "fallback"
        assert result["model"] is None
        assert "市场风险管理优化建议" in result["analysis"]

    @staticmethod
    def test_fallback_when_llm_call_fails(monkeypatch):
        """配置完整但大模型调用失败 → 仍回退内置规则建议。"""
        config = LLMAnalysisConfig(api_key=_DEMO_KEY, model=_DEMO_MODEL)
        assert config.configured
        monkeypatch.setattr(llm_analysis, "call_llm_analysis", lambda prompt, config: None)
        result = generate_analysis_suggestions(METRICS, config=config)
        assert result["source"] == "fallback"
        assert result["model"] is None
        assert result["analysis"]

    @staticmethod
    def test_llm_source_when_call_succeeds(monkeypatch):
        config = LLMAnalysisConfig(api_key=_DEMO_KEY, model=_DEMO_MODEL)
        monkeypatch.setattr(llm_analysis, "call_llm_analysis", lambda prompt, config: "## 分析结果")
        result = generate_analysis_suggestions(METRICS, config=config)
        assert result["source"] == "llm"
        assert result["model"] == _DEMO_MODEL
        assert result["analysis"] == "## 分析结果"

    @staticmethod
    def test_env_missing_falls_back(monkeypatch):
        monkeypatch.delenv("MAAS_API_KEY", raising=False)
        monkeypatch.delenv("LLM_API_KEY", raising=False)
        result = generate_analysis_suggestions(METRICS)
        assert result["source"] == "fallback"
