"""决策引擎协议（FEAT-004 / T002）：只读工作上下文 → 结构化 NextAction。

``DecisionEngine`` 是决策层与引擎间的替换点（SPI）：生产用 LLM 引擎
（``llm.py``，openjiuwen 0.1.16 接线），测试与离线门禁用规则/脚本引擎
（``rules.py``，确定性）。引擎只消费 FEAT-002 的深度只读工作上下文视图
（``WorkingContext``，frozen 快照），不得反向修改 Session；输出必须经
``parse_next_action`` 落回动作校验，非法输出显式拒绝（不静默落到默认路径）。
"""

from __future__ import annotations

from typing import Protocol, runtime_checkable

from orchestrator.decision.actions import NextAction
from orchestrator.session.context import WorkingContext


@runtime_checkable
class DecisionEngine(Protocol):
    """决策引擎协议：输入只读工作上下文，输出结构化下一步动作。"""

    async def decide(self, context: WorkingContext) -> NextAction:
        """消费本轮只读工作上下文，输出 NextAction（非法输出必须显式报错）。"""
        ...
