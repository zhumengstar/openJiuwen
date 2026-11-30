"""BCCP 输入模板统一生成（empty / sample，多格式）。"""

from __future__ import annotations

import csv
import io
import json
from typing import Any

from .bond_bccp import BCCP_SCHEMA_VERSION, messages_to_csv_rows

GRID_COLUMNS = [
    "message_id",
    "corpus_id",
    "corpus_type",
    "speaker_id",
    "speaker_name",
    "institution_name",
    "speak_time",
    "raw_content",
]

COLUMN_HINTS = {
    "message_id": "可选，客户端稳定 ID",
    "corpus_id": "必填，群内语料序号（整数，从 0 或 1 起）",
    "corpus_type": "必填：报价 或 小广告（发行广告放小广告，且时间早于报价）",
    "speaker_id": "报价行必填，发言人 ID",
    "speaker_name": "可选，发言人昵称",
    "institution_name": "可选，机构名称",
    "speak_time": "必填，格式 YYYY-MM-DD HH:MM:SS",
    "raw_content": "必填，聊天原文",
}

SAMPLE_GRID_MESSAGES = [
    {
        "message_id": "c-0001",
        "corpus_id": 1,
        "corpus_type": 2,
        "speaker_id": "",
        "speaker_name": "发行人",
        "institution_name": "",
        "speak_time": "2026-06-02 09:30:00",
        "raw_content": "【发行】示例小广告正文（请替换为真实发行信息）",
    },
    {
        "message_id": "c-0002",
        "corpus_id": 2,
        "corpus_type": 1,
        "speaker_id": "wx_demo_01",
        "speaker_name": "交易员甲",
        "institution_name": "示例券商",
        "speak_time": "2026-06-02 10:05:00",
        "raw_content": "2.65% 5kw 账户4",
    },
]

TEMPLATE_FORMATS = ("json", "yaml", "csv", "markdown", "xlsx")
TEMPLATE_VARIANTS = ("empty", "sample")


def _empty_bccp() -> dict[str, Any]:
    return {
        "schema_version": BCCP_SCHEMA_VERSION,
        "client_request_id": "",
        "bond_context": {
            "room_name": "",
            "issuer": "",
            "tranches": [],
        },
        "parse_options": {},
        "messages": [],
    }


def _sample_bccp() -> dict[str, Any]:
    return {
        "schema_version": BCCP_SCHEMA_VERSION,
        "client_request_id": "__YOUR_REQUEST_ID__",
        "bond_context": {
            "room_name": "示例申购群",
            "tranches": [{"tranche_name": "24示例01"}],
        },
        "messages": [
            {
                "message_id": "c-0001",
                "corpus_id": 1,
                "corpus_type": 2,
                "speak_time": "2026-06-02 09:30:00",
                "raw_content": "【发行】24示例01 5Y 规模10亿（示例）",
            },
            {
                "message_id": "c-0002",
                "corpus_id": 2,
                "corpus_type": 1,
                "speaker_id": "wx_demo_01",
                "speaker_name": "交易员甲",
                "institution_name": "示例券商",
                "speak_time": "2026-06-02 10:05:00",
                "raw_content": "2.65% 5kw 账户4",
            },
        ],
        "parse_options": {"debug": False},
    }


def get_bccp_dict(variant: str) -> dict[str, Any]:
    v = (variant or "empty").strip().lower()
    if v == "sample":
        return _sample_bccp()
    return _empty_bccp()


def get_grid_messages(variant: str) -> list[dict[str, Any]]:
    v = (variant or "empty").strip().lower()
    if v == "sample":
        return list(SAMPLE_GRID_MESSAGES)
    return []


def list_templates_meta() -> dict[str, Any]:
    return {
        "formats": list(TEMPLATE_FORMATS),
        "variants": list(TEMPLATE_VARIANTS),
        "endpoints": {f: "/api/v1/parse/templates/%s?variant=empty|sample" % f for f in TEMPLATE_FORMATS},
        "grid_columns": GRID_COLUMNS,
        "column_hints": COLUMN_HINTS,
    }


def _yaml_dump(obj: Any, indent: int = 0) -> str:
    """轻量 YAML 输出（不依赖 PyYAML）。"""
    sp = "  " * indent
    if obj is None:
        return "null"
    if isinstance(obj, bool):
        return "true" if obj else "false"
    if isinstance(obj, (int, float)):
        return str(obj)
    if isinstance(obj, str):
        if "\n" in obj or ":" in obj or obj in ("", "true", "false", "null"):
            return "|\n" + "\n".join("  " * (indent + 1) + line for line in obj.splitlines())
        return obj
    if isinstance(obj, list):
        if not obj:
            return "[]"
        lines = []
        for item in obj:
            if isinstance(item, (dict, list)):
                lines.append("%s- %s" % (sp, _yaml_dump(item, indent + 1).lstrip()))
            else:
                lines.append("%s- %s" % (sp, _yaml_dump(item, 0)))
        return "\n".join(lines)
    if isinstance(obj, dict):
        if not obj:
            return "{}"
        lines = []
        for k, v in obj.items():
            if isinstance(v, (dict, list)) and v:
                lines.append("%s%s:" % (sp, k))
                lines.append(_yaml_dump(v, indent + 1))
            else:
                lines.append("%s%s: %s" % (sp, k, _yaml_dump(v, 0)))
        return "\n".join(lines)
    return json.dumps(obj, ensure_ascii=False)


