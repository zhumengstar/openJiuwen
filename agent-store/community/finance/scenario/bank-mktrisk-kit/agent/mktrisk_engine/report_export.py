"""
报表导出模块 (Report Export)
===========================

将市场风险计量结果汇总为三类输出：
  - 结构化表格章节（``list[dict]``，供前端渲染）；
  - Markdown 报告 / Excel 多 sheet 报表；
  - CSV / JSON 指标与资本明细（教学简化监管口径）。

⚠️ 重要声明：全部数据为模拟合成，仅供学习、研究、演示，
不可直接用于银行生产合规与监管报送。
"""

import json
import logging
import os
from dataclasses import dataclass

import pandas as pd

from .backtest import BacktestResult
from .exposure import ExposureResult, IrrbbResult
from .limits import LimitsResult
from .params import ENGINE_VERSION
from .standard import StandardCapitalResult
from .stress import StressTestResult
from .var import VarResult
from .whatif import WhatIfResult

logger = logging.getLogger(__name__)


@dataclass
class ReportData:
    """计量结果汇总（报表输入）"""

    exposure: ExposureResult
    """交易账户敞口"""
    irrbb: IrrbbResult
    """银行账户 IRRBB"""
    var: VarResult
    """VaR/sVaR 与监管资本"""
    standard: StandardCapitalResult
    """标准法资本"""
    stress: StressTestResult
    """压力测试"""
    backtest: BacktestResult
    """回测"""
    limits: LimitsResult
    """限额监测"""
    whatif: WhatIfResult | None = None
    """What-If 仿真（可空）"""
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


def _table(df: pd.DataFrame, max_rows: int = 30) -> list[list]:
    if df is None or df.empty:
        return []
    rows = []
    for _, row in df.head(max_rows).iterrows():
        rows.append([_cell(v) for v in row.tolist()])
    return rows


def _cell(v):
    if isinstance(v, float):
        return round(v, 4)
    return v


