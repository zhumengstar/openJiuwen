"""
引擎执行器（executor，供子进程隔离调用）
========================================

由 runner 以 ``multiprocessing``(spawn) 隔离子进程调用 ``run_job_file(job, dir)``：
全新解释器经 job 文件（内含 ``engine_id`` 与 ``params``）取任务，数据不进命令行、
不经 shell；亦支持命令行直跑 ``python -m coach.executor --job <文件> --artifacts <dir>``
或 ``--engine <id> --params '{}' --artifacts <dir>``。
进程内仅把目标引擎的 ``agent`` 目录追加到 sys.path（单引擎单进程，天然规避
debt/entity 同名 ``risk_engine`` 包冲突与第三方依赖差异），执行该引擎的
标准教学流水线，并把结果写入 ``result.json``（统一展示 schema）。

统一结果 schema::

    {
      "engine_id", "engine_label", "param_version", "engine_version",
      "params_used", "disclaimer",
      "summary_rows": [{"name", "value"}],           # 指标卡
      "sections": [{"title", "rows":[[k,v]], "tables":[{"caption","columns","rows"}]}],
      "narrative": "markdown 计算过程/解读",
      "charts": [{"name", "file"}]                    # file 为相对 artifacts 目录
    }

⚠️ 全部数据为模拟合成，监管系数为教学示意值，仅供学习演示。
"""

import argparse
import json
import logging
import os
import sys
from dataclasses import dataclass
from typing import Any

# 允许以 `python -m coach.executor` 直接运行
sys.path.append(os.path.dirname(os.path.abspath(__file__)))

from registry import EngineSpec, load_registry  # noqa: E402

logger = logging.getLogger("executor")
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(name)s: %(message)s"))
    logger.addHandler(_handler)
logger.setLevel(logging.INFO)
logger.propagate = False


def _rows(records: list[dict]) -> list[list]:
    """记录列表 → 行列表（值做基础清洗）。"""
    out = []
    for rec in records:
        out.append([_cell(v) for v in rec.values()])
    return out


def _cell(v):
    if isinstance(v, float):
        return round(v, 4)
    return v


def _df_to_rows(df, max_rows: int = 30) -> tuple:
    """DataFrame → (columns, rows)。"""
    if df is None or df.empty:
        return [], []
    view = df.head(max_rows)
    cols = [str(c) for c in view.columns]
    rows = [[_cell(v) for v in r.tolist()] for _, r in view.iterrows()]
    return cols, rows


def _fmt_money(v) -> str:
    if v is None or v == float("inf"):
        return "—"
    return f"{v:,.2f} 元"


def _pct(v) -> str:
    if v is None or v == float("inf"):
        return "∞"
    return f"{v:.2%}"


_money = _fmt_money  # 别名（元格式化）


# ---------------------------------------------------------------------------
# 组装工具
# ---------------------------------------------------------------------------
@dataclass
class ResultArgs:
    engine_id: Any
    label: Any
    param_version: Any
    engine_version: Any
    summary_rows: Any
    sections: Any
    narrative: Any
    charts: Any = None
    params_used: Any = None


def _result(args: ResultArgs) -> dict:
    engine_id, label, param_version, engine_version, summary_rows, sections, narrative, charts, params_used = (
        args.engine_id,
        args.label,
        args.param_version,
        args.engine_version,
        args.summary_rows,
        args.sections,
        args.narrative,
        args.charts,
        args.params_used,
    )
    return {
        "engine_id": engine_id,
        "engine_label": label,
        "param_version": param_version or "",
        "engine_version": engine_version or "",
        "params_used": params_used or {},
        "disclaimer": "全部数据为模拟合成，监管系数为教学示意值，仅供学习演示，不可直接用于银行生产合规与监管报送。",
        "summary_rows": summary_rows,
        "sections": sections,
        "narrative": narrative,
        "charts": charts or [],
    }


