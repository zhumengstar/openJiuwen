# coding: utf-8
# 判据直接调用被测模块的内部取值函数：它们是「空白」判定唯一的落点，与被测件同属本仓。
# pylint: disable=protected-access

"""远端委派与执行输入里的「空白」照 Java `String.isBlank` 判（待修清单 N136）。

`is_blank_text`（`domain/interrupt_anchor.py`）的文档写明「凡照上游 `isBlank` 判空白的地方都用这一条」：Python
`str.strip` 把不换行空格（U+00A0、U+2007、U+202F）与 U+0085 也当空白，Java 不算。本组判据逐处钉住改用它的
几处，期望值全部取自上游源码（agent-runtime-java `origin/develop` 41e8543b），不由被测函数推出：

| 本侧 | 上游 |
|---|---|
| `serve._correlation_error` | `RemoteInvocationBatchMapper.parse`：`toolCallId.isBlank()` 判关联标识缺失 |
| `serve._parent_task_id` | `RemoteInvocationBatchCoordinator.parentTaskId`：`!parentTaskId.isBlank()` 即用它 |
| `member_caller.build_event_rail_for` 本地身份 | `RemoteInvocationBatchCoordinator` 构造：`agentId` 空白取 `agent` |
| 同上远端名 | `RemoteInvocationBatchMapper.parse`：`agentName.isBlank()` 判缺失，非空白原样用 |
| `handler._request_envs` | `JiuwenCoreAgentHandler.putIfNotBlank` |
| `resilient_stream._remote_text` | `RemoteInvocationBatchMapper.safeMessage`：消息 `isBlank` 才另取类名 |

端侧工具参数一处（`ClientToolRail.parseArguments`）在 `test_client_tool_multi_pending_e2e.py` 的生产装配判据里。
**怎样会失败**：任一处退回 `strip` 判空白，只由不换行空格组成的值被当成空白。
"""
from __future__ import annotations

import pytest

from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import RemoteDelegation

_NBSP = " "


@pytest.mark.parametrize("tool_call_id", [_NBSP, " ", " "])
def test_a_call_id_of_non_breaking_spaces_is_not_missing(tool_call_id: str) -> None:
    from agent_runtime.application.serve import _correlation_error

    delegation = RemoteDelegation(tool_call_id=tool_call_id, agent_id="a", tool_name="a")
    assert _correlation_error([delegation]) == ""
    blank = RemoteDelegation(tool_call_id=" \t", agent_id="a", tool_name="a")
    assert _correlation_error([blank]) == "CORE_INTERRUPT_CORRELATION_MISSING"


def test_a_task_id_of_non_breaking_spaces_is_used_as_the_parent() -> None:
    from agent_runtime.application.serve import _parent_task_id

    assert _parent_task_id(ServeRequest(conversation_id="conv", metadata={"task_id": _NBSP})) == _NBSP
    assert _parent_task_id(ServeRequest(conversation_id="conv", metadata={"task_id": " "})) == "conv"


def test_the_event_rail_keeps_non_blank_identities_as_given() -> None:
    from agent_runtime.adapters.outbound.remote.batch_context import (
        reset_batch_context,
        set_batch_context,
    )
    from agent_runtime.adapters.outbound.remote.member_caller import build_event_rail_for

    token = set_batch_context({"parent_task_id": "p1", "agent_id": _NBSP})
    try:
        rail = build_event_rail_for(RemoteDelegation(tool_call_id="c1", agent_id=_NBSP, tool_name="t"))
        padded = build_event_rail_for(RemoteDelegation(tool_call_id="c2", agent_id=" analyst ", tool_name="t"))
    finally:
        reset_batch_context(token)
    assert rail is not None, "只由不换行空格组成的远端名在上游不是空白，应照常建投射轨"
    assert (rail._local_agent_id, rail._remote_agent_id) == (_NBSP, _NBSP)
    assert padded is not None and padded._remote_agent_id == " analyst "


def test_request_envs_keep_identities_of_non_breaking_spaces() -> None:
    from agent_runtime.adapters.outbound.agentcore.handler import _request_envs

    envs = _request_envs(ServeRequest(conversation_id="c", user_id=_NBSP, space_id=" ", tenant_id=""))
    assert envs == {"conversation_id": "c", "user_id": _NBSP}


def test_a_remote_message_of_non_breaking_spaces_is_kept() -> None:
    from agent_runtime.adapters.outbound.remote.resilient_stream import _remote_text

    assert _remote_text(RuntimeError(_NBSP)) == _NBSP
    assert _remote_text(RuntimeError(" \t")) == ""