# ---------------------------------------------------------------------------
# 结构化章节
# ---------------------------------------------------------------------------
def build_report_sections(data: ReportData) -> list[dict]:
    """构建结构化报表章节。"""
    sections: list[dict] = []

    # 一、模拟数据与校验
    ds = data.data_summary or {}
    issues = data.validate_issues or []
    sections.append(
        {
            "title": "一、模拟数据与校验",
            "rows": [
                ["计量基准日", ds.get("as_of_date", "—")],
                ["交易账户 / 银行账户头寸笔数", f"{ds.get('n_trading', 0)} / {ds.get('n_banking', 0)}"],
                ["交易账户总市值（折 CNY）", _money(ds.get("trading_mv_cny"))],
                ["银行账户总余额（折 CNY）", _money(ds.get("banking_balance_cny"))],
                ["风险因子时序天数", f"{ds.get('n_factor_days', 0)} 天"],
                ["数据校验", "通过" if not issues else f"{len(issues)} 项问题"],
            ],
        }
    )

    # 二、交易账户敞口
    exp = data.exposure
    sections.append(
        {
            "title": "二、交易账户敞口计量（净敞口，折 CNY）",
            "rows": [
                ["利率净敞口", _money(exp.summary()["interest_rate"])],
                ["汇率净敞口", _money(exp.summary()["fx"])],
                ["股票净敞口", _money(exp.summary()["equity"])],
                ["商品净敞口", _money(exp.summary()["commodity"])],
                ["衍生品处理", "以 delta 映射底层风险因子（不直接使用名义本金）"],
            ],
            "tables": [
                {
                    "caption": "按风险因子的净敞口明细",
                    "columns": list(exp.by_factor.columns),
                    "rows": _table(exp.by_factor),
                },
            ],
        }
    )

    # 三、银行账户 IRRBB
    irrbb = data.irrbb
    sections.append(
        {
            "title": "三、银行账户利率风险 IRRBB",
            "rows": [
                ["NII 变动（利率冲击）", _money(irrbb.nii_impact)],
                ["EVE 变动（利率冲击）", _money(irrbb.eve_impact)],
                ["NII / EVE 冲击幅度", f"{irrbb.nii_shock_bp:.0f}bp / {irrbb.eve_shock_bp:.0f}bp"],
            ],
            "tables": [
                {
                    "caption": "重定价缺口表（资产 − 负债）",
                    "columns": ["时间桶"] + list(irrbb.gap_table.columns),
                    "rows": _table(irrbb.gap_table.reset_index()),
                }
            ],
        }
    )

    # 四、VaR / sVaR / 内部模型法资本
    var = data.var
    s = var.summary()
    sections.append(
        {
            "title": "四、风险价值 VaR / sVaR 与监管资本（内部模型法）",
            "rows": [
                ["置信水平 / 持有期", f"{var.confidence:.0%} / {var.holding_days} 天"],
                ["参数法 10d-VaR", _money(var.parametric["var_10d"])],
                ["历史模拟 10d-VaR", _money(var.historical["var_10d"])],
                ["蒙特卡洛 10d-VaR", _money(var.montecarlo["var_10d"])],
                ["监管口径当日 VaR（10d）", _money(var.var_today)],
                ["VaR 均值（近 60 日）", _money(var.var_avg)],
                ["sVaR（压力风险价值）", _money(var.svar_today)],
                ["sVaR 均值", _money(var.svar_avg)],
                ["sVaR 压力窗口位置", str(list(var.stress_window))],
                ["市场风险资本（内部模型法）", _money(var.capital)],
            ],
        }
    )

    # 五、标准法资本
    std = data.standard
    sections.append(
        {
            "title": "五、市场风险最低资本要求（标准法）",
            "rows": [
                ["利率风险资本", _money(std.interest_rate)],
                ["汇率风险资本", _money(std.fx)],
                ["股票风险资本", _money(std.equity)],
                ["商品风险资本", _money(std.commodity)],
                ["标准法资本合计", _money(std.total)],
            ],
            "tables": [
                {
                    "caption": "标准法资本分项",
                    "columns": list(std.detail.columns),
                    "rows": _table(std.detail),
                }
            ],
        }
    )

    # 六、压力测试
    st = data.stress
    ss = st.summary()
    sections.append(
        {
            "title": "六、压力测试",
            "rows": [
                ["情景数", f"{ss['n_scenarios']} 个"],
                ["市值损失最大情景", ss["worst_scenario"]],
                ["最大市值损失", _money(ss["worst_loss"])],
                ["击穿限额情景数", str(ss["n_breached"])],
            ],
            "tables": [
                {
                    "caption": "全情景压力结果（ΔMV / ΔNII / ΔEVE / 资本增幅）",
                    "columns": list(st.scenarios.columns),
                    "rows": [list(r) for r in st.scenarios.itertuples(index=False)],
                }
            ],
        }
    )

    # 七、回测与限额
    bt = data.backtest
    lm = data.limits
    sections.append(
        {
            "title": "七、VaR 回测与限额监测",
            "rows": [
                ["回测窗口 / 突破次数", f"{bt.horizon_days} 日 / {bt.n_exceptions} 次"],
                ["监管分区 / 附加乘数", f"{bt.zone} / +{bt.plus_factor:.2f}"],
                ["模型是否不被接受", "是（红区）" if bt.model_rejected else "否"],
                ["限额预警 / 超限数", f"{lm.n_warnings} / {lm.n_breaches}"],
            ],
            "tables": [
                {
                    "caption": "限额监测明细",
                    "columns": list(lm.table.columns),
                    "rows": _table(lm.table),
                }
            ],
        }
    )

    # 八、What-If 仿真
    if data.whatif is not None:
        wf = data.whatif
        sections.append(
            {
                "title": "八、What-If 仿真（事前分析）",
                "rows": [
                    ["仿真动作", "；".join(wf.action_descriptions) or "—"],
                    ["VaR 变化", f"{_money(wf.before['var_10d'])} → {_money(wf.after['var_10d'])}"],
                    ["内部模型法资本变化", f"{_money(wf.before['capital_im'])} → {_money(wf.after['capital_im'])}"],
                ],
            }
        )

    # 九、合规声明
    sections.append(
        {
            "title": "九、合规声明与版本信息",
            "rows": [
                ["参数版本", var.param_version or "—"],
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
        "# 市场风险计量报告",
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
    """导出 Excel 多 sheet 报表（教学简化监管报表），返回文件路径。"""
    os.makedirs(os.path.dirname(os.path.abspath(output_path)), exist_ok=True)
    sheets = {
        "敞口按因子": data.exposure.by_factor,
        "IRRBB缺口表": data.irrbb.gap_table.reset_index().rename(columns={"index": "bucket"}),
        "标准法资本": data.standard.detail,
        "压力测试": data.stress.scenarios,
        "限额监测": data.limits.table,
        "回测明细": data.backtest.exceptions_detail,
    }
    with pd.ExcelWriter(output_path, engine="openpyxl") as writer:
        for name, df in sheets.items():
            if df is not None and not df.empty:
                df.to_excel(writer, sheet_name=name[:31], index=False)
    return output_path


def export_results_csv(data: ReportData, output_dir: str) -> dict[str, str]:
    """导出指标与资本 CSV 报表，返回文件路径。"""
    os.makedirs(output_dir, exist_ok=True)
    vs = data.var.summary()
    ss = data.standard.summary()
    bt = data.backtest.summary()
    metrics_row = {
        "指标": [
            "参数法VaR_10d",
            "历史模拟VaR_10d",
            "蒙特卡洛VaR_10d",
            "VaR当日",
            "VaR均值",
            "sVaR当日",
            "内部模型法资本",
            "标准法-利率",
            "标准法-汇率",
            "标准法-股票",
            "标准法-商品",
            "标准法合计",
            "回测突破次数",
            "回测分区",
        ],
        "值": [
            vs["parametric_var_10d"],
            vs["historical_var_10d"],
            vs["montecarlo_var_10d"],
            vs["var_today"],
            vs["var_avg"],
            vs["svar_today"],
            vs["capital"],
            ss["interest_rate"],
            ss["fx"],
            ss["equity"],
            ss["commodity"],
            ss["total"],
            bt["n_exceptions"],
            bt["zone"],
        ],
    }
    paths = {
        "metrics": os.path.join(output_dir, "mktrisk_metrics.csv"),
        "exposures": os.path.join(output_dir, "exposures_by_factor.csv"),
        "irrbb_gap": os.path.join(output_dir, "irrbb_gap.csv"),
        "standard_capital": os.path.join(output_dir, "standard_capital.csv"),
        "stress": os.path.join(output_dir, "stress_scenarios.csv"),
        "limits": os.path.join(output_dir, "limits_monitor.csv"),
    }
    pd.DataFrame(metrics_row).to_csv(paths["metrics"], index=False, encoding="utf-8-sig")
    data.exposure.by_factor.to_csv(paths["exposures"], index=False, encoding="utf-8-sig")
    data.irrbb.gap_table.reset_index().rename(columns={"index": "bucket"}).to_csv(
        paths["irrbb_gap"], index=False, encoding="utf-8-sig"
    )
    data.standard.detail.to_csv(paths["standard_capital"], index=False, encoding="utf-8-sig")
    data.stress.scenarios.to_csv(paths["stress"], index=False, encoding="utf-8-sig")
    data.limits.table.to_csv(paths["limits"], index=False, encoding="utf-8-sig")
    return paths


def export_metrics_json(data: ReportData, output_path: str) -> str:
    """导出指标汇总 JSON（含参数/引擎版本，审计复现用），返回文件路径。"""
    payload = {
        "param_version": data.var.param_version,
        "engine_version": ENGINE_VERSION,
        "var": data.var.summary(),
        "irrbb": data.irrbb.summary(),
        "standard": data.standard.summary(),
        "stress": data.stress.summary(),
        "backtest": data.backtest.summary(),
        "limits": data.limits.summary(),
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