# ===========================================================================
# 银行-流动性风险（bank-liqrisk-kit）
# ===========================================================================
def _run_liqrisk(eng, params, artifacts_dir) -> dict:
    from liqrisk_engine import (  # noqa: F401
        ENGINE_VERSION,
        LiqriskSimulationConfig,
        ReportData,
        build_report_sections,
        compute_all_metrics,
        compute_cashflows,
        compute_lcr,
        generate_all_charts,
        generate_liqrisk_data,
        load_params,
        run_stress_test,
        run_whatif,
        validate_data,
    )
    # 引擎入口已改为单个 *Input 数据类（G.FNM.03），这里按新签名构造入参
    from liqrisk_engine.ledger_input import LedgerMetricInput, StressTestInput, WhatIfInput

    sim = generate_liqrisk_data(
        LiqriskSimulationConfig(**{k: params.get(k, v) for k, v in eng.defaults.items() if k != "seed"})
    )
    fx = sim.fx_rates
    issues = validate_data(sim)
    p = load_params()
    cashflow = compute_cashflows(sim.assets, sim.liabilities, sim.off_balance, fx, p)
    ledger_in = LedgerMetricInput(
        assets=sim.assets,
        liabilities=sim.liabilities,
        off_balance=sim.off_balance,
        fx_rates=fx,
        params=p,
    )
    lcr = compute_lcr(ledger_in)
    metrics = compute_all_metrics(ledger_in)
    stress = run_stress_test(
        StressTestInput(
            assets=sim.assets,
            liabilities=sim.liabilities,
            off_balance=sim.off_balance,
            fx_rates=fx,
            params=p,
            cashflow=cashflow,
            lcr_result=lcr,
        )
    )
    whatif = run_whatif(
        WhatIfInput(
            assets=sim.assets,
            liabilities=sim.liabilities,
            off_balance=sim.off_balance,
            fx_rates=fx,
            params=p,
            actions=[
                {"type": "deposit_outflow", "amount": 5e8, "deposit_type": "retail"},
                {"type": "add_bond", "amount": 8e8, "hqla_level": "2A", "remaining_days": 730},
            ],
        )
    )

    m = metrics
    summary_rows = [
        {"name": "流动性覆盖率 LCR", "value": _pct(lcr.lcr)},
        {"name": "净稳定资金比例 NSFR", "value": _pct(m.nsfr.nsfr)},
        {"name": "流动性比例", "value": _pct(m.liquidity_ratio.value)},
        {"name": "流动性匹配率", "value": _pct(m.match_ratio.value)},
        {"name": "优质流动性资产充足率", "value": _pct(m.hqla_adequacy.value)},
        {"name": "告警指标数", "value": str(len(m.alerts))},
        {"name": "压力最不利情景 LCR", "value": _pct(stress.details[0].stressed_lcr) if stress.details else "—"},
    ]

    report = ReportData(
        cashflow=cashflow,
        metrics=metrics,
        stress=stress,
        whatif=whatif,
        data_summary=sim.summary(),
        validate_issues=issues,
    )
    sections = _sanitize_sections(build_report_sections(report))

    narrative = (
        "### 计算过程摘要\n"
        "1. 模拟生成资产负债/表外台账，pydantic 契约校验通过后按剩余到期日分桶"
        "（隔夜/1d-7d/7d-30d/30d-90d/90d-1Y/>1Y）。\n"
        "2. 活期存款按行为模型沉淀率（零售 70%/对公 55%）计入长期桶，避免全部"
        "视为隔夜流出。\n"
        "3. LCR = HQLA / NCOF：HQLA 剔除已质押并执行二级资产 40%/2B 15% 上限瀑布；"
        "NCOF 中现金流入按流出 75% 封顶。\n"
        "4. NSFR = ASF/RSF 按监管系数加权；压力测试 9 情景输出生存周期；"
        "What-If 模拟存款流失与新增债券后的指标变动。\n"
        f"5. 关键快照：LCR {_pct(lcr.lcr)}、NSFR {_pct(metrics.nsfr.nsfr)}、"
        f"告警指标 {len(metrics.alerts)} 项。\n"
        f"数据校验：{'通过' if not issues else issues}\n"
    )
    charts = _charts_liqrisk(cashflow, metrics, stress, artifacts_dir)
    result = _result(
        ResultArgs(
            eng.id,
            eng.label,
            p.param_version,
            ENGINE_VERSION,
            summary_rows,
            sections,
            narrative,
            charts=charts,
            params_used=params,
        )
    )
    _attach_data(
        result,
        [
            ("资产台账", sim.assets),
            ("负债台账", sim.liabilities),
            ("表外业务", sim.off_balance),
            ("市场汇率", sim.market_data),
        ],
        artifacts_dir,
    )
    try_engine_report(
        result,
        "liqrisk_engine",
        {
            "lcr": lcr.lcr,
            "lcr_threshold": lcr.threshold,
            "hqla": lcr.hqla,
            "outflow": lcr.outflow,
            "inflow_capped": lcr.inflow_capped,
            "nsfr": metrics.nsfr.nsfr,
            "nsfr_threshold": metrics.nsfr.threshold,
            "liquidity_ratio": metrics.liquidity_ratio.value,
            "liquidity_ratio_threshold": metrics.liquidity_ratio.threshold,
            "match_ratio": metrics.match_ratio.value,
            "match_ratio_threshold": metrics.match_ratio.threshold,
            "hqla_adequacy": metrics.hqla_adequacy.value,
            "n_alerts": len(metrics.alerts),
            "first_negative_bucket": cashflow.summary().get("first_negative_bucket"),
            "worst_scenario": stress.summary().get("worst_scenario"),
            "worst_stressed_lcr": stress.summary().get("worst_stressed_lcr"),
            "worst_survival_days": stress.summary().get("worst_survival_days"),
        },
    )
    return result


def _charts_liqrisk(cashflow, metrics, stress, out):
    try:
        from liqrisk_engine import ChartGenInput, generate_all_charts

        # 引擎侧 generate_all_charts 已改为 ChartGenInput 单入参（G.FNM.03）
        paths = generate_all_charts(
            ChartGenInput(
                cashflow=cashflow,
                metrics_list=[
                    {
                        "name": "LCR",
                        "value": None if metrics.lcr.lcr == float("inf") else metrics.lcr.lcr,
                        "threshold": metrics.lcr.threshold,
                    },
                    {"name": "NSFR", "value": metrics.nsfr.nsfr, "threshold": metrics.nsfr.threshold},
                ],
                stress_df=stress.scenarios,
                baseline_lcr=metrics.lcr.lcr,
                buffer=0.0,
                output_dir=out,
            )
        )
        return [{"name": name, "file": os.path.basename(p)} for name, p in paths.items()]
    except Exception as exc:  # noqa: BLE001
        import traceback

        logger.warning("liqrisk 图表生成失败：%s\n%s", exc, traceback.format_exc())
        return []


