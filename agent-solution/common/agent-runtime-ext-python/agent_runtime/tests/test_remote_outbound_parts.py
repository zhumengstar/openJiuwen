# coding: utf-8
# 本组判据直接调请求构造件取 wire 形态。**不经公开的 stream()**：那条路要一个真实的
# 协议库客户端，而本组要判的恰恰是「构造出来的报文长什么样」，多套一层桩只会把
# 判据的考核面从报文挪到桩上。构造件与判据同属本仓、随同一次改动一起变，
# 不存在「外部实现悄悄改了签名」的风险。
# pylint: disable=protected-access

"""出站 Part 构造的判据（Feat-Func-036b §4.8、§5.2，R-RT-3）。

## 为什么这一组不走回归语料

出站形态在语料回归里不产生差分——要有真实远端才验得到 wire 上的样子（详设 §2.1）。
故本特性的效力**全部**由这一组确定性判据加变异验证承担，不引用回归读数当证据。

## 期望值一律写字面量

键名、次序、取值都在判据里写死，不从被测件导入。期望值与被测对象同源时，
改键名两边一起变而判据照绿——那是本仓记过的两种假绿之一。

## 三条禁止项各判一条，不合判

权威的三条禁止项是「不在 raw 与 url 之间自动互转」「data 不序列化为文本」
「文件字节不进元数据」。合判时只要有一条实现对了，另两条的缺陷会被遮住；
其中最后一条最容易漏——Part 送到了、元数据里也留了一份，只判前者照样全绿。
"""
from __future__ import annotations

import json

from agent_runtime.adapters.outbound.delegation_codec import (
    build_delegation_payload,
    parse_delegation,
)
from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient
from agent_runtime.domain.message_part import MessagePart

_MAIN = "请审查随附的合同"


def _wire_parts(*parts: MessagePart, text: str = _MAIN) -> list:
    """走真实的请求构造件，取 wire 上的片段列表。

    **判的是构造出来的报文，不是编程面有没有参数**：签名里多一个形参而构造时
    不用它，同样能让「有没有通道」这个问题看起来是肯定的。
    """
    from google.protobuf.json_format import MessageToDict

    request = RemoteAgentClient._build_request(text, "ctx-1", {}, session_context=None, parts=tuple(parts))
    return MessageToDict(request, preserving_proto_field_name=True)["message"]["parts"]


def _kinds(parts: list) -> list:
    """每个片段的内容键——协议库的 oneof 只会命中其中一个。"""
    out = []
    for part in parts:
        hit = [k for k in ("text", "raw", "url", "data") if k in part]
        out.append(hit[0] if hit else "")
    return out


def test_url_part_keeps_its_uri_and_shared_metadata() -> None:
    """url 片段出站仍是 url，且文件名与媒体类型不丢（§5.2）。

    丢了这两项，远端拿到一个地址却不知道它指向什么文件、该按什么类型处理。

    **这条判据能失败**：不写 filename／media_type，或把 url 换成别的内容键，立刻转红。
    """
    parts = _wire_parts(
        MessagePart(
            kind="url",
            url="https://example.invalid/a.pdf",
            filename="a.pdf",
            media_type="application/pdf",
        )
    )
    assert _kinds(parts) == ["text", "url"], f"片段种类不对：{_kinds(parts)}"
    assert parts[1]["url"] == "https://example.invalid/a.pdf", parts[1]
    assert parts[1].get("filename") == "a.pdf", parts[1]
    assert parts[1].get("media_type") == "application/pdf", parts[1]


