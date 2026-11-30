#!/usr/bin/env python3
"""
保险代理产品 Wiki - 文档提取脚本
支持格式：PDF、Word(.docx)、PPT(.pptx)、纯文本(.txt/.md)
用法: python3 extract_doc.py <file_path> [--output output.md]
"""

import sys
import os
import argparse
import logging
from pathlib import Path
from datetime import datetime
from zoneinfo import ZoneInfo

# 时区配置：默认使用北京时间，便于跨时区调用方定位日志时间戳
DEFAULT_TZ = ZoneInfo("Asia/Shanghai")
logger = logging.getLogger("extract_doc")


def _extract_pdf_inner(file_path: str) -> str:
    """提取 PDF 文本内容（内部实现，缺库抛 ImportError）"""
    try:
        import pdfplumber
    except ImportError as e:
        raise RuntimeError("需要安装 pdfplumber，运行: pip install pdfplumber") from e

    text_parts = []
    with pdfplumber.open(file_path) as pdf:
        total_pages = len(pdf.pages)
        logger.info("PDF 共 %d 页，正在提取...", total_pages)
        for i, page in enumerate(pdf.pages, 1):
            text = page.extract_text()
            if text:
                text_parts.append(f"\n--- 第 {i} 页 ---\n{text}")
            if i % 10 == 0:
                logger.info("  已处理 %d/%d 页", i, total_pages)
    return "\n".join(text_parts)


def extract_pdf(file_path: str) -> str:
    """提取 PDF 文本内容"""
    try:
        return _extract_pdf_inner(file_path)
    except RuntimeError as e:
        logger.error("%s", e)
        return ""


def _extract_docx_inner(file_path: str) -> str:
    """提取 Word 文档内容（内部实现，缺库抛 ImportError）"""
    try:
        from docx import Document
    except ImportError as e:
        raise RuntimeError("需要安装 python-docx，运行: pip install python-docx") from e

    doc = Document(file_path)
    parts = []
    for para in doc.paragraphs:
        if para.text.strip():
            parts.append(para.text)

    # 提取表格
    tables = doc.tables
    if tables:
        parts.append("\n## 文档中的表格\n")
        for i, table in enumerate(tables, 1):
            parts.append(f"\n### 表格 {i}\n")
            for row in table.rows:
                cells = [cell.text.strip() for cell in row.cells]
                parts.append("| " + " | ".join(cells) + " |")
    return "\n".join(parts)


def extract_docx(file_path: str) -> str:
    """提取 Word 文档内容"""
    try:
        return _extract_docx_inner(file_path)
    except RuntimeError as e:
        logger.error("%s", e)
        return ""


def _extract_pptx_inner(file_path: str) -> str:
    """提取 PPT 演示文稿内容（内部实现，缺库抛 ImportError）"""
    try:
        from pptx import Presentation
    except ImportError as e:
        raise RuntimeError("需要安装 python-pptx，运行: pip install python-pptx") from e

    prs = Presentation(file_path)
    parts = []
    for i, slide in enumerate(prs.slides, 1):
        parts.append(f"\n--- 第 {i} 张幻灯片 ---\n")
        for shape in slide.shapes:
            if shape.has_text_frame:
                for para in shape.text_frame.paragraphs:
                    if para.text.strip():
                        parts.append(para.text)
            if shape.has_table:
                parts.append(f"\n[表格内容]\n")
                for row in shape.table.rows:
                    cells = [cell.text.strip() for cell in row.cells]
                    parts.append("| " + " | ".join(cells) + " |")
    return "\n".join(parts)


def extract_pptx(file_path: str) -> str:
    """提取 PPT 演示文稿内容"""
    try:
        return _extract_pptx_inner(file_path)
    except RuntimeError as e:
        logger.error("%s", e)
        return ""


def _extract_text_inner(file_path: str) -> str:
    """提取纯文本文件（内部实现）"""
    encodings = ["utf-8", "gbk", "gb2312", "latin-1"]
    last_error: Exception | None = None
    for enc in encodings:
        try:
            with open(file_path, "r", encoding=enc) as f:
                return f.read()
        except (UnicodeDecodeError, LookupError) as e:
            last_error = e
            continue
    raise RuntimeError(f"无法解码文件 {file_path}: {last_error}") from last_error


def extract_text(file_path: str) -> str:
    """提取纯文本文件"""
    try:
        return _extract_text_inner(file_path)
    except RuntimeError as e:
        logger.error("%s", e)
        return ""


def extract_image(file_path: str) -> str:
    """图片提取 - 返回提示信息，由 Agent 使用 vision_analyze 处理"""
    logger.info("[提示] 图片 %s 需由 Agent 调用 vision_analyze 工具处理", os.path.basename(file_path))
    return f"[图片文件: {os.path.basename(file_path)} - 请 Agent 使用 vision_analyze 提取内容]"


def main() -> int:
    _handler = logging.StreamHandler(sys.stderr)
    _handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(name)s: %(message)s"))
    _root_logger = logging.getLogger()
    _root_logger.setLevel(logging.INFO)
    if not _root_logger.handlers:
        _root_logger.addHandler(_handler)
    parser = argparse.ArgumentParser(description="从文档中提取文本内容")
    parser.add_argument("file", help="输入文件路径")
    parser.add_argument("--output", "-o", help="输出文件路径（默认输出到 stdout）")
    args = parser.parse_args()

    file_path = args.file
    if not os.path.exists(file_path):
        logger.error("文件不存在: %s", file_path)
        return 1

    ext = Path(file_path).suffix.lower()
    extractors = {
        ".pdf": extract_pdf,
        ".docx": extract_docx,
        ".doc": extract_docx,
        ".pptx": extract_pptx,
        ".ppt": extract_pptx,
        ".txt": extract_text,
        ".md": extract_text,
        ".text": extract_text,
        ".png": extract_image,
        ".jpg": extract_image,
        ".jpeg": extract_image,
        ".gif": extract_image,
        ".bmp": extract_image,
        ".webp": extract_image,
    }

    extractor = extractors.get(ext)
    if extractor is None:
        logger.error("不支持的文件格式: %s", ext)
        logger.error("支持的格式: %s", ", ".join(extractors.keys()))
        return 1

    logger.info("正在提取 %s 文件: %s", ext, file_path)
    content = extractor(file_path)
    if not content:
        logger.error("提取失败或内容为空: %s", file_path)
        return 1

    # 添加元数据头
    header = (
        f"# 文档提取内容\n\n"
        f"> 源文件: {os.path.basename(file_path)}\n"
        f"> 提取时间: {datetime.now(tz=DEFAULT_TZ).strftime('%Y-%m-%d %H:%M')}\n"
        f"> 格式: {ext}\n"
        f"> 字符数: {len(content):,}\n\n"
        f"---\n\n"
    )

    result = header + content

    if args.output:
        with open(args.output, "w", encoding="utf-8") as f:
            f.write(result)
        logger.info("已保存到: %s", args.output)
    else:
        stdout_logger = logging.getLogger("extract_doc.stdout")
        if not stdout_logger.handlers:
            handler = logging.StreamHandler(sys.stdout)
            handler.setFormatter(logging.Formatter("%(message)s"))
            stdout_logger.addHandler(handler)
            stdout_logger.propagate = False
        stdout_logger.info("%s", result)
    return 0


if __name__ == "__main__":
    sys.exit(main())