# ===========================================================================
# 银行-市场风险（bank-mktrisk-kit）
# ===========================================================================
def _run_mktrisk(eng, params, artifacts_dir) -> dict:
    from mktrisk_engine import (
        ENGINE_VERSION,
        MktriskSimulationConfig,
        compute_exposures,
        compute_irrbb,
        compute_standard_capital,
        compute_var,
        generate_mktrisk_data,
        load_params,
        monitor_limits,
        run_backtest,
        run_stress_test,
        validate_data,
    )
    # 同上：市场风险引擎的压力测试入口已改为 StressTestInput 数据类
    from mktrisk_engine.call_inputs import StressTestInput as MktStressTestInput

    sim = generate_mktrisk_data(
        MktriskSimulationConfig(**{k: params.get(k, v) for k, v in eng.defaults.items() if k != "seed"})
    )
    fx = sim.fx_rates
    issues = validate_data(sim)
    p = load_params()
    exposure = compute_exposures(sim.trading_positions, fx, p)
    irrbb = compute_irrbb(sim.banking_positions, fx, p)
    var = compute_var(sim.trading_positions, sim.factor_returns, fx, p)
    standard = compute_standard_capital(sim.trading_positions, fx, p)
    stress = run_stress_test(
        MktStressTestInput(
            trading_positions=sim.trading_positions,
            fx_rates=fx,
            params=p,
            var_result=var,
            exposure=exposure,
            irrbb=irrbb,
            factor_returns=sim.factor_returns,
        )
    )
    backtest = run_backtest(var, p)
    limits = monitor_limits(var, exposure, p)

    v = var.summary()
    ex = exposure.summary()
    summary_rows = [
        {"name": "参数法 10d-VaR", "value": _money(v["parametric_var_10d"])},
        {"name": "历史模拟 10d-VaR（监管口径）", "value": _money(v["var_today"])},
        {"name": "sVaR", "value": _money(v["svar_today"])},
        {"name": "内部模型法市场风险资本", "value": _money(v["capital"])},
        {"name": "标准法资本合计", "value": _money(standard.total)},
        {"name": "回测分区", "value": f"{backtest.zone}（{backtest.n_exceptions} 次突破）"},
        {"name": "限额预警 / 超限", "value": f"{limits.n_warnings} / {limits.n_breaches}"},
        {"name": "利率 / 汇率净敞口", "value": f"{_money(ex['interest_rate'])} / {_money(ex['fx'])}"},
    ]

    def _sec(title, rows):
        return {"title": title, "rows": rows, "tables": []}

    sections = [
        _sec(
            "交易账户净敞口",
            [
                ["利率", _money(ex["interest_rate"])],
                ["汇率", _money(ex["fx"])],
                ["股票", _money(ex["equity"])],
                ["商品", _money(ex["commodity"])],
            ],
        ),
        _sec("IRRBB", [["NII 变动", _money(irrbb.nii_impact)], ["EVE 变动", _money(irrbb.eve_impact)]]),
        _sec(
            "VaR 三方法对比",
            [
                ["参数法", _money(v["parametric_var_10d"])],
                ["历史模拟", _money(v["historical_var_10d"])],
                ["蒙特卡洛", _money(v["montecarlo_var_10d"])],
            ],
        ),
        _sec(
            "压力测试最不利情景",
            [
                ["情景", stress.summary()["worst_scenario"]],
                ["市值损失", _money(stress.summary()["worst_loss"])],
                ["击穿限额情景", str(stress.summary()["n_breached"])],
            ],
        ),
    ]

    charts = _charts_mktrisk(sim, var, irrbb, stress, artifacts_dir)
    narrative = (
        "### 计算过程摘要\n"
        "1. 生成交易/银行账户头寸与风险因子时序（含压力窗口）；交易头寸按 "
        "市值×方向×delta 映射因子计算四类净敞口。\n"
        "2. VaR 三方法：参数法用协方差 √10 缩放；历史模拟取 10 日滚动累计损益"
        "分位；蒙特卡洛多元采样 20000 情景。\n"
        "3. sVaR 自动选取对组合损失最大的历史压力窗口；内部模型法资本 = "
        "3×max(VaR均值,当日)+3×max(sVaR均值,当日)。\n"
        "4. 标准法利率三区域垂直/水平抵消 + 汇率/股票/商品分项；回测对比理论"
        "损益输出绿黄红区；限额三态监测。\n"
        f"5. 关键快照：VaR {_money(v['var_today'])}、sVaR {_money(v['svar_today'])}、"
        f"内部模型法资本 {_money(v['capital'])}、标准法合计 {_money(standard.total)}、"
        f"回测 {backtest.zone}。\n"
        f"数据校验：{'通过' if not issues else issues}\n"
    )
    result = _result(
        ResultArgs(
            eng.id,
            eng.label,
            p.param_version,
            ENGINE_VERSION,
            summary_rows,
            sections,
            narrative,
            charts=charts,
            params_used=params,
        )
    )
    _factor_view = sim.factor_returns.reset_index().rename(columns={"index": "date"})
    _attach_data(
        result,
        [
            ("交易账户头寸", sim.trading_positions),
            ("银行账户头寸", sim.banking_positions),
            ("风险因子时序", _factor_view),
        ],
        artifacts_dir,
    )
    ssum = stress.summary()
    try_engine_report(
        result,
        "mktrisk_engine",
        {
            "parametric_var_10d": v["parametric_var_10d"],
            "historical_var_10d": v["historical_var_10d"],
            "montecarlo_var_10d": v["montecarlo_var_10d"],
            "var_today": v["var_today"],
            "var_avg": v["var_avg"],
            "svar_today": v["svar_today"],
            "svar_avg": v["svar_avg"],
            "capital": v["capital"],
            "standard_total": standard.total,
            "standard_ir": standard.interest_rate,
            "standard_fx": standard.fx,
            "standard_eq": standard.equity,
            "standard_cmd": standard.commodity,
            "exposure_ir": ex["interest_rate"],
            "exposure_fx": ex["fx"],
            "exposure_eq": ex["equity"],
            "exposure_cmd": ex["commodity"],
            "nii_impact": irrbb.nii_impact,
            "eve_impact": irrbb.eve_impact,
            "n_exceptions": backtest.n_exceptions,
            "zone": backtest.zone,
            "n_warnings": limits.n_warnings,
            "n_breaches": limits.n_breaches,
            "worst_scenario": ssum.get("worst_scenario"),
            "worst_loss": ssum.get("worst_loss"),
            "stress_breached": ssum.get("n_breached"),
        },
    )
    return result


