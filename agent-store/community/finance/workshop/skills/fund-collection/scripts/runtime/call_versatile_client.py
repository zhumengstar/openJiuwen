"""
Versatile HTTP client mock — simulates low-code account/transfer calls for CLI/pytest.

Production (Java host) should call Versatile via its host-side internal
Java HTTP client (internal component paths/class names are not in this repo).

This Python module only mocks the same HTTP+normalize pipeline for self-test.
Command mapping: resources/contracts/command-codes.md
"""
from __future__ import annotations

import importlib.util
import json
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from .config import (
    CALL_VERSATILE_INTENT_QUERY,
    CALL_VERSATILE_INTENT_TRANSFER,
    COMMAND_GET_ACCOUNT_BALANCE,
    COMMAND_GET_MYCARD_INFO,
    COMMAND_GET_MYCARD_NO,
    COMMAND_GET_MYALLCARD_INFO,
    COMMAND_QUICK_TRANSFER,
    INTENT_QUERY_ACCOUNT,
    INTENT_QUICK_TRANSFER,
    NORMALIZE_SCRIPT,
    VERSATILE_AGENT_ID,
    VERSATILE_BASE_URL,
    VERSATILE_PROJECT_ID,
    VERSATILE_QUERY_TYPE,
    VERSATILE_WORKSPACE_ID,
)
from .mock_store import MockAccountStore
from .models import BankCard
from .money_format import format_log_kv
from .paths import SKILL_ROOT
from .response_formats import (
    all_card_list_page_card,
    balance_page_card,
    bind_card_list_page_card,
    build_balance_query_response,
    build_mycard_info_response,
    build_mycard_no_response,
    build_transfer_response,
    transfer_receipt_page_card,
)
from .trace_log import TraceLogger

ROOT = SKILL_ROOT


@dataclass
class VersatileCallRecord:
    command: str
    versatile_url: str
    request_body: dict[str, Any]
    call_versatile_params: dict[str, str]
    raw_response: dict[str, Any]
    normalized: dict[str, Any]
    http_method: str = "POST"


