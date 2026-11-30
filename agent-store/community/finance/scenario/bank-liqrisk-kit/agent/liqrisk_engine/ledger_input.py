"""Shared ledger inputs for metric / stress / what-if entry points (G.FNM.03)."""

from __future__ import annotations

from dataclasses import dataclass
from typing import TYPE_CHECKING, Any

import pandas as pd

from .params import ParamSet

if TYPE_CHECKING:
    pass


@dataclass
class LedgerMetricInput:
    """Common 台账 + 参数 bundle for LCR/NSFR/ratios."""

    assets: pd.DataFrame
    liabilities: pd.DataFrame
    off_balance: pd.DataFrame
    fx_rates: dict[str, float]
    params: ParamSet
    currency_scope: str = "all"


@dataclass
class StressTestInput:
    """Inputs for run_stress_test."""

    assets: pd.DataFrame
    liabilities: pd.DataFrame
    off_balance: pd.DataFrame
    fx_rates: dict[str, float]
    params: ParamSet
    cashflow: Any | None = None  # CashflowResult | None
    lcr_result: Any | None = None  # LcrResult | None


@dataclass
class WhatIfInput:
    """Inputs for run_whatif."""

    assets: pd.DataFrame
    liabilities: pd.DataFrame
    off_balance: pd.DataFrame
    fx_rates: dict[str, float]
    params: ParamSet
    actions: list[dict]


@dataclass
class ChartGenInput:
    """Inputs for generate_all_charts."""

    cashflow: object
    metrics_list: list[dict]
    stress_df: pd.DataFrame | None = None
    baseline_lcr: float | None = None
    buffer: float = 0.0
    output_dir: str = "output"
