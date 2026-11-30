"""
流动性风险计量完整流水线演示脚本 (Liquidity Risk Pipeline Demo)
==============================================================

从模拟数据生成到监管指标、压力测试与报表输出的端到端流程，共 8 个步骤：
  Step 1 — 模拟数据生成：资产 / 负债 / 表外 / 市场辅助数据
  Step 2 — 数据校验与参数加载：pydantic 契约校验、监管系数版本（审计）
  Step 3 — 现金流分桶计算：到期分桶 + 行为模型，多币种缺口
  Step 4 — LCR 流动性覆盖率：HQLA 上限扣减 + 流入封顶 75%
  Step 5 — NSFR 净稳定资金比例：ASF / RSF 加权
  Step 6 — 辅助监管指标与告警：流动性比例 / 匹配率 / 充足率
  Step 7 — 压力测试与 What-If 仿真：三类情景 × 三档压力 + 生存周期
  Step 8 — 报表输出、可视化与指标时序存储

使用方法:
    cd bank-liqrisk-kit
    python agent/run_pipeline.py

⚠️ 本脚本输出结果仅供教学演示，监管系数为教学示意值，
不可直接用于银行生产合规与监管报送。
"""

import logging
import os
import sys

from liqrisk_engine.ledger_input import ChartGenInput, LedgerMetricInput, StressTestInput, WhatIfInput

# 允许直接 `python agent/run_pipeline.py` 时正确导入 liqrisk_engine
sys.path.extend([os.path.dirname(os.path.abspath(__file__))])

# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
logger = logging.getLogger("pipeline")
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(
        logging.Formatter(
            "%(asctime)s [%(levelname)s] %(name)s: %(message)s",
            "%Y-%m-%d %H:%M:%S",
        )
    )
    logger.addHandler(_handler)
logger.setLevel(logging.INFO)
logger.propagate = False


def _pct(v) -> str:
    if v is None or v == float("inf"):
        return "∞"
    return f"{v:.2%}"


