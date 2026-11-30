# coding: utf-8

"""FEAT-004 远端工具:RemoteToolInvoker（裸,fake coordinator）+ build_remote_tool（venv,真工具）。"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.adapters.outbound.remote.remote_tool import RemoteToolInvoker, build_remote_tool
from agent_runtime.domain.result import QueryChunk


class _FakeCoord:
    def __init__(self, results):
        self._results = results
        self.called = None

    async def call(self, agent_id, query, *, context_id="", cancel_signal=None, **_rail_kw):
        self.called = (agent_id, query, context_id)
        for r in self._results:
            yield r


def _run(coro):
    return asyncio.run(coro)


def test_invoke_completed_returns_output():
    coord = _FakeCoord([QueryChunk.of_final_answer("余额是 6312.58")])
    invoker = RemoteToolInvoker("planner", coord)
    out = _run(invoker.invoke("查余额", context_id="c1"))
    assert out == "余额是 6312.58"
    assert coord.called == ("planner", "查余额", "c1")


def test_invoke_failed_returns_outcome_not_raise():
    # 异常 outcome 作工具结果回灌,不 raise（FEAT-004/009）
    coord = _FakeCoord([QueryChunk.of_error("远端 500")])
    out = _run(RemoteToolInvoker("planner", coord).invoke("q"))
    assert out.startswith("[远端调用失败]")
    assert "远端 500" in out


def test_invoke_output_frames_ignored_until_completed():
    coord = _FakeCoord(
        [
            QueryChunk.of_event("thought", content="想"),
            QueryChunk.of_final_answer("终答"),
        ]
    )
    assert _run(RemoteToolInvoker("planner", coord).invoke("q")) == "终答"


def test_build_remote_tool_produces_agentcore_tool():
    pytest.importorskip("openjiuwen")
    tool_desc = {"name": "planner__plan", "description": "远端规划", "remote_agent_id": "planner"}
    lf = build_remote_tool(tool_desc, _FakeCoord([QueryChunk.of_final_answer("ok")]))
    # 是 agent-core LocalFunction,card 名/描述正确
    assert lf.card.name == "planner__plan"
    assert lf.card.description == "远端规划"