class CallVersatileClient:
    """Simulates call_versatile → VersatileAdapter → low-code workflow (MOCK data)."""

    def __init__(
        self,
        store: MockAccountStore | None = None,
        *,
        trace: TraceLogger | None = None,
        simulate_http: bool = True,
    ):
        self._store = store or MockAccountStore()
        self._trace = trace
        self._simulate_http = simulate_http
        self._records: list[VersatileCallRecord] = []

    @property
    def records(self) -> list[VersatileCallRecord]:
        return list(self._records)

    def invoke(
        self,
        command: str,
        *,
        user_id: str,
        conversation_id: str,
        params: dict[str, Any] | None = None,
        quiet: bool = False,
    ) -> VersatileCallRecord:
        params = dict(params or {})
        intent = self._intent_for_command(command)
        request_body = {
            "intent": intent,
            "command": command,
            "userId": user_id,
            "conversationId": conversation_id,
            "params": params,
            "timestamp": datetime.now(timezone.utc).isoformat(),
        }
        query_intent = (
            CALL_VERSATILE_INTENT_QUERY
            if intent == INTENT_QUERY_ACCOUNT
            else CALL_VERSATILE_INTENT_TRANSFER
        )
        script_cmd = NORMALIZE_SCRIPT.format(command=command)
        call_params = {
            "query_description": json.dumps(request_body, ensure_ascii=False),
            "query_intent": query_intent,
            "query_response_analysis_scripts": script_cmd,
        }
        versatile_url = self._build_versatile_url(conversation_id)

        trace_echo = None if not quiet else False
        self._trace_section("CALL_VERSATILE", command, {
            "call_versatile": call_params,
            "versatile_url": versatile_url,
        }, echo=trace_echo)
        self._trace_section("VERSATILE_HTTP", command, {
            "method": "POST",
            "url": versatile_url,
            "query": {
                "type": VERSATILE_QUERY_TYPE,
                "workspace_id": VERSATILE_WORKSPACE_ID,
            },
            "headers": {"Content-Type": "application/json", "stream": "true"},
            "body": request_body,
        }, echo=trace_echo)

        raw_response = self._mock_versatile_response(command, user_id, params)
        self._trace_section("VERSATILE_RESPONSE", command, raw_response, echo=trace_echo)

        normalized = self._normalize(command, raw_response)
        self._trace_section("NORMALIZED", command, normalized, echo=trace_echo)

        record = VersatileCallRecord(
            command=command,
            versatile_url=versatile_url,
            request_body=request_body,
            call_versatile_params=call_params,
            raw_response=raw_response,
            normalized=normalized,
        )
        self._records.append(record)
        return record

    @staticmethod
    def _build_versatile_url(conversation_id: str) -> str:
        return VERSATILE_BASE_URL.format(
            project_id=VERSATILE_PROJECT_ID,
            agent_id=VERSATILE_AGENT_ID,
            conversation_id=conversation_id,
        )

    @staticmethod
    def _intent_for_command(command: str) -> str:
        if command == COMMAND_QUICK_TRANSFER:
            return INTENT_QUICK_TRANSFER
        return INTENT_QUERY_ACCOUNT

    def _mock_versatile_response(
        self, command: str, user_id: str, params: dict[str, Any]
    ) -> dict[str, Any]:
        if command == COMMAND_GET_MYCARD_NO:
            suffix4 = params.get("suffix4", "")
            full_no = self._store.resolve_full_card_no(user_id, suffix4)
            if not full_no:
                return {
                    "queryStatus": "0",
                    "failCause": "未找到尾号 0000 对应卡号",
                    "mock": True,
                }
            wa = self._store.get_wealth_account(user_id)
            label = wa["label"] if wa["suffix4"] == suffix4 else "银行卡"
            body = build_mycard_no_response(
                full_no, label=label, suffix4=suffix4,
                account_type=params.get("accountType", "WEALTH"),
            )
            return {**body, "mock": True}

        if command == COMMAND_GET_ACCOUNT_BALANCE:
            full_card_no = params.get("fullCardNo") or params.get("fromCardId", "")
            account_type = params.get("accountType", "WEALTH")
            if not full_card_no and account_type == "WEALTH":
                full_card_no = self._store.get_wealth_account(user_id)["fullCardNo"]
            balance = self._store.get_balance_by_full_card_no(user_id, full_card_no)
            wa = self._store.get_wealth_account(user_id)
            if full_card_no == wa["fullCardNo"]:
                label = wa["label"]
                sfx = wa["suffix4"]
            else:
                card = next(
                    (c for c in self._store.list_bank_cards(user_id) if c.full_card_no == full_card_no),
                    None,
                )
                label = card.label if card else "银行卡"
                sfx = card.suffix4 if card else full_card_no[-4:]
            body = build_balance_query_response(
                full_card_no, balance, label=label, suffix4=sfx,
            )
            page = balance_page_card(
                "理财账户余额" if account_type == "WEALTH" else "银行卡尾号 0000",
                balance,
            )
            return {**body, "pageData": [page], "mock": True}

        if command == COMMAND_GET_MYCARD_INFO:
            return self._mock_all_cards_response(user_id, include_bind_list_page=True)

        if command == COMMAND_GET_MYALLCARD_INFO:
            return self._mock_all_cards_response(user_id, include_bind_list_page=False)

        if command == COMMAND_QUICK_TRANSFER:
            payer = params.get("fromCardId") or params.get("fullCardNo", "")
            amount = float(params.get("amount", 0))
            payee = self._store.get_wealth_account(user_id)["fullCardNo"]
            try:
                wealth = self._store.transfer_card_to_wealth(user_id, payer, amount)
            except (RuntimeError, ValueError) as exc:
                return {
                    "queryStatus": "0",
                    "failCause": str(exc),
                    "mock": True,
                }
            body = build_transfer_response(payer, payee, amount)
            sfx = payer[-4:] if len(payer) >= 4 else payer
            page = transfer_receipt_page_card(
                sfx, amount, wealth, transfer_remit=body["transferRemit"]
            )
            return {
                **body,
                "wealthBalance": wealth,
                "pageData": [page],
                "mock": True,
            }

        return {"queryStatus": "0", "failCause": f"Unknown command: {command}", "mock": True}

    def _mock_all_cards_response(
        self, user_id: str, *, include_bind_list_page: bool
    ) -> dict[str, Any]:
        cards = self._store.list_bank_cards(user_id)
        rows = [
            {
                "cardId": c.card_id,
                "label": c.label,
                "maskedNumber": c.masked_number,
                "fullCardNo": c.full_card_no,
                "suffix4": c.suffix4,
                "balance": c.balance,
            }
            for c in cards
        ]
        body = build_mycard_info_response(rows)
        result = {**body, "mock": True}
        if include_bind_list_page:
            result["pageData"] = [bind_card_list_page_card(rows)]
        else:
            result["pageData"] = []
        return result

    def _normalize(self, command: str, raw: dict[str, Any]) -> dict[str, Any]:
        """Load scripts/normalize_result.normalize via importlib."""
        script_path = ROOT / "scripts" / "normalize_result.py"
        try:
            spec = importlib.util.spec_from_file_location(
                "fund_collection_normalize_result", script_path
            )
            if spec is None or spec.loader is None:
                raise ImportError(f"cannot load {script_path}")
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
            normalize_fn = getattr(module, "normalize")
            return normalize_fn(command, raw)
        except (ImportError, OSError, TypeError, json.JSONDecodeError, AttributeError) as exc:
            if self._trace:
                self._trace.log("NORMALIZE_WARN", str(exc))
            return {"success": False, "error": f"normalize failed: {exc}"}

    def _trace_section(
        self, phase: str, command: str, payload: Any, *, echo: bool | None = None
    ) -> None:
        if self._trace:
            summary = _trace_summary(phase, command, payload)
            self._trace.log(f"{phase}:{command}", summary, payload=payload, echo=echo)


