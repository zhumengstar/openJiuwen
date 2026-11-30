# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""FEAT-009 端侧工具:outcome 透传(裸 domain)+ invoker/build(venv,agent-core session)。"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.domain.client_tool import (
    ClientToolOutcome,
    ClientToolRequest,
    ClientToolStatus,
)


def _run(coro):
    return asyncio.run(coro)


# ── 裸:值对象 + 异常 outcome 透传 ────────────────────────────────────────────
def test_request_projection():
    req = ClientToolRequest(tool_name="read_file", args={"path": "/a"}, call_id="c1")
    assert req.to_projection() == {"client_tool": "read_file", "args": {"path": "/a"}, "call_id": "c1"}


def test_success_outcome_returns_value():
    assert ClientToolOutcome(ClientToolStatus.SUCCESS, "文件内容").as_tool_result() == "文件内容"


def test_abnormal_outcome_passthrough_not_failed():
    # 拒绝/超时/失败均作工具结果透传（带状态前缀），不置 Task FAILED（§2）
    assert ClientToolOutcome(ClientToolStatus.REJECTED, "用户拒绝").as_tool_result() == "[rejected] 用户拒绝"
    assert ClientToolOutcome(ClientToolStatus.TIMEOUT).as_tool_result() == "[timeout]"
    assert ClientToolOutcome(ClientToolStatus.UNAVAILABLE, "未暴露").as_tool_result() == "[unavailable] 未暴露"


def test_from_raw_structured_and_bare():
    """异常结果被归一为**工具结果**而不是错误：分类只做标注，不改控制流。

    `failed` 与未知状态都得到一个正常返回的结果对象，没有一条抛出路径。
    第三个断言（未知状态归为失败而非静默成功）守的是另一头：分类丢了就成了静默成功。

    **本条不锚 `FEAT-009:38`**：那条要的是「异常结果**进入恢复执行链路**」，
    而这里只到领域层归一为止，够不到恢复链路。它的锚点在
    `test_resume_projection_keeps_outcome_status.py` 里——那一组判的是
    归一后的值真的被交进了续接投影。
    """
    o1 = ClientToolOutcome.from_raw({"status": "failed", "value": "崩了"})
    assert o1.status is ClientToolStatus.FAILED and o1.value == "崩了"
    o2 = ClientToolOutcome.from_raw("裸值")  # 裸值视为 success
    assert o2.status is ClientToolStatus.SUCCESS and o2.value == "裸值"
    o3 = ClientToolOutcome.from_raw({"status": "unknown_x"})  # 未知状态 → failed（不静默成功）
    assert o3.status is ClientToolStatus.FAILED


def test_an_unrecognized_status_is_kept_verbatim_for_diagnosis_only():
    """未知分类**仍归执行失败、对外形态一个字不变**，但客户端原文另存一份供定位。

    修的是什么：此前兜底把原取值丢了，`[failed]` 之外没有任何痕迹，
    运维分不清「客户端确实失败」与「客户端发来一个我方不认的分类」。

    **为什么不把原文当前缀**：分类是闭集，前缀取值集合随之封闭（§2.2 字段表
    原文「新增成员即改变对外可观察的结果前缀，属破坏性变更」）。
    故本判据的第二段断言恰恰钉住前缀**不是** `[unknown_x]` 而仍是 `[failed]`——
    它防的是修这条时顺手把对外形态一起改了。

    怎样才会失败：兜底分支不再记原值即第一段转红；
    改成拿 `raw_status` 当前缀即第二段转红。
    """
    unknown = ClientToolOutcome.from_raw({"status": "unknown_x", "value": "客户端说的话"})
    # 一、分类维持执行失败（§12 判据五不变），原文另存
    assert unknown.status is ClientToolStatus.FAILED
    assert unknown.raw_status == "unknown_x"
    # 二、对外形态不变：前缀取闭集里的分类值，不取原文
    assert unknown.as_tool_result() == "[failed] 客户端说的话"
    # 三、能识别的分类与裸值都不留原文——留了就分不清「兜底过」与「本来就是这个分类」
    assert ClientToolOutcome.from_raw({"status": "rejected"}).raw_status == ""
    assert ClientToolOutcome.from_raw("裸值").raw_status == ""


# ── venv:agent-core 绑定（invoker 经 contextvar session.interact）────────────
def test_invoker_suspends_via_session_and_returns_outcome():
    """工具体的唯一路径是「投影并挂起」，结果从客户端回来（`FEAT-009:33`、`FEAT-009:42`）。

    `FEAT-009:33` 要的是 Agent 执行中产生端侧工具调用时 Task 进入可恢复的等待——
    在本实现里，那个等待就发生在工具体内（调用 `session.interact` 让出执行），
    而不是由编排层识别「这是端侧工具」再分支。

    `FEAT-009:42`（runtime 不直接访问客户端本地工具、文件、端口、凭证）在同一处可判：
    判据断言返回值**逐字来自替身会话回灌的那份 outcome**。工具体若在服务端算出了
    任何东西，这个等式就不成立——它没有一条本地执行分支可走。
    """
    pytest.importorskip("openjiuwen")
    import openjiuwen.core.session as s

    from agent_runtime.adapters.outbound.agentcore.client_tool import ClientToolInvoker

    class _FakeSession:
        def __init__(self):
            self.projected = None

        async def interact(self, projection):
            self.projected = projection
            return {"status": "success", "value": "客户端读到内容"}

    fake = _FakeSession()
    token = s._current_session.set(fake)
    try:
        out = _run(ClientToolInvoker("read_file").invoke(query="读文件"))
    finally:
        s._current_session.reset(token)
    assert out == "客户端读到内容"
    assert fake.projected["client_tool"] == "read_file"  # 投影了工具请求


def test_build_client_tool_produces_agentcore_tool():
    pytest.importorskip("openjiuwen")
    from agent_runtime.adapters.outbound.agentcore.client_tool import build_client_tool

    lf = build_client_tool("read_file", description="读取客户端文件")
    assert lf.card.name == "read_file"
    assert lf.card.description == "读取客户端文件"