def _charts_mktrisk(sim, var, irrbb, stress, out):
    try:
        from mktrisk_engine import ChartGenInput, generate_all_charts

        # 同上：市场风险图表入口也是 ChartGenInput 单入参
        paths = generate_all_charts(
            ChartGenInput(
                pnl=var.pnl,
                var_1d=var.historical["var_1d"],
                var_series=var.var_series,
                gap_table=irrbb.gap_table,
                stress_df=stress.scenarios,
                output_dir=out,
            )
        )
        return [{"name": name, "file": os.path.basename(p)} for name, p in paths.items()]
    except Exception as exc:  # noqa: BLE001
        import traceback

        logger.warning("mktrisk 图表生成失败：%s\n%s", exc, traceback.format_exc())
        return []


# ===========================================================================
# 银行-操作风险（bank-oprisk-kit）
# ===========================================================================
def _run_oprisk(eng, params, artifacts_dir) -> dict:
    from oprisk_engine import (
        OpriskSimulationConfig,
        ScenarioConfig,
        annual_loss_totals,
        collect_loss_data,
        compute_bia,
        compute_tsa,
        evaluate_kri,
        generate_oprisk_data,
        run_rcsa,
        run_scenario_analysis,
    )

    sim = generate_oprisk_data(
        OpriskSimulationConfig(**{k: params.get(k, v) for k, v in eng.defaults.items() if k != "seed"})
    )
    loss_stats = collect_loss_data(sim.loss_events)
    rcsa = run_rcsa(sim.rcsa_records)
    kri = evaluate_kri(sim.kri_records)
    scenario = run_scenario_analysis(sim.scenarios, config=ScenarioConfig())
    gross = sim.income_statement["gross_income"].tolist()
    annual_losses = annual_loss_totals(sim.loss_events)
    bia = compute_bia(gross)
    tsa = compute_tsa(sim.income_statement, annual_losses)

    ls = loss_stats.summary()
    sc = kri.status_counts
    summary_rows = [
        {"name": "损失事件 / 损失总额", "value": f"{ls['total_events']} 笔 / {_money(ls['total_loss'])}"},
        {"name": "高风险评估单元", "value": f"{rcsa.summary()['n_high_risk_units']} 个"},
        {"name": "KRI 预警 / 超限", "value": f"{sc.get('预警', 0)} / {sc.get('超限', 0)}"},
        {"name": "情景组合 99.9% VaR", "value": _money(scenario.total_var)},
        {"name": "基本指标法资本", "value": _money(bia.capital)},
        {"name": "新标准法资本 ORC", "value": _money(tsa.orc)},
    ]

    def _sec(title, rows):
        return {"title": title, "rows": rows, "tables": []}

    sections = [
        _sec(
            "损失数据收集（LDC）",
            [
                ["99.9% 分位严重度", _money(ls.get("p999_loss"))],
                ["净损失", _money(ls.get("total_net_loss"))],
                ["损失最大业务条线", str(ls.get("top_biz_line", "—"))],
            ],
        ),
        _sec(
            "新标准法（TSA）",
            [
                ["业务指标 BI", _money(tsa.bi)],
                ["BIC", _money(tsa.bic)],
                ["内部损失乘数 ILM", f"{tsa.ilm:.4f}"],
                ["BIC 分档", tsa.bic_bucket],
            ],
        ),
    ]
    narrative = (
        "### 计算过程摘要\n"
        "1. 生成损失事件（对数正态严重度）/ RCSA / KRI / 情景定义与损益表。\n"
        "2. LDC 按条线/事件类型聚合；RCSA 残余风险矩阵；KRI 三态判定。\n"
        "3. 情景分析：Poisson 频率 + LogNormal 严重度蒙特卡洛 → EL/VaR(99.9%)/UL。\n"
        "4. 资本：基本指标法 K=正毛收入均值×15%；新标准法 ORC=BIC×ILM"
        "（教学简化口径）。\n"
        f"5. 关键快照：损失 {_money(float(ls.get('total_loss', 0.0)))}、"
        f"净损失 {_money(float(ls.get('total_net_loss', 0.0)))}、"
        f"TSA 资本 {_money(tsa.orc)}、KRI 超限 {int(kri.summary().get('n_breached', 0))} 项。\n"
    )
    result = _result(ResultArgs(eng.id, eng.label, "", "0.1.0", summary_rows, sections, narrative, params_used=params))
    _attach_data(
        result,
        [("损失事件", sim.loss_events), ("损益表", sim.income_statement), ("RCSA 评估", sim.rcsa_records)],
        artifacts_dir,
    )
    try_engine_report(
        result,
        "oprisk_engine",
        {
            "n_events": len(sim.loss_events),
            "total_loss": float(ls.get("total_loss", 0.0)),
            "total_net_loss": float(ls.get("total_net_loss", 0.0)),
            "max_single_loss": float(ls.get("max_single_loss", 0.0)),
            "n_high_risk_units": int(rcsa.summary().get("n_high_risk_units", 0)),
            "kri_n_breached": int(kri.summary().get("n_breached", 0)),
            "scenario_total_var": float(scenario.total_var),
            "bia_capital": float(bia.capital),
            "tsa_orc": float(tsa.orc),
        },
    )
    return result


