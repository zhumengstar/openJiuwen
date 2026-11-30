# coding: utf-8

"""Part 协议层卫生限额的框架中立判定（洋葱最内层，FEAT-036 协议层校验）。

权威 Func-036（A2A Part 文件与数据传输功能详设）§2.2 步骤 3 列出入站协议层校验的全部项：
结构互斥、base64 合法、单 `raw` 解码后不大于 10MB、单 `text`/`data` Part 不大于 1MB、
Part 总数不大于 100、`url` scheme 仅 http/https、`filename` 不大于 255 字符、
`metadata` 序列化后不大于 16KB。

**不依赖报文编码的各项落在本模块**：总数、`raw` 解码后大小、`text`/`data` 大小、
`url` 非空白与 scheme、`filename` 长度、`metadata` 大小。依赖报文编码的两项——
判别字段（wire 上有几个内容键）与 base64 合法性（wire 上的字符串）——落在协议适配层
（`agent_runtime/adapters/inbound/a2a/part_rules.py`）。上游 Java 的 `A2aPartRules`
同样放在 runtime 与 custom-rest 扩展唯一共享的模块里（权威 §4.1、§6.3）。

## 为什么落领域层，而不是跟另外两项放在一起

FEAT-036 的 R-RT-4 要求 multipart 接入走**完全相同**的校验，并明禁为它建私有执行链路。
而 multipart 的文件字段到手就是字节，**那条路上根本没有 base64 这个概念**，
限额却照样适用。两条入站要共用同一份实现，就不能把它放在其中一条的适配层里——
REST 适配层 import A2A 适配层是同层横向依赖，洋葱分层不允许。两条入站都能依赖领域层，
故落这里。

**「同一份实现」比「同一套规则」强**：后者会随时间分叉，前者不会。

## 限额值的来源

常量逐字取自权威 §4.1 `A2aPartLimits` 与 §2.2 步骤 3，Part 级限额均为固定常量、不对外暴露配置
（权威 §6.1 的评审简化决策）。权威 §2.2 步骤 1 的请求体整体大小预检（`max-message-bytes`，
HTTP 413）不在本模块判定：它先于 JSON 解析、按 Content-Length 判，属入口层，落在
`agent_runtime/adapters/inbound/a2a/message_size.py`。本模块只放它的默认值
`MAX_REQUEST_BODY_BYTES`，与上游把 `DEFAULT_MAX_REQUEST_BODY_BYTES` 放在 `A2aPartLimits` 里同形；
该上限可由配置段 `openjiuwen.service.a2a.max_message_bytes` 覆盖（权威 §6.2）。

## 违规描述的形态

`PartLimitExceeded.detail` 取权威 §2.2 异常响应表 message 示例去掉参数路径之后的部分
（如 `exceeds max-text-data-bytes 1048576`），`index`／`field` 标出违规的片段与字段。
**参数路径由适配层给、由 `PartLimitExceeded.located` 拼**：两条入站给的是同一个
`params.message.parts`，照上游——其共享规则 `A2aPartRules.validate` 把这一路径写在违规描述里，
custom-rest 桥接件 `CustomRestA2ABridge.validateParts` 原样把它拼在 `Invalid parts: ` 之后，
故自定义 REST 入口对外的违规描述与 `/a2a` 同文，只是外面套的信封各归各。
"""

from __future__ import annotations

from typing import Optional, Sequence

from agent_runtime.domain.interrupt_anchor import is_blank_text
from agent_runtime.domain.message_part import (
    KIND_DATA,
    KIND_TEXT,
    KIND_URL,
    MessagePart,
)

#: 单个 `raw` Part **解码后**的字节上限（权威 §4.1 `DEFAULT_MAX_RAW_BYTES`，「不大于」）。
#: 10 * 1024 * 1024 == 10485760。**边界值本身是通过的**——判据必须测等于号那一点。
MAX_RAW_DECODED_BYTES = 10 * 1024 * 1024

#: 单次请求的 Part 总数上限（权威 §4.1 `DEFAULT_MAX_PARTS`）。100 通过、101 拒。
MAX_PARTS_PER_REQUEST = 100

#: 单个 `text`/`data` Part 的字节上限（权威 §4.1 `DEFAULT_MAX_TEXT_DATA_BYTES`）。
#: `text` 按 UTF-8 字节计，`data` 按序列化尺寸计（见 `_json_size`）。
MAX_TEXT_DATA_BYTES = 1024 * 1024

#: `filename` 的**字符**上限（权威 §2.2 步骤 3）。
MAX_FILENAME_CHARS = 255