def _trace_summary(phase: str, command: str, payload: Any) -> str:
    if phase == "CALL_VERSATILE":
        intent = (payload.get("call_versatile") or {}).get("query_intent", "")
        return f"invoke {command} intent={intent}"
    if phase == "VERSATILE_HTTP":
        body = payload.get("body") or {}
        q = payload.get("query") or {}
        params = body.get("params") or {}
        suffix = params.get("suffix4", "")
        suffix_part = f" suffix4={suffix}" if suffix else ""
        return (
            f"POST {command} user={body.get('userId')}"
            f"{suffix_part} type={q.get('type')} workspace={q.get('workspace_id')}"
        )
    if phase == "VERSATILE_RESPONSE":
        status = payload.get("queryStatus", "?")
        extra = ""
        if command == COMMAND_GET_ACCOUNT_BALANCE and payload.get("bankCardBalanceList"):
            cbl = payload["bankCardBalanceList"][0].get("currencyBalanceList") or []
            if cbl:
                extra = f" {format_log_kv('balance', cbl[0].get('balance'))}"
        if command == COMMAND_GET_MYALLCARD_INFO and payload.get("bankCardBalanceList"):
            nums = [
                (e.get("_meta") or {}).get("suffix4") or (e.get("bankCardNumber") or "")[-4:]
                for e in payload["bankCardBalanceList"]
            ]
            extra = f" cards={','.join(nums)}"
        if command == COMMAND_QUICK_TRANSFER:
            remit = payload.get("transferRemit") or {}
            extra = f" transferStatus={remit.get('transferStatus')}"
        return f"response queryStatus={status}{extra}"
    if phase == "NORMALIZED":
        if isinstance(payload, dict):
            from .pan import mask_pan

            money_keys = {"balance", "amount", "wealthBalance", "targetAmount"}
            keys = [
                k for k in ("success", "balance", "fullCardNo", "transferStatus", "amount")
                if k in payload
            ]
            if keys:
                parts = []
                for k in keys:
                    if k in money_keys:
                        parts.append(format_log_kv(k, payload[k]))
                    elif k == "fullCardNo":
                        parts.append(f"{k}={mask_pan(str(payload[k] or ''))}")
                    else:
                        parts.append(f"{k}={payload[k]}")
                return "normalized " + " ".join(parts)
        return "normalized"
    return phase


def cards_from_normalized(normalized: dict[str, Any]) -> list[BankCard]:
    cards: list[BankCard] = []
    for raw in normalized.get("cards") or []:
        cards.append(BankCard.from_demo(raw))
    return cards
