"""
大模型智能分析模块 (LLM-powered Intelligent Analysis)
======================================================

在「FTP 定价 + 客户盈利分析」完成后，调用大模型对分析结果进行深度解读，
生成结构化的定价与盈利分析结论与可落地的优化建议。

设计要点：
  - 采用 OpenAI 兼容接口（`openai` SDK），通过环境变量配置
    `MAAS_BASE_URL` / `MAAS_API_KEY` / `MAAS_MODEL`（兼容 `LLM_*` 前缀），
    默认模型通过环境变量配置，可切换任意 OpenAI 兼容端点。
  - `openai` 为惰性导入：未安装、未配置 API Key 或调用异常时，
    优雅降级到内置的规则建议（`build_fallback_suggestions`）。
  - 大模型输出仅作为「辅助分析建议」，不替代监管口径或定价决策。

⚠️ 重要声明：本模块输出仅供参考学习，全部输入为随机合成模拟数据，
不构成任何银行 FTP 业务标准，不可直接用于真实银行业务。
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
    "你是一名资深银行资产负债管理与内部资金转移定价（FTP）专家，精通收益率曲线、"
    "期限匹配/现金流拆分定价、客户盈利与 EVA、利率情景模拟。请基于给定的 FTP 定价与"
    "客户盈利指标，输出结构化、可落地的中文分析报告，语气专业客观，不要编造指标之外的数字。"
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


def _fmt_pct(v) -> str:
    """利率/比例格式化（小数 → 百分比，None → 占位符「—」）。"""
    return "—" if v is None else f"{v:.2%}"


def _fmt_bps(v) -> str:
    """基点格式化（bps → 带符号文本，None → 占位符「—」）。"""
    return "—" if v is None else f"{v:+.2f} bps"


def build_analysis_prompt(metrics: dict) -> str:
    """将 FTP 定价与客户盈利指标组装为结构化提示词。"""
    scenarios = metrics.get("scenarios") or {}
    batch = metrics.get("batch") or {}

    scen_lines = []
    for label, key in (("升息", "up"), ("降息", "down")):
        s = scenarios.get(key) or {}
        if not s:
            continue
        scen_lines.append(
            f"- {label} {s.get('bps', 0):+.0f} bps：盈亏翻转 {s.get('transition_count', 0)} 户"
            f"（盈利→亏损 {s.get('profit_to_loss', 0)} 户、亏损→盈利 {s.get('loss_to_profit', 0)} 户）"
        )

    batch_line = "未执行批量情景仿真"
    if batch:
        batch_line = (
            f"共 {batch.get('n_scenarios', 0)} 组（利率 {batch.get('rate_bps_min', 0):+d}~"
            f"{batch.get('rate_bps_max', 0):+d} bps × 风险等级变动 {batch.get('risk_delta_min', 0):+d}~"
            f"{batch.get('risk_delta_max', 0):+d} 级），最差情景「{batch.get('worst_name', '')}」"
            f"组合 EVA 变动 {_fmt_bps(batch.get('worst_eva_change'))}，最优情景「{batch.get('best_name', '')}」"
            f"变动 {_fmt_bps(batch.get('best_eva_change'))}"
        )

    prompt = (
        "请基于以下「银行内部资金转移定价（FTP）与客户盈利分析」的结果，"
        "输出一份详细的中文智能分析建议，包含四个小节（Markdown 格式）：\n"
        "## 一、FTP 定价总评\n"
        "## 二、客户盈利与 EVA 解读\n"
        "## 三、利率情景与风险提示\n"
        "## 四、定价与盈利优化建议\n\n"
        "评估指标如下：\n"
        f"- 业务规模：{metrics.get('n_customers', 0)} 个客户、"
        f"{metrics.get('n_deposits', 0)} 笔存款（本金 {metrics.get('deposit_principal', 0):,.0f} 元）、"
        f"{metrics.get('n_loans', 0)} 笔贷款（本金 {metrics.get('loan_principal', 0):,.0f} 元）\n"
        f"- 存款端定价：平均 FTP {_fmt_pct(metrics.get('deposit_avg_ftp_rate'))}、"
        f"平均合同利率 {_fmt_pct(metrics.get('deposit_avg_contract_rate'))}、"
        f"平均利差 {_fmt_pct(metrics.get('deposit_avg_margin'))}\n"
        f"- 贷款端定价：平均 FTP {_fmt_pct(metrics.get('loan_avg_ftp_rate'))}、"
        f"平均合同利率 {_fmt_pct(metrics.get('loan_avg_contract_rate'))}、"
        f"平均利差 {_fmt_pct(metrics.get('loan_avg_margin'))}\n"
        f"- 定价方法对比：{metrics.get('amortizing_count', 0)} 笔分期还本贷款，"
        f"现金流拆分法相对期限匹配法 FTP 价差均值 {_fmt_bps(metrics.get('method_diff_bps'))}\n"
        f"- 客户盈利：合计净收益 {metrics.get('total_net_income', 0):,.0f} 元、"
        f"合计 EVA {metrics.get('total_eva', 0):,.0f} 元（资本占用系数 "
        f"{metrics.get('capital_ratio', 0):.0%}、资本成本率 {metrics.get('capital_cost_rate', 0):.0%}）\n"
        f"- 客户结构：高价值客户 {metrics.get('n_high_value', 0)} 户、亏损客户 {metrics.get('n_loss', 0)} 户，"
        f"Top10 高价值客户 EVA 集中度 {metrics.get('concentration', 0):.1%}\n"
        f"- 利率情景：\n"
        + ("\n".join(scen_lines) if scen_lines else "- 未执行\n")
        + f"- 批量情景仿真：{batch_line}\n\n"
        "要求：结合上述数值给出针对性结论，识别定价偏误与盈利短板，"
        "并从定价方法、客户分层、利率风险管理、资本占用等维度给出可执行的优化建议。"
    )
    return prompt


def build_fallback_suggestions(metrics: dict) -> str:
    """无大模型时的规则建议（降级兜底）。"""
    total_eva = metrics.get("total_eva", 0)
    deposit_margin = metrics.get("deposit_avg_margin", 0)
    loan_margin = metrics.get("loan_avg_margin", 0)
    n_loss = metrics.get("n_loss", 0)
    concentration = metrics.get("concentration", 0)

    eva_trend = "创造正的经济增加值" if total_eva >= 0 else "整体吞噬资本价值"

    return (
        "## 一、FTP 定价总评\n"
        f"存款端平均利差 {deposit_margin:.2%}、贷款端平均利差 {loan_margin:.2%}，"
        "两端利差均为正，说明合同利率相对内部资金成本保持合理正息差，定价整体健康。\n\n"
        "## 二、客户盈利与 EVA 解读\n"
        f"客户合计 EVA 为 {total_eva:,.0f} 元，整体{eva_trend}；"
        f"亏损客户 {n_loss} 户，Top10 高价值客户 EVA 集中度 {concentration:.1%}，"
        "说明客户价值高度集中于少数头部客户。\n\n"
        "## 三、利率情景与风险提示\n"
        "升息/降息情景下盈亏翻转的客户是对利率最敏感的群体，需关注其重定价周期与对冲安排；"
        "批量情景中利率与客户风险等级的交叉效应可能带来非线性冲击。\n\n"
        "## 四、定价与盈利优化建议\n"
        "- 对高价值客户加大资源倾斜、深化综合金融服务；\n"
        "- 对亏损客户重新议价、压降资本占用或退出低效业务；\n"
        "- 精细运用现金流拆分法校准长期分期业务的 FTP；\n"
        "- 建立利率敏感性监控，在升息/降息周期提前重定价与对冲。\n\n"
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
