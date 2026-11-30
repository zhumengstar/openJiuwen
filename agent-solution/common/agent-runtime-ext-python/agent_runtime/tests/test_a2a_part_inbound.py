# coding: utf-8

"""FEAT-036 R-RT-1／R-RT-2：入站 Part 完整解析与 Handler 入参模型。

对应权威 `FEAT-036-a2a-part-file-and-data-transfer.md:26`（入站必须完整解析
`text`/`raw`/`url`/`data` 四类与共享元数据）、`:27`（Handler 模型必须能取到它们）、
`:64`（必须完整保留每个 Part 的顺序和内容）、`:142`（runtime 不得自动下载 url）。

**用真的 protobuf 消息，不用手搓的替身**：要证的是「协议报文进来之后领域层拿到什么」，
替身证不了 proto 的 `oneof` 判别、`bytes` 的 base64 往返、`data` 的 `Value` 归一
这三件——而它们正是这条链路上会出错的地方。
"""

from __future__ import annotations

import base64

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")

from agent_runtime.adapters.inbound.a2a.protocol_adapter import (  # noqa: E402
    to_execution_context,
)
from agent_runtime.domain.message_part import (  # noqa: E402
    KIND_DATA,
    KIND_RAW,
    KIND_TEXT,
    KIND_URL,
)
from agent_runtime.tests.doubles import FakeRequestContext

_PDF = b"%PDF-1.7 hello-bytes"


def _message(parts):
    """wire JSON 的 parts 数组 → 真 protobuf `Message`（经协议库自己的 JSON 映射）。"""
    from a2a.types import SendMessageRequest
    from google.protobuf.json_format import ParseDict

    request = ParseDict(
        {
            "message": {
                "messageId": "m1",
                "contextId": "c1",
                "role": "ROLE_USER",
                "parts": parts,
            }
        },
        SendMessageRequest(),
    )
    return request.message


def _ctx(message) -> FakeRequestContext:
    """本适配器实际消费的几项；文本走协议库自己的抽取，与生产同源——自己拼一份就测不出分叉。"""
    return FakeRequestContext(message=message, tenant="tenant-a")


def _parts_of(parts):
    return to_execution_context(_ctx(_message(parts))).last_user_parts()


# ── 一 · url Part（`FEAT-036:26`、`:142`）──────────────────────────────


def test_a_url_part_keeps_its_url_filename_and_media_type():
    parts = _parts_of(
        [
            {
                "url": "https://bank.example/report.pdf",
                "filename": "report.pdf",
                "mediaType": "application/pdf",
            }
        ]
    )
    assert len(parts) == 1
    assert parts[0].kind == KIND_URL
    assert parts[0].url == "https://bank.example/report.pdf"
    assert parts[0].filename == "report.pdf"
    assert parts[0].media_type == "application/pdf"


def test_a_url_part_is_not_downloaded_by_the_runtime(monkeypatch):
    """`FEAT-036:142` 明禁 runtime 自动下载 url（安全基线：沿用资源侧鉴权）。

    判法是**绊线**：把 httpx 的两个发送入口换成会抛的实现，去协议化过程中一旦有人
    加了下载就立刻炸。**这条能失败**——在 `_message_part` 里加一行 `httpx.get(url)`
    即转红。绊线只覆盖 httpx 这一个客户端，那是本仓唯一在用的（`pyproject.toml`
    的 `dependencies`），换库时这条判据要跟着换。
    """
    import httpx

    def _forbidden(*args, **kwargs):
        raise AssertionError("runtime 对 url Part 发起了 HTTP 请求——违反 FEAT-036:142")

    monkeypatch.setattr(httpx.Client, "send", _forbidden)
    monkeypatch.setattr(httpx.AsyncClient, "send", _forbidden)
    parts = _parts_of([{"url": "https://bank.example/report.pdf"}])
    assert parts[0].url == "https://bank.example/report.pdf"


# ── 二 · raw Part（`FEAT-036:26`、`:27`）───────────────────────────────


def test_a_raw_part_arrives_as_decoded_bytes():
    """领域层拿到的是**已解码字节**，不是 base64 字符串（见 `MessagePart` 的模块文档）。"""
    parts = _parts_of(
        [
            {
                "raw": base64.b64encode(_PDF).decode(),
                "filename": "a.pdf",
                "mediaType": "application/pdf",
            }
        ]
    )
    assert len(parts) == 1
    assert parts[0].kind == KIND_RAW
    assert parts[0].raw == _PDF, "raw 字节与入站字节不逐字节相等"
    assert isinstance(parts[0].raw, bytes)
    assert parts[0].filename == "a.pdf"
    assert parts[0].media_type == "application/pdf"