def test_raw_part_keeps_its_bytes_and_shared_metadata() -> None:
    """raw 片段出站仍是字节，且只做一次 base64（§5.2）。

    **一次**这件事必须判：协议库的 raw 字段类型就是字节，base64 是序列化时的事。
    在构造这一层先编一遍，wire 上就是被编码两次的字符串，而远端按一次解码，
    拿到的是一串 base64 文本而不是文件内容——**远端不会报错**，它只是拿到了垃圾。

    **这条判据能失败**：在构造处先 base64 一次，立刻转红。
    """
    parts = _wire_parts(
        MessagePart(
            kind="raw",
            raw=b"\x01\x02\x03",
            filename="b.bin",
            media_type="application/octet-stream",
        )
    )
    assert _kinds(parts) == ["text", "raw"], f"片段种类不对：{_kinds(parts)}"
    # `AQID` 就是 b"\x01\x02\x03" 的 base64，编码一次的结果。
    assert parts[1]["raw"] == "AQID", f"raw 不是一次编码的结果：{parts[1]}"
    assert parts[1].get("filename") == "b.bin", parts[1]
    assert parts[1].get("media_type") == "application/octet-stream", parts[1]


def test_data_part_stays_structured_and_is_not_serialized_to_text() -> None:
    """data 片段出站是结构化值，不降级为文本（权威禁止项之一）。

    **单独判**：与「url 出站仍是 url」合判时，只要文件那一类实现对了，
    data 被拍成字符串也看不出来。

    **一处既有的 wire 限制，不是本次引入的**：协议库的结构化值只有 double 一种
    数字类型，故整数 3 到 wire 上是 3.0。中立模型的模块文档早已逐字记过这条，
    并明写不设计规避方案——规避意味着把数字塞进字符串，那才真的改变了对外承诺。

    **这条判据能失败**：把 data 转成 JSON 字符串塞进文本片段，立刻转红。
    """
    parts = _wire_parts(MessagePart(kind="data", data={"risk": 3, "tags": ["a"]}))
    assert _kinds(parts) == ["text", "data"], f"片段种类不对：{_kinds(parts)}"
    assert parts[1]["data"] == {"risk": 3.0, "tags": ["a"]}, parts[1]


def test_extra_text_is_appended_after_the_file_and_data_parts() -> None:
    """附加文本排在文件与数据片段之后（§5.2）。

    次序是对外契约的一部分：文件排在尾部上下文文本之前，远端按位置取用。

    **这条判据能失败**：把附加文本插在非文本片段之前，立刻转红。
    """
    parts = _wire_parts(
        MessagePart(kind="text", text="补充说明"),
        MessagePart(kind="url", url="https://example.invalid/a.pdf"),
        MessagePart(kind="raw", raw=b"zz"),
    )
    assert _kinds(parts) == ["text", "url", "raw", "text"], f"次序不对：{_kinds(parts)}"
    assert parts[3]["text"] == "补充说明", parts[3]


def test_the_main_text_is_always_the_first_part() -> None:
    """首位恒为主文本（§5.2）。

    远端按第一个片段的文本解析，位置固定；首位换成别的，远端解析不到输入。

    **这条判据能失败**：把非文本片段排到首位，立刻转红。
    """
    parts = _wire_parts(
        MessagePart(kind="raw", raw=b"zz"),
        MessagePart(kind="url", url="https://example.invalid/a.pdf"),
    )
    assert parts[0].get("text") == _MAIN, f"首位不是主文本：{parts[0]}"


def test_a_text_part_repeating_the_main_text_is_skipped() -> None:
    """与主文本重复的文本片段被跳过（§5.2）。

    不跳过时远端会收到两份同样的正文——它不会报错，只会把同一句话当成两次输入。

    **这条判据能失败**：去掉去重，片段数由 2 变 3，立刻转红。
    """
    parts = _wire_parts(
        MessagePart(kind="url", url="https://example.invalid/a.pdf"),
        MessagePart(kind="text", text=_MAIN),
    )
    assert _kinds(parts) == ["text", "url"], f"重复文本没被跳过：{_kinds(parts)}"


