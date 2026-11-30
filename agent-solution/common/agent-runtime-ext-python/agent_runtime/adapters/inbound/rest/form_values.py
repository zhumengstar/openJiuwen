# coding: utf-8

"""multipart 普通表单字段的取值解析（FEAT-036 R-RT-4，详设 §4.9）。

照上游 `CustomRestAutoConfiguration` 的 `parseJsonOrPlainText`：取值能按 JSON 解析的取
解析结果，否则**原样取原文**——任何解析失败都退回原文，不拒绝请求。逐项对应上游：

- 空串、或首字符不是 JSON 值可能的起始字符（`looksLikeJson`）即取原文，起始字符同一组；
- 上游解析抛 `JsonProcessingException` 即取原文，本版对应解析抛 `ValueError`；
- 上游嵌套超过深度上限抛 `StreamConstraintsException`（前者的子类），同样取原文；本版解析器
  在嵌套超过解释器 C 层的递归上限时抛 `RecursionError`（不是 `ValueError` 的子类），同样取原文；
- 上游默认不认 `NaN`、`Infinity` 这类非数值字面量；本版解析器默认认它们，这里显式拒，取原文。

两处已知差异（详设 §4.9 登记）：

- 深度上限不同。上游默认 1000 层（jackson-core 2.21 的
  `StreamReadConstraints.DEFAULT_MAX_DEPTH`）；本版没有固定层数，也不由
  `sys.getrecursionlimit()` 决定（Python 3.12.3 默认设置下 9997 层以内可解析，更深取原文）。
  上游宿主若改过解析器约束，上限又不同。
- 尾随内容不同。上游默认**不拒尾随内容**（`FAIL_ON_TRAILING_TOKENS` 默认关），`1 abc`
  解析为 `1`、尾随部分被丢弃；本版解析失败、整段取原文。不照抄的理由：它会把客户端写下的
  一部分内容静默丢掉。沿革见台账 NAR-0114。
"""
from __future__ import annotations

import json
from typing import Any

#: 上游 `looksLikeJson` 认可的首字符（数字另判）：对象、数组、字符串、三个字面量与负号。
_JSON_LEADING = frozenset('{["tfn-')


def _reject_non_numeric(literal: str) -> Any:
    raise ValueError(f"非数值字面量 {literal} 不是合法 JSON")


def parse_form_value(text: str) -> tuple[bool, Any]:
    """按上游规则解析一个表单取值，返回「是否按 JSON 解析成功」与取值。

    失败时取值就是原文。调用方据前一项分辨「按 JSON 解析出的字符串」与「原文」——
    `"\\"abc\\""` 解析出的 `abc` 与原文 `abc` 同为字符串，只看取值分不出来。
    """
    if not text or not (text[0] in _JSON_LEADING or text[0].isdigit()):
        return False, text
    try:
        return True, json.loads(text, parse_constant=_reject_non_numeric)
    except (ValueError, RecursionError):
        # `RecursionError` 必须单列：它不是 `ValueError` 的子类，漏掉它，嵌套过深的
        # 取值会一路穿到框架成为 500，而上游对同一输入是退回原文、请求照常受理。
        return False, text


def parse_json_or_plain_text(text: str) -> Any:
    """上游 `parseJsonOrPlainText` 的对应物：能解析取解析结果，否则取原文。"""
    return parse_form_value(text)[1]