# ===========================================================================
# 银行-FTP（bank-ftp-transfer-pricing）
# ===========================================================================
def _run_ftp(eng, params, artifacts_dir) -> dict:
    from ftp_engine import (
        CustomerProfitConfig,
        FtpSimulationConfig,
        aggregate_customer_profit,
        generate_ftp_data,
        run_ftp_pricing,
    )

    sim = generate_ftp_data(
        FtpSimulationConfig(**{k: params.get(k, v) for k, v in eng.defaults.items() if k != "seed"})
    )
    dep_ftp, loan_ftp = run_ftp_pricing(sim.deposits, sim.loans, sim.curve)
    profit = aggregate_customer_profit(dep_ftp, loan_ftp, config=CustomerProfitConfig())
    ps = profit.summary() if hasattr(profit, "summary") else {}
    pf = profit.customer_profit

    avg_margin = float(pf["avg_margin"].mean()) if pf is not None and len(pf) else 0.0
    summary_rows = [
        {"name": "存款笔数 / 贷款笔数", "value": f"{len(sim.deposits)} / {len(sim.loans)}"},
        {"name": "客户平均 EVA（净收入口径）", "value": _money(float(ps.get("avg_eva", 0.0))) if ps else "—"},
        {"name": "客户平均利差 margin", "value": _pct(avg_margin)},
    ]
    if hasattr(profit, "high_value_customers") and profit.high_value_customers is not None:
        summary_rows.append({"name": "高价值客户数", "value": str(len(profit.high_value_customers))})

    cols, rows = _df_to_rows(pf, 20)
    sections = [
        {
            "title": "客户盈利分布（按净收入/EVA/利差）",
            "rows": [["平均利差", _pct(avg_margin)], ["总客户数", str(len(pf)) if pf is not None else "—"]],
            "tables": ([{"caption": "客户盈利明细", "columns": cols, "rows": rows}] if cols else []),
        }
    ]
    narrative = (
        "### 计算过程摘要\n"
        "1. 模拟生成存款/贷款/客户台账与基准收益率曲线（期限结构插值）。\n"
        "2. 期限匹配法为逐笔负债与资产定价 FTP：FTP=曲线利率+利差参数。\n"
        "3. 聚合客户维度盈利：净收入（利差收入−运营成本）+EVA，识别高价值与亏损客户。\n"
        f"4. 关键快照：{len(sim.deposits)} 笔存款 / {len(sim.loans)} 笔贷款，"
        f"客户平均利差 {_pct(avg_margin)}。\n"
    )
    result = _result(ResultArgs(eng.id, eng.label, "", "0.1.0", summary_rows, sections, narrative, params_used=params))
    _attach_data(
        result, [("存款台账", sim.deposits), ("贷款台账", sim.loans), ("客户台账", sim.customers)], artifacts_dir
    )
    try_engine_report(
        result,
        "ftp_engine",
        {
            "n_customers": len(sim.customers) if sim.customers is not None else 0,
            "n_deposits": len(sim.deposits),
            "n_loans": len(sim.loans),
            "avg_margin": avg_margin,
            "n_high_value": summary_rows[-1]["value"]
            if summary_rows and "高价值客户数" in summary_rows[-1]["name"]
            else "—",
        },
    )
    return result


# ===========================================================================
# 债项 / 主体违约风险（debt/entity risk-logistic-model）


# ===========================================================================


@dataclass
class PipelineNarrativeArgs:
    label: str
    data: Any
    fe: Any
    model: Any
    ed: dict
    sd: dict
    risk_ratio: float


def _pipeline_narrative(args: PipelineNarrativeArgs) -> str:
    """用真实中间量组装违约模型流水线的计算过程说明（供报告第三节）。"""
    label, data, fe, model, ed, sd, risk_ratio = (
        args.label,
        args.data,
        args.fe,
        args.model,
        args.ed,
        args.sd,
        args.risk_ratio,
    )
    n_total = int(len(data))
    n_train = int(getattr(fe, "woe_data", None).shape[0]) if getattr(fe, "woe_data", None) is not None else 0
    n_feat = len(getattr(fe, "selected_features", []) or [])
    model_type = getattr(model, "model_type", "logistic")
    auc = ed.get("auc", 0.0)
    ks = ed.get("ks", 0.0)
    opt = sd.get("optimal_threshold", 0.0)
    score_mean = sd.get("score_mean", 0.0)
    return (
        "### 计算过程摘要\n"
        f"1. 模拟生成 {n_total} 条{'债项' if '债' in label or '债项' in label else '企业主体'}"
        f"样本，按 7:3 划分训练/评分集（训练样本 {n_train} 条，违约标签比例约 "
        f"{risk_ratio:.2%}）。\n"
        f"2. 特征工程：WOE 分箱 + IV 弱特征剔除 + VIF 共线性剔除，最终入模特征 "
        f"{n_feat} 个。\n"
        f"3. 训练 sklearn Logistic（class_weight=balanced，{model_type}）；"
        "随后用 Platt 缩放把模型输出校准为违约概率。\n"
        f"4. 模型评估：AUC={auc:.4f}、KS={ks:.4f}，并输出混淆矩阵与 PSI（详见"
        "「模型评估指标」章节）。\n"
        f"5. 评分映射：按最优阈值 {opt:.4f}（optimal_ks）把概率映射为 "
        "300~900 分评分卡与 L1~L5 风险等级，评分均值 "
        f"{score_mean:.1f}，等级分布见指标卡。\n"
    )


