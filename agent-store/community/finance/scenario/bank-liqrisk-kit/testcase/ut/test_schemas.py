"""pydantic 数据契约校验测试"""

import pytest
from liqrisk_engine import (
    AssetRecord,
    AssetType,
    CounterpartyType,
    HqlaLevel,
    LiabilityRecord,
    LiabilityType,
    MarketDataRecord,
    OffBalanceRecord,
    OffBalanceType,
)
from pydantic import ValidationError


def _asset_row(**overrides):
    row = {
        "asset_id": "A_TEST",
        "product_type": "债券投资",
        "book_amount": 1_000.0,
        "maturity_date": "2026-12-31",
        "remaining_days": 180,
        "is_pledged": False,
        "hqla_level": "2A",
        "currency": "CNY",
        "counterparty": "金融机构",
    }
    row.update(overrides)
    return row


def _liab_row(**overrides):
    row = {
        "liab_id": "L_TEST",
        "product_type": "零售存款",
        "balance": 500.0,
        "maturity_date": "",
        "remaining_days": -1,
        "is_stable": True,
        "currency": "CNY",
        "counterparty": "零售",
    }
    row.update(overrides)
    return row


class TestAssetRecord:
    """资产台账契约"""

    @staticmethod
    def test_valid_record():
        record = AssetRecord(**_asset_row())
        assert record.product_type == AssetType.BOND
        assert record.hqla_level == HqlaLevel.LEVEL2A
        assert record.counterparty == CounterpartyType.FINANCIAL
        assert record.book_amount == 1_000.0

    @staticmethod
    def test_non_positive_amount_rejected():
        with pytest.raises(ValidationError):
            AssetRecord(**_asset_row(book_amount=0.0))
        with pytest.raises(ValidationError):
            AssetRecord(**_asset_row(book_amount=-1.0))

    @staticmethod
    def test_invalid_currency_rejected():
        with pytest.raises(ValidationError):
            AssetRecord(**_asset_row(currency="JPY"))

    @staticmethod
    def test_invalid_product_type_rejected():
        with pytest.raises(ValidationError):
            AssetRecord(**_asset_row(product_type="不动产"))

    @staticmethod
    def test_remaining_days_lower_bound():
        AssetRecord(**_asset_row(remaining_days=-1))  # -1 = 无确定到期，合法
        with pytest.raises(ValidationError):
            AssetRecord(**_asset_row(remaining_days=-2))


class TestLiabilityRecord:
    """负债台账契约"""

    @staticmethod
    def test_valid_record():
        record = LiabilityRecord(**_liab_row())
        assert record.product_type == LiabilityType.RETAIL_DEPOSIT
        assert record.is_stable is True

    @staticmethod
    def test_non_positive_balance_rejected():
        with pytest.raises(ValidationError):
            LiabilityRecord(**_liab_row(balance=0.0))

    @staticmethod
    def test_invalid_currency_rejected():
        with pytest.raises(ValidationError):
            LiabilityRecord(**_liab_row(currency="BTC"))


class TestOffBalanceRecord:
    """表外业务契约"""

    @staticmethod
    def test_valid_record():
        record = OffBalanceRecord(
            ob_id="OB_TEST",
            ob_type="不可撤销贷款承诺",
            amount=100.0,
            remaining_days=90,
            currency="USD",
            counterparty="对公",
        )
        assert record.ob_type == OffBalanceType.LOAN_COMMITMENT
        assert record.currency == "USD"

    @staticmethod
    def test_non_positive_amount_rejected():
        with pytest.raises(ValidationError):
            OffBalanceRecord(ob_id="OB_TEST", ob_type="担保", amount=-5.0)

    @staticmethod
    def test_invalid_ob_type_rejected():
        with pytest.raises(ValidationError):
            OffBalanceRecord(ob_id="OB_TEST", ob_type="信用证", amount=5.0)


class TestMarketDataRecord:
    """市场辅助数据契约"""

    @staticmethod
    def test_valid_record():
        record = MarketDataRecord(item="FX_USD", value=7.1)
        assert record.value == 7.1

    @staticmethod
    def test_negative_value_rejected():
        with pytest.raises(ValidationError):
            MarketDataRecord(item="FX_USD", value=-0.1)


class TestEnums:
    """枚举成员完备性"""

    @staticmethod
    def test_enum_member_counts():
        assert len(list(AssetType)) == 5
        assert len(list(HqlaLevel)) == 4
        assert len(list(LiabilityType)) == 5
        assert len(list(OffBalanceType)) == 3
        assert len(list(CounterpartyType)) == 5