def test_raw_and_url_are_never_converted_into_each_other() -> None:
    """格式保持：入站什么形态，出站仍是什么形态（权威禁止项之一）。

    runtime 对文件只转发，不转存也不下载。自动互转会让「按引用传」的调用方
    突然承担字节传输，或让「按值传」的内容被替换成一个 runtime 自己编的地址。

    **这条判据能失败**：把 raw 转存后改发 url（或把 url 下载成字节），立刻转红。
    """
    parts = _wire_parts(
        MessagePart(kind="raw", raw=b"\x01\x02\x03", filename="b.bin"),
        MessagePart(kind="url", url="https://example.invalid/a.pdf", filename="a.pdf"),
    )
    assert _kinds(parts) == ["text", "raw", "url"], f"形态被互转了：{_kinds(parts)}"
    assert "url" not in parts[1], f"raw 那条长出了 url：{parts[1]}"
    assert "raw" not in parts[2], f"url 那条长出了 raw：{parts[2]}"


def test_file_bytes_never_stay_in_the_delegation_arguments() -> None:
    """附件离开委派参数，文件字节不从元数据那条路上 wire（§4.8）。

    **这条必须与「Part 送到了」分开判**：成员调用把委派参数整份当元数据发给远端。
    附件留在参数里时，Part 通道照样是通的、判据照样全绿，而文件字节同时又从
    元数据漏了出去——那既不是权威规定的承载面，也让 raw 不四处流动的安全基线失效。

    **这条判据能失败**：构造载荷时只复制附件、不从参数里摘掉，立刻转红。
    """
    payload = build_delegation_payload(
        agent_id="a1",
        tool_name="t1",
        node_id="n1",
        arguments={
            "query": "q",
            "attachments": [MessagePart(kind="raw", raw=b"secret-bytes")],
        },
    )
    inner = payload["__remote_delegation__"]
    assert "attachments" not in inner["arguments"], f"附件仍在参数里：{inner['arguments']}"
    assert inner["arguments"] == {"query": "q"}, inner["arguments"]
    # 整份参数会被当元数据发出，故这里连字节的任何编码形态都不该出现。
    blob = json.dumps(inner["arguments"], ensure_ascii=False)
    assert "secret-bytes" not in blob, blob
    assert "c2VjcmV0LWJ5dGVz" not in blob, blob  # 同一串的 base64


def test_a_call_without_parts_is_shaped_exactly_as_before() -> None:
    """不带非文本片段时，出站消息与本批之前逐字节相同（§4.8）。

    这条锁的是回归面：能力增加不该改变既有调用的形态。

    **这条判据能失败**：无条件追加一个空片段，立刻转红。
    """
    parts = _wire_parts(text="只有文本")
    assert parts == [{"text": "只有文本"}], parts


def test_the_payload_round_trip_keeps_the_parts() -> None:
    """载荷经编码与还原一轮之后片段仍在、内容相同（§4.8）。

    **这条同时覆盖持久化与中断恢复重放**：被检查点持久化的就是这份载荷，
    载荷里有片段，重放就带得回来；载荷里没有，中断一次附件就永久丢了，
    而重放本身不会报错。

    载荷必须是 JSON 可序列化的——字节在 JSON 里表达不出来，故 raw 在载荷里
    是 base64 字符串，这一步也一并判。
    """
    payload = build_delegation_payload(
        agent_id="a1",
        tool_name="t1",
        node_id="n1",
        arguments={
            "query": "q",
            "attachments": [
                MessagePart(kind="raw", raw=b"hi", filename="c.txt", media_type="text/plain"),
                MessagePart(kind="url", url="https://example.invalid/d.pdf"),
            ],
        },
    )
    assert json.dumps(payload), "载荷不可 JSON 序列化"

    back = parse_delegation(payload)
    assert back is not None
    assert len(back.parts) == 2, back.parts
    assert back.parts[0].kind == "raw" and back.parts[0].raw == b"hi", back.parts[0]
    assert back.parts[0].filename == "c.txt", back.parts[0]
    assert back.parts[0].media_type == "text/plain", back.parts[0]
    assert back.parts[1].kind == "url", back.parts[1]
    assert back.parts[1].url == "https://example.invalid/d.pdf", back.parts[1]


