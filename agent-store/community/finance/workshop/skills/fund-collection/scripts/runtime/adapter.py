"""Backend adapter — all account ops through call_versatile (MOCK + full trace)."""
from __future__ import annotations

from abc import ABC, abstractmethod
from typing import Any

from .call_versatile_client import CallVersatileClient, VersatileCallRecord
from .config import (
    COMMAND_GET_ACCOUNT_BALANCE,
    COMMAND_GET_MYALLCARD_INFO,
    COMMAND_GET_MYCARD_NO,
    COMMAND_QUICK_TRANSFER,
)
from .mock_store import MockAccountStore
from .models import BankCard
from .money_format import format_log_kv, format_money_yuan, money_round
from .pan import mask_pan
from .response_formats import (
    balance_page_card,
    build_transfer_response,
    guidance_page_card,
    transfer_receipt_page_card,
)
from .trace_log import TraceLogger


class AccountAdapter(ABC):

    @staticmethod
    @abstractmethod
    def query_wealth_balance(user_id: str, conversation_id: str) -> dict[str, Any]:
        ...

    @staticmethod
    @abstractmethod
    def fetch_all_cards_with_balances(
        user_id: str, conversation_id: str
    ) -> tuple[list[BankCard], list[dict[str, Any]]]:
        ...

    @staticmethod
    @abstractmethod
    def transfer_to_wealth(
        user_id: str, conversation_id: str, full_card_no: str, amount: float,
        *, idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        ...

    @staticmethod
    @abstractmethod
    def get_current_cards(user_id: str) -> list[BankCard]:
        ...

    @staticmethod
    @abstractmethod
    def get_wealth_balance(user_id: str) -> float:
        ...

    @staticmethod
    @abstractmethod
    def get_call_records() -> list[VersatileCallRecord]:
        ...


class VersatileMockAdapter(AccountAdapter):

    def __init__(
        self,
        store: MockAccountStore | None = None,
        *,
        trace: TraceLogger | None = None,
    ):
        self._store = store or MockAccountStore()
        self._client = CallVersatileClient(self._store, trace=trace)
        self._trace = trace

    def query_wealth_balance(self, user_id: str, conversation_id: str) -> dict[str, Any]:
        """GET_MYCARD_NO(理财尾号) → GET_ACCOUNT_BALANCE(完整卡号)。"""
        wa = self._store.get_wealth_account(user_id)
        page_cards: list[dict[str, Any]] = [
            guidance_page_card("正在查询您理财账户余额，请稍等"),
        ]

        no_record = self._client.invoke(
            COMMAND_GET_MYCARD_NO,
            user_id=user_id,
            conversation_id=conversation_id,
            params={"accountType": "WEALTH", "suffix4": wa["suffix4"]},
        )
        full_card_no = no_record.normalized.get("fullCardNo")
        if not full_card_no:
            return {
                "success": False,
                "balance": 0.0,
                "pageCards": page_cards,
                "failCause": no_record.normalized.get("failCause", "卡号解析失败"),
            }

        bal_record = self._client.invoke(
            COMMAND_GET_ACCOUNT_BALANCE,
            user_id=user_id,
            conversation_id=conversation_id,
            params={
                "accountType": "WEALTH",
                "fullCardNo": full_card_no,
                "suffix4": wa["suffix4"],
            },
        )
        balance = float(bal_record.normalized.get("balance", 0))
        for p in bal_record.raw_response.get("pageData") or []:
            page_cards.append(p)

        if self._trace:
            self._trace.log(
                "ADAPTER",
                f"GET_MYCARD_NO suffix4={wa['suffix4']} → full={mask_pan(full_card_no)} "
                f"→ {format_log_kv('balance', balance)}",
            )
        return {
            "success": True,
            "balance": balance,
            "fullCardNo": full_card_no,
            "pageCards": page_cards,
            "rawBalanceResponse": bal_record.raw_response,
        }

    def fetch_all_cards_with_balances(
        self, user_id: str, conversation_id: str
    ) -> tuple[list[BankCard], list[dict[str, Any]]]:
        """GET_MYALLCARD_INFO（列卡号）→ 逐卡 GET_ACCOUNT_BALANCE（静默落盘）。"""
        list_record = self._client.invoke(
            COMMAND_GET_MYALLCARD_INFO,
            user_id=user_id,
            conversation_id=conversation_id,
            params={},
        )
        page_cards = list(list_record.raw_response.get("pageData") or [])

        cards = self._store.list_bank_cards(user_id)
        balance_parts: list[str] = []
        for card in cards:
            bal_record = self._client.invoke(
                COMMAND_GET_ACCOUNT_BALANCE,
                user_id=user_id,
                conversation_id=conversation_id,
                params={
                    "accountType": "CARD",
                    "fullCardNo": card.full_card_no,
                    "suffix4": card.suffix4,
                },
                quiet=True,
            )
            card.balance = float(bal_record.normalized.get("balance", card.balance))
            balance_parts.append(
                f"{card.label}/尾号{card.suffix4}={format_money_yuan(card.balance)}"
            )

        if self._trace:
            card_nums = ", ".join(mask_pan(c.full_card_no) for c in cards)
            self._trace.log(
                "ADAPTER",
                f"GET_MYALLCARD_INFO {len(cards)}张 [{card_nums}] → 查余额: {'; '.join(balance_parts)}",
            )
        return cards, page_cards

    def transfer_to_wealth(
        self,
        user_id: str,
        conversation_id: str,
        full_card_no: str,
        amount: float,
        *,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        payee = self._store.get_wealth_account(user_id)["fullCardNo"]
        params: dict[str, Any] = {
            "fromCardId": full_card_no,
            "toCardId": payee,
            "amount": amount,
        }
        if idempotency_key:
            params["idempotencyKey"] = idempotency_key
        try:
            record = self._client.invoke(
                COMMAND_QUICK_TRANSFER,
                user_id=user_id,
                conversation_id=conversation_id,
                params=params,
            )
        except (RuntimeError, ValueError, KeyError) as exc:
            return {
                "success": False,
                "wealthBalance": self._store.get_wealth_balance(user_id),
                "failCause": str(exc),
                "pageCards": [],
            }
        norm = record.normalized
        page_cards = list(record.raw_response.get("pageData") or [])
        wealth = record.raw_response.get("wealthBalance")
        if wealth is None:
            wealth = self._store.get_wealth_balance(user_id)
        return {
            "success": bool(norm.get("success", True)),
            "wealthBalance": money_round(float(wealth)),
            "transferStatus": norm.get("transferStatus"),
            "pageCards": page_cards,
            "rawResponse": record.raw_response,
        }

    def get_call_records(self) -> list[VersatileCallRecord]:
        return self._client.records

    def get_current_cards(self, user_id: str) -> list[BankCard]:
        return self._store.list_bank_cards(user_id)

    def get_wealth_balance(self, user_id: str) -> float:
        return self._store.get_wealth_balance(user_id)


class MockAdapter(AccountAdapter):
    """Fast path for unit tests — no Versatile trace."""

    def __init__(self, store: MockAccountStore | None = None) -> None:
        self._store = store or MockAccountStore()

    def query_wealth_balance(self, user_id: str, conversation_id: str) -> dict[str, Any]:
        balance = self._store.get_wealth_balance(user_id)
        wa = self._store.get_wealth_account(user_id)
        return {
            "success": True,
            "balance": balance,
            "fullCardNo": wa["fullCardNo"],
            "pageCards": [
                guidance_page_card("正在查询您理财账户余额，请稍等"),
                balance_page_card("理财账户余额", balance),
            ],
        }

    def fetch_all_cards_with_balances(
        self, user_id: str, conversation_id: str
    ) -> tuple[list[BankCard], list[dict[str, Any]]]:
        cards = self._store.list_bank_cards(user_id)
        return cards, []

    def transfer_to_wealth(
        self, user_id: str, conversation_id: str, full_card_no: str, amount: float,
        *, idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        try:
            wealth = self._store.transfer_card_to_wealth(user_id, full_card_no, amount)
        except (RuntimeError, ValueError, KeyError) as exc:
            return {
                "success": False,
                "wealthBalance": self._store.get_wealth_balance(user_id),
                "failCause": str(exc),
                "pageCards": [],
            }
        payee = self._store.get_wealth_account(user_id)["fullCardNo"]
        sfx = full_card_no[-4:] if len(full_card_no) >= 4 else full_card_no
        remit_body = build_transfer_response(full_card_no, payee, amount)
        return {
            "success": True,
            "wealthBalance": money_round(wealth),
            "pageCards": [
                transfer_receipt_page_card(
                    sfx, amount, wealth, transfer_remit=remit_body["transferRemit"]
                )
            ],
        }

    @staticmethod
    def get_call_records() -> list[VersatileCallRecord]:
        return []

    def get_current_cards(self, user_id: str) -> list[BankCard]:
        return self._store.list_bank_cards(user_id)

    def get_wealth_balance(self, user_id: str) -> float:
        return self._store.get_wealth_balance(user_id)


VersatileAdapter = VersatileMockAdapter
