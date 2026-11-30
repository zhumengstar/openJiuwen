"""pydantic 数据契约校验测试（交易/银行账户头寸、市场数据、枚举）"""

import pytest
from mktrisk_engine import (
    AccountType,
    BankingPosition,
    BankingProductType,
    Direction,
    MarketDataRecord,
    RateType,
    RiskCategory,
    TradingPosition,
    TradingProductType,
)
from pydantic import ValidationError


def _trading(**overrides):
    """构造一份合法的交易账户头寸行。"""
    row = {
        "position_id": "T_TEST",
        "product_type": "债券",
        "risk_category": "利率",
        "currency": "CNY",
        "notional": 1_000_000.0,
        "market_value": 1_000_000.0,
        "duration": 3.2,
        "convexity": 5.12,
        "maturity_date": "2029-06-30",
        "remaining_days": 1095,
        "factor": "RATE_1Y",
        "direction": 1,
        "delta": 1.0,
    }
    row.update(overrides)
    return row


def _banking(**overrides):
    """构造一份合法的银行账户头寸行。"""
    row = {
        "position_id": "B_TEST",
        "product_type": "贷款",
        "balance": 5_000_000.0,
        "rate_type": "浮动",
        "repricing_days": 90,
        "currency": "CNY",
        "direction": 1,
        "rate": 0.042,
    }
    row.update(overrides)
    return row


class TestTradingPosition:
    """交易账户头寸契约"""

    @staticmethod
    def test_valid_record():
        record = TradingPosition(**_trading())
        assert record.product_type == TradingProductType.BOND
        assert record.risk_category == RiskCategory.INTEREST_RATE
        assert record.account_type == AccountType.TRADING
        assert record.currency == "CNY"
        assert record.factor == "RATE_1Y"
        assert record.direction == Direction.LONG
        assert record.delta == 1.0
        assert record.duration == pytest.approx(3.2)

    @staticmethod
    def test_defaults_applied():
        record = TradingPosition(
            position_id="T_DEF",
            product_type="商品",
            risk_category="商品",
            factor="CMD_GOLD",
            direction=-1,
            notional=100.0,
            market_value=100.0,
        )
        assert record.account_type == AccountType.TRADING
        assert record.currency == "CNY"
        assert record.remaining_days == -1
        assert record.maturity_date == ""
        assert record.direction == Direction.SHORT

    @staticmethod
    def test_non_positive_notional_rejected():
        with pytest.raises(ValidationError):
            TradingPosition(**_trading(notional=0.0))
        with pytest.raises(ValidationError):
            TradingPosition(**_trading(notional=-100.0))

    @staticmethod
    def test_non_positive_market_value_rejected():
        with pytest.raises(ValidationError):
            TradingPosition(**_trading(market_value=0.0))

    @staticmethod
    def test_invalid_currency_rejected():
        with pytest.raises(ValidationError):
            TradingPosition(**_trading(currency="JPY"))

    @staticmethod
    def test_invalid_direction_rejected():
        with pytest.raises(ValidationError):
            TradingPosition(**_trading(direction=0))
        with pytest.raises(ValidationError):
            TradingPosition(**_trading(direction=2))

    @staticmethod
    def test_negative_duration_delta_convexity_rejected():
        with pytest.raises(ValidationError):
            TradingPosition(**_trading(duration=-0.1))
        with pytest.raises(ValidationError):
            TradingPosition(**_trading(delta=-0.5))
        with pytest.raises(ValidationError):
            TradingPosition(**_trading(convexity=-1.0))

    @staticmethod
    def test_remaining_days_lower_bound():
        TradingPosition(**_trading(remaining_days=-1))
        with pytest.raises(ValidationError):
            TradingPosition(**_trading(remaining_days=-2))


class TestBankingPosition:
    """银行账户头寸契约"""

    @staticmethod
    def test_valid_record():
        record = BankingPosition(**_banking())
        assert record.product_type == BankingProductType.LOAN
        assert record.account_type == AccountType.BANKING
        assert record.rate_type == RateType.FLOATING
        assert record.repricing_days == 90
        assert record.direction == 1

    @staticmethod
    def test_non_positive_balance_rejected():
        with pytest.raises(ValidationError):
            BankingPosition(**_banking(balance=0.0))
        with pytest.raises(ValidationError):
            BankingPosition(**_banking(balance=-1.0))

    @staticmethod
    def test_negative_repricing_days_rejected():
        with pytest.raises(ValidationError):
            BankingPosition(**_banking(repricing_days=-1))

    @staticmethod
    def test_negative_rate_rejected():
        with pytest.raises(ValidationError):
            BankingPosition(**_banking(rate=-0.01))

    @staticmethod
    def test_invalid_currency_rejected():
        with pytest.raises(ValidationError):
            BankingPosition(**_banking(currency="BTC"))

    @staticmethod
    def test_invalid_direction_rejected():
        with pytest.raises(ValidationError):
            BankingPosition(**_banking(direction=0))
        with pytest.raises(ValidationError):
            BankingPosition(**_banking(direction=2))


class TestMarketDataRecord:
    """市场辅助数据契约"""

    @staticmethod
    def test_valid_record():
        record = MarketDataRecord(item="FX_USD", value=7.1, description="x")
        assert record.value == pytest.approx(7.1)

    @staticmethod
    def test_negative_value_rejected():
        with pytest.raises(ValidationError):
            MarketDataRecord(item="FX_USD", value=-0.1)


class TestEnums:
    """枚举成员数与取值"""

    @staticmethod
    def test_enum_member_counts():
        assert len(list(AccountType)) == 2
        assert len(list(RiskCategory)) == 4
        assert len(list(TradingProductType)) == 5
        assert len(list(BankingProductType)) == 4
        assert len(list(RateType)) == 2

    @staticmethod
    def test_enum_values():
        assert RiskCategory.INTEREST_RATE.value == "利率"
        assert RiskCategory.FX.value == "汇率"
        assert RiskCategory.EQUITY.value == "股票"
        assert RiskCategory.COMMODITY.value == "商品"
        assert Direction.LONG.value == 1
        assert Direction.SHORT.value == -1
        assert AccountType.TRADING.value == "交易"
        assert AccountType.BANKING.value == "银行"
