#!/usr/bin/env python3
"""
表格提取模块 (v2)
使用 pdfplumber 为主、camelot 为备用，从 PDF 指定页码范围提取表格
"""

import logging

logger = logging.getLogger(__name__)


def _is_empty_row(row):
    """判断一整行是否全空"""
    return all(v is None or str(v).strip() == "" for v in (row if isinstance(row, list) else []))


def _clean_table_data(rows):
    """
    清洗表格数据：移除全空行、合并多余空列
    返回 (header_row, body_rows)
    """
    if not rows or len(rows) == 0:
        return [], []

    # 去掉首尾全空行
    while rows and _is_empty_row(rows[0]):
        rows = rows[1:]
    while rows and _is_empty_row(rows[-1]):
        rows = rows[:-1]
    if not rows:
        return [], []

    # 计算每列非空率，移除全空列
    max_cols = max(len(r) for r in rows)
    col_non_empty = [0] * max_cols
    for r in rows:
        for i, cell in enumerate(r):
            v = str(cell).strip() if cell is not None else ""
            if v:
                col_non_empty[i] += 1

    keep_cols = [i for i, c in enumerate(col_non_empty) if c > 0]

    def filter_row(r):
        return [r[i] if i < len(r) else "" for i in keep_cols]

    cleaned = [filter_row(r) for r in rows]

    # 检测表头：第一行非空且字数较短 → 可能是表头
    header = cleaned[0]
    body = cleaned[1:] if len(cleaned) > 1 else []
    # 去掉全空行
    body = [r for r in body if not _is_empty_row(r)]

    return header, body


def _extract_tables_pdfplumber(pdf_path, page_num):
    """
    用 pdfplumber 从单页提取所有表格（主力方案）
    返回 list of {header, rows}
    """
    import pdfplumber

    results = []

    try:
        with pdfplumber.open(pdf_path) as pdf:
            if page_num < 1 or page_num > len(pdf.pages):
                return results
            page = pdf.pages[page_num - 1]

            # 方法1：用 extract_tables() 提取
            tables = page.extract_tables()
            if tables:
                for t in tables:
                    if not t:
                        continue
                    header, body = _clean_table_data(t)
                    if not header or not body:
                        continue
                    results.append(
                        {
                            "header": [str(v) if v is not None else "" for v in header],
                            "rows": [[str(v) if v is not None else "" for v in row] for row in body],
                            "method": "pdfplumber",
                        }
                    )

            # 方法2：用 find_tables() + extract_table() 提取（精确位置）
            if not results:
                found = page.find_tables()
                for tbl in found:
                    try:
                        t = tbl.extract()
                        if t:
                            header, body = _clean_table_data(t)
                            if header and body:
                                results.append(
                                    {
                                        "header": [str(v) if v is not None else "" for v in header],
                                        "rows": [[str(v) if v is not None else "" for v in row] for row in body],
                                        "method": "pdfplumber_find",
                                    }
                                )
                    except (IndexError, AttributeError, ValueError):
                        continue

    except (OSError, ImportError, ValueError) as e:
        logger.warning("[pdfplumber] 第%s页异常: %s", page_num, e)

    return results


def _extract_tables_camelot(pdf_path, page_num):
    """
    用 camelot 从单页提取表格（备用方案）
    返回 list of {header, rows}
    """
    results = []
    try:
        import camelot
    except ImportError:
        return results

    # 先用 lattice 模式
    for ls in [40, 50, 60, 70]:
        try:
            tables = camelot.read_pdf(str(pdf_path), pages=str(page_num), flavor="lattice", line_scale=ls)
            for t in tables:
                df = t.df
                if len(df) < 2 or len(df.columns) < 2:
                    continue
                header = [str(v) for v in df.iloc[0].tolist()]
                rows = [[str(v) for v in df.iloc[i].tolist()] for i in range(1, len(df))]
                # 去全空行
                rows = [r for r in rows if not _is_empty_row(r)]
                if header and rows:
                    results.append(
                        {
                            "header": header,
                            "rows": rows,
                            "method": f"camelot_lattice_{ls}",
                        }
                    )
        except (ImportError, OSError, ValueError, RuntimeError):
            continue

    if results:
        return results

    # 再用 stream 模式
    for et in [50, 100, 200, 500]:
        try:
            tables = camelot.read_pdf(str(pdf_path), pages=str(page_num), flavor="stream", edge_tol=et)
            for t in tables:
                df = t.df
                if len(df) < 2 or len(df.columns) < 2:
                    continue
                header = [str(v) for v in df.iloc[0].tolist()]
                rows = [[str(v) for v in df.iloc[i].tolist()] for i in range(1, len(df))]
                rows = [r for r in rows if not _is_empty_row(r)]
                if header and rows:
                    results.append(
                        {
                            "header": header,
                            "rows": rows,
                            "method": f"camelot_stream_{et}",
                        }
                    )
        except (ImportError, OSError, ValueError, RuntimeError):
            continue

    return results


