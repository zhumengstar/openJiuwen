# coding: utf-8

"""Slice 3 Tier1：openJiuwen OutputSchemaToChunk 映射契约。

用真实 agent-core `OutputSchema{type,index,payload}`（base.py）的**忠实 stand-in**
驱动，断言映射对齐 Feat-Func-002b《本地框架适配》 §4.1 + 真实 agent-core 发射点（react_agent.py:851/
858/868/1738、interaction.py:48）。非对外考卷——整条链的存量兼容由部署级 E2E 盲判。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.agentcore.stream_adapter import OutputSchemaToChunk
from agent_runtime.domain.result import QueryChunk

A = OutputSchemaToChunk()


class _OutputSchema:
    """真实 agent-core OutputSchema{type,index,payload} 的忠实 stand-in（结构同 base.py）。"""

    #: 属性名保持 type，与真实字段一致；参数名加尾下划线避开内置名。
    def __init__(self, type_, payload, index=0):
        self.type = type_
        self.index = index
        self.payload = payload


class _InteractionOutput:
    """真实 agent-core InteractionOutput{id,value}（pydantic BaseModel）的忠实 stand-in
    （interaction.py:27-29；主交互路径发射此形态，:45/:86）。"""

    def __init__(self, id_, value):
        self.id = id_
        self.value = value


def test_llm_output_maps_to_output_event():
    r = A.map_one(_OutputSchema("llm_output", {"content": "回答片段", "result_type": "answer"}))
    assert r.type == QueryChunk.TYPE_CHUNK
    assert r.event_type == "llm_output"
    assert r.content == "回答片段"
    assert "result_type" not in r.data.get("data", {})  # 元字段不透进对外 data


def test_output_extracts_plugin_and_drops_meta():
    # 对齐存量 format_event：plugin（tool_* 工具名）拆到 OutputEvent.plugin，不留在 data；
    # result_type 元字段剔除。
    r = A.map_one(
        _OutputSchema("tool_start", {"content": "调用", "plugin": "query_balance", "result_type": "answer"})
    )
    assert r.plugin == "query_balance"
    assert "plugin" not in r.data.get("data", {})
    assert "result_type" not in r.data.get("data", {})


def test_output_unwraps_nested_data():
    # 含嵌套 data dict 时以其为对外 data（对齐存量 format_event 的 data 解包）。
    r = A.map_one(_OutputSchema("planning_execution_process", {"content": "规划", "data": {"step": 1}}))
    assert r.data.get("data", {}) == {"step": 1}


def test_llm_reasoning_is_output_not_filtered():
    # 真实 agent-core 发 llm_reasoning（推理链）；存量兼容=透传为 OUTPUT，非过滤。
    r = A.map_one(_OutputSchema("llm_reasoning", {"content": "先想一步", "result_type": "answer"}))
    assert r.type == QueryChunk.TYPE_CHUNK
    assert r.event_type == "llm_reasoning"
    assert r.content == "先想一步"


def test_answer_result_type_answer_maps_completed():
    r = A.map_one(_OutputSchema("answer", {"output": "最终答案", "result_type": "answer"}))
    assert r.is_final_answer
    assert r.content == "最终答案"
    # 终态语义（§4.4）：ReAct 终答同样靠事件名识别
    assert r.is_answer and r.event_type == QueryChunk.EVENT_FINAL_ANSWER_CHUNK
    assert not r.is_completion


def test_answer_result_type_error_maps_failed():
    r = A.map_one(_OutputSchema("answer", {"output": "出错了", "result_type": "error"}))
    assert r.type == QueryChunk.TYPE_ERROR
    assert r.message == "出错了"


def test_interaction_output_model_maps_interrupted():
    # 主形态：InteractionOutput{id,value}（pydantic BaseModel），value 是交互内容（str）。
    r = A.map_one(_OutputSchema("__interaction__", _InteractionOutput("node1", "请输入验证码")))
    assert r.type == QueryChunk.TYPE_INTERRUPT
    assert r.content == "请输入验证码"


def test_interaction_output_model_dict_value():
    r = A.map_one(_OutputSchema("__interaction__", _InteractionOutput("node1", {"prompt": "确认？"})))
    assert r.type == QueryChunk.TYPE_INTERRUPT
    assert r.content == "确认？"


def test_interaction_tuple_payload_extracts_value():
    # user_latest_input 路径：payload=(node_id, value)（interaction.py:59）。
    r = A.map_one(_OutputSchema("__interaction__", ("node-1", {"prompt": "确认？"})))
    assert r.type == QueryChunk.TYPE_INTERRUPT
    assert r.content == "确认？"


def test_interaction_structured_projection_serialized_not_dropped():
    # FEAT-009 端侧工具投影 {client_tool,args,call_id} 无 content/message/prompt 文本键，
    # 必须完整序列化透传（否则 client 收不到工具请求）——不再丢成空串。
    proj = {"client_tool": "read_file", "args": {"path": "/a"}, "call_id": "c1"}
    r = A.map_one(_OutputSchema("__interaction__", _InteractionOutput("node1", proj)))
    assert r.type == QueryChunk.TYPE_INTERRUPT
    import json

    assert json.loads(r.content) == proj  # 投影完整可解析


def test_workflow_final_maps_completed_preserving_keyed_outputs():
    # 真实 payload = 端节点输出的键控 dict（workflow.py:547 get_outputs()），无 "output" 键；
    # §4.1「output=payload（整个 payload）」——完整保留，不得丢数据。
    r = A.map_one(_OutputSchema("workflow_final", {"answer_text": "工作流完成", "score": 9}))
    assert r.is_final_answer
    # 终态语义（§4.4）：终答块靠事件名识别，产出方漏带事件名这里先红
    assert r.is_answer and r.event_type == QueryChunk.EVENT_FINAL_ANSWER_CHUNK
    assert not r.is_completion
    assert "工作流完成" in r.content  # 数据未丢
    assert "answer_text" in r.content  # 键控结构保留


def test_untyped_frame_is_filtered():
    assert A.map_one(_OutputSchema(None, {"content": "x"})) is None


def test_custom_business_event_passes_through_as_output():
    # 存量业务事件类型（thought/planning_execution_process 等）透传为 OUTPUT（event_type=原生）。
    r = A.map_one(_OutputSchema("planning_execution_process", {"content": "规划中"}))
    assert r.type == QueryChunk.TYPE_CHUNK
    assert r.event_type == "planning_execution_process"
    assert r.content == "规划中"


def test_adapt_streams_results_and_filters_none():
    async def gen():
        yield _OutputSchema("llm_output", {"content": "a"})
        yield _OutputSchema(None, {})  # 过滤
        yield _OutputSchema("answer", {"output": "done", "result_type": "answer"})

    async def run():
        return [r async for r in OutputSchemaToChunk().adapt(gen())]

    kinds = [r.type for r in asyncio.run(run())]
    assert kinds == [QueryChunk.TYPE_CHUNK, QueryChunk.TYPE_CHUNK]  # None 帧被过滤
