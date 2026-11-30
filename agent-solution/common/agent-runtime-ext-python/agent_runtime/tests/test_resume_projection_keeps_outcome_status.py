# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""续接投影不得静默丢弃端侧工具结果的分类（Feat-Func-009b §13 的挂账缺口）。

## 它守什么

端侧工具的结果带分类（成功／拒绝／超时／不可用）。`ClientToolOutcome.as_tool_result()`
把非成功分类归一成 `[分类] 正文` 的前缀形态，Agent 由此看得出这一次不是成功。

**但批量回灌那条路径绕过了这道归一**：`_build_interactive_input` 拿到
`keyed_results` 后逐项 `interactive.update(key, value)`，框架按字符串处理该值，
于是一个带分类的结构化结果被字符串化、分类丢失——**一次拒绝在 Agent 看来
是一次成功，且无任何信号**。

详设 §13 把它登记为「缺口——静默的语义损失」，§12.2 那一行的验证物写着
「当前实现不满足该预期，须先按 §13 的缺口修实现，判据方可建立」。本组即那条判据。

**为什么静默比失败更坏**：宿主传了个拒绝、Agent 收到一个看起来正常的结果，
于是它按成功继续推理。失败至少会停下来。

**期望值来源是独立事实源**：分类前缀的形态取自 `ClientToolOutcome.as_tool_result()`
本身——那是本仓对「非成功分类如何呈现给 Agent」的唯一定义，续接投影这条路径
应当复用它而不是另造一套。

**这组判据必须能红**（已实跑，见各条的失败条件注释）。
"""
from __future__ import annotations

import sys

from agent_runtime.domain.client_tool import ClientToolOutcome, ClientToolStatus
from agent_runtime.domain.waiting.continuation import ResumeInput


class _Interactive:
    """`InteractiveInput` 的观察替身：记下每次 update 的键与值。"""

    def __init__(self, raw=None) -> None:
        self.raw = raw
        self.updates: list[tuple[str, object]] = []

    def update(self, key, value) -> None:
        self.updates.append((key, value))


def _build(resume: ResumeInput, monkeypatch) -> _Interactive:
    """走真实的投影函数，只把框架的 `InteractiveInput` 换成观察替身。"""
    import agent_runtime.adapters.outbound.agentcore.handler as mod

    class _Mod:
        InteractiveInput = _Interactive

    monkeypatch.setitem(
        sys.modules,
        "openjiuwen.core.session.interaction.interactive_input",
        _Mod,
    )
    # `_build_interactive_input` 现在只服务工作流入口（通用/推理型入口改走
    # `_build_resume_inputs`，产 dict 而非 InteractiveInput——见 handler.py 文档字符串）。
    # 本文件全部用例都落在 keyed_results 或 recovery_point_id 分支，两条路径的构造
    # 形态不受这次改动影响，直接调本方法即可。
    return mod._AgentCoreRuntimeHandler._build_interactive_input(resume)


def test_rejected_outcome_keeps_its_category_through_the_resume_projection(monkeypatch):
    """带拒绝分类的结构化结果，经续接投影后分类仍可见。

    失败条件（实测）：把投影里的归一去掉、改回 `interactive.update(key, value)`
    原样传结构化对象，本条转红——传出去的值里读不到分类。

    这是 `FEAT-009:38` 的落点——上位要求用户拒绝、权限不足、参数非法、超时等结果
    **作为工具结果输入恢复执行链路**，而不是让 runtime 据此把 Task 置为失败。
    判据锁的正是「进入恢复链路的那个值」：分类活着交进去，Agent 才有得判；
    分类丢在半路，就只剩一段正文，Agent 分不清「页面不可用」与「页面内容是：不可用」。
    """
    outcome = ClientToolOutcome(status=ClientToolStatus.REJECTED, value="用户拒绝授权")
    resume = ResumeInput(keyed_results={"node-1": outcome})

    interactive = _build(resume, monkeypatch)

    assert len(interactive.updates) == 1
    _, value = interactive.updates[0]
    # **断言归一后的确切形态，不是「分类字面串出现在 str() 里」**：
    # 未归一时传出去的是结构化对象，而它的 repr 恰好也含分类字面串
    # （`ClientToolOutcome(status=<ClientToolStatus.REJECTED: 'rejected'>, ...)`），
    # 于是 `in str(value)` 那种写法在缺陷存在时**照样通过**——实测变异不红。
    # 这一条是本仓「假绿」的又一种形态：断言碰巧被无关的字符串命中。
    assert value == outcome.as_tool_result()
    assert value == f"[{ClientToolStatus.REJECTED.value}] 用户拒绝授权"


def test_successful_outcome_carries_no_category_prefix(monkeypatch):
    """成功分类不加前缀——归一的定义就是「只有非成功才带前缀」。

    这一条与上一条共同封死判定面：**不是给所有结果都套一层前缀**，
    那会让成功路径的正文平白多出噪声。
    """
    outcome = ClientToolOutcome(status=ClientToolStatus.SUCCESS, value="42")
    resume = ResumeInput(keyed_results={"node-1": outcome})

    interactive = _build(resume, monkeypatch)

    _, value = interactive.updates[0]
    assert str(value) == "42"


def test_plain_string_results_pass_through_unchanged(monkeypatch):
    """非结构化结果原样传——宿主传字符串时不该被加工。

    失败条件（实测）：把归一改成无条件套前缀，本条转红。
    """
    resume = ResumeInput(keyed_results={"node-1": "普通结果"})

    interactive = _build(resume, monkeypatch)

    _, value = interactive.updates[0]
    assert value == "普通结果"


def test_every_keyed_result_is_normalized_not_just_the_first(monkeypatch):
    """一批里每一条都归一，不是只处理第一条。

    批量回灌是一个 `InteractiveInput` 承载全批，逐项分发；只归一首条会让
    同批里第二个拒绝仍旧静默。
    """
    resume = ResumeInput(keyed_results={
        "node-1": ClientToolOutcome(status=ClientToolStatus.REJECTED, value="拒了"),
        "node-2": ClientToolOutcome(status=ClientToolStatus.TIMEOUT, value="超时了"),
    })

    interactive = _build(resume, monkeypatch)

    values = {v for _, v in interactive.updates}
    # 同上：断言归一后的确切形态，不用 `in str(...)`——那会被 repr 碰巧命中。
    assert values == {
        f"[{ClientToolStatus.REJECTED.value}] 拒了",
        f"[{ClientToolStatus.TIMEOUT.value}] 超时了",
    }


def test_single_recovery_point_path_is_untouched(monkeypatch):
    """单点续接那条路径不受影响——它传的是用户补充文本，本就不是工具结果。"""
    resume = ResumeInput(user_supplement="补充说明", recovery_point_id="rp-1")

    interactive = _build(resume, monkeypatch)

    assert interactive.updates == [("rp-1", "补充说明")]
