"""
操作风险计量可视化模块 (Visualization)
======================================

生成操作风险计量各环节的 PNG 图表：

  - 损失金额分布（直方图）
  - RCSA 风险矩阵热力图
  - BIA vs 新标准法资本对比柱状图
  - KRI 状态构成饼图

图表用于 Web 演示与报告配图，全部基于模拟合成数据。

⚠️ 重要声明：图表仅供学习演示，不含真实金融机构敏感数据。
"""

import logging
import os

import matplotlib

matplotlib.use("Agg")  # 非交互后端，避免 GUI 依赖
import matplotlib.pyplot as plt

logger = logging.getLogger(__name__)

# 中文字体（Windows / Linux 常见中文字体回退）
plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "DejaVu Sans"]
plt.rcParams["axes.unicode_minus"] = False


def plot_loss_distribution(loss_amounts: list[float], output_path: str) -> str:
    """损失金额分布直方图（对数横轴）。"""
    fig, ax = plt.subplots(figsize=(8, 5))
    ax.hist(loss_amounts, bins=50, color="steelblue", alpha=0.75, edgecolor="white")
    ax.set_xscale("log")
    ax.set_xlabel("损失金额（元，对数刻度）")
    ax.set_ylabel("频数")
    ax.set_title("操作风险损失金额分布")
    fig.tight_layout()
    fig.savefig(output_path, dpi=120)
    plt.close(fig)
    return output_path


def plot_risk_heatmap(risk_matrix, output_path: str) -> str:
    """RCSA 固有风险 × 残余风险 矩阵热力图。"""
    fig, ax = plt.subplots(figsize=(6, 5))
    values = risk_matrix.to_numpy(dtype=float)
    im = ax.imshow(values, cmap="YlOrRd", aspect="auto")
    ax.set_xticks(range(values.shape[1]))
    ax.set_xticklabels([f"残余{i + 1}" for i in range(values.shape[1])])
    ax.set_yticks(range(values.shape[0]))
    ax.set_yticklabels([f"固有{i + 1}" for i in range(values.shape[0])])
    ax.set_xlabel("残余风险等级")
    ax.set_ylabel("固有风险等级")
    ax.set_title("RCSA 风险矩阵")
    for i in range(values.shape[0]):
        for j in range(values.shape[1]):
            ax.text(j, i, int(values[i, j]), ha="center", va="center", color="black")
    fig.colorbar(im, ax=ax, label="记录数")
    fig.tight_layout()
    fig.savefig(output_path, dpi=120)
    plt.close(fig)
    return output_path


def plot_capital_comparison(bia_capital: float, tsa_capital: float, output_path: str) -> str:
    """基本指标法 vs 新标准法资本对比柱状图。"""
    fig, ax = plt.subplots(figsize=(6, 5))
    labels = ["基本指标法 BIA", "新标准法 TSA"]
    values = [bia_capital, tsa_capital]
    colors = ["skyblue", "coral"]
    bars = ax.bar(labels, values, color=colors, width=0.5)
    ax.set_ylabel("操作风险资本（元）")
    ax.set_title("操作风险资本：基本指标法 vs 新标准法")
    for bar, value in zip(bars, values):
        ax.text(
            bar.get_x() + bar.get_width() / 2, bar.get_height(), f"{value:,.0f}", ha="center", va="bottom", fontsize=9
        )
    fig.tight_layout()
    fig.savefig(output_path, dpi=120)
    plt.close(fig)
    return output_path


def plot_kri_status(status_counts: dict[str, int], output_path: str) -> str:
    """KRI 状态构成饼图。"""
    fig, ax = plt.subplots(figsize=(6, 5))
    labels = ["正常", "预警", "超限"]
    values = [status_counts.get(label, 0) for label in labels]
    colors = ["#2ca02c", "#ff7f0e", "#d62728"]
    ax.pie(values, labels=labels, colors=colors, autopct="%1.1f%%", startangle=90)
    ax.set_title("KRI 指标状态构成")
    fig.tight_layout()
    fig.savefig(output_path, dpi=120)
    plt.close(fig)
    return output_path


def generate_all_charts(
    loss_amounts: list[float],
    risk_matrix,
    capital: dict[str, float],
    status_counts: dict[str, int],
    output_dir: str,
) -> dict[str, str]:
    """生成全量图表，返回 {名称: 文件路径}。

    参数:
        capital: 资本对比数据 {"bia": 基本指标法资本, "tsa": 新标准法资本}。
    """
    os.makedirs(output_dir, exist_ok=True)
    paths = {
        "loss_distribution": plot_loss_distribution(loss_amounts, os.path.join(output_dir, "loss_distribution.png")),
        "risk_heatmap": plot_risk_heatmap(risk_matrix, os.path.join(output_dir, "risk_heatmap.png")),
        "capital_comparison": plot_capital_comparison(
            capital["bia"], capital["tsa"], os.path.join(output_dir, "capital_comparison.png")
        ),
        "kri_status": plot_kri_status(status_counts, os.path.join(output_dir, "kri_status.png")),
    }
    logger.info("图表生成完成：%s", " / ".join(paths.keys()))
    return paths
