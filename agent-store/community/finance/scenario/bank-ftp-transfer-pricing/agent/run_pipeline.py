"""
银行 FTP 客户转移定价完整流水线演示脚本 (FTP Full Pipeline Demo)
================================================================

从模拟数据生成到客户盈利报告的端到端流程，共 7 个步骤：
  Step 1 — 模拟数据生成：合成负债端（存款）+ 资产端（贷款）+ 收益率曲线
  Step 2 — 构建 FTP 收益率曲线：绘制曲线形态
  Step 3 — FTP 定价（期限匹配法）：逐笔存贷业务计算 FTP 价格
  Step 4 — 现金流拆分法对比：分期还本贷款与期限匹配法的差异
  Step 5 — 客户维度聚合：客户利差拆分、EVA、识别高价值/亏损客户
  Step 6 — 利率场景模拟：升息/降息，观察客户由盈利转亏损
  Step 7 — 报表输出与可视化：Excel + Markdown + 图表

使用方法:
    cd bank-ftp-transfer-pricing
    python agent/run_pipeline.py

⚠️ 本脚本输出结果仅供教学演示，不代表任何银行 FTP 业务标准。
"""

import logging
import os
import sys

# 允许直接 `python agent/run_pipeline.py` 时正确导入 ftp_engine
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
    logger.info("  银行 FTP 客户转移定价 — 完整流水线演示")
    logger.info("  Bank Funds Transfer Pricing Pipeline")
    logger.info("=" * 70)

    from ftp_engine import (
        CustomerProfitConfig,
        FtpParams,
        ReportData,
        ScenarioConfig,
        ScenarioData,
        aggregate_customer_profit,
        build_base_curve,
        export_excel,
        export_markdown_report,
        generate_all_charts,
        generate_ftp_data,
        run_ftp_pricing,
        run_rate_scenarios,
    )

    output_dir = "output"
    os.makedirs(output_dir, exist_ok=True)

    # ========================================================================
    # Step 1: 模拟数据生成
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 1: 模拟银行存贷业务数据生成")
    logger.info("-" * 50)

    sim = generate_ftp_data()
    deposits = sim.deposits
    loans = sim.loans
    curve = sim.curve

    logger.info("  客户数量: %d", len(sim.customers))
    logger.info("  存款业务: %d 笔 (本金 %.0f 万)", len(deposits), deposits["principal"].sum() / 10000)
    logger.info("  贷款业务: %d 笔 (本金 %.0f 万)", len(loans), loans["principal"].sum() / 10000)

    # ========================================================================
    # Step 2: 构建收益率曲线
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 2: FTP 基准收益率曲线")
    logger.info("-" * 50)

    base = build_base_curve()
    for rec in base.to_records():
        logger.info("  %-4s (%.2f 年) : %.2f%%", rec["tenor"], rec["years"], rec["rate"] * 100)

    # ========================================================================
    # Step 3: FTP 定价（期限匹配法）
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 3: FTP 定价 — 期限匹配法")
    logger.info("-" * 50)

    params = FtpParams()
    dep_ftp, loan_ftp = run_ftp_pricing(deposits, loans, base, params, method="match_maturity")

    logger.info("  存款平均 FTP 价格: %.2f%%", dep_ftp["ftp_rate"].mean() * 100)
    logger.info("  存款平均合同利率: %.2f%%", dep_ftp["contract_rate"].mean() * 100)
    logger.info("  存款平均利差:     %.2f%%", dep_ftp["margin"].mean() * 100)
    logger.info("  贷款平均 FTP 价格: %.2f%%", loan_ftp["ftp_rate"].mean() * 100)
    logger.info("  贷款平均合同利率: %.2f%%", loan_ftp["contract_rate"].mean() * 100)
    logger.info("  贷款平均利差:     %.2f%%", loan_ftp["margin"].mean() * 100)

    # ========================================================================
    # Step 4: 现金流拆分法对比
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 4: FTP 定价 — 现金流拆分法对比")
    logger.info("-" * 50)

    dep_cf, loan_cf = run_ftp_pricing(deposits, loans, base, params, method="cashflow")
    amortizing = loan_cf[loan_cf["repayment_type"] == "分期还本"]
    if len(amortizing):
        diff = amortizing["ftp_rate"] - loan_ftp.loc[amortizing.index, "ftp_rate"]
        logger.info("  分期还本贷款 %d 笔", len(amortizing))
        logger.info("  现金流法 vs 期限匹配法 FTP 价差均值: %+.2f bps", diff.mean() * 10000)

    # ========================================================================
    # Step 5: 客户维度聚合 & EVA
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 5: 客户维度盈利聚合 & EVA")
    logger.info("-" * 50)

    profit_result = aggregate_customer_profit(
        dep_ftp,
        loan_ftp,
        CustomerProfitConfig(),
    )
    profit = profit_result.customer_profit

    logger.info("  客户总数: %d", len(profit))
    logger.info("  高价值客户: %d", len(profit_result.high_value_customers))
    logger.info("  亏损客户: %d", len(profit_result.loss_customers))
    logger.info("  客户合计 FTP 净收益: %.0f 万", profit["net_income"].sum() / 10000)
    logger.info("  客户合计 EVA:        %.0f 万", profit["eva"].sum() / 10000)

    logger.info("\n  Top 5 高价值客户:")
    for _, row in profit.head(5).iterrows():
        logger.info(
            "    %s  EVA=%+.0f  净收益=%+.0f  平均利差=%.2f%%",
            row["cust_id"],
            row["eva"],
            row["net_income"],
            row["avg_margin"] * 100,
        )

    logger.info("\n  Top 5 亏损客户:")
    for _, row in profit.sort_values("eva", ascending=True).head(5).iterrows():
        logger.info(
            "    %s  EVA=%+.0f  净收益=%+.0f  平均利差=%.2f%%",
            row["cust_id"],
            row["eva"],
            row["net_income"],
            row["avg_margin"] * 100,
        )

    # ========================================================================
    # Step 6: 利率场景模拟
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 6: 利率场景模拟（升息 / 降息）")
    logger.info("-" * 50)

    scenarios = run_rate_scenarios(
        ScenarioData(deposits, loans, base, profit),
        ftp_params=params,
        profit_config=CustomerProfitConfig(),
        config=ScenarioConfig(),
    )
    for name, res in scenarios.items():
        logger.info("  场景 %s (%+dbps): 盈亏翻转客户 %d 户", res.scenario, res.bps, len(res.transitions))

    # ========================================================================
    # Step 7: 报表输出与可视化
    # ========================================================================
    logger.info("\n" + "-" * 50)
    logger.info("Step 7: 报表输出与可视化")
    logger.info("-" * 50)

    curve_table = base.rate_table()

    from ftp_engine import save_to_csv

    csv_paths = save_to_csv(sim, output_dir)

    report_data = ReportData(curve_table, dep_ftp, loan_ftp, profit)
    excel_path = export_excel(
        report_data,
        scenarios,
        output_path=os.path.join(output_dir, "ftp_report.xlsx"),
    )
    md_path = export_markdown_report(
        report_data,
        scenarios,
        output_path=os.path.join(output_dir, "ftp_report.md"),
    )

    # 曲线场景图（基准 + 升息 + 降息）
    charts = generate_all_charts(
        curves=[base, scenarios["up"].curve, scenarios["down"].curve],
        customer_profit=profit,
        output_dir=output_dir,
    )

    logger.info("  输出文件:")
    for name, path in {**csv_paths, "excel": excel_path, "markdown": md_path, **charts}.items():
        if os.path.exists(path):
            logger.info("    OK %s: %s", name, path)

    logger.info("\n" + "=" * 70)
    logger.info("  OK - FTP transfer pricing pipeline finished!")
    logger.info("  Output directory: %s", os.path.abspath(output_dir))
    logger.info("=" * 70)


if __name__ == "__main__":
    main()
