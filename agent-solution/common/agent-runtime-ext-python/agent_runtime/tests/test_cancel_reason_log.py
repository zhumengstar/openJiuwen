# coding: utf-8

"""T06：取消原因——提取规则照上游，且只进日志。

详设 §4.2.3 第 637 行：原因只进日志（信息级一条，含会话标识与原因），不进审计记录、
不解析结构、不据此分支、不上 wire；提取照上游 `A2AAgentExecutor.cancelReason`——
数据本身是字符串取它；是映射且 `reason` 键的值不是空值（缺键或 `None` 都算空）
取其 `str()` 文本（空串原样）；其余一律空串；不截断。

此前实现只有 `str(self.data.get("reason", ""))`：载荷是裸字符串时直接
`AttributeError`（取消分支抛异常），且全仓没有任何这条日志。期望值取上游规则，
不由实现推出。
"""

from __future__ import annotations

import logging
from typing import Any, cast

from agent_runtime.domain.result import CANCEL_REASON_LOG, QueryChunk
from agent_runtime.tests.doubles import RecordingEventQueue

_LONG = "x" * 640


def _cancel(data):  # noqa: ANN001, ANN202
    return QueryChunk(type=QueryChunk.TYPE_CANCEL, data=data)


# ── 提取规则（五种输入形态，逐格）─────────────────────────────────────


def test_a_bare_string_payload_is_the_reason() -> None:
    """数据本身是字符串 → 取它（上游契约允许载荷是裸字符串）。"""
    assert _cancel("boom").cancel_reason == "boom"


def test_a_mapping_reason_value_is_stringified() -> None:
    assert _cancel({"reason": 42}).cancel_reason == "42"


def test_an_empty_string_reason_stays_empty() -> None:
    """空串原样（上游 `String.valueOf` 得到空串，与本侧空串同形）。"""
    assert _cancel({"reason": ""}).cancel_reason == ""


def test_a_none_reason_is_empty() -> None:
    """`reason` 为 `None` → 空串（上游判「非空值」才取）。"""
    assert _cancel({"reason": None}).cancel_reason == ""


def test_a_missing_reason_key_is_empty() -> None:
    assert _cancel({}).cancel_reason == ""


def test_a_payload_that_is_neither_string_nor_mapping_is_empty_and_does_not_raise() -> None:
    """其余类型一律空串、不抛——取消分支里抛异常正是详设点名的反面。"""
    assert _cancel(None).cancel_reason == ""
    assert _cancel(["reason"]).cancel_reason == ""


def test_the_reason_is_not_truncated() -> None:
    """不截断（上游无截断；日志卫生不是契约）。"""
    assert _cancel({"reason": _LONG}).cancel_reason == _LONG


def test_a_non_cancel_frame_has_no_reason() -> None:
    assert QueryChunk.of_final_answer("A").cancel_reason == ""


# ── 三个拦截点各记一条信息级日志（含会话标识与本帧原因）────────────────


def _reason_lines(caplog) -> list[str]:  # noqa: ANN001
    return [
        record.getMessage()
        for record in caplog.records
        if record.levelno == logging.INFO and CANCEL_REASON_LOG.split("：", 1)[0] in record.getMessage()
    ]


class _Context:
    task_id = "task-1"
    context_id = "conv-1"
    current_task = None
    message = None


class _Orchestrator:
    def __init__(self, chunks) -> None:  # noqa: ANN001
        self._chunks = list(chunks)

    async def stream_query(self, _ctx, **_kwargs):  # noqa: ANN001, ANN003, ANN202
        for chunk in self._chunks:
            yield chunk

    async def cancel_active(self, _conversation_id, *, reason=None):  # noqa: ANN001, ANN201
        return 1

    async def mark_cancelled(self, _conversation_id):  # noqa: ANN001, ANN201
        return None


def test_the_a2a_executor_logs_one_line_with_the_conversation_and_the_reason(caplog) -> None:
    """A2A 执行器拦截取消帧时记一条 INFO：会话标识＋原因，一次一条。"""
    import asyncio

    from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor

    caplog.set_level(logging.INFO, logger="agent_runtime")
    asyncio.run(
        A2AAgentExecutor(_Orchestrator([QueryChunk.of_cancel(_LONG)])).execute(
            cast(Any, _Context()), cast(Any, RecordingEventQueue())
        )
    )

    lines = _reason_lines(caplog)
    assert len(lines) == 1, f"应当恰记一条取消原因日志，实得 {lines}"
    line = lines[0]
    assert "conv-1" in line, f"日志里没有会话标识：{line}"
    assert _LONG in line, f"日志里的原因被截断或缺失：{line[:120]}..."
    assert line.count(_LONG) == 1


def test_the_rest_streaming_path_logs_one_line(caplog) -> None:
    """REST 流式路径同一措辞、同样一条。"""
    from agent_runtime.tests.test_rest_cancel_frame_dispatch import (
        _app,
        _FixedStream,
        _post,
        _RecordingOrchestrator,
    )

    caplog.set_level(logging.INFO, logger="agent_runtime")
    handler = _FixedStream([QueryChunk.of_cancel("流式原因")])
    response = _post(_app(handler, _RecordingOrchestrator(handler)), stream=True)
    assert response.status_code == 200, response.text

    lines = _reason_lines(caplog)
    assert len(lines) == 1, f"应当恰记一条，实得 {lines}"
    assert "conv-1" in lines[0] and "流式原因" in lines[0], lines[0]


def test_the_rest_blocking_path_logs_one_line(caplog) -> None:
    """REST 阻塞路径同上。"""
    from agent_runtime.tests.test_rest_cancel_frame_dispatch import (
        _app,
        _FixedStream,
        _post,
        _RecordingOrchestrator,
    )

    caplog.set_level(logging.INFO, logger="agent_runtime")
    handler = _FixedStream([QueryChunk.of_cancel("阻塞原因")])
    response = _post(_app(handler, _RecordingOrchestrator(handler)), stream=False)
    assert response.status_code == 200, response.text

    lines = _reason_lines(caplog)
    assert len(lines) == 1, f"应当恰记一条，实得 {lines}"
    assert "conv-1" in lines[0] and "阻塞原因" in lines[0], lines[0]


# ── 负断言：原因不上 wire、不进审计记录 ───────────────────────────────


def test_the_reason_never_reaches_the_wire() -> None:
    """取消原因不上 wire：REST 响应体里不出现原因串（取消帧本身不投影）。"""
    from agent_runtime.tests.test_rest_cancel_frame_dispatch import (
        _app,
        _FixedStream,
        _post,
        _RecordingOrchestrator,
    )

    handler = _FixedStream([QueryChunk.of_cancel(_LONG)])
    response = _post(_app(handler, _RecordingOrchestrator(handler)), stream=True)

    assert _LONG not in response.text, "取消原因被投影到了 wire 上"
    assert "reason" not in response.text, f"响应里出现了原因字段：{response.text[:200]}"


def test_the_audit_record_has_no_reason_field() -> None:
    """审计记录没有原因字段（与上游一致；本侧取「只日志」）。"""
    from dataclasses import fields

    from agent_runtime.ports.guardrail import RuntimeGuardrailAuditRecord

    names = {f.name for f in fields(RuntimeGuardrailAuditRecord)}
    assert "reason" not in names and "cancel_reason" not in names, names
