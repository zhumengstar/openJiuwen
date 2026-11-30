"""Orchestrator 决策层（FEAT-004）：动态决策与修正闭环。

组成：

- ``actions``：结构化 NextAction 模型（四动作 + 依据）与非法输出显式拒绝；
- ``attribution``：归因类别词汇表与重路由映射（模块内契约，接口先行）；
- ``engine``：``DecisionEngine`` 协议（只读工作上下文 → NextAction）；
- ``rules``：规则/脚本引擎（确定性，测试与离线门禁）；
- ``llm``：LLM 引擎（openjiuwen 0.1.16 接线，提示词组装 + 输出校验）；
- ``loop``：编排循环（决策 → FEAT-003 执行入口 → 写回 → 再决策）。
"""

from orchestrator.decision.actions import (
    CALLABLE_AGENT_IDS,
    InvalidDecisionOutputError,
    NextAction,
    NextActionKind,
    parse_next_action,
)
from orchestrator.decision.attribution import (
    REROUTE_TARGETS,
    AttributionCategory,
    classify_attribution,
    reroute_target,
)
from orchestrator.decision.engine import DecisionEngine
from orchestrator.decision.rules import (
    DecisionScriptExhaustedError,
    ScriptedDecisionEngine,
)

__all__ = [
    "CALLABLE_AGENT_IDS",
    "DecisionEngine",
    "DecisionScriptExhaustedError",
    "InvalidDecisionOutputError",
    "NextAction",
    "NextActionKind",
    "REROUTE_TARGETS",
    "AttributionCategory",
    "ScriptedDecisionEngine",
    "classify_attribution",
    "parse_next_action",
    "reroute_target",
]
