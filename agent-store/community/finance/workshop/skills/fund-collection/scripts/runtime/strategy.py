"""Deterministic collection plan generation (aligned with Java CollectionPlanStep)."""
from __future__ import annotations

from .money_format import format_money_yuan
from .models import BankCard, CollectionPlanItem, Plan
from .config import MAX_PLANS, MONEY_EPS as EPS


def build_plans(cards: list[BankCard], wealth_balance: float, target_amount: float) -> list[Plan]:
    gap = max(target_amount - wealth_balance, 0)
    fundable = [c for c in cards if c.balance > 0]
    return _build_plans_from_cards(fundable, gap)


def build_recovery_plans(
    cards: list[BankCard],
    gap: float,
    excluded_card_ids: set[str],
) -> list[Plan]:
    fundable = [
        c for c in cards
        if c.balance > 0 and c.card_id not in excluded_card_ids
    ]
    return _build_plans_from_cards(fundable, gap)


def resolve_plan_index(raw_answer: object, plan_count: int) -> int:
    answer = "" if raw_answer is None else str(raw_answer).strip().lower()
    if not answer or answer in {"yes", "y", "确认", "是", "同意"}:
        return 0
    if answer in {"no", "n", "cancel", "取消", "否"}:
        return -1
    digits = "".join(ch for ch in answer if ch.isdigit())
    if digits:
        idx = int(digits)
        if 0 <= idx < plan_count:
            return idx
    return 0


def max_collectable(cards: list[BankCard], excluded: set[str]) -> float:
    return sum(
        c.balance for c in cards
        if c.balance > 0 and c.card_id not in excluded
    )


def total_card_balance(cards: list[BankCard]) -> float:
    return sum(c.balance for c in cards if c.balance > 0)


def total_available_funds(cards: list[BankCard], wealth_balance: float) -> float:
    """理财余额 + 名下银行卡可用余额。"""
    return wealth_balance + total_card_balance(cards)


def can_satisfy_purchase(
    cards: list[BankCard], wealth_balance: float, target_amount: float
) -> bool:
    return total_available_funds(cards, wealth_balance) + EPS >= target_amount


def _build_plans_from_cards(fundable: list[BankCard], gap: float) -> list[Plan]:
    candidates = [
        _recommended_plan(fundable, gap),
        _greedy_plan(_sorted_by_balance(fundable, True), gap),
        _greedy_plan(_sorted_by_balance(fundable, False), gap),
    ]
    plans: list[Plan] = []
    seen: set[str] = set()
    for items in candidates:
        if not items or len(plans) >= MAX_PLANS:
            continue
        sig = _signature(items)
        if sig in seen:
            continue
        seen.add(sig)
        recommended = not plans
        plans.append(
            Plan(
                plan_id=f"plan{len(plans)}",
                title="推荐方案" if recommended else "备选方案",
                recommended=recommended,
                summary=_build_plan_summary(items),
                items=items,
            )
        )
    return plans


def _recommended_plan(cards: list[BankCard], gap: float) -> list[CollectionPlanItem]:
    best: BankCard | None = None
    for card in cards:
        if card.balance + EPS >= gap:
            if best is None or card.balance < best.balance:
                best = card
    if best is not None:
        return [_to_item(best, gap)]
    return _greedy_plan(_sorted_by_balance(cards, False), gap)


def _greedy_plan(ordered: list[BankCard], gap: float) -> list[CollectionPlanItem]:
    remaining = gap
    items: list[CollectionPlanItem] = []
    for card in ordered:
        if remaining <= EPS:
            break
        amount = min(card.balance, remaining)
        if amount <= 0:
            continue
        items.append(_to_item(card, amount))
        remaining -= amount
    return items


def _sorted_by_balance(cards: list[BankCard], ascending: bool) -> list[BankCard]:
    return sorted(cards, key=lambda c: c.balance, reverse=not ascending)


def _to_item(card: BankCard, amount: float) -> CollectionPlanItem:
    return CollectionPlanItem(
        card_id=card.card_id,
        masked_number=card.masked_number,
        label=card.label,
        full_card_no=card.full_card_no,
        amount=amount,
    )


def _signature(items: list[CollectionPlanItem]) -> str:
    return ",".join(
        f"{it.card_id}={it.amount}"
        for it in sorted(items, key=lambda x: x.card_id)
    )


def _build_plan_summary(items: list[CollectionPlanItem]) -> str:
    return "，".join(
        f"从{it.label}转{format_money_yuan(it.amount)}" for it in items
    )


def should_offer_recovery(plan: list[CollectionPlanItem], leg_index: int, still_needed: float) -> bool:
    if len(plan) <= 1:
        return False
    remaining = sum(it.amount for it in plan[leg_index + 1:])
    return remaining + EPS < still_needed
