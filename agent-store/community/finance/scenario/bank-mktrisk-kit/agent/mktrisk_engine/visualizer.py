"""
可视化模块 (Visualizer)
======================

生成市场风险计量图表（PNG）：
  - 损益分布直方图（P&L distribution，标注 VaR 分位线）；
  - VaR 时序曲线（10d-VaR 与损益）；
  - 收益率曲线变动（基期 vs 压力后）；
  - 重定价缺口柱状图（IRRBB）；
  - 压力测试 ΔMV 对比图。

⚠️ 重要声明：图表数据均为模拟合成，仅供学习、研究、演示。
"""

import logging
import os

import matplotlib

matplotlib.use("Agg")  # 非交互后端，避免 GUI 依赖
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd

from .call_inputs import ChartGenInput

logger = logging.getLogger(__name__)

# 中文字体回退链（Windows / Linux）
plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "DejaVu Sans"]
plt.rcParams["axes.unicode_minus"] = False

DPI = 120


def plot_pnl_distribution(pnl: pd.Series, var_1d: float, output_path: str) -> str:
    """损益分布直方图（标注 1d-VaR）。"""
    fig, ax = plt.subplots(figsize=(10, 6))
    ax.hist(pnl, bins=60, color="steelblue", alpha=0.75, edgecolor="white")
    ax.axvline(-var_1d, color="red", linestyle="--", linewidth=2, label=f"1d-VaR = {var_1d:,.0f}")
    ax.axvline(0, color="gray", linewidth=1)
    ax.set_xlabel("组合损益（元）")
    ax.set_ylabel("频次")
    ax.set_title("组合损益分布（模拟数据）")
    ax.legend()
    fig.tight_layout()
    fig.savefig(output_path, dpi=DPI)
    plt.close(fig)
    return output_path


def plot_var_timeseries(pnl: pd.Series, var_series: pd.Series, output_path: str) -> str:
    """VaR 时序曲线（损益 vs 负向 1d-VaR 线）。"""
    fig, ax = plt.subplots(figsize=(12, 5))
    ax.plot(pnl.index, pnl.to_numpy(), color="steelblue", linewidth=0.8, label="日损益")
    ax.plot(var_series.index, -var_series.to_numpy(), color="red", linewidth=1.2, label="−1d-VaR")
    ax.axhline(0, color="gray", linewidth=0.8)
    ax.set_xlabel("交易日")
    ax.set_ylabel("元")
    ax.set_title("VaR 时序与损益（模拟数据）")
    ax.legend(loc="lower right")
    fig.tight_layout()
    fig.savefig(output_path, dpi=DPI)
    plt.close(fig)
    return output_path


def plot_rate_curve(base_levels: pd.Series, stress_levels: pd.Series, output_path: str) -> str:
    """收益率曲线变动（基期 vs 压力后）。"""
    fig, ax = plt.subplots(figsize=(9, 6))
    ax.plot(base_levels.index, base_levels.to_numpy() * 100, "o-", color="steelblue", label="基期收益率曲线")
    ax.plot(stress_levels.index, stress_levels.to_numpy() * 100, "s--", color="red", label="压力后收益率曲线")
    ax.set_xlabel("期限")
    ax.set_ylabel("收益率 (%)")
    ax.set_title("收益率曲线变动（模拟数据）")
    ax.legend()
    ax.grid(alpha=0.3)
    fig.tight_layout()
    fig.savefig(output_path, dpi=DPI)
    plt.close(fig)
    return output_path


def plot_gap_bars(gap_table: pd.DataFrame, output_path: str) -> str:
    """IRRBB 重定价缺口柱状图。"""
    fig, ax = plt.subplots(figsize=(10, 6))
    buckets = list(gap_table.index)
    gaps = gap_table["gap"].to_numpy(dtype=float)
    colors = ["#d9534f" if v < 0 else "#5cb85c" for v in gaps]
    ax.bar(buckets, gaps, color=colors)
    ax.axhline(0, color="gray", linewidth=0.8)
    ax.set_xlabel("重定价时间桶")
    ax.set_ylabel("缺口（元）")
    ax.set_title("银行账户重定价缺口（IRRBB，模拟数据）")
    fig.tight_layout()
    fig.savefig(output_path, dpi=DPI)
    plt.close(fig)
    return output_path


def plot_stress_mv(stress_df: pd.DataFrame, output_path: str) -> str:
    """压力测试市值变动对比图。"""
    fig, ax = plt.subplots(figsize=(12, 6))
    labels = [f"{r.scenario}" for r in stress_df.itertuples()]
    values = stress_df["delta_mv"].to_numpy(dtype=float)
    x = np.arange(len(labels))
    colors = ["#d9534f" if v < 0 else "#5cb85c" for v in values]
    ax.bar(x, values, color=colors)
    ax.axhline(0, color="gray", linewidth=0.8)
    ax.set_xticks(x)
    ax.set_xticklabels(labels, rotation=30, ha="right", fontsize=8)
    ax.set_ylabel("组合市值变动（元）")
    ax.set_title("压力测试：组合市值变动（模拟数据）")
    fig.tight_layout()
    fig.savefig(output_path, dpi=DPI)
    plt.close(fig)
    return output_path


def generate_all_charts(inp: ChartGenInput) -> dict[str, str]:
    """生成全量图表，返回 {名称: 文件路径}。"""
    pnl = inp.pnl
    var_1d = inp.var_1d
    var_series = inp.var_series
    gap_table = inp.gap_table
    stress_df = inp.stress_df
    rate_curve_base = inp.rate_curve_base
    rate_curve_stress = inp.rate_curve_stress
    output_dir = inp.output_dir
    os.makedirs(output_dir, exist_ok=True)
    paths = {
        "pnl_dist": plot_pnl_distribution(pnl, var_1d, os.path.join(output_dir, "pnl_dist.png")),
        "var_series": plot_var_timeseries(pnl, var_series, os.path.join(output_dir, "var_series.png")),
        "gap_bars": plot_gap_bars(gap_table, os.path.join(output_dir, "gap_bars.png")),
        "stress_mv": plot_stress_mv(stress_df, os.path.join(output_dir, "stress_mv.png")),
    }
    if rate_curve_base is not None and rate_curve_stress is not None:
        paths["rate_curve"] = plot_rate_curve(
            rate_curve_base,
            rate_curve_stress,
            os.path.join(output_dir, "rate_curve.png"),
        )
    logger.info("图表生成完成：%d 张", len(paths))
    return paths
