"""
大模型智能分析模块 (LLM Analysis)
================================

计量完成后调用大模型（OpenAI 兼容接口）生成市场风险分析与管理建议；
未配置 / 调用失败时**降级到内置规则建议**，保证任何环境都有有效输出。

环境变量（``MAAS_*`` 优先，``LLM_*`` 兜底）：
    MAAS_BASE_URL / LLM_API_BASE、MAAS_API_KEY / LLM_API_KEY、
    MAAS_MODEL / LLM_MODEL、MAAS_PROVIDER、LLM_ENABLED、LLM_TEMPERATURE、
    LLM_TIMEOUT、LLM_MAX_COMPLETION_LENGTH。

⚠️ 重要声明：大模型结果仅作为辅助分析建议，不替代监管口径；
全部输入均为模拟合成数据，不可直接用于银行生产合规。
"""

import logging
import os
from dataclasses import dataclass

logger = logging.getLogger(__name__)

DEFAULT_API_BASE = "__YOUR_BASE_URL__"
DEFAULT_MODEL = "__YOUR_MODEL_DEPLOYMENT_ID__"
DEFAULT_TIMEOUT = 120
DEFAULT_TEMPERATURE = 0.3
DEFAULT_MAX_COMPLETION_LENGTH = 3072

_SYSTEM_PROMPT = (
    "你是一位资深银行市场风险管理专家，熟悉国家金融监督管理总局商业银行"
    "市场风险资本计量规则。请基于用户提供的模拟计量指标，输出结构化的市场"
    "风险分析与管理建议。要求：不编造指标之外的数字；明确区分监管口径与教学"
    "演示；所有数据均为模拟合成，仅用于学习演示。"
)


@dataclass
class LLMAnalysisConfig:
    """大模型分析配置"""

    api_base: str = DEFAULT_API_BASE
    api_key: str = ""
    model: str = DEFAULT_MODEL
    provider: str = "OpenAI"
    temperature: float = DEFAULT_TEMPERATURE
    timeout: int = DEFAULT_TIMEOUT
    max_tokens: int = DEFAULT_MAX_COMPLETION_LENGTH
    enabled: bool = True

    @property
    def configured(self) -> bool:
        """是否已完成有效配置（启用 + 非占位符 Key/模型）。"""
        return (
            self.enabled
            and bool(self.api_key)
            and not self.api_key.startswith("__YOUR_")
            and bool(self.model)
            and not self.model.startswith("__YOUR_")
        )

    @classmethod
    def from_env(cls) -> "LLMAnalysisConfig":
        """从环境变量构建配置（MAAS_* 优先，LLM_* 兜底）。"""
        return cls(
            api_base=os.getenv("MAAS_BASE_URL", os.getenv("LLM_API_BASE", DEFAULT_API_BASE)),
            api_key=os.getenv("MAAS_API_KEY", os.getenv("LLM_API_KEY", "__YOUR_API_KEY__")),
            model=os.getenv("MAAS_MODEL", os.getenv("LLM_MODEL", DEFAULT_MODEL)),
            provider=os.getenv("MAAS_PROVIDER", "OpenAI"),
            temperature=float(os.getenv("LLM_TEMPERATURE", DEFAULT_TEMPERATURE)),
            timeout=int(os.getenv("LLM_TIMEOUT", DEFAULT_TIMEOUT)),
            max_tokens=int(os.getenv("LLM_MAX_COMPLETION_LENGTH", DEFAULT_MAX_COMPLETION_LENGTH)),
            enabled=os.getenv("LLM_ENABLED", "true").lower() != "false",
        )


def _pct(v) -> str:
    if v is None or v == float("inf"):
        return "—"
    return f"{v:.2%}"


def _money(v) -> str:
    if v is None:
        return "—"
    return f"{v:,.0f} 元"


def build_analysis_prompt(metrics: dict) -> str:
    """将市场风险计量指标组装为结构化提示词。"""
    lines = [
        "以下为银行市场风险计量结果（模拟数据，教学演示口径）：",
        "",
        f"- 三方法 10d-VaR：参数法 {_money(metrics.get('parametric_var_10d'))} / "
        f"历史模拟 {_money(metrics.get('historical_var_10d'))} / "
        f"蒙特卡洛 {_money(metrics.get('montecarlo_var_10d'))}",
        f"- 监管口径当日 VaR：{_money(metrics.get('var_today'))}（均值 {_money(metrics.get('var_avg'))}）",
        f"- sVaR 压力风险价值：{_money(metrics.get('svar_today'))}（均值 {_money(metrics.get('svar_avg'))}）",
        f"- 市场风险资本（内部模型法）：{_money(metrics.get('capital'))}",
        f"- 标准法资本合计：{_money(metrics.get('standard_total'))}（利率 {_money(metrics.get('standard_ir'))} / "
        f"汇率 {_money(metrics.get('standard_fx'))} / 股票 {_money(metrics.get('standard_eq'))} / "
        f"商品 {_money(metrics.get('standard_cmd'))}）",
        f"- 净敞口：利率 {_money(metrics.get('exposure_ir'))} / 汇率 {_money(metrics.get('exposure_fx'))} / "
        f"股票 {_money(metrics.get('exposure_eq'))} / 商品 {_money(metrics.get('exposure_cmd'))}",
        f"- IRRBB：NII 变动 {_money(metrics.get('nii_impact'))} / EVE 变动 {_money(metrics.get('eve_impact'))}",
        f"- 回测：窗口内突破 {metrics.get('n_exceptions', 0)} 次，分区 {metrics.get('zone') or '—'}",
        f"- 限额监测：预警 {metrics.get('n_warnings', 0)} / 超限 {metrics.get('n_breaches', 0)}",
        f"- 压力测试：最不利情景 {metrics.get('worst_scenario') or '未执行'}，"
        f"损失 {_money(metrics.get('worst_loss'))}，击穿限额 {metrics.get('stress_breached', 0)} 个",
        "",
        "请按以下四节输出 Markdown 分析：",
        "## 一、市场风险概况总评",
        "## 二、VaR / sVaR 与资本计量解读",
        "## 三、压力情景与回测风险提示",
        "## 四、市场风险管理优化建议",
    ]
    return "\n".join(lines)


