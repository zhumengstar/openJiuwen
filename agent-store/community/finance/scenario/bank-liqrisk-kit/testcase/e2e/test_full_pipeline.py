"""端到端流水线测试：引擎全流程（不含 Web），产出真实文件。

对应 run_pipeline.py 的 Step 1~8：
    模拟数据 → 校验/参数 → 现金流分桶 → LCR → NSFR → 辅助指标
    → 压力测试/What-If → 报表 + 可视化 + 指标时序存储
"""

import json
import math
import os

from liqrisk_engine import (
    ENGINE_VERSION,
    LiqriskSimulationConfig,
    ReportData,
    build_report_sections,
    compute_all_metrics,
    compute_cashflows,
    compute_lcr,
    compute_nsfr,
    export_excel,
    export_markdown_report,
    export_metrics_json,
    export_results_csv,
    generate_all_charts,
    generate_liqrisk_data,
    load_history,
    load_params,
    run_stress_test,
    run_whatif,
    save_metrics,
    save_to_csv,
    validate_data,
)
from liqrisk_engine.ledger_input import (
    ChartGenInput,
    LedgerMetricInput,
    StressTestInput,
    WhatIfInput,
)

CFG = LiqriskSimulationConfig(n_assets=60, n_liabs=48, n_ob=18, seed=42, asset_scale=1.0e10)


def test_full_pipeline(tmp_path):
    """Step 1~8 全链路执行，断言指标合理且输出文件齐备。"""
    out = str(tmp_path)

    # Step 1 — 模拟数据
    sim = generate_liqrisk_data(CFG)
    s = sim.summary()
    assert s["n_assets"] == CFG.n_assets
    fx = sim.fx_rates

    # Step 2 — 数据校验 + 参数加载
    issues = validate_data(sim)
    assert issues == []
    params = load_params()
    assert params.param_version

    # Step 3 — 现金流分桶
    cashflow = compute_cashflows(sim.assets, sim.liabilities, sim.off_balance, fx, params)
    assert list(cashflow.overall.index) == params.bucket_names

    # Step 4/5 — LCR / NSFR
    lcr = compute_lcr(LedgerMetricInput(sim.assets, sim.liabilities, sim.off_balance, fx, params))
    nsfr = compute_nsfr(LedgerMetricInput(sim.assets, sim.liabilities, sim.off_balance, fx, params))
    assert lcr.hqla > 0
    assert math.isfinite(lcr.lcr) and lcr.lcr > 0
    assert nsfr.asf > 0 and nsfr.rsf > 0 and nsfr.nsfr > 0
    assert lcr.ncof == lcr.outflow - lcr.inflow_capped

    # Step 6 — 全指标 + 告警
    metrics = compute_all_metrics(LedgerMetricInput(sim.assets, sim.liabilities, sim.off_balance, fx, params))
    assert metrics.lcr.lcr == lcr.lcr
    assert metrics.nsfr.nsfr == nsfr.nsfr

    # Step 7 — 压力测试 + What-If
    stress = run_stress_test(
        StressTestInput(sim.assets, sim.liabilities, sim.off_balance, fx, params, cashflow=cashflow, lcr_result=lcr)
    )
    assert len(stress.details) == 9

    whatif = run_whatif(
        WhatIfInput(
            sim.assets,
            sim.liabilities,
            sim.off_balance,
            fx,
            params,
            actions=[
                {"type": "deposit_outflow", "amount": 5e8, "deposit_type": "retail"},
                {"type": "add_bond", "amount": 8e8, "hqla_level": "2A", "remaining_days": 730},
            ],
        )
    )
    assert len(whatif.action_descriptions) == 2

    # Step 8 — 报表 / 可视化 / 时序存储
    report_data = ReportData(
        cashflow=cashflow, metrics=metrics, stress=stress, whatif=whatif, data_summary=s, validate_issues=issues
    )
    sections = build_report_sections(report_data)
    assert sections and sections[0]["title"].startswith("一、")

    md_path = export_markdown_report(report_data, os.path.join(out, "liqrisk_report.md"))
    xlsx_path = export_excel(report_data, os.path.join(out, "liqrisk_report.xlsx"))
    json_path = export_metrics_json(report_data, os.path.join(out, "metrics.json"))
    result_csvs = export_results_csv(report_data, out)
    data_csvs = save_to_csv(sim, out)

    assert os.path.exists(md_path) and os.path.getsize(md_path) > 0
    assert os.path.exists(xlsx_path) and os.path.getsize(xlsx_path) > 0
    assert os.path.exists(json_path)
    for path in list(result_csvs.values()) + list(data_csvs.values()):
        assert os.path.exists(path)

    # Markdown 含关键章节
    with open(md_path, encoding="utf-8") as fh:
        md_text = fh.read()
    assert "流动性覆盖率" in md_text and "NSFR" in md_text and "压力测试" in md_text

    # metrics.json 结构
    with open(json_path, encoding="utf-8") as fh:
        payload = json.load(fh)
    assert payload["engine_version"] == ENGINE_VERSION
    assert payload["metrics"]["lcr"]["lcr"] is not None
    assert payload["stress"]["n_scenarios"] == 9

    # 图表（含压力对比与生存曲线）
    charts = generate_all_charts(
        ChartGenInput(
            cashflow=cashflow,
            metrics_list=[
                {"name": "LCR", "value": lcr.lcr, "threshold": lcr.threshold},
                {"name": "NSFR", "value": nsfr.nsfr, "threshold": nsfr.threshold},
                {
                    "name": "流动性比例",
                    "value": metrics.liquidity_ratio.value,
                    "threshold": metrics.liquidity_ratio.threshold,
                },
                {
                    "name": "流动性匹配率",
                    "value": metrics.match_ratio.value,
                    "threshold": metrics.match_ratio.threshold,
                },
                {
                    "name": "HQLA充足率",
                    "value": metrics.hqla_adequacy.value,
                    "threshold": metrics.hqla_adequacy.threshold,
                },
            ],
            stress_df=stress.scenarios,
            baseline_lcr=lcr.lcr,
            buffer=max(lcr.hqla, 0.0),
            output_dir=out,
        )
    )
    assert {"gap_stacked", "metrics_bar", "stress_lcr", "survival_curve"} <= set(charts)
    for path in charts.values():
        assert os.path.exists(path)

    # 指标时序存储
    db_path = os.path.join(out, "liqrisk_history.db")
    assert save_metrics(db_path, metrics, scenario="baseline") == 5
    history = load_history(db_path)
    assert len(history) == 5
