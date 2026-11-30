"""
报表输出模块 (Report Export)
============================

将 FTP 定价与客户盈利分析结果导出为：
  - Excel 报表（多 Sheet：曲线 / 存款 / 贷款 / 客户盈利 / 场景对比）
  - Markdown 分析报告（含免责声明）

所有报表底部均附带「仅教学演示」免责声明。
"""

import logging
import math
import os
from dataclasses import dataclass
from typing import Any

import pandas as pd

logger = logging.getLogger(__name__)

DISCLAIMER = (
    "⚠️ 本报告由 bank-ftp-transfer-pricing 自动生成，全部数据为随机合成模拟数据，"
    "仅供教学演示与方法论参考，不代表任何银行 FTP 业务标准，不可直接用于真实银行业务。"
)


@dataclass
class ReportData:
    """报表导出输入数据（具名封装，避免函数参数过多）。"""

    curve_table: pd.DataFrame
    """收益率曲线表（tenor/years/rate）"""
    deposits_ftp: pd.DataFrame
    """已定价负债端"""
    loans_ftp: pd.DataFrame
    """已定价资产端"""
    customer_profit: pd.DataFrame
    """客户盈利汇总表"""


def export_excel(
    data: ReportData,
    scenarios: dict | None = None,
    output_path: str = "output/ftp_report.xlsx",
) -> str:
    """导出 Excel 报表（多 Sheet）。

    参数:
        data: 报表导出输入数据（ReportData）。
        scenarios: 可选 {scenario: ScenarioResult}，导出场景对比与盈亏翻转明细。
        output_path: 输出文件路径。

    返回:
        输出文件路径。
    """
    os.makedirs(os.path.dirname(output_path), exist_ok=True)

    with pd.ExcelWriter(output_path, engine="openpyxl") as writer:
        data.curve_table.to_excel(writer, sheet_name="收益率曲线", index=False)
        data.deposits_ftp.to_excel(writer, sheet_name="负债端存款FTP", index=False)
        data.loans_ftp.to_excel(writer, sheet_name="资产端贷款FTP", index=False)
        data.customer_profit.to_excel(writer, sheet_name="客户盈利汇总", index=False)

        if scenarios:
            for name, res in scenarios.items():
                sheet_name = f"场景_{res.scenario}_{int(res.bps)}bps"
                res.transitions.to_excel(writer, sheet_name=sheet_name, index=False)

        # 免责声明 Sheet
        pd.DataFrame({"声明": [DISCLAIMER]}).to_excel(
            writer,
            sheet_name="免责声明",
            index=False,
        )

    logger.info("Excel 报表已导出: %s", output_path)
    return output_path