def _tables_are_similar(t1, t2):
    """判断两个表格是否相似（用于去重）"""
    if len(t1["header"]) != len(t2["header"]):
        return False
    h1 = "".join(t1["header"])
    h2 = "".join(t2["header"])
    # 简单相似度：共同的非空字符占比
    common = sum(1 for a, b in zip(h1, h2) if a == b)
    return common / max(len(h1), len(h2), 1) > 0.6 if max(len(h1), len(h2)) > 0 else False


def _dedup_tables(tables):
    """去重相似表格"""
    result = []
    for t in tables:
        is_dup = False
        for existing in result:
            if _tables_are_similar(t, existing):
                is_dup = True
                break
        if not is_dup:
            result.append(t)
    return result


def _merge_across_pages(all_page_tables):
    """
    跨页合并：相邻页、相似表头 → 合并行
    """
    if not all_page_tables:
        return []

    merged = [all_page_tables[0]]
    for cur in all_page_tables[1:]:
        prev = merged[-1]
        if (
            cur["page"] - prev["page"] <= 1
            and len(cur["header"]) == len(prev["header"])
            and cur["header"] == prev["header"]
        ):
            # 合并行
            prev["rows"].extend(cur["rows"])
            prev["end_page"] = cur["page"]
            prev["method"] += "+merged"
        else:
            merged.append(cur)
    return merged


def extract_tables_from_pdf(pdf_path, chapters):
    """
    从 PDF 指定章节中提取表格

    Args:
        pdf_path: PDF 文件路径
        chapters: [{'title': str, 'start_page': int, 'end_page': int}, ...]

    Returns:
        [{'title': str, 'start_page': int, 'end_page': int, 'tables': [...]}, ...]
    """
    results = []

    for ch in chapters:
        start = ch.get("start_page", 1)
        end = ch.get("end_page", start)
        title = ch.get("title", "")

        if not isinstance(start, int) or start < 1:
            start = 1
        if not isinstance(end, int) or end < start:
            end = start

        all_tables = []
        total_pages = end - start + 1
        logger.info("[表格提取] %s (P%s-P%s, %s页)", title, start, end, total_pages)

        for page_num in range(start, end + 1):
            # 主力：pdfplumber
            page_tables = _extract_tables_pdfplumber(pdf_path, page_num)
            if page_tables:
                logger.debug("P%s: pdfplumber 找到 %s 个表格", page_num, len(page_tables))

            # 备用：camelot（pdfplumber 无结果时）
            if not page_tables:
                page_tables = _extract_tables_camelot(pdf_path, page_num)
                if page_tables:
                    logger.debug("P%s: camelot 找到 %s 个表格", page_num, len(page_tables))

            if not page_tables:
                logger.debug("P%s: 未找到表格", page_num)

            for t in page_tables:
                t["page"] = page_num
                t["end_page"] = page_num
                all_tables.append(t)

        # 去重
        all_tables = _dedup_tables(all_tables)

        # 跨页合并
        all_tables = _merge_across_pages(all_tables)

        # 精简输出：只保留前端需要的字段
        output_tables = []
        for t in all_tables:
            output_tables.append(
                {
                    "page": t["page"],
                    "end_page": t.get("end_page", t["page"]),
                    "columns": len(t["header"]),
                    "row_count": len(t["rows"]),
                    "headers": t["header"],
                    "rows": t["rows"],
                    "method": t.get("method", ""),
                }
            )

        results.append(
            {
                "title": title,
                "start_page": start,
                "end_page": end,
                "table_count": len(output_tables),
                "tables": output_tables,
            }
        )

    return results
