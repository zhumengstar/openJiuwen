import pytest

import runtime.strategy as strategy
from runtime.models import BankCard


def _cards_u10001() -> list[BankCard]:
    return [
        BankCard("card1", "000000******0001", "0000 **** **** 0000", "卡1", 3000),
        BankCard("card2", "000000******0002", "0000 **** **** 0000", "卡2", 2000),
        BankCard("card3", "000000******0003", "0000 **** **** 0000", "卡3", 8000),
    ]


def test_recommended_plan_single_card():
    plans = strategy.build_plans(_cards_u10001(), 5000, 10000)
    assert len(plans) >= 2
    assert plans[0].recommended
    assert len(plans[0].items) == 1
    assert plans[0].items[0].card_id == "card3"
    assert plans[0].items[0].amount == 5000


def test_alternative_plan_two_legs():
    plans = strategy.build_plans(_cards_u10001(), 5000, 10000)
    plan1 = next(p for p in plans if p.plan_id == "plan1")
    assert len(plan1.items) == 2
    labels = {it.label for it in plan1.items}
    assert labels == {"卡1", "卡2"}


@pytest.mark.parametrize(
    "answer,expected",
    [
        ("yes", 0),
        ("plan1", 1),
        ("no", -1),
    ],
)
def test_resolve_plan_index(answer, expected):
    assert strategy.resolve_plan_index(answer, 3) == expected


def test_should_offer_recovery_when_remaining_insufficient():
    plans = strategy.build_plans(_cards_u10001(), 5000, 10000)
    plan1 = next(p for p in plans if p.plan_id == "plan1")
    assert strategy.should_offer_recovery(plan1.items, 0, 5000)


def test_should_not_offer_recovery_single_leg():
    plans = strategy.build_plans(_cards_u10001(), 5000, 10000)
    assert not strategy.should_offer_recovery(plans[0].items, 0, 5000)


def test_recovery_plans_exclude_rejected_card():
    cards = _cards_u10001()
    plans = strategy.build_recovery_plans(cards, 5000, {"card2"})
    assert all(it.card_id != "card2" for p in plans for it in p.items)
    assert plans[0].items[0].card_id == "card3"


def test_total_available_funds_u10001():
    cards = _cards_u10001()
    assert strategy.total_available_funds(cards, 5000) == 18000


@pytest.mark.parametrize(
    "target,expected",
    [
        (10000, True),
        (20000, False),
    ],
)
def test_can_satisfy_purchase(target, expected):
    cards = _cards_u10001()
    assert strategy.can_satisfy_purchase(cards, 5000, target) is expected
