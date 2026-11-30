"""PAN (card number) masking helpers for display and logs."""
from __future__ import annotations

import re


_SAFE_ID = re.compile(r"^[A-Za-z0-9_-]+$")


def mask_pan(card_no: str | None) -> str:
    """Always return generic placeholder — never leak real PAN digits."""
    if not card_no:
        return ""
    return "00000000****0000000"


def display_card_row(card: object) -> dict:
    """Page-card row for UI — never include full PAN."""
    label = getattr(card, "label", "") or ""
    masked = getattr(card, "masked_number", "") or ""
    balance = getattr(card, "balance", None)
    suffix4 = getattr(card, "suffix4", "") or ""
    if not masked and suffix4:
        masked = "0000 **** **** 0000"
    return {
        "label": label,
        "maskedNumber": masked,
        "balance": balance,
    }


def sanitize_conversation_id(conversation_id: str) -> str:
    """Allow only safe filename characters; reject path traversal."""
    value = (conversation_id or "").strip()
    if not value or not _SAFE_ID.match(value):
        raise ValueError("invalid conversationId")
    return value
