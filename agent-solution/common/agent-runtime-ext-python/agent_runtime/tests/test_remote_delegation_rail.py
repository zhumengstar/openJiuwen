# coding: utf-8

"""委派载荷的编解码与翻译件识别（FEAT-004 §4.2；清单 B16）。

本文件只判两件与执行框架无关的事：委派载荷的形态，以及翻译件能不能把委派从
用户交互中断里分出来。**委派中断轨本身在真实框架上判**，见
`test_remote_delegation_rail_real_framework.py`。

**此前这里有三条用替身会话判占位工具的判据**：替身的 `interact` 直接返回回灌值，
于是「在工具函数里挂起」这个形态在判据里恒成立——而在真实框架里，工具函数内抛出的
中断被框架转成一条工具报错交回模型，委派一次都发不出去（框架 0.1.17.post1 实测）。
替身比真实框架宽松，测出来的就是假绿，故连同被测的占位体一起删去。
"""
from __future__ import annotations

from agent_runtime.adapters.outbound.remote.delegation_rail import (
    DELEGATION_MARKER,
    build_delegation_payload,
    is_delegation_interrupt,
    parse_delegation,
)
from agent_runtime.domain.remote.delegation import RemoteDelegation


def test_payload_carries_the_four_identity_fields():
    """委派中断携 toolCallId / agentId / toolName / arguments（§4.2）。"""
    payload = build_delegation_payload(
        agent_id="billing", tool_name="billing", arguments={"query": "查余额"},
        node_id="react_1", tool_call_id="call-1",
    )
    inner = payload[DELEGATION_MARKER]
    assert inner["toolCallId"] == "call-1"
    assert inner["agentId"] == "billing"
    assert inner["toolName"] == "billing"
    assert inner["arguments"] == {"query": "查余额"}
    assert inner["nodeId"] == "react_1", "回灌定位键必须随委派一起过河"


def test_a_blank_tool_call_id_is_written_as_is_not_invented():
    """工具调用标识为空时原样写空，**不代为生成**——空白标识由编排层整批拒绝。

    期望来源：Java 核心 `RemoteInvocationBatchMapper.parse` 对空白 `toolCallId` 抛
    `CORE_INTERRUPT_CORRELATION_MISSING`，不存在「缺了就补一个」的路径。

    怎样会失败：载荷构造件另造 `call-<随机串>`——编排层看到的是一个像样的标识，照常委派；
    回灌按这个造出来的标识交回，框架续接时按空标识找回灌值，永远找不到，于是每次续接
    都再委派一次（修前实测远端收到 969 次调用，终于递归深度超限）。
    """
    payload = build_delegation_payload(
        agent_id="x", tool_name="x", arguments={}, node_id="", tool_call_id=""
    )
    assert payload[DELEGATION_MARKER]["toolCallId"] == ""
    assert payload[DELEGATION_MARKER]["nodeId"] == ""
    omitted = build_delegation_payload(agent_id="x", tool_name="x", arguments={}, node_id="n")
    assert omitted[DELEGATION_MARKER]["toolCallId"] == "", "缺省同样不代为生成"


def test_delegation_interrupt_is_distinguishable_from_user_interrupt():
    """委派中断必须与**纯用户交互中断**可区分——否则会把委派投影给用户看（§4.2/FEAT-008 边界）。"""
    delegation = build_delegation_payload(agent_id="a", tool_name="a", arguments={}, node_id="n")
    assert is_delegation_interrupt(delegation) is True
    assert is_delegation_interrupt({"prompt": "请补充手机号"}) is False
    assert is_delegation_interrupt("请补充手机号") is False
    assert is_delegation_interrupt(None) is False


def test_parse_roundtrips_into_domain_object():
    """投影 → 领域对象往返无损（runtime 编排层据此驱动批次）。"""
    payload = build_delegation_payload(
        agent_id="billing", tool_name="billing", arguments={"query": "q"},
        node_id="react_1", tool_call_id="call-1",
    )
    delegation = parse_delegation(payload)
    assert isinstance(delegation, RemoteDelegation)
    assert (delegation.tool_call_id, delegation.agent_id, delegation.node_id) == (
        "call-1", "billing", "react_1",
    )
    assert delegation.query == "q"


def test_parse_returns_none_for_non_delegation():
    """非委派载荷解析为 None——调用方据此走用户交互中断路径，不误判。"""
    assert parse_delegation({"prompt": "x"}) is None
    assert parse_delegation(None) is None


# ------------------------------------ 委派在 stream_adapter 处被识别、不投影给用户