@dataclass
class LogisticPipelineArgs:
    eng: Any
    params: Any
    artifacts_dir: Any
    gen_name: Any
    generate_fn: Any
    run_fe: Any
    train_sk: Any
    calibrate: Any
    evaluate: Any
    score: Any
    get_summary: Any


def _logistic_pipeline(args: LogisticPipelineArgs) -> dict:
    """debt/entity 共用：模拟→特征工程→Logistic→校准→评估→评分。"""
    eng, params, artifacts_dir, gen_name, generate_fn, run_fe, train_sk, calibrate, evaluate, score, get_summary = (
        args.eng,
        args.params,
        args.artifacts_dir,
        args.gen_name,
        args.generate_fn,
        args.run_fe,
        args.train_sk,
        args.calibrate,
        args.evaluate,
        args.score,
        args.get_summary,
    )
    sim = generate_fn(
        n_samples=params.get("n_samples", 5000), risk_ratio=params.get("risk_ratio", 0.15), seed=params.get("seed", 42)
    )
    data = sim.data
    target = sim.target_name
    fe = run_fe(data.iloc[: int(len(data) * 0.7)], sim.feature_names, target)
    x_all = fe.woe_data.values
    n = len(fe.woe_data)
    y_all = data[target].values[:n]
    model = train_sk(x_all, y_all, feature_names=fe.selected_features)
    proba, _ = calibrate(model, x_all, y_all)
    ev = evaluate(y_all, proba)

    # 评分对象 ID（debt=debt_id 列/序列；entity=entity_id 列；缺失用序号）
    if "debt_id" in data.columns:
        ids = list(data["debt_id"][:n])
    elif "entity_id" in data.columns:
        ids = list(data["entity_id"][:n])
    else:
        ids = list(range(n))
    sc = score(ids, proba, y_true=y_all)

    ed = ev.to_dict() if hasattr(ev, "to_dict") else {}
    sd = sc.to_dict() if hasattr(sc, "to_dict") else {}
    actual_ratio = getattr(sim, "risk_ratio_actual", None)
    # 评分等级分布收敛为可读文本，避免原始 dict 直接入展示
    level_summary = sd.get("risk_level_summary") or {}
    level_txt = "；".join(
        f"{lv} {float(det.get('ratio', 0.0)) * 100:.1f}%" for lv, det in sorted(level_summary.items())
    )
    summary_rows = [
        {"name": "样本数", "value": f"{len(data)}"},
        {"name": "实际违约率", "value": f"{actual_ratio:.2%}"} if isinstance(actual_ratio, (int, float)) else None,
        {"name": "AUC", "value": f"{ed.get('auc', 0):.4f}"},
        {"name": "KS", "value": f"{ed.get('ks', 0):.4f}"},
        {"name": "准确率", "value": f"{ed.get('accuracy', 0):.2%}"},
        {"name": "最优阈值", "value": f"{sd.get('optimal_threshold', 0):.4f}"},
        {"name": "评分均值", "value": f"{sd.get('score_mean', 0):.1f}"},
        {"name": "风险等级分布", "value": level_txt or "—"},
    ]
    summary_rows = [r for r in summary_rows if r.get("value") is not None]

    # 混淆矩阵与主要评估行
    eval_keys = ("auc", "ks", "gini", "precision", "recall", "f1", "accuracy", "psi")
    sections_rows = []
    for k, v in ed.items():
        if k in eval_keys:
            sections_rows.append([k, str(v)])
    cm_cols, cm_rows = ["预测正例", "预测负例"], []
    try:
        cm = ev.confusion_matrix
        if isinstance(cm, dict):
            # 引擎以 {tn,fp,fn,tp} 字典形式给出，显式组装 2x2
            cm_rows = [[int(cm.get("tp", 0)), int(cm.get("fn", 0))], [int(cm.get("fp", 0)), int(cm.get("tn", 0))]]
        elif cm is not None:
            import pandas as pd

            if hasattr(cm, "to_numpy"):
                cm_df = pd.DataFrame(cm)
            else:
                cm_df = pd.DataFrame(cm, index=["实际正例", "实际负例"], columns=["预测正例", "预测负例"])
            if cm_df.shape == (2, 2):
                cm_rows = [[_cell(v) for v in r.tolist()] for _, r in cm_df.iterrows()]
    except Exception:  # noqa: BLE001
        pass

    sections = [
        {
            "title": "模型评估指标",
            "rows": sections_rows,
            "tables": (
                [{"caption": "混淆矩阵（行=实际正/负例，列=预测正/负例）", "columns": cm_cols, "rows": cm_rows}]
                if cm_rows
                else []
            ),
        }
    ]
    try:
        import importlib

        risk_mod = importlib.import_module("risk_engine")
        report_df = risk_mod.generate_risk_report(sc, sim.feature_names, model.coefficients)
        cols2, rows2 = _df_to_rows(report_df, 15)
        sections.append(
            {
                "title": "评分结果 Top",
                "rows": [],
                "tables": [{"caption": "风险报告（前 15 行）", "columns": cols2, "rows": rows2}],
            }
        )
    except Exception:  # noqa: BLE001
        pass

    narrative = _pipeline_narrative(
        PipelineNarrativeArgs(
            eng.label, data, fe, model, ed, sd, float(actual_ratio) if isinstance(actual_ratio, (int, float)) else 0.0
        )
    )
    result = _result(ResultArgs(eng.id, eng.label, "", "0.1.0", summary_rows, sections, narrative, params_used=params))
    sample = data.head(200).copy() if len(data) > 200 else data.copy()
    _attach_data(result, [("模拟样本（含标签与特征）", sample)], artifacts_dir, preview_rows=50)
    try_engine_report(
        result,
        "risk_engine",
        {
            "n_samples": int(len(data)),
            "risk_ratio": actual_ratio if isinstance(actual_ratio, (int, float)) else 0.0,
            "auc": float(ed.get("auc", 0.0)),
            "ks": float(ed.get("ks", 0.0)),
            "gini": float(ed.get("gini", 0.0)),
            "accuracy": float(ed.get("accuracy", 0.0)),
            "precision": float(ed.get("precision", 0.0)),
            "recall": float(ed.get("recall", 0.0)),
            "f1": float(ed.get("f1", 0.0)),
            "psi": float(ed.get("psi", 0.0)),
            "optimal_threshold": float(sd.get("optimal_threshold", 0.0)),
            "score_mean": float(sd.get("score_mean", 0.0)),
            "score_min": float(sd.get("score_min", 0.0)),
            "score_max": float(sd.get("score_max", 0.0)),
        },
    )
    return result