#: `metadata` 序列化后的字节上限（权威 §2.2 步骤 3 的 16KB）。
MAX_METADATA_BYTES = 16 * 1024

#: 单条 A2A 消息（JSON-RPC 请求体）整体大小的默认上限（权威 §6.2 `max-message-bytes`，
#: 上游 `DEFAULT_MAX_REQUEST_BODY_BYTES`）。100 * 1024 * 1024 == 104857600，「不大于」即通过。
MAX_REQUEST_BODY_BYTES = 100 * 1024 * 1024

#: `url` 允许的 scheme。取首个 `://` 之前的部分、转小写后比较：scheme 不区分大小写，
#: 没有 `://`（如 `http:host/x`）按 scheme 不合法拒，与上游 Java 按 `http://`
#: 与 `https://` 前缀判定的结果逐例相同。
_URL_SCHEMES = ("http", "https")

#: 总数超限的违规描述。`/a2a` 守卫在解任何 base64 之前先判总数，与本模块共用这一句。
PART_COUNT_EXCEEDED = f"count exceeds max-parts {MAX_PARTS_PER_REQUEST}"


class PartLimitExceeded(Exception):
    """Part 超出协议层限额。

    **领域异常，不带任何协议词表**：`/a2a` 那条入站把它译成 JSON-RPC `-32602`，
    自定义 REST 那条译成该入口自己的 4xx 信封。错误码与信封归各入口，本层不写死；
    参数路径同样由入口传进 `located`，本层只管怎么拼。
    """

    def __init__(
        self, detail: str, *, index: Optional[int] = None, field: str = ""
    ) -> None:
        super().__init__(detail)
        #: 违规描述。**只描述违规事实，不回显内容**——回显意味着把一个 10MB 的
        #: base64 串拼进错误响应。
        self.detail = detail
        #: 违规片段在本次请求 Part 列表里的下标；总数超限这类整体违规为 `None`。
        self.index = index
        #: 违规字段名（如 `raw`、`url`）；针对整个片段的违规为空串。
        self.field = field

    def located(self, parts_path: str) -> str:
        """违规描述前面拼上 Part 列表的参数路径：`<路径>[<下标>].<字段> <描述>`。

        整体违规（总数超限）没有下标，针对整个片段的违规没有字段，缺哪段就不拼哪段，
        如 `params.message.parts count exceeds max-parts 100`、
        `params.message.parts[1] exceeds max-text-data-bytes 1048576`。
        两条入站共用这一种拼法，违规描述因此不会随入口分叉。
        """
        path = parts_path
        if self.index is not None:
            path = f"{path}[{self.index}]"
        if self.field:
            path = f"{path}.{self.field}"
        return f"{path} {self.detail}"


def check_part_limits(parts: Sequence[MessagePart]) -> None:
    """校验 Part 总数与逐个片段的卫生限额；违规抛 `PartLimitExceeded`，只报第一处。

    **先判总数、再逐个判片段**，顺序不可换：调用方在数量超限时不该已经把 101 个 Part 的
    字节都解出来。本函数自身对着已解码的字节工作，故这里的顺序只是把「先拒早的」
    这条纪律写进实现，真正的省力发生在调用方——它按同一顺序在解 base64 之前先数个数
    （见 `agent_runtime/adapters/inbound/a2a/part_rules.py`）。

    片段内先判形态（`url`、`filename`、`metadata`）、再判尺寸（`raw`、`text`、`data`），
    与上游 Java `A2aPartRules.validate` 的先后一致。
    """
    count = len(parts)
    if count > MAX_PARTS_PER_REQUEST:
        raise PartLimitExceeded(PART_COUNT_EXCEEDED)
    for index, part in enumerate(parts):
        _check_shape(index, part)
        size = len(getattr(part, "raw", b"") or b"")
        if size > MAX_RAW_DECODED_BYTES:
            raise PartLimitExceeded(
                f"exceeds max-raw-bytes {MAX_RAW_DECODED_BYTES}", index=index, field="raw"
            )
        _check_text_data_size(index, part)


def _check_shape(index: int, part: MessagePart) -> None:
    """`url` 非空白且 scheme 仅 http/https、`filename` 字符数、`metadata` 序列化尺寸。"""
    if part.kind == KIND_URL:
        # 空白照上游 `A2aPartRules` 的 `url.isBlank()` 判，不用 `str.strip`。沿革见台账 NAR-0656。
        if is_blank_text(part.url):
            raise PartLimitExceeded("must be a non-blank string", index=index, field="url")
        scheme, separator, _ = part.url.partition("://")
        if not separator or scheme.lower() not in _URL_SCHEMES:
            raise PartLimitExceeded("must use http or https scheme", index=index, field="url")
    if len(part.filename) > MAX_FILENAME_CHARS:
        raise PartLimitExceeded("exceeds size limit", index=index, field="filename")
    if _json_size(part.metadata) > MAX_METADATA_BYTES:
        raise PartLimitExceeded("exceeds size limit", index=index, field="metadata")


