import pytest

from runtime.intent import parse_purchase_amount, validate_purchase_amount


@pytest.mark.parametrize(
    "text,expected",
    [
        ("10000", 10000.0),
        ("我要买15000元产品A", 15000.0),
    ],
)
def test_parse_purchase_amount(text, expected):
    assert parse_purchase_amount(text) == expected


def test_validate_purchase_amount_range():
    msg = validate_purchase_amount(50, product_name="产品A")
    assert msg is not None
    assert "100.00元" in msg
    assert validate_purchase_amount(10000, product_name="产品A") is None
