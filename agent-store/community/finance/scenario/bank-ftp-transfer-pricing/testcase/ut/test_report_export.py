"""报表输出 & 可视化单元测试"""

import os

from ftp_engine import (
    ReportData,
    ScenarioData,
    aggregate_customer_profit,
    export_excel,
    export_markdown_report,
    generate_all_charts,
    run_ftp_pricing,
)


class TestReportExport:
    """报表与图表输出测试"""

    @staticmethod
    def priced(base_curve, ftp_data):
        dep_ftp, loan_ftp = run_ftp_pricing(ftp_data.deposits, ftp_data.loans, base_curve)
        profit = aggregate_customer_profit(dep_ftp, loan_ftp).customer_profit
        return ReportData(base_curve.rate_table(), dep_ftp, loan_ftp, profit)

    @staticmethod
    def test_export_excel(tmp_path, base_curve, ftp_data):
        data = TestReportExport.priced(base_curve, ftp_data)
        path = str(tmp_path / "report.xlsx")
        out = export_excel(data, output_path=path)
        assert os.path.exists(out)
        assert os.path.getsize(out) > 0

    @staticmethod
    def test_export_markdown(tmp_path, base_curve, ftp_data):
        data = TestReportExport.priced(base_curve, ftp_data)
        path = str(tmp_path / "report.md")
        out = export_markdown_report(data, output_path=path)
        assert os.path.exists(out)
        with open(out, encoding="utf-8") as f:
            content = f.read()
        assert "免责" in content or "教学演示" in content
        assert "高价值客户" in content or "客户盈利" in content

    @staticmethod
    def test_export_markdown_with_scenarios(tmp_path, base_curve, ftp_data):
        from ftp_engine import run_rate_scenarios

        dep_ftp, loan_ftp = run_ftp_pricing(ftp_data.deposits, ftp_data.loans, base_curve)
        profit = aggregate_customer_profit(dep_ftp, loan_ftp).customer_profit
        scenarios = run_rate_scenarios(
            ScenarioData(ftp_data.deposits, ftp_data.loans, base_curve, profit),
            config=None,
        )
        path = str(tmp_path / "report_scen.md")
        data = ReportData(base_curve.rate_table(), dep_ftp, loan_ftp, profit)
        out = export_markdown_report(data, scenarios, output_path=path)
        with open(out, encoding="utf-8") as f:
            content = f.read()
        assert "场景" in content

    @staticmethod
    def test_generate_charts(tmp_path, base_curve, ftp_data):
        from ftp_engine import build_scenario_curve

        data = TestReportExport.priced(base_curve, ftp_data)
        charts = generate_all_charts(
            curves=[base_curve, build_scenario_curve(base_curve, 50)],
            customer_profit=data.customer_profit,
            output_dir=str(tmp_path),
        )
        for name, path in charts.items():
            assert os.path.exists(path), f"图表 {name} 未生成"
