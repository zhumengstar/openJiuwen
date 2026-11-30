"""规则/脚本决策引擎（FEAT-004 / T002，VER-001 后段）：确定性脚本化序列。

测试与离线门禁的决策引擎：按调用顺序依次输出脚本化动作，同一脚本同一上下文
序列必然复现同一决策序列（无随机、无 LLM、无固定状态机路径——脚本本身即
"动态路径"的显式枚举，可从任意动作开始、跳过/重试/重选）。

脚本条目支持三种形态：

- ``NextAction`` 实例：原样输出；
- ``dict``：经 ``parse_next_action`` 落回动作校验（非法脚本即显式拒绝）；
- 可调用 ``(WorkingContext) -> NextAction | dict``：按只读上下文现场决策
  （仍过同一校验），用于断言"决策基于上下文"的用例。

脚本耗尽是明确错误（``DecisionScriptExhaustedError``），绝不静默续出默认动作。
"""

from __future__ import annotations

from collections.abc import Callable, Iterable
from typing import Union

from finance_builder_base.contracts import ErrorDetail

from orchestrator.decision.actions import NextAction, parse_next_action
from orchestrator.session.context import WorkingContext

ScriptStep = Union[NextAction, dict, Callable[[WorkingContext], NextAction | dict]]


class DecisionScriptExhaustedError(RuntimeError):
    """脚本耗尽：规则引擎没有更多脚本化动作，显式报错（不静默默认）。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail

    @property
    def code(self) -> str:
        return self.detail.code


class ScriptedDecisionEngine:
    """规则/脚本决策引擎：按脚本化序列确定性输出 NextAction。"""

    def __init__(self, script: Iterable[ScriptStep] = ()) -> None:
        self._script: list[ScriptStep] = list(script)
        self._cursor = 0
        # 决策留痕：引擎见过的只读上下文与已输出的动作（测试断言用）。
        self.seen_contexts: list[WorkingContext] = []
        self.decided: list[NextAction] = []

    async def decide(self, context: WorkingContext) -> NextAction:
        """输出脚本中的下一个动作；耗尽即显式报错。"""
        self.seen_contexts.append(context)
        if self._cursor >= len(self._script):
            raise DecisionScriptExhaustedError(
                ErrorDetail(
                    code="orchestrator.decision_script_exhausted",
                    message="scripted decision engine has no further scripted action",
                )
            )
        step = self._script[self._cursor]
        self._cursor += 1
        if callable(step):
            step = step(context)
        action = step if isinstance(step, NextAction) else parse_next_action(step)
        self.decided.append(action)
        return action
