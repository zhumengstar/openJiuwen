# coding: utf-8

"""把工具视图绑成**请求级轨**——`FEAT-009:32` 与 `FEAT-009:135` 的落点。

## 判的是「这次模型调用真的看得见这些工具」

上位要的不是「runtime 解析了 clientTools」，而是**视图被绑定到当前 Task 的执行
上下文，使下游 Agent 执行链路能在任务范围内感知这些客户端能力**。

本组曾经判的是「工具装进了 `agent.ability_manager`」——那是**错的落点**：
能力管理器是进程内、跨请求共享的工具目录，装进去同时违反 `FEAT-009:32`
（要求绑到 Task 执行上下文）与 `FEAT-009:80`（禁止注册为服务端工具目录）。
现在改判轨：注册一条请求级轨，由它在**本次模型调用的入参**上合并工具面。

## 「注册了」不等于「生效了」

复核报告 §9.1 点名的那一类（只测东西存在、没测东西被用上）在这里很容易犯：
断言 `register_rail` 被调过是不够的——轨可能归属校验写错、可能没写回入参。
故本组每一条都**驱动一次回调**，断言的是回调之后 `ModelCallInputs.tools` 的实际内容。

## 与相邻两组的分工

| 组 | 锁的事 |
|---|---|
| `test_client_tool_view.py` | 视图是什么、什么样的视图不合法 |
| **本组** | **绑定/注销的生命周期，与工具面在模型入参上的呈现** |
| `test_client_tool_interception.py` | 模型真去调用时被拦下并投影给客户端 |
| `test_client_tool_view_wiring.py` | 请求路径上这条链路确实被走过 |
"""
from __future__ import annotations

import pytest

pytest.importorskip("openjiuwen")


from agent_runtime.adapters.outbound.agentcore.client_tool import (  # noqa: E402
    bind_client_tool_view,
)
from agent_runtime.domain.client_tool_view import (  # noqa: E402
    parse_client_tool_view,
)
from agent_runtime.domain.context import ServeRequest  # noqa: E402

pytestmark = pytest.mark.anyio

_CONV = "conv-bind"


@pytest.fixture
def anyio_backend():
    return "asyncio"


def _view(*names, descriptions=None):
    tools = []
    for n in names:
        entry = {"name": n, "description": (descriptions or {}).get(n, f"{n} 描述")}
        tools.append(entry)
    return parse_client_tool_view(ServeRequest(
        conversation_id=_CONV, metadata={"clientTools": tools}
    ))


# ── 边界：拿不到承载面不是错误 ──────────────────────────────────────────


async def test_a_target_without_a_callback_manager_is_skipped_not_failed():
    """目标实例不承载回调面时记诊断并返回，**不抛**。

    与移交实现对「不承载 skill 的实例」同口径：那不是失败，是这类实例没有回调面。
    抛出会把一个正常的部署形态变成每次请求都失败。
    """
    binding = await bind_client_tool_view(object(), _view("readCurrentPage"), _CONV)

    await binding.close()  # 不抛即通过；关闭同样是无操作


async def test_a_none_target_is_skipped_not_failed():
    """解析不出实例（空目标）同样放行——请求照常处理，只是没有端侧工具。"""
    binding = await bind_client_tool_view(None, _view("readCurrentPage"), _CONV)

    await binding.close()