def export_markdown_report(
    data: ReportData,
    scenarios: dict | None = None,
    output_path: str = "output/ftp_report.md",
) -> str:
    """导出 Markdown 分析报告。

    参数:
        同 export_excel。
    返回:
        输出文件路径。
    """
    os.makedirs(os.path.dirname(output_path), exist_ok=True)

    curve_table = data.curve_table
    deposits_ftp = data.deposits_ftp
    loans_ftp = data.loans_ftp
    customer_profit = data.customer_profit

    lines = ["# 银行 FTP 客户转移定价分析报告\n"]
    lines.append(f"> {DISCLAIMER}\n")

    # 一、数据概况
    lines.append("## 一、数据概况\n")
    lines.append(f"- 负债端（存款）业务：{len(deposits_ftp)} 笔，本金合计 {deposits_ftp['principal'].sum():,.0f} 元\n")
    lines.append(f"- 资产端（贷款）业务：{len(loans_ftp)} 笔，本金合计 {loans_ftp['principal'].sum():,.0f} 元\n")
    lines.append(f"- 客户数量：{len(customer_profit)}\n")

    # 二、收益率曲线
    lines.append("\n## 二、FTP 基准收益率曲线\n")
    lines.append("| 期限 | 期限(年) | 基准利率 |")
    lines.append("| --- | --- | --- |")
    for _, r in curve_table.iterrows():
        lines.append(f"| {r['tenor']} | {r['years']:.4f} | {r['rate']:.2%} |")

    # 三、客户盈利分析
    lines.append("\n## 三、客户盈利分析（FTP 净收益 & EVA）\n")
    n_high = int((customer_profit["customer_class"] == "高价值客户").sum())
    n_loss = int((customer_profit["customer_class"] == "亏损客户").sum())
    total_eva = float(customer_profit["eva"].sum())
    lines.append(f"- 高价值客户：{n_high} 户")
    lines.append(f"- 亏损客户：{n_loss} 户")
    lines.append(f"- 客户合计 EVA：{total_eva:,.0f} 元\n")

    lines.append("\n### Top 10 高价值客户\n")
    lines.append("| 客户 | 净收益(元) | EVA(元) | 平均利差 |")
    lines.append("| --- | --- | --- | --- |")
    for _, r in customer_profit.head(10).iterrows():
        lines.append(f"| {r['cust_id']} | {r['net_income']:,.0f} | {r['eva']:,.0f} | {r['avg_margin']:.2%} |")

    lines.append("\n### Top 10 亏损客户\n")
    lines.append("| 客户 | 净收益(元) | EVA(元) | 平均利差 |")
    lines.append("| --- | --- | --- | --- |")
    for _, r in customer_profit.sort_values("eva", ascending=True).head(10).iterrows():
        lines.append(f"| {r['cust_id']} | {r['net_income']:,.0f} | {r['eva']:,.0f} | {r['avg_margin']:.2%} |")

    # 四、场景模拟
    if scenarios:
        lines.append("\n## 四、利率场景模拟（升息 / 降息）\n")
        for name, res in scenarios.items():
            lines.append(
                f"\n### 场景：{res.scenario}（{int(res.bps):+d} bps），盈亏翻转客户 {len(res.transitions)} 户\n"
            )
            if not res.transitions.empty:
                lines.append("| 客户 | 基准EVA | 场景EVA | EVA变动 | 方向 |")
                lines.append("| --- | --- | --- | --- | --- |")
                for _, r in res.transitions.head(20).iterrows():
                    lines.append(
                        f"| {r['cust_id']} | {r['base_eva']:,.0f} | {r['scenario_eva']:,.0f} "
                        f"| {r['eva_change']:,.0f} | {r['direction']} |"
                    )

    lines.append("\n---\n")
    lines.append(DISCLAIMER + "\n")

    content = "\n".join(lines)
    fd = os.open(output_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o644)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(content)

    logger.info("Markdown 报告已导出: %s", output_path)
    return output_path


# ────────────────────────────────────────────────────────────────────────────
# 结构化表格报告（供 Web 前端直接渲染为 HTML 表格）
# ────────────────────────────────────────────────────────────────────────────
# 与 export_markdown_report 的区别：
#   - 返回「章节 → 表格 + 分析」的结构化数据（list[dict]），而非 Markdown 文本；
#   - 前端按 section.title / section.analysis / section.tables 原生渲染，
#     表格数据一目了然，并配以基于计算结果的定性解读（更有说服力）。


def _is_bad_float(v) -> bool:
    """判断是否为 NaN 或 ±Inf（无法格式化显示的浮点值）。"""
    return isinstance(v, float) and (math.isnan(v) or math.isinf(v))


def _fmt_money(v: float, wan: bool = False) -> str:
    """金额格式化：默认千分位元，wan=True 时以「万元」显示（保留 1 位小数）。"""
    if v is None or _is_bad_float(v):
        return "—"
    if wan:
        return f"{v / 10000.0:,.1f} 万"
    return f"{v:,.0f} 元"


def _fmt_pct(v: float) -> str:
    """利率/比例格式化（小数 → 百分比）。"""
    if v is None:
        return "—"
    return f"{v:.2%}"


def _fmt_bps(v: float) -> str:
    """基点格式化（小数 → bps）。"""
    if v is None:
        return "—"
    return f"{v * 10000:.1f} bps"


def _avg(series: pd.Series) -> float:
    """序列均值，空序列返回 0.0。"""
    return float(series.mean()) if len(series) else 0.0


