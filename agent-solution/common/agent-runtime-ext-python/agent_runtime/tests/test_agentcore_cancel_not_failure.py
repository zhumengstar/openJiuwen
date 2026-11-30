# coding: utf-8

"""本地框架适配件：执行被取消时**不翻译成失败**（待修清单 N5）。

`ReActAgentHandler._stream_query` 把框架异常翻译成错误帧（失败终态），翻译那一支写的是
`except Exception`；`asyncio.CancelledError` 继承 `BaseException`，不进这一支，原样上抛——
取消是协作式停止，不是故障。上游 `JiuwenCoreAgentHandler.streamQuery` 同样把
`CancellationException` 单列、只 `onComplete()`，不发错误事件。

此前这条约定只写在注释里（「谁把这里改成 except BaseException，取消就会被误翻译成失败终态」），
没有判据钉住。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("openjiuwen")

from openjiuwen.core.session.stream.base import OutputSchema  # noqa: E402

from agent_runtime.adapters.outbound.agentcore.handler import ReActAgentHandler  # noqa: E402
from agent_runtime.domain.context import ServeRequest  # noqa: E402
from agent_runtime.domain.result import QueryChunk  # noqa: E402


class _CancelledMidStream:
    """执行后端替身：产一帧后，框架的流以取消结束。"""

    resource_mgr = None

    @staticmethod
    def run_agent_streaming(agent_id, inputs, *, session=None, envs=None):  # noqa: ANN001, ANN201
        async def _gen():
            yield OutputSchema(type="answer", index=0, payload={"output": "前半", "result_type": "answer"})
            raise asyncio.CancelledError()

        return _gen()

    @staticmethod
    async def start() -> None:
        return None


def test_a_cancelled_framework_stream_is_not_turned_into_an_error_chunk() -> None:
    handler = ReActAgentHandler("agent-cancel", _CancelledMidStream())
    seen: list[QueryChunk] = []

    async def _drain() -> None:
        async for chunk in handler.stream_query(ServeRequest.of_text("x", conversation_id="c-cancel")):
            seen.append(chunk)

    with pytest.raises(asyncio.CancelledError):
        asyncio.run(_drain())
    assert seen, "取消之前的那一帧应已交出——替身没按预期产帧，判据落空"
    assert [c for c in seen if c.type == QueryChunk.TYPE_ERROR] == [], f"取消被翻译成了失败：{seen}"
