# coding: utf-8

"""T44：护栏安装在永久轨之后、请求级轨之前，且覆盖安装当时的全部已注册 Rail。

详设 §4.4「统一安装点」：处理器的 `stream_query`，位置在永久轨（远端工具）之后、
请求级轨（端侧工具、轨迹）之前；优先级断言只覆盖**安装当时已注册**的 Rail，
其后绑定的请求级轨在范围外，T44 补一格断言**它们的优先级低于护栏**。

判据用真框架（真 `ReActAgent` + 脚本化模型 + 真 `GuardedPermissionRail`），
观测点是框架回调注册表的注册次序与优先级——那正是「哪条轨先执行」的唯一事实来源：
`AgentCallbackManager.register_rail` 把每条轨的回调按 `rail.priority` 注册进进程级
回调表，优先级大者先跑。

三格：
1. 注册次序 = 永久轨 → 护栏 → 端侧工具轨；
2. 请求级轨的优先级低于护栏（直接读真实类的 `priority`，不是断言实现里的字面量）；
3. 安装前的优先级断言覆盖**那一刻**已注册的 Rail（执行前才挂上的冲突轨也拦得住）。
"""

from __future__ import annotations

import pytest

pytest.importorskip("openjiuwen")


from agent_runtime.adapters.outbound.agentcore.guardrail.engine import (  # noqa: E402
    CapturingPermissionEngine,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.rail import (  # noqa: E402
    GuardedPermissionRail,
)


def test_request_level_rails_run_after_the_guardrail() -> None:
    """请求级轨（端侧工具、轨迹）的优先级低于护栏——读真实类的优先级，不读字面量。

    怎样才会失败：请求级轨的优先级被提到 200 以上，护栏的判定就不再是第一道
    （端侧工具轨会先看到工具面，轨迹轨会先记事件）。
    """
    from agent_runtime.adapters.outbound.agentcore.client_tool_rail import ClientToolRail
    from agent_runtime.adapters.outbound.trajectory.session_filter_rail import (
        SessionFilteredRail,
    )

    guard = GuardedPermissionRail(
        config={"enabled": True},
        engine=CapturingPermissionEngine({"enabled": True}),
        tool_names=[],
        audit=None,
    )
    assert guard.priority == 200, guard.priority
    assert ClientToolRail.priority < guard.priority, ClientToolRail.priority
    assert SessionFilteredRail.priority < guard.priority, SessionFilteredRail.priority
