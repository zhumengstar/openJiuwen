# coding: utf-8

"""FEAT-036 纯文本兼容：不带三类 Part 的存量调用语义一字不变（`FEAT-036:33`／`:129`）。

**这是本批的回归闸**——Part 能力全部落在「携带了非文本 Part 的请求」这一侧，
存量的纯文本调用必须走与今天逐字节相同的那条路。有人改坏入站解析时，
本模块要转红。

## 为什么锁「键集恰为 {role, content}」而不是「parts == []」

后者只证明取不到 Part，证明不了**消息形状没变**。下游任何按键遍历的消费方（含
框架侧与判据）看到多出来的一个键时行为可能变，而 `parts == []` 那条判据不会有反应。
键集相等是能覆盖它的最小断言。
"""

from __future__ import annotations

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")

from agent_runtime.adapters.inbound.a2a.protocol_adapter import (  # noqa: E402
    to_execution_context,
)
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.tests.doubles import FakeRequestContext  # noqa: E402


def _message(parts):
    from a2a.types import SendMessageRequest
    from google.protobuf.json_format import ParseDict

    return ParseDict(
        {
            "message": {
                "messageId": "m1",
                "contextId": "c1",
                "role": "ROLE_USER",
                "parts": parts,
            }
        },
        SendMessageRequest(),
    ).message


def _ctx(message) -> FakeRequestContext:
    return FakeRequestContext(message=message, task_id="")


# ── 一 · `parts` 键不出现 ────────────────────────────────────────────


def test_a_plain_text_request_keeps_the_two_key_message_shape():
    ctx = to_execution_context(_ctx(_message([{"text": "查余额"}])))
    assert set(ctx.messages[0]) == {"role", "content"}
    assert ctx.messages == [{"role": "user", "content": "查余额"}]


def test_a_request_with_no_parts_at_all_still_yields_no_messages():
    """协议报文一个片段都不带时 messages 为空——与 `of_text` 的既有行为一致。"""
    ctx = to_execution_context(_ctx(_message([])))
    assert ctx.messages == []
    assert ctx.last_user_query() == ""
    assert ctx.last_user_parts() == []


def test_of_parts_delegates_to_of_text_when_no_non_text_part_is_present():
    """构造层的结构性保证：不带三类非文本 Part 时**走的就是 `of_text` 那一个函数**。

    形状零变化因此不是「这里判对了」，而是「这一路根本没进新代码」。
    **这条能失败**：把 `of_parts` 里的委派删掉、改成自己拼一个带 `parts` 键的消息
    即转红。显式传 `text_parts_are_content=False`：A2A 入口就是这么调的（它的文本片段即主输入），
    缺省值为真是给自定义 REST 通道的（表单文本字段是主查询以外的内容）。
    """
    from agent_runtime.domain.message_part import KIND_TEXT, MessagePart

    text_only = ServeRequest.of_parts(
        "查余额", [MessagePart(kind=KIND_TEXT, text="查余额")], conversation_id="c1",
        text_parts_are_content=False,
    )
    assert text_only == ServeRequest.of_text("查余额", conversation_id="c1")


# ── 二 · 文本取值与拼接语义不变 ──────────────────────────────────────


@pytest.mark.parametrize(
    "parts, expected",
    [
        ([{"text": "查余额"}], "查余额"),
        ([{"text": "第一句"}, {"text": "第二句"}], "第一句\n第二句"),
        ([{"text": "a"}, {"text": "b"}, {"text": "c"}], "a\nb\nc"),
        ([{"text": ""}], ""),
    ],
)
def test_multi_text_parts_still_join_with_a_newline(parts, expected):
    """多个文本片段仍按协议库的 `\\n` 拼接，不因为引入 Part 模型而改成别的连接方式。

    期望值与协议库 `a2a/helpers/proto_helpers.py` 的 `get_message_text` 同源——
    本适配器取文本走的就是它，本条锁的是「没有人在中途换掉取法」。
    """
    assert to_execution_context(_ctx(_message(parts))).last_user_query() == expected


def test_the_seven_authoritative_fields_are_unchanged():
    """`ServeRequest` 仍是权威 7 字段——Part 落在 `messages` 元素里，不是第 8 个字段。

    **这条能失败**：给 `ServeRequest` 加一个 `parts` 字段即转红。它锁的是
    `CL-8da90dd80935`「状态作用域簇整簇一起补、不单加半成品字段」在本特性上的落地。
    """
    from dataclasses import fields

    assert {f.name for f in fields(ServeRequest)} == {
        "conversation_id",
        "tenant_id",
        "user_id",
        "space_id",
        "messages",
        "stream",
        "metadata",
        # Feat-Func-001b 的内部字段：不接收外部入参，repr/相等性隐藏
        "remote_response_metadata",
    }
