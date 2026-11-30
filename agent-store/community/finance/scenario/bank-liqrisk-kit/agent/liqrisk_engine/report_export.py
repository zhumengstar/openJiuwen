"""
报表导出模块 (Report Export)
===========================

将流动性风险计量结果汇总为三类输出：
  - 结构化表格章节（``list[dict]``，供前端渲染）；
  - Markdown 报告 / Excel 多 sheet 报表；
  - CSV / JSON 指标与缺口明细（对标监管报表格式，教学简化）。

⚠️ 重要声明：全部数据为模拟合成，仅供学习、研究、演示，
不可直接用于银行生产合规与监管报送。
"""

import json
import logging
import os
from dataclasses import dataclass

import pandas as pd

from .cashflow import CashflowResult
from .params import ENGINE_VERSION
from .ratios import MetricsResult
from .stress import StressTestResult
from .whatif import WhatIfResult

logger = logging.getLogger(__name__)


@dataclass
class ReportData:
    """计量结果汇总（报表输入）"""

    cashflow: CashflowResult
    """现金流分桶结果"""
    metrics: MetricsResult
    """全指标结果"""
    stress: StressTestResult | None = None
    """压力测试结果"""
    whatif: WhatIfResult | None = None
    """What-If 仿真结果"""
    data_summary: dict | None = None
    """模拟数据集摘要"""
    validate_issues: list[str] | None = None
    """数据校验问题清单"""


# ---------------------------------------------------------------------------
# 格式化工具
# ---------------------------------------------------------------------------
def _money(v) -> str:
    if v is None:
        return "—"
    return f"{v:,.2f} 元"


def _pct(v) -> str:
    if v is None or v == float("inf"):
        return "—"
    return f"{v:.2%}"


def _table(df: pd.DataFrame, max_rows: int = 20) -> list[list]:
    if df is None or df.empty:
        return []
    rows = []
    for idx, row in df.head(max_rows).iterrows():
        rows.append([str(idx)] + [_cell(v) for v in row.tolist()])
    return rows


def _cell(v):
    if isinstance(v, float):
        return round(v, 4)
    return v


def _ratio_value(v) -> float | None:
    return None if v == float("inf") else float(v)


