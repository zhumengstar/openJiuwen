# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long

"""领域规则必须**被产品代码真的调用**，不能只是一份不执行的副本。

## 它锁的是什么

独立审计实测：领域层的 Task 状态机与续接判定在产品代码里**零调用**——

    check_transition  产品调用点 0 处
    can_continue      产品调用点 0 处

而生效的规则被两个入站适配器各自重写：A2A 侧直接对协议库的 protobuf 枚举判
`TASK_STATE_INPUT_REQUIRED`，REST 侧用一张进程内字典。
**同一条规则两个可独立漂移的实现，而内层那份怎么改都没有影响。**

这不是「还没接线」——我方设计三处把它写成承重：

- `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md:156`：`TaskState` 列为 active，职责「转移守卫」
- 同文 `:558`：横切不变量「Task 推进的并发正确性」机制栏第一项即状态机转移守卫
- `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-008b-user-interaction-interrupt-and-response.md:462`：
  「单等待点推进一次」的落地机制**是**状态机转移守卫，「不是去重键」

两条保证被指派给了一个零调用的模块。本文件把「它真的在被调用」锁住——
**导入方向对不等于依赖倒置成立**：规则长在外层、内层那份不执行，
才是「领域核心在最内层」被违背的真实形态。

## 为什么用调用点计数而不是行为断言

行为断言（如「续接判定正确」）在两份实现并存时**两边都能过**——
它证明不了生效的是内层那份。调用点计数直接回答「内层那份在不在链路上」。
行为正确性另由 `test_a2a_executor.py` 的状态序列判据承担。
"""
from __future__ import annotations

import ast
import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
PRODUCT = ROOT / "agent_runtime"

#: 这些领域规则必须在产品代码里有调用点。键是函数名，值是它承载的保证。
_MUST_BE_WIRED = {
    "check_transition": "Task 转移合法性守卫（根设计 §8.2 并发正确性的机制之一）",
    "can_continue": "可否续接（FEAT-008 单等待点推进一次的落地机制）",
}


def _call_sites(name: str) -> list:
    """产品代码里对该函数的**调用**位置（不含定义处、不含判据）。

    按语法树数调用，不按文本计数——文本计数会把 `def` 行、文档字符串里的提及
    统统算进来，那样「接线了没有」这件事就由散文决定了。
    """
    sites = []
    for path in sorted(PRODUCT.rglob("*.py")):
        if "tests" in path.parts:
            continue
        try:
            tree = ast.parse(path.read_text(encoding="utf-8"))
        except SyntaxError:
            continue
        for node in ast.walk(tree):
            if not isinstance(node, ast.Call):
                continue
            func = node.func
            called = getattr(func, "id", None) or getattr(func, "attr", None)
            if called == name:
                sites.append(f"{path.relative_to(ROOT)}:{node.lineno}")
    return sites


def test_domain_rules_have_product_call_sites():
    """每条领域规则都要有产品调用点。

    这条判据能失败：把 `_is_input_required` 改回直接判 protobuf 枚举、
    或把执行器里的转移守卫去掉，对应那条即转红。
    """
    missing = {
        name: why for name, why in _MUST_BE_WIRED.items() if not _call_sites(name)
    }
    assert not missing, (
        "这些领域规则在产品代码里零调用——它们承载的保证落在了不执行的模块上：\n"
        + "\n".join(f"  {name}：{why}" for name, why in missing.items())
    )


def test_protocol_state_is_translated_not_compared_directly():
    """A2A 适配层不得**直接**拿协议枚举判续接，要经领域规则。

    直接比较 protobuf 枚举 = 在适配层重写领域规则，正是被审计点名的形态。

    这条判据能失败：在执行器里恢复
    `state == TASK_STATE_INPUT_REQUIRED` 这类直接比较即转红。
    """
    # **按语法树判，不按文本判**：文本判会把文档字符串里的提及也算成代码，
    # 于是「有没有直接比较」这件事由散文决定——本仓已因散文命中判据踩过三次。
    tree = ast.parse(
        (PRODUCT / "adapters" / "inbound" / "a2a" / "executor.py").read_text(encoding="utf-8")
    )
    referenced = {
        getattr(node, "id", None) or getattr(node, "attr", None)
        for node in ast.walk(tree)
        if isinstance(node, (ast.Name, ast.Attribute))
    }
    assert "TASK_STATE_INPUT_REQUIRED" not in referenced, (
        "执行器仍在直接引用协议枚举——续接判定应经 `state_bridge` 翻译后交 "
        "`can_continue`，否则领域规则又成了一份不执行的副本"
    )


def test_state_bridge_maps_every_domain_state():
    """桥要能翻译领域枚举的每一个值。

    漏一个值意味着那个状态下的 Task 会被当成「翻译不出来」，
    而调用方对翻译不出来的处置是「不可续接」——**漏一个值就是静默失效一条路径**。

    这条判据能失败：给领域枚举加一个值而不管桥，或把前缀写错，即转红。
    """
    from agent_runtime.adapters.inbound.a2a.state_bridge import to_domain_state
    from agent_runtime.domain.task.state_machine import TaskState

    for state in TaskState:
        assert to_domain_state(f"TASK_STATE_{state.value}") is state, (
            f"桥翻译不出 {state.value}"
        )
    assert to_domain_state("TASK_STATE_UNKNOWN_FUTURE") is None, "未知状态应返回 None 而不是抛"
    assert to_domain_state(None) is None


def test_illegal_transition_is_reported_by_the_guard(caplog):
    """非法转移要留下读数——**守卫的产出是可见性，不是阻断**。

    这条判据不测行为（守卫刻意不阻断：状态事件已入队，此时抛错会把一次可交付的
    执行变成失败，而对外兼容是首要原则）。它测的是「守卫真的在跑」——
    去掉守卫调用不改变任何对外行为，**没有这条判据它会被静默摘掉**。

    这条判据能失败：删掉 `_guarded` 的调用或把它改成空操作即转红。
    """
    import logging

    from agent_runtime.adapters.inbound.a2a.executor import _guarded
    from agent_runtime.domain.task.state_machine import TaskState

    with caplog.at_level(logging.WARNING):
        # COMPLETED 是终态，终态不可再转移——领域状态机的基石规则
        result = _guarded(TaskState.COMPLETED, TaskState.WORKING, "task-1")

    assert result is TaskState.WORKING, "守卫不阻断，返回目标状态"
    assert any("转移不合法" in r.message for r in caplog.records), (
        "非法转移没有留下任何读数——守卫要么没跑，要么被改成了空操作"
    )


def test_legal_transition_is_silent(caplog):
    """零误伤：合法转移不得刷告警。

    只测「非法要报」的话，一个「一律报警」的实现照样通过，
    而那会把日志淹掉、让真正的越界看不见。

    这条判据能失败：把守卫改成无条件告警即转红。
    """
    import logging

    from agent_runtime.adapters.inbound.a2a.executor import _guarded
    from agent_runtime.domain.task.state_machine import TaskState

    with caplog.at_level(logging.WARNING):
        _guarded(TaskState.SUBMITTED, TaskState.WORKING, "task-1")
        _guarded(TaskState.WORKING, TaskState.INPUT_REQUIRED, "task-1")
        _guarded(TaskState.INPUT_REQUIRED, TaskState.WORKING, "task-1")

    assert not [r for r in caplog.records if "转移不合法" in r.message], (
        "合法转移被报成非法——权威的多轮 `WORKING -> INPUT_REQUIRED -> WORKING` 会被淹掉"
    )
