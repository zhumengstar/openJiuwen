"""
操作风险计量报表导出模块 (Report Export)
========================================

将操作风险计量的各环节结果汇总为三类输出：

  - 结构化表格章节（list[dict]，供 Web 前端直接渲染为 HTML 表格）
  - Markdown 分析报告（人读文本）
  - Excel 报表（多 sheet）

报表覆盖 8 个环节：损失数据收集 → RCSA → KRI → 情景分析 → 基本指标法 →
新标准法 → 实验扩展（非监管）→ 资本对比与合规声明。

⚠️ 重要声明：报表中的全部数据均为模拟合成，仅用于学习演示，不可直接用于银行生产合规。
"""

import logging
import os
from dataclasses import dataclass

import pandas as pd

from .capital import BiaResult, TsaResult
from .experimental import AnomalyResult
from .kri import KriResult
from .ldc import LossDataStats
from .rcsa import RcsaResult
from .scenario_analysis import ScenarioAnalysisResult

logger = logging.getLogger(__name__)


@dataclass
class ReportData:
    """操作风险计量报表所需的全部结果数据"""

    loss_stats: LossDataStats
    """损失数据收集结果"""
    rcsa: RcsaResult
    """RCSA 结果"""
    kri: KriResult
    """KRI 结果"""
    scenario: ScenarioAnalysisResult
    """情景分析结果"""
    bia: BiaResult
    """基本指标法结果"""
    tsa: TsaResult
    """新标准法结果"""
    logistic: dict | None = None
    """Logistic 评分结果（实验扩展）"""
    anomaly: AnomalyResult | None = None
    """异常检测结果（实验扩展）"""


def _money(v: float | None) -> str:
    """金额格式化（千分位 + 元），None → 「—」。"""
    if v is None:
        return "—"
    return f"{v:,.2f} 元"


def _pct(v: float | None) -> str:
    """小数 → 百分比（2 位），None → 「—」。"""
    if v is None:
        return "—"
    return f"{v:.2%}"


def _table(df: pd.DataFrame, columns: list[str], max_rows: int = 20) -> dict:
    """DataFrame → 表格 dict（含 caption 由调用方补充）。"""
    view = df.head(max_rows)
    rows = [[_cell(v) for v in row] for row in view.to_numpy().tolist()]
    return {"columns": columns, "rows": rows}


def _cell(v) -> object:
    """单元格值归一化：float 保留 2 位，其余原样。"""
    if isinstance(v, float):
        return round(v, 2)
    return v


