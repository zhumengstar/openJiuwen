# coding: utf-8

"""执行环境送达的真框架用例（Feat-DFX-002b §4.2，判据 V01／V08／V11／V12）。

## 为什么必须是真框架

本文件的前身（`test_agentcore_session_envs.py`）用「真会话 + 桩运行入口」：它证明了处理器
把 `envs` 交给 `create_agent_session`，却**没有**证明框架真的按这些键执行——框架侧的
`Runner` 会用 `envs` 盖过同名进程环境变量、会从卡片取会话身份，两件事都在桩之外。
判据表把这四条定为「真框架用例」，验证物是 `Runner`（venv 已装 `openjiuwen`），裸环境自动跳过。

## 读回路径

被测入口是处理器的 `stream_query`；框架侧用**真 `Runner`** 调 `run_agent_streaming`，
被执行的「智能体」是一个鸭子类型对象（`resource_mgr.add_agent` 登记），它的 `stream()`
在框架会话上读回 `get_envs()`／`get_env()`——这是框架给组件的同一份视图，不是处理器内部值。

## 期望值来源

- 身份四键与两个部署层键：详设 §4.2.1「首轮送达」一行；`_execute_timeout` 的缺省 60 与
  `_comp_stream_call_timeout` 的缺省 -1 取自框架会话的缺省表（关掉开关时的读数 = 引入前行为）。
- 快照 JSON：详设 V12 的手算值（`conversationId`／`messages`／`userId`／`spaceId`／`tenantId`／
  `stream`／`metadata` 七项），键序与空白不作要求。
"""

from __future__ import annotations

import uuid
from typing import Any

import pytest

pytest.importorskip("openjiuwen")

from openjiuwen.core.runner import Runner  # noqa: E402
from openjiuwen.core.single_agent.schema.agent_card import AgentCard  # noqa: E402

from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402


def _agent_id() -> str:
    """每次用新标识：资源管理器是全局单例，同标识会串到别的判据。"""
    return f"real-runner-{uuid.uuid4().hex[:8]}"


class _Recorder:
    """鸭子类型智能体：在框架会话上读回执行环境，供判据比对。"""

    def __init__(self, card: AgentCard) -> None:
        self.card = card
        self.envs: dict[str, Any] | None = None
        self.user_id: Any = None
        self.session_card: Any = None

    async def stream(self, inputs: Any, session: Any = None):  # noqa: ARG002
        self.envs = dict(session.get_envs() or {})
        self.user_id = session.get_env("user_id")
        self.session_card = getattr(session, "_card", None)
        return
        yield  # pragma: no cover


def _conversation_id() -> str:
    """每次用新会话标识：框架的 in-memory checkpoint 是进程内全局的，同名会话会互相带状态。"""
    return f"conv-{uuid.uuid4().hex[:8]}"


def _request(**kwargs: Any) -> ServeRequest:
    payload = {
        "conversation_id": _conversation_id(),
        "user_id": "u1",
        "tenant_id": "t1",
        "space_id": "s1",
    }
    payload.update(kwargs)
    return ServeRequest.of_text("hi", **payload)


async def _run(handler: AgentCoreHandler, request: ServeRequest) -> list[Any]:
    return [chunk async for chunk in handler.stream_query(request)]


@pytest.mark.asyncio
async def test_v08_real_runner_task_object_gets_the_same_envs_and_its_own_card():
    """V08：配了工厂时，任务对象的会话同样读到身份四键，且**会话卡片就是任务对象的卡片**。

    资源管理器里**不登记**该标识：这条同时证明配了工厂的执行不再依赖登记对象。

    **能红的改法**：`_make_session` 取卡片仍走 `_agent_card()`（登记对象不存在 →
    卡片为空，会话的 `pre_run` 拿不到卡片）。
    """
    agent_id = _agent_id()
    card = AgentCard(id=agent_id, name="TaskObjectAgent", description="d")

    class _TaskAgent:
        def __init__(self) -> None:
            self.card = card
            self.recorder = _Recorder(card)

        async def stream(self, inputs: Any, session: Any = None):
            # **必须是异步生成器**（框架按 `async for ... in agent.stream(...)` 消费）；
            # 写成只 `async for` 不 `yield` 的协程时，框架拿到协程、只报一条
            # 「coroutine was never awaited」并把本轮降级成错误帧——执行环境一个都读不到。
            async for chunk in self.recorder.stream(inputs, session):
                yield chunk

    class _Factory:
        def __init__(self) -> None:
            self.created: list[_TaskAgent] = []

        def create(self) -> _TaskAgent:
            agent = _TaskAgent()
            self.created.append(agent)
            return agent

        @staticmethod
        def destroy(agent: Any) -> None:  # noqa: ARG002
            return None

    factory = _Factory()
    handler = AgentCoreHandler(agent_id, runner=Runner, agent_factory=factory)
    handler.set_request_context(True)
    request = _request()
    await _run(handler, request)

    assert factory.created, "配了工厂就该由工厂产出对象"
    task_agent = factory.created[0]
    envs = task_agent.recorder.envs or {}
    assert envs.get("user_id") == "u1"
    assert envs.get("conversation_id") == request.conversation_id
    assert task_agent.recorder.session_card is task_agent.card, (
        "会话卡片必须是任务对象的卡片（同一性）——登记对象不存在时更该如此"
    )