def _check_text_data_size(index: int, part: MessagePart) -> None:
    """单个 `text` 按 UTF-8 字节、单个 `data` 按序列化尺寸，均不大于 1MB。"""
    if part.kind == KIND_TEXT:
        size = len(part.text.encode("utf-8"))
    elif part.kind == KIND_DATA:
        size = _json_size(part.data)
    else:
        return
    if size > MAX_TEXT_DATA_BYTES:
        raise PartLimitExceeded(
            f"exceeds max-text-data-bytes {MAX_TEXT_DATA_BYTES}", index=index
        )


#: JSON 字符串里需要短转义的字符，序列化后各占两字节（反斜杠加被转义的那一个）。
_SHORT_ESCAPED = '"\\\b\f\n\r\t'


def _json_char_width(char: str) -> int:
    """单个字符在 JSON 字符串字面量里的序列化字节宽度。

    规则逐项取自上游 Java `A2aPartRules.jsonCharWidth`：短转义字符两字节，
    其余控制字符展开成六字节的 `\\uXXXX`，此外按 UTF-8 编码宽度计。
    """
    if char in _SHORT_ESCAPED:
        return 2
    code = ord(char)
    if code < 0x20:
        return 6
    if code < 0x80:
        return 1
    if code < 0x800:
        return 2
    return 3 if code < 0x10000 else 4


def _json_string_size(value: str) -> int:
    """JSON 字符串字面量的序列化字节数：一对引号加逐字符的转义展开。

    **不能用「UTF-8 字节数加二」代替**——那样含可转义字符的串会被低估，
    超限载荷得以漏过限额（一个十四个双引号的串按前者算十六字节，实际三十字节）。
    Python 的字符串按码点迭代，故这里不需要上游那样的代理对合并。
    """
    return 2 + sum(_json_char_width(char) for char in value)


def _json_size(value: object) -> int:
    """紧凑 JSON 序列化的**精确**字节数，计法逐项对齐上游 Java `A2aPartRules.jsonSize`。

    字符串走 `_json_string_size`（含转义展开），数字计其十进制字面，布尔与 `null` 计字面；
    对象计一对花括号、每对一个冒号、相邻两对之间一个逗号；数组计一对方括号、
    相邻两元素之间一个逗号。

    **为什么必须精确**：权威的异常响应表用的是「大于上限才拒」，即恰好等于上限的载荷
    必须放行。估算多计分隔符会误拒恰在上限的合法载荷。上游同样是精确计法（其文档自述
    计算 exact serialized size，目的正是让恰在上限的载荷通过、让转义载荷无法溜过）。

    用显式栈而不是递归：`data` 的嵌套深度由客户端决定，递归会被一份深嵌套报文打穿调用栈。
    容器的分隔符在压栈时按成员数一次性算清。沿革见台账 NAR-0657。
    """
    total = 0
    pending = [value]
    while pending:
        item = pending.pop()
        if item is None:
            total += 4
        elif isinstance(item, bool):  # 先于数字判：bool 是 int 的子类
            total += 4 if item else 5
        elif isinstance(item, str):
            total += _json_string_size(item)
        elif isinstance(item, (int, float)):
            total += len(str(item))
        elif isinstance(item, dict):
            count = len(item)
            # 一对花括号，加 count 个冒号与 count-1 个逗号（空对象只有花括号）。
            total += 2 + (2 * count - 1 if count else 0)
            for key, entry in item.items():
                pending.append(key)
                pending.append(entry)
        elif isinstance(item, (list, tuple)):
            count = len(item)
            # 一对方括号，加 count-1 个逗号（空数组只有方括号）。
            total += 2 + (count - 1 if count else 0)
            pending.extend(item)
        else:
            total += len(str(item))
    return total


__all__ = [
    "MAX_FILENAME_CHARS",
    "MAX_METADATA_BYTES",
    "MAX_PARTS_PER_REQUEST",
    "MAX_RAW_DECODED_BYTES",
    "MAX_TEXT_DATA_BYTES",
    "PART_COUNT_EXCEEDED",
    "PartLimitExceeded",
    "check_part_limits",
]
