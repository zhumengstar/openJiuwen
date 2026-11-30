"""严格模式：模型识别语义，明确节点及必要条件控制转移。"""

from __future__ import annotations

from .autonomous_strategy import understand_turn, apply_understanding
from .session_models import DialogueSession


def strict_decision(
    session: DialogueSession, utterance: str, turn_id: str, model=None
) -> dict:
    decision, receipt = understand_turn(session, utterance, turn_id, model)
    apply_understanding(session, decision)
    return {
        "action": session.current_node,
        "basis": decision.basis,
        "interrupt": decision.interruption is not None,
        "model_receipt": receipt,
    }
