"""Workflow session state and Handoff serialization."""
from __future__ import annotations

import threading
from dataclasses import dataclass, field
from typing import Any

from .config import MAX_AMOUNT_MODIFICATIONS
from .money_format import format_amount_json, money_round
from .models import BankCard, CollectionPlanItem, HandoffState, Plan, WaitingConfirm
from .statuses import ResultStatus


@dataclass
class WorkflowSession:
    user_id: str
    product_id: str
    target_amount: float
    conversation_id: str
    wealth_balance: float = 0.0
    cards: list[BankCard] = field(default_factory=list)
    candidate_plans: list[Plan] = field(default_factory=list)
    selected_plan: list[CollectionPlanItem] = field(default_factory=list)
    leg_index: int = 0
    decided_legs: int = 0
    rejected_card_ids: set[str] = field(default_factory=set)
    rejection_announced: set[int] = field(default_factory=set)
    aggregated_amount: float = 0.0
    transfer_count: int = 0
    cancelled: bool = False
    result_status: str = ""
    failure_reason: str = ""
    amount_modify_count: int = 0
    needed_collection: bool = False
    guidance: list[str] = field(default_factory=list)
    page_cards: list[dict[str, Any]] = field(default_factory=list)
    emitted_cards: int = 0
    waiting: WaitingConfirm | None = None
    logs: list[str] = field(default_factory=list)

    def still_needed(self) -> float:
        return max(money_round(self.target_amount - self.wealth_balance), 0.0)

    def add_aggregated(self, amount: float) -> None:
        self.aggregated_amount = money_round(self.aggregated_amount + amount)

    def add_guidance(self, text: str) -> None:
        self.guidance.append(text)
        self.page_cards.append({"type": "guidance", "text": text})

    def extend_page_cards(self, cards: list[dict[str, Any]]) -> None:
        self.page_cards.extend(cards)

    def take_new_page_cards(self) -> list[dict[str, Any]]:
        """Return page cards produced since the previous snapshot (InteractiveWorkflowRunner cursor)."""
        if len(self.page_cards) <= self.emitted_cards:
            return []
        delta = self.page_cards[self.emitted_cards:]
        self.emitted_cards = len(self.page_cards)
        return list(delta)

    def log(self, message: str) -> None:
        self.logs.append(message)

    def build_handoff(self) -> HandoffState | None:
        if self.result_status != ResultStatus.COLLECTION_SUCCESS:
            return None
        return HandoffState(
            user_id=self.user_id,
            product_id=self.product_id,
            target_amount=self.target_amount,
            collection_success=True,
            final_wealth_balance=self.wealth_balance,
            conversation_id=self.conversation_id,
        )

    def collection_status(self) -> dict[str, Any]:
        status: dict[str, Any] = {
            "needed": self.needed_collection,
            "gapAmount": format_amount_json(
                max(self.target_amount - self.wealth_balance, 0)
                if self.needed_collection
                else 0
            ),
            "collectedAmount": format_amount_json(self.aggregated_amount),
            "finalWealthBalance": format_amount_json(self.wealth_balance),
            "transferCount": self.transfer_count,
        }
        if self.failure_reason:
            status["failureReason"] = self.failure_reason
        status["amountModifyCount"] = self.amount_modify_count
        status["maxAmountModifications"] = MAX_AMOUNT_MODIFICATIONS
        return status


class SessionStore:
    """In-memory session store for CLI/pytest.

    Production hosts should inject a durable store (Redis/DB). This reference
    implementation is process-local and uses a lock for basic thread safety.
    """

    def __init__(self) -> None:
        self._sessions: dict[str, WorkflowSession] = {}
        self._lock = threading.RLock()

    def get(self, conversation_id: str) -> WorkflowSession | None:
        with self._lock:
            return self._sessions.get(conversation_id)

    def save(self, session: WorkflowSession) -> None:
        with self._lock:
            self._sessions[session.conversation_id] = session

    def clear(self) -> None:
        with self._lock:
            self._sessions.clear()
