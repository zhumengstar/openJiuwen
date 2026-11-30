"""
操作风险计量完整流水线演示脚本 (Operational Risk Pipeline Demo)
==============================================================

从模拟数据生成到监管资本与报表输出的端到端流程，共 8 个步骤：
  Step 1 — 模拟数据生成：损失事件 / RCSA / KRI / 情景 / 损益表
  Step 2 — 损失数据收集（LDC）：按条线 / 事件类型聚合
  Step 3 — 风险与控制自评估（RCSA）：残余风险矩阵与高风险单元
  Step 4 — 关键风险指标（KRI）：三态判定与违规汇总
  Step 5 — 情景分析：蒙特卡洛聚合（EL / VaR / UL）
  Step 6 — 监管资本计量：基本指标法 + 新标准法（TSA）
  Step 7 — 实验扩展（非监管）：Logistic 评分 + 异常检测
  Step 8 — 报表输出与可视化

使用方法:
    cd bank-oprisk-kit
    python agent/run_pipeline.py

⚠️ 本脚本输出结果仅供教学演示，不代表任何银行操作风险计量标准，
不可直接用于银行生产合规。
"""

import logging
import os
import sys

# 允许直接 `python agent/run_pipeline.py` 时正确导入 oprisk_engine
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


def main():
    logger.info("=" * 70)
    logger.info("  操作风险计量 — 完整流水线演示")
    logger.info("  Operational Risk Measurement Pipeline")
    logger.info("=" * 70)

    from oprisk_engine import (
        OpriskSimulationConfig,
        ReportData,
        ScenarioConfig,
        TsaConfig,
        annual_loss_totals,
        collect_loss_data,
        compute_bia,
        compute_tsa,
        detect_anomalies,
        evaluate_kri,
        export_excel,
        export_markdown_report,
        generate_all_charts,
        generate_oprisk_data,
        run_rcsa,
        run_scenario_analysis,
        save_to_csv,
        score_severity_probability,
    )

    output_dir = "output"
    os.makedirs(output_dir, exist_ok=True)

    # ========================================================================
    # Step 1: 模拟数据生成
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 1: 操作风险模拟数据生成")
    logger.info("-" * 50)

    sim = generate_oprisk_data(OpriskSimulationConfig(seed=42))
    logger.info(
        "  损失事件: %d 笔（损失总额 %.2f 万）", len(sim.loss_events), sim.loss_events["loss_amount"].sum() / 10000
    )
    logger.info("  RCSA 评估: %d 条（单元 %d 个）", len(sim.rcsa_records), sim.rcsa_records["unit_id"].nunique())
    logger.info("  KRI 指标: %d 条", len(sim.kri_records))
    logger.info("  情景定义: %d 条", len(sim.scenarios))
    logger.info("  损益表: %d 年", len(sim.income_statement))

    # ========================================================================
    # Step 2: 损失数据收集（LDC）
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 2: 损失数据收集（LDC）")
    logger.info("-" * 50)

    loss_stats = collect_loss_data(sim.loss_events)
    logger.info(
        "  事件 %d 笔，损失总额 %.2f 万，净损失 %.2f 万",
        loss_stats.total_events,
        loss_stats.total_loss / 10000,
        loss_stats.total_net_loss / 10000,
    )
    logger.info(
        "  99.9%% 分位严重度: %.2f 万，最大单笔: %.2f 万",
        loss_stats.severity_stats["p999"] / 10000,
        loss_stats.severity_stats["max"] / 10000,
    )

    # ========================================================================
    # Step 3: 风险与控制自评估（RCSA）
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 3: 风险与控制自评估（RCSA）")
    logger.info("-" * 50)

    rcsa = run_rcsa(sim.rcsa_records)
    logger.info("  平均残余风险等级: %.2f", rcsa.avg_residual)
    logger.info("  高风险单元（残余≥4）: %d 个", rcsa.high_risk_units["unit_id"].nunique())

    # ========================================================================
    # Step 4: 关键风险指标（KRI）
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 4: 关键风险指标（KRI）")
    logger.info("-" * 50)

    kri = evaluate_kri(sim.kri_records)
    sc = kri.status_counts
    logger.info("  正常 %d / 预警 %d / 超限 %d", sc.get("正常", 0), sc.get("预警", 0), sc.get("超限", 0))

    # ========================================================================
    # Step 5: 情景分析（蒙特卡洛）
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 5: 情景分析（蒙特卡洛）")
    logger.info("-" * 50)

    scenario = run_scenario_analysis(sim.scenarios, config=ScenarioConfig())
    logger.info(
        "  情景 %d 条，组合 EL %.2f 万 / VaR %.2f 万 / UL %.2f 万",
        len(scenario.scenarios),
        scenario.total_expected_loss / 10000,
        scenario.total_var / 10000,
        scenario.total_unexpected_loss / 10000,
    )

    # ========================================================================
    # Step 6: 监管资本计量（基本指标法 + 新标准法）
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 6: 监管资本计量（基本指标法 + 新标准法）")
    logger.info("-" * 50)

    gross_incomes = sim.income_statement["gross_income"].tolist()
    annual_losses = annual_loss_totals(sim.loss_events)

    bia = compute_bia(gross_incomes)
    logger.info("  基本指标法（BIA）资本: %.2f 万（α=%.0f%%）", bia.capital / 10000, bia.alpha * 100)

    tsa = compute_tsa(sim.income_statement, annual_losses, config=TsaConfig())
    logger.info(
        "  新标准法（TSA）: BI=%.2f 万 BIC=%.2f 万 ILM=%.4f ORC=%.2f 万",
        tsa.bi / 10000,
        tsa.bic / 10000,
        tsa.ilm,
        tsa.orc / 10000,
    )

    # ========================================================================
    # Step 7: 实验扩展（非监管）
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 7: 实验扩展（非监管，仅供学习）")
    logger.info("-" * 50)

    logistic = score_severity_probability(sim.loss_events)
    logger.info("  Logistic 严重度评分准确率: %.2f%%（不能替代监管资本）", logistic["accuracy"] * 100)

    anomaly = detect_anomalies(sim.loss_events["loss_amount"].to_numpy(), method="iqr")
    logger.info("  异常损失事件检测（IQR）: %d 条", anomaly.n_anomalies)

    # ========================================================================
    # Step 8: 报表输出与可视化
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 8: 报表输出与可视化")
    logger.info("-" * 50)

    csv_paths = save_to_csv(sim, output_dir)
    report_data = ReportData(
        loss_stats=loss_stats,
        rcsa=rcsa,
        kri=kri,
        scenario=scenario,
        bia=bia,
        tsa=tsa,
        logistic=logistic,
        anomaly=anomaly,
    )
    md_path = export_markdown_report(
        report_data,
        os.path.join(output_dir, "oprisk_report.md"),
    )
    excel_path = export_excel(
        report_data,
        os.path.join(output_dir, "oprisk_report.xlsx"),
    )
    charts = generate_all_charts(
        loss_amounts=sim.loss_events["loss_amount"].tolist(),
        risk_matrix=rcsa.risk_matrix,
        capital={"bia": bia.capital, "tsa": tsa.orc},
        status_counts=kri.status_counts,
        output_dir=output_dir,
    )

    logger.info("  输出文件:")
    for name, path in {**csv_paths, "markdown": md_path, "excel": excel_path, **charts}.items():
        if os.path.exists(path):
            logger.info("    OK %s: %s", name, path)

    logger.info("\n" + "=" * 70)
    logger.info("  OK - Operational risk pipeline finished!")
    logger.info("  Output directory: %s", os.path.abspath(output_dir))
    logger.info("=" * 70)


if __name__ == "__main__":
    main()
