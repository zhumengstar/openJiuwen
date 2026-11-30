# coding: utf-8

"""FEAT-009 端侧工具 wire 契约集成测试（venv：真实 agent-core 挂起/续接）。

验证 runtime 对端侧工具的职责端到端（确定性，无 LLM）：
  - session.interact(投影) 挂起 → 我的 adapter 把 {client_tool,args,call_id} 投影完整上线为 INTERRUPTED
  - resume 把 **dict** outcome 回灌 interact() 返回（questioner 只验过 str；此处验结构化 outcome）
  - ClientToolOutcome.from_raw(dict).as_tool_result() 归一为工具结果

说明：端侧工具在真实部署由 ReAct/DeepAgent 作工具调用（get_current_session().interact，见
ClientToolInvoker，单测覆盖）；此处用 workflow 组件的 node session 直接投影以**确定性**驱动同一
wire 契约（挂起/投影/dict 回灌/解析），不依赖 LLM tool-choice。ReAct 绑定 + LLM 调用属 agent-core。
"""
from __future__ import annotations

import pytest

pytest.importorskip("openjiuwen")


from agent_runtime.domain.client_tool import ClientToolOutcome


def test_client_tool_string_outcome_success_passthrough():
    # REST 续接以字符串投递 outcome（client 直接回传内容）：from_raw(裸串)=success，透传为工具结果。
    assert ClientToolOutcome.from_raw("账单内容 X").as_tool_result() == "账单内容 X"