def build_fallback_suggestions(metrics: dict) -> str:
    """无大模型时的内置规则建议（降级兜底）。"""
    lines = [
        "## 一、市场风险概况总评",
        "",
        f"三方法 10d-VaR：参数法 {_money(metrics.get('parametric_var_10d'))}、"
        f"历史模拟 {_money(metrics.get('historical_var_10d'))}、"
        f"蒙特卡洛 {_money(metrics.get('montecarlo_var_10d'))}，"
        f"监管口径当日 VaR {_money(metrics.get('var_today'))}，"
        f"sVaR {_money(metrics.get('svar_today'))}。",
        "",
        "## 二、VaR / sVaR 与资本计量解读",
        "",
        f"- 内部模型法资本 {_money(metrics.get('capital'))}，标准法资本合计 "
        f"{_money(metrics.get('standard_total'))}："
        + (
            "标准法更高，内部模型法若获监管认可可缓释资本。"
            if (metrics.get("standard_total") or 0) > (metrics.get("capital") or 0)
            else "内部模型法更高，注意模型口径差异（含 sVaR 叠加）。"
        ),
        "- 若三方法 VaR 差异过大，需检查风险因子映射与组合集中度。",
        "",
        "## 三、压力情景与回测风险提示",
        "",
        f"回测突破 {metrics.get('n_exceptions', 0)} 次、分区 {metrics.get('zone') or '—'}；"
        f"最不利压力情景 {metrics.get('worst_scenario') or '—'}，损失 "
        f"{_money(metrics.get('worst_loss'))}，击穿限额 {metrics.get('stress_breached', 0)} 个情景。"
        "建议对极端尾部情景保持专项监测并储备应急方案。",
        "",
        "## 四、市场风险管理优化建议",
        "",
        "1. 严格控制交易账户净敞口在限额以内，分散风险因子集中度；",
        "2. 跟踪回测三色区状态，突破集中时复核 VaR 模型假设与参数；",
        "3. 监测银行账户重定价缺口，平衡 NII 短期冲击与 EVE 长期冲击；",
        "4. 针对重度混合压力情景建立应急融资与对冲预案。",
        "",
        "> 注：当前未配置大模型，以上内容为内置规则建议；全部数据为模拟合成，仅供学习演示。",
    ]
    return "\n".join(lines)


def call_llm_analysis(prompt: str, config: LLMAnalysisConfig) -> str | None:
    """调用 OpenAI 兼容接口生成分析；任何异常返回 None。"""
    try:
        from openai import OpenAI  # 惰性导入
    except ImportError:
        logger.info("未安装 openai 包，回退内置规则建议")
        return None
    try:
        client = OpenAI(base_url=config.api_base, api_key=config.api_key)
        resp = client.chat.completions.create(
            model=config.model,
            messages=[
                {"role": "system", "content": _SYSTEM_PROMPT},
                {"role": "user", "content": prompt},
            ],
            temperature=config.temperature,
            timeout=config.timeout,
            max_tokens=config.max_tokens,
        )
        text = (resp.choices[0].message.content or "").strip()
        return text or None
    except Exception as exc:  # noqa: BLE001
        logger.warning("大模型调用失败：%s", exc)
        return None


def generate_analysis_suggestions(
    metrics: dict,
    config: LLMAnalysisConfig = None,
) -> dict:
    """生成市场风险分析建议（大模型优先，失败自动回退规则建议）。

    返回:
        {"source": "llm"|"fallback", "model": str|None, "analysis": str}
    """
    config = config or LLMAnalysisConfig.from_env()
    if config.configured:
        prompt = build_analysis_prompt(metrics)
        text = call_llm_analysis(prompt, config)
        if text:
            return {"source": "llm", "model": config.model, "analysis": text}
    return {
        "source": "fallback",
        "model": None,
        "analysis": build_fallback_suggestions(metrics),
    }
