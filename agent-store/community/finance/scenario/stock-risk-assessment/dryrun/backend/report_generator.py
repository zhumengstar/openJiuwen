"""
报告生成模块
支持控制台结构化输出、Excel报告生成、matplotlib图表。
"""

import logging
from datetime import datetime, timezone
from pathlib import Path

import pandas as pd

logger = logging.getLogger(__name__)


def generate_console_report(
    capm_result: dict,
    risk_decomp: dict,
    score: dict,
    advice: dict,
    rolling_summary: dict | None = None,
) -> str:
    """
    生成控制台结构化评估报告

    返回:
        str: 格式化的报告文本
    """
    lines = []
    sep = "=" * 60

    lines.append(sep)
    lines.append("          股票组合风险评估报告")
    lines.append(f"          生成时间: {datetime.now(tz=timezone.utc).astimezone().strftime('%Y-%m-%d %H:%M:%S')}")
    lines.append(sep)
    lines.append("")

    # 核心指标
    lines.append("【核心风险收益指标】")
    alpha_pct = capm_result["alpha"] * 100
    lines.append(f"  年化 Alpha (超额收益): {capm_result['alpha']:.4f} ({alpha_pct:.2f}%)")
    lines.append(f"  Beta (市场风险敞口):  {capm_result['beta']:.4f}")
    r2_val = capm_result.get("r_squared")
    lines.append(f"  R² (拟合优度):         {r2_val:.4f}" if r2_val is not None else "  R²: N/A")
    lines.append(f"  Alpha 统计显著:        {'是' if capm_result.get('alpha_significant') else '否'}")
    lines.append(f"  Beta 统计显著:         {'是' if capm_result.get('beta_significant') else '否'}")
    lines.append(f"  回归方法:              {capm_result.get('regression_method', 'N/A')}")
    lines.append(f"  有效观测数:            {capm_result.get('n_observations', 'N/A')}")
    lines.append("")

    # 风险拆解
    lines.append("【风险拆解（年化）】")
    tv = risk_decomp["total_volatility"]
    lines.append(f"  总风险 (波动率):       {tv:.4f} ({tv * 100:.2f}%)")
    sv = risk_decomp["systematic_volatility"]
    sr = risk_decomp["systematic_ratio"]
    lines.append(f"  系统性风险:            {sv:.4f} ({sr * 100:.1f}%)")
    iv = risk_decomp["idiosyncratic_volatility"]
    ir = risk_decomp["idiosyncratic_ratio"]
    lines.append(f"  非系统性风险:          {iv:.4f} ({ir * 100:.1f}%)")
    mv = risk_decomp["market_volatility"]
    lines.append(f"  市场基准波动率:        {mv:.4f} ({mv * 100:.2f}%)")
    lines.append("")

    # 组合评分
    lines.append("【组合合理性评分】")
    lines.append(f"  总分:                  {score['total_score']}/100")
    lines.append(f"  评级:                  {score['rating']}")
    lines.append(f"  评级说明:              {score['rating_description']}")
    lines.append(f"  Alpha 得分:            {score['alpha_score']}/50")
    lines.append(f"  Beta 得分:             {score['beta_score']}/30")
    lines.append(f"  风险稳定性得分:        {score['risk_stability_score']}/20")
    lines.append("")

    # 调仓建议
    lines.append("【智能调仓建议】")
    lines.append(f"  核心诊断: {advice.get('diagnosis', 'N/A')}")
    if advice.get("scenarios"):
        for s in advice["scenarios"]:
            lines.append(f"  ◆ {s['title']} [{s['score_impact']}]: {s['description']}")
    if advice.get("warnings"):
        lines.append("  警告:")
        for w in advice["warnings"]:
            lines.append(f"    ⚠ {w}")

    strategies = advice.get("strategies", {})
    for strat_name, strat_label in [("conservative", "保守策略"), ("moderate", "稳健策略"), ("aggressive", "进取策略")]:
        items = strategies.get(strat_name, [])
        if items:
            lines.append(f"  [{strat_label}]")
            for item in items:
                lines.append(f"    → {item}")
    lines.append("")

    # 滚动窗口汇总
    if rolling_summary:
        lines.append("【滚动窗口汇总】")
        lines.append(f"  Beta 均值:             {rolling_summary.get('beta_mean', 'N/A')}")
        lines.append(f"  Beta 最新值:           {rolling_summary.get('beta_latest', 'N/A')}")
        lines.append(f"  Beta 趋势:             {rolling_summary.get('beta_trend', 'N/A')}")
        lines.append(f"  Beta 稳定性:           {rolling_summary.get('beta_stability', 'N/A')}")
        lines.append(f"  Alpha 均值:            {rolling_summary.get('alpha_mean', 'N/A')}")
        lines.append(f"  R² 均值:               {rolling_summary.get('r_squared_mean', 'N/A')}")
        lines.append("")

    lines.append(sep)
    lines.append("  免责声明: 本报告仅供研究参考，不构成投资建议。")
    lines.append(sep)

    return "\n".join(lines)


