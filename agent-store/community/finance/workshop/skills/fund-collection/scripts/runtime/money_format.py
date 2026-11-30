"""Unified money display: xxxx.xx元"""
from __future__ import annotations

from decimal import ROUND_HALF_UP, Decimal
from typing import Any


def money_round(amount: float | int | str | Decimal) -> float:
    """Financial half-up round to 0.01 (Decimal), then float for API compat."""
    return float(Decimal(str(amount)).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP))


def format_money_yuan(amount: float | int) -> str:
    return f"{money_round(amount):.2f}元"


def format_money_plain(amount: float | int) -> str:
    """Numeric part only, for embedding in sentences."""
    return f"{money_round(amount):.2f}"


def format_amount_json(amount: float | int) -> str:
    """API JSON money field: 10000.0 → "10000.00元"."""
    return format_money_yuan(amount)


def format_log_amount(value: Any) -> str:
    """Normalize any amount-like value for log output: 5000.0 → 5000.00元."""
    if value is None:
        return ""
    if isinstance(value, str):
        text = value.strip()
        if text.endswith("元"):
            return text
        try:
            return format_money_yuan(float(text))
        except ValueError:
            return text
    try:
        return format_money_yuan(float(value))
    except (TypeError, ValueError):
        return str(value)


def format_log_kv(key: str, value: Any) -> str:
    return f"{key}={format_log_amount(value)}"
