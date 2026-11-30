"""
大模型智能分析模块 (LLM-powered Intelligent Analysis)
======================================================

在「操作风险计量」完成后，调用大模型对计量结果进行深度解读，生成结构化的
风险分析与可落地的管理优化建议。

设计要点：
  - 采用 OpenAI 兼容接口（`openai` SDK），通过环境变量配置
    `MAAS_BASE_URL` / `MAAS_API_KEY` / `MAAS_MODEL`（兼容 `LLM_*` 前缀），
    默认模型通过环境变量配置，可切换任意 OpenAI 兼容端点。
  - `openai` 为惰性导入：未安装、未配置 API Key 或调用异常时，
    优雅降级到内置的规则建议（`build_fallback_suggestions`）。
  - 大模型输出仅作为「辅助分析建议」，不替代监管口径或风险决策。

⚠️ 重要声明：本模块输出仅供参考学习，全部输入为随机合成模拟数据，
不构成任何金融机构合规口径，不可直接用于银行生产合规。
"""

import logging
import os
from dataclasses import dataclass

logger = logging.getLogger(__name__)

# 默认模型（OpenAI 兼容端点），均可通过环境变量覆盖
DEFAULT_API_BASE = "__YOUR_BASE_URL__"
DEFAULT_MODEL = "__YOUR_MODEL_DEPLOYMENT_ID__"
DEFAULT_TIMEOUT = 120
DEFAULT_TEMPERATURE = 0.3
DEFAULT_MAX_COMPLETION_LENGTH = 3072

_SYSTEM_PROMPT = (
    "你是一名资深银行操作风险管理专家，精通损失数据收集（LDC）、风险与控制自评估"
    "（RCSA）、关键风险指标（KRI）、情景分析，以及《商业银行资本管理办法》下的操作"
    "风险监管资本计量（基本指标法 BIA 与新标准法 TSA/SMA）。请基于给定的操作风险"
    "计量指标，输出结构化、可落地的中文分析报告，语气专业客观，不要编造指标之外的数字。"
)


@dataclass
class LLMAnalysisConfig:
    """大模型接入配置（OpenAI 兼容）。"""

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
        """是否具备调用条件：已启用且已配置 Key 与模型名。"""
        return (
            self.enabled
            and bool(self.api_key)
            and not str(self.api_key).startswith("__YOUR_")
            and bool(self.model)
            and not str(self.model).startswith("__YOUR_")
        )

    @classmethod
    def from_env(cls) -> "LLMAnalysisConfig":
        """从环境变量构建配置，供后端与 CLI 复用。

        优先读取 MAAS_*（Model-as-a-Service），
        同时兼容 LLM_* 前缀作为兜底。
        """
        return cls(
            api_base=os.getenv("MAAS_BASE_URL", os.getenv("LLM_API_BASE", DEFAULT_API_BASE)),
            api_key=os.getenv("MAAS_API_KEY", os.getenv("LLM_API_KEY", "__YOUR_API_KEY__")),
            model=os.getenv("MAAS_MODEL", os.getenv("LLM_MODEL", DEFAULT_MODEL)),
            provider=os.getenv("MAAS_PROVIDER", "OpenAI"),
            temperature=float(os.getenv("LLM_TEMPERATURE", str(DEFAULT_TEMPERATURE))),
            timeout=int(os.getenv("LLM_TIMEOUT", str(DEFAULT_TIMEOUT))),
            max_tokens=int(os.getenv("LLM_MAX_COMPLETION_LENGTH", str(DEFAULT_MAX_COMPLETION_LENGTH))),
            enabled=os.getenv("LLM_ENABLED", "true").lower() != "false",
        )


def build_analysis_prompt(metrics: dict) -> str:
    """将操作风险计量指标组装为结构化提示词。"""
    ldc_top = metrics.get("ldc_top_biz_line") or "—"

    prompt = (
        "请基于以下「操作风险计量（bank-oprisk-kit）」的分析结果，"
        "输出一份详细的中文智能分析建议，包含四个小节（Markdown 格式）：\n"
        "## 一、操作风险概况总评\n"
        "## 二、监管资本计量解读\n"
        "## 三、情景分析与极端风险提示\n"
        "## 四、风险缓释与管理优化建议\n\n"
        "评估指标如下：\n"
        f"- 数据规模：损失事件 {metrics.get('n_events', 0)} 笔、RCSA 单元 {metrics.get('n_units', 0)} 个、"
        f"KRI 指标 {metrics.get('n_kris', 0)} 条、情景 {metrics.get('n_scenarios', 0)} 个\n"
        f"- 损失数据（LDC）：损失总额 {metrics.get('ldc_total_loss', 0):,.0f} 元、"
        f"净损失 {metrics.get('ldc_total_net_loss', 0):,.0f} 元、最大单笔 {metrics.get('ldc_max_single_loss', 0):,.0f} 元、"
        f"99.9% 分位 {metrics.get('ldc_p999_loss', 0):,.0f} 元，损失最大业务条线 {ldc_top}\n"
        f"- 自评估（RCSA）：评估 {metrics.get('rcsa_n_records', 0)} 条、"
        f"高风险单元 {metrics.get('rcsa_n_high_risk_units', 0)} 个、"
        f"平均残余风险等级 {metrics.get('rcsa_avg_residual', 0):.2f}\n"
        f"- 关键风险指标（KRI）：正常 {metrics.get('kri_normal', 0)} / 预警 {metrics.get('kri_warning', 0)} / "
        f"超限 {metrics.get('kri_critical', 0)}，违规指标 {metrics.get('kri_n_breached', 0)} 条\n"
        f"- 情景分析（置信水平 {metrics.get('confidence_level', 0.999):.1%}）："
        f"组合预期损失 EL {metrics.get('scenario_total_el', 0):,.0f} 元、"
        f"在险价值 VaR {metrics.get('scenario_total_var', 0):,.0f} 元、"
        f"非预期损失 UL {metrics.get('scenario_total_ul', 0):,.0f} 元\n"
        f"- 基本指标法（BIA）：计量系数 α={metrics.get('bia_alpha', 0):.0%}、"
        f"正毛收入均值 {metrics.get('bia_avg_positive_income', 0):,.0f} 元、资本 {metrics.get('bia_capital', 0):,.0f} 元\n"
        f"- 新标准法（TSA）：业务指标 BI {metrics.get('tsa_bi', 0):,.0f} 元、"
        f"BIC {metrics.get('tsa_bic', 0):,.0f} 元（{metrics.get('tsa_bic_bucket', '')}）、"
        f"LC {metrics.get('tsa_lc', 0):,.0f} 元、ILM {metrics.get('tsa_ilm', 0):.4f}、"
        f"操作风险资本 ORC {metrics.get('tsa_orc', 0):,.0f} 元\n"
        f"- 实验扩展（非监管）：Logistic 严重度评分准确率 {metrics.get('logistic_accuracy', 0):.2%}、"
        f"重大损失阈值 {metrics.get('logistic_threshold', 0):,.0f} 元、"
        f"异常检测（{metrics.get('anomaly_method', '—')}）识别异常 {metrics.get('anomaly_n_anomalies', 0)} 条\n"
        f"- 资本对比：新标准法较基本指标法差异 {metrics.get('capital_diff', 0):,.0f} 元\n\n"
        "要求：结合上述数值给出针对性结论，识别高风险业务条线与薄弱环节，"
        "并从损失数据质量、控制有效性、关键指标监控、情景压力、资本计量方法等维度给出可执行的优化建议。"
    )
    return prompt


