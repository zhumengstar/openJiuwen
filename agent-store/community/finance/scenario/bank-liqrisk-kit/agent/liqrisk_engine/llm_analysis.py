"""
大模型智能分析模块 (LLM Analysis)
================================

计量完成后调用大模型（OpenAI 兼容接口）生成流动性风险分析与管理建议；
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
    "你是一位资深银行流动性风险管理专家，熟悉《商业银行流动性风险管理办法》。"
    "请基于用户提供的模拟计量指标，输出结构化的流动性风险分析与管理建议。"
    "要求：不编造指标之外的数字；明确区分监管口径与教学演示；"
    "所有数据均为模拟合成，仅用于学习演示。"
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


def build_analysis_prompt(metrics: dict) -> str:
    """将流动性风险计量指标组装为结构化提示词。"""
    lines = [
        "以下为银行流动性风险计量结果（模拟数据，教学演示口径）：",
        "",
        f"- LCR 流动性覆盖率：{_pct(metrics.get('lcr'))}（阈值 {_pct(metrics.get('lcr_threshold', 1.0))}）",
        f"- HQLA 优质流动性资产：{metrics.get('hqla', 0):,.0f} 元",
        f"- 30 天现金流出 / 流入（封顶后）：{metrics.get('outflow', 0):,.0f} / "
        f"{metrics.get('inflow_capped', 0):,.0f} 元",
        f"- NSFR 净稳定资金比例：{_pct(metrics.get('nsfr'))}（阈值 {_pct(metrics.get('nsfr_threshold', 1.0))}）",
        f"- 流动性比例：{_pct(metrics.get('liquidity_ratio'))}"
        f"（阈值 {_pct(metrics.get('liquidity_ratio_threshold', 0.25))}）",
        f"- 流动性匹配率：{_pct(metrics.get('match_ratio'))}（阈值 {_pct(metrics.get('match_ratio_threshold', 1.0))}）",
        f"- 优质流动性资产充足率：{_pct(metrics.get('hqla_adequacy'))}",
        f"- 告警指标数：{metrics.get('n_alerts', 0)}",
        f"- 缺口首次转负时间桶：{metrics.get('first_negative_bucket') or '无'}",
        f"- 压力测试最不利情景：{metrics.get('worst_scenario') or '未执行'}，"
        f"压力后 LCR {_pct(metrics.get('worst_stressed_lcr'))}，"
        f"生存周期 {metrics.get('worst_survival_days', '—')} 天",
        "",
        "请按以下四节输出 Markdown 分析：",
        "## 一、流动性风险概况总评",
        "## 二、监管指标解读（LCR / NSFR / 辅助指标）",
        "## 三、压力情景与现金流缺口风险提示",
        "## 四、流动性管理优化建议",
    ]
    return "\n".join(lines)


def build_fallback_suggestions(metrics: dict) -> str:
    """无大模型时的内置规则建议（降级兜底）。"""
    lines = [
        "## 一、流动性风险概况总评",
        "",
        f"LCR 为 {_pct(metrics.get('lcr'))}，NSFR 为 {_pct(metrics.get('nsfr'))}，"
        f"共 {metrics.get('n_alerts', 0)} 项指标低于监管阈值。"
        + (
            "整体流动性指标处于安全区间。"
            if metrics.get("n_alerts", 0) == 0
            else "存在指标低于监管阈值，需要重点关注。"
        ),
        "",
        "## 二、监管指标解读（LCR / NSFR / 辅助指标）",
        "",
        f"- LCR {_pct(metrics.get('lcr'))}："
        f"{'达标' if (metrics.get('lcr') or 0) >= 1.0 else '低于 100% 监管要求，需补充 HQLA 或压降 30 天净流出'}；",
        f"- NSFR {_pct(metrics.get('nsfr'))}："
        f"{'达标' if (metrics.get('nsfr') or 0) >= 1.0 else '低于 100%，建议增加长期稳定负债'}；",
        f"- 流动性比例 {_pct(metrics.get('liquidity_ratio'))}（阈值 25%）、"
        f"流动性匹配率 {_pct(metrics.get('match_ratio'))}（阈值 100%）、"
        f"优质流动性资产充足率 {_pct(metrics.get('hqla_adequacy'))}（阈值 100%）。",
        "",
        "## 三、压力情景与现金流缺口风险提示",
        "",
        f"缺口累计首次转负时间桶：{metrics.get('first_negative_bucket') or '无'}；"
        f"最不利压力情景：{metrics.get('worst_scenario') or '未执行'}，"
        f"压力后 LCR {_pct(metrics.get('worst_stressed_lcr'))}，"
        f"生存周期 {metrics.get('worst_survival_days', '—')} 天。"
        "建议对 30 天内到期同业负债与表外承诺支取保持专项监测。",
        "",
        "## 四、流动性管理优化建议",
        "",
        "1. 维持充足的无质押一级/2A 资产储备，控制 2B 资产占比不超过上限；",
        "2. 优化负债期限结构，提升零售稳定存款与 1 年以上批发融资占比；",
        "3. 建立表外承诺支取与活期存款沉淀的行为监测，定期校准行为模型；",
        "4. 针对重度混合情景制定应急融资预案（央行借款、资产证券化等）。",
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
    """生成流动性风险分析建议（大模型优先，失败自动回退规则建议）。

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
