# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,redefined-outer-name


"""远端错误帧的识别与文案提取判据（对外兼容）。

## 这组判据防的是什么

远端真实返回过 `{"event":"error","data":{"message":"未找到匹配的意图"}}`，
而 `agent_runtime/adapters/outbound/versatile/stream_adapter.py` 此前**只认 `exception`**：

1. 该帧被当成普通帧走完；
2. 文本又取不到——`_frame_text` 只处理 `data` 是字符串、或映射且键为 `text`，
   而错误帧的载荷键是 `message`；
3. 于是**静默丢弃**。流关闭后报的是「远端流关闭但未观察到任何终止事件」，
   而远端真正说的是「未找到匹配的意图」。

**误导性错误比没有错误更贵**——它把排查方向指向本地流处理，而问题在远端的意图匹配。

## 期望值的来源

两个事件名都是**存量的对外契约**，由存量判据逐字确认：

- `.legacy-oracle/applications/versatile_adapter/tests/test_versatile_proxy.py:236-247`
  的 `test_error_event_sets_completed_and_failed`，docstring 逐字写着
  「**event=error 帧与 exception 一致**：标记 completed + is_failed，转发前端」
- 同文 `:429-440` 的工作流那条同形、终态 FAILED
- 同文 `:225-235` 是 `exception` 那条

三处的载荷都是 `{"data": {"message": ...}}`。**两条并存，不是二选一。**

这一条是「存量的测试断言是对外契约的第二事实源」的又一次验证——
从产生点反推会漏，断言记录的是当时确认过的行为。

## 每条判据怎样会失败

- 只认其中一个事件名 → 第一条读到另一个被吞
- 文案提取退回直接字符串化 → 第二条读到整个映射的字面量
- 普通帧的文本提取被破坏 → 第三条红
"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.outbound.versatile.config import VersatileConfig
from agent_runtime.adapters.outbound.versatile.stream_adapter import (
    VersatileFrameTranslator,
    VersatileRemoteError,
    VersatileStreamState,
)

#: 远端实测返回过的那句话。判据据它核对「诊断文案有没有原样传出来」。
REMOTE_MESSAGE = "未找到匹配的意图"


def _translate(frame: dict):  # noqa: ANN202
    translator = VersatileFrameTranslator(VersatileConfig(url_template="https://h/"))
    return translator.translate(frame, VersatileStreamState())


@pytest.mark.parametrize("event_name", ["error", "exception"])
def test_both_error_event_names_are_recognized(event_name: str) -> None:
    """两个错误事件名都被识别为远端失败。

    修前只认 `exception`——远端返回 `error` 时那一帧被当普通帧走完并静默丢弃。

    **这条判据能失败**：只认其中一个立刻转红（参数化两个取值各跑一次）。
    """
    frame = {"event": event_name, "data": {"message": REMOTE_MESSAGE, "intent": "我要买理财"}}

    with pytest.raises(VersatileRemoteError) as detail:
        _translate(frame)

    assert REMOTE_MESSAGE in str(detail.value)


def test_the_diagnostic_message_is_extracted_not_stringified() -> None:
    """诊断文案取的是 `data.message`，不是把整个映射字符串化。

    修前写作 `str(frame.get("data"))`——读到的是 `{'message': '…', 'intent': '…'}`
    这样的字面量，而不是那句话。调用方拿它去排查，看到的是一坨结构而非原因。

    **这条判据能失败**：退回直接字符串化立刻转红——文案里会带上花括号与键名。
    """
    frame = {"event": "error", "data": {"message": REMOTE_MESSAGE, "intent": "我要买理财"}}

    with pytest.raises(VersatileRemoteError) as detail:
        _translate(frame)

    text = str(detail.value)
    assert text == REMOTE_MESSAGE or text.startswith(REMOTE_MESSAGE), (
        f"文案不是那句话，而是被整个字符串化了：{text}"
    )
    assert "{" not in text and "intent" not in text


def test_a_message_bearing_frame_still_yields_its_text() -> None:
    """非错误帧若把文本放在 `data.message` 上，文本提取也取得到。

    此前 `_frame_text` 只处理 `data` 是字符串、或映射且键为 `text`——
    键为 `message` 时**恒取空串**，内容静默丢失。

    **这条判据能失败**：去掉 `message` 那条取值路径立刻转红。
    """
    chunk = _translate({"event": "chunk", "data": {"message": "一段正文"}})

    assert chunk is not None
    assert "一段正文" in (chunk.content or ""), f"文本没被取出来：{chunk.data}"


@pytest.mark.parametrize(
    ("frame_type", "means_end"),
    [("finish", True), ("runCompleted", True), ("dialogId", False)],
)
def test_control_frames_are_swallowed(frame_type: str, means_end: bool) -> None:
    """低码工作流的三类控制帧被吞，其中两类同时是「远端不再发帧」的信号。

    期望值来源（**形态与断言都取自存量判据，不是编的**）：

    - `.legacy-oracle/applications/versatile_adapter/tests/test_runner_stream.py:221`
      docstring 逐字：「workflow adapter：按 intent 匹配；**finish/runCompleted/dialogId 帧被吞**」，
      `:225-227` 是三行真实样例
    - 同目录 `test_versatile_proxy.py:390-395` 参数化断言三者全吞，且
      `ctx.completed is (skip_type in {"finish", "runCompleted"})`——**只有前两类标记完成**

    修前我方三类都不认识，当普通帧投给客户端；且前两类不被当作结束信号，
    流关闭时会误报「远端流关闭但未观察到任何终止事件」——与错误事件名那条
    是同一种误导性错误。

    **这条判据能失败**：任一类重新出帧、或结束信号的归属改了，立刻转红。
    """

    translator = VersatileFrameTranslator(VersatileConfig(url_template="https://h/"))
    state = VersatileStreamState()

    chunk = translator.translate({"type": frame_type, "data": {"content": ""}}, state)

    assert chunk is None, f"{frame_type} 帧被投给了客户端，而存量吞掉它"
    assert state._seen_end_signal is means_end, (
        f"{frame_type} 的结束信号归属不对：读到 {state._seen_end_signal}，应为 {means_end}"
    )


def test_node_attributes_are_read_from_the_payload_not_only_the_top_level() -> None:
    """节点属性在**载荷里**也要读得到——真实帧就是这么发的。

    存量形态逐字：`{"event":"message","data":{"node_type":"End","is_finished":true}}`
    （`.legacy-oracle/applications/versatile_adapter/tests/
    test_versatile_proxy.py:218`，同目录 `test_runner_stream.py:110` 与 `:140` 同形）。
    存量对整个报文串做正则匹配，**不受嵌套层级影响**。

    **修前本仓只看顶层**（`frame.get("node_type")`）——对真实帧恒取不到，于是：

    1. 业务终态**永远识别不出来**，每条流关闭时都抛
       「远端流关闭但未观察到任何终止事件」——与错误事件名那条是同一种误导性错误，
       它把排查方向指向连接，而远端其实正常跑完了；
    2. 结果提取规则按节点名与节点类型匹配，两个值都取不到，**从未生效过**。

    **这条判据能失败**：把取值改回只看顶层立刻转红。
    """

    translator = VersatileFrameTranslator(VersatileConfig(url_template="https://h/"))
    state = VersatileStreamState()

    translator.translate(
        {"event": "message", "data": {"node_type": "End", "is_finished": True}}, state
    )

    assert state._seen_terminal is True, "业务终态没被识别——节点属性只从顶层取了"
    assert state._seen_end_signal is True

    # 流关闭时应能正常收口，而不是抛「未观察到任何终止事件」
    assert translator.on_stream_closed(state) is not None


def test_result_extraction_matches_attributes_inside_the_payload() -> None:
    """结果提取规则对**载荷里**的节点名与节点类型也生效。

    修前两个值都从顶层取、恒为空，规则的匹配条件永不成立——**它从未生效过**。

    **这条判据能失败**：把取值改回只看顶层立刻转红（提取不到，收口内容为空或来自增量）。
    """
    from agent_runtime.adapters.outbound.versatile.config import (  # noqa: PLC0415
        ResultExtraction,
    )

    config = VersatileConfig(
        url_template="https://h/",
        result_extraction=ResultExtraction(
            node_name="WorkflowQAResponseNode", node_type="QA"
        ),
    )
    translator = VersatileFrameTranslator(config)
    state = VersatileStreamState()

    translator.translate(
        {
            "data": {
                "node_type": "QA",
                "node_name": "WorkflowQAResponseNode",
                "text": "工作流答案",
            }
        },
        state,
    )

    assert state._extracted == "工作流答案", (
        f"结果提取规则没有生效（提取到 {state._extracted!r}）——节点属性只从顶层取了"
    )


def test_the_error_code_is_read_from_the_payload() -> None:
    """错误码在**载荷里**也要读得到。

    存量构造的错误帧是 `{"event":"error","data":{"code":"","message":...}}`
    （`.legacy-oracle/applications/versatile_adapter/adapters/
    versatile_a2a_gateway.py:282`、`:295`、`:308` 三处同形）。

    **修前只看顶层——错误码恒为空**，而它是错误分类的锚点。
    与节点属性那处是同一族缺陷。

    **这条判据能失败**：把错误码取值改回只看顶层立刻转红。
    """

    translator = VersatileFrameTranslator(VersatileConfig(url_template="https://h/"))

    with pytest.raises(VersatileRemoteError) as detail:
        translator.translate(
            {"event": "error", "data": {"code": "E42", "message": "远端拒绝"}},
            VersatileStreamState(),
        )

    assert detail.value.code == "E42", (
        f"错误码没被取到（读到 {detail.value.code!r}）——只从顶层取了"
    )


def test_the_outbound_handler_reuses_the_domain_rule_for_user_input() -> None:
    """出站处理器取「本轮用户输入」时**复用领域方法**，不自己再写一遍规则。

    此前它是 `ServeRequest.last_user_query()` 的第二份实现（倒序找第一条有内容的、
    **不看角色**），两份规则确实漂开了——同一输入下：

        领域方法 → "帮我查余额"
        适配层   → "好的，正在查询"（智能体自己上一轮的回复）

    而那个值会被当成用户本轮输入送给远端。领域方法那份已按上游
    `ServeRequest.lastMessageWithContent()` 对齐。

    **这条判据能失败**：适配层重新自己实现一遍规则立刻转红。
    """
    from agent_runtime.adapters.outbound.versatile.handler import (  # noqa: PLC0415
        VersatileAgentHandler,
    )
    from agent_runtime.domain.context import ServeRequest  # noqa: PLC0415

    request = ServeRequest(
        messages=[
            {"role": "user", "content": "帮我查余额"},
            {"role": "assistant", "content": "好的，正在查询"},
        ]
    )

    assert VersatileAgentHandler._last_text(request) == request.last_user_query()
    assert VersatileAgentHandler._last_text(request) == "帮我查余额"
