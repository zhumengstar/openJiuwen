"""E2E: 表格提取端到端测试"""

from app import _extract_by_regex
from table_extractor import extract_tables_from_pdf


def _get_chapter_pages(struct, keyword):
    """从树结构中查找包含关键词的章节页码范围"""

    def find(nodes):
        for n in nodes:
            if keyword in (n.get("title", "")):
                return n.get("start_page", 1), n.get("end_page", 1)
            if n.get("nodes"):
                r = find(n["nodes"])
                if r:
                    return r
        return None

    return find(struct)


def test_extract_tables_from_sample(sample_pdf_path):
    """从 sample PDF 提取表格"""
    result = _extract_by_regex(sample_pdf_path)
    struct = result["structure"]

    pages = _get_chapter_pages(struct, "财务数据")
    if pages is None or pages[1] < pages[0]:
        pages = (1, 1)

    results = extract_tables_from_pdf(
        sample_pdf_path,
        [
            {"title": "财务数据", "start_page": pages[0], "end_page": pages[1]},
        ],
    )

    assert len(results) == 1
    ch = results[0]
    assert ch["table_count"] > 0, "财务数据章节应包含表格"
    assert ch["tables"][0]["row_count"] > 0
    assert len(ch["tables"][0]["headers"]) > 0


def test_empty_chapter_no_error(sample_pdf_path):
    """空章节（无表格）不应报错，返回空结果"""
    results = extract_tables_from_pdf(
        sample_pdf_path,
        [
            {"title": "公司概况", "start_page": 1, "end_page": 1},
        ],
    )
    assert len(results) == 1
    # 第一个页面只有文本，不应崩
    assert results[0]["table_count"] >= 0