def generate_excel_report(
    capm_result: dict,
    risk_decomp: dict,
    score: dict,
    advice: dict,
    rolling_df: pd.DataFrame | None = None,
) -> str:
    """
    生成 Excel 格式评估报告

    返回:
        str: 生成的文件路径
    """
    try:
        import openpyxl
        from openpyxl.styles import Alignment, Border, Font, PatternFill, Side
        from openpyxl.utils.dataframe import dataframe_to_rows
    except ImportError as e:
        raise ImportError("需要安装 openpyxl: pip install openpyxl") from e

    cache_dir = Path(__file__).parent.parent / "cache"
    cache_dir.mkdir(exist_ok=True)
    timestamp = datetime.now(tz=timezone.utc).astimezone().strftime("%Y%m%d_%H%M%S")
    output_path = str(cache_dir / f"portfolio_report_{timestamp}.xlsx")

    wb = openpyxl.Workbook()

    # 样式定义
    header_font = Font(name="微软雅黑", size=14, bold=True, color="FFFFFF")
    header_fill = PatternFill(start_color="2F5496", end_color="2F5496", fill_type="solid")
    subheader_font = Font(name="微软雅黑", size=11, bold=True)
    normal_font = Font(name="微软雅黑", size=10)
    warn_font = Font(name="微软雅黑", size=10, color="CC0000")
    thin_border = Border(
        left=Side(style="thin"), right=Side(style="thin"), top=Side(style="thin"), bottom=Side(style="thin")
    )

    def style_header_row(ws, row, ncols, font=header_font, fill=header_fill):
        for col in range(1, ncols + 1):
            cell = ws.cell(row=row, column=col)
            cell.font = font
            cell.fill = fill
            cell.alignment = Alignment(horizontal="center", vertical="center")

    # ---------- Sheet 1: 评估概览 ----------
    ws1 = wb.active
    ws1.title = "评估概览"

    # 标题
    ws1.merge_cells("A1:D1")
    ws1.cell(row=1, column=1, value="股票组合风险评估报告")
    ws1.cell(row=1, column=1).font = Font(name="微软雅黑", size=16, bold=True, color="2F5496")

    ws1.merge_cells("A2:D2")
    ws1.cell(
        row=2, column=1, value=f"生成时间: {datetime.now(tz=timezone.utc).astimezone().strftime('%Y-%m-%d %H:%M:%S')}"
    )

    # 核心指标
    row = 4
    ws1.merge_cells(f"A{row}:D{row}")
    ws1.cell(row=row, column=1, value="核心风险收益指标")
    style_header_row(ws1, row, 4)
    row += 1

    metrics = [
        ("年化 Alpha", f"{capm_result['alpha']:.4f} ({capm_result['alpha'] * 100:.2f}%)"),
        ("Beta 系数", f"{capm_result['beta']:.4f}"),
        ("R² 拟合优度", f"{capm_result.get('r_squared', 0):.4f}"),
        ("Alpha t统计量", f"{capm_result.get('alpha_t_stat', 0):.4f}"),
        ("Alpha p值", f"{capm_result.get('alpha_p_value', 0):.6f}"),
        ("Beta t统计量", f"{capm_result.get('beta_t_stat', 0):.4f}"),
        ("Beta p值", f"{capm_result.get('beta_p_value', 0):.6f}"),
        ("D-W统计量", f"{capm_result.get('dw_statistic', 0):.4f}"),
        ("回归方法", capm_result.get("regression_method", "N/A")),
        ("有效观测数", str(capm_result.get("n_observations", "N/A"))),
    ]
    for label, value in metrics:
        ws1.cell(row=row, column=1, value=label).font = subheader_font
        ws1.merge_cells(f"B{row}:D{row}")
        ws1.cell(row=row, column=2, value=value).font = normal_font
        row += 1

    # 风险拆解
    row += 1
    ws1.merge_cells(f"A{row}:D{row}")
    ws1.cell(row=row, column=1, value="风险拆解（年化）")
    style_header_row(ws1, row, 4)
    row += 1

    risk_metrics = [
        ("总风险", f"{risk_decomp['total_volatility']:.4f} ({risk_decomp['total_volatility'] * 100:.2f}%)"),
        ("系统性风险", f"{risk_decomp['systematic_volatility']:.4f} ({risk_decomp['systematic_ratio'] * 100:.1f}%)"),
        (
            "非系统性风险",
            f"{risk_decomp['idiosyncratic_volatility']:.4f} ({risk_decomp['idiosyncratic_ratio'] * 100:.1f}%)",
        ),
        ("市场基准波动率", f"{risk_decomp['market_volatility']:.4f}"),
    ]
    for label, value in risk_metrics:
        ws1.cell(row=row, column=1, value=label).font = subheader_font
        ws1.merge_cells(f"B{row}:D{row}")
        ws1.cell(row=row, column=2, value=value).font = normal_font
        row += 1

    # 评分
    row += 1
    ws1.merge_cells(f"A{row}:D{row}")
    ws1.cell(row=row, column=1, value="组合合理性评分")
    style_header_row(ws1, row, 4)
    row += 1

    if score["total_score"] >= 80:
        score_color = "008000"
    elif score["total_score"] >= 60:
        score_color = "CC6600"
    else:
        score_color = "CC0000"
    score_font = Font(name="微软雅黑", size=14, bold=True, color=score_color)
    rating_font = Font(name="微软雅黑", size=11, bold=True, color=score_color)
    ws1.cell(row=row, column=1, value="总分").font = subheader_font
    ws1.cell(row=row, column=2, value=f"{score['total_score']}/100").font = score_font
    ws1.cell(row=row, column=3, value=f"评级: {score['rating']}").font = rating_font
    row += 1

    score_details = [
        ("Alpha 得分", f"{score['alpha_score']}/50"),
        ("Beta 得分", f"{score['beta_score']}/30"),
        ("风险稳定性得分", f"{score['risk_stability_score']}/20"),
        ("评级说明", score.get("rating_description", "")),
    ]
    for label, value in score_details:
        ws1.cell(row=row, column=1, value=label).font = subheader_font
        ws1.merge_cells(f"B{row}:D{row}")
        ws1.cell(row=row, column=2, value=value).font = normal_font
        row += 1

    # ---------- Sheet 2: 调仓建议 ----------
    ws2 = wb.create_sheet("调仓建议")
    row = 1
    ws2.merge_cells("A1:C1")
    ws2.cell(row=1, column=1, value="智能调仓建议")
    style_header_row(ws2, 1, 3)
    row = 3

    ws2.cell(row=row, column=1, value="核心诊断:").font = subheader_font
    ws2.merge_cells(f"B{row}:C{row}")
    ws2.cell(row=row, column=2, value=advice.get("diagnosis", "")).font = normal_font
    row += 2

    for strat_key, strat_name in [("conservative", "保守策略"), ("moderate", "稳健策略"), ("aggressive", "进取策略")]:
        ws2.cell(row=row, column=1, value=strat_name).font = Font(name="微软雅黑", size=12, bold=True, color="2F5496")
        row += 1
        for item in advice.get("strategies", {}).get(strat_key, []):
            ws2.cell(row=row, column=1, value="→").font = normal_font
            ws2.merge_cells(f"B{row}:C{row}")
            ws2.cell(row=row, column=2, value=item).font = normal_font
            row += 1
        row += 1

    # ---------- Sheet 3: 滚动窗口数据 ----------
    if rolling_df is not None and not rolling_df.empty:
        ws3 = wb.create_sheet("滚动窗口")
        for r_idx, row_data in enumerate(dataframe_to_rows(rolling_df.round(4), index=True, header=True), 1):
            for c_idx, value in enumerate(row_data, 1):
                cell = ws3.cell(row=r_idx, column=c_idx, value=value)
                if r_idx == 1:
                    cell.font = Font(name="微软雅黑", size=10, bold=True, color="FFFFFF")
                    cell.fill = PatternFill(start_color="2F5496", end_color="2F5496", fill_type="solid")
                    cell.alignment = Alignment(horizontal="center")

        # 设置列宽
        ws3.column_dimensions["A"].width = 14
        for col_letter in ["B", "C", "D", "E", "F", "G", "H"]:
            ws3.column_dimensions[col_letter].width = 14

    # 设置 Sheet1 列宽
    ws1.column_dimensions["A"].width = 22
    ws1.column_dimensions["B"].width = 25
    ws1.column_dimensions["C"].width = 20
    ws1.column_dimensions["D"].width = 20

    wb.save(output_path)
    logger.info(f"Excel报告已生成: {output_path}")
    return output_path