# ---------------------------------------------------------------------------
# 结构化章节
# ---------------------------------------------------------------------------
def build_report_sections(data: ReportData) -> list[dict]:
    """构建结构化报表章节（8 章）。"""
    m = data.metrics
    cf = data.cashflow
    sections: list[dict] = []

    # 一、模拟数据与校验
    ds = data.data_summary or {}
    issues = data.validate_issues or []
    sections.append(
        {
            "title": "一、模拟数据与校验",
            "rows": [
                ["计量基准日", ds.get("as_of_date", "—")],
                [
                    "资产 / 负债 / 表外笔数",
                    f"{ds.get('n_assets', 0)} / {ds.get('n_liabilities', 0)} / {ds.get('n_off_balance', 0)}",
                ],
                ["资产总额（折 CNY）", _money(ds.get("total_assets_cny"))],
                ["负债+权益总额（折 CNY）", _money(ds.get("total_liabilities_cny"))],
                ["表外名义金额（折 CNY）", _money(ds.get("off_balance_notional_cny"))],
                ["数据校验", "通过" if not issues else f"{len(issues)} 项问题"],
            ],
        }
    )

    # 二、现金流分桶与流动性缺口
    cs = cf.summary()
    sections.append(
        {
            "title": "二、现金流分桶与流动性缺口（本外币合并，折 CNY）",
            "rows": [
                ["现金流入合计", _money(cs["total_inflow"])],
                ["现金流出合计", _money(cs["total_outflow"])],
                ["缺口合计", _money(cs["total_gap"])],
                ["最低累计缺口", _money(cs["min_cumulative_gap"])],
                ["累计缺口首次转负桶", cs["first_negative_bucket"] or "无"],
            ],
            "tables": [
                {
                    "caption": "现金流缺口表",
                    "columns": ["时间桶"] + list(cf.overall.columns),
                    "rows": _table(cf.overall),
                }
            ],
        }
    )

    # 三、LCR
    lcr = m.lcr
    sections.append(
        {
            "title": "三、流动性覆盖率 LCR",
            "rows": [
                ["LCR", _pct(_ratio_value(lcr.lcr))],
                ["监管阈值", _pct(lcr.threshold)],
                ["状态", "告警" if lcr.breached else "正常"],
                ["HQLA（分子）", _money(lcr.hqla)],
                ["现金流出（30 天）", _money(lcr.outflow)],
                ["现金流入（封顶前 / 封顶后）", f"{_money(lcr.inflow)} / {_money(lcr.inflow_capped)}"],
                ["流入封顶（75%）", "已触发" if lcr.inflow_cap_applied else "未触发"],
                ["净现金流出 NCOF（分母）", _money(lcr.ncof)],
            ],
            "tables": [
                {
                    "caption": "HQLA 分层明细（剔除已质押，执行上限扣减）",
                    "columns": ["层级"] + list(lcr.hqla_detail.columns),
                    "rows": _table(lcr.hqla_detail),
                },
                {
                    "caption": "现金流出明细",
                    "columns": ["类别"] + list(lcr.outflow_detail.columns),
                    "rows": _table(lcr.outflow_detail),
                },
                {
                    "caption": "现金流入明细",
                    "columns": ["类别"] + list(lcr.inflow_detail.columns),
                    "rows": _table(lcr.inflow_detail),
                },
            ],
        }
    )

    # 四、NSFR
    nsfr = m.nsfr
    sections.append(
        {
            "title": "四、净稳定资金比例 NSFR",
            "rows": [
                ["NSFR", _pct(_ratio_value(nsfr.nsfr))],
                ["监管阈值", _pct(nsfr.threshold)],
                ["状态", "告警" if nsfr.breached else "正常"],
                ["可用稳定资金 ASF（分子）", _money(nsfr.asf)],
                ["所需稳定资金 RSF（分母）", _money(nsfr.rsf)],
            ],
            "tables": [
                {
                    "caption": "ASF 明细",
                    "columns": ["类别"] + list(nsfr.asf_detail.columns),
                    "rows": _table(nsfr.asf_detail),
                },
                {
                    "caption": "RSF 明细",
                    "columns": ["类别"] + list(nsfr.rsf_detail.columns),
                    "rows": _table(nsfr.rsf_detail),
                },
            ],
        }
    )

    # 五、辅助监管指标与告警
    sections.append(
        {
            "title": "五、辅助监管指标与告警",
            "rows": [
                [
                    "流动性比例",
                    f"{_pct(_ratio_value(m.liquidity_ratio.value))}（阈值 {_pct(m.liquidity_ratio.threshold)}）",
                ],
                ["流动性匹配率", f"{_pct(_ratio_value(m.match_ratio.value))}（阈值 {_pct(m.match_ratio.threshold)}）"],
                [
                    "优质流动性资产充足率",
                    f"{_pct(_ratio_value(m.hqla_adequacy.value))}（阈值 {_pct(m.hqla_adequacy.threshold)}）",
                ],
                ["告警指标数", str(len(m.alerts))],
            ],
            "tables": [
                {
                    "caption": "告警明细（低于监管阈值）",
                    "columns": list(m.alerts.columns) if not m.alerts.empty else ["—"],
                    # alerts 的 RangeIndex 为行号无业务含义，不带索引列（与 columns 对齐）
                    "rows": (
                        [[_cell(v) for v in row.tolist()] for _, row in m.alerts.head(20).iterrows()]
                        if not m.alerts.empty
                        else [["无告警"]]
                    ),
                }
            ],
        }
    )

    # 六、压力测试
    if data.stress is not None:
        st = data.stress
        summary = st.summary()
        sections.append(
            {
                "title": "六、压力测试（轻度/中度/重度 × 三类情景）",
                "rows": [
                    ["基期 LCR", _pct(_ratio_value(st.baseline_lcr))],
                    [
                        "基期生存周期",
                        f"{summary['baseline_survival_days']} 天"
                        if summary["baseline_survival_days"] is not None
                        else "全桶存活",
                    ],
                    ["最不利情景", summary["worst_scenario"] or "—"],
                    ["最不利情景压力后 LCR", _pct(_ratio_value(summary["worst_stressed_lcr"]))],
                    [
                        "最不利情景生存周期",
                        f"{summary['worst_survival_days']} 天"
                        if summary["worst_survival_days"] is not None
                        else "全桶存活",
                    ],
                ],
                "tables": [
                    {
                        "caption": "全情景压力结果",
                        "columns": list(st.scenarios.columns),
                        "rows": [list(r) for r in st.scenarios.itertuples(index=False)],
                    }
                ],
            }
        )

    # 七、What-If 仿真
    if data.whatif is not None:
        wf = data.whatif
        sections.append(
            {
                "title": "七、What-If 仿真（事前分析）",
                "rows": [
                    ["仿真动作", "；".join(wf.action_descriptions) or "—"],
                    ["LCR 变化", f"{_pct(_ratio_value(wf.before['lcr']))} → {_pct(_ratio_value(wf.after['lcr']))}"],
                    ["NSFR 变化", f"{_pct(_ratio_value(wf.before['nsfr']))} → {_pct(_ratio_value(wf.after['nsfr']))}"],
                    [
                        "流动性比例变化",
                        f"{_pct(_ratio_value(wf.before['liquidity_ratio']))} → "
                        f"{_pct(_ratio_value(wf.after['liquidity_ratio']))}",
                    ],
                ],
            }
        )

    # 八、合规声明
    sections.append(
        {
            "title": "八、合规声明与版本信息",
            "rows": [
                ["参数版本", m.lcr.param_version or "—"],
                ["引擎版本", ENGINE_VERSION],
                ["声明", "全部数据为模拟合成，监管系数为教学示意值，仅供学习演示，不可直接用于银行生产合规与监管报送"],
            ],
        }
    )
    return sections