def build_report_sections(data: ReportData) -> list[dict]:
    """构建结构化报表章节（前端直接渲染为 HTML 表格）。"""
    sections: list[dict] = []

    # ── 一、损失数据收集 ──
    ldc = data.loss_stats
    sections.append(
        {
            "title": "一、损失数据收集（LDC）",
            "rows": [
                ["损失事件笔数", f"{ldc.total_events} 笔"],
                ["损失总额", _money(ldc.total_loss)],
                ["净损失总额（损失−追回）", _money(ldc.total_net_loss)],
                ["99.9% 分位严重度", _money(ldc.severity_stats.get("p999"))],
                ["最大单笔损失", _money(ldc.severity_stats.get("max"))],
            ],
            "tables": [
                {
                    "caption": "按业务条线聚合",
                    **_table(
                        ldc.by_biz_line,
                        ["业务条线", "笔数", "损失总额", "净损失", "均值", "最大值"],
                    ),
                },
                {
                    "caption": "按事件类型聚合",
                    **_table(
                        ldc.by_event_type,
                        ["事件类型", "笔数", "损失总额", "净损失", "均值", "最大值"],
                    ),
                },
                {
                    "caption": "Top 大额损失事件",
                    **_table(
                        ldc.top_events[["event_id", "biz_line", "event_type", "loss_amount", "recovery_amount"]],
                        ["事件ID", "业务条线", "事件类型", "损失金额", "追回金额"],
                        10,
                    ),
                },
            ],
        }
    )

    # ── 二、RCSA ──
    rcsa = data.rcsa
    matrix_rows = []
    for inherent in range(1, 6):
        matrix_rows.append(
            [
                f"固有 {inherent}",
            ]
            + [int(rcsa.risk_matrix.loc[inherent, residual]) for residual in range(1, 6)]
        )
    sections.append(
        {
            "title": "二、风险与控制自评估（RCSA）",
            "rows": [
                ["评估记录数", f"{len(rcsa.assessments)} 条"],
                ["评估单元数", f"{rcsa.assessments['unit_id'].nunique()} 个"],
                ["高风险单元数（残余≥4）", f"{rcsa.high_risk_units['unit_id'].nunique()} 个"],
                ["平均残余风险等级", f"{rcsa.avg_residual:.2f}"],
            ],
            "tables": [
                {
                    "caption": "固有风险 × 残余风险 计数矩阵",
                    "columns": ["固有风险"] + [f"残余{i}" for i in range(1, 6)],
                    "rows": matrix_rows,
                },
                {
                    "caption": "高风险单元明细",
                    **_table(
                        rcsa.high_risk_units,
                        ["评估单元", "业务条线", "风险类别", "固有风险", "控制有效性", "残余风险"],
                        10,
                    ),
                },
            ],
        }
    )

    # ── 三、KRI ──
    kri = data.kri
    sc = kri.status_counts
    sections.append(
        {
            "title": "三、关键风险指标（KRI）",
            "rows": [
                ["指标总数", f"{kri.indicators['kri_id'].nunique()} 条"],
                ["正常 / 预警 / 超限", f"{sc.get('正常', 0)} / {sc.get('预警', 0)} / {sc.get('超限', 0)}"],
                ["违规指标数（预警+超限）", f"{len(kri.breached)} 条"],
            ],
            "tables": [
                {
                    "caption": "违规指标明细",
                    **_table(
                        kri.breached[
                            ["kri_id", "name", "biz_line", "value", "threshold_warning", "threshold_critical", "status"]
                        ],
                        ["指标ID", "名称", "业务条线", "当前值", "预警阈值", "严重阈值", "状态"],
                        20,
                    ),
                },
            ],
        }
    )

    # ── 四、情景分析 ──
    scen = data.scenario
    scen_table = _table(
        pd.DataFrame(
            [
                {
                    "name": r.name,
                    "frequency": r.frequency,
                    "expected_loss": r.expected_loss,
                    "value_at_risk": r.value_at_risk,
                    "unexpected_loss": r.unexpected_loss,
                }
                for r in scen.scenarios
            ]
        ),
        ["情景名称", "频率", "预期损失EL", "在险价值VaR", "非预期损失UL"],
        20,
    )
    sections.append(
        {
            "title": "四、情景分析（蒙特卡洛）",
            "rows": [
                ["情景数量", f"{len(scen.scenarios)} 个"],
                ["组合预期损失 EL", _money(scen.total_expected_loss)],
                ["组合在险价值 VaR", _money(scen.total_var)],
                ["组合非预期损失 UL", _money(scen.total_unexpected_loss)],
            ],
            "tables": [{"caption": "逐情景损失分布", **scen_table}],
        }
    )

    # ── 五、基本指标法 ──
    bia = data.bia
    sections.append(
        {
            "title": "五、基本指标法（BIA）",
            "rows": [
                ["近三年毛收入", " / ".join(_money(g) for g in bia.gross_incomes)],
                ["正毛收入均值", _money(bia.summary()["avg_positive_income"])],
                ["计量系数 α", _pct(bia.alpha)],
                ["操作风险资本 K_BIA", _money(bia.capital)],
            ],
            "tables": [],
        }
    )

    # ── 六、新标准法 ──
    tsa = data.tsa
    sections.append(
        {
            "title": "六、新标准法（TSA）",
            "rows": [
                ["利息、租赁和分红部分 ILDC", _money(tsa.ildc)],
                ["服务部分 SC", _money(tsa.sc)],
                ["金融部分 FC", _money(tsa.fc)],
                ["业务指标 BI = ILDC+SC+FC", _money(tsa.bi)],
                ["业务指标组成部分 BIC", _money(tsa.bic)],
                ["BIC 分档", tsa.bic_bucket],
                ["损失组成部分 LC", _money(tsa.lc)],
                ["内部损失乘数 ILM", f"{tsa.ilm:.4f}"],
                ["操作风险资本 ORC = BIC×ILM", _money(tsa.orc)],
            ],
            "tables": [],
        }
    )

    # ── 七、实验扩展（非监管）──
    rows_seven = []
    tables_seven = []
    if data.logistic:
        rows_seven.append(["Logistic 训练集准确率", f"{data.logistic['accuracy']:.2%}"])
        rows_seven.append(["重大损失判定阈值", _money(data.logistic.get("threshold"))])
        tables_seven.append(
            {
                "caption": "严重度关联权重 Top（正=更易重大损失）",
                **_table(
                    pd.DataFrame(data.logistic.get("top_features", [])),
                    ["特征", "权重"],
                    10,
                ),
            }
        )
    if data.anomaly:
        rows_seven.append(["异常检测方法", data.anomaly.method])
        rows_seven.append(["异常阈值区间", f"[{_money(data.anomaly.lower)}, {_money(data.anomaly.upper)}]"])
        rows_seven.append(["异常损失事件数", f"{data.anomaly.n_anomalies} 条"])
    sections.append(
        {
            "title": "七、实验扩展（非监管，仅供学习）",
            "rows": rows_seven or [["说明", "本环节为实验性扩展方法，不能替代监管资本计量"]],
            "tables": tables_seven,
        }
    )

    # ── 八、资本对比与合规声明 ──
    sections.append(
        {
            "title": "八、资本对比与合规声明",
            "rows": [
                ["基本指标法资本", _money(bia.capital)],
                ["新标准法资本", _money(tsa.orc)],
                ["两种方法差异", _money(tsa.orc - bia.capital)],
                ["合规声明", "全部数据为模拟合成，仅用于学习研究演示，不可直接用于银行生产合规"],
            ],
            "tables": [],
        }
    )

    return sections


