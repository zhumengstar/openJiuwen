"""
可视化模块 (Visualizer)
========================

FTP 全流程图表，每张图对应一个分析维度：

  1. 收益率曲线图        — 基准 / 升息 / 降息三条曲线的形态对比
  2. 客户盈利分布直方图   — 客户 EVA 分布，正负分别着色
  3. Top 盈利 / 亏损客户图 — 横向条形图，识别高价值与亏损客户

所有图表使用 matplotlib 渲染为 PNG（非交互式后端 Agg）。
"""

import logging
import os

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import pandas as pd

logger = logging.getLogger(__name__)


def _setup_cjk_font():
    """配置中文字体，避免图表中文乱码。

    优先使用系统常见中文字体；若系统均无，回退默认字体（中文可能显示为方框，
    但脚本不报错，便于跨平台运行）。
    """
    from matplotlib import font_manager

    candidates = [
        "Microsoft YaHei",
        "SimHei",
        "SimSun",
        "PingFang SC",
        "Noto Sans CJK SC",
        "WenQuanYi Micro Hei",
        "Arial Unicode MS",
    ]
    available = {f.name for f in font_manager.fontManager.ttflist}
    for name in candidates:
        if name in available:
            plt.rcParams["font.sans-serif"] = [name]
            logger.info("图表中文字体: %s", name)
            break
    plt.rcParams["axes.unicode_minus"] = False


_setup_cjk_font()

plt.rcParams.update(
    {
        "figure.dpi": 150,
        "savefig.dpi": 150,
        "font.size": 11,
        "axes.titlesize": 14,
        "axes.labelsize": 12,
        "legend.fontsize": 10,
        "figure.figsize": (12, 6),
    }
)

# 盈亏配色
POSITIVE_COLOR = "#2E86AB"
NEGATIVE_COLOR = "#E63946"


def _ensure_dir(output_dir: str) -> str:
    os.makedirs(output_dir, exist_ok=True)
    return output_dir


def plot_yield_curves(
    curves: list,
    output_dir: str = "output",
) -> str:
    """绘制收益率曲线（可多场景叠加）。

    参数:
        curves: YieldCurve 列表（如 [基准, 升息, 降息]）。
        output_dir: 输出目录。

    返回:
        图片文件路径。
    """
    _ensure_dir(output_dir)
    fig, ax = plt.subplots(figsize=(10, 6))

    colors = {"base": "#2E86AB", "up": "#E63946", "down": "#2A9D8F"}
    for curve in curves:
        color = colors.get(curve.scenario, "#555555")
        label = {"base": "基准", "up": "升息", "down": "降息"}.get(curve.scenario, curve.scenario)
        ax.plot(curve.tenors, curve.rates, marker="o", linewidth=2, color=color, label=f"{label} ({curve.scenario})")
        for t, r in zip(curve.tenors, curve.rates):
            ax.annotate(f"{r:.2%}", (t, r), fontsize=8, xytext=(3, 4), textcoords="offset points")

    ax.set_xlabel("期限（年）")
    ax.set_ylabel("内部资金基准利率")
    ax.set_title("FTP 基准收益率曲线（含场景扰动）")
    ax.grid(True, alpha=0.3)
    ax.legend(loc="lower right")
    ax.yaxis.set_major_formatter(matplotlib.ticker.FuncFormatter(lambda y, _: f"{y:.2%}"))

    fig.tight_layout()
    path = os.path.join(output_dir, "yield_curve.png")
    fig.savefig(path, bbox_inches="tight")
    plt.close(fig)
    logger.info("收益率曲线图已保存: %s", path)
    return path


def plot_customer_profit_distribution(
    customer_profit: pd.DataFrame,
    output_dir: str = "output",
) -> str:
    """绘制客户 EVA 分布直方图（正负分别着色）。

    参数:
        customer_profit: 客户盈利汇总表（含 eva 列）。
        output_dir: 输出目录。

    返回:
        图片文件路径。
    """
    _ensure_dir(output_dir)
    fig, ax = plt.subplots(figsize=(10, 6))

    eva = customer_profit["eva"].values
    bins = 40
    ax.hist(eva[eva >= 0], bins=bins, alpha=0.75, color=POSITIVE_COLOR, label=f"盈利客户 (n={(eva >= 0).sum()})")
    ax.hist(eva[eva < 0], bins=bins, alpha=0.75, color=NEGATIVE_COLOR, label=f"亏损客户 (n={(eva < 0).sum()})")
    ax.axvline(0, color="black", linewidth=0.8, linestyle="--")

    ax.set_xlabel("客户 EVA（元）")
    ax.set_ylabel("客户数量")
    ax.set_title("客户盈利分布（EVA 直方图）")
    ax.legend(loc="upper right")
    ax.grid(True, alpha=0.3)

    fig.tight_layout()
    path = os.path.join(output_dir, "customer_profit_distribution.png")
    fig.savefig(path, bbox_inches="tight")
    plt.close(fig)
    logger.info("客户盈利分布图已保存: %s", path)
    return path


def plot_top_customers(
    customer_profit: pd.DataFrame,
    top_n: int = 10,
    output_dir: str = "output",
) -> str:
    """绘制 Top 盈利 / Top 亏损客户横向条形图。

    参数:
        customer_profit: 客户盈利汇总表。
        top_n: 各展示前 N 名。
        output_dir: 输出目录。

    返回:
        图片文件路径。
    """
    _ensure_dir(output_dir)
    df = customer_profit.sort_values("eva", ascending=False)
    # 高价值客户升序排列、亏损客户降序排列，使 barh 自上而下展示“最靠前”的客户
    top = df.head(top_n).sort_values("eva", ascending=True)
    bottom = df.tail(top_n).sort_values("eva", ascending=False)

    fig, axes = plt.subplots(1, 2, figsize=(14, 6))

    axes[0].barh(top["cust_id"], top["eva"], color=POSITIVE_COLOR)
    axes[0].set_title(f"Top {top_n} 高价值客户")
    axes[0].set_xlabel("EVA（元）")

    axes[1].barh(bottom["cust_id"], bottom["eva"], color=NEGATIVE_COLOR)
    axes[1].set_title(f"Top {top_n} 亏损客户")
    axes[1].set_xlabel("EVA（元）")

    for ax in axes:
        ax.grid(True, alpha=0.3, axis="x")

    fig.suptitle("客户 FTP 净收益排名", fontsize=16, y=1.02)
    fig.tight_layout()
    path = os.path.join(output_dir, "top_customers.png")
    fig.savefig(path, bbox_inches="tight")
    plt.close(fig)
    logger.info("客户排名图已保存: %s", path)
    return path


def generate_all_charts(
    curves: list,
    customer_profit: pd.DataFrame,
    output_dir: str = "output",
    top_n: int = 10,
) -> dict:
    """一键生成全部 FTP 图表。

    返回:
        {图表名: 文件路径} 字典。
    """
    _ensure_dir(output_dir)
    return {
        "yield_curve": plot_yield_curves(curves, output_dir),
        "profit_distribution": plot_customer_profit_distribution(customer_profit, output_dir),
        "top_customers": plot_top_customers(customer_profit, top_n, output_dir),
    }