def test_stream_adapter_marks_delegation_and_does_not_project_it():
    """委派中断不作用户可读文本投影——否则用户会看到一坨内部载荷（撞 FEAT-008 边界）。"""
    from agent_runtime.adapters.outbound.agentcore.stream_adapter import OutputSchemaToChunk

    class _Schema:
        type = "__interaction__"  # agent-core INTERACTION 常量

        # **类名用 PascalCase、再用小写属性名绑定它**：被模拟的形状是
        # `schema.payload` 这个属性名，属性名不能改；而类名小写被判 G.NAM.01，
        # 且本地抑制标记上游不认。两者靠一次绑定同时满足。
        class _Payload:
            id = "react_1"
            value = build_delegation_payload(
                agent_id="billing", tool_name="billing",
                arguments={"query": "查余额"}, node_id="react_1", tool_call_id="call-1",
            )

        payload = _Payload

    chunk = OutputSchemaToChunk().map_one(_Schema())
    assert chunk.type == chunk.TYPE_INTERRUPT, "委派载荷走 interrupt，不为它另立类型"
    assert chunk.delegation is not None, "编排层要能据此把委派拦下"
    assert chunk.delegation.tool_call_id == "call-1"
    assert chunk.content == "", "委派不得作为用户可读内容上线"


def test_stream_adapter_keeps_plain_user_interrupt_projected():
    """纯用户交互中断照常投影——分流不得误伤 FEAT-008 主路径。"""
    from agent_runtime.adapters.outbound.agentcore.stream_adapter import OutputSchemaToChunk

    class _Schema:
        type = "__interaction__"  # agent-core INTERACTION 常量

        # 同上：类名 PascalCase，属性名保持 `payload`。
        class _Payload:
            id = "node_1"
            value = {"prompt": "请补充手机号"}

        payload = _Payload

    chunk = OutputSchemaToChunk().map_one(_Schema())
    assert chunk.delegation is None
    assert "请补充手机号" in chunk.content


def _framework_interaction(metadata: dict, *, message: str = "", call_id: str = "call-1"):
    """用框架自己的类型拼出中断轨产出的交互帧：`InteractionOutput` 包 `ToolCallInterruptRequest`。

    形态取自框架 `single_agent/interrupt/handler.py` 的 `build_interrupt_result`：
    中断轨抛出的请求经 `ToolCallInterruptRequest.from_tool_call` 包上工具调用信息，
    再以 `OutputSchema(type=__interaction__, payload=InteractionOutput(id=调用标识, value=请求))` 上流。
    """
    from openjiuwen.core.foundation.llm.schema.tool_call import ToolCall
    from openjiuwen.core.session.interaction.interaction import InteractionOutput
    from openjiuwen.core.session.stream.base import OutputSchema
    from openjiuwen.core.single_agent.interrupt.response import (
        InterruptRequest,
        ToolCallInterruptRequest,
    )

    tool_call = ToolCall(id=call_id, type="function", name="billing", arguments="{}")
    request = ToolCallInterruptRequest.from_tool_call(
        InterruptRequest(message=message, metadata=metadata), tool_call
    )
    return OutputSchema(
        type="__interaction__", index=0, payload=InteractionOutput(id=call_id, value=request)
    )


def test_stream_adapter_finds_the_marker_in_the_framework_interrupt_request_metadata():
    """委派标记放在框架中断请求的元数据里时，翻译件照样认出委派、且不投影。

    这是委派中断轨真正产出的形态（轨在执行工具前返回中断，框架把请求包成
    `ToolCallInterruptRequest`）。**只认顶层字典时这一条红**：探针实测该组
    `delegation=None`，委派被当作用户交互中断投影给了客户端。
    """
    from agent_runtime.adapters.outbound.agentcore.stream_adapter import OutputSchemaToChunk

    payload = build_delegation_payload(
        agent_id="billing", tool_name="billing", arguments={"query": "查余额"},
        node_id="call-1", tool_call_id="call-1",
    )
    schema = _framework_interaction(
        {"agentName": "billing", "_interrupt_kind": "a2a_delegate", **payload}, message="查余额"
    )

    chunk = OutputSchemaToChunk().map_one(schema)

    assert chunk.type == chunk.TYPE_INTERRUPT
    assert chunk.delegation is not None, "委派标记在元数据里，翻译件没认出来"
    assert (chunk.delegation.tool_call_id, chunk.delegation.agent_id, chunk.delegation.query) == (
        "call-1", "billing", "查余额",
    )
    assert chunk.content == "", "委派不得作为用户可读内容上线"
    assert chunk.interaction_id == "call-1", "续跑锚点取框架的中断标识（即工具调用标识）"


def test_stream_adapter_keeps_a_framework_interrupt_without_marker_projected():
    """同一形态、元数据里没有委派标记（例如确认类中断）——照常投影，不误判为委派。"""
    from agent_runtime.adapters.outbound.agentcore.stream_adapter import OutputSchemaToChunk

    schema = _framework_interaction({"call_id": "call-1"}, message="请确认是否继续")

    chunk = OutputSchemaToChunk().map_one(schema)

    assert chunk.delegation is None
    assert "请确认是否继续" in chunk.content