def test_a_raw_part_does_not_print_its_bytes():
    """`repr` 只出长度、不出内容。

    单个 `raw` 解码后可达 10MB（`FEAT-036:30`），而一条日志、一次断言失败信息、
    一个异常回溯都足以把它整个打出去。**这条能失败**：把 `MessagePart` 的
    `__repr__` 删掉，回落到数据类自动生成的那个即转红。
    """
    text = repr(_parts_of([{"raw": base64.b64encode(_PDF).decode()}])[0])
    assert "20 bytes" in text
    assert "PDF" not in text


# ── 三 · 多文件 raw：全部保留且保序（`FEAT-036:64`）────────────────────


def test_multiple_raw_parts_keep_their_order_and_do_not_swap_metadata():
    """3 个 raw + 1 个 text 一次送入：4 个片段全部保留、保序、各自元数据不串。"""
    blobs = [b"file-one", b"file-two-longer", b"3"]
    parts = _parts_of(
        [
            {"text": "请一起分析这三份"},
            *[
                {
                    "raw": base64.b64encode(blob).decode(),
                    "filename": f"f{i}.bin",
                    "mediaType": f"application/x-{i}",
                }
                for i, blob in enumerate(blobs)
            ],
        ]
    )
    assert [p.kind for p in parts] == [KIND_TEXT, KIND_RAW, KIND_RAW, KIND_RAW]
    assert parts[0].text == "请一起分析这三份"
    assert [p.raw for p in parts[1:]] == blobs
    assert [p.filename for p in parts[1:]] == ["f0.bin", "f1.bin", "f2.bin"]
    assert [p.media_type for p in parts[1:]] == [
        "application/x-0",
        "application/x-1",
        "application/x-2",
    ]


def test_the_text_projection_is_unchanged_when_files_travel_alongside():
    """带文件时 `last_user_query()` 仍只给文本，取值与协议库的拼接语义一致。

    六处消费方（`adapters/outbound/agentcore/handler.py` 等）读的都是这个投影，
    Part 是**另加**的一条投影、不取代它。
    """
    ctx = to_execution_context(
        _ctx(
            _message(
                [
                    {"text": "第一句"},
                    {"raw": base64.b64encode(_PDF).decode(), "filename": "a.pdf"},
                    {"text": "第二句"},
                ]
            )
        )
    )
    assert ctx.last_user_query() == "第一句\n第二句"


# ── 四 · data Part：原生类型，不是 wire 类型（`protocol_adapter` 的既有事故）──


def test_a_data_part_arrives_as_native_python_types():
    """`data` 到领域层时必须是原生 dict/list，**不是 `Struct`/`ListValue`**。

    本模块的 `_client_metadata` 记录过这个实测事故：wire 类型直接穿透进
    `ServeRequest.metadata`，于是领域层所有 `isinstance(..., dict)` /
    `isinstance(..., (list, tuple))` 判别对来自报文的嵌套值恒为假。
    Part 的 `data` 走同一条归一，本条正面锁住它。
    """
    parts = _parts_of(
        [
            {
                "data": {"risk": 3, "tags": ["a", "b"], "nested": {"k": True}},
                "filename": "params.json",
            }
        ]
    )
    assert len(parts) == 1
    assert parts[0].kind == KIND_DATA
    assert isinstance(parts[0].data, dict)
    assert isinstance(parts[0].data["tags"], list)
    assert isinstance(parts[0].data["nested"], dict)
    assert parts[0].data["tags"] == ["a", "b"]
    assert parts[0].data["nested"] == {"k": True}
    assert parts[0].filename == "params.json"


def test_protobuf_numbers_reach_the_agent_as_doubles_like_upstream():
    """protobuf 结构值只有双精度，数字到达智能体时保持为 float，与上游 Java 实际保留双精度表示一致。"""
    from google.protobuf.struct_pb2 import Struct

    message = _message([
        {"data": {"risk": 3, "ratio": 0.5}, "metadata": {"n": 2}},
        {"data": {"session_context": {"body": {"amount": 7}}}},
    ])
    ctx = _ctx(message)
    request_metadata = Struct()
    request_metadata.update({"req": 4})
    ctx.metadata = request_metadata
    request = to_execution_context(ctx)

    part = request.last_user_parts()[0]
    assert isinstance(part.data["risk"], float) and part.data["risk"] == 3.0 and part.data["ratio"] == 0.5, part.data
    assert isinstance(part.metadata["n"], float), part.metadata
    assert isinstance(request.metadata["req"], float), request.metadata
    from agent_runtime.domain.context import ServeRequest

    body = request.metadata[ServeRequest.REQUEST_BODY_META_KEY]
    assert isinstance(body["amount"], float), body


# ── 五 · 控制面片段不得漏给业务 Agent ─────────────────────────────────


_SESSION_CTX = {
    "data": {
        "session_context": {
            "sub_task_path": ["root", "child"],
            "body": {"biz": "x"},
        }
    }
}


