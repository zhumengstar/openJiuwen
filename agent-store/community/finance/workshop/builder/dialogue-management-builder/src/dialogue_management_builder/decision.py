"""受控决策（FEAT-002）：态势 + 记忆 → 动作与话术选择 → 门禁 → 决策记录。

话术选择四层排序（动作/簇过滤后）：
1. usage 匹配：该簇对本对象未说过 → first 类优先；已说过 → repeat 类优先
   （不符者排除原因 usage_mismatch）；
2. 画像匹配：profile_tags 与观测画像相交者优先（不符者 profile_mismatch）；
   无相交时 default 兜底；
3. duplicate 规避：避开上一轮所用话术；无备选则允许重复并标记 no_alternative；
4. 确定性排序（script_id 字典序）——同输入同输出。

最终引用必须经 FEAT-001 门禁放行；门禁拒绝记录 gate_denied + 原因码，本轮
零可播放输出（不自动换话术重试，重试策略属 FEAT-004）。
"""

from __future__ import annotations

from pydantic import Field

from .errors import DialogueGovernanceError
from .gate import GateRequest, gate_output_checked
from .memory import RunMemory
from .intent_system import IntentSystem, IntentSystemConfig
from .models import GovernanceModel, NodeRef
from .release import RunManager
from .situation import build_situation


class CandidateScript(GovernanceModel):
    """候选话术评估条目：selected 或带排除原因。"""

    script_id: str = Field(min_length=1)
    version: int = Field(ge=1)
    usage: str
    profile_tags: list[str] = Field(default_factory=list)
    reason: str = Field(min_length=1)


class DecisionRecord(GovernanceModel):
    """一轮受控决策的完整结构化记录（VER-206：仅结构化字段）。"""

    run_id: str = Field(min_length=1)
    stage: str = Field(min_length=1)
    utterance: str
    action: str = Field(min_length=1)
    winner_intent: str = ""
    ignored_intents: list[dict] = Field(default_factory=list)
    unmatched: bool = False
    multi_intent: bool = False
    consecutive_unmatched: int = Field(ge=0, default=0)
    candidates: list[dict] = Field(default_factory=list)
    chosen_script_ref: dict | None = None
    no_alternative: bool = False
    gate: dict = Field(default_factory=dict)


def _variables_for_script(manager: RunManager, chosen: dict,
                          variables: dict) -> dict:
    """按选定话术的受控模板声明过滤变量池（模板外变量不进入渲染）。"""
    template_ref = chosen.get("template_ref")
    if not template_ref:
        return {}
    try:
        template = manager.store.get("template", template_ref["asset_id"],
                                     template_ref["version"])
    except DialogueGovernanceError:
        return {}
    declared = [v["name"] for v in template.get("variables", [])]
    return {name: variables[name] for name in declared if name in variables}


