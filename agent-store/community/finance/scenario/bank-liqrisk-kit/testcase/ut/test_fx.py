"""币种折算公共实现测试：空集安全 / 数值化 / 口径语义（issue #333 回归）。"""

import pandas as pd
import pytest
from liqrisk_engine import fx_convert, fx_factor, fx_series, fx_weighted_sum

FX = {"CNY": 1.0, "USD": 7.1}


def test_factor_scope():
    """合并口径查汇率表（缺失按 1.0），单币种口径不折算。"""
    assert fx_factor("USD", FX, "all") == pytest.approx(7.1)
    assert fx_factor("EUR", FX, "all") == pytest.approx(1.0)
    assert fx_factor("USD", FX, "USD") == pytest.approx(1.0)


def test_weighted_sum_empty_returns_zero():
    """空子集返回 0.0（pandas 3.x 下 sum 退化成字符串拼接的回归点）。"""
    empty_amounts = pd.Series([], dtype="float64")
    empty_ccy = pd.Series([], dtype="str")
    assert fx_weighted_sum(empty_amounts, empty_ccy, FX, "all") == 0.0
    assert fx_weighted_sum(empty_amounts, empty_ccy, FX, "CNY") == 0.0


def test_weighted_sum_values():
    amounts = pd.Series([100.0, 50.0])
    ccy = pd.Series(["CNY", "USD"], dtype="str")
    assert fx_weighted_sum(amounts, ccy, FX, "all") == pytest.approx(100.0 + 50.0 * 7.1)
    assert fx_weighted_sum(amounts, ccy, FX, "CNY") == pytest.approx(150.0)


def test_convert_empty_subset_keeps_float_dtype():
    """口径过滤后为空集时，折算列仍是 float 而非 str。"""
    df = pd.DataFrame({"amount": [1.0, 2.0], "currency": pd.Series(["CNY", "CNY"], dtype="str")})
    out = fx_series(df, "amount", FX, "USD")
    assert out.dtype == float
    assert len(out) == 0
    assert float(out.sum()) == 0.0


def test_convert_str_dtype_subset_returns_zero():
    """str dtype 空集的乘法结果不得退化成字符串，求和应为 0.0。"""
    empty = pd.DataFrame({"amount": pd.Series([], dtype="float64"), "currency": pd.Series([], dtype="str")})
    out = fx_convert(empty["amount"], empty["currency"], FX, "all")
    assert out.dtype == float
    assert float(out.sum()) == 0.0


def test_non_numeric_amount_warns_and_counts_zero(caplog):
    """非数值脏数据按 0 计入并显式告警，不再静默吞掉。"""
    amounts = pd.Series([100.0, "N/A"])
    ccy = pd.Series(["CNY", "CNY"], dtype="str")
    with caplog.at_level("WARNING"):
        total = fx_weighted_sum(amounts, ccy, FX, "all")
    assert total == pytest.approx(100.0)
    assert "非数值" in caplog.text
