# coding: utf-8

"""自定义 REST 入口的 multipart 兼容接入：字段到片段的映射（FEAT-036 R-RT-4）。

## 判什么

权威 `FEAT-036:29`（R-RT-4，MUST）的原话是：客户端可经 `multipart/form-data` 兼容
入口提交文本字段与文件字段，**适配后文件必须转为内部 raw 片段、普通表单字段转为
data 或 text 片段**，再进入与标准 A2A 入站相同的处理链路。

本模块判**映射本身**，走通道的编程面（与 `test_mobile_bank_inbound.py` 同形，
直接调解析方法看产物）。经真 HTTP 的那几条——解析器限额显式、超限走本入口自己的
4xx 信封、JSON 路径一字不变——在 `test_rest_multipart_limits.py`，本模块不重复。

## 入参为什么这样拼

主输入由**入口层**归一成 `input.query` 这个嵌套键（详设 §4.9）：
通道提取主输入的方法只认这种嵌套结构（对齐存量，且有存量差分判据锁着等价关系），
而 multipart 表单是平的。归一放在入口层，通道层不必知道 multipart 这件事。
故本模块构造请求体时直接用归一后的形态，与既有通道入站判据一致。

**文件与表单原文挂在请求体上交给通道**，与入口层对 multipart 请求的做法相同
（`_multipart`）：请求体是 `MultipartBody`，字段并入字典，原文另挂一份在 `form_fields` 上，
文件在 `files` 上。通道只转挂着的那两份，从不读字典内容——JSON 请求的请求体是普通字典，
请求体里的业务字段因此一个都不会转成片段。

## 期望值来源

映射规则逐字取自上面那条权威要求；控制字段不转片段、以及「只带纯文本字段时
text 片段会被丢弃」这条已知边界，取自详设 §4.9。
次序「文件在前、字段在后」同样取自 §4.9，它照的是上游——上游把文件与普通字段
分两个通道承接，其宿主适配样例也是先转文件、再转字段。
"""

from __future__ import annotations

import pytest

from agent_runtime.adapters.inbound.rest.channel import MultipartBody
from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.domain.message_part import KIND_DATA, KIND_RAW, KIND_TEXT

CH = MobileBankChannel()

_PATH_PARAMS = {
    "project_id": "proj",
    "agent_id": "agent-x",
    "conversation_id": "conv-1",
}


def _parse(body):
    return CH.parse_request(body, path_params=_PATH_PARAMS)


def _with_query(text, **fields):
    """按入口层归一后的形态拼请求体：主输入进嵌套键，其余字段平铺。"""
    return {"input": {"query": text}, **fields}


def _multipart(text, files=(), **fields):
    """照入口层对 multipart 请求的做法调通道：字段并入请求体，原文与文件挂在请求体上。"""
    return _parse(MultipartBody(_with_query(text, **fields), files=files, form_fields=fields))


def test_a_file_field_becomes_a_raw_part_keeping_its_name_and_media_type():
    """文件字段转 raw 片段，文件名与内容类型不丢。

    **字节直接进 `raw`**：这条路上的文件字段到手即是解码后的字节，
    根本没有 base64 这个概念（与标准入口的差别，限额判定的模块文档也记着这一点）。

    怎样才会失败：把文件转成 text 片段、或丢掉文件名与内容类型，本条转红。
    """
    parsed = _multipart(
        "审这份材料",
        files=[("doc", "report.pdf", "application/pdf", b"%PDF-1.7 bytes")],
    )
    assert len(parsed.parts) == 1
    part = parsed.parts[0]
    assert part.kind == KIND_RAW
    assert part.raw == b"%PDF-1.7 bytes"
    assert part.filename == "report.pdf"
    assert part.media_type == "application/pdf"
    # 字段名是客户端给的语义标签，业务 Agent 靠它分辨哪个文件是什么。
    assert part.metadata.get("field_name") == "doc"
    # 主输入没有因为走了片段而丢。
    assert parsed.query == "审这份材料"