def export_markdown_report(data: ReportData, output_path: str) -> str:
    """导出 Markdown 分析报告，返回文件路径。"""
    sections = build_report_sections(data)
    lines: list[str] = []
    lines.append("# 操作风险计量分析报告（bank-oprisk-kit）")
    lines.append("")
    lines.append("> ⚠️ 本报告全部数据为模拟合成，仅用于学习演示，不可直接用于银行生产合规。")
    lines.append("")

    for sec in sections:
        lines.append(f"## {sec['title']}")
        lines.append("")
        if sec.get("rows"):
            lines.append("| 项目 | 值 |")
            lines.append("|------|-----|")
            for label, value in sec["rows"]:
                lines.append(f"| {label} | {value} |")
            lines.append("")
        for table in sec.get("tables", []):
            if table.get("caption"):
                lines.append(f"**{table['caption']}**")
                lines.append("")
            cols = table.get("columns", [])
            if cols:
                lines.append("| " + " | ".join(str(c) for c in cols) + " |")
                lines.append("|" + "|".join(["---"] * len(cols)) + "|")
                for row in table.get("rows", []):
                    lines.append("| " + " | ".join(str(c) for c in row) + " |")
                lines.append("")

    text = "\n".join(lines)
    os.makedirs(os.path.dirname(output_path), exist_ok=True)
    with open(output_path, "w", encoding="utf-8") as f:
        f.write(text)
    logger.info("Markdown 报告已导出：%s", output_path)
    return output_path


def export_excel(data: ReportData, output_path: str) -> str:
    """导出 Excel 报表（每环节一个 sheet），返回文件路径。"""
    sheets = {
        "损失数据收集": data.loss_stats.by_biz_line,
        "损失按事件类型": data.loss_stats.by_event_type,
        "RCSA风险矩阵": data.rcsa.risk_matrix.reset_index().rename(columns={"index": "固有风险"}),
        "高风险单元": data.rcsa.high_risk_units,
        "违规KRI": data.kri.breached,
        "情景分析": pd.DataFrame(
            [
                {
                    "情景": r.name,
                    "频率": r.frequency,
                    "预期损失EL": r.expected_loss,
                    "在险价值VaR": r.value_at_risk,
                    "非预期损失UL": r.unexpected_loss,
                }
                for r in data.scenario.scenarios
            ]
        ),
        "资本汇总": pd.DataFrame(
            [
                {"方法": "基本指标法", "资本": data.bia.capital},
                {"方法": "新标准法", "资本": data.tsa.orc},
                {"项目": "BI", "值": data.tsa.bi},
                {"项目": "BIC", "值": data.tsa.bic},
                {"项目": "ILM", "值": data.tsa.ilm},
                {"项目": "LC", "值": data.tsa.lc},
            ]
        ),
    }
    os.makedirs(os.path.dirname(output_path), exist_ok=True)
    with pd.ExcelWriter(output_path, engine="openpyxl") as writer:
        for name, df in sheets.items():
            if df is not None and not df.empty:
                df.to_excel(writer, sheet_name=name, index=False)
    logger.info("Excel 报表已导出：%s", output_path)
    return output_path
