# coding: utf-8

"""宿主字典事件的终态语义：`completed` 是完成信号，终答是另一种块（Feat-Func-002b §4.4）。

## 为什么单独一份

宿主字典事件翻译件（`adapters/outbound/hostagent/dict_event_handler.py`）是「完成信号」
这种块在本仓的**主要产出方**——存量 REST 通道对它不出帧、阻塞式答案把它的正文当最低
优先级回落。它与终答块（`final_answer_chunk`，出帧）必须是两种块，否则投影层区分不开。
既有判据里引用这个翻译件的三份都在差分冻结集内（订正期间一字不许动），
故新判据单独落一份。

## 每条判据怎样会失败

- 翻译件把 `completed` 产成终答块（漏带事件名，或带错）→ 第一条红
- 翻译件把 `final_answer_chunk` 吞掉或改名 → 第二条红
- 普通事件被误判为终答或完成 → 第三条红
"""
from __future__ import annotations

from agent_runtime.adapters.outbound.hostagent.dict_event_handler import map_dict_event
from agent_runtime.domain.result import QueryChunk


def test_host_completed_event_is_a_completion_signal_not_an_answer():
    """宿主 `completed`（带或不带正文）→ 完成信号。"""
    with_text = map_dict_event({"type": "completed", "data": {"content": "余额为 6312.58 元"}})
    without = map_dict_event({"type": "completed", "data": {}})
    for chunk in (with_text, without):
        assert chunk is not None
        assert chunk.is_completion and not chunk.is_answer
        assert chunk.event_type == QueryChunk.EVENT_COMPLETED
        assert not chunk.is_final_answer  # 旧名已收为 is_answer 的同义：完成信号不算终答
    assert with_text.content == "余额为 6312.58 元"
    assert without.content == ""


def test_host_final_answer_chunk_passes_through_as_an_answer_block():
    """存量的终答事件 `final_answer_chunk` 经通用透传成为终答块，事件名原样、正文原样。"""
    chunk = map_dict_event({"type": "final_answer_chunk", "data": {"content": "最终答案"}})
    assert chunk is not None
    assert chunk.is_answer and not chunk.is_completion
    assert chunk.event_type == QueryChunk.EVENT_FINAL_ANSWER_CHUNK
    assert chunk.content == "最终答案"


def test_ordinary_host_events_are_neither():
    """`thought` / `tool_start` 这类过程事件既不是终答也不是完成信号。"""
    for event_type in ("thought", "tool_start", "tool_end", "summary"):
        chunk = map_dict_event({"type": event_type, "data": {"content": "x"}})
        assert chunk is not None
        assert not chunk.is_answer and not chunk.is_completion