def test_a_form_field_that_parses_as_json_becomes_a_data_part():
    """普通表单字段能解析为 JSON 的转 data 片段，且是原生结构而非字符串。"""
    parsed = _multipart("看参数", options='{"strict": true, "limit": 3}')
    assert len(parsed.parts) == 1
    part = parsed.parts[0]
    assert part.kind == KIND_DATA
    assert part.data == {"strict": True, "limit": 3}


def test_a_form_field_that_does_not_parse_becomes_a_text_part():
    """不能解析为 JSON 的表单字段转 text 片段，原文不变。"""
    parsed = _multipart("看备注", remark="这不是 JSON")
    assert len(parsed.parts) == 1
    part = parsed.parts[0]
    assert part.kind == KIND_TEXT
    assert part.text == "这不是 JSON"


#: 嵌套十万层的 JSON 文本：解析器在它上面抛 `RecursionError`（不是 `ValueError` 的子类）。
_DEEPLY_NESTED = "[" * 100000 + "]" * 100000


@pytest.mark.parametrize(
    ("value", "expected_kind", "expected"),
    [
        # 上游 `looksLikeJson` 认可的起始字符，且能解析：转 data，取解析结果。
        ("3", KIND_DATA, 3),
        ("-1.5", KIND_DATA, -1.5),
        ("true", KIND_DATA, True),
        ('"x"', KIND_DATA, "x"),
        # 首字符不在上游认可的起始字符里：不解析，原文转 text。
        (" 1", KIND_TEXT, " 1"),
        ("NaN", KIND_TEXT, "NaN"),
        # 首字符是负号、上游会去解析，但其解析器默认不认非数值字面量：解析失败，原文转 text。
        ("-Infinity", KIND_TEXT, "-Infinity"),
        # 嵌套过深：上游的深度超限异常是其解析异常的子类，同样退回原文。
        (_DEEPLY_NESTED, KIND_TEXT, _DEEPLY_NESTED),
    ],
    ids=[
        "integer",
        "negative-decimal",
        "boolean",
        "json-string",
        "leading-space",
        "nan",
        "negative-infinity",
        "deeply-nested",
    ],
)
def test_a_form_field_is_classified_as_the_upstream_parser_would(value, expected_kind, expected):
    """表单取值转 data 还是 text，**照上游 `parseJsonOrPlainText` 判**，解析失败从不拒请求。

    期望值按上游规则手算：空串或首字符不在 `{ [ " t f n -` 与数字之内即取原文；否则按 JSON
    解析，任何解析异常（含嵌套超限）都退回原文。能解析的转 data 片段，其余转 text 片段、原文不变。

    怎样才会失败：去掉首字符判定（前导空格与 `NaN` 转成 data），不拒非数值字面量
    （`-Infinity` 转成 data），或接不住嵌套过深（抛异常），对应参数转红。
    """
    parsed = _multipart("看字段", field=value)
    assert [p.kind for p in parsed.parts] == [expected_kind]
    part = parsed.parts[0]
    assert (part.data if expected_kind == KIND_DATA else part.text) == expected


def test_files_come_before_fields_and_each_group_keeps_its_order():
    """次序：文件在前、字段在后，各自保序（详设 §4.9，照上游）。

    怎样才会失败：把两组的拼接次序换过来，或在任一组内乱序，本条转红。
    """
    parsed = _multipart(
        "混合",
        files=[
            ("f1", "one.bin", "application/octet-stream", b"1"),
            ("f2", "two.bin", "application/octet-stream", b"2"),
        ],
        first="a",
        second="b",
    )
    assert [p.kind for p in parsed.parts] == [KIND_RAW, KIND_RAW, KIND_TEXT, KIND_TEXT]
    assert [p.filename for p in parsed.parts[:2]] == ["one.bin", "two.bin"]
    assert [p.text for p in parsed.parts[2:]] == ["a", "b"]


