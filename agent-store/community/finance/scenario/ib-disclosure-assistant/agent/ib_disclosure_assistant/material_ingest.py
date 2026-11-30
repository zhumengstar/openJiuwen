from __future__ import annotations

# 本场景独立副本，不依赖其他场景公共包
from typing import Any


def extract_bytes(filename: str, raw: bytes, max_chars: int = 12000) -> dict[str, Any]:
    name = (filename or "upload").strip() or "upload"
    lower = name.lower()
    text = ""
    note = ""
    try:
        if lower.endswith((".txt", ".md", ".csv", ".json", ".log")):
            text = raw.decode("utf-8", errors="replace")
        elif lower.endswith(".pdf"):
            try:
                import io

                import pdfplumber

                with pdfplumber.open(io.BytesIO(raw)) as pdf:
                    parts = [(p.extract_text() or "") for p in pdf.pages[:20]]
                text = "\n".join(parts)
            except Exception as exc:  # noqa: BLE001
                note = f"pdf 解析失败: {exc}"
        elif lower.endswith(".docx"):
            try:
                import io
                import re
                import zipfile

                with zipfile.ZipFile(io.BytesIO(raw)) as zf:
                    xml = zf.read("word/document.xml").decode("utf-8", errors="ignore")
                text = re.sub(r"<[^>]+>", " ", xml)
                text = re.sub(r"\s+", " ", text).strip()
            except Exception as exc:  # noqa: BLE001
                note = f"docx 解析失败: {exc}"
        else:
            note = "暂不支持该扩展名，已仅记录文件名；请粘贴文本或改用 txt/md/pdf/docx"
    except Exception as exc:  # noqa: BLE001
        note = str(exc)
    if len(text) > max_chars:
        text = text[:max_chars] + "\n…(截断)"
    return {
        "filename": name,
        "bytes": len(raw),
        "text": text,
        "note": note,
        "ok": bool(text) or not note.startswith("暂不支持"),
    }


def build_query_with_attachments(query: str, items: list[dict[str, Any]]) -> str:
    q = (query or "").strip()
    if not items:
        return q
    blocks = []
    for it in items:
        body = (it.get("text") or "").strip()
        fn = it.get("filename") or "upload"
        if body:
            blocks.append(f"【附件:{fn}】\n{body}")
        elif it.get("note"):
            blocks.append(f"【附件:{fn}】{it.get('note')}")
    if not blocks:
        return q
    joined = "\n\n".join(blocks)
    if q:
        return q + "\n\n" + joined
    return "请基于以下附件材料进行分析：\n\n" + joined
