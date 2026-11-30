import pytest

from runtime.money_format import (
    format_amount_json,
    format_log_amount,
    format_log_kv,
    format_money_plain,
    format_money_yuan,
)


@pytest.mark.parametrize(
    "value,expected",
    [
        (5000, "5000.00元"),
        (5000.0, "5000.00元"),
        (2000.5, "2000.50元"),
    ],
)
def test_format_money_yuan(value, expected):
    assert format_money_yuan(value) == expected


def test_format_money_plain():
    assert format_money_plain(10000) == "10000.00"


@pytest.mark.parametrize(
    "value,expected",
    [
        (5000.0, "5000.00元"),
        ("5000.00", "5000.00元"),
        ("5000.00元", "5000.00元"),
    ],
)
def test_format_log_amount(value, expected):
    assert format_log_amount(value) == expected


@pytest.mark.parametrize(
    "value,expected",
    [
        (10000, "10000.00元"),
        (10000.0, "10000.00元"),
        (5000.5, "5000.50元"),
    ],
)
def test_format_amount_json(value, expected):
    assert format_amount_json(value) == expected


@pytest.mark.parametrize(
    "key,value,expected",
    [
        ("balance", 5000, "balance=5000.00元"),
        ("target", 10000.0, "target=10000.00元"),
    ],
)
def test_format_log_kv(key, value, expected):
    assert format_log_kv(key, value) == expected
