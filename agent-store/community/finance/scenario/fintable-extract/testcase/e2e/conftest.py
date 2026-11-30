"""E2E 测试 conftest — 生成 sample PDF 并提供测试 fixture"""

import json
import sys
from pathlib import Path

import pytest

_E2E_DIR = Path(__file__).resolve().parent
_BACKEND_DIR = _E2E_DIR.parents[1] / "dryrun" / "backend"
_TEST_DATA = _E2E_DIR / "test-data"

if str(_BACKEND_DIR) not in sys.path:
    sys.path.append(str(_BACKEND_DIR))


def _generate_sample_pdf(output_path: str):
    """生成包含表格的 sample PDF 供 E2E 测试使用"""
    try:
        from reportlab.lib import colors
        from reportlab.lib.pagesizes import A4
        from reportlab.lib.styles import ParagraphStyle, getSampleStyleSheet
        from reportlab.pdfbase import pdfmetrics
        from reportlab.pdfbase.ttfonts import TTFont
        from reportlab.platypus import Paragraph, SimpleDocTemplate, Spacer, Table, TableStyle
    except ImportError:
        pytest.skip("reportlab 未安装，跳过 PDF 生成")

    # 注册中文字体
    _font_path = "C:/Windows/Fonts/msyh.ttc"
    if Path(_font_path).exists():
        pdfmetrics.registerFont(TTFont("YaHei", _font_path))
    else:
        _font_path = "C:/Windows/Fonts/simsun.ttc"
        if Path(_font_path).exists():
            pdfmetrics.registerFont(TTFont("YaHei", _font_path))
        else:
            pytest.skip("未找到中文字体，跳过 PDF 生成")

    doc = SimpleDocTemplate(output_path, pagesize=A4)
    styles = getSampleStyleSheet()

    # 创建中文样式
    cn_normal = ParagraphStyle("CNNormal", parent=styles["Normal"], fontName="YaHei", fontSize=12, leading=18)
    cn_title = ParagraphStyle("CNTitle", parent=styles["Title"], fontName="YaHei", fontSize=18)
    cn_h1 = ParagraphStyle("CNH1", parent=styles["Heading1"], fontName="YaHei", fontSize=14)
    elements = []

    elements.append(Paragraph("测试财务报表", cn_title))
    elements.append(Spacer(1, 20))

    # 中文章节标题
    elements.append(Paragraph("第一节 公司概况", cn_h1))
    elements.append(Paragraph("本公司主要从事软件开发业务。", cn_normal))
    elements.append(Spacer(1, 10))
    elements.append(Paragraph("一、基本信息", cn_normal))
    elements.append(Paragraph("公司成立于2020年。", cn_normal))
    elements.append(Spacer(1, 10))
    elements.append(Paragraph("二、股权结构", cn_normal))
    elements.append(Paragraph("主要股东持股比例如下。", cn_normal))

    elements.append(Spacer(1, 20))
    elements.append(Paragraph("第二节 财务数据", cn_h1))
    elements.append(Paragraph("一、主要财务指标", cn_normal))
    elements.append(Spacer(1, 6))

    data1 = [
        ["项目", "2024年", "2023年", "2022年"],
        ["营业收入", "1,234,567", "1,100,000", "980,000"],
        ["营业成本", "800,000", "720,000", "650,000"],
        ["净利润", "234,567", "200,000", "180,000"],
        ["毛利率", "35.2%", "34.5%", "33.7%"],
    ]
    t1 = Table(data1, colWidths=[120, 100, 100, 100])
    t1.setStyle(
        TableStyle(
            [
                ("BACKGROUND", (0, 0), (-1, 0), colors.grey),
                ("TEXTCOLOR", (0, 0), (-1, 0), colors.whitesmoke),
                ("GRID", (0, 0), (-1, -1), 0.5, colors.black),
                ("BACKGROUND", (0, 1), (-1, -1), colors.white),
            ]
        )
    )
    elements.append(t1)

    elements.append(Spacer(1, 20))
    elements.append(Paragraph("二、资产负债表", styles["Heading2"]))
    elements.append(Spacer(1, 6))
    data2 = [
        ["资产", "金额", "负债", "金额"],
        ["货币资金", "500,000", "短期借款", "200,000"],
        ["应收账款", "300,000", "应付账款", "150,000"],
    ]
    t2 = Table(data2, colWidths=[100, 100, 100, 100])
    t2.setStyle(
        TableStyle(
            [
                ("BACKGROUND", (0, 0), (-1, 0), colors.grey),
                ("TEXTCOLOR", (0, 0), (-1, 0), colors.whitesmoke),
                ("GRID", (0, 0), (-1, -1), 0.5, colors.black),
            ]
        )
    )
    elements.append(t2)

    doc.build(elements)


@pytest.fixture(scope="session")
def sample_pdf_path():
    """生成或加载 sample PDF"""
    pdf_path = _TEST_DATA / "sample.pdf"

    if not pdf_path.exists():
        _TEST_DATA.mkdir(parents=True, exist_ok=True)
        _generate_sample_pdf(str(pdf_path))

    if not pdf_path.exists():
        pytest.skip("无法生成 sample PDF")

    return str(pdf_path)


@pytest.fixture(scope="session")
def expected_toc():
    """加载预期目录结构"""
    toc_path = _TEST_DATA / "expected_toc.json"
    if toc_path.exists():
        return json.loads(toc_path.read_text(encoding="utf-8"))
    return None
