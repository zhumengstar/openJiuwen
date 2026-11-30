"""参数加载与重定价时间桶边界测试"""

import pytest
import yaml
from mktrisk_engine import load_params, repricing_bucket_of
from mktrisk_engine.params import DEFAULT_CONFIG_PATH


class TestLoadParams:
    """配置加载"""

    @staticmethod
    def test_default_config(params):
        assert params.param_version == "2026.09-demo-v1"
        assert params.regulation_ref
        assert params.bucket_names == ["1M", "3M", "6M", "1Y", "3Y", "5Y", ">5Y"]
        assert params.risk_factors
        assert params.var["confidence"] == 0.99
        assert params.var["holding_days"] == 10
        assert params.var["history_window"] == 250
        assert params.capital["multiplier"] == 3.0
        assert params.capital["avg_window"] == 60
        assert params.backtest["red_zone_min_exceptions"] == 10
        # YAML 中 2.0e8 形如字符串，引擎使用处均显式 float() 转换
        assert float(params.limits["var_limit"]) == 2.0e8
        assert params.irrbb["nii_shock_bp"] == 100
        assert params.irrbb["eve_shock_bp"] == 200
        assert len(params.irrbb["eve_weights"]) == len(params.bucket_names)

    @staticmethod
    def test_stress_scenarios_shape(params):
        expected = {
            "rate_parallel_up",
            "rate_parallel_down",
            "curve_steepener",
            "curve_flattener",
            "fx_devaluation",
            "equity_crash",
            "commodity_crash",
            "severe_combined",
        }
        assert set(params.stress_scenarios) == expected
        for _, sc in params.stress_scenarios.items():
            assert "fx_shock" in sc and "equity_shock" in sc
            assert "commodity_shock" in sc

    @staticmethod
    def test_missing_param_version_rejected(tmp_path):
        cfg = {"risk_factors": ["A"]}
        path = tmp_path / "bad.yaml"
        path.write_text(yaml.safe_dump(cfg, allow_unicode=True), encoding="utf-8")
        with pytest.raises(ValueError, match="param_version"):
            load_params(str(path))

    @staticmethod
    def test_missing_risk_factors_rejected(tmp_path):
        cfg = {"meta": {"param_version": "t1"}}
        path = tmp_path / "bad.yaml"
        path.write_text(yaml.safe_dump(cfg, allow_unicode=True), encoding="utf-8")
        with pytest.raises(ValueError, match="risk_factors"):
            load_params(str(path))

    @staticmethod
    def test_eve_weights_length_mismatch_rejected(tmp_path):
        """重定价桶数量与 EVE 折现权重数量不一致时拒绝加载。"""
        with open(DEFAULT_CONFIG_PATH, encoding="utf-8") as f:
            raw = yaml.safe_load(f)
        raw["irrbb"]["eve_weights"] = raw["irrbb"]["eve_weights"][:-1]
        path = tmp_path / "bad.yaml"
        path.write_text(yaml.safe_dump(raw, allow_unicode=True), encoding="utf-8")
        with pytest.raises(ValueError, match="eve_weights"):
            load_params(str(path))

    @staticmethod
    def test_custom_config_override(tmp_path):
        """外置配置可整体替换：修改参数版本与 VaR 置信水平后生效。"""
        with open(DEFAULT_CONFIG_PATH, encoding="utf-8") as f:
            raw = yaml.safe_load(f)
        raw["meta"]["param_version"] = "test-v2"
        raw["var"]["confidence"] = 0.95
        path = tmp_path / "cfg.yaml"
        path.write_text(yaml.safe_dump(raw, allow_unicode=True), encoding="utf-8")

        custom = load_params(str(path))
        assert custom.param_version == "test-v2"
        assert custom.var["confidence"] == 0.95


class TestRepricingBucketBoundary:
    """重定价天数 → 时间桶边界"""

    @staticmethod
    @pytest.mark.parametrize(
        "days,expected",
        [
            (0, "1M"),
            (30, "1M"),
            (31, "3M"),
            (90, "3M"),
            (91, "6M"),
            (180, "6M"),
            (181, "1Y"),
            (365, "1Y"),
            (366, "3Y"),
            (1095, "3Y"),
            (1096, "5Y"),
            (1825, "5Y"),
            (1826, ">5Y"),
            (3650, ">5Y"),
        ],
    )
    def test_bucket_boundaries(params, days, expected):
        assert repricing_bucket_of(days, params) == expected

    @staticmethod
    def test_custom_bucket_names(params):
        assert params.bucket_names[-1] == ">5Y"

    @staticmethod
    def test_every_bucket_def_has_max_days_except_last(params):
        for bucket in params.repricing_buckets[:-1]:
            assert bucket.max_days is not None
        assert params.repricing_buckets[-1].max_days is None
