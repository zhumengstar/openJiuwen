"""双模式仿真的会话与逐轮证据模型。"""

from __future__ import annotations

from typing import Literal
from pydantic import BaseModel, ConfigDict, Field


class SessionModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class Fact(SessionModel):
    fact_id: str
    key: str
    value: str
    source_ref: str
    source_type: Literal["customer"] = "customer"
    quote: str
    valid: bool = True
    replaces: str | None = None


class GoalState(SessionModel):
    goal_id: str
    label: str
    status: Literal["confirmed", "pending"]
    evidence_refs: list[str] = Field(default_factory=list)


class Turn(SessionModel):
    turn_id: str
    utterance: str
    reply: str = ""
    action: str = ""
    basis: str = ""
    from_node: str = ""
    to_node: str = ""
    nodes: list[str] = Field(default_factory=list)
    timings: list[dict] = Field(default_factory=list)
    model_receipt: dict | None = None
    asset_ref: dict | None = None
    error: str | None = None
    elapsed_ms: float = 0.0


class DialogueSession(SessionModel):
    schema_version: str = "dual-mode-session/v1"
    session_id: str
    revision: int = 0
    mode: Literal["strict", "autonomous"]
    scenario_snapshot: dict
    current_node: str = "identity"
    status: Literal["running", "needs-input", "complete", "ended"] = "running"
    facts: list[Fact] = Field(default_factory=list)
    goals: list[GoalState] = Field(default_factory=list)
    gaps: list[str] = Field(default_factory=list)
    turns: list[Turn] = Field(default_factory=list)
    opening: str = ""
    last_error: str | None = None

    def active_facts(self) -> dict[str, Fact]:
        return {f.key: f for f in self.facts if f.valid}


class SessionConflict(ValueError):
    """命令、状态版本或终态冲突。"""


def withdraw(session: DialogueSession, key: str) -> bool:
    """撤回有效事实及其依赖；原事实和本轮客户原话均保留。"""
    keys = {key, "plan_confirmed"} if key == "plan_time" else {key}
    changed = False
    for fact in session.facts:
        if fact.key in keys and fact.valid:
            fact.valid = False
            changed = True
    return changed


def remember(
    session: DialogueSession, key: str, value: str, source_ref: str, quote: str
) -> None:
    """追加事实，更正保留旧事实与替代关系。"""
    old = session.active_facts().get(key)
    if old and old.value == value:
        return
    if old:
        old.valid = False
    # 计划变化后，旧的确认不能沿用。
    if key == "plan_time":
        for fact in session.facts:
            if fact.key == "plan_confirmed" and fact.valid:
                fact.valid = False
    session.facts.append(
        Fact(
            fact_id=f"fact-{len(session.facts) + 1}",
            key=key,
            value=value,
            source_ref=source_ref,
            quote=quote,
            replaces=old.fact_id if old else None,
        )
    )


def refresh_progress(session: DialogueSession) -> None:
    facts = session.active_facts()
    session.goals = []
    session.gaps = []
    for goal in session.scenario_snapshot["goals"]:
        needed = goal["requires"]
        ok = all(k in facts for k in needed)
        session.goals.append(
            GoalState(
                goal_id=goal["id"],
                label=goal["label"],
                status="confirmed" if ok else "pending",
                evidence_refs=[facts[k].fact_id for k in needed if k in facts],
            )
        )
        if not ok:
            session.gaps.append(goal["label"])
    pending = next((g for g in session.goals if g.status == "pending"), None)
    session.current_node = pending.goal_id if pending else "complete"
    if session.status != "ended":
        session.status = "needs-input" if pending else "complete"