def _markdown_template(variant: str) -> str:
    msgs = get_grid_messages(variant)
    lines = [
        "# 债券群聊报价 — 语料填写模板（%s）" % ("示例" if variant == "sample" else "空白"),
        "",
        "## 列说明",
        "",
    ]
    for col in GRID_COLUMNS:
        lines.append("- **%s**：%s" % (col, COLUMN_HINTS.get(col, "")))
    lines.extend(
        [
            "",
            "## 表格（可复制到 Excel 或按列粘贴）",
            "",
            "| " + " | ".join(GRID_COLUMNS) + " |",
            "| " + " | ".join(["---"] * len(GRID_COLUMNS)) + " |",
        ]
    )
    if msgs:
        for m in msgs:
            row = [
                m.get("message_id", ""),
                str(m.get("corpus_id", "")),
                "小广告" if m.get("corpus_type") == 2 else "报价",
                m.get("speaker_id", ""),
                m.get("speaker_name", "") or "",
                m.get("institution_name", "") or "",
                m.get("speak_time", ""),
                (m.get("raw_content", "") or "").replace("|", "\\|"),
            ]
            lines.append("| " + " | ".join(row) + " |")
    else:
        lines.append("|  |  |  |  |  |  |  |  |")
    lines.extend(
        [
            "",
            "填好后：上传 xlsx/csv，或整理为 JSON/YAML（BCCP）后提交解析。",
        ]
    )
    return "\n".join(lines)


def _csv_bytes(variant: str) -> bytes:
    rows = messages_to_csv_rows(get_grid_messages(variant))
    if variant == "empty" and len(rows) == 1:
        pass  # header only
    buf = io.StringIO()
    writer = csv.writer(buf)
    for row in rows:
        writer.writerow(row)
    return buf.getvalue().encode("utf-8-sig")


def _xlsx_bytes(variant: str) -> bytes:
    try:
        from openpyxl import Workbook
    except ImportError as exc:
        raise RuntimeError("服务端未安装 openpyxl，请使用 csv/json/yaml/markdown 格式") from exc
    wb = Workbook()
    ws = wb.active
    ws.title = "chat_corpus"
    ws.append(GRID_COLUMNS)
    for m in get_grid_messages(variant):
        ct = "小广告" if m.get("corpus_type") == 2 else "报价"
        ws.append(
            [
                m.get("message_id", ""),
                m.get("corpus_id", ""),
                ct,
                m.get("speaker_id", ""),
                m.get("speaker_name", "") or "",
                m.get("institution_name", "") or "",
                m.get("speak_time", ""),
                m.get("raw_content", ""),
            ]
        )
    hint = wb.create_sheet("填写说明")
    hint.append(["列名", "说明"])
    for col in GRID_COLUMNS:
        hint.append([col, COLUMN_HINTS.get(col, "")])
    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


def render_template(
    fmt: str,
    variant: str = "empty",
) -> tuple[bytes | str, str, str, bool]:
    """
    返回 (content, mimetype, filename, attachment)
    content 为 str 时 attachment=False 表示 JSON API 内嵌文本
    """
    f = (fmt or "").strip().lower()
    v = (variant or "empty").strip().lower()
    if v not in TEMPLATE_VARIANTS:
        raise ValueError("variant 须为 empty 或 sample")
    if f not in TEMPLATE_FORMATS:
        raise ValueError("format 须为: %s" % ", ".join(TEMPLATE_FORMATS))

    suffix = "empty" if v == "empty" else "sample"
    if f == "json":
        text = json.dumps(get_bccp_dict(v), ensure_ascii=False, indent=2)
        return (
            text,
            "application/json; charset=utf-8",
            "bond-chat-bccp-%s.json" % suffix,
            True,
        )
    if f == "yaml":
        text = _yaml_dump(get_bccp_dict(v))
        return text, "text/yaml; charset=utf-8", "bond-chat-bccp-%s.yaml" % suffix, True
    if f == "csv":
        return (
            _csv_bytes(v),
            "text/csv; charset=utf-8",
            "bond-chat-grid-%s.csv" % suffix,
            True,
        )
    if f == "markdown":
        return (
            _markdown_template(v),
            "text/markdown; charset=utf-8",
            "bond-chat-template-%s.md" % suffix,
            False,
        )
    if f == "xlsx":
        return (
            _xlsx_bytes(v),
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "bond-chat-grid-%s.xlsx" % suffix,
            True,
        )
    raise ValueError("未知 format")


def render_template_for_api(fmt: str, variant: str = "empty") -> dict[str, Any]:
    """JSON 响应体（markdown/json/yaml 文本内嵌；xlsx/csv base64）。"""
    import base64

    content, mimetype, filename, attachment = render_template(fmt, variant)
    out = {
        "format": fmt,
        "variant": variant,
        "filename": filename,
        "mimetype": mimetype,
    }
    if isinstance(content, bytes):
        out["encoding"] = "base64"
        out["content"] = base64.b64encode(content).decode("ascii")
    else:
        out["encoding"] = "utf-8"
        out["content"] = content
    return out
