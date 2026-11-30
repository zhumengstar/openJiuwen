"""模型理解客户语义，结构校验与状态提交由程序负责。"""

from __future__ import annotations

import json
from typing import Literal
from pydantic import BaseModel, ConfigDict, Field, ValidationError, StrictBool

from .model_port import ModelFailure
from .session_models import DialogueSession, remember, refresh_progress, withdraw

FactKey = Literal["identity", "consent", "plan_time", "plan_confirmed", "callback_time"]


class ProposedFact(BaseModel):
    model_config = ConfigDict(extra="forbid")
    key: FactKey
    value: str = Field(min_length=1, max_length=200)
    source_ref: str
    quote: str = Field(min_length=1, max_length=1000)


class Retraction(BaseModel):
    model_config = ConfigDict(extra="forbid")
    fact_id: str
    source_ref: str
    quote: str = Field(min_length=1, max_length=1000)


class Interruption(BaseModel):
    model_config = ConfigDict(extra="forbid")
    kind: Literal["wrong_person", "complaint", "refused", "end"]
    source_ref: str
    quote: str = Field(min_length=1, max_length=1000)


class ModelDecision(BaseModel):
    model_config = ConfigDict(extra="forbid")
    reply: str = Field(min_length=1, max_length=1200)
    action: Literal["clarify", "collect", "confirm", "respond", "complete"]
    basis: str = Field(min_length=1, max_length=240)
    facts: list[ProposedFact] = Field(default_factory=list, max_length=20)
    retractions: list[Retraction] = Field(default_factory=list, max_length=20)
    interruption: Interruption | None = None


class SemanticAudit(BaseModel):
    model_config = ConfigDict(extra="forbid")
    supported: StrictBool
    reason: str = Field(min_length=1, max_length=240)


SYSTEM = """你是银行外呼网页仿真的对话理解与决策模型，只使用合成资料。
根据完整对话判断客户本轮的真实意图。理解否定、假设、引用、反问、撤回、更正和含糊表达，不按关键词判定。
mode=strict 有明确对话节点；你识别客户信息及转移条件，最终节点和审核话术由程序控制。
mode=autonomous 围绕目标自由选择下一动作和表达，不要求按SOP逐节点推进。SOP仅作参考。
身份和沟通意愿未确认时先确认，不披露欠款金额或账户信息。
禁止承诺减免、保证结果、声称已执行真实业务。尊重真实拒绝、非本人、投诉和结束。
只输出JSON：reply, action, basis, facts, retractions, interruption。
reply是本轮可说的回复；严格模式也填写，但程序会选用对应审核话术。
action取clarify/collect/confirm/respond/complete；basis为简短业务依据，不写隐藏推理。
facts每项严格含key,value,source_ref,quote。quote逐字摘自客户发言，source_ref对应customer-N。
可用key：identity(值本人)、consent(值同意)、plan_time(客户明确表达的处理时间)、
plan_confirmed(值已确认)、callback_time(客户联系偏好)。时间value必须在quote里。
计划不是已确认承诺。简短肯定须结合上一轮所问事项；不得用助手回复作为客户证据。
retractions每项含fact_id,source_ref,quote，指向应失效的现有事实。
客户取消、否定或表示原计划不行时，撤回原计划；程序同时撤回依赖确认。
“不要取消/不是要撤回”保留原事实。改期后旧确认不再有效。联系时间与处理计划分开。
撤回不能仅靠省略facts表达；必须明确提出retractions。没有新日期也能撤回。
retractions.fact_id只能取输入facts中valid=true记录的fact_id（如fact-3），不能填plan_time等字段名；原来没有计划则retractions为空，不创建待撤回事实。
interruption为null或{kind,source_ref,quote}，kind取wrong_person/complaint/refused/end。
只有本轮明确实际中断意图才填写；假设、引用、否定中断意愿时不结束，如“不想结束通话”。
不得恢复已失效的历史事实；如客户重新明确安排相同时间，用当前轮的新证据。
如信息不明，应澄清；不得编造日期、身份或目标完成。"""