def test_a_payload_without_attachments_grows_no_parts_key() -> None:
    """不带附件的委派，载荷键集合一个不多（§4.8）。

    旧载荷与未经过新写入点的条目不该凭空长出这个键——读回侧对缺键与空列表
    一视同仁，但落盘形态变了就会让「与此前逐字节相同」这句话不再成立。

    **这条判据能失败**：无条件写 parts 键（哪怕是空列表），立刻转红。
    """
    payload = build_delegation_payload(
        agent_id="a", tool_name="t", node_id="n", arguments={"query": "q"}
    )
    assert sorted(payload["__remote_delegation__"].keys()) == [
        "agentId",
        "arguments",
        "nodeId",
        "toolCallId",
        "toolName",
    ], payload["__remote_delegation__"].keys()


def test_a_structured_attachment_survives_the_payload_round_trip() -> None:
    """结构化附件经载荷往返仍是结构化值（§4.8）。

    **与文件那两类分开判**：raw 与 url 的往返对了，不说明 data 也对——
    载荷侧少写一个分支，结构化附件会在中断恢复重放时变成一个空文本片段，
    而重放本身不报错，下游只是收到一条没有内容的片段。

    往返后仍是原生 Python 类型（不是协议库的结构化值）：载荷这一层不碰协议库，
    整数在这里就还是整数——wire 上变浮点是序列化时的事，判在另一条判据里。

    **这条判据能失败**：载荷编码去掉 data 分支（或还原侧不认 data），立刻转红。
    """
    payload = build_delegation_payload(
        agent_id="a1",
        tool_name="t1",
        node_id="n1",
        arguments={
            "query": "q",
            "attachments": [MessagePart(kind="data", data={"risk": 3, "tags": ["a"]})],
        },
    )
    assert json.dumps(payload), "载荷不可 JSON 序列化"

    back = parse_delegation(payload)
    assert back is not None
    assert len(back.parts) == 1, back.parts
    assert back.parts[0].kind == "data", back.parts[0]
    assert back.parts[0].data == {"risk": 3, "tags": ["a"]}, back.parts[0]


def test_a_text_attachment_survives_the_payload_round_trip() -> None:
    """纯文本附件经载荷往返仍是文本片段（§4.8）。

    文本附件是附加上下文（不是主文本），它同样要挺过中断恢复重放。
    **还原侧的兜底分支就在这条路上**：载荷里 kind 不是那三类非文本时按文本还原，
    这也是旧载荷（没有 kind 键）被读回时走的那一支。

    **这条判据能失败**：载荷编码去掉文本分支，正文丢失、本条转红。
    """
    payload = build_delegation_payload(
        agent_id="a1",
        tool_name="t1",
        node_id="n1",
        arguments={
            "query": "q",
            "attachments": [MessagePart(kind="text", text="补充说明")],
        },
    )
    back = parse_delegation(payload)
    assert back is not None
    assert len(back.parts) == 1, back.parts
    assert back.parts[0].kind == "text", back.parts[0]
    assert back.parts[0].text == "补充说明", back.parts[0]


def test_a_malformed_attachment_is_dropped_and_the_rest_still_replays() -> None:
    """读不懂的附件整条丢掉，同一次委派的其余片段照常还原（§4.8）。

    载荷可能来自上一版本写的检查点，或被别的写入方动过。**为一条读不懂的片段
    让整次续接失败，代价远大于少带一个附件**——续接失败意味着整个委派重来，
    而那次委派可能已经在远端跑了很久。

    两种坏形态各喂一条：不是字典的条目、以及 `raw` 那条的 base64 串坏了。
    两条都该被丢掉，而好的那条必须还在。

    **这条判据能失败**：把丢弃改成抛出，本条以异常转红；把坏条目原样放行，
    片段数由 1 变 3，同样转红。
    """
    payload = {
        "__remote_delegation__": {
            "toolCallId": "tc-1",
            "agentId": "a1",
            "toolName": "t1",
            "arguments": {"query": "q"},
            "nodeId": "n1",
            "parts": [
                "这条根本不是字典",
                {"kind": "raw", "bytesBase64": "这串不是合法的 base64"},
                {"kind": "url", "url": "https://example.invalid/ok.pdf"},
            ],
        }
    }

    back = parse_delegation(payload)
    assert back is not None
    assert len(back.parts) == 1, f"坏条目没被丢干净：{back.parts}"
    assert back.parts[0].kind == "url", back.parts[0]
    assert back.parts[0].url == "https://example.invalid/ok.pdf", back.parts[0]


