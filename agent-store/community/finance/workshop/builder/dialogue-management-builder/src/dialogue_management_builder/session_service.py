"""单活 v2 会话命令入口：工作流执行、门禁和原子提交。"""

from __future__ import annotations

import copy
import re
import threading
import time
from uuid import uuid4

from .business_guard import validate_reply
from .dialogue_workflow import run_dialogue_workflow
from .scenario_loader import approved_reply
from .session_models import DialogueSession, SessionConflict, Turn, refresh_progress
from .session_store import SessionStore, request_digest
from .strict_strategy import strict_decision


class SessionService:
    def __init__(self, store: SessionStore, scenarios: dict[str, dict], model=None):
        self.store, self.scenarios, self.model = store, scenarios, model
        self._locks: dict[str, threading.Lock] = {}
        self._guard = threading.Lock()

    def create(self, scenario_id: str, mode: str) -> dict:
        if mode not in {"strict", "autonomous"}:
            raise ValueError("invalid-mode")
        if scenario_id not in self.scenarios:
            raise KeyError("scenario-not-found")
        session = DialogueSession(
            session_id="call-" + uuid4().hex[:16],
            mode=mode,
            scenario_snapshot=copy.deepcopy(self.scenarios[scenario_id]),
        )
        refresh_progress(session)
        session.opening, _ = approved_reply(
            session.scenario_snapshot, session.session_id, "identity"
        )
        self.store.create(session)
        return session.model_dump(mode="json")

    def turn(
        self, session_id: str, operation_id: str, expected_revision: int, utterance: str
    ) -> dict:
        if not re.fullmatch(r"[A-Za-z0-9_-]{3,128}", operation_id):
            raise ValueError("invalid-operation-id")
        if (
            isinstance(expected_revision, bool)
            or not isinstance(expected_revision, int)
            or expected_revision < 0
        ):
            raise ValueError("invalid-revision")
        if not isinstance(utterance, str) or not 1 <= len(utterance.strip()) <= 4000:
            raise ValueError("invalid-utterance")
        digest = request_digest(expected_revision, utterance)
        with self._guard:
            lock = self._locks.setdefault(session_id, threading.Lock())
        with lock:
            saved = self.store.replay(session_id, operation_id, digest)
            if saved is not None:
                return saved
            old = self.store.get(session_id)
            if old.revision != expected_revision:
                raise SessionConflict("stale-revision")
            if old.status in {"complete", "ended"}:
                raise SessionConflict("session-ended-create-new")
            candidate = old.model_copy(deep=True)
            turn_id = f"customer-{len(old.turns) + 1}"
            start = time.perf_counter()
            turn = Turn(
                turn_id=turn_id, utterance=utterance, from_node=old.current_node
            )

            def guard(state):
                if self.model is None:
                    raise ValueError("dialogue-model-not-configured")
                return state

            def decide(state):
                if candidate.mode == "strict":
                    state.update(
                        strict_decision(candidate, utterance, turn_id, self.model)
                    )
                else:
                    state.update(self._autonomous(candidate, utterance, turn_id))
                turn.model_receipt = state.get("model_receipt")
                return state

            def output(state):
                if candidate.mode == "strict" or state.get("interrupt"):
                    state["reply"], state["asset_ref"] = approved_reply(
                        candidate.scenario_snapshot, session_id, state["action"]
                    )
                validate_reply(
                    state["reply"],
                    candidate.scenario_snapshot,
                    "identity" in candidate.active_facts(),
                )
                return state

            try:
                result = run_dialogue_workflow(
                    [
                        ("business_guard", guard),
                        ("mode_decision", decide),
                        ("output_validation", output),
                    ],
                    {"nodes": [], "timings": []},
                )
                turn.reply = result["reply"]
                turn.action, turn.basis = result["action"], result["basis"]
                turn.nodes, turn.timings = result["nodes"], result["timings"]
                turn.asset_ref = result.get("asset_ref")
                turn.model_receipt = result.get("model_receipt")
                turn.to_node = candidate.current_node
                candidate.last_error = None
            except Exception as exc:
                # 理解或校验失败时整批不提交，不猜测客户撤回/中断意图。
                candidate = old.model_copy(deep=True)
                turn.model_receipt = getattr(exc, "receipt", None) or turn.model_receipt
                turn.nodes = getattr(exc, "nodes", [])
                turn.timings = getattr(exc, "timings", [])
                # 不把 SDK、网络报错中的地址/凭据/路径泄漏给页面。
                code = (
                    str(exc)
                    if isinstance(exc, ValueError)
                    and re.fullmatch(r"[a-z][a-z0-9-]{2,80}", str(exc))
                    else "workflow-unavailable"
                )
                turn.error = code
                turn.reply = (
                    "本轮未能完成理解或校验，状态尚未更新。请稍后重试，或新建演练。"
                )
                turn.action, turn.basis, turn.to_node = (
                    "retry",
                    "本轮语义增量未通过完整校验，保留上轮状态，不继续流程。",
                    candidate.current_node,
                )
                candidate.last_error = code
            turn.elapsed_ms = round((time.perf_counter() - start) * 1000, 2)
            candidate.turns.append(turn)
            candidate.revision = expected_revision + 1
            return self.store.commit(candidate, expected_revision, operation_id, digest)

    def _autonomous(self, candidate, utterance, turn_id):
        from .autonomous_strategy import autonomous_decision

        return autonomous_decision(candidate, utterance, turn_id, self.model)