def test_the_control_plane_part_is_stripped_from_the_business_part_set():
    """我方的 `session_context` 数据片段不进业务 Agent 看到的 Part 集合。

    它是本仓自己的链路控制载荷（`session_context_of` 消费它取 `sub_task_path`／
    `body`）。一旦开始保留全部 Part，业务 Agent 会看到一个它没发过、也读不懂的
    结构化参数，而**多跳链路上每一跳都会有一个**。

    与 `_CONTROL_KEYS` 对 metadata 做的是同一件事——那一处逐字写着「客户端若在自己的
    请求里带了同名键，**不采信**」。**这条能失败**：把 `_parts_of` 里的剔除分支删掉
    即转红。
    """
    ctx = to_execution_context(
        _ctx(
            _message(
                [
                    {"text": "查余额"},
                    _SESSION_CTX,
                    {"raw": base64.b64encode(_PDF).decode(), "filename": "a.pdf"},
                ]
            )
        )
    )
    kinds = [p.kind for p in ctx.last_user_parts()]
    assert kinds == [KIND_TEXT, KIND_RAW], f"控制面片段漏进了业务 Part 集合：{kinds}"
    # 剔除不能把它读的那两项一起弄丢——控制面本身仍要正常解析
    assert ctx.sub_task_path == ("root", "child")
    assert ctx.request_body == {"biz": "x"}


def test_a_message_carrying_only_the_control_plane_part_stays_text_shaped():
    """多跳链路上的纯文本请求（文本 + 我方控制面片段）形状与首跳纯文本逐字相同。

    这是上一条的补角：剔除之后剩下的只有文本，`messages[0]` 就不该多出 `parts` 键
    ——否则「纯文本兼容」在**第二跳之后**悄悄失效，而首跳的判据全绿。
    """
    ctx = to_execution_context(_ctx(_message([{"text": "查余额"}, _SESSION_CTX])))
    assert ctx.messages == [{"role": "user", "content": "查余额"}]
    assert ctx.last_user_parts() == []
    assert ctx.sub_task_path == ("root", "child")


# ── 六 · 纯文件请求（无任何文本）────────────────────────────────────


def test_a_file_only_request_is_accepted_and_reachable():
    """没有任何文本片段的请求要收下，且 Part 取得到。

    `_last_message_with_content` 的第一步要求 `content is not None`：`content` 若写
    `None`，这条消息会被选择器整条跳过，`last_user_parts()` 与 `last_user_query()`
    一起取不到——一次合法的纯文件调用会表现得像一次空请求。故 `of_parts` 写空串。

    **收下不等于业务 Agent 能拿它做出有意义的事**：没有文本指令时模型产出什么是业务
    Agent 的编排问题。runtime 既不替它合成 `query`，也不因此拒绝请求。
    """
    ctx = to_execution_context(
        _ctx(_message([{"raw": base64.b64encode(_PDF).decode(), "filename": "a.pdf"}]))
    )
    assert ctx.last_user_query() == ""
    assert ctx.messages[0]["content"] == ""
    assert [p.filename for p in ctx.last_user_parts()] == ["a.pdf"]


# ── 七 · 领域投影自身的两条纪律 ──────────────────────────────────────


def test_the_part_projection_uses_the_same_selector_as_the_text_one():
    """Part 投影与正文投影必须选中**同一条消息**。

    `_last_message_with_content` 的文档逐字记录过此前两个投影各自倒序扫描、判据还不同，
    于是同一次调用里正文与元数据来自两条不同的消息。Part 是第三个投影，另写一套扫描
    就是把那个事故再制造一遍——而且更隐蔽，因为文本对得上、只有 Part 对不上。

    判法：messages 末尾接一条 assistant 消息（带自己的 parts）。选择器按 role 过滤，
    两个投影都该仍取到那条 user 消息。
    """
    from agent_runtime.domain.context import ServeRequest
    from agent_runtime.domain.message_part import MessagePart

    mine = MessagePart(kind=KIND_RAW, raw=b"user-file")
    theirs = MessagePart(kind=KIND_RAW, raw=b"assistant-file")
    request = ServeRequest(
        messages=[
            {"role": "user", "content": "我的", "parts": [mine]},
            {"role": "assistant", "content": "它的", "parts": [theirs]},
        ]
    )
    assert request.last_user_query() == "我的"
    assert request.last_user_parts() == [mine]


def test_the_part_projection_returns_a_defensive_copy():
    """返回原列表的引用会让调用方 `append` 一下就污染了请求对象。"""
    from agent_runtime.domain.context import ServeRequest
    from agent_runtime.domain.message_part import MessagePart

    request = ServeRequest(
        messages=[{"role": "user", "content": "", "parts": [MessagePart()]}]
    )
    got = request.last_user_parts()
    got.append(MessagePart(kind=KIND_URL, url="https://injected"))
    assert len(request.last_user_parts()) == 1