def main():
    logger.info("=" * 70)
    logger.info("  流动性风险计量 — 完整流水线演示")
    logger.info("  Liquidity Risk Measurement Pipeline")
    logger.info("=" * 70)

    from liqrisk_engine import (
        ENGINE_VERSION,
        LiqriskSimulationConfig,
        ReportData,
        compute_all_metrics,
        compute_cashflows,
        compute_lcr,
        compute_nsfr,
        export_excel,
        export_markdown_report,
        export_metrics_json,
        export_results_csv,
        fx_weighted_sum,
        generate_all_charts,
        generate_liqrisk_data,
        load_params,
        run_stress_test,
        run_whatif,
        save_metrics,
        save_to_csv,
        validate_data,
    )

    output_dir = "output"
    os.makedirs(output_dir, exist_ok=True)

    # ========================================================================
    # Step 1: 模拟数据生成
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 1: 流动性风险模拟数据生成")
    logger.info("-" * 50)

    sim = generate_liqrisk_data(LiqriskSimulationConfig(seed=42))
    s = sim.summary()
    logger.info("  资产 %d 笔（合计 %.2f 亿元）", s["n_assets"], s["total_assets_cny"] / 1e8)
    logger.info("  负债+权益 %d 笔（合计 %.2f 亿元）", s["n_liabilities"], s["total_liabilities_cny"] / 1e8)
    logger.info(
        "  表外 %d 笔（名义 %.2f 亿元），币种 %s",
        s["n_off_balance"],
        s["off_balance_notional_cny"] / 1e8,
        "/".join(s["currencies"]),
    )

    # ========================================================================
    # Step 2: 数据校验与参数加载
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 2: 数据校验与监管参数加载")
    logger.info("-" * 50)

    issues = validate_data(sim)
    logger.info("  数据校验：%s", "通过" if not issues else f"{len(issues)} 项问题")
    for issue in issues[:5]:
        logger.warning("    %s", issue)

    params = load_params()
    logger.info("  监管参数版本：%s（引擎版本 %s）", params.param_version, ENGINE_VERSION)
    logger.info("  时间桶：%s", " / ".join(params.bucket_names))

    fx = sim.fx_rates

    # ========================================================================
    # Step 3: 现金流分桶计算
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 3: 现金流分桶计算（行为模型 + 多币种）")
    logger.info("-" * 50)

    cashflow = compute_cashflows(sim.assets, sim.liabilities, sim.off_balance, fx, params)
    cfs = cashflow.summary()
    logger.info(
        "  合并流入 %.2f 亿 / 流出 %.2f 亿，最低累计缺口 %.2f 亿",
        cfs["total_inflow"] / 1e8,
        cfs["total_outflow"] / 1e8,
        cfs["min_cumulative_gap"] / 1e8,
    )
    logger.info(
        "  本币流入 %.2f 亿，外币流入 %.2f 亿（折 CNY）",
        cashflow.domestic["inflow"].sum() / 1e8,
        cashflow.foreign["inflow"].sum() / 1e8,
    )

    # ========================================================================
    # Step 4: LCR 流动性覆盖率
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 4: LCR 流动性覆盖率")
    logger.info("-" * 50)

    lcr = compute_lcr(LedgerMetricInput(sim.assets, sim.liabilities, sim.off_balance, fx, params, "all"))
    logger.info("  LCR = %s（阈值 %s，%s）", _pct(lcr.lcr), _pct(lcr.threshold), "告警" if lcr.breached else "正常")
    logger.info(
        "  HQLA %.2f 亿 / NCOF %.2f 亿（流出 %.2f 亿 − 封顶后流入 %.2f 亿）",
        lcr.hqla / 1e8,
        lcr.ncof / 1e8,
        lcr.outflow / 1e8,
        lcr.inflow_capped / 1e8,
    )

    # ========================================================================
    # Step 5: NSFR 净稳定资金比例
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 5: NSFR 净稳定资金比例")
    logger.info("-" * 50)

    nsfr = compute_nsfr(LedgerMetricInput(sim.assets, sim.liabilities, sim.off_balance, fx, params, "all"))
    logger.info(
        "  NSFR = %s（阈值 %s，%s）", _pct(nsfr.nsfr), _pct(nsfr.threshold), "告警" if nsfr.breached else "正常"
    )
    logger.info("  ASF %.2f 亿 / RSF %.2f 亿", nsfr.asf / 1e8, nsfr.rsf / 1e8)

    # ========================================================================
    # Step 6: 辅助监管指标与告警
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 6: 辅助监管指标与告警")
    logger.info("-" * 50)

    metrics = compute_all_metrics(LedgerMetricInput(sim.assets, sim.liabilities, sim.off_balance, fx, params, "all"))
    logger.info(
        "  流动性比例 = %s（阈值 %s）", _pct(metrics.liquidity_ratio.value), _pct(metrics.liquidity_ratio.threshold)
    )
    logger.info("  流动性匹配率 = %s（阈值 %s）", _pct(metrics.match_ratio.value), _pct(metrics.match_ratio.threshold))
    logger.info(
        "  优质流动性资产充足率 = %s（阈值 %s）",
        _pct(metrics.hqla_adequacy.value),
        _pct(metrics.hqla_adequacy.threshold),
    )
    logger.info("  告警指标：%d 项", len(metrics.alerts))
    for _, row in metrics.alerts.iterrows():
        logger.warning("    [%s] 值 %s < 阈值 %s", row["indicator"], _pct(row["value"]), _pct(row["threshold"]))

    # ========================================================================
    # Step 7: 压力测试与 What-If 仿真
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 7: 压力测试与 What-If 仿真")
    logger.info("-" * 50)

    stress = run_stress_test(
        StressTestInput(
            sim.assets,
            sim.liabilities,
            sim.off_balance,
            fx,
            params,
            cashflow=cashflow,
            lcr_result=lcr,
        )
    )
    ss = stress.summary()
    logger.info(
        "  基期生存周期：%s 天",
        ss["baseline_survival_days"] if ss["baseline_survival_days"] is not None else "全桶存活",
    )
    logger.info(
        "  最不利情景：%s，压力后 LCR %s，生存周期 %s 天",
        ss["worst_scenario"],
        _pct(ss["worst_stressed_lcr"]),
        ss["worst_survival_days"] if ss["worst_survival_days"] is not None else "全桶存活",
    )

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
    logger.info("  What-If：%s", "；".join(whatif.action_descriptions))
    logger.info(
        "    LCR %s → %s，NSFR %s → %s",
        _pct(whatif.before["lcr"]),
        _pct(whatif.after["lcr"]),
        _pct(whatif.before["nsfr"]),
        _pct(whatif.after["nsfr"]),
    )

    # ========================================================================
    # Step 8: 报表输出、可视化与指标时序存储
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 8: 报表输出、可视化与指标时序存储")
    logger.info("-" * 50)

    csv_paths = save_to_csv(sim, output_dir)
    report_data = ReportData(
        cashflow=cashflow,
        metrics=metrics,
        stress=stress,
        whatif=whatif,
        data_summary=s,
        validate_issues=issues,
    )
    md_path = export_markdown_report(report_data, os.path.join(output_dir, "liqrisk_report.md"))
    xlsx_path = export_excel(report_data, os.path.join(output_dir, "liqrisk_report.xlsx"))
    result_csvs = export_results_csv(report_data, output_dir)
    json_path = export_metrics_json(report_data, os.path.join(output_dir, "metrics.json"))

    # 可用流动性缓冲 = HQLA − 现金（生存曲线起点）
    cash_rows = sim.assets[sim.assets["product_type"] == "现金"]
    cash_cny = fx_weighted_sum(cash_rows["book_amount"], cash_rows["currency"], fx, "all")
    charts = generate_all_charts(
        ChartGenInput(
            cashflow=cashflow,
            metrics_list=[
                {"name": "LCR", "value": lcr.lcr if lcr.lcr != float("inf") else None, "threshold": lcr.threshold},
                {
                    "name": "NSFR",
                    "value": nsfr.nsfr if nsfr.nsfr != float("inf") else None,
                    "threshold": nsfr.threshold,
                },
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
            buffer=max(lcr.hqla - cash_cny, 0.0),
            output_dir=output_dir,
        )
    )

    db_path = os.path.join(output_dir, "liqrisk_history.db")
    save_metrics(db_path, metrics, scenario="baseline")

    logger.info("  输出文件:")
    all_paths = {
        **csv_paths,
        "markdown": md_path,
        "excel": xlsx_path,
        "metrics_json": json_path,
        "sqlite": db_path,
        **result_csvs,
        **charts,
    }
    for name, path in all_paths.items():
        if os.path.exists(path):
            logger.info("    OK %s: %s", name, path)

    logger.info("\n" + "=" * 70)
    logger.info("  OK - Liquidity risk pipeline finished!")
    logger.info("  Output directory: %s", os.path.abspath(output_dir))
    logger.info("=" * 70)


if __name__ == "__main__":
    main()