def _run_debt(eng, params, artifacts_dir) -> dict:
    from risk_engine import (
        calibrate_probabilities,
        generate_custom_debt_data,
        get_model_summary,
        run_full_evaluation,
        run_full_feature_engineering,
        run_full_scoring,
        train_logistic_sklearn,
    )

    return _logistic_pipeline(
        LogisticPipelineArgs(
            eng,
            params,
            artifacts_dir,
            "debt",
            generate_custom_debt_data,
            run_full_feature_engineering,
            train_logistic_sklearn,
            calibrate_probabilities,
            run_full_evaluation,
            lambda ids, prob, y_true=None: run_full_scoring(ids, prob, y_true=y_true, threshold_method="optimal_ks"),
            get_model_summary,
        )
    )


def _run_entity(eng, params, artifacts_dir) -> dict:
    from risk_engine import (
        calibrate_probabilities,
        generate_custom_data,
        get_model_summary,
        run_full_evaluation,
        run_full_feature_engineering,
        run_full_scoring,
        train_logistic_sklearn,
    )

    return _logistic_pipeline(
        LogisticPipelineArgs(
            eng,
            params,
            artifacts_dir,
            "entity",
            generate_custom_data,
            run_full_feature_engineering,
            train_logistic_sklearn,
            calibrate_probabilities,
            run_full_evaluation,
            lambda ids, prob, y_true=None: run_full_scoring(ids, prob, y_true=y_true, threshold_method="optimal_ks"),
            get_model_summary,
        )
    )


_RUNNERS = {
    "liqrisk": _run_liqrisk,
    "mktrisk": _run_mktrisk,
    "oprisk": _run_oprisk,
    "ftp": _run_ftp,
    "debt": _run_debt,
    "entity": _run_entity,
}


def _load_job(args) -> tuple:
    """解析任务来源：优先 --job 任务文件，其次 --engine/--params 直跑。

    失败时抛 ValueError，由 main()（进程入口）统一转退出码，不在
    辅助函数内直接 SystemExit/sys.exit（G.ERR.11）。
    """
    if args.job:
        try:
            with open(args.job, encoding="utf-8") as f:
                spec = json.load(f)
        except (OSError, ValueError) as exc:
            raise ValueError(f"任务文件读取失败: {exc}") from exc
        engine_id = spec.get("engine_id")
        params = spec.get("params") or {}
        if not isinstance(params, dict):
            raise ValueError("job 文件 params 必须为对象") from exc
        return engine_id, params
    try:
        params = json.loads(args.params or "{}")
    except json.JSONDecodeError as exc:
        raise ValueError(f"params 非法: {exc}") from exc
    return args.engine, params


def run_job_file(job_path: str, artifacts_dir: str) -> int:
    """隔离子进程入口（由 runner 的 spawn 子进程调用）。

    读取 job.json（engine_id + params）→ 执行目标引擎教学流水线 →
    写出 result.json，返回进程退出码。辅助函数内不使用 SystemExit/sys.exit
    （G.ERR.11），错误统一通过退出码 + result.json/日志表达。
    """
    try:
        with open(job_path, encoding="utf-8") as f:
            spec = json.load(f)
    except (OSError, ValueError) as exc:
        logger.error("任务文件读取失败: %s", exc)
        return 2
    engine_id = spec.get("engine_id")
    params = spec.get("params") or {}
    if not isinstance(params, dict):
        logger.error("job 文件 params 必须为对象")
        return 2
    if not engine_id:
        logger.error("job 文件缺少 engine_id")
        return 2
    return _execute(engine_id, params, artifacts_dir)