def test_a_url_part_without_an_address_never_reaches_the_wire() -> None:
    """地址为空的 url 片段不上 wire（§5.2）。

    送一个空地址过去，远端拿到的是一条声称有文件、却指不到任何东西的片段；
    它不会报错，只会把这条当作一个取不到的附件——而调用方以为文件送到了。

    **这条判据能失败**：去掉空地址的拦截，片段数由 1 变 2，立刻转红。
    """
    parts = _wire_parts(MessagePart(kind="url", url="", filename="a.pdf"))
    assert _kinds(parts) == ["text"], f"空地址片段上了 wire：{parts}"


def test_a_data_part_the_wire_cannot_express_is_dropped_not_downgraded() -> None:
    """结构化值表达不成协议库形态时整条丢掉，**不回退成文本**（权威禁止项之一）。

    回退成文本正是权威点名禁止的那种降级：远端按结构化值解析会落空，
    而正文里多出一段它不认识的序列化串。丢掉则是明确的「这条没带过去」。

    用一个协议库表达不了的值（集合）触发：JSON 里没有这种类型。

    **这条判据能失败**：把异常分支改成回退产文本片段，片段数由 1 变 2 且
    种类出现 text，立刻转红。
    """
    parts = _wire_parts(MessagePart(kind="data", data={"bad": {1, 2}}))
    assert _kinds(parts) == ["text"], f"表达不了的结构化值没被丢掉：{parts}"
    assert parts == [{"text": _MAIN}], parts


def test_attachments_given_as_payload_dicts_are_accepted() -> None:
    """附件以**载荷字典**形态传入时同样收得下（§4.8）。

    两种形态都要认：片段对象是程序化调用方直接传的，载荷字典是**从落盘载荷里
    读回来的**——中断恢复重放走的正是后一条路。只认对象时，一次中断之后
    附件就永久丢了，而重放本身不报错。

    同一份里混一条读不懂的，验它被丢掉而不牵连其余。

    **这条判据能失败**：字典形态不做还原（或还原后不收进片段），`parts` 键
    为空或不出现，立刻转红。
    """
    payload = build_delegation_payload(
        agent_id="a1",
        tool_name="t1",
        node_id="n1",
        arguments={
            "query": "q",
            "attachments": [
                {"kind": "url", "url": "https://example.invalid/e.pdf", "filename": "e.pdf"},
                "这条根本不是字典",
            ],
        },
    )
    inner = payload["__remote_delegation__"]
    assert "attachments" not in inner["arguments"], inner["arguments"]
    assert inner["parts"] == [
        {"kind": "url", "url": "https://example.invalid/e.pdf", "filename": "e.pdf"}
    ], inner["parts"]


def test_an_attachments_argument_that_is_not_a_list_is_ignored() -> None:
    """`attachments` 不是列表时整项忽略，但**仍从参数里摘掉**（§4.8）。

    摘掉这一步不能跳过：整份参数会被当元数据发给远端，留着它等于把一个
    调用方写错形态的值原样送出去；而按列表去遍历一个字符串，拿到的是一串
    单字符——那会变成一堆无意义的文本片段。

    **这条判据能失败**：形态不符时连参数一起原样返回，`attachments` 又出现在
    参数里，立刻转红。
    """
    payload = build_delegation_payload(
        agent_id="a1",
        tool_name="t1",
        node_id="n1",
        arguments={"query": "q", "attachments": "a.pdf"},
    )
    inner = payload["__remote_delegation__"]
    assert "attachments" not in inner["arguments"], inner["arguments"]
    assert inner["arguments"] == {"query": "q"}, inner["arguments"]
    assert "parts" not in inner, inner.keys()
