"""端到端完整流水线测试（银行 FTP 客户转移定价）"""

import os

from ftp_engine import (
    CustomerProfitConfig,
    ReportData,
    ScenarioConfig,
    ScenarioData,
    aggregate_customer_profit,
    export_excel,
    export_markdown_report,
    generate_all_charts,
    run_ftp_pricing,
    run_rate_scenarios,
)


class TestFullPipeline:
    """端到端完整流水线验证"""

    @staticmethod
    def test_simulate_to_report(full_pipeline_data):
        """模拟数据 → 曲线 → FTP 定价 → 客户聚合 → 报表 全流程"""
        sim = full_pipeline_data
        base = sim.curve

        # 期限匹配法定价
        dep_ftp, loan_ftp = run_ftp_pricing(sim.deposits, sim.loans, base)
        assert len(dep_ftp) == len(sim.deposits)
        assert len(loan_ftp) == len(sim.loans)
        assert "ftp_rate" in dep_ftp.columns

        # 客户聚合
        profit_result = aggregate_customer_profit(dep_ftp, loan_ftp)
        assert len(profit_result.customer_profit) > 0
        assert "eva" in profit_result.customer_profit.columns

        # 报表导出（不依赖外部文件）
        summary = profit_result.summary()
        assert summary["n_customers"] > 0

    @staticmethod
    def test_scenario_and_charts(tmp_path, full_pipeline_data):
        """场景模拟 + 图表生成"""
        sim = full_pipeline_data
        base = sim.curve

        dep_ftp, loan_ftp = run_ftp_pricing(sim.deposits, sim.loans, base)
        profit = aggregate_customer_profit(dep_ftp, loan_ftp).customer_profit

        scenarios = run_rate_scenarios(
            ScenarioData(sim.deposits, sim.loans, base, profit),
            config=ScenarioConfig(),
        )
        assert set(scenarios.keys()) == {"up", "down"}

        charts = generate_all_charts(
            curves=[base, scenarios["up"].curve, scenarios["down"].curve],
            customer_profit=profit,
            output_dir=str(tmp_path),
        )
        assert len(charts) == 3
        for path in charts.values():
            assert os.path.exists(path)

    @staticmethod
    def test_export_files(tmp_path, full_pipeline_data):
        """Excel + Markdown 报表导出"""
        sim = full_pipeline_data
        base = sim.curve
        dep_ftp, loan_ftp = run_ftp_pricing(sim.deposits, sim.loans, base)
        profit = aggregate_customer_profit(dep_ftp, loan_ftp).customer_profit
        scenarios = run_rate_scenarios(
            ScenarioData(sim.deposits, sim.loans, base, profit),
            config=ScenarioConfig(),
        )

        report_data = ReportData(base.rate_table(), dep_ftp, loan_ftp, profit)
        excel = export_excel(
            report_data,
            scenarios,
            output_path=str(tmp_path / "ftp.xlsx"),
        )
        md = export_markdown_report(
            report_data,
            scenarios,
            output_path=str(tmp_path / "ftp.md"),
        )
        assert os.path.exists(excel)
        assert os.path.exists(md)

    @staticmethod
    def test_reproducibility(full_pipeline_data):
        """定价结果可复现"""
        sim = full_pipeline_data
        base = sim.curve
        dep1, loan1 = run_ftp_pricing(sim.deposits, sim.loans, base)
        dep2, loan2 = run_ftp_pricing(sim.deposits, sim.loans, base)
        assert dep1["ftp_rate"].sum() == dep2["ftp_rate"].sum()
        assert loan1["ftp_rate"].sum() == loan2["ftp_rate"].sum()

    @staticmethod
    def test_customer_profit_config_effect(full_pipeline_data):
        """资本成本率越高，EVA 越低"""
        sim = full_pipeline_data
        dep_ftp, loan_ftp = run_ftp_pricing(sim.deposits, sim.loans, sim.curve)
        low_cost = aggregate_customer_profit(
            dep_ftp,
            loan_ftp,
            CustomerProfitConfig(capital_cost_rate=0.05),
        ).customer_profit
        high_cost = aggregate_customer_profit(
            dep_ftp,
            loan_ftp,
            CustomerProfitConfig(capital_cost_rate=0.15),
        ).customer_profit
        assert high_cost["eva"].sum() < low_cost["eva"].sum()