def test_control_fields_and_the_main_input_do_not_become_parts():
    """控制字段与主输入所在的嵌套键都不转片段（详设 §4.9）。

    分发语义那几项本就不是「消息内容」；主输入已经进了查询文本，
    再转一个片段会让同一段内容出现两次，业务 Agent 无从判断该用哪个。

    **按字段名判、不按取值判**：按取值比对主输入会在「某个字段恰好与指令同文」时
    误跳一条合法片段。本条的 `echo` 字段取值与主输入相同，**它必须仍被转成片段**。

    怎样才会失败：去掉控制字段清单，或改回按取值跳过（`echo` 那条片段会消失）。
    """
    parsed = _multipart(
        "只有控制字段",
        conversation_id="conv-1",
        agent_id="agent-x",
        stream="false",
        echo="只有控制字段",
    )
    assert [p.kind for p in parsed.parts] == [KIND_TEXT]
    assert parsed.parts[0].text == "只有控制字段"
    assert parsed.query == "只有控制字段"


def test_a_request_without_parts_degrades_to_the_plain_text_shape():
    """不带片段时退化为纯文本形态，**不写出一个空的片段键**。

    纯文本兼容那条 MUST 的判据钉的是纯文本请求首条消息的键集恰为角色与内容两项
    （详设 §4.3），多一个空键即转红。JSON 请求与只带控制字段的 multipart 请求
    都走这一支，行为与本批之前一字不变。
    """
    ctx = CH.build_context(_parse(_with_query("纯文本")))
    assert ctx.last_user_parts() == []
    assert set(ctx.messages[0]) == {"role", "content"}
    assert ctx.last_user_query() == "纯文本"


def test_parts_reach_the_serve_request_when_a_file_is_present():
    """带文件时经片段形态交出去，执行上下文取得到片段。

    这一条守的是「转换之后真的进了同一条链路」——只判通道内部的产物不够，
    片段要能从执行上下文上取回来（权威要的是「进入与标准入站相同的处理链路」）。
    """
    parsed = _multipart(
        "带附件",
        files=[("doc", "a.bin", "application/octet-stream", b"xy")],
        note="附注",
    )
    ctx = CH.build_context(parsed)
    parts = ctx.last_user_parts()
    assert [p.kind for p in parts] == [KIND_RAW, KIND_TEXT]
    assert parts[0].raw == b"xy"
    # 主输入没有因为走了片段形态而丢。
    assert ctx.last_user_query() == "带附件"


def test_text_only_fields_reach_the_context_as_parts():
    """既无文件、又只有纯文本字段时，text 片段**照样进上下文**。

    此前这里钉的是「已知边界」：构造上下文时整条退化为纯文本构造、text 片段被丢弃，
    并写明改动时须连同纯文本兼容那条 MUST 一起重新裁定。2026-09-25 重新裁定：
    纯文本兼容 MUST 的对象是「存量纯文本调用」，multipart 表单不在其列；权威 FEAT-036
    R-RT-4 要求表单字段转为 `Part(text)` 或 `Part(data)` 后进入与标准入站相同的链路，
    R-RT-2 要求 Handler 可获得 Part 内容；上游 `CustomRestA2ABridge` 把适配件产出的
    TextPart 原样交进消息。同一个字段到不到，此前取决于旁边有没有文件或数据字段。
    查询文本仍是主输入，不因多了片段而改变。
    """
    parsed = _multipart("只有文本字段", remark="纯文本附注")
    assert [p.kind for p in parsed.parts] == [KIND_TEXT]
    ctx = CH.build_context(parsed)
    assert [p.text for p in ctx.last_user_parts()] == ["纯文本附注"]
    assert ctx.last_user_query() == "只有文本字段"


def test_business_fields_in_a_json_body_never_become_parts():
    """JSON 请求体里控制字段以外的业务字段**一个都不转片段**（详设 §4.9「JSON 请求一字不变」）。

    取值为数字、能解析为 JSON 的文本、普通文本、布尔各放一个——此前通道对请求体里的
    这些字段一律转换，数字与 JSON 文本转出 data 片段、普通文本转出 text 片段，
    交给框架的输入随之多出片段一项，JSON 路径就变了。

    怎样才会失败：通道改回从请求体取字段转片段，本条转红。
    """
    parsed = _parse(
        _with_query(
            "hi", user_level=3, options='{"a": 1}', remark="plain text", flag=True
        )
    )
    assert parsed.parts == ()
    ctx = CH.build_context(parsed)
    assert ctx.last_user_parts() == []
    assert set(ctx.messages[0]) == {"role", "content"}
    assert ctx.last_user_query() == "hi"
