# coding: utf-8

"""Slice 5 Tier1：MobileBankChannel 入向映射（parse_request/build_context）。

裸环境可跑（零框架依赖）。提取逻辑对齐存量 mobile_bank_channel（差分等价见
test_differential_vs_oracle）；此处验提取规则 + 去协议化到 ServeRequest。
"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel

CH = MobileBankChannel()


def test_parse_extracts_query_from_input_and_ids_from_path():
    """标识从**路径**取进上下文，不是从路径去选处理器。

    权威 `FEAT-022:64` MUST：路径与查询参数可作为会话、业务上下文或标识的来源；
    `FEAT-022:153` 限定它们只进上下文或元数据、**不得成为同实例多智能体的路由依据**。
    """
    p = CH.parse_request(
        {"input": {"query": "查余额"}, "stream": False},
        path_params={"conversation_id": "c1", "agent_id": "a1"},
    )
    assert p.query == "查余额"
    assert p.conversation_id == "c1"
    assert p.agent_id == "a1"
    assert p.stream is False


def test_parse_query_fallback_to_custom_data_inputs():
    """业务字段名不是写死的——写死之后换一个业务方就得改 runtime。

    权威 `FEAT-022:65` MUST：须允许用户定义业务字段名，并经扩展映射进标准输入；
    `FEAT-022:210` 补充用户映射规则可自行处理字段冲突与透传。
    """
    p = CH.parse_request(
        {"custom_data": {"inputs": {"query": "转账"}}},
        path_params={"conversation_id": "c1", "agent_id": "a1"},
    )
    assert p.query == "转账"


def test_parse_defaults_stream_true():
    p = CH.parse_request({"input": {"query": "x"}}, path_params={"conversation_id": "c1", "agent_id": "a1"})
    assert p.stream is True


def test_parse_conv_id_alias_and_body_fallback():
    p = CH.parse_request(
        {"input": {"query": "x"}, "conversation_id": "cb", "agent_id": "ab"},
        path_params={"conv_id": "cp"},
    )
    assert p.conversation_id == "cp"  # path conv_id 别名优先
    p2 = CH.parse_request({"input": {"query": "x"}, "conversation_id": "cb", "agent_id": "ab"}, path_params={})
    assert p2.conversation_id == "cb" and p2.agent_id == "ab"  # 回落 body


def test_parse_requires_conversation_and_agent():
    """必要标识缺一即拒，不往下送一次无从解释的执行。

    权威 `FEAT-022:160`：请求映射**必须产出足以执行标准 Agent 调用的输入**；缺少必要
    输入时应返回可诊断错误，而不是创建含糊或伪成功的执行结果。映射这一层放行了，
    后面每一层都只能拿着半份上下文往下猜。
    """
    with pytest.raises(ValueError):
        CH.parse_request({"input": {"query": "x"}}, path_params={"agent_id": "a1"})
    with pytest.raises(ValueError):
        CH.parse_request({"input": {"query": "x"}}, path_params={"conversation_id": "c1"})


def test_parse_trace_id_body_then_headers():
    """映射规则含**优先级**：body 先于 header，缺失才回落。

    权威 `FEAT-022:40` MUST：runtime 须提供用户可扩展的请求映射能力，由用户自行定义
    path、query、header、body 到标准调用上下文的映射规则。映射规则若不含优先级，
    两处同时给值时取哪一个就成了实现细节，跨版本会漂。

    另据 `FEAT-022:136`（场景表·外部字段冲突）：同一业务语义在多个请求来源出现不同值时，
    由用户自定义映射规则自行选择、合并、拒绝或透传，runtime **不提供统一优先级承诺**。
    本判据正是该场景：同一个标识同时出现在正文与请求头，取谁由映射规则说了算。
    """
    p = CH.parse_request(
        {"input": {"query": "x"}, "trace_id": "tb"},
        path_params={"conversation_id": "c1", "agent_id": "a1"},
        headers={"x-request-id": "th"},
    )
    assert p.trace_id == "tb"  # body 优先
    p2 = CH.parse_request(
        {"input": {"query": "x"}},
        path_params={"conversation_id": "c1", "agent_id": "a1"},
        headers={"x-request-id": "th"},
    )
    assert p2.trace_id == "th"  # 回落 headers


def test_build_context_deprotocolizes_to_execution_context():
    """解协议化的产物是执行上下文——标识落在其中，不参与选路。

    权威 `FEAT-022:39` MUST：自定义 REST path 须映射到当前 runtime hosted 的**同一个**
    Agent；path 或 body 里的 `agent_id` **不得**触发同实例多 Agent 路由。
    本判据断言 `agent_id` 只作为关联事实进 metadata。

    另据 `FEAT-022:209`：当前版本只允许一个自定义 path，该 path **不得引入多个 hosted Agent
    或同实例多 Agent 路由**。标识只作关联事实进上下文，正是这条禁令在解协议化环节的落点。
    """
    p = CH.parse_request(
        {"input": {"query": "查余额"}},
        path_params={"conversation_id": "c1", "agent_id": "a1"},
        headers={"x-user-id": "u1", "x-request-id": "t1"},
    )
    ctx = CH.build_context(p)
    # agent 不承载（入 metadata 作关联事实）；user→user_id
    assert ctx.last_user_query() == "查余额"
    assert ctx.conversation_id == "c1"
    assert ctx.user_id == "u1"
    assert ctx.metadata["trace_id"] == "t1"
    assert ctx.metadata["agent_id"] == "a1"
