"""币种折算公共实现（G.FNM.03 统一入参/工具收敛）.

金额列 × 折算汇率统一收敛到本模块，避免各计算器各写一份"乘法 + sum"：

pandas 3.x 下，空子集的 ``float 序列 * str 序列.map(...)`` 结果 dtype 会退化为
``str``，``Series.sum()`` 随之退化成字符串拼接返回 ``""``，再 ``float("")`` 就抛
``ValueError: could not convert string to float: ''``（issue #333 的原始崩溃）。
本模块用「空集短路 + 显式数值化」消除该行为，兼容 pandas 2.x / 3.x。
"""

from __future__ import annotations

import logging

import pandas as pd

logger = logging.getLogger(__name__)


def fx_factor(currency: str, fx_rates: dict[str, float], currency_scope: str = "all") -> float:
    """口径内折算系数：合并口径查汇率表（缺失按 1.0），单币种口径不折算。"""
    if currency_scope == "all":
        return float(fx_rates.get(currency, 1.0))
    return 1.0


def fx_convert(
    col_amount: pd.Series,
    col_ccy: pd.Series,
    fx_rates: dict[str, float],
    currency_scope: str = "all",
) -> pd.Series:
    """金额列 → 折算后的本币数值列（dtype=float；空集返回空 float 列）。

    非数值脏数据按 0 计入并打 warning，避免台账质量问题被静默吞掉。
    """
    numeric = pd.to_numeric(col_amount, errors="coerce")
    invalid = int((numeric.isna() & pd.notna(col_amount)).sum())
    if invalid:
        logger.warning("金额列存在 %d 条非数值记录，按 0 折算", invalid)
    amounts = numeric.astype(float)
    if currency_scope != "all" or len(amounts) == 0:
        return amounts
    factors = col_ccy.map(lambda c: fx_factor(c, fx_rates, currency_scope)).astype(float)
    return amounts * factors


def fx_weighted_sum(
    col_amount: pd.Series,
    col_ccy: pd.Series,
    fx_rates: dict[str, float],
    currency_scope: str = "all",
) -> float:
    """金额 × 折算汇率 求和（空集返回 0.0，兼容 pandas 3.x 的空集求和退化）。"""
    if len(col_amount) == 0:
        return 0.0
    return float(fx_convert(col_amount, col_ccy, fx_rates, currency_scope).sum())


def fx_series(
    df: pd.DataFrame,
    amount_col: str,
    fx_rates: dict[str, float],
    currency_scope: str = "all",
) -> pd.Series:
    """DataFrame 侧便捷入口：先按币种口径过滤，再折算成数值列。"""
    scope_df = df if currency_scope == "all" else df[df["currency"] == currency_scope]
    return fx_convert(scope_df[amount_col], scope_df["currency"], fx_rates, currency_scope)
