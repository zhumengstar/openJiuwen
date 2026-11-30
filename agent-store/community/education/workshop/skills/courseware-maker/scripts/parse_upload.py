#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
上传材料解析脚本
支持格式：docx, pptx, pdf, md, txt
"""

import os
import sys
import json
import logging

try:
    import docx
except ImportError:
    docx = None

try:
    from pptx import Presentation
except ImportError:
    Presentation = None

try:
    import PyPDF2
except ImportError:
    PyPDF2 = None

try:
    import pdfplumber
except ImportError:
    pdfplumber = None

# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
_log = logging.getLogger(__name__)
if not _log.handlers:
    _handler = logging.StreamHandler(sys.stdout)
    _handler.setFormatter(logging.Formatter("%(message)s"))
    _log.addHandler(_handler)
_log.setLevel(logging.INFO)
_log.propagate = False


def parse_docx(file_path: str) -> dict:
    """解析 .docx 文件"""
    if not docx:
        raise RuntimeError("请安装 python-docx")
    doc = docx.Document(file_path)
    paragraphs = [p.text for p in doc.paragraphs if p.text.strip()]
    tables = []
    for table in doc.tables:
        table_data = []
        for row in table.rows:
            row_data = [cell.text for cell in row.cells]
            table_data.append(row_data)
        tables.append(table_data)
    title = paragraphs[0] if paragraphs else ""
    return {
        "title": title,
        "paragraphs": paragraphs,
        "tables": tables,
        "full_text": "\n".join(paragraphs)
    }


def parse_pptx(file_path: str) -> dict:
    """解析 .pptx 文件"""
    if not Presentation:
        raise RuntimeError("请安装 python-pptx")
    prs = Presentation(file_path)
    slides_text = []
    for slide in prs.slides:
        slide_content = []
        for shape in slide.shapes:
            if hasattr(shape, "text") and shape.text.strip():
                slide_content.append(shape.text)
        if slide_content:
            slides_text.append("\n".join(slide_content))
    title = slides_text[0] if slides_text else ""
    return {
        "title": title,
        "slides": slides_text,
        "full_text": "\n".join(slides_text)
    }


def parse_pdf(file_path: str) -> dict:
    """解析 .pdf 文件"""
    if pdfplumber:
        with pdfplumber.open(file_path) as pdf:
            full_text = "\n".join([page.extract_text() or "" for page in pdf.pages])
    elif PyPDF2:
        with open(file_path, "rb") as f:
            reader = PyPDF2.PdfReader(f)
            full_text = "\n".join([page.extract_text() or "" for page in reader.pages])
    else:
        raise RuntimeError("请安装 pdfplumber 或 PyPDF2")
    lines = [line for line in full_text.split("\n") if line.strip()]
    title = lines[0] if lines else ""
    return {
        "title": title,
        "paragraphs": lines,
        "full_text": full_text
    }


def parse_md_or_txt(file_path: str) -> dict:
    """解析 .md 或 .txt 文件"""
    with open(file_path, "r", encoding="utf-8") as f:
        content = f.read()
    lines = content.split("\n")
    title = ""
    for line in lines:
        if line.strip():
            title = line.strip()
            break
    return {
        "title": title,
        "full_text": content,
        "paragraphs": lines
    }


def parse_upload(file_paths: list) -> dict:
    """主函数：解析上传文件列表，合并结果"""
    combined_text = []
    combined_title = None

    for file_path in file_paths:
        ext = os.path.splitext(file_path)[1].lower()
        result = None

        if ext == ".docx":
            result = parse_docx(file_path)
        elif ext == ".pptx":
            result = parse_pptx(file_path)
        elif ext == ".pdf":
            result = parse_pdf(file_path)
        elif ext in [".md", ".txt"]:
            result = parse_md_or_txt(file_path)
        else:
            raise ValueError(f"不支持的文件格式: {ext}")

        if result:
            if not combined_title and result.get("title"):
                combined_title = result["title"]
            combined_text.append(result.get("full_text", ""))

    return {
        "title": combined_title or "课件",
        "full_text": "\n".join(combined_text)
    }


if __name__ == "__main__":
    if len(sys.argv) < 2:
        _log.info("Usage: python parse_upload.py <file1> [file2 ...]")
        sys.exit(1)
    result = parse_upload(sys.argv[1:])
    _log.info("%s", json.dumps(result, ensure_ascii=False, indent=2))