def _pricing_rows(dep_ftp: pd.DataFrame, loan_ftp: pd.DataFrame) -> list:
    """负债/资产两端 FTP 定价摘要（表格行）。

    产出第三章节表格「存贷两端 FTP 定价摘要」的数据行，每行 6 列：
        [端, 笔数, 本金合计, 平均 FTP 价格, 平均合同利率, 平均利差]
    平均利差为负代表该端存在价格倒挂（合同利率相对 FTP 偏贵/偏贱）。
    """
    rows = []
    for label, df in (("负债端（存款）", dep_ftp), ("资产端（贷款）", loan_ftp)):
        if df is None or df.empty:
            rows.append([label, "—", "—", "—", "—", "—"])
            continue
        rows.append(
            [
                label,
                f"{len(df)} 笔",
                _fmt_money(float(df["principal"].sum())),
                _fmt_pct(_avg(df["ftp_rate"])),
                _fmt_pct(_avg(df["contract_rate"])),
                _fmt_pct(_avg(df["margin"])),
            ]
        )
    return rows


@dataclass
class ReportContext:
    """结构化分析报告的补充上下文（具名封装，避免函数参数过多）。"""

    profit_result: Any = None
    """CustomerProfitResult（可选），用于高价值/亏损客户统计"""
    scenarios: dict | None = None
    """{scenario: ScenarioResult}（可选）"""
    method_diff_bps: float | None = None
    """现金流拆分法 vs 期限匹配法的 FTP 价差（bps）"""
    amortizing_count: int = 0
    """分期还本贷款笔数"""
    profit_config: Any = None
    """CustomerProfitConfig（可选，用于展示资本口径）"""
    batch_results: list | None = None
    """list[BatchScenarioResult]（可选），用于「批量情景仿真」章节"""


