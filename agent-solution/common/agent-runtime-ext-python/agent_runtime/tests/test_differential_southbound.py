# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""南向出向面的差分：出站报文体对存量比对。

## 覆盖什么

存量对下游发的是**两个片段**：文本片段承载调用输入，数据片段承载
`session_context` 五字段（`headers`／`params`／`trace_id`／`body`／`sub_task_path`）。
少了数据片段，下游拿不到上游请求头与追踪标识，且**算不出自己的调用深度**——
`sub_task_path` 正是深度收敛的依据。

## 期望值来源

字段清单取自存量的冻结断言（`applications/a2a_service/tests/framework_parallel/
test_executor_context_and_route.py` 与 `test_drive_sub_agent.py`），
不是按存量源码手抄的。

## 边界

本组验的是**报文体结构**：片段数、数据片段的键、五字段齐备与取值来源，
以及凭据的真实传递路径。

**南向面只有两项**：报文体与会话标识派生。曾登记的「端点拼法」与「凭据注入」
经查证在当前存量、存量提交历史、上游核心仓与扩展仓三处均无实现，已移除——
存量的凭据走 `session_context.headers` 透传，由本组末条钉死。
"""
from __future__ import annotations

import pytest

pytest.importorskip("a2a")

from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient  # noqa: E402

#: 存量 `session_context` 的七个字段，逐字取自存量 `_drive_sub_agent` 的组装
#: （`.legacy-oracle/applications/a2a_service/orchestrator/handlers/remote_agent_handler.py`）：
#: 五个业务字段之外还有本会话标识与 W3C 链路头。首稿只锁五键是抄漏了。
LEGACY_SESSION_CONTEXT_FIELDS = (
    "headers", "params", "trace_id", "body", "sub_task_path", "session_id", "traceparent",
)


def _parts_of(request) -> list:
    return list(request.message.parts)


def _build(session_context=None):
    return RemoteAgentClient._build_request("查询余额", "conv-1", {}, session_context=session_context)


def test_without_session_context_sends_one_part() -> None:
    """不传会话上下文时只发文本片段。

    这是未接会话缓存的部署形态——**不是缺陷**，是显式的回落行为。
    """
    parts = _parts_of(_build(None))
    assert len(parts) == 1
    assert parts[0].text == "查询余额"


def test_with_session_context_sends_two_parts() -> None:
    """传会话上下文时发**两个片段**：文本 + 数据。

    **这条判据能失败**：去掉数据片段构造立刻转红。
    """
    ctx = {f: {} if f not in ("trace_id", "sub_task_path") else ("" if f == "trace_id" else [])
           for f in LEGACY_SESSION_CONTEXT_FIELDS}
    parts = _parts_of(_build(ctx))
    assert len(parts) == 2, f"应为两个片段，实际 {len(parts)}"
    assert parts[0].text == "查询余额"
    assert parts[1].HasField("data"), "第二个片段应为数据片段"


def test_data_part_key_is_session_context() -> None:
    """数据片段的顶层键是 `session_context`。

    键名是南向 wire 的一部分——下游按该键取上下文，改名即取不到。
    """
    ctx = {f: "" for f in LEGACY_SESSION_CONTEXT_FIELDS}
    parts = _parts_of(_build(ctx))
    fields = parts[1].data.struct_value.fields
    assert set(fields.keys()) == {"session_context"}


def test_session_context_carries_all_five_fields() -> None:
    """五个字段齐备，一个不少。

    少 `sub_task_path` 时下游算不出调用深度，深度收敛失效；
    少身份三项时经网关的下游可能返回未授权。

    **这条判据能失败**：删掉任一字段立刻转红。
    """
    ctx = {
        "headers": {"x-user-id": "u-1"},
        "params": {"workspace_id": "ws"},
        "trace_id": "trace-1",
        "body": {"input": {"account": "001"}},
        "sub_task_path": ["A"],
        "session_id": "conv-1",
        "traceparent": "",
    }
    parts = _parts_of(_build(ctx))
    inner = parts[1].data.struct_value.fields["session_context"].struct_value.fields
    assert set(inner.keys()) == set(LEGACY_SESSION_CONTEXT_FIELDS)


def test_field_values_are_carried_through_not_dropped() -> None:
    """字段的值原样带出，不被清空。

    构造出片段但值全空，等于下游仍拿不到上下文——形态对了、内容没了。
    """
    ctx = {
        "headers": {"x-user-id": "u-1"},
        "params": {},
        "trace_id": "trace-1",
        "body": {},
        "sub_task_path": ["A", "B"],
    }
    parts = _parts_of(_build(ctx))
    inner = parts[1].data.struct_value.fields["session_context"].struct_value.fields
    assert inner["trace_id"].string_value == "trace-1"
    assert [v.string_value for v in inner["sub_task_path"].list_value.values] == ["A", "B"]
    assert inner["headers"].struct_value.fields["x-user-id"].string_value == "u-1"


# ── 凭据的真实传递路径 ──────────────────────────────────────

def test_credentials_travel_through_headers_field() -> None:
    """**凭据经 `session_context.headers` 透传，不走独立的注入机制。**

    存量没有网关端点拼法、也没有独立的凭据注入代码——查证覆盖当前存量、存量提交历史、
    上游核心仓与扩展仓，三处均无。它的凭据路径是：上游请求头 → 会话缓存 →
    数据片段的 `headers` 字段 → 下游。

    这条判据钉死这个事实，避免后来者再把「网关凭据注入」当成待补能力去实现——
    那会是一个存量与上游都没有的新增对外能力。
    """
    ctx = {
        "headers": {"x-user-id": "u-1", "cust-token": "tok"},
        "params": {}, "trace_id": "", "body": {}, "sub_task_path": ["A"],
    }
    parts = _parts_of(_build(ctx))
    headers = (
        parts[1].data.struct_value.fields["session_context"]
        .struct_value.fields["headers"].struct_value.fields
    )
    assert headers["x-user-id"].string_value == "u-1"
    assert headers["cust-token"].string_value == "tok"
