# coding: utf-8
"""终态的线上事实先裁剪再序列化，照 Java A2aJsonRpcResponseSerializer.terminalFacts。"""
from __future__ import annotations

import pytest
from a2a.types.a2a_pb2 import (
    TASK_STATE_COMPLETED,
    Task,
)
from google.protobuf.json_format import SerializeToJsonError

from agent_runtime.adapters.bus_wire import (
    query_result,
    streaming_event,
    terminal_facts,
)

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend():
    return "asyncio"


@pytest.mark.parametrize("serialize", [query_result, streaming_event])
def test_nonterminal_fact_frames_still_validate_the_included_business_data(serialize):
    """查询和完整状态帧仍包含业务数据，不能通过全局放宽 NaN 规则修终态。"""
    task = Task(id="t-1", context_id="c-1")
    task.metadata.fields["score"].number_value = float("nan")
    with pytest.raises(SerializeToJsonError, match="NaN"):
        serialize("r-1", task)


def test_terminal_facts_still_validate_the_included_status_timestamp():
    """只排除业务字段；被包含的 status.timestamp 超出协议时间范围仍拒绝。"""
    task = Task(id="t-1", context_id="c-1")
    task.status.state = TASK_STATE_COMPLETED
    task.status.timestamp.seconds = 253402300800
    with pytest.raises(SerializeToJsonError, match="Timestamp"):
        terminal_facts("r-1", task)
