# coding: utf-8

"""T66：确认载荷夹带的追踪字段被忽略；续接换租户按**本次请求头**记录。

期望值取自详设 §4.6.3（受理件归一后只含 `approved`/`feedback`/`cancel` 三项）与
§4.8.1 的身份表（`tenant_id` 取 A2A 请求头 `x-tenant-id`，`trace_id` 取轨迹载体归一
值、其次入口绑定标识；逐请求绑定，首轮与续接同一条路径）。

**两处都不允许成为身份的来源**：确认载荷里的 `tenant_id`/`trace_id`，以及消息元数据
里同名字段。§4.8.1 只从请求头/载体取值，并在该表里点名「协议库的 `params.tenant` 仍
不采信（那是客户端自填的参数）」——同一理由适用于元数据与载荷里的任何自填字段。

判据形态：真 A2A 入口（`create_a2a_app` + 真任务存储 + `httpx.ASGITransport`），
首轮产中断落 `INPUT_REQUIRED`，第二轮带同 `taskId`/`contextId` 续接换租户。
**装配为护栏启用**：入口只在编排器的 `guardrail_enabled` 为真时构造并登记身份（§2.3.1 入站
适配层、§4.8.1 状态表；未启用不构造，T76）。首轮的中断不带权限确认的种类标记，第二轮的
确认载荷因此过不了来路校验第二条、不受理，只剥除（§4.6.2）；T66 的两个可观测点（身份取本次
请求头、载荷被剥除）都不依赖受理，受理路径由 T56/T91 的格覆盖。
"""

from __future__ import annotations

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")
pytest.importorskip("sse_starlette", reason="裸环境无 sse-starlette")

from agent_runtime.adapters.outbound.agentcore.guardrail.acceptor import (
    PermissionConfirmAcceptor,
)
from agent_runtime.application.guardrail_confirmation import (
    CONFIRM_KEY,
    GuardrailConfirmationHandoff,
    HandoffOutcome,
)

_FOREIGN_TENANT = "t9-payload"
_FOREIGN_TRACE = "evil-trace-from-payload"

#: 确认载荷里夹带的追踪字段（客户端自填，任何一项都不得进入恢复输入或身份）。
_FOREIGN_FIELDS = {
    "tenant_id": _FOREIGN_TENANT,
    "trace_id": _FOREIGN_TRACE,
    "task_id": "task-from-payload",
    "runtime_id": "runtime-from-payload",
    "client_ref": "client-from-payload",
}


# ── A：受理件归一后只留三项，夹带字段不渗入 ──────────────────────────────


def test_the_accepted_confirmation_carries_exactly_three_keys() -> None:
    """载荷夹带追踪字段时，受理结论的键集恰为 `approved`/`feedback`/`cancel`。

    怎样才会失败：受理件或应用层把中立映射的其余键原样带进恢复输入——那时恢复输入里
    会出现客户端自填的租户/轨迹字段，框架侧会不会采信就没人管得住了。
    """
    handoff = GuardrailConfirmationHandoff(acceptor=PermissionConfirmAcceptor())
    payload = {
        "action": "allow",
        "tool_call_id": "call-1",
        "feedback": "",
        **_FOREIGN_FIELDS,
    }

    result = handoff.apply(
        text="allow",
        parts=[{"kind": "text", "text": "allow"}, {"kind": "data", "data": {CONFIRM_KEY: payload}}],
        is_resume=True,
        pending={"call-1": "tool_permission_ask"},
    )

    assert result.outcome is HandoffOutcome.RESUMED, result.outcome
    assert set(result.confirmations) == {"call-1"}, result.confirmations
    accepted = dict(result.confirmations["call-1"])
    assert set(accepted) == {"approved", "feedback", "cancel"}, (
        f"受理结论带了载荷里的额外字段：{accepted}"
    )
    # 负断言：序列化后的恢复输入里不出现任何自填值（不只是键集对，值也不许渗进去）。
    serialized = repr(result.confirmations)
    for value in (_FOREIGN_TENANT, _FOREIGN_TRACE):
        assert value not in serialized, f"载荷里的自填值渗进了恢复输入：{value} → {serialized}"
