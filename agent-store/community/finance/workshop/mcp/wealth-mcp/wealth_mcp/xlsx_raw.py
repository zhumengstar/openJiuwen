"""raw xlsx 兼容解析：zipfile + ElementTree 直接解析 OOXML。

兜底用途：WPS 等工具生成的 xlsx 可能带 openpyxl 无法解析的样式
（如 Fill() takes no arguments），此时降级用本模块读取单元格值。
- 返回 {sheet名: [[行值...], ...]}，与 openpyxl iter_rows(values_only=True) 对齐
- 共享字符串 / 内联字符串 / 数字 / 布尔 均支持；日期单元格返回 Excel 序列数
  （调用方按字段语义自行转换）
- 标签按 local-name 匹配（不依赖命名空间通配，兼容各生成器写法）
"""

from __future__ import annotations

import xml.etree.ElementTree as ET
import zipfile

_R_NS = "{http://schemas.openxmlformats.org/officeDocument/2006/relationships}id"


def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def _iter(root, name: str):
    for el in root.iter():
        if _local(el.tag) == name:
            yield el


def _col_index(ref: str) -> int:
    """'B3' → 1（0 基列号）。"""
    n = 0
    for ch in ref:
        if ch.isalpha():
            n = n * 26 + (ord(ch.upper()) - 64)
        else:
            break
    return n - 1


def read_xlsx_matrix(path: str) -> dict[str, list[list]]:
    with zipfile.ZipFile(path) as z:
        shared = _read_shared(z)
        rels = _read_rels(z)
        wb_root = ET.fromstring(z.read("xl/workbook.xml"))
        out: dict[str, list[list]] = {}
        for sheet in _iter(wb_root, "sheet"):
            name = sheet.get("name")
            target = rels.get(sheet.get(_R_NS) or "", "")
            if target.startswith("/"):
                ws_path = target.lstrip("/")
            elif target:
                ws_path = "xl/" + target.lstrip("./")
            else:
                continue
            if ws_path not in z.namelist():
                continue
            out[name] = _read_sheet(z.read(ws_path), shared)
        return out


def _read_shared(z: zipfile.ZipFile) -> list[str]:
    if "xl/sharedStrings.xml" not in z.namelist():
        return []
    root = ET.fromstring(z.read("xl/sharedStrings.xml"))
    strings = []
    for si in _iter(root, "si"):
        strings.append("".join(t.text or "" for t in _iter(si, "t")))
    return strings


def _read_rels(z: zipfile.ZipFile) -> dict[str, str]:
    if "xl/_rels/workbook.xml.rels" not in z.namelist():
        return {}
    root = ET.fromstring(z.read("xl/_rels/workbook.xml.rels"))
    return {r.get("Id"): r.get("Target", "") for r in _iter(root, "Relationship")}


def _read_sheet(data: bytes, shared: list[str]) -> list[list]:
    root = ET.fromstring(data)
    rows: list[list] = []
    for row in _iter(root, "row"):
        cells: dict[int, object] = {}
        for c in _iter(row, "c"):
            ref = c.get("r", "")
            idx = _col_index(ref) if ref else len(cells)
            t = c.get("t", "")
            if t == "inlineStr":
                is_el = next(_iter(c, "is"), None)
                val = "".join(x.text or "" for x in _iter(is_el, "t")) if is_el is not None else ""
            else:
                v = next(_iter(c, "v"), None)
                if v is None or v.text is None:
                    val = None
                elif t == "s":
                    val = shared[int(v.text)]
                elif t == "b":
                    val = v.text == "1"
                else:
                    text = v.text
                    try:
                        num = float(text)
                        val = int(num) if num.is_integer() else num
                    except ValueError:
                        val = text
            cells[idx] = val
        if cells:
            width = max(cells) + 1
            rows.append([cells.get(i) for i in range(width)])
        else:
            rows.append([])
    return rows
