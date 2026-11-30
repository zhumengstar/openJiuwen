"""
市场风险计量完整流水线演示脚本 (Market Risk Pipeline Demo)
=========================================================

从模拟数据生成到 VaR/资本/压力测试与报表输出的端到端流程，共 10 个步骤：
  Step 1  — 模拟数据生成：交易/银行账户头寸 + 风险因子时序
  Step 2  — 数据校验与参数加载：契约校验、参数版本（审计）
  Step 3  — 敞口计量：交易账户净敞口（分风险类型）
  Step 4  — IRRBB：银行账户重定价缺口 + NII/EVE 冲击
  Step 5  — VaR/sVaR：参数法 / 历史模拟 / 蒙特卡洛 + 内部模型法资本
  Step 6  — 标准法资本：利率/汇率/股票/商品分项汇总
  Step 7  — 压力测试：历史情景 + 假设情景
  Step 8  — VaR 回测（监管三色区）与限额监测
  Step 9  — What-If 仿真
  Step 10 — 报表输出、可视化与指标时序存储

使用方法:
    cd bank-mktrisk-kit
    python agent/run_pipeline.py

⚠️ 本脚本输出结果仅供教学演示，监管系数为教学示意值，
不可直接用于银行生产合规与监管报送。
"""

import logging
import os
import sys

from mktrisk_engine.call_inputs import ChartGenInput, StressTestInput

# 允许直接 `python agent/run_pipeline.py` 时正确导入 mktrisk_engine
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


def _yi(v) -> str:
    """元 → 亿元字符串。"""
    return f"{v / 1e8:,.2f} 亿元"


