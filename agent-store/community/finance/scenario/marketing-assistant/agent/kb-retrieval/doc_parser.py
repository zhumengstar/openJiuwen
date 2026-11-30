"""
文档解析模块：支持 PDF、Word 文档的文本提取与分块。
"""

import re
from pathlib import Path


def parse_pdf(file_path: str, chunk_size: int = 300, overlap: int = 50) -> list[dict]:
    import fitz  # PyMuPDF

    doc = fitz.open(file_path)
    full_text = ""
    for page in doc:
        full_text += page.get_text()
    doc.close()
    return _split_text(full_text, file_path, chunk_size, overlap)


def parse_docx(file_path: str, chunk_size: int = 300, overlap: int = 50) -> list[dict]:
    from docx import Document

    doc = Document(file_path)
    full_text = "\n".join(p.text for p in doc.paragraphs if p.text.strip())
    return _split_text(full_text, file_path, chunk_size, overlap)


def parse_document(file_path: str, chunk_size: int = 300, overlap: int = 50) -> list[dict]:
    """统一入口：根据后缀自动选择解析器"""
    suffix = Path(file_path).suffix.lower()
    if suffix == ".pdf":
        return parse_pdf(file_path, chunk_size, overlap)
    elif suffix in (".docx", ".doc"):
        return parse_docx(file_path, chunk_size, overlap)
    else:
        raise ValueError(f"不支持的文件格式: {suffix}，仅支持 .pdf / .docx")


def _split_text(text: str, source: str, chunk_size: int, overlap: int) -> list[dict]:
    """按字符数滑动窗口分块，保留来源信息"""
    text = re.sub(r"\s+", " ", text).strip()
    chunks = []
    start = 0
    while start < len(text):
        end = min(start + chunk_size, len(text))
        chunk = text[start:end].strip()
        if chunk:
            chunks.append(
                {
                    "text": chunk,
                    "source": source,
                    "chunk_index": len(chunks),
                }
            )
        start += chunk_size - overlap
    return chunks