def build_fallback_suggestions(metrics: dict) -> str:
    """无大模型时的规则建议（降级兜底）。"""
    n_high = metrics.get("rcsa_n_high_risk_units", 0)
    n_critical = metrics.get("kri_critical", 0)
    n_anomalies = metrics.get("anomaly_n_anomalies", 0)
    orc = metrics.get("tsa_orc", 0)
    capital_diff = metrics.get("capital_diff", 0)
    ul = metrics.get("scenario_total_ul", 0)

    method_note = "新标准法资本高于基本指标法" if capital_diff >= 0 else "新标准法资本低于基本指标法"

    return (
        "## 一、操作风险概况总评\n"
        f"损失数据收集覆盖 {metrics.get('ldc_total_events', 0)} 笔事件，"
        f"RCSA 识别高风险单元 {n_high} 个，KRI 超限指标 {n_critical} 条，"
        "整体风险画像清晰，需对高风险条线与超限指标重点跟踪。\n\n"
        "## 二、监管资本计量解读\n"
        f"新标准法操作风险资本 ORC 为 {orc:,.0f} 元，{method_note}，"
        "两法差异体现了新标准法对损失经验与业务规模的敏感度；"
        "内部损失乘数 ILM 反映历史损失对资本的放大效应。\n\n"
        "## 三、情景分析与极端风险提示\n"
        f"组合非预期损失 UL 为 {ul:,.0f} 元，代表极端情景下超出预期的尾部损失；"
        f"异常检测识别 {n_anomalies} 条异常损失事件，需逐一核查其业务背景。\n\n"
        "## 四、风险缓释与管理优化建议\n"
        "- 完善损失数据收集，提升数据质量与完整性；\n"
        "- 对高风险单元加强控制缓释，降低残余风险等级；\n"
        "- 对超限 KRI 建立预警响应与整改闭环；\n"
        "- 定期开展情景压力测试，动态更新资本计量参数。\n\n"
        "*（当前未配置大模型，以上为内置规则建议，供参考。）*\n"
    )


def call_llm_analysis(prompt: str, config: LLMAnalysisConfig) -> str | None:
    """调用 OpenAI 兼容大模型，返回生成文本；任何异常返回 None。"""
    if not config.configured:
        logger.info("LLM 未配置（缺少 API Key / 模型名），跳过调用")
        return None
    try:
        from openai import OpenAI  # 惰性导入，避免未安装时影响整体运行
    except ImportError as exc:
        logger.warning("未安装 openai 包，无法调用大模型: %s", exc)
        return None

    try:
        client = OpenAI(
            api_key=config.api_key,
            base_url=config.api_base,
            timeout=config.timeout,
        )
        resp = client.chat.completions.create(
            model=config.model,
            messages=[
                {"role": "system", "content": _SYSTEM_PROMPT},
                {"role": "user", "content": prompt},
            ],
            temperature=config.temperature,
            max_tokens=config.max_tokens,
        )
        content = resp.choices[0].message.content if resp.choices else ""
        return content.strip() or None
    except Exception as exc:  # noqa: BLE001 - 网络/鉴权等异常统一降级
        logger.warning("大模型调用失败，降级到规则建议: %s", exc)
        return None


def generate_analysis_suggestions(
    metrics: dict,
    config: LLMAnalysisConfig | None = None,
) -> dict:
    """生成智能分析建议，返回 {source, model, analysis}。

    优先调用大模型；未配置或调用失败时回退到内置规则建议，
    保证接口在任何环境下都能返回有效内容。
    """
    cfg = config or LLMAnalysisConfig.from_env()
    prompt = build_analysis_prompt(metrics)
    llm_text = call_llm_analysis(prompt, cfg)

    if llm_text:
        return {"source": "llm", "model": cfg.model, "analysis": llm_text}
    return {
        "source": "fallback",
        "model": None,
        "analysis": build_fallback_suggestions(metrics),
    }