def main():
    logger.info("=" * 70)
    logger.info("  市场风险计量 — 完整流水线演示")
    logger.info("  Market Risk Measurement Pipeline")
    logger.info("=" * 70)

    from mktrisk_engine import (
        ENGINE_VERSION,
        MktriskSimulationConfig,
        ReportData,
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

    output_dir = "output"
    os.makedirs(output_dir, exist_ok=True)

    # ========================================================================
    # Step 1: 模拟数据生成
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 1: 市场风险模拟数据生成")
    logger.info("-" * 50)

    sim = generate_mktrisk_data(MktriskSimulationConfig(seed=42))
    s = sim.summary()
    logger.info(
        "  交易头寸 %d 笔（市值 %s），银行头寸 %d 笔（余额 %s）",
        s["n_trading"],
        _yi(s["trading_mv_cny"]),
        s["n_banking"],
        _yi(s["banking_balance_cny"]),
    )
    logger.info("  风险因子时序 %d 天 × %d 个因子（含压力窗口）", s["n_factor_days"], len(s["risk_factors"]))

    # ========================================================================
    # Step 2: 数据校验与参数加载
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 2: 数据校验与参数加载")
    logger.info("-" * 50)

    issues = validate_data(sim)
    logger.info("  数据校验：%s", "通过" if not issues else f"{len(issues)} 项问题")
    for issue in issues[:5]:
        logger.warning("    %s", issue)

    params = load_params()
    logger.info("  参数版本：%s（引擎版本 %s）", params.param_version, ENGINE_VERSION)
    logger.info("  重定价桶：%s", " / ".join(params.bucket_names))

    fx = sim.fx_rates

    # ========================================================================
    # Step 3: 交易账户敞口计量
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 3: 交易账户敞口计量（净敞口）")
    logger.info("-" * 50)

    exposure = compute_exposures(sim.trading_positions, fx, params)
    ex = exposure.summary()
    logger.info(
        "  利率净敞口 %s / 汇率 %s / 股票 %s / 商品 %s",
        _yi(ex["interest_rate"]),
        _yi(ex["fx"]),
        _yi(ex["equity"]),
        _yi(ex["commodity"]),
    )

    # ========================================================================
    # Step 4: IRRBB
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 4: 银行账户利率风险 IRRBB")
    logger.info("-" * 50)

    irrbb = compute_irrbb(sim.banking_positions, fx, params)
    isum = irrbb.summary()
    logger.info(
        "  NII 变动 %s（%d bp 冲击）/ EVE 变动 %s（%d bp 冲击）",
        _yi(isum["nii_impact"]),
        int(isum["nii_shock_bp"]),
        _yi(isum["eve_impact"]),
        int(isum["eve_shock_bp"]),
    )

    # ========================================================================
    # Step 5: VaR / sVaR
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 5: VaR / sVaR 与内部模型法资本")
    logger.info("-" * 50)

    var_result = compute_var(sim.trading_positions, sim.factor_returns, fx, params)
    vsum = var_result.summary()
    logger.info(
        "  参数法 10d-VaR %s / 历史模拟 %s / 蒙特卡洛 %s",
        _yi(vsum["parametric_var_10d"]),
        _yi(vsum["historical_var_10d"]),
        _yi(vsum["montecarlo_var_10d"]),
    )
    logger.info(
        "  监管口径 VaR %s（均值 %s），sVaR %s（均值 %s），压力窗口 %s",
        _yi(vsum["var_today"]),
        _yi(vsum["var_avg"]),
        _yi(vsum["svar_today"]),
        _yi(vsum["svar_avg"]),
        list(vsum["stress_window"]),
    )
    logger.info("  内部模型法市场风险资本 %s", _yi(vsum["capital"]))

    # ========================================================================
    # Step 6: 标准法资本
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 6: 标准法资本计量")
    logger.info("-" * 50)

    standard = compute_standard_capital(sim.trading_positions, fx, params)
    stsum = standard.summary()
    logger.info(
        "  标准法合计 %s（利率 %s / 汇率 %s / 股票 %s / 商品 %s）",
        _yi(stsum["total"]),
        _yi(stsum["interest_rate"]),
        _yi(stsum["fx"]),
        _yi(stsum["equity"]),
        _yi(stsum["commodity"]),
    )

    # ========================================================================
    # Step 7: 压力测试
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 7: 压力测试（历史情景 + 假设情景）")
    logger.info("-" * 50)

    stress = run_stress_test(
        StressTestInput(sim.trading_positions, fx, params, var_result, exposure, irrbb, sim.factor_returns)
    )
    st = stress.summary()
    logger.info(
        "  %d 个情景，最不利「%s」损失 %s，击穿限额 %d 个",
        st["n_scenarios"],
        st["worst_scenario"],
        _yi(st["worst_loss"]),
        st["n_breached"],
    )

    # ========================================================================
    # Step 8: 回测与限额
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 8: VaR 回测与限额监测")
    logger.info("-" * 50)

    backtest = run_backtest(var_result, params)
    bsum = backtest.summary()
    logger.info(
        "  回测：%d 日窗口突破 %d 次（%s，附加 +%.2f，模型%s）",
        bsum["horizon_days"],
        bsum["n_exceptions"],
        bsum["zone"],
        bsum["plus_factor"],
        "不被接受" if bsum["model_rejected"] else "可接受",
    )

    limits = monitor_limits(var_result, exposure, params)
    lsum = limits.summary()
    logger.info(
        "  限额：预警 %d 项 / 超限 %d 项（%s）",
        lsum["n_warnings"],
        lsum["n_breaches"],
        "，".join(lsum["breached_limits"]) if lsum["breached_limits"] else "无",
    )

    # ========================================================================
    # Step 9: What-If 仿真
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 9: What-If 仿真")
    logger.info("-" * 50)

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
    logger.info("  动作：%s", "；".join(whatif.action_descriptions))
    logger.info(
        "    VaR %s → %s，内部模型法资本 %s → %s",
        _yi(whatif.before["var_10d"]),
        _yi(whatif.after["var_10d"]),
        _yi(whatif.before["capital_im"]),
        _yi(whatif.after["capital_im"]),
    )

    # ========================================================================
    # Step 10: 报表输出、可视化与指标时序存储
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 10: 报表输出、可视化与指标时序存储")
    logger.info("-" * 50)

    csv_paths = save_to_csv(sim, output_dir)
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
    md_path = export_markdown_report(report_data, os.path.join(output_dir, "mktrisk_report.md"))
    xlsx_path = export_excel(report_data, os.path.join(output_dir, "mktrisk_report.xlsx"))
    result_csvs = export_results_csv(report_data, output_dir)
    json_path = export_metrics_json(report_data, os.path.join(output_dir, "metrics.json"))

    # 收益率曲线（基期 = 最新水平）
    rate_factors = ["RATE_3M", "RATE_1Y", "RATE_5Y"]
    base_levels = sim.factor_levels[rate_factors].iloc[-1]
    stress_levels = sim.factor_levels[rate_factors].iloc[-1].copy()
    for j, name in enumerate(["3M", "1Y", "5Y"]):
        stress_levels[f"RATE_{name}"] = base_levels[f"RATE_{name}"] * 1.02  # 示意压力后曲线上移
    charts = generate_all_charts(
        ChartGenInput(
            pnl=var_result.pnl,
            var_1d=var_result.historical["var_1d"],
            var_series=var_result.var_series,
            gap_table=irrbb.gap_table,
            stress_df=stress.scenarios,
            rate_curve_base=base_levels.rename(lambda f: f.replace("RATE_", "")),
            rate_curve_stress=stress_levels.rename(lambda f: f.replace("RATE_", "")),
            output_dir=output_dir,
        )
    )

    # 指标历史（VaR/资本/超限标记）
    save_metrics(
        os.path.join(output_dir, "mktrisk_history.db"),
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

    logger.info("  输出文件:")
    all_paths = {
        **csv_paths,
        "markdown": md_path,
        "excel": xlsx_path,
        "metrics_json": json_path,
        **result_csvs,
        **charts,
    }
    for name, path in all_paths.items():
        if os.path.exists(path):
            logger.info("    OK %s: %s", name, path)

    logger.info("\n" + "=" * 70)
    logger.info("  OK - Market risk pipeline finished!")
    logger.info("  Output directory: %s", os.path.abspath(output_dir))
    logger.info("=" * 70)


if __name__ == "__main__":
    main()
