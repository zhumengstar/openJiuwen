# coding: utf-8

"""FEAT-001 A2A 协议隔离：RequestContext → ServeRequest（裸环境，a2a-free）。"""
from __future__ import annotations

from agent_runtime.adapters.inbound.a2a.protocol_adapter import to_execution_context
from agent_runtime.domain.message_part import KIND_TEXT, KIND_URL
from agent_runtime.tests.doubles import FakeRequestContext


def _context() -> FakeRequestContext:
    return FakeRequestContext(user_input="查余额", tenant="tenant-a", metadata={"trace_id": "t1"})


def test_maps_request_context_fields():
    ctx = to_execution_context(_context())
    # ServeRequest 权威 7 字段；messages 承载输入，task/agent 不承载
    assert ctx.last_user_query() == "查余额"
    assert ctx.messages == [{"role": "user", "content": "查余额"}]
    assert ctx.conversation_id == "conv-1"
    # 上下文里的 `tenant` 是客户端自填的请求参数，不是受信来源——租户只取请求头
    # `x-tenant-id`（上游 `A2AProtocolAdapter.toServeRequest` 同形）。本替身不带请求头，故为空。
    assert ctx.tenant_id == ""
    # 协议侧的 metadata 原样透传，一项不丢
    assert ctx.metadata["trace_id"] == "t1"


def test_task_id_is_not_a_serve_request_field():
    """任务标识不得成为 ServeRequest 的字段——「状态作用域」簇要整簇补齐。

    **这条判据能失败**：给 ServeRequest 加一个 task 字段即转红。它锁的是权威
    `FEAT-002` §2 能力表那条约束，与下一条的「以关联事实进 metadata」是两件事。
    """
    from dataclasses import fields

    from agent_runtime.domain.context import ServeRequest

    names = {f.name for f in fields(ServeRequest)}
    assert names == {
        "conversation_id", "tenant_id", "user_id", "space_id",
        "messages", "stream", "metadata",
        # Feat-Func-001b 的内部字段：不接收外部入参，repr/相等性隐藏
        "remote_response_metadata",
    }, f"ServeRequest 字段集偏离权威 7 字段：{sorted(names)}"


def test_task_id_travels_as_metadata_association():
    """任务标识以关联事实的形态进 metadata，供远端委派批次定位影子任务。

    期望值来源：Feat-Func-004b §5.1 的影子任务键形态 `shadow:{智能体标识}:{父任务标识}`
    ——批次快照要跨轮取回就必须拿到父任务标识，而 application 层只见 ServeRequest。

    **这条判据能失败**：去协议化时不再透传任务标识即转红，届时多成员批次的批次标识
    无法跨轮保持、成员会话标识每轮变化、远端会话对不上。
    """
    ctx = to_execution_context(_context())
    assert ctx.task_id == "task-1"
    assert ctx.metadata["task_id"] == "task-1"


def test_task_id_absent_yields_empty_not_key():
    """协议侧无任务标识时不往 metadata 塞空键——空串键会让下游误判为"有但为空"。"""
    class _NoTask:
        context_id = "conv-1"

    ctx = to_execution_context(_NoTask())
    assert ctx.task_id == ""
    assert "task_id" not in ctx.metadata


def test_missing_fields_default_empty():
    class _Empty:
        pass

    ctx = to_execution_context(_Empty())
    assert ctx.last_user_query() == ""
    assert ctx.messages == []
    assert ctx.conversation_id == ""
    assert ctx.tenant_id == ""
    assert ctx.metadata == {}


class _FakeMessage:
    """只带 `parts` 的替身消息——**非 protobuf**，故判别走「哪个内容键有值」那条回落路径。"""

    def __init__(self, parts):
        self.parts = parts


def _ctx_with_parts(parts) -> FakeRequestContext:
    """带 Part 集合的替身请求上下文。文本投影恒非空，避免这条判据同时去验「无文本时取哪条消息」。"""
    return FakeRequestContext(
        user_input="有内容", tenant="tenant-a", metadata={"trace_id": "t1"}, message=_FakeMessage(parts)
    )


def test_a_blank_text_part_is_skipped_on_the_non_protobuf_path():
    """纯空白文本片段在**非 protobuf 形态**下同样被整条跳过。

    这条补的是一个真实盲区：入站 Part 那组判据把字典当 wire JSON 喂给协议库造真 protobuf
    消息，于是**判别恒走 `WhichOneof` 那条路**；而适配件自己声明可裸测、为替身与非 protobuf
    传输留了「哪个内容键有值」的回落路径，那条路径上的空白跳过此前零判据覆盖。

    两类形态必须同判，否则同一份报文经不同传输进来会得到不同的 Part 集合。
    """
    req = to_execution_context(_ctx_with_parts([{"text": "   "}, {"url": "https://bank.example/r.pdf"}]))
    parts = req.last_user_parts()
    assert len(parts) == 1, f"空白文本片段没有被跳过：{[p.kind for p in parts]}"
    assert parts[0].kind == KIND_URL


def test_blankness_only_skips_text_on_the_non_protobuf_path():
    """空白只对 `text` 成立：其余三类的取值是不是空白，不改变它们的存在性。

    放宽到四类会让 `{"url": "   "}` 这类片段整条消失，而权威对空白 `url` 另有一条
    「须为非空白字符串」的错误表面——那两条的对外 message 不同，不能混。
    """
    req = to_execution_context(_ctx_with_parts([{"url": "   "}]))
    assert len(req.last_user_parts()) == 1


def test_a_non_blank_text_part_survives_on_the_non_protobuf_path():
    """对照：非空白文本仍然保留——证明上面两条判的是空白，不是把文本整类判没了。

    **集合里必须同时有一个非文本片段**：`ServeRequest.of_parts` 的既定形态是
    「不带三类非文本 Part 时形状不变」，即纯文本请求根本不附加 Part 投影。
    只放一个文本片段来验「它有没有被保留」，读出来恒为空——那验的是投影要不要建，
    不是空白判定。本条因此放一个 url 片段作为投影存在的前提。
    """
    req = to_execution_context(
        _ctx_with_parts([{"text": "  实际内容  "}, {"url": "https://bank.example/r.pdf"}])
    )
    parts = req.last_user_parts()
    assert len(parts) == 2, f"非空白文本被误跳过：{[p.kind for p in parts]}"
    assert parts[0].kind == KIND_TEXT