AUDIT_SYSTEM = """你是独立语义核验器。根据完整客户原话、历史、当前有效事实和候选决策核验。
只输出JSON：supported(bool), reason(简短业务理由，不输出隐藏推理)。
核查每一项facts是否真正由所引客户表达支持，而非仅关键词共现；检查原句完整的否定、假设、拟定、引用语境。
规范化identity=本人/consent=同意/plan_confirmed=已确认须有对应真实表达，简短肯定要结合上一轮问题。
检查遗漏：若客户明确撤销有效事实、否认旧计划或表示原时间不行，retractions必须处理；否定取消意愿不得撤回。
检查interruption是否真实请求而非假设/提问/否定/引用；真实拒绝、非本人、投诉或结束不可遗漏。
新计划不能自动当成已确认；联系偏好不能代替处理计划。助手语句不能作客户事实证据。
自主回复不能承诺未执行的业务、虚构事实或泄漏未确认身份前的敏感信息。
严格模式reply不会对客输出，不核验其措辞；仍核验事实、撤回、中断是否完整正确。
只有候选所有事实、撤回与中断均符合完整原文时supported=true。只输出supported和reason两个字段，不添加type等元数据。"""


def combined_receipt(receipts: list[dict]) -> dict:
    """保留理解/核验各次真实调用及总成本，失败也记已发生调用。"""
    usage = {}
    for item in receipts:
        for key, value in (item.get("usage") or {}).items():
            if isinstance(value, (int, float)) and not isinstance(value, bool):
                usage[key] = usage.get(key, 0) + value
    return {
        "calls": sum(item.get("calls", 1) for item in receipts),
        "status": "failed"
        if any(item.get("status") == "failed" for item in receipts)
        else "complete",
        "requested_model": receipts[0].get("requested_model") if receipts else None,
        "actual_model": receipts[0].get("actual_model") if receipts else None,
        "elapsed_ms": round(sum(item.get("elapsed_ms", 0) for item in receipts), 2),
        "usage": usage,
        "stages": receipts,
    }


def validate_links(session, decision, customers, utterance, turn_id):
    """核对来源/ID/结构；语句的真实含义交由模型核验。"""
    if len({f.key for f in decision.facts}) != len(decision.facts):
        raise ValueError("model-duplicate-fact")
    for fact in decision.facts:
        source = customers.get(fact.source_ref, "")
        if not source or fact.quote not in source:
            raise ValueError("model-evidence-invalid")
        if fact.key in {"plan_time", "callback_time"} and fact.value not in fact.quote:
            raise ValueError("model-value-not-in-evidence")
        normalized = {
            "identity": "本人",
            "consent": "同意",
            "plan_confirmed": "已确认",
        }
        if fact.key in normalized and fact.value != normalized[fact.key]:
            raise ValueError("model-value-invalid")
        old = session.active_facts().get(fact.key)
        source_order = list(customers)
        if old and source_order.index(fact.source_ref) < source_order.index(
            old.source_ref
        ):
            raise ValueError("model-stale-fact")
        if any(
            f.key == fact.key and f.source_ref == fact.source_ref and not f.valid
            for f in session.facts
        ):
            raise ValueError("model-stale-fact")
        if fact.key == "plan_confirmed" and fact.source_ref != turn_id:
            raise ValueError("model-confirmation-stale")
    active = {f.fact_id: f for f in session.facts if f.valid}
    if len({f.fact_id for f in decision.retractions}) != len(decision.retractions):
        raise ValueError("model-duplicate-retraction")
    for item in decision.retractions:
        if (
            item.fact_id not in active
            or item.source_ref != turn_id
            or item.quote not in utterance
        ):
            raise ValueError("model-retraction-invalid")
    event = decision.interruption
    if event and (event.source_ref != turn_id or event.quote not in utterance):
        raise ValueError("model-interruption-invalid")
    retracted_keys = {active[r.fact_id].key for r in decision.retractions}
    for fact in decision.facts:
        if fact.key in retracted_keys and fact.source_ref != turn_id:
            raise ValueError("model-stale-fact")


