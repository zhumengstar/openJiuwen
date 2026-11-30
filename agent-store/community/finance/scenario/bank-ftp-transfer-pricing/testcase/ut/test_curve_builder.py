"""FTP 收益率曲线构建单元测试"""

import math

import pytest
from ftp_engine.curve_builder import (
    BASE_RATES,
    TENORS_YEARS,
    YieldCurve,
    build_base_curve,
    build_scenario_curve,
    tenor_years,
)


class TestYieldCurve:
    """收益率曲线构建测试"""

    @staticmethod
    def test_base_curve_shape():
        curve = build_base_curve()
        assert len(curve.tenors) == len(curve.rates) == len(TENORS_YEARS)
        assert curve.scenario == "base"

    @staticmethod
    def test_tenors_ascending():
        curve = build_base_curve()
        assert all(a < b for a, b in zip(curve.tenors, curve.tenors[1:]))

    @staticmethod
    def test_interpolate_known_points():
        curve = build_base_curve()
        # 0.25 年（3M）对应 2.00%
        assert abs(curve.interpolate(0.25) - 0.02) < 1e-9
        # 1.0 年（1Y）对应 2.50%
        assert abs(curve.interpolate(1.0) - 0.025) < 1e-9

    @staticmethod
    def test_interpolate_midpoint():
        curve = build_base_curve()
        # 0.5 年（6M）恰好是期限点，应为 2.20%
        mid = curve.interpolate(0.5)
        assert abs(mid - 0.022) < 1e-9
        # 0.375 年应在 3M(0.02) 与 6M(0.022) 之间
        between = curve.interpolate(0.375)
        assert 0.02 < between < 0.022

    @staticmethod
    def test_interpolate_extrapolation():
        curve = build_base_curve()
        # 低于最短期限 → 取 0D 利率
        assert abs(curve.interpolate(0.0) - BASE_RATES[0]) < 1e-9
        # 高于最长期限 → 取 5Y 利率
        assert abs(curve.interpolate(30.0) - BASE_RATES[-1]) < 1e-9

    @staticmethod
    def test_shift_up():
        curve = build_base_curve()
        up = curve.shift(50)  # +50bps
        for base_rate, up_rate in zip(curve.rates, up.rates):
            assert abs(up_rate - base_rate - 0.005) < 1e-9

    @staticmethod
    def test_shift_does_not_mutate_original():
        curve = build_base_curve()
        original = list(curve.rates)
        curve.shift(100)
        assert curve.rates == original

    @staticmethod
    def test_scenario_curve_name():
        base = build_base_curve()
        up = build_scenario_curve(base, 50)
        down = build_scenario_curve(base, -50)
        assert up.scenario == "up"
        assert down.scenario == "down"
        assert up.rates[0] > base.rates[0]
        assert down.rates[0] < base.rates[0]

    @staticmethod
    def test_monotonic_interpolation():
        curve = build_base_curve()
        rates = [curve.interpolate(t / 10.0) for t in range(0, 51)]
        assert all(b >= a for a, b in zip(rates, rates[1:]))

    @staticmethod
    def test_tenor_years_unit_conversion():
        assert abs(tenor_years(6, "months") - 0.5) < 1e-9
        assert abs(tenor_years(365, "days") - 1.0) < 1e-9
        assert math.isclose(tenor_years(2.0, "years"), 2.0)

    @staticmethod
    def test_mismatched_length_raises():
        with pytest.raises(ValueError):
            YieldCurve(tenors=[0.1, 0.2], rates=[0.01])
