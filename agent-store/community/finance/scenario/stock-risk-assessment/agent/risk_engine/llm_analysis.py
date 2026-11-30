"""
大模型智能分析模块 (LLM-powered Intelligent Analysis)
======================================================

在「组合风险评估」完成后，调用大模型对评估结果进行深度解读，生成详细的
风险分析结论与可落地的调仓优化建议。

设计要点：
  - 采用 OpenAI 兼容接口（`openai` SDK），通过环境变量配置
    `MAAS_BASE_URL` / `MAAS_API_KEY` / `MAAS_MODEL`（兼容 `LLM_*` 前缀），
    默认模型通过环境变量配置，可切换任意 OpenAI 兼容端点。
  - `openai` 为惰性导入：未安装、未配置 API Key 或调用异常时，
    优雅降级到内置的规则建议（`build_fallback_suggestions`）。
  - 大模型输出仅作为「辅助分析建议」，不替代量化模型口径或投资决策。

⚠️ 重要声明：本模块输出仅供研究参考，不构成任何投资建议。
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
    "你是一名资深投资组合风控与量化分析专家，精通 CAPM 模型、Alpha/Beta 因子、"
    "系统性/非系统性风险拆解、组合集中度与调仓策略。请基于给定的组合评估指标，"
    "输出结构化、可落地的中文分析报告，语气专业客观，不要编造指标之外的数字。"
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


def _fmt_stocks(stocks: list[dict]) -> str:
    """把个股诊断列表渲染为多行文本。"""
    if not stocks:
        return "- 无"
    lines = []
    for s in stocks:
        name = s.get("name") or ""
        label = f"{s.get('symbol', '?')}（{name}）" if name else str(s.get("symbol", "?"))
        lines.append(
            f"- {label}：权重 {s.get('weight', 0):.1%}，"
            f"Alpha {s.get('alpha', 0):.2%}，Beta {s.get('beta', 0):.2f}，"
            f"特质波动 {s.get('idio_vol', 0):.1%}，"
            f"风险贡献 {s.get('risk_contribution_pct', 0):.1f}%，"
            f"评级 {s.get('alpha_level', '—')}/{s.get('beta_level', '—')}"
        )
    return "\n".join(lines)


def _fmt_scenarios(scenarios: list[dict]) -> str:
    """把组合层面场景列表渲染为多行文本。"""
    if not scenarios:
        return "- 无显著组合层面风险场景"
    lines = []
    for s in scenarios:
        lines.append(f"- [{s.get('score_impact', '—')}] {s.get('title', '')}：{s.get('description', '')}")
    return "\n".join(lines)


def build_analysis_prompt(metrics: dict) -> str:
    """将组合评估指标组装为结构化提示词。"""
    rolling = metrics.get("rolling") or {}
    rolling_line = "未计算滚动窗口"
    if rolling:
        rolling_line = (
            f"Beta 均值 {rolling.get('beta_mean', 0):.4f}，最新 {rolling.get('beta_latest', 0):.4f}，"
            f"趋势 {rolling.get('beta_trend', '—')}，稳定性 {rolling.get('beta_stability', '—')}，"
            f"Alpha 均值 {rolling.get('alpha_mean', 0):.4f}，R² 均值 {rolling.get('r_squared_mean', 0):.4f}"
        )

    prompt = (
        "请基于以下「股票组合风险评估」的量化结果，"
        "输出一份详细的中文智能分析建议，包含四个小节（Markdown 格式）：\n"
        "## 一、组合表现总评\n"
        "## 二、风险拆解与集中度解读\n"
        "## 三、个股诊断与调仓方向\n"
        "## 四、组合优化与风险管理建议\n\n"
        "评估指标如下：\n"
        f"- 数据来源：{metrics.get('data_source', 'unknown')}，"
        f"持仓 {metrics.get('n_stocks', 0)} 只股票\n"
        f"- 组合收益：年化 Alpha={metrics.get('alpha', 0):.4f}，"
        f"Beta={metrics.get('beta', 0):.4f}，R²={metrics.get('r_squared', 0):.4f}，"
        f"回归方法 {metrics.get('regression_method', 'N/A')}，"
        f"观测数 {metrics.get('n_observations', 0)}"
        f"（Alpha 显著：{'是' if metrics.get('alpha_significant') else '否'}，"
        f"Beta 显著：{'是' if metrics.get('beta_significant') else '否'}）\n"
        f"- 风险拆解（年化）：总波动 {metrics.get('total_volatility', 0):.2%}，"
        f"系统性风险 {metrics.get('systematic_volatility', 0):.2%}（占比 {metrics.get('systematic_ratio', 0):.1%}），"
        f"非系统性风险 {metrics.get('idiosyncratic_volatility', 0):.2%}（占比 {metrics.get('idiosyncratic_ratio', 0):.1%}），"
        f"市场基准波动 {metrics.get('market_volatility', 0):.2%}\n"
        f"- 组合评分：总分 {metrics.get('total_score', 0):.0f}/100（{metrics.get('rating', '—')}），"
        f"Alpha 维度 {metrics.get('alpha_score', 0):.0f}/50，"
        f"Beta 维度 {metrics.get('beta_score', 0):.0f}/30，"
        f"风险稳定 {metrics.get('risk_stability_score', 0):.0f}/20\n"
        f"- 评级说明：{metrics.get('rating_description', '—')}\n"
        f"- 集中度：HHI={metrics.get('concentration_hhi', 0)}，"
        f"最大单权重 {metrics.get('max_single_weight', 0):.1%}\n"
        f"- 核心诊断：{metrics.get('diagnosis', '—')}\n"
        f"- 组合层面风险场景：\n{_fmt_scenarios(metrics.get('scenarios', []))}\n"
        f"- 组合警告：{'；'.join(metrics.get('warnings', [])) or '无'}\n"
        f"- 滚动窗口：{rolling_line}\n"
        f"- 个股诊断：\n{_fmt_stocks(metrics.get('stocks', []))}\n\n"
        "要求：结合上述数值给出针对性结论，识别组合短板，"
        "并从仓位、分散度、Beta 敞口、Alpha 来源、对冲工具与再平衡节奏等维度给出可执行的优化建议。"
    )
    return prompt


def build_fallback_suggestions(metrics: dict) -> str:
    """无大模型时的规则建议（降级兜底）。"""
    total_score = metrics.get("total_score", 0)
    beta = metrics.get("beta", 0)
    idio_ratio = metrics.get("idiosyncratic_ratio", 0)
    alpha = metrics.get("alpha", 0)

    if total_score >= 80:
        score_level = "优秀"
    elif total_score >= 60:
        score_level = "合格"
    else:
        score_level = "偏弱"

    return (
        "## 一、组合表现总评\n"
        f"组合综合评分 {total_score:.0f}/100，整体质量{score_level}；"
        f"年化 Alpha={alpha:.2%}，Beta={beta:.2f}，"
        f"风险收益特征{'较为匹配' if total_score >= 60 else '存在明显不匹配'}。\n\n"
        "## 二、风险拆解与集中度解读\n"
        f"非系统性风险占比 {idio_ratio:.1%}，"
        f"{'个股集中度偏高，建议分散化' if idio_ratio > 0.5 else '风险来源以市场系统性风险为主，结构相对健康'}。\n\n"
        "## 三、个股诊断与调仓方向\n"
        "优先处理 Alpha 显著为负或 Beta 明显偏高的持仓；对风险贡献远超权重的标的降低配置，"
        "替换为低波动正 Alpha 的同类标的或行业 ETF。\n\n"
        "## 四、组合优化与风险管理建议\n"
        "- 控制单只权重与行业集中度，以宽基指数 ETF 作为底仓；\n"
        "- 将组合 Beta 收敛到 0.8–1.2 合理区间；\n"
        "- 对高 Beta 持仓以期权或反向 ETF 对冲尾部风险；\n"
        "- 定期（如每季度）再平衡并跟踪 Alpha/Beta 趋势。\n\n"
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