def understand_turn(
    session: DialogueSession, utterance: str, turn_id: str, model
) -> tuple[ModelDecision, dict]:
    """完整原文理解→结构检查→语义核验；最多一次有反馈的修订，不改会话。"""
    if model is None:
        raise ValueError("dialogue-model-not-configured")
    customers = {t.turn_id: t.utterance for t in session.turns}
    customers[turn_id] = utterance
    context = {
        "mode": session.mode,
        "scenario": session.scenario_snapshot["title"],
        "sop": session.scenario_snapshot["sop"],
        "goals": [g.model_dump() for g in session.goals],
        "current_node": session.current_node,
        "facts": [f.model_dump() for f in session.facts],
        "history": [
            {"source_ref": t.turn_id, "customer": t.utterance, "assistant": t.reply}
            for t in session.turns[-16:]
        ],
        "current_customer": {"source_ref": turn_id, "text": utterance},
    }

    context["active_fact_ids"] = [f.fact_id for f in session.facts if f.valid]
    receipts, feedback, code = [], None, "model-output-invalid"
    stage = "understanding"
    for attempt in range(2):
        try:
            stage = "understanding"
            payload = (
                {"dialogue": context, "revision_feedback": feedback}
                if feedback
                else context
            )
            result, receipt = model.complete(
                [
                    {
                        "role": "system",
                        "content": SYSTEM
                        + "\n严格返回以下JSON Schema的实例："
                        + json.dumps(
                            ModelDecision.model_json_schema(), ensure_ascii=False
                        ),
                    },
                    {
                        "role": "user",
                        "content": json.dumps(payload, ensure_ascii=False),
                    },
                ]
            )
            receipts.append({**receipt, "stage": stage, "attempt": attempt + 1})
            decision = ModelDecision.model_validate(result)
            validate_links(session, decision, customers, utterance, turn_id)
            stage = "semantic_audit"
            verdict, receipt = model.complete(
                [
                    {
                        "role": "system",
                        "content": AUDIT_SYSTEM
                        + "\n输出Schema："
                        + json.dumps(
                            SemanticAudit.model_json_schema(), ensure_ascii=False
                        ),
                    },
                    {
                        "role": "user",
                        "content": json.dumps(
                            {"context": context, "candidate": decision.model_dump()},
                            ensure_ascii=False,
                        ),
                    },
                ]
            )
            receipts.append({**receipt, "stage": stage, "attempt": attempt + 1})
            audit = SemanticAudit.model_validate(verdict)
            receipts[-1]["semantic_supported"] = audit.supported
            if audit.supported:
                return decision, combined_receipt(receipts)
            code = "model-semantics-unverified"
            feedback = {
                "candidate": decision.model_dump(),
                "semantic_review": audit.reason,
                "instruction": "根据完整原文修订候选，核查否定、撤回、事实遗漏；不可伪造依据。",
            }
        except ModelFailure as exc:
            receipts.append({**exc.receipt, "stage": stage, "attempt": attempt + 1})
            raise ModelFailure(str(exc), combined_receipt(receipts)) from None
        except (ValueError, TypeError) as exc:
            code = str(exc) if str(exc).startswith("model-") else "model-output-invalid"
            errors = (
                [{"field": list(e["loc"]), "error": e["msg"]} for e in exc.errors()]
                if isinstance(exc, ValidationError)
                else code
            )
            feedback = {
                "candidate": result,
                "validation_errors": errors,
                "instruction": "修订输出结构及引用；fact_id必须来自active_fact_ids，无旧事实不得撤回。按Schema只输出实例，不添加type元字段。",
            }
    receipt = combined_receipt(receipts)
    receipt["status"] = "failed"
    raise ModelFailure(code, receipt)


def apply_understanding(session: DialogueSession, decision: ModelDecision) -> None:
    for item in decision.retractions:
        old = next(f for f in session.facts if f.fact_id == item.fact_id)
        withdraw(session, old.key)
    for fact in sorted(decision.facts, key=lambda f: f.key == "plan_confirmed"):
        remember(session, fact.key, fact.value, fact.source_ref, fact.quote)
    refresh_progress(session)
    if decision.interruption:
        session.status = "ended"
        session.current_node = decision.interruption.kind


def autonomous_decision(
    session: DialogueSession, utterance: str, turn_id: str, model
) -> dict:
    decision, receipt = understand_turn(session, utterance, turn_id, model)
    # 在副本上核算完成条件；未通过整批校验不能留下部分事实。
    candidate = session.model_copy(deep=True)
    apply_understanding(candidate, decision)
    if (
        not decision.interruption
        and decision.action == "complete"
        and candidate.status != "complete"
    ):
        receipt["status"] = "failed"
        raise ModelFailure("model-completion-unsubstantiated", receipt)
    if not decision.interruption and candidate.status != "complete":
        candidate.current_node = decision.action
    session.facts, session.goals, session.gaps = (
        candidate.facts,
        candidate.goals,
        candidate.gaps,
    )
    session.status, session.current_node = candidate.status, candidate.current_node
    return {
        "reply": decision.reply,
        "action": decision.interruption.kind
        if decision.interruption
        else decision.action,
        "basis": decision.basis,
        "interrupt": decision.interruption is not None,
        "model_receipt": receipt,
    }
