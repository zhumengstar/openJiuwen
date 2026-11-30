"""Shared data models for fund-collection."""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

from .money_format import format_amount_json


@dataclass
class BankCard:
    card_id: str
    full_card_no: str
    masked_number: str
    label: str
    balance: float
    suffix4: str = ""

    @staticmethod
    def from_demo(raw: dict[str, Any]) -> "BankCard":
        suffix4 = raw.get("suffix4", "")
        masked = raw.get("maskedNumber") or "0000 **** **** 0000"
        full_no = raw.get("fullCardNo") or f"000000******{suffix4}"
        return BankCard(
            card_id=raw["cardId"],
            full_card_no=full_no,
            masked_number=masked,
            label=raw["label"],
            balance=float(raw["balance"]),
            suffix4=suffix4,
        )


@dataclass
class CollectionPlanItem:
    card_id: str
    masked_number: str
    label: str
    full_card_no: str
    amount: float


@dataclass
class Plan:
    plan_id: str
    title: str
    recommended: bool
    summary: str
    items: list[CollectionPlanItem]

    def to_view(self) -> dict[str, Any]:
        return {
            "planId": self.plan_id,
            "title": self.title,
            "recommended": self.recommended,
            "summary": self.summary,
            "transferCount": len(self.items),
            "items": [
                {
                    "label": it.label,
                    "maskedNumber": it.masked_number,
                    "amount": it.amount,
                }
                for it in self.items
            ],
        }


@dataclass
class HandoffState:
    user_id: str
    product_id: str
    target_amount: float
    collection_success: bool
    final_wealth_balance: float
    conversation_id: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "userId": self.user_id,
            "productId": self.product_id,
            "targetAmount": format_amount_json(self.target_amount),
            "collectionSuccess": self.collection_success,
            "finalWealthBalance": format_amount_json(self.final_wealth_balance),
            "conversationId": self.conversation_id,
        }


@dataclass
class WaitingConfirm:
    node_id: str
    confirm_type: str
    guidance_text: str
    plans: list[dict[str, Any]] = field(default_factory=list)
    interact: dict[str, Any] | None = None

    def to_card(self) -> dict[str, Any]:
        card: dict[str, Any] = {
            "nodeId": self.node_id,
            "confirmType": self.confirm_type,
            "guidanceText": self.guidance_text,
        }
        if self.plans:
            card["plans"] = self.plans
        return card
