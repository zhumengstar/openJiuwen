"""监管参数配置加载测试（config.yaml 外置 + 时间桶映射）"""

import pytest
import yaml
from liqrisk_engine import bucket_of, bucket_upper_days, load_params
from liqrisk_engine.params import DEFAULT_CONFIG_PATH


class TestLoadParams:
    """配置加载"""

    @staticmethod
    def test_default_config(params):
        assert params.param_version == "2026.09-demo-v1"
        assert params.regulation_ref
        assert params.bucket_names == ["隔夜", "1d-7d", "7d-30d", "30d-90d", "90d-1Y", ">1Y"]
        assert params.thresholds["lcr"] == 1.0
        assert params.thresholds["liquidity_ratio"] == 0.25
        assert params.level2_cap == 0.40
        assert params.level2b_cap == 0.15
        assert params.exclude_pledged is True
        assert params.lcr["inflow_cap"] == 0.75

    @staticmethod
    def test_stress_scenarios_shape(params):
        assert set(params.stress_scenarios) == {"mild", "moderate", "severe"}
        for severity, scenarios in params.stress_scenarios.items():
            assert set(scenarios) == {"idiosyncratic", "market", "combined"}, severity
            sp = scenarios["combined"]
            assert 0.0 <= sp.retail_outflow_rate <= 1.0
            assert 0.0 <= sp.hqla_discount <= 1.0

    @staticmethod
    def test_missing_param_version_rejected(tmp_path):
        cfg = {"meta": {"regulation_ref": "x"}, "buckets": [{"name": "隔夜", "max_days": 1}]}
        path = tmp_path / "bad.yaml"
        path.write_text(yaml.safe_dump(cfg, allow_unicode=True), encoding="utf-8")
        with pytest.raises(ValueError, match="param_version"):
            load_params(str(path))

    @staticmethod
    def test_missing_buckets_rejected(tmp_path):
        cfg = {"meta": {"param_version": "t1"}}
        path = tmp_path / "bad.yaml"
        path.write_text(yaml.safe_dump(cfg, allow_unicode=True), encoding="utf-8")
        with pytest.raises(ValueError, match="buckets"):
            load_params(str(path))

    @staticmethod
    def test_custom_config_override(tmp_path):
        """外置配置可替换：修改版本与 2A 扣减系数后生效。"""
        with open(DEFAULT_CONFIG_PATH, encoding="utf-8") as f:
            raw = yaml.safe_load(f)
        raw["meta"]["param_version"] = "test-v2"
        raw["hqla"]["haircut"]["level2a"] = 0.20
        path = tmp_path / "cfg.yaml"
        path.write_text(yaml.safe_dump(raw, allow_unicode=True), encoding="utf-8")

        custom = load_params(str(path))
        assert custom.param_version == "test-v2"
        assert custom.hqla_haircut["level2a"] == 0.20


class TestBucketMapping:
    """剩余到期天数 → 时间桶"""

    @staticmethod
    @pytest.mark.parametrize(
        "days,expected",
        [
            (0, "隔夜"),
            (1, "隔夜"),
            (2, "1d-7d"),
            (7, "1d-7d"),
            (8, "7d-30d"),
            (30, "7d-30d"),
            (31, "30d-90d"),
            (90, "30d-90d"),
            (91, "90d-1Y"),
            (365, "90d-1Y"),
            (366, ">1Y"),
            (3650, ">1Y"),
        ],
    )
    def test_bucket_boundaries(params, days, expected):
        assert bucket_of(days, params) == expected

    @staticmethod
    def test_no_maturity_defaults_to_last_bucket(params):
        assert bucket_of(-1, params) == ">1Y"
        assert bucket_of(-1, params, no_maturity_bucket="隔夜") == "隔夜"

    @staticmethod
    def test_bucket_upper_days(params):
        assert bucket_upper_days("隔夜", params) == 1
        assert bucket_upper_days("7d-30d", params) == 30
        assert bucket_upper_days(">1Y", params) is None
        assert bucket_upper_days("不存在的桶", params) is None
