"""
大模型智能分析模块 (LLM-powered Intelligent Analysis)
======================================================

在「模型评估」完成后，调用大模型对评估结果进行深度解读，生成详细的
风控分析结论与可落地的优化建议。

设计要点：
  - 采用 OpenAI 兼容接口（`openai` SDK），通过环境变量配置
    `MAAS_BASE_URL` / `MAAS_API_KEY` / `MAAS_MODEL`（兼容 `LLM_*` 前缀），
    默认模型通过环境变量配置，可切换任意 OpenAI 兼容端点。
  - `openai` 为惰性导入：未安装、未配置 API Key 或调用异常时，
    优雅降级到内置的规则建议（`build_fallback_suggestions`）。
  - 大模型输出仅作为「辅助分析建议」，不替代监管口径或风控决策。

⚠️ 重要声明：本模块输出仅供参考学习，全部输入为模拟合成数据，
不构成任何金融机构风控标准，不可直接用于生产合规。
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
    "你是一名资深银行风控建模专家，精通债务工具（债项）违约风险模型（Logistic 回归、"
    "评分卡、AUC/KS/PSI 等指标体系）。请基于给定的模型评估指标，输出结构化、"
    "可落地的中文分析报告，语气专业客观，不要编造指标之外的数字。"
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


def _fmt_levels(level_counts: dict[str, int]) -> str:
    """把风险等级分布渲染为一行文本。"""
    if not level_counts:
        return "无"
    return "，".join(f"{label}{count}个" for label, count in level_counts.items())


def build_analysis_prompt(metrics: dict) -> str:
    """将模型评估指标组装为结构化提示词。"""
    calib = metrics.get("calibration") or {}
    calib_line = "未进行概率校准"
    if calib:
        calib_line = (
            f"Brier {calib.get('brier_before', 0):.4f} → {calib.get('brier_after', 0):.4f}，"
            f"ECE {calib.get('ece_before', 0):.4f} → {calib.get('ece_after', 0):.4f}"
        )

    top_features = metrics.get("top_features", [])
    top_feat_lines = "\n".join(
        f"- {f['name']}：贡献度 {f.get('importance', 0):.1%}，"
        f"系数 {f.get('coef', 0):+.4f}，与违约风险呈{f.get('direction', '—')}相关"
        for f in top_features
    )
    iv_top = metrics.get("iv_top", [])
    iv_lines = "\n".join(f"- {i['name']}：IV={i.get('iv', 0):.4f}" for i in iv_top)

    prompt = (
        "请基于以下「债务工具违约风险 Logistic 回归模型」的评估结果，"
        "输出一份详细的中文智能分析建议，包含四个小节（Markdown 格式）：\n"
        "## 一、模型表现总评\n"
        "## 二、关键风险因子解读\n"
        "## 三、风险分层与阈值决策建议\n"
        "## 四、模型优化与落地建议\n\n"
        "评估指标如下：\n"
        f"- 样本：共 {metrics.get('n_total', 0)} 笔债项，"
        f"违约债项 {metrics.get('n_risk', 0)} 笔（{metrics.get('risk_pct', 0):.1f}%）\n"
        f"- 区分度：AUC={metrics.get('auc', 0):.4f}，KS={metrics.get('ks', 0):.4f}，"
        f"Gini={metrics.get('gini', 0):.4f}，PSI={metrics.get('psi', 0):.4f}"
        f"（{metrics.get('psi_desc', '')}）\n"
        f"- 分类性能：精确率={metrics.get('precision', 0):.4f}，"
        f"召回率={metrics.get('recall', 0):.4f}，F1={metrics.get('f1', 0):.4f}，"
        f"准确率={metrics.get('accuracy', 0):.4f}\n"
        f"- 混淆矩阵：TN={metrics.get('tn', 0)}，FP={metrics.get('fp', 0)}，"
        f"FN={metrics.get('fn', 0)}，TP={metrics.get('tp', 0)}（FN 为漏判风险）\n"
        f"- 最优阈值：{metrics.get('optimal_threshold', 0.5):.4f}\n"
        f"- 评分卡：基准分 {metrics.get('base_score', 0):.0f}，"
        f"PDO={metrics.get('pdo', 0):.0f}，评分范围 "
        f"{metrics.get('score_min', 0):.0f} ~ {metrics.get('score_max', 0):.0f}，"
        f"均值 {metrics.get('score_mean', 0):.1f}\n"
        f"- 风险等级分布：{_fmt_levels(metrics.get('level_counts', {}))}\n"
        f"- 高风险债项（高风险+极高风险）{metrics.get('high_risk_count', 0)} 笔，"
        f"占比 {metrics.get('high_risk_pct', 0):.1f}%\n"
        f"- 特征工程：保留 {metrics.get('n_features', 0)} 个特征，"
        f"IV 剔除 {metrics.get('n_iv_drop', 0)} 个，VIF 剔除 {metrics.get('n_vif_drop', 0)} 个，"
        f"显著特征 {metrics.get('n_significant', 0)} 个\n"
        f"- 概率校准：{calib_line}\n"
        f"- 特征贡献度 Top：\n{top_feat_lines or '- 无'}\n"
        f"- IV 预测力 Top：\n{iv_lines or '- 无'}\n\n"
        "要求：结合上述数值给出针对性结论，识别模型短板，"
        "并从特征、样本、阈值、模型选型、监控等维度给出可执行的优化建议。"
    )
    return prompt


def build_fallback_suggestions(metrics: dict) -> str:
    """无大模型时的规则建议（降级兜底）。"""
    auc = metrics.get("auc", 0)
    ks = metrics.get("ks", 0)
    opt_thr = metrics.get("optimal_threshold", 0.5)
    high_risk_pct = metrics.get("high_risk_pct", 0)

    if auc >= 0.9:
        auc_level = "优秀"
    elif auc >= 0.8:
        auc_level = "良好"
    elif auc >= 0.7:
        auc_level = "一般"
    else:
        auc_level = "较弱"

    return (
        "## 一、模型表现总评\n"
        f"模型 AUC={auc:.4f}、KS={ks:.4f}，整体区分能力{auc_level}，"
        "能够对违约与正常债务工具进行有效排序。\n\n"
        "## 二、关键风险因子解读\n"
        "IV 与贡献度排名靠前的债务规模、违约损失率、担保覆盖率等因子是违约概率的主要驱动项，"
        "需重点关注其业务含义与稳定性。\n\n"
        "## 三、风险分层与阈值决策建议\n"
        f"建议以 {opt_thr:.4f} 为默认分类阈值，风险偏好偏拦截时可下调，"
        f"偏误拒控制时可上调；当前高风险及极高风险债项占比 {high_risk_pct:.1f}%，"
        "建议对其重点监控与尽职调查。\n\n"
        "## 四、模型优化与落地建议\n"
        "- 引入 XGBoost/LightGBM 做效果对比；\n"
        "- 增加宏观、行业等外部特征提升鲁棒性；\n"
        "- 建立多期滚动建模，监控 PSI 衰减；\n"
        "- 开展 SHAP 归因以增强可解释性，满足监管要求。\n\n"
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
