"""Shared call-input dataclasses for market-risk engine (G.FNM.03)."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import pandas as pd

from .params import ParamSet


@dataclass
class StressTestInput:
    trading_positions: pd.DataFrame
    fx_rates: dict[str, float]
    params: ParamSet
    var_result: Any
    exposure: Any
    irrbb: Any
    factor_returns: pd.DataFrame | None = None


@dataclass
class ChartGenInput:
    pnl: Any
    var_1d: float
    var_series: Any
    gap_table: pd.DataFrame
    stress_df: pd.DataFrame
    rate_curve_base: Any = None
    rate_curve_stress: Any = None
    output_dir: str = "output"


@dataclass
class VarMonteCarloInput:
    factor_returns: pd.DataFrame
    weights: Any
    confidence: float
    history_window: int
    n_simulations: int
    seed: int
