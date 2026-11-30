"""E2E: 目录提取端到端测试"""

from app import _extract_by_regex, _has_page_numbers


def test_extract_sections_from_sample(sample_pdf_path):
    """从 sample PDF 提取目录，验证章节数量与页码"""
    result = _extract_by_regex(sample_pdf_path)
    struct = result["structure"]

    assert result["doc_name"] is not None
    assert len(struct) > 0, "应至少提取到 1 个章节"
    assert _has_page_numbers(struct), "所有章节应有页码"

    titles = []

    def collect(nodes):
        for n in nodes:
            titles.append(n["title"])
            if n.get("nodes"):
                collect(n["nodes"])

    collect(struct)

    assert any("公司概况" in t for t in titles), "应包含公司概况章节"
    assert any("财务数据" in t for t in titles), "应包含财务数据章节"


def test_page_ranges_are_valid(sample_pdf_path):
    """验证页码范围合法"""
    result = _extract_by_regex(sample_pdf_path)

    def check(nodes):
        for n in nodes:
            sp = n.get("start_page", 0)
            ep = n.get("end_page", 0)
            assert sp > 0, f"{n['title']}: start_page 应为正数"
            assert ep >= sp, f"{n['title']}: end_page 不应小于 start_page"
            if n.get("nodes"):
                check(n["nodes"])

    check(result["structure"])
