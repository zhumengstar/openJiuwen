"""证据位置及严格校验。

- 原文 offset 用明确 Unicode 码点计数、半开区间；重复原句是不同 occurrence，不 `text.find` 借首段。
- bool 不作 confidence/source_no；越界/浮点截整/跨客引用拒绝。
- 谓词/主体/条件与不确定性：拒绝介绍≠撤回；第三方不归本人；未知条件不执行当前变化。
"""

from __future__ import annotations

import unicodedata
from dataclasses import dataclass

from app.core.errors import UnprocessableEntityError


@dataclass
class ValidationIssue:
    code: str
    field: str
    message: str


def count_codepoints(text: str) -> int:
    """Unicode 码点计数（非 UTF-16 单元）。前端如需 UTF-16 另行转换。"""
    return len(text)


def utf16_length(text: str) -> int:
    return len(text.encode("utf-16-le")) // 2


def slice_span(text: str, span_start: int, span_end: int) -> str:
    """半开区间 [start, end) 按码点切片。"""
    if span_start < 0 or span_end < span_start or span_end > count_codepoints(text):
        raise UnprocessableEntityError(f"span out of range: [{span_start},{span_end}) vs len={count_codepoints(text)}")
    return text[span_start:span_end]


def normalize_text(text: str) -> str:
    """不改变语义的规范化，仅用于比较（不做整句特判）。"""
    return unicodedata.normalize("NFKC", text)


def validate_confidence(value: object) -> float | None:
    if value is None:
        return None
    if isinstance(value, bool):
        raise UnprocessableEntityError("bool is not a valid confidence")
    if not isinstance(value, (int, float)):
        raise UnprocessableEntityError("confidence must be numeric")
    if isinstance(value, float) and value != round(value, 4):
        raise UnprocessableEntityError("confidence must not be silently truncated to 4 decimals")
    if value < 0.0 or value > 1.0:
        raise UnprocessableEntityError("confidence out of range [0,1]")
    return float(value)


def validate_source_no(value: object) -> int | None:
    if value is None:
        return None
    if isinstance(value, bool) or not isinstance(value, int):
        raise UnprocessableEntityError("source_no must be an integer, not bool/float")
    if value < 0:
        raise UnprocessableEntityError("source_no must be non-negative")
    return value


def validate_quote(quote: str, source_text: str, span_start: int | None, span_end: int | None) -> None:
    """quote 与 source 真实对应；重复原句需用位置区分 occurrence。"""
    if not quote:
        raise UnprocessableEntityError("empty quote")
    if span_start is not None and span_end is not None:
        actual = slice_span(source_text, span_start, span_end)
        if normalize_text(actual) != normalize_text(quote):
            raise UnprocessableEntityError("quote does not match source span")
        return
    # 无位置时至少要求出现在原文；不借首段（调用方应尽量提供 span）
    if normalize_text(quote) not in normalize_text(source_text):
        raise UnprocessableEntityError("quote not found in source")


_SENTENCE_TERMINATORS = "。！？!?；;…"


def _sentence_segments(text: str) -> list[str]:
    """按中英文句末标点与换行切分为完整句片段（保留句末标点）。"""
    segments: list[str] = []
    buf: list[str] = []
    for ch in text:
        buf.append(ch)
        if ch in _SENTENCE_TERMINATORS or ch == "\n":
            segments.append("".join(buf))
            buf = []
    if buf:
        segments.append("".join(buf))
    return [seg for seg in (s.strip() for s in segments) if seg]


def validate_full_sentence_quote(quote: str, source: str) -> None:
    """quote 与 source 句界对齐。

    合法引用 = 完整引用全文，或源内容中连续完整句的组合。源句内部的
    子串不是合法引用（如裁掉"我不需要教育金。"否定词后的"需要教育金"
    语义反转）；合法肯定句与明确撤回整句仍可正确引用。
    """
    q = normalize_text(quote).strip()
    s = normalize_text(source).strip()
    if not q:
        raise UnprocessableEntityError("empty quote")
    if q == s:
        return
    segments = _sentence_segments(s)
    for i in range(len(segments)):
        for j in range(i + 1, len(segments) + 1):
            if "".join(segments[i:j]) == q:
                return
    raise UnprocessableEntityError("quote is not sentence-aligned with source (partial-sentence clip rejected)")


def validate_cross_customer(customer_id: str, candidate_customer_id: str) -> None:
    if candidate_customer_id and candidate_customer_id != customer_id:
        raise UnprocessableEntityError("cross-customer reference rejected")


def validate_amount_string(raw: str) -> str:
    """金额千分位等仅作展示规范化，不在此做货币计算。"""
    return raw.replace(",", "").strip()
