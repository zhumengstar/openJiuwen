"""Standard low-code response bodies (aligned with 资金归集SKILL开发需求 §6.5)."""
from __future__ import annotations

from typing import Any

from .money_format import format_money_plain, format_money_yuan


def _money_str(amount: float) -> str:
    return format_money_plain(amount)


def _display_balance(amount: float) -> str:
    return format_money_yuan(amount)


def build_bank_card_balance_entry(
    full_card_no: str,
    balance: float,
    *,
    label: str = "",
    suffix4: str = "",
) -> dict[str, Any]:
    sfx = suffix4 or full_card_no[-4:]
    return {
        "bankCardNumber": full_card_no,
        "mediumStatus": "0",
        "currencyBalanceList": [
            {
                "currencyCode": "001",
                "currencyName": "人民币",
                "balance": _money_str(balance),
            }
        ],
        "_meta": {"cardLabel": label, "suffix4": sfx},
    }


def build_balance_query_response(
    full_card_no: str,
    balance: float,
    *,
    label: str,
    suffix4: str = "",
) -> dict[str, Any]:
    sfx = suffix4 or full_card_no[-4:]
    entry = build_bank_card_balance_entry(full_card_no, balance, label=label, suffix4=sfx)
    return {
        "bankCardBalanceList": [entry],
        "responseData": [
            {
                "cardLabel": label,
                "suffix4": sfx,
                "displayBalance": _display_balance(balance),
            }
        ],
        "queryStatus": "1",
        "failCause": "",
    }


def build_mycard_no_response(
    full_card_no: str,
    *,
    label: str = "理财账户",
    suffix4: str = "",
    account_type: str = "WEALTH",
) -> dict[str, Any]:
    sfx = suffix4 or full_card_no[-4:]
    masked = "0000 **** **** 0000"
    return {
        "bankCardNumber": full_card_no,
        "maskedNumber": masked,
        "suffix4": sfx,
        "accountType": account_type,
        "cardLabel": label,
        "queryStatus": "1",
        "failCause": "",
    }


def build_mycard_info_response(cards: list[dict[str, Any]]) -> dict[str, Any]:
    bank_list = []
    response_data = []
    for c in cards:
        full_no = c["fullCardNo"]
        bal = float(c.get("balance", 0))
        label = c.get("label", "")
        sfx = c.get("suffix4", full_no[-4:])
        bank_list.append(build_bank_card_balance_entry(full_no, bal, label=label, suffix4=sfx))
        response_data.append({
            "cardLabel": label,
            "suffix4": sfx,
            "displayBalance": _display_balance(bal),
        })
    return {
        "bankCardBalanceList": bank_list,
        "responseData": response_data,
        "queryStatus": "1",
        "failCause": "",
    }


def build_transfer_response(
    payer_full: str,
    payee_full: str,
    amount: float,
    *,
    payee_bank_name: str = "理财账户",
) -> dict[str, Any]:
    def mask(no: str) -> str:
        return "00000000****0000000"

    return {
        "transferRemit": {
            "payerCardNumber": mask(payer_full),
            "payeeCardNumber": mask(payee_full),
            "payeeBankName": payee_bank_name,
            "transferAmount": f"{_money_str(amount)}元",
            "transferStatus": "1",
            "failCause": "",
        },
        "queryStatus": "1",
        "failCause": "",
    }


def balance_page_card(label: str, balance: float) -> dict[str, Any]:
    return {
        "type": "balanceCard",
        "accountName": label,
        "balance": balance,
    }


def guidance_page_card(text: str) -> dict[str, Any]:
    return {"type": "guidance", "text": text}


def bank_cards_grid_page_card(cards: list[dict[str, Any]]) -> dict[str, Any]:
    rows = [
        {
            "maskedNumber": "0000 **** **** 0000",
            "label": c.get("label", ""),
            "balance": c.get("balance", 0),
        }
        for c in cards
    ]
    return {"type": "bankCardsGrid", "cards": rows}


def bind_card_list_page_card(cards: list[dict[str, Any]]) -> dict[str, Any]:
    rows = [
        {"maskedNumber": c.get("maskedNumber"), "label": c.get("label", "")}
        for c in cards
    ]
    return {
        "type": "bindCardList",
        "title": "理财账户绑定卡列表",
        "narration": "正在为您获取理财账户绑定卡列表，结果如下：",
        "cards": rows,
    }


def all_card_list_page_card(cards: list[dict[str, Any]]) -> dict[str, Any]:
    """GET_MYALLCARD_INFO — 列出名下全部银行卡（不含余额、不含完整 PAN）。"""
    rows = [
        {
            "label": c.get("label", ""),
            "maskedNumber": "0000 **** **** 0000",
            "suffix4": c.get("suffix4", ""),
        }
        for c in cards
    ]
    return {
        "type": "allCardList",
        "narration": "已获取您名下全部银行卡，卡号如下：",
        "cards": rows,
    }


def bank_cards_unified_page_card(
    cards: list[dict[str, Any]],
    *,
    narration: str = "",
) -> dict[str, Any]:
    """卡号 + 余额合一列表（GET_MYALLCARD_INFO 查余额后展示）。"""
    rows = [
        {
            "label": c.get("label", ""),
            "cardNumber": "0000 **** **** 0000",
            "balance": c.get("balance"),
        }
        for c in cards
    ]
    card: dict[str, Any] = {"type": "bankCardList", "cards": rows}
    if narration:
        card["narration"] = narration
    return card


def transfer_receipt_page_card(
    source_suffix4: str,
    amount: float,
    wealth_balance: float,
    *,
    transfer_remit: dict[str, Any] | None = None,
    payer_masked: str = "",
    payee_masked: str = "",
) -> dict[str, Any]:
    remit = transfer_remit or {
        "payerCardNumber": "00000000****0000000",
        "payeeCardNumber": "00000000****0000000",
        "payeeBankName": "理财账户",
        "transferAmount": f"{_money_str(amount)}元",
        "transferStatus": "1",
        "failCause": "",
    }
    return {
        "type": "transferReceipt",
        "narration": "已为您从尾号 0000 归集资金至理财账户，回执如下：",
        "sourceCard": "尾号 0000",
        "targetAccount": remit.get("payeeBankName", "理财账户"),
        "amount": amount,
        "wealthBalance": wealth_balance,
        "transferRemit": remit,
    }
