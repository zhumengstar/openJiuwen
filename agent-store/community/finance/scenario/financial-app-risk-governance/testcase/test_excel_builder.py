# -*- coding: utf-8 -*-
"""excel_builder.py 单元测试：Excel 报表生成。

测试 6 个工作表的生成、结构、内容正确性。
"""

import io
from openpyxl import load_workbook


class TestBuildWorkbook:
    """build_workbook 报表生成测试。"""

    @staticmethod
    def _build_wb(app_ctx, apps=None, cover=None):
        """辅助：生成 Workbook 并加载到内存。"""
        from app.excel_builder import build_workbook
        from app.state import get_all_apps
        if apps is None:
            apps = get_all_apps()
        if cover is None:
            cover = {
                'org_name': '测试银行',
                'credit_code': '91100000X',
                'report_period': '2026年度',
                'submit_date': '2026-10-12',
                'contact_person': '联系人甲',
                'contact_phone': '138****0000',
                'leader_sign': '经理甲',
                'regulator_contact': '员工甲',
            }
        wb = build_workbook(cover, apps)
        return wb

    @staticmethod
    def test_generates_six_sheets(app_ctx):
        """生成 6 个工作表。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        assert len(wb.sheetnames) == 6

    @staticmethod
    def test_sheet_names(app_ctx):
        """工作表名称正确。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        expected = ['封面', '监管报送矩阵', '五维打分明细', '风险分级判定', '风险管控矩阵', '风险等级统计']
        assert wb.sheetnames == expected

    @staticmethod
    def test_cover_sheet_title(app_ctx):
        """封面含主标题。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        ws = wb['封面']
        title = ws['B2'].value
        assert '风险分类分级' in title

    @staticmethod
    def test_cover_sheet_org_name(app_ctx):
        """封面含机构名称。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        ws = wb['封面']
        # 机构名称在 D8
        assert ws['D8'].value == '测试银行'

    @staticmethod
    def test_main_matrix_has_headers(app_ctx):
        """监管报送矩阵含表头。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        ws = wb['监管报送矩阵']
        headers = [ws.cell(2, c).value for c in range(1, 13)]
        assert '应用名称' in headers
        assert '风险等级' in headers

    @staticmethod
    def test_main_matrix_app_count(app_ctx):
        """监管报送矩阵含全部 22 条应用数据。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        ws = wb['监管报送矩阵']
        # 表头在第 2 行，数据从第 3 行开始
        count = 0
        for row in ws.iter_rows(min_row=3, values_only=True):
            if row[1]:  # 应用名称列非空
                count += 1
        assert count == 22

    @staticmethod
    def test_detail_sheet_has_110_rows(app_ctx):
        """五维打分明细含 22 应用 × 5 维度 = 110 行数据。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        ws = wb['五维打分明细']
        count = 0
        for row in ws.iter_rows(min_row=3, values_only=True):
            if row[0]:  # 应用名称列非空
                count += 1
        assert count == 110

    @staticmethod
    def test_judgment_sheet_has_22_rows(app_ctx):
        """风险分级判定含 22 行数据。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        ws = wb['风险分级判定']
        count = 0
        for row in ws.iter_rows(min_row=3, values_only=True):
            if row[0]:
                count += 1
        assert count == 22

    @staticmethod
    def test_control_sheet_has_4_levels(app_ctx):
        """风险管控矩阵含 4 个等级。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        ws = wb['风险管控矩阵']
        levels = []
        for row in ws.iter_rows(min_row=3, max_row=6, values_only=True):
            if row[0]:
                levels.append(row[0])
        assert '高风险' in levels
        assert '中高风险' in levels
        assert '中风险' in levels
        assert '低风险' in levels

    @staticmethod
    def test_stats_sheet_has_4_levels(app_ctx):
        """风险等级统计含 4 个等级。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        ws = wb['风险等级统计']
        levels = []
        for row in ws.iter_rows(min_row=3, max_row=6, values_only=True):
            if row[0]:
                levels.append(row[0])
        assert len(levels) == 4

    @staticmethod
    def test_stats_sheet_counts_sum(app_ctx):
        """统计表数量之和 = 22。"""
        wb = TestBuildWorkbook._build_wb(app_ctx)
        ws = wb['风险等级统计']
        total = 0
        for row in ws.iter_rows(min_row=3, max_row=6, values_only=True):
            if row[1]:
                total += row[1]
        assert total == 22

    @staticmethod
    def test_build_with_empty_apps(app_ctx):
        """空应用列表也能生成报表。"""
        wb = TestBuildWorkbook._build_wb(app_ctx, apps=[], cover={'org_name': '', 'credit_code': '',
                                                       'report_period': '', 'submit_date': '',
                                                       'contact_person': '', 'contact_phone': '',
                                                       'leader_sign': '', 'regulator_contact': ''})
        assert len(wb.sheetnames) == 6

    @staticmethod
    def test_build_with_custom_apps(app_ctx):
        """含自定义应用的报表生成。"""
        from app.excel_builder import build_workbook
        apps = [
            {'name': '自定义应用', 'dims': {'scenario': 'L3', 'scale': 'L2', 'impact': 'L3',
                                      'dependency': 'L3', 'complexity': 'L3'},
             'official': None, 'computed': '高风险', 'source': 'custom', 'trace': []},
        ]
        wb = build_workbook({'org_name': '测试'}, apps)
        ws = wb['监管报送矩阵']
        count = 0
        for row in ws.iter_rows(min_row=3, values_only=True):
            if row[1]:
                count += 1
        assert count == 1

    @staticmethod
    def test_classify_risk_local():
        """classify_risk_local 不依赖 Flask 上下文。"""
        from app.excel_builder import classify_risk_local
        # 高风险
        dims = {'scenario': 'L3', 'scale': 'L2', 'impact': 'L3',
                'dependency': 'L3', 'complexity': 'L3'}
        assert classify_risk_local(dims) == '高风险'
        # 低风险
        dims = {k: 'L1' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        assert classify_risk_local(dims) == '低风险'
