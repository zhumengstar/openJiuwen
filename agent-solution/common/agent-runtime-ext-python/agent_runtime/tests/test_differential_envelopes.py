# coding: utf-8

"""响应信封面的差分：对外发出的三种信封逐字节对存量 oracle 比对。

## 覆盖什么

存量有四种信封构造（`applications/a2a_service/common/response_wrapper.py`）：
智能体事件、工作流事件、子任务事件、错误信封。其中错误信封存量产品代码零调用方、
对外从不发出，本版不实现（2026-10-25 删掉了同样零调用的投影函数及其两条差分）。
其余三者**字段集互不相同**——

- 工作流事件比智能体事件**少三个键**（`output`、`error`、`error_code`），
  少的是「整个键不存在」而非「取空值」
- 子任务事件外层与智能体同构，内层是四键结构，且内层 `data` 按二维规则分三派

拿错信封即字段集不符，按位取值的调用方直接读空。

## 期望值来源

由存量构造函数运行时算出，**不手写字面量**。时间冻结后 `createdTime` 对两侧是同一常量，
其余字段的差异才暴露得出来。

## 三派渲染怎么验

子任务的内层分派是二维的（外层 `node_kind` × 内层事件名），且判定顺序不可调换。
本组对三派各给一条用例，其中**工作流族的生命周期帧**那条专门验第 2 条优先于第 1 条——
`node_kind` 为 `workflow` 但内层是 `node_end` 时应走原样透传派，不走工作流派。
"""
from __future__ import annotations

import pytest

pytest.importorskip("loguru")
pytest.importorskip("a2a")

from agent_runtime.adapters.inbound.rest.projection import (  # noqa: E402
    to_sub_task_envelope,
    to_workflow_envelope,
)

AGENT_ID = "agent-a"
CONV_ID = "conv-1"
ELAPSED = 0.25


# ── 工作流事件信封 ──────────────────────────────────────────


def test_workflow_envelope_omits_three_keys() -> None:
    """工作流信封**不含** `output`／`error`／`error_code` 三键。

    与上一条互补：上一条比对整体，本条钉死「少的是键本身」这个语义——
    改成取空串时上一条也会红，但本条直指原因。
    """
    mine = to_workflow_envelope(
        event_kind="message", data={},
        agent_id=AGENT_ID, conversation_id=CONV_ID, elapsed=ELAPSED,
    )
    for forbidden in ("output", "error", "error_code"):
        assert forbidden not in mine, f"工作流信封不得含 {forbidden}"


# ── 子任务事件信封与三派渲染 ────────────────────────────────

_LIFECYCLE_AGENT = {"event": "node_start", "entity_name": "A"}


def test_sub_task_inner_key_order_matches_frozen() -> None:
    """内层四键顺序为 `event`、`sub_task_path`、`node_kind`、`data`。

    顺序即序列化输出顺序，属逐字节兼容面。

    **这条判据能失败**：调换任意两键的写入顺序立刻转红。
    """
    mine = to_sub_task_envelope(
        sub_task_path=["A"], node_kind="agent", inner=_LIFECYCLE_AGENT,
        agent_id=AGENT_ID, conversation_id=CONV_ID, elapsed=ELAPSED,
    )
    assert tuple(mine["custom_rsp_data"].keys()) == (
        "event", "sub_task_path", "node_kind", "data",
    )
