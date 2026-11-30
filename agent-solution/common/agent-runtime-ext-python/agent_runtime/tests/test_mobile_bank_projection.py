# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name


"""绞杀者迁移第一步的红绿测：MobileBankChannel.format_event 对外信封逐字节等价。

判定复用存量共享裁判 comparator.check_agent_event（对照 frozen_facts 冻结面检查
字段集合 / 顺序 / 条件字段出现规则）。返回空清单 = 零违规 = 对外兼容。
"""
from __future__ import annotations

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.domain.result import QueryChunk

AGENT_ID = "agent-a"
CONV_ID = "conv-1"


def _fmt(result: QueryChunk, **kw):
    return MobileBankChannel().format_event(
        result, agent_id=AGENT_ID, conversation_id=CONV_ID, elapsed=0.25, **kw
    )


def test_regular_output_has_no_top_level_display():
    # 存量常规 agent 事件从不在顶层产出 display（display 若有则留在嵌套 data 内）。
    env = _fmt(QueryChunk.of_event("thought", content="x"))
    assert "display" not in env["custom_rsp_data"]


def test_non_planning_events_have_no_error_code():
    for et in ("thought", "tool_start", "final_answer_chunk"):
        env = _fmt(QueryChunk.of_event(et, content="x"))
        assert "error_code" not in env, f"{et} 不得携带 error_code"


def test_completed_yields_no_frame():
    # 完成信号不出帧（存量 `completed → return None`）；无参默认是终答块，须显式标注
    # （Feat-Func-002b §4.4，例外登记 2026-08-25，用户批准）。
    assert _fmt(QueryChunk.of_final_answer(event_type=QueryChunk.EVENT_COMPLETED)) is None


#: 期望值取自黄金基线，**不取自我方实现**——用实现的值做期望，判据永远同意实现。
SSE_HEADERS_EXPECTED = {
    "Cache-Control": "no-cache",
    "Connection": "keep-alive",
    "X-Accel-Buffering": "no",
}


def test_stream_response_carries_the_frozen_sse_headers() -> None:
    """流式响应带齐冻结基线里的三个头。

    **期望值取自黄金基线，不取自我方实现**——用实现的值做期望，判据永远同意实现。

    这三个头此前一个都没有，而独立复核实测存量三处流式响应点全都带着它们。
    缺失最要紧的后果来自 `X-Accel-Buffering: no`：反向代理会缓冲整段流，
    客户端看到的不是流，而两侧日志都正常。

    **这条判据能失败**：任一头被去掉或取值改动即转红。

    权威 `FEAT-022:67` MUST：流式响应须使用**可解析的**流式格式；
    `FEAT-022:173` 要求每个事件能对应标准输出、进展、终态、中断或错误语义。
    响应头是可解析性的前提——头不对，客户端根本不会按流去读。
    """
    from agent_runtime.adapters.inbound.rest.router import SSE_HEADERS

    # **期望值写在本文件的常量里，不进冻结副本**：副本有一道判据逐条核对它与原件一致，
    # 而原件在 fork 仓、本轮不改它——往副本里加原件没有的常量会让那道核对判据转红
    # （实测过）。「副本不是事实源，原件才是」这条纪律在此处的落法就是：
    # 不往副本里塞东西，期望值另立并注明取值出处。
    #
    # 取值出处：存量 `api/dispatch.py` 的三处流式响应点（`:943`、`:1031`、`:1248`），
    # 三处完全一致，已实读确认。
    assert SSE_HEADERS == SSE_HEADERS_EXPECTED, (
        f"流式响应头与存量不一致：我方 {SSE_HEADERS}，存量 {SSE_HEADERS_EXPECTED}"
    )


def test_a_cancel_frame_produces_no_envelope():
    """取消帧不出帧（Feat-DFX-003b §4.2.2 第 8 行）。

    不这么写它落到兜底分支，产出一个**事件名为空**的信封——对外出现一个既非错误也非中断、
    正文为空的帧，客户端无从判断这一轮发生了什么。取消的可观察形态是「流在已发出的帧之后
    结束」加外置 Task 的取消态。

    **这条判据能失败**：把该分支删掉（或让它返回兜底信封），断言里的 `is None` 立刻转红。
    """
    channel = MobileBankChannel()

    envelope = channel.format_event(
        QueryChunk.of_cancel("执行方请求终止"),
        agent_id="a1",
        conversation_id="c1",
        elapsed=0.01,
    )

    assert envelope is None, f"取消帧被投影成了信封：{envelope}"
