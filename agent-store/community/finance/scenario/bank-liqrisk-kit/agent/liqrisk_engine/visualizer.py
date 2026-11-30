"""
可视化模块 (Visualizer)
======================

生成流动性风险计量图表（PNG）：
  - 资产负债到期缺口堆叠图（资产正堆叠 / 负债负堆叠 + 累计缺口线）；
  - 监管指标对比图（指标值 vs 监管阈值）；
  - 压力测试 LCR 对比图（各情景压力后 LCR vs 基期）；
  - 生存曲线（累计缺口 + 可用流动性缓冲）。

⚠️ 重要声明：图表数据均为模拟合成，仅供学习、研究、演示。
"""

import logging
import os

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd

from .ledger_input import ChartGenInput

logger = logging.getLogger(__name__)

# 中文字体回退链（Windows / Linux）
plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "DejaVu Sans"]
plt.rcParams["axes.unicode_minus"] = False

DPI = 120


def plot_gap_stacked(
    asset_profile: pd.DataFrame, liab_profile: pd.DataFrame, cumulative_gap: pd.Series, output_path: str
) -> str:
    """资产负债到期缺口堆叠图（资产正堆叠 / 负债负堆叠 + 累计缺口线）。"""
    buckets = list(asset_profile.index)
    x = np.arange(len(buckets))
    fig, ax = plt.subplots(figsize=(10, 6))

    bottom_pos = np.zeros(len(buckets))
    for col in asset_profile.columns:
        values = asset_profile[col].to_numpy(dtype=float)
        ax.bar(x, values, bottom=bottom_pos, label=f"资产-{col}", width=0.6)
        bottom_pos += values

    bottom_neg = np.zeros(len(buckets))
    for col in liab_profile.columns:
        values = -liab_profile[col].to_numpy(dtype=float)
        ax.bar(x, values, bottom=bottom_neg, label=f"负债-{col}", width=0.6)
        bottom_neg += values

    ax2 = ax.twinx()
    ax2.plot(x, cumulative_gap.reindex(buckets).to_numpy(dtype=float), "k-o", linewidth=2, label="累计缺口")
    ax2.axhline(0, color="gray", linestyle="--", linewidth=0.8)
    ax2.set_ylabel("累计缺口（元）")

    ax.set_xticks(x)
    ax.set_xticklabels(buckets)
    ax.set_xlabel("到期时间桶")
    ax.set_ylabel("金额（元）")
    ax.set_title("资产负债到期缺口堆叠图（模拟数据）")
    ax.legend(loc="upper left", fontsize=8, ncols=2)
    ax2.legend(loc="upper right", fontsize=8)
    fig.tight_layout()
    fig.savefig(output_path, dpi=DPI)
    plt.close(fig)
    return output_path


def plot_metrics_bar(metrics: list[dict], output_path: str) -> str:
    """监管指标对比图（指标值 vs 监管阈值，百分比）。

    参数:
        metrics: [{"name": str, "value": float|None, "threshold": float}, ...]
    """
    names = [m["name"] for m in metrics]
    values = [(m["value"] * 100 if m["value"] is not None else 0.0) for m in metrics]
    thresholds = [m["threshold"] * 100 for m in metrics]

    fig, ax = plt.subplots(figsize=(10, 6))
    x = np.arange(len(names))
    colors = ["#d9534f" if (m["value"] is not None and m["value"] < m["threshold"]) else "#5cb85c" for m in metrics]
    ax.bar(x, values, width=0.5, color=colors, label="指标值")
    ax.scatter(x, thresholds, marker="_", s=800, color="black", zorder=3, label="监管阈值")
    for xi, v in zip(x, values):
        ax.text(xi, v + 1, f"{v:.1f}%", ha="center", fontsize=9)

    ax.set_xticks(x)
    ax.set_xticklabels(names, rotation=15)
    ax.set_ylabel("%")
    ax.set_title("流动性监管指标对比（模拟数据）")
    ax.legend()
    fig.tight_layout()
    fig.savefig(output_path, dpi=DPI)
    plt.close(fig)
    return output_path


def plot_stress_lcr(stress_df: pd.DataFrame, baseline_lcr: float, output_path: str) -> str:
    """压力测试 LCR 对比图。"""
    fig, ax = plt.subplots(figsize=(11, 6))
    labels = [f"{r.severity}-{r.scenario_type}" for r in stress_df.itertuples()]
    values = [v * 100 for v in stress_df["stressed_lcr"]]
    x = np.arange(len(labels))
    colors = ["#d9534f" if v < baseline_lcr * 100 else "#5cb85c" for v in values]
    ax.bar(x, values, width=0.55, color=colors)
    ax.axhline(baseline_lcr * 100, color="steelblue", linestyle="--", label=f"基期 LCR {baseline_lcr * 100:.1f}%")
    ax.axhline(100, color="black", linestyle=":", label="监管阈值 100%")
    ax.set_xticks(x)
    ax.set_xticklabels(labels, rotation=35, ha="right", fontsize=8)
    ax.set_ylabel("LCR (%)")
    ax.set_title("压力测试：各情景压力后 LCR（模拟数据）")
    ax.legend()
    fig.tight_layout()
    fig.savefig(output_path, dpi=DPI)
    plt.close(fig)
    return output_path


def plot_survival_curve(cumulative_gap: pd.Series, buffer: float, output_path: str) -> str:
    """生存曲线：可用流动性缓冲 + 累计缺口。"""
    buckets = list(cumulative_gap.index)
    x = np.arange(len(buckets))
    line = buffer + cumulative_gap.to_numpy(dtype=float)

    fig, ax = plt.subplots(figsize=(10, 6))
    ax.plot(x, line, "o-", color="darkorange", linewidth=2, label="可用流动性（缓冲+累计缺口）")
    ax.axhline(0, color="gray", linestyle="--", linewidth=0.8)
    ax.fill_between(x, line, 0, where=(line < 0), color="red", alpha=0.25)
    ax.set_xticks(x)
    ax.set_xticklabels(buckets)
    ax.set_xlabel("到期时间桶")
    ax.set_ylabel("可用流动性（元）")
    ax.set_title("生存曲线（缓冲 + 累计缺口，模拟数据）")
    ax.legend()
    fig.tight_layout()
    fig.savefig(output_path, dpi=DPI)
    plt.close(fig)
    return output_path


def generate_all_charts(inp: ChartGenInput) -> dict[str, str]:
    """生成全量图表，返回 {名称: 文件路径}。"""
    cashflow = inp.cashflow
    metrics_list = inp.metrics_list
    stress_df = inp.stress_df
    baseline_lcr = inp.baseline_lcr
    buffer = inp.buffer
    output_dir = inp.output_dir
    os.makedirs(output_dir, exist_ok=True)
    paths = {}

    paths["gap_stacked"] = plot_gap_stacked(
        cashflow.asset_profile,
        cashflow.liab_profile,
        cashflow.overall["cumulative_gap"],
        os.path.join(output_dir, "gap_stacked.png"),
    )
    paths["metrics_bar"] = plot_metrics_bar(
        metrics_list,
        os.path.join(output_dir, "metrics_bar.png"),
    )
    if stress_df is not None and baseline_lcr is not None:
        paths["stress_lcr"] = plot_stress_lcr(
            stress_df,
            baseline_lcr,
            os.path.join(output_dir, "stress_lcr.png"),
        )
    paths["survival_curve"] = plot_survival_curve(
        cashflow.overall["cumulative_gap"],
        buffer,
        os.path.join(output_dir, "survival_curve.png"),
    )
    logger.info("图表生成完成：%d 张", len(paths))
    return paths
