"""端到端流水线测试：引擎全流程（含文件落盘）。

对标 agent/run_pipeline.py 的 Step 1~10：
    模拟数据 → 数据校验/参数 → 敞口 → IRRBB → VaR/sVaR/内部模型法资本
    → 标准法资本 → 压力测试 → 回测/限额 → What-If → 报表/可视化/时序存储
"""

import json
import os
import sqlite3

import pytest
from mktrisk_engine import (
    ENGINE_VERSION,
    MktriskSimulationConfig,
    ReportData,
    build_report_sections,
    compute_exposures,
    compute_irrbb,
    compute_standard_capital,
    compute_var,
    export_excel,
    export_markdown_report,
    export_metrics_json,
    export_results_csv,
    generate_all_charts,
    generate_mktrisk_data,
    load_params,
    monitor_limits,
    run_backtest,
    run_stress_test,
    run_whatif,
    save_metrics,
    save_to_csv,
    validate_data,
)
from mktrisk_engine.call_inputs import ChartGenInput, StressTestInput

CFG = MktriskSimulationConfig(n_trading=40, n_banking=30, seed=42)


def test_full_pipeline(tmp_path):
    """Step 1~10 全链路执行，断言指标合理且输出文件齐备。"""
    out = str(tmp_path)

    # Step 1 — 模拟数据
    sim = generate_mktrisk_data(CFG)
    s = sim.summary()
    assert s["n_trading"] == CFG.n_trading
    assert s["n_banking"] == CFG.n_banking
    assert s["n_factor_days"] > 250
    fx = sim.fx_rates

    # Step 2 — 数据校验 + 参数加载
    issues = validate_data(sim)
    assert issues == []
    params = load_params()
    assert params.param_version
    assert len(params.bucket_names) == 7

    # Step 3/4 — 交易账户敞口 + 银行账户 IRRBB
    exposure = compute_exposures(sim.trading_positions, fx, params)
    irrbb = compute_irrbb(sim.banking_positions, fx, params)
    exp_summary = exposure.summary()
    assert exp_summary["interest_rate"] != 0 or exp_summary["fx"] != 0
    assert len(irrbb.gap_table) == 7
    assert irrbb.gap_table["gap"].abs().max() > 0

    # Step 5 — VaR / sVaR / 内部模型法资本
    var_result = compute_var(sim.trading_positions, sim.factor_returns, fx, params)
    v = var_result.summary()
    assert v["historical_var_10d"] > 0
    assert v["svar_today"] > 0
    assert v["capital"] > 0
    # 监管口径 = 历史模拟 10d；资本 = m×max(VaR均值,VaR当日)+m×max(sVaR均值,sVaR当日)
    assert v["var_today"] == v["historical_var_10d"]
    assert v["capital"] == pytest.approx(
        var_result.multiplier * (max(v["var_avg"], v["var_today"]) + max(v["svar_avg"], v["svar_today"])), rel=1e-9
    )

    # Step 6 — 标准法资本
    standard = compute_standard_capital(sim.trading_positions, fx, params)
    assert standard.total > 0
    assert standard.detail["capital"].sum() == standard.total

    # Step 7 — 压力测试（2 历史 + 8 假设 = 10 情景）
    stress = run_stress_test(
        StressTestInput(sim.trading_positions, fx, params, var_result, exposure, irrbb, sim.factor_returns)
    )
    assert len(stress.scenarios) == 10
    assert stress.worst_loss >= 0.0
    assert stress.n_breached >= 0

    # Step 8 — 回测 + 限额
    backtest = run_backtest(var_result, params)
    assert backtest.horizon_days > 0
    assert backtest.zone in ("绿区", "黄区", "红区")
    limits = monitor_limits(var_result, exposure, params)
    assert limits.n_breaches >= 0
    assert len(limits.table) == 7

    # Step 9 — What-If
    whatif = run_whatif(
        sim.trading_positions,
        sim.factor_returns,
        fx,
        params,
        actions=[
            {"type": "add_position", "risk_category": "利率", "amount": 5e8, "direction": 1, "duration": 4.0},
            {"type": "reduce_position", "risk_category": "汇率", "amount": 2e8},
        ],
    )
    assert len(whatif.action_descriptions) == 2
    assert whatif.after["exposure_interest_rate"] == pytest.approx(whatif.before["exposure_interest_rate"] + 5e8)
    assert whatif.delta["var_10d"] == pytest.approx(whatif.after["var_10d"] - whatif.before["var_10d"])

    # Step 10a — 报表 / CSV / JSON / Excel
    report_data = ReportData(
        exposure=exposure,
        irrbb=irrbb,
        var=var_result,
        standard=standard,
        stress=stress,
        backtest=backtest,
        limits=limits,
        whatif=whatif,
        data_summary=s,
        validate_issues=issues,
    )
    sections = build_report_sections(report_data)
    assert sections and sections[0]["title"].startswith("一、")

    md_path = export_markdown_report(report_data, os.path.join(out, "mktrisk_report.md"))
    xlsx_path = export_excel(report_data, os.path.join(out, "mktrisk_report.xlsx"))
    json_path = export_metrics_json(report_data, os.path.join(out, "metrics.json"))
    result_csvs = export_results_csv(report_data, out)
    data_csvs = save_to_csv(sim, out)

    assert os.path.exists(md_path) and os.path.getsize(md_path) > 0
    assert os.path.exists(xlsx_path) and os.path.getsize(xlsx_path) > 0
    assert os.path.exists(json_path)
    for path in list(result_csvs.values()) + list(data_csvs.values()):
        assert os.path.exists(path) and os.path.getsize(path) > 0

    with open(md_path, encoding="utf-8") as fh:
        md_text = fh.read()
    assert "市场风险计量报告" in md_text
    assert "标准法" in md_text and "压力测试" in md_text and "IRRBB" in md_text

    with open(json_path, encoding="utf-8") as fh:
        payload = json.load(fh)
    assert payload["engine_version"] == ENGINE_VERSION
    assert payload["param_version"] == params.param_version
    assert payload["var"]["var_today"] is not None
    assert payload["stress"]["n_scenarios"] == 10

    # Step 10b — 可视化（含收益率曲线）
    rate_factors = ["RATE_3M", "RATE_1Y", "RATE_5Y"]
    base_levels = sim.factor_levels[rate_factors].iloc[-1]
    stress_levels = base_levels * 1.02
    charts = generate_all_charts(
        ChartGenInput(
            pnl=var_result.pnl,
            var_1d=var_result.historical["var_1d"],
            var_series=var_result.var_series,
            gap_table=irrbb.gap_table,
            stress_df=stress.scenarios,
            rate_curve_base=base_levels.rename(lambda f: f.replace("RATE_", "")),
            rate_curve_stress=stress_levels.rename(lambda f: f.replace("RATE_", "")),
            output_dir=out,
        )
    )
    assert {"pnl_dist", "var_series", "gap_bars", "stress_mv", "rate_curve"} <= set(charts)
    for path in charts.values():
        assert os.path.exists(path) and os.path.getsize(path) > 0

    # Step 10c — 指标时序存储
    db_path = os.path.join(out, "mktrisk_history.db")
    assert (
        save_metrics(
            db_path,
            metrics=[
                (
                    "VaR_10d",
                    var_result.var_today,
                    float(params.limits["var_limit"]),
                    var_result.var_today > float(params.limits["var_limit"]),
                ),
                (
                    "sVaR",
                    var_result.svar_today,
                    float(params.limits["svar_limit"]),
                    var_result.svar_today > float(params.limits["svar_limit"]),
                ),
                ("内部模型法资本", var_result.capital, 0.0, False),
                ("标准法资本合计", standard.total, 0.0, False),
                ("NII冲击", irrbb.nii_impact, 0.0, False),
                ("EVE冲击", irrbb.eve_impact, 0.0, False),
            ],
            scenario="baseline",
            param_version=params.param_version,
        )
        == 6
    )
    with sqlite3.connect(db_path) as conn:
        rows = conn.execute("SELECT indicator, scenario FROM metric_history").fetchall()
    assert len(rows) == 6
    assert all(scenario == "baseline" for _, scenario in rows)
