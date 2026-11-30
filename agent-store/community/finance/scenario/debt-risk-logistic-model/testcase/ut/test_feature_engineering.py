"""债务风险特征工程模块单元测试"""

import numpy as np
from risk_engine.feature_engineering import (
    calculate_vif,
    calculate_woe_iv,
    create_bins,
    filter_by_vif,
    handle_missing_values,
    run_full_feature_engineering,
)


class TestMissingValueHandling:
    """缺失值处理测试"""

    @staticmethod
    def test_no_missing(sample_debt_data, feature_cols):
        """无缺失情况"""
        data = sample_debt_data.dropna()
        result, kept = handle_missing_values(data, feature_cols)
        assert len(kept) == len(feature_cols)

    @staticmethod
    def test_full_column_missing(sample_debt_data, feature_cols):
        """全列缺失应被剔除"""
        data = sample_debt_data.copy()
        data["test_col"] = np.nan
        cols = feature_cols + ["test_col"]
        result, kept = handle_missing_values(data, cols)
        assert "test_col" not in kept

    @staticmethod
    def test_partial_missing_fill(sample_debt_data, feature_cols):
        """部分缺失填充"""
        data = sample_debt_data.copy()
        n_missing = 10
        data.loc[data.index[:n_missing], "debt_amount"] = np.nan
        result, kept = handle_missing_values(data, feature_cols)
        assert "debt_amount" in kept
        assert result["debt_amount"].isna().sum() == 0

    @staticmethod
    def test_high_missing_rate_dropped(sample_debt_data, feature_cols):
        """高缺失率列应被剔除（阈值0.5）"""
        data = sample_debt_data.copy()
        n = len(data)
        data["high_missing_col"] = np.nan
        data.loc[data.index[: int(n * 0.3)], "high_missing_col"] = 1.0
        cols = feature_cols + ["high_missing_col"]
        result, kept = handle_missing_values(data, cols, threshold=0.5)
        # 缺失率 0.7 > 0.5，应被剔除
        assert "high_missing_col" not in kept


class TestBinning:
    """分箱测试"""

    @staticmethod
    def test_quantile_bins(sample_debt_data, feature_cols):
        """分位数分箱"""
        bins = create_bins(
            sample_debt_data,
            feature_cols[:3],
            "is_default",
            method="quantile",
            max_bins=5,
        )
        assert len(bins) > 0
        for col in feature_cols[:3]:
            assert col in bins
            assert len(bins[col]) >= 2

    @staticmethod
    def test_uniform_bins(sample_debt_data, feature_cols):
        """等距分箱"""
        bins = create_bins(
            sample_debt_data,
            feature_cols[:3],
            "is_default",
            method="uniform",
            max_bins=5,
        )
        assert len(bins) > 0

    @staticmethod
    def test_categorical_feature_binned(sample_debt_data, feature_cols):
        """分类特征（seniority_level）应有独立分箱"""
        bins = create_bins(
            sample_debt_data,
            ["seniority_level"],
            "is_default",
            method="quantile",
            max_bins=5,
        )
        assert "seniority_level" in bins
        assert len(bins["seniority_level"]) >= 2


class TestWOE:
    """WOE 编码测试"""

    @staticmethod
    def test_calculate_woe_iv_basic(sample_debt_data, feature_cols):
        """基本 WOE 计算"""
        result = calculate_woe_iv(
            sample_debt_data,
            feature_cols[:5],
            "is_default",
            max_bins=5,
            iv_threshold=0.001,
        )
        assert len(result.woe_bin_results) > 0
        assert result.iv_table is not None
        assert len(result.selected_features) > 0

    @staticmethod
    def test_iv_table_sorting(sample_debt_data, feature_cols):
        """IV 表排序"""
        result = calculate_woe_iv(
            sample_debt_data,
            feature_cols[:5],
            "is_default",
            max_bins=5,
            iv_threshold=0.001,
        )
        if not result.iv_table.empty:
            iv_values = result.iv_table["iv"].values
            for i in range(len(iv_values) - 1):
                assert iv_values[i] >= iv_values[i + 1]

    @staticmethod
    def test_iv_threshold_filter(sample_debt_data, feature_cols):
        """极高 IV 阈值 → 全部特征被剔除"""
        result = calculate_woe_iv(
            sample_debt_data,
            feature_cols[:5],
            "is_default",
            max_bins=5,
            iv_threshold=0.5,  # 极高阈值
        )
        # 所有特征 IV 均 < 0.5，应全部被剔除
        assert len(result.dropped_by_iv) == len(feature_cols[:5])
        assert len(result.selected_features) == 0

    @staticmethod
    def test_woe_data_shape(sample_debt_data, feature_cols):
        """WOE 数据形状"""
        n_samples = len(sample_debt_data)
        result = calculate_woe_iv(
            sample_debt_data,
            feature_cols[:5],
            "is_default",
            max_bins=5,
            iv_threshold=0.001,
        )
        assert result.woe_data.shape[0] == n_samples
        assert result.woe_data.shape[1] == len(result.selected_features)


class TestVIF:
    """VIF 共线性测试"""

    @staticmethod
    def test_vif_calculation(sample_debt_data, feature_cols):
        """VIF 计算"""
        result = calculate_woe_iv(
            sample_debt_data,
            feature_cols[:5],
            "is_default",
            max_bins=5,
            iv_threshold=0.001,
        )
        if result.selected_features:
            vif_df = calculate_vif(result.woe_data, result.selected_features)
            assert "VIF" in vif_df.columns
            assert "feature" in vif_df.columns

    @staticmethod
    def test_vif_filter(sample_debt_data, feature_cols):
        """VIF 筛选"""
        result = calculate_woe_iv(
            sample_debt_data,
            feature_cols[:5],
            "is_default",
            max_bins=5,
            iv_threshold=0.001,
        )
        filtered = filter_by_vif(result, vif_threshold=10.0)
        assert len(filtered.selected_features) > 0


class TestFullFeatureEngineering:
    """完整特征工程流水线测试"""

    @staticmethod
    def test_full_pipeline(sample_debt_data, feature_cols):
        """完整流水线"""
        result = run_full_feature_engineering(
            sample_debt_data,
            feature_cols,
            "is_default",
            max_bins=5,
            thresholds=(0.01, 20.0),
        )
        assert result is not None
        assert len(result.selected_features) > 0
        assert result.woe_data.shape[0] == len(sample_debt_data)
