# coding: utf-8

"""自定义 REST 流式投影的终态语义（Feat-Func-002b §4.4，施工台账 QCT 第 6 步）。

## 它锁什么

流式出口对**完成信号**不出帧（存量 `completed → return None`），对**终答块**出帧
（存量 `final_answer_chunk` 走兜底分支）。两者此前共用一个标记、一起被吞——确定性
Workflow 没有中间事件，吞掉终答就是 0 字节空流（社区 issue #151）。

部署级 E2E `run-workflow-stream.sh` 在真 socket 上验同一件事；本份在进程内
直接调投影件，快、且能逐块变异。两者互补：那边验装配与传输，这边验判别法本身。

## 每条判据怎样会失败

- 投影层又按旧标记一刀切（或把终答块也当完成信号）→ 第一、三条红
- 投影层把完成信号也放出去 → 第二条红（多出一帧，差分同时会红）
"""
from __future__ import annotations

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.domain.result import QueryChunk

_KW = {"agent_id": "agent-1", "conversation_id": "conv-1", "elapsed": 0.1}


def _fmt(chunk):
    return MobileBankChannel().format_event(chunk, **_KW)


def test_an_answer_block_is_emitted_with_the_legacy_event_name():
    """终答块出帧，事件名是存量的 `final_answer_chunk`，正文原样。

    权威 `CL-855dad7be797`（FEAT-022：流式响应必须是可解析的 SSE，每帧携带可识别的
    事件语义）与 `CL-b3c9244434a8`（流式连接的结束须与标准 Task 终态一致，不得无语义地
    裸断）：终答被吞时客户端收到的是 0 帧后的连接关闭——没有任何一帧承载终态语义。
    """
    env = _fmt(QueryChunk.of_final_answer("余额 6312.58", event_type=QueryChunk.EVENT_FINAL_ANSWER_CHUNK))
    assert env is not None, "终答块被吞了（issue #151 的病灶）"
    assert env["custom_rsp_data"]["event"] == "final_answer_chunk"
    assert env["custom_rsp_data"]["content"] == "余额 6312.58"
    assert env["success"] is True and env["error"] == ""


def test_a_completion_signal_is_not_emitted_even_with_text():
    """完成信号不出帧——带正文也不出（存量对带正文的 completed 同样不出帧，差分实测）。"""
    assert _fmt(QueryChunk.of_final_answer("", event_type=QueryChunk.EVENT_COMPLETED)) is None
    assert _fmt(QueryChunk.of_final_answer("余额为 6312.58 元", event_type=QueryChunk.EVENT_COMPLETED)) is None


def test_a_stream_of_only_an_answer_block_yields_exactly_one_frame():
    """确定性 Workflow 的形态：零中间事件、只有终答块 → 恰好一帧，不多不少。

    `CL-b3c9244434a8`：这一帧就是流结束前唯一承载终态语义的帧（社区 issue #151 的形态）。
    """
    chunks = [QueryChunk.of_final_answer("查余额-回显", event_type=QueryChunk.EVENT_FINAL_ANSWER_CHUNK)]
    frames = [env for env in (_fmt(c) for c in chunks) if env is not None]
    assert len(frames) == 1
    assert frames[0]["custom_rsp_data"]["event"] == "final_answer_chunk"