def decide(manager: RunManager, engine: IntentSystem,
           config: IntentSystemConfig, memory: RunMemory, binding,
           stage: str, utterance: str,
           variables: dict | None = None) -> DecisionRecord:
    """一轮完整受控决策：态势 → 动作 → 话术选择 → 门禁 → 记录。"""
    situation = build_situation(engine, utterance, stage,
                                memory.consecutive_unmatched)

    if situation.unmatched:
        memory.note_unmatched()
    elif situation.winner is not None:
        memory.note_hit(situation.winner["profile_tag"])

    # 动作解析（owner 确认规则）：
    #   胜出意图 → 其映射动作；连续无命中达阈值 → hang_up；其余 → clarify。
    if situation.winner is not None:
        action = situation.winner["action"]
    elif situation.unmatched and \
            memory.consecutive_unmatched >= config.max_consecutive_unmatched:
        action = "hang_up"
    else:
        action = "clarify"

    # 候选话术池：绑定流程中支持该动作的节点的登记资产，按动作（与胜出意图的
    # 话术簇）过滤；沿绑定解析并跳过完整性失败的引用（门禁前零输出）
    flow_record = manager.store.get("flow", binding.flow_ref.flow_id,
                                    binding.flow_ref.version)
    pool: list[tuple[NodeRef, dict]] = []
    for stage_binding in flow_record.get("stages", []):
        node_ref = NodeRef.model_validate(stage_binding["node_ref"])
        node_record = manager.store.get("node", node_ref.node_id,
                                        node_ref.version)
        if action not in node_record.get("actions", []):
            continue
        for ref in node_record.get("asset_refs", []):
            script_record = _load_script(manager, ref)
            if script_record is None:
                continue
            if script_record["action"] != action:
                continue
            if situation.winner is not None and \
                    script_record["cluster_id"] != situation.winner["cluster_id"]:
                continue
            pool.append((node_ref, script_record))

    chosen_node_ref, chosen, no_alternative = _select(pool, memory)

    # 候选评估列表（selected / 排除原因）
    candidates: list[dict] = []
    for node_ref, script in sorted(pool, key=lambda item: item[1]["script_id"]):
        if chosen is not None and script["script_id"] == chosen["script_id"]:
            reason = "no_alternative" if no_alternative else "selected"
        else:
            reason = _exclusion_reason(script, memory)
        candidates.append({
            "script_id": script["script_id"], "version": script["version"],
            "usage": script.get("usage", "first"),
            "profile_tags": script.get("profile_tags", ["default"]),
            "reason": reason})

    record = DecisionRecord(
        run_id=binding.run_id, stage=stage, utterance=utterance,
        action=action,
        winner_intent=situation.winner["intent_id"] if situation.winner else "",
        ignored_intents=list(situation.ignored),
        unmatched=situation.unmatched, multi_intent=situation.multi_intent,
        consecutive_unmatched=memory.consecutive_unmatched,
        candidates=candidates,
        chosen_script_ref=({
            "asset_id": chosen["script_id"], "version": chosen["version"],
            "kind": "script"} if chosen else None),
        no_alternative=no_alternative)

    # 门禁：选定话术必须经 FEAT-001 放行；无候选或拒绝 = 零可播放输出
    if chosen is not None:
        outcome = gate_output_checked(manager, GateRequest.model_validate({
            "run_id": binding.run_id,
            "node_ref": {"node_id": chosen_node_ref.node_id,
                         "version": chosen_node_ref.version},
            "script_ref": {"asset_id": chosen["script_id"],
                           "version": chosen["version"], "kind": "script"},
            "variables": _variables_for_script(
                manager, chosen, dict(variables or {})),
            "basis": f"action={action};intent={record.winner_intent or 'unmatched'}",
        }))
        record.gate = outcome
        if outcome["outcome"] == "released":
            memory.note_said(chosen["script_id"])
    else:
        record.gate = {"outcome": "denied",
                       "denial": {"code": "NO_CANDIDATE",
                                  "message": "当前动作无可用候选话术"}}
    return record


# -- 内部 --------------------------------------------------------------------


def _load_script(manager: RunManager, ref: dict) -> dict | None:
    try:
        return manager.store.get("script", ref["asset_id"], ref["version"])
    except DialogueGovernanceError:
        return None


def _stage_nodes_for_action(flow_record: dict, action: str,
                            manager: RunManager) -> list[NodeRef]:
    refs: list[NodeRef] = []
    for stage_binding in flow_record.get("stages", []):
        node_ref = NodeRef.model_validate(stage_binding["node_ref"])
        node_record = manager.store.get("node", node_ref.node_id,
                                        node_ref.version)
        if action in node_record.get("actions", []):
            refs.append(node_ref)
    return refs


def _select(pool: list[tuple[NodeRef, dict]],
            memory: RunMemory) -> tuple[NodeRef | None, dict | None, bool]:
    """四层筛选；返回 (node_ref, script_record, no_alternative)。"""
    if not pool:
        return None, None, False

    # 1) usage：该簇对本对象未说过 → first 优先；已说过 → repeat 优先
    said_any = memory.has_said_any()
    prefer_usage = "repeat" if said_any else "first"
    current = [item for item in pool if item[1].get("usage") == prefer_usage]
    if not current:
        current = list(pool)

    # 2) 画像：观测画像（不含 default）相交者优先；否则 default 兜底
    observed = set(memory.observed_tags()) - {"default"}
    if observed:
        matched = [item for item in current
                   if observed & set(item[1].get("profile_tags", []))]
        if matched:
            current = matched

    # 3) duplicate：避开上一轮所用；无备选则允许重复并标记 no_alternative
    last = memory.last_script()
    no_alternative = False
    non_dup = [item for item in current if item[1]["script_id"] != last]
    if non_dup:
        current = non_dup
    else:
        no_alternative = True

    # 4) 确定性序：script_id 字典序取首
    current.sort(key=lambda item: item[1]["script_id"])
    node_ref, script = current[0]
    return node_ref, script, no_alternative


def _exclusion_reason(script: dict, memory: RunMemory) -> str:
    """为未选中候选推导可审计排除原因（与四层筛选顺序一致）。"""
    said_any = memory.has_said_any()
    prefer_usage = "repeat" if said_any else "first"
    if script.get("usage") != prefer_usage:
        return "usage_mismatch"
    observed = set(memory.observed_tags()) - {"default"}
    if observed and not (observed & set(script.get("profile_tags", []))):
        return "profile_mismatch"
    if memory.last_script() == script["script_id"]:
        return "duplicate"
    return "low_rank"