# ---------------------------------------------------------------------------
# Markdown / Excel / CSV / JSON
# ---------------------------------------------------------------------------
def export_markdown_report(data: ReportData, output_path: str) -> str:
    """导出 Markdown 报告，返回文件路径。"""
    sections = build_report_sections(data)
    lines = [
        "# 流动性风险计量报告",
        "",
        "> ⚠️ 本报告全部数据为模拟合成，监管系数为教学示意值，"
        "仅供学习、研究、演示，不可直接用于银行生产合规与监管报送。",
        "",
    ]
    for sec in sections:
        lines.append(f"## {sec['title']}")
        lines.append("")
        if sec.get("rows"):
            lines.append("| 项目 | 值 |")
            lines.append("|------|------|")
            for row in sec["rows"]:
                lines.append(f"| {row[0]} | {row[1]} |")
            lines.append("")
        for table in sec.get("tables", []):
            lines.append(f"**{table['caption']}**")
            lines.append("")
            cols = table["columns"]
            lines.append("| " + " | ".join(str(c) for c in cols) + " |")
            lines.append("|" + "------|" * len(cols))
            for row in table["rows"]:
                lines.append("| " + " | ".join(str(c) for c in row) + " |")
            lines.append("")

    os.makedirs(os.path.dirname(os.path.abspath(output_path)), exist_ok=True)
    with open(output_path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    return output_path


def export_excel(data: ReportData, output_path: str) -> str:
    """导出 Excel 多 sheet 报表（对标监管报表格式，教学简化），返回文件路径。"""
    os.makedirs(os.path.dirname(os.path.abspath(output_path)), exist_ok=True)
    m = data.metrics
    sheets = {
        "缺口表": data.cashflow.overall.reset_index().rename(columns={"index": "时间桶"}),
        "LCR_HQLA明细": m.lcr.hqla_detail,
        "LCR_流出明细": m.lcr.outflow_detail,
        "LCR_流入明细": m.lcr.inflow_detail,
        "NSFR_ASF明细": m.nsfr.asf_detail,
        "NSFR_RSF明细": m.nsfr.rsf_detail,
        "告警明细": m.alerts,
    }
    if data.stress is not None:
        sheets["压力测试"] = data.stress.scenarios
    with pd.ExcelWriter(output_path, engine="openpyxl") as writer:
        for name, df in sheets.items():
            if df is not None and not df.empty:
                df.to_excel(writer, sheet_name=name, index=False)
    return output_path


def export_results_csv(
    data: ReportData,
    output_dir: str,
) -> dict[str, str]:
    """导出指标与缺口 CSV 报表（对标监管报表格式，教学简化），返回文件路径。"""
    os.makedirs(output_dir, exist_ok=True)
    m = data.metrics
    metrics_row = {
        "指标": ["流动性覆盖率", "净稳定资金比例", "流动性比例", "流动性匹配率", "优质流动性资产充足率"],
        "值": [
            _ratio_value(m.lcr.lcr),
            _ratio_value(m.nsfr.nsfr),
            _ratio_value(m.liquidity_ratio.value),
            _ratio_value(m.match_ratio.value),
            _ratio_value(m.hqla_adequacy.value),
        ],
        "监管阈值": [
            m.lcr.threshold,
            m.nsfr.threshold,
            m.liquidity_ratio.threshold,
            m.match_ratio.threshold,
            m.hqla_adequacy.threshold,
        ],
        "状态": [
            "告警" if m.lcr.breached else "正常",
            "告警" if m.nsfr.breached else "正常",
            "告警" if m.liquidity_ratio.breached else "正常",
            "告警" if m.match_ratio.breached else "正常",
            "告警" if m.hqla_adequacy.breached else "正常",
        ],
    }
    paths = {
        "metrics": os.path.join(output_dir, "regulatory_metrics.csv"),
        "gap": os.path.join(output_dir, "cashflow_gap.csv"),
        "alerts": os.path.join(output_dir, "alerts.csv"),
    }
    pd.DataFrame(metrics_row).to_csv(paths["metrics"], index=False, encoding="utf-8-sig")
    data.cashflow.overall.reset_index().rename(columns={"index": "bucket"}).to_csv(
        paths["gap"], index=False, encoding="utf-8-sig"
    )
    (
        m.alerts if not m.alerts.empty else pd.DataFrame({"indicator": [], "value": [], "threshold": [], "status": []})
    ).to_csv(paths["alerts"], index=False, encoding="utf-8-sig")
    return paths


def export_metrics_json(data: ReportData, output_path: str) -> str:
    """导出指标汇总 JSON（含参数/引擎版本，审计复现用），返回文件路径。"""
    m = data.metrics
    payload = {
        "param_version": m.lcr.param_version,
        "engine_version": ENGINE_VERSION,
        "metrics": m.summary(),
        "cashflow": data.cashflow.summary(),
        "stress": data.stress.summary() if data.stress else None,
        "whatif": data.whatif.summary() if data.whatif else None,
    }

    def _default(obj):
        if isinstance(obj, float) and (obj != obj or obj in (float("inf"), float("-inf"))):
            return None
        return str(obj)

    os.makedirs(os.path.dirname(os.path.abspath(output_path)), exist_ok=True)
    with open(output_path, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False, indent=2, default=_default)
    return output_path