def generate_risk_chart(
    rolling_df: pd.DataFrame,
    output_path: str | None = None,
) -> str:
    """
    生成风险评估图表（Beta滚动曲线 + 风险分布）

    参数:
        rolling_df: rolling_capm 输出DataFrame
        output_path: 输出PNG路径

    返回:
        str: 图表文件路径
    """
    try:
        import matplotlib

        matplotlib.use("Agg")  # 非GUI后端
        import matplotlib.dates as mdates
        import matplotlib.pyplot as plt
    except ImportError as e:
        raise ImportError("需要安装 matplotlib: pip install matplotlib") from e

    # 设置中文字体
    plt.rcParams["font.sans-serif"] = ["SimHei", "Microsoft YaHei", "DejaVu Sans"]
    plt.rcParams["axes.unicode_minus"] = False

    if output_path is None:
        cache_dir = Path(__file__).parent.parent / "cache"
        cache_dir.mkdir(exist_ok=True)
        timestamp = datetime.now(tz=timezone.utc).astimezone().strftime("%Y%m%d_%H%M%S")
        output_path = str(cache_dir / f"risk_chart_{timestamp}.png")

    fig, axes = plt.subplots(2, 2, figsize=(14, 10))
    fig.suptitle("股票组合风险评估图表", fontsize=16, fontweight="bold")

    # 子图1: Beta 滚动曲线
    ax1 = axes[0, 0]
    ax1.plot(rolling_df.index, rolling_df["beta"], color="#2F5496", linewidth=1.5, label="Beta")
    ax1.axhline(y=1.0, color="gray", linestyle="--", alpha=0.7, label="Beta=1 (市场同步)")
    ax1.axhline(y=0.8, color="green", linestyle=":", alpha=0.5)
    ax1.axhline(y=1.2, color="orange", linestyle=":", alpha=0.5)
    ax1.fill_between(rolling_df.index, 0.8, 1.2, alpha=0.1, color="green", label="合理区间")
    ax1.set_title("滚动Beta曲线")
    ax1.set_ylabel("Beta")
    ax1.legend(loc="best", fontsize=8)
    ax1.grid(alpha=0.3)

    # 子图2: Alpha 滚动曲线
    ax2 = axes[0, 1]
    alpha_positive = rolling_df["alpha"].copy()
    alpha_negative = rolling_df["alpha"].copy()
    alpha_positive[alpha_positive < 0] = 0
    alpha_negative[alpha_negative > 0] = 0
    ax2.fill_between(rolling_df.index, 0, alpha_positive, color="green", alpha=0.3, label="正Alpha")
    ax2.fill_between(rolling_df.index, alpha_negative, 0, color="red", alpha=0.3, label="负Alpha")
    ax2.plot(rolling_df.index, rolling_df["alpha"], color="#2F5496", linewidth=1.5)
    ax2.axhline(y=0, color="black", linestyle="-", alpha=0.5)
    ax2.set_title("滚动Alpha曲线 (年化)")
    ax2.set_ylabel("Alpha")
    ax2.legend(loc="best", fontsize=8)
    ax2.grid(alpha=0.3)

    # 子图3: R² 滚动曲线
    ax3 = axes[1, 0]
    ax3.plot(rolling_df.index, rolling_df["r_squared"], color="#CC6600", linewidth=1.5)
    ax3.fill_between(rolling_df.index, 0, rolling_df["r_squared"], alpha=0.2, color="#CC6600")
    ax3.set_title("滚动R²曲线")
    ax3.set_ylabel("R²")
    ax3.set_ylim(0, 1)
    ax3.grid(alpha=0.3)

    # 子图4: Beta 分布直方图
    ax4 = axes[1, 1]
    ax4.hist(rolling_df["beta"], bins=30, color="#2F5496", alpha=0.7, edgecolor="white")
    beta_mean = rolling_df["beta"].mean()
    ax4.axvline(x=beta_mean, color="red", linestyle="--", linewidth=1.5, label=f"均值={beta_mean:.3f}")
    ax4.axvline(x=1.0, color="gray", linestyle=":", linewidth=1, label="Beta=1")
    ax4.set_title("Beta分布直方图")
    ax4.set_xlabel("Beta")
    ax4.set_ylabel("频次")
    ax4.legend(loc="best", fontsize=8)
    ax4.grid(alpha=0.3)

    plt.tight_layout()
    fig.savefig(output_path, dpi=150, bbox_inches="tight")
    plt.close(fig)

    logger.info(f"风险图表已生成: {output_path}")
    return output_path