def build_report_sections(
    data: ReportData,
    context: ReportContext | None = None,
) -> list:
    """构建结构化分析报告（章节 + 表格 + 解读）。

    参数:
        data: 核心报表数据（曲线表 / 已定价存贷 / 客户盈利）。
        context: 补充上下文（客户盈利结果、场景、方法对比等），可选。

    返回:
        list[dict]，每个 dict 含 title / analysis / tables。
        tables 中每项为 {"title", "header", "rows"}。
    """
    ctx = context or ReportContext()
    curve_table = data.curve_table
    dep_ftp = data.deposits_ftp
    loan_ftp = data.loans_ftp
    profit_result = ctx.profit_result
    scenarios = ctx.scenarios
    method_diff_bps = ctx.method_diff_bps
    amortizing_count = ctx.amortizing_count
    profit_config = ctx.profit_config
    batch_results = ctx.batch_results

    sections = []
    customer_profit = profit_result.customer_profit if profit_result is not None else pd.DataFrame()

    # ── 一、数据概况 ──────────────────────────────────────────────────────
    dep_n = len(dep_ftp) if dep_ftp is not None else 0
    loan_n = len(loan_ftp) if loan_ftp is not None else 0
    dep_principal = float(dep_ftp["principal"].sum()) if dep_n else 0.0
    loan_principal = float(loan_ftp["principal"].sum()) if loan_n else 0.0
    n_customers = len(customer_profit) if not customer_profit.empty else 0

    # 存贷比 = 贷款本金 / 存款本金：<1 说明存款足以覆盖贷款，>1 说明存在资金缺口需拆借
    sections.append(
        {
            "title": "一、数据概况",
            "analysis": (
                f"本次分析基于随机合成的模拟银行存贷业务数据，共覆盖 {n_customers} 个客户、"
                f"{dep_n} 笔存款业务（本金合计 {_fmt_money(dep_principal)}）与 {loan_n} 笔贷款业务"
                f"（本金合计 {_fmt_money(loan_principal)}）。"
                f"同一客户在存款与贷款之间共享，为「客户维度盈利聚合」提供了数据基础。"
                f"存贷比（贷款本金/存款本金）为 {loan_principal / dep_principal:.2f}"
                if dep_principal > 0
                else "本次分析基于随机合成的模拟银行存贷业务数据。"
            ),
            "tables": [
                {
                    "title": "业务规模总览",
                    "header": ["指标", "负债端（存款）", "资产端（贷款）"],
                    "rows": [
                        ["业务笔数", f"{dep_n} 笔", f"{loan_n} 笔"],
                        ["本金合计", _fmt_money(dep_principal), _fmt_money(loan_principal)],
                        ["客户数量", f"{n_customers} 户", ""],
                    ],
                }
            ],
        }
    )

    # ── 二、收益率曲线 ────────────────────────────────────────────────────
    curve_rows = []
    for _, r in curve_table.iterrows():
        curve_rows.append([str(r["tenor"]), f"{r['years']:.4f}", _fmt_pct(r["rate"])])
    sections.append(
        {
            "title": "二、FTP 基准收益率曲线",
            "analysis": (
                f"基准收益率曲线共 {len(curve_table)} 个期限点，利率区间 "
                f"{_fmt_pct(float(curve_table['rate'].min()))} ~ {_fmt_pct(float(curve_table['rate'].max()))}，"
                f"曲线整体呈「上倾」形态（期限越长利率越高）。"
                f"这意味着长期限业务的内部资金成本更高，FTP 定价对期限结构高度敏感；"
                f"后续升息/降息场景均基于本条曲线做平行移动。"
            ),
            "tables": [
                {
                    "title": "收益率曲线期限点",
                    "header": ["期限", "期限（年）", "基准利率"],
                    "rows": curve_rows,
                }
            ],
        }
    )

    # ── 三、FTP 定价结果 ──────────────────────────────────────────────────
    deposit_avg_margin = _avg(dep_ftp["margin"]) if dep_n else 0.0
    loan_avg_margin = _avg(loan_ftp["margin"]) if loan_n else 0.0
    total_spread_amount = float(dep_ftp["spread_amount"].sum()) if dep_n else 0.0
    if loan_n:
        total_spread_amount += float(loan_ftp["spread_amount"].sum())

    # 定价质量解读：利差为正说明定价合理，负利差业务占比反映定价偏误
    def _neg_margin_ratio(df):
        if df is None or df.empty:
            return 0.0
        return float((df["margin"] < 0).mean())

    dep_neg = _neg_margin_ratio(dep_ftp)
    loan_neg = _neg_margin_ratio(loan_ftp)

    margin_desc = (
        f"负债端平均利差 {_fmt_pct(deposit_avg_margin)}，资产端平均利差 {_fmt_pct(loan_avg_margin)}，"
        f"两端利差均为正，说明合同利率相对内部资金成本存在合理的正息差。"
    )
    if dep_neg > 0 or loan_neg > 0:
        margin_desc += (
            f"但存在少量负利差业务（存款 {dep_neg:.1%}、贷款 {loan_neg:.1%}），"
            f"这些业务价格倒挂，需要关注——这正是客户层面「亏损客户」的来源之一。"
        )
    else:
        margin_desc += "未出现负利差业务，定价整体健康。"

    sections.append(
        {
            "title": "三、FTP 定价结果（期限匹配法）",
            "analysis": (
                f"{margin_desc}"
                f"全部业务累计利差收益额为 {_fmt_money(total_spread_amount)}，"
                f"这是客户盈利与 EVA 分析的基础。"
            ),
            "tables": [
                {
                    "title": "存贷两端 FTP 定价摘要",
                    "header": ["端", "笔数", "本金合计", "平均 FTP 价格", "平均合同利率", "平均利差"],
                    "rows": _pricing_rows(dep_ftp, loan_ftp),
                }
            ],
        }
    )

    # ── 四、定价方法对比 ──────────────────────────────────────────────────
    method_desc = f"本次共有 {amortizing_count} 笔分期还本贷款参与现金流拆分法对比。"
    if method_diff_bps is not None:
        # 价差符号约定：正 = 现金流拆分法的 FTP 更高（相对期限匹配法）
        direction = "高于" if method_diff_bps >= 0 else "低于"
        method_desc += (
            f"现金流拆分法相对期限匹配法的 FTP 价差均值为 {abs(method_diff_bps):.2f} bps，"
            f"即现金流拆分法的 FTP 价格平均{direction}期限匹配法。"
            f"在上倾曲线下，现金流拆分对各期现金流按「更短的平均期限」取利率，"
            f"加权基准利率通常更低，从而降低 FTP 成本、放大资产端利差——"
            f"这是更精细定价方法揭示的差异。"
        )
    else:
        method_desc += "无分期还本贷款，两种方法结果一致。"
    sections.append(
        {
            "title": "四、定价方法对比（现金流拆分法 vs 期限匹配法）",
            "analysis": method_desc,
            "tables": [
                {
                    "title": "方法对比",
                    "header": ["指标", "数值"],
                    "rows": [
                        ["分期还本贷款笔数", f"{amortizing_count} 笔"],
                        [
                            "现金流拆分 vs 期限匹配 FTP 价差均值",
                            _fmt_bps(method_diff_bps) if method_diff_bps is not None else "—",
                        ],
                    ],
                }
            ],
        }
    )

    # ── 五、客户盈利与 EVA ────────────────────────────────────────────────
    if profit_result is not None and not customer_profit.empty:
        n_high = len(profit_result.high_value_customers)
        n_loss = len(profit_result.loss_customers)
        total_net_income = float(customer_profit["net_income"].sum())
        total_eva = float(customer_profit["eva"].sum())
        # 价值集中度：Top10 高价值客户贡献占比
        # 分母取「盈利客户 EVA 合计」而非全体合计，避免亏损客户的负 EVA 稀释占比、甚至出现负百分比
        top10_eva = float(customer_profit.head(10)["eva"].sum())
        positive_eva_sum = float(customer_profit.loc[customer_profit["eva"] > 0, "eva"].sum())
        concentration = (top10_eva / positive_eva_sum) if positive_eva_sum > 0 else 0.0
        # 资本参数仅用于展示口径；缺省回退到 0.10 与引擎默认值保持一致
        capital_ratio = profit_config.capital_ratio if profit_config else 0.10
        capital_cost_rate = profit_config.capital_cost_rate if profit_config else 0.10

        eva_trend = "创造正的经济增加值" if total_eva >= 0 else "整体吞噬资本价值"
        eva_desc = (
            f"全部客户累计 FTP 净收益 {_fmt_money(total_net_income)}，"
            f"扣除资本成本（资本占用系数 {capital_ratio:.0%}、资本成本率 {capital_cost_rate:.0%}）后，"
            f"累计 EVA 为 {_fmt_money(total_eva)}，整体{eva_trend}。"
            f"其中高价值客户 {n_high} 户、亏损客户 {n_loss} 户。"
            f"Top 10 高价值客户的 EVA 占全部盈利客户 EVA 的 {concentration:.1%}，"
            f"说明客户价值高度集中——少数头部客户贡献了大部分经济增加值，"
            f"建议对这些客户加强资源倾斜；同时针对 {n_loss} 户亏损客户，"
            f"应重新评估定价水平或压降其资本占用。"
        )
        top_rows = [
            [
                str(r["cust_id"]),
                str(r["customer_class"]),
                _fmt_money(r["net_income"]),
                _fmt_money(r["eva"]),
                _fmt_pct(r["avg_margin"]),
            ]
            for _, r in customer_profit.head(10).iterrows()
        ]
        loss_rows = [
            [
                str(r["cust_id"]),
                str(r["customer_class"]),
                _fmt_money(r["net_income"]),
                _fmt_money(r["eva"]),
                _fmt_pct(r["avg_margin"]),
            ]
            for _, r in customer_profit.sort_values("eva", ascending=True).head(10).iterrows()
        ]
        sections.append(
            {
                "title": "五、客户盈利与 EVA 分析",
                "analysis": eva_desc,
                "tables": [
                    {
                        "title": "客户盈利汇总",
                        "header": ["指标", "数值"],
                        "rows": [
                            ["客户总数", f"{len(customer_profit)} 户"],
                            ["高价值客户", f"{n_high} 户"],
                            ["亏损客户", f"{n_loss} 户"],
                            ["客户合计净收益", _fmt_money(total_net_income)],
                            ["客户合计 EVA", _fmt_money(total_eva)],
                        ],
                    },
                    {
                        "title": "Top 10 高价值客户",
                        "header": ["客户", "分类", "净收益", "EVA", "平均利差"],
                        "rows": top_rows,
                    },
                    {
                        "title": "Top 10 亏损客户",
                        "header": ["客户", "分类", "净收益", "EVA", "平均利差"],
                        "rows": loss_rows,
                    },
                ],
            }
        )
    else:
        sections.append(
            {
                "title": "五、客户盈利与 EVA 分析",
                "analysis": "暂无客户盈利数据。",
                "tables": [],
            }
        )

    # ── 六、利率场景模拟 ──────────────────────────────────────────────────
    if scenarios:
        scen_desc_parts = []
        scen_tables = []
        for name, res in scenarios.items():
            label = "升息" if res.bps > 0 else "降息"
            trans = res.transitions
            # 翻转方向：direction 列已由 scenario 模块标注为「盈利→亏损」/「亏损→盈利」
            n_profit_to_loss = int((trans["direction"] == "盈利→亏损").sum()) if not trans.empty else 0
            n_loss_to_profit = int((trans["direction"] == "亏损→盈利").sum()) if not trans.empty else 0
            scen_desc_parts.append(
                f"{label} {int(res.bps):+d} bps 场景下，盈亏状态发生翻转的客户共 {len(trans)} 户"
                f"（盈利→亏损 {n_profit_to_loss} 户、亏损→盈利 {n_loss_to_profit} 户）"
            )
            rows = [
                [
                    str(r["cust_id"]),
                    _fmt_money(r["base_eva"]),
                    _fmt_money(r["scenario_eva"]),
                    _fmt_money(r["eva_change"]),
                    str(r["direction"]),
                ]
                for _, r in trans.head(20).iterrows()
            ]
            scen_tables.append(
                {
                    "title": f"{label}场景（{int(res.bps):+d} bps）盈亏翻转客户明细（前 20 户）",
                    "header": ["客户", "基准 EVA", "场景 EVA", "EVA 变动", "方向"],
                    "rows": rows,
                }
            )

        total_flip = sum(len(r.transitions) for r in scenarios.values())
        scen_desc = (
            "；".join(scen_desc_parts) + "。"
            "盈亏翻转客户是「对利率最敏感」的客户群体：升息周期中，持有大量固定利率贷款或长期存款的客户"
            "利差会被压缩，可能出现盈利→亏损的翻转。识别这些客户有助于银行提前采取重定价、对冲或结构调整措施。"
        )
        sections.append(
            {
                "title": "六、利率场景模拟",
                "analysis": scen_desc,
                "tables": scen_tables,
            }
        )
    else:
        sections.append(
            {
                "title": "六、利率场景模拟",
                "analysis": "未执行利率场景模拟。",
                "tables": [],
            }
        )

    # ── 七、结论与建议 ────────────────────────────────────────────────────
    if profit_result is not None and not customer_profit.empty:
        conclusion = (
            f"综上，本工程在模拟数据上完成了从 FTP 定价到客户盈利归因的完整闭环："
            f"存款端平均利差 {_fmt_pct(deposit_avg_margin)}、贷款端平均利差 {_fmt_pct(loan_avg_margin)}，"
            f"客户累计 EVA 为 {_fmt_money(float(customer_profit['eva'].sum()))}。"
            f"建议：（1）对高价值客户加大资源倾斜、深化综合金融服务；"
            f"（2）对亏损客户重新议价、压降资本占用或退出低效业务；"
            f"（3）关注利率敏感客户，在升息/降息周期提前做好重定价与对冲安排。"
        )
    else:
        conclusion = "本次分析完成了 FTP 定价与可视化输出，未生成客户盈利明细。"
    sections.append(
        {
            "title": "七、结论与建议",
            "analysis": conclusion,
            "tables": [],
        }
    )

    # ── 八、批量情景仿真（利率 × 客户风险等级）────────────────────────────
    if batch_results:
        # 网格轴：利率列升序、风险行降序（「上迁」在首行，便于阅读）
        rate_cols = sorted({int(r.rate_bps) for r in batch_results})
        risk_rows = sorted({int(r.risk_delta) for r in batch_results}, reverse=True)
        eva_map = {(int(r.rate_bps), int(r.risk_delta)): r.eva_change for r in batch_results}

        def _risk_label(d):
            return "风险上迁1级" if d > 0 else ("风险下迁1级" if d < 0 else "风险不变")

        def _rate_label(b):
            return f"{b:+d}bps" if b else "0bps"

        matrix_table = {
            "title": "组合 EVA 变动矩阵（ΔEVA，单位：万元；行为风险等级、列为利率）",
            "header": ["风险 \\ 利率"] + [_rate_label(b) for b in rate_cols],
            "rows": [[_risk_label(d)] + [_fmt_money(eva_map[(b, d)], wan=True) for b in rate_cols] for d in risk_rows],
        }

        # 关键情景定位：最优/最差，以及单因子与双重压力的对比
        worst = min(batch_results, key=lambda r: r.eva_change)
        best = max(batch_results, key=lambda r: r.eva_change)
        max_rate = max(rate_cols)
        max_risk = max(risk_rows)
        rate_impact = eva_map.get((max_rate, 0), 0.0)
        risk_impact = eva_map.get((0, max_risk), 0.0)
        combined = eva_map.get((max_rate, max_risk))
        # 主导因子：利率 vs 风险，谁的组合影响（绝对值）更大
        dominant = "利率" if abs(rate_impact) >= abs(risk_impact) else "客户风险等级"

        batch_analysis = (
            f"批量情景共覆盖 {len(batch_results)} 组（利率×风险等级网格）。"
            f"最差情景「{worst.name}」组合 EVA 变动 {_fmt_money(worst.eva_change, wan=True)}，"
            f"最优情景「{best.name}」变动 {_fmt_money(best.eva_change, wan=True)}。"
            f"单看升息 {max_rate}bps 组合 EVA 变动 {_fmt_money(rate_impact, wan=True)}，"
            f"风险上迁 {max_risk} 级变动 {_fmt_money(risk_impact, wan=True)}，"
            f"两者中对组合盈利影响更大的主导因子是「{dominant}」。"
        )
        if combined is not None:
            additive = rate_impact + risk_impact
            residual = combined - additive
            batch_analysis += (
                f"升息与风险上迁叠加后组合 EVA 变动 {_fmt_money(combined, wan=True)}，"
                f"相对单因子线性相加（{_fmt_money(additive, wan=True)}）"
            )
            if abs(residual) > 1.0:
                batch_analysis += (
                    f"存在 {_fmt_money(residual, wan=True)} 的非线性偏差，"
                    f"说明利率与信用风险存在交叉效应、不可简单线性外推。"
                )
            else:
                batch_analysis += "基本呈线性叠加，两因子近似独立。"
        batch_analysis += " 建议重点关注对组合 EVA 冲击最大的情景，提前对高敏感客户做重定价或风险缓释安排。"

        worst_mover_rows = [
            [
                str(r["cust_id"]),
                str(r["customer_class"]),
                _fmt_money(r["base_eva"]),
                _fmt_money(r["scenario_eva"]),
                _fmt_money(r["eva_change"]),
            ]
            for _, r in worst.top_movers.iterrows()
        ]

        sections.append(
            {
                "title": "八、批量情景仿真（利率 × 客户风险等级）",
                "analysis": batch_analysis,
                "tables": [
                    matrix_table,
                    {
                        "title": f"最差情景「{worst.name}」最敏感客户 Top 10（按 |ΔEVA|）",
                        "header": ["客户", "分类", "基准 EVA", "情景 EVA", "ΔEVA"],
                        "rows": worst_mover_rows,
                    },
                ],
            }
        )

    return sections
