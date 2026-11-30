# coding: utf-8

"""T87：REST 路径的待决清单读取次序——`begin_turn` 之前读、`/cancel` 先读后清。

详设 §4.6.4：待决清单取自**存储的 Task** 的挂起信息（服务端权威，客户端伪造不了）；
REST 路由的 Task 标识要到 `begin_turn` 才有，而 `begin_turn` 会把 Task 的状态消息覆盖成
工作中，所以清单**必须在 `begin_turn` 之前读出**；`/cancel` 端点另有 `waiting.pop`，
同样先读后清。

**这一片此前缺的是产品接线**（2026-10-22 实读）：`ResumeInput` 不带 `permission_pending`，
`permission_pending_from_task` 在生产代码里零调用，`/cancel` 不读清单。后果是编排层的
确认受理永远拿不到待决清单、一律判「不在待决清单内」——用户点了允许，系统当普通续接。

判据的可观测点：**受理成功本身即证明读序**。`begin_turn` 之后读到的是被覆盖的工作中状态，
清单必空、受理件必拒；只有「先读」这一种次序能让确认被受理。
"""

from __future__ import annotations

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")
pytest.importorskip("sse_starlette", reason="裸环境无 sse-starlette")
pytest.importorskip("fastapi", reason="裸环境无 fastapi")

from agent_runtime.domain.interrupt_anchor import (
    INTERRUPT_KIND_FIELD,
    INTERRUPT_KIND_TOOL_PERMISSION_ASK,
)

_CALL_ID = "call-t87"


# ── A2A 侧同源注入（T87 的 A2A 半，T63 的前提）─────────────────────────────


def test_the_interrupt_kind_is_read_from_the_item_context() -> None:
    """种类标记在中断项的 `context` 段里（上游两条轨都写那里），不在项顶层。

    读错位置时种类恒为空串，第二条来路校验（挂起的须是权限确认）永远判不过——
    用户点了允许，系统当普通续接。这是 T87 真入口判据在 2026-10-22 跑出来的缺陷。
    """
    from agent_runtime.domain.interrupt_anchor import permission_pending_of

    item = {
        "toolCallId": _CALL_ID,
        "context": {INTERRUPT_KIND_FIELD: INTERRUPT_KIND_TOOL_PERMISSION_ASK},
    }
    assert permission_pending_of(item) == {_CALL_ID: INTERRUPT_KIND_TOOL_PERMISSION_ASK}
    assert permission_pending_of({"items": [item]}) == {
        _CALL_ID: INTERRUPT_KIND_TOOL_PERMISSION_ASK
    }