def _execute(engine_id: str, params: dict, artifacts_dir: str) -> int:
    """校验引擎并执行对应教学流水线，写出 result.json，返回退出码。"""
    registry = load_registry()
    eng: EngineSpec = registry.get(engine_id)
    if eng is None:
        logger.error("未知引擎: %s", engine_id)
        return 1
    os.makedirs(artifacts_dir, exist_ok=True)

    # 单引擎进程：仅追加该引擎 agent 目录（规避同名包冲突）
    sys.path.append(eng.agent_dir)

    run_fn = _RUNNERS.get(engine_id)
    if run_fn is None:
        logger.error("未实现引擎执行逻辑: %s", engine_id)
        return 1
    try:
        result = run_fn(eng, params, artifacts_dir)
    except Exception as exc:  # noqa: BLE001
        logger.error("引擎执行失败: %s", exc)
        result = {
            "engine_id": eng.id,
            "engine_label": eng.label,
            "error": str(exc),
            "disclaimer": "全部数据为模拟合成，仅供学习演示。",
        }

    out_path = os.path.join(artifacts_dir, "result.json")
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=1, default=_json_default)
    logger.info("RESULT_READY %s", out_path)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="risk-llm-coach 引擎执行器")
    parser.add_argument("--job", default=None, help="任务文件（JSON：{engine_id, params}），由 runner 写入")
    parser.add_argument("--engine", default=None, help="引擎 id（直跑方式，无 --job 时）")
    parser.add_argument("--params", default="{}", help="参数 JSON（直跑方式）")
    parser.add_argument("--artifacts", required=True, help="产物目录（result.json 输出地）")
    args = parser.parse_args()

    try:
        engine_id, params = _load_job(args)
    except ValueError as exc:
        logger.error("任务解析失败：%s", exc)
        return 2
    if not engine_id:
        logger.error("缺少引擎 id：请通过 --job 任务文件或 --engine 指定")
        return 2
    return _execute(engine_id, params, args.artifacts)


def _json_default(obj):
    """JSON 默认序列化（numpy/Series 等）。"""
    if hasattr(obj, "item"):
        try:
            return obj.item()
        except Exception:  # noqa: BLE001
            pass
    if hasattr(obj, "tolist"):
        try:
            return obj.tolist()
        except Exception:  # noqa: BLE001
            pass
    return str(obj)


def _sanitize_sections(sections):
    """把引擎 build_report_sections 输出转为可 JSON 结构（值规整为字符串）。"""
    out = []
    for sec in sections:
        rows = [[str(k), str(v)] for k, v in sec.get("rows", [])]
        tables = []
        for tb in sec.get("tables", []):
            tables.append(
                {
                    "caption": tb.get("caption", ""),
                    "columns": [str(c) for c in tb.get("columns", [])],
                    "rows": [[_json_default(c) for c in row] for row in tb.get("rows", [])][:40],
                }
            )
        out.append({"title": sec.get("title", ""), "rows": rows, "tables": tables})
    return out[:12]


def _attach_data(result: dict, tables: list[tuple], out_dir: str, preview_rows: int = 50) -> dict:
    """把仿真数据明细接入 result：每个 (名称, DataFrame) 写一份 CSV，
    并保留截断预览表供前端渲染。返回原地修改后的 result。

    约定 result["data"] = {tables:[{caption,columns,rows}], csv_files:[{name,file}]}
    """

    previews, csvs = [], []
    for name, df in tables:
        if df is None or (hasattr(df, "empty") and df.empty):
            continue
        safe = name.replace("/", "_")
        csv_name = f"data_{safe}.csv"
        try:
            df.to_csv(os.path.join(out_dir, csv_name), index=False, encoding="utf-8-sig")
            csvs.append({"name": name, "file": csv_name})
        except Exception as exc:  # noqa: BLE001
            logger.warning("CSV 落盘失败 %s: %s", name, exc)
        cols, rows = _df_to_rows(df, preview_rows)
        if cols:
            previews.append({"caption": name, "columns": cols, "rows": rows})
    result["data"] = {"tables": previews, "csv_files": csvs}
    return result


def try_engine_report(result: dict, package: str, metrics: dict) -> dict:
    """优先调用**引擎自带的**智能分析（引擎包 llm_analysis/generate_analysis_suggestions），
    其内部按引擎自身 MAAS 配置调用大模型。仅在引擎成功使用其 MAAS（source=llm）
    时采纳为 result.engine_report；引擎未配置 MAAS 或包无该能力时置 None，
    交由 risk-llm-coach 的报告层兜底。
    """
    try:
        import importlib

        module = importlib.import_module(package)
        fn = getattr(module, "generate_analysis_suggestions", None)
        if fn is None:
            return result
        out = fn(metrics)  # 引擎内从环境读取 MAAS_*/LLM_*
        if out and out.get("source") == "llm" and out.get("analysis"):
            result["engine_report"] = {
                "source": "engine-llm",
                "model": out.get("model"),
                "markdown": out["analysis"],
            }
            logger.info("引擎 %s 自带大模型分析已采纳（%s）", package, out.get("model"))
    except Exception as exc:  # noqa: BLE001
        logger.warning("引擎 %s 自带分析不可用，将走 risk-llm-coach 报告：%s", package, exc)
    return result


if __name__ == "__main__":
    sys.exit(main())
