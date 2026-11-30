# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""FEAT-008/002 agentcore handler.resume 真实现（venv + 真实 agent-core openjiuwen）。

用真实 InteractiveInput/AgentCard/ReActAgent/create_agent_session/OutputSchema + recording
runner 验续接装配。**两条入口的载荷类型不同，不是同一类型的两种取值**（EDPA-009-ROOTCAUSE-B
现场复现坐实）：

- **通用/推理型（ReAct/DeepAgent）**：与首轮同构的 dict（`{"query":..., "conversation_id":...}`）。
  真实 `ReActAgent.invoke()` 的入口类型闸（react_agent.py:1633-1635）只收 dict/str——
  送 `InteractiveInput` 进去无论内部是 raw_inputs 还是 user_inputs 形态都 100% 被拒
  （`ValueError: Input must be dict with 'query' or str`，现场错误原文）。
- **工作流**：真实 `InteractiveInput`（raw / user_inputs[id]）——`persistence.
  WorkflowStorage._process_interactive_inputs` 的原生契约，已用 3 条真实框架端到端验证。

裸/无 agent-core 环境自动跳。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("openjiuwen")

from openjiuwen.core.session.interaction.interactive_input import InteractiveInput  # noqa: E402
from openjiuwen.core.session.stream.base import OutputSchema  # noqa: E402

from agent_runtime.adapters.outbound.agentcore.handler import (  # noqa: E402
    ReActAgentHandler,
    WorkflowAgentHandler,
)
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.tests.doubles import ScriptedRunner


def _answer(text):
    return OutputSchema(type="answer", index=0, payload={"output": text, "result_type": "answer"})


def _collect(agen):
    async def run():
        return [r async for r in agen]

    return asyncio.run(run())


def _ctx(session="conv-1"):
    return ServeRequest.of_text("", conversation_id=session)


def test_resume_builds_plain_dict_and_session_for_general_entry():
    """续接时框架侧的载荷与会话对象被如实构造，不是拿 runtime 字段凑近似物。

    权威 `FEAT-002:89`：adapter 可以保留框架内部的 session、conversation、workflow node、
    远端请求标识等字段，但这些字段**必须稳定映射**到 runtime 的对应语义。

    **通用/推理型入口的续接载荷是 dict，不是 InteractiveInput**——见
    `test_resume_interactive_input_crashes_real_react_invoke_type_gate` 对真实框架的
    直接复现；此处锁住修复后的形态：与首轮同构的 `{"query":..., "conversation_id":...}`。
    """
    runner = ScriptedRunner([_answer("续答")])
    handler = ReActAgentHandler("agent-x", runner)
    results = _collect(handler.stream_query(_ctx().for_resume(user_supplement="验证码8888")))
    call = runner.calls[0]
    assert call["agent_id"] == "agent-x"
    assert call["inputs"] == {"query": "验证码8888", "conversation_id": "conv-1"}
    assert call["session"] is not None  # 真实 AgentSession 已建（绕开 inputs.get 崩溃）
    assert any(r.is_final_answer for r in results)


def test_resume_id_bound_ignores_recovery_point_id_at_general_entry():
    """通用/推理型入口没有「id 绑定路径」——`recovery_point_id` 是工作流节点续接的概念
    （`persistence.WorkflowStorage._process_interactive_inputs` 按 node_id 分发），
    对 ReAct/DeepAgent 这条入口没有落点：框架自己在会话上的中断状态里识别续接，
    客户端传来的 id 不参与构造，只有补充文本进 query。
    """
    runner = ScriptedRunner([_answer("ok")])
    handler = ReActAgentHandler("agent-x", runner)
    _collect(handler.stream_query(_ctx().for_resume(user_supplement="王五", recovery_point_id="node-3")))
    inputs = runner.calls[0]["inputs"]
    assert inputs == {"query": "王五", "conversation_id": "conv-1"}  # recovery_point_id 未参与


def test_resume_completed_output_flows_through_adapter():
    runner = ScriptedRunner([_answer("最终续答")])
    handler = ReActAgentHandler("agent-x", runner)
    results = _collect(handler.stream_query(_ctx().for_resume(user_supplement="x")))
    completed = [r for r in results if r.is_final_answer]
    assert completed and completed[-1].content == "最终续答"


def test_workflow_agent_handler_alias_without_registration_uses_general_entry():
    """`WorkflowAgentHandler` 只是旧名别名，不是独立类型（见 `AgentCoreHandler` 类文档）——
    是否走工作流入口，由框架的资源登记决定，不由构造时用了哪个别名决定。这里的 runner
    没有 `resource_mgr`，`_is_workflow()` 探测不出登记，故即便经 `WorkflowAgentHandler`
    构造，仍应落在通用入口的 dict 载荷（`test_workflow_resume_keeps_raw_inputs_shape`
    用 `_WorkflowRegisteredRunner` 覆盖真正登记为工作流的对照场景）。
    """
    runner = ScriptedRunner([_answer("wf")])
    handler = WorkflowAgentHandler("wf-x", runner)
    _collect(handler.stream_query(_ctx().for_resume(user_supplement="补充")))
    assert runner.calls[0]["agent_id"] == "wf-x"
    assert runner.calls[0]["inputs"] == {"query": "补充", "conversation_id": "conv-1"}


class _ResourceMgr:
    """探测入口：`has_workflow` 恒真，模拟框架已把该标识登记为工作流。"""

    @staticmethod
    def has_workflow(agent_id):
        return True


class _WorkflowRegisteredRunner(ScriptedRunner):
    """比 `ScriptedRunner` 多一层资源登记，才能让 `_is_workflow()` 真正探到工作流。

    `ScriptedRunner` 没有 `resource_mgr`，`_is_workflow()` 因此恒返回 False——
    `test_workflow_resume_uses_workflow_streaming` 名字虽提工作流，实际走的仍是
    通用入口的构造分支。本类补上登记，用来单独锁住 `is_workflow=True` 时
    `_build_interactive_input` 必须仍产出 `raw_inputs` 形态（工作流侧
    `persistence.WorkflowStorage._process_interactive_inputs` 依赖这个形态，
    见 handler.py `_build_interactive_input` 文档字符串）——防止将来误把
    通用/推理型那档「占位 key 进 user_inputs」的修复连带套到工作流分支。
    """

    def __init__(self, schemas):
        super().__init__(schemas)
        self.resource_mgr = _ResourceMgr()


def test_workflow_resume_keeps_raw_inputs_shape():
    runner = _WorkflowRegisteredRunner([_answer("wf")])
    handler = WorkflowAgentHandler("wf-x", runner)
    _collect(handler.stream_query(_ctx().for_resume(user_supplement="补充")))
    inputs = runner.calls[0]["inputs"]
    assert isinstance(inputs, InteractiveInput)
    assert inputs.raw_inputs == "补充"  # 工作流侧的正确形态，不走 user_inputs 占位 key
    assert inputs.user_inputs == {}
