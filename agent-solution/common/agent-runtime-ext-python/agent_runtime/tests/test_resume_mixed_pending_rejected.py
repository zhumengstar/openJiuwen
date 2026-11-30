"""同轮混有端侧工具结果与权限确认终局时续接被拒（§4.6.4；用例 T89）。

**判什么**：本等待点上端侧工具项（`pending_calls`）与护栏权限确认项（`permission_pending`）
同时待决即拒，不合并放行——两类的回灌值都走 `keyed_results`，合并放行会把一类当成另一类。

**期望值来源**：详设 §4.6.4 与上游拒收文案常量（`MIXED_PENDING_KINDS`），不取自被测实现
的输出。判据打在真入口上：处理器的公开入口 `stream_query`（续接请求 → 通用/推理型续接载荷
构造 → 执行后端），用记录型执行后端看交给框架的载荷；拒收时守卫抛出的错误经处理器的失败
翻译成错误帧（`PendingItemsMalformed` 是 `ValueError`，原文上 wire），执行后端一次都不被调用。
"""

from __future__ import annotations

import asyncio
from typing import Any

from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.interrupt_anchor import MIXED_PENDING_KINDS
from agent_runtime.domain.result import QueryChunk


class _RecordingRunner:
    """执行后端替身：记下交给框架的载荷，产一帧终答（真实 `OutputSchema` 形态）。"""

    def __init__(self) -> None:
        self.calls: list[Any] = []

    def run_agent_streaming(self, agent_id: str, inputs: Any, **_kwargs: Any) -> Any:
        from openjiuwen.core.session.stream.base import OutputSchema

        self.calls.append(inputs)

        async def _gen() -> Any:
            yield OutputSchema(
                type="answer", index=0, payload={"output": "续答", "result_type": "answer"}
            )

        return _gen()

    def run_workflow_streaming(self, workflow_id: str, inputs: Any, **kwargs: Any) -> Any:
        return self.run_agent_streaming(workflow_id, inputs, **kwargs)

    async def start(self) -> None:
        return None


def _resume(**resume_fields: Any) -> tuple[_RecordingRunner, list[QueryChunk]]:
    """以续接请求走处理器的公开入口；返回（执行后端替身，处理器产出的帧）。

    `resume_fields` 照编排层的写法投影进续接块（`ServeRequest.for_resume`）：端侧工具的
    待决集合与定向结果、待决的护栏权限确认、受理件给出的确认终局（§4.6.5）。
    """
    runner = _RecordingRunner()
    handler = AgentCoreHandler("agent-t89", runner)
    request = ServeRequest(conversation_id="c1").for_resume(user_supplement="", **resume_fields)

    async def _drain() -> list[QueryChunk]:
        return [chunk async for chunk in handler.stream_query(request)]

    return runner, asyncio.run(_drain())


def _assert_rejected(runner: _RecordingRunner, chunks: list[QueryChunk]) -> None:
    errors = [c for c in chunks if c.type == QueryChunk.TYPE_ERROR]
    assert [c.message for c in errors] == [MIXED_PENDING_KINDS], (
        f"混杂续接没有以拒收文案失败：{[(c.type, c.message) for c in chunks]}"
    )
    assert runner.calls == [], f"拒收的续接仍交给了框架：{runner.calls}"


def test_t89_client_tool_result_plus_permission_confirmation_is_rejected() -> None:
    """同一等待点：端侧工具 `call-1` 交回结果，同时权限确认 `call-2` 给出终局 → 拒收。

    入参按真入口的形态给：端侧工具结果只走 `keyed_results`、且恰好对上待决集合；确认终局
    只走续接块的 `confirmations`。若把 `call-2` 的确认也塞进 `keyed_results`，处理器会先以
    「端侧工具结果与待决调用对不上」拒掉，到不了本判据要判的守卫。
    """
    runner, chunks = _resume(
        keyed_results={"call-1": {"content": "done"}},
        pending_calls={"call-1": "some_tool"},
        permission_pending={"call-2": "permission_confirm"},
        confirmations={"call-2": {"approved": True}},
    )
    _assert_rejected(runner, chunks)


def test_t89_either_kind_alone_still_resumes() -> None:
    """对照：只有一条渠道时照常放行，守卫不得把正常续接挡掉。"""
    runner, chunks = _resume(
        keyed_results={"call-1": {"content": "done"}},
        pending_calls={"call-1": "some_tool"},
    )
    assert [c.type for c in chunks if c.type == QueryChunk.TYPE_ERROR] == [], chunks
    assert len(runner.calls) == 1, runner.calls
    payload = runner.calls[0]
    assert "query" in payload
    assert payload["conversation_id"] == "c1"

    runner, chunks = _resume(
        permission_pending={"call-2": "permission_confirm"},
        confirmations={"call-2": {"approved": True}},
    )
    assert [c.type for c in chunks if c.type == QueryChunk.TYPE_ERROR] == [], chunks
    assert len(runner.calls) == 1, runner.calls
    assert "query" in runner.calls[0]


def test_t89_keyed_results_plus_confirmations_is_rejected() -> None:
    """详设原话的另一半：`keyed_results` 与 `confirmations` 同时非空即非法。"""
    runner, chunks = _resume(
        keyed_results={"call-9": {"content": "done"}},
        confirmations={"call-2": {"approved": True}},
    )
    _assert_rejected(runner, chunks)


def test_t89_confirmation_is_handed_over_as_targeted_input_not_as_free_text() -> None:
    """确认终局必须按调用标识定向交给框架（§4.6.5）。

    判据打在真入口（处理器 `stream_query` → 续接载荷构造 → 执行后端）上：`query` 是带该调用
    标识的定向恢复输入，而不是续接文本——降级成文本时框架看不到任何调用的终局，实测首轮与
    续接轮都停在「要求确认」，工具一次都不执行（复现件 probe-f51-confirm-resume.py）。
    """
    # 真实形态：A2A 确认应答不带 keyed_results（那是端侧工具/远端批次的回灌面），
    # 终局只来自续接块的 confirmations。
    runner, _chunks = _resume(
        permission_pending={"call-guard-1": "permission_confirm"},
        confirmations={"call-guard-1": {"approved": True}},
    )
    assert len(runner.calls) == 1, runner.calls
    query = runner.calls[0]["query"]
    assert not isinstance(query, str), query
    assert "call-guard-1" in getattr(query, "user_inputs", {}) or "call-guard-1" in str(query)
