"""In-memory mock account store backed by resources/data/demo-users.json."""
from __future__ import annotations

import copy
import json
from pathlib import Path
from typing import Any

from .models import BankCard
from .paths import SKILL_ROOT

DEMO_USERS_PATH = SKILL_ROOT / "resources" / "data" / "demo-users.json"


class MockAccountStore:

    def __init__(self, users_path: Path | None = None):
        self._users: dict[str, dict[str, Any]] = {}
        self._load(users_path or DEMO_USERS_PATH)

    def _load(self, path: Path) -> None:
        with path.open(encoding="utf-8") as f:
            data = json.load(f)
        for raw in data.get("users", []):
            self.reset_user(
                raw["userId"],
                float(raw["wealthBalance"]),
                raw.get("cards", []),
                raw.get("wealthAccount"),
            )

    def reset_user(
        self,
        user_id: str,
        wealth_balance: float,
        cards_raw: list[dict],
        wealth_account: dict | None = None,
    ) -> None:
        cards: dict[str, BankCard] = {}
        for raw in cards_raw:
            card = BankCard.from_demo(raw)
            cards[card.card_id] = card
        wa = wealth_account or {}
        self._users[user_id] = {
            "wealthBalance": wealth_balance,
            "wealthAccount": {
                "suffix4": wa.get("suffix4", "0000"),
                "fullCardNo": wa.get("fullCardNo", "00000000****0000000"),
                "label": wa.get("label", "理财账户"),
            },
            "cards": cards,
        }

    def get_wealth_account(self, user_id: str) -> dict[str, Any]:
        return dict(self._require(user_id)["wealthAccount"])

    def resolve_full_card_no(self, user_id: str, suffix4: str) -> str | None:
        user = self._require(user_id)
        wa = user["wealthAccount"]
        if wa["suffix4"] == suffix4:
            return wa["fullCardNo"]
        for card in user["cards"].values():
            if card.suffix4 == suffix4:
                return card.full_card_no
        return None

    def get_wealth_balance(self, user_id: str) -> float:
        return self._require(user_id)["wealthBalance"]

    def get_balance_by_full_card_no(self, user_id: str, full_card_no: str) -> float:
        user = self._require(user_id)
        if user["wealthAccount"]["fullCardNo"] == full_card_no:
            return user["wealthBalance"]
        return self._find_by_full_no(user, full_card_no).balance

    def list_bank_cards(self, user_id: str) -> list[BankCard]:
        cards = self._require(user_id)["cards"]
        return [copy.copy(c) for c in cards.values()]

    def transfer_card_to_wealth(self, user_id: str, full_card_no: str, amount: float) -> float:
        if amount <= 0:
            raise ValueError("Transfer amount must be positive")
        user = self._require(user_id)
        card = self._find_by_full_no(user, full_card_no)
        if card.balance < amount:
            raise RuntimeError("Insufficient card balance")
        card.balance -= amount
        user["wealthBalance"] += amount
        return user["wealthBalance"]

    @staticmethod
    def _find_by_full_no(user: dict, full_card_no: str) -> BankCard:
        for card in user["cards"].values():
            if card.full_card_no == full_card_no:
                return card
        raise ValueError(f"Unknown card: {full_card_no}")

    def _require(self, user_id: str) -> dict[str, Any]:
        user = self._users.get(user_id)
        if user is None:
            raise KeyError(f"Unknown user: {user_id}")
        return user
