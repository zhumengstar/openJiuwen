"""
特征工程模块 (Feature Engineering)
金融风控标准流程：缺失值处理 → 连续特征分箱 → WOE 编码 → IV 值筛选 → VIF 共线性剔除
"""

import logging
from dataclasses import dataclass, field

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)

EPS = 1e-8  # 防止除零


@dataclass
class WOEBinResult:
    """WOE 分箱结果"""

    feature: str  # 特征名
    bins: list  # 分箱边界
    woe_values: list  # 每箱 WOE 值
    iv: float  # IV 值
    event_rate_per_bin: list  # 每箱违约率
    count_per_bin: list  # 每箱样本数
    count_risk_per_bin: list  # 每箱风险样本数
    monotonic: bool  # WOE 是否单调

    def to_dict(self) -> dict:
        return {
            "feature": self.feature,
            "iv": round(self.iv, 4),
            "n_bins": len(self.bins) - 1 if len(self.bins) > 1 else 0,
            "monotonic": self.monotonic,
            "woe_values": [round(w, 4) for w in self.woe_values],
            "bins": [round(b, 4) if isinstance(b, float) else b for b in self.bins],
        }


@dataclass
class FeatureEngineeringResult:
    """特征工程结果"""

    woe_data: pd.DataFrame  # WOE 编码后的数据
    woe_bin_results: dict  # 各特征分箱结果 {feature: WOEBinResult}
    iv_table: pd.DataFrame  # IV 值表
    dropped_by_iv: list  # 因 IV 过低被剔除的特征
    dropped_by_vif: list  # 因 VIF 过高被剔除的特征
    vif_table: pd.DataFrame  # VIF 表
    selected_features: list  # 最终保留的特征
    feature_mapping: dict = field(default_factory=dict)  # 特征映射（原特征→WOE特征）


# ==================== Step 1: 缺失值处理 ====================


def handle_missing_values(
    df: pd.DataFrame,
    feature_cols: list,
    threshold: float = 0.5,
    strategy: str = "median",
) -> tuple[pd.DataFrame, list]:
    """
    缺失值处理：剔除高缺失率特征，填充剩余缺失值

    参数:
        df: 输入数据
        feature_cols: 特征列名列表
        threshold: 缺失率阈值，超过则剔除该特征
        strategy: 填充策略 "median" / "mean" / "mode"

    返回:
        (处理后DataFrame, 保留的特征列表)
    """
    data = df.copy()
    kept_features = []

    for col in feature_cols:
        missing_rate = data[col].isna().mean()
        if missing_rate > threshold:
            logger.warning(f"特征 '{col}' 缺失率 {missing_rate:.2%} 超过阈值 {threshold:.2%}，已剔除")
            continue

        if data[col].isna().any():
            if strategy == "median":
                fill_value = data[col].median()
            elif strategy == "mean":
                fill_value = data[col].mean()
            elif strategy == "mode":
                fill_value = data[col].mode()[0]
            else:
                fill_value = data[col].median()
            data[col] = data[col].fillna(fill_value)
            logger.debug("特征 '%s' 缺失率 %.2f%%，以%s填充", col, missing_rate * 100, strategy)

        kept_features.append(col)

    logger.info(
        f"缺失值处理完成: 原{len(feature_cols)}个特征, "
        f"剔除{len(feature_cols) - len(kept_features)}个, 保留{len(kept_features)}个"
    )
    return data, kept_features


# ==================== Step 2: 连续特征分箱 ====================


def _quantile_bins(
    series: pd.Series,
    max_bins: int = 10,
    min_bin_pct: float = 0.05,
) -> list:
    """分位数分箱"""
    n = len(series)
    min_samples = max(int(n * min_bin_pct), 30)
    # 从 max_bins 开始尝试，逐级减少直到每箱样本数满足最低要求
    for n_bins in range(max_bins, 2, -1):
        try:
            _, bins = pd.qcut(series, q=n_bins, retbins=True, duplicates="drop")
            if len(bins) >= 3:
                # 检查最小箱样本数
                cuts = pd.cut(series, bins=bins, include_lowest=True)
                if cuts.value_counts().min() >= min_samples:
                    return list(bins)
        except Exception as exc:
            logger.debug("特征 '%s' 分位数分箱失败: %s", series.name, exc)
            continue
    # 兜底：等宽分箱
    _, bins = pd.cut(series, bins=min(max_bins, 5), retbins=True, duplicates="drop")
    return list(bins)


def _uniform_bins(
    series: pd.Series,
    max_bins: int = 10,
    min_bin_pct: float = 0.05,
) -> list:
    """等距分箱"""
    n_bins = min(max_bins, len(series.unique()))
    if n_bins < 2:
        return [series.min(), series.max() + EPS]
    _, bins = pd.cut(series, bins=n_bins, retbins=True, duplicates="drop")
    return list(bins)


def create_bins(
    df: pd.DataFrame,
    feature_cols: list,
    target_col: str,
    max_bins: int = 10,
    method: str = "quantile",
) -> dict:
    """
    连续特征分箱

    参数:
        df: 输入数据
        feature_cols: 特征列名列表
        target_col: 目标变量列名
        max_bins: 最大分箱数
        method: 分箱方法 "quantile" / "uniform"

    返回:
        {feature: bins_list}
    """
    min_bin_pct = 0.05  # 每箱最小样本比例
    data = df.copy()
    bin_dict = {}

    for col in feature_cols:
        series = data[col].dropna()
        if len(series.unique()) <= 5:
            # 唯一值过少，直接按唯一值分箱
            unique_vals = sorted(series.unique())
            bin_dict[col] = unique_vals + [max(unique_vals) + EPS]
            continue

        if method == "uniform":
            bins = _uniform_bins(series, max_bins, min_bin_pct)
        else:
            bins = _quantile_bins(series, max_bins, min_bin_pct)

        if len(bins) < 2:
            bins = [series.min(), series.max() + EPS]

        bin_dict[col] = bins

    logger.info(f"{len(bin_dict)} 个特征分箱完成 (method={method}, max_bins={max_bins})")
    return bin_dict


# ==================== Step 3: WOE 编码 ====================


def calculate_woe_iv(
    df: pd.DataFrame,
    feature_cols: list,
    target_col: str,
    max_bins: int = 10,
    iv_threshold: float = 0.02,
) -> FeatureEngineeringResult:
    """
    WOE 编码 & IV 值计算 & IV 筛选 —— 信用评分卡建模的核心步骤。

    【WOE (Weight of Evidence) 证据权重】
    将每个分箱内的"好坏比例"与整体"好坏比例"的对数比作为该箱的编码值：
        WOE_i = ln( (Good_i / Good_total) / (Bad_i / Bad_total) )
    解读：
      - WOE > 0：该箱中好样本占比高于整体 → 偏安全区间
      - WOE < 0：该箱中坏样本占比高于整体 → 偏危险区间
      - WOE ≈ 0：该箱与整体分布一致 → 无区分力

    【IV (Information Value) 信息量】
    衡量特征整体预测能力的指标，所有分箱的信息加权和：
        IV = Σ_i [ (Good_i/Good_total - Bad_i/Bad_total) × WOE_i ]
    IV < 0.02 的特征认为无预测能力，应剔除。

    【为什么用 WOE 而不是原始值？】
    1. 将非线性关系线性化，满足 Logistic 回归的线性假设
    2. 对异常值不敏感（极端值被归入首尾箱）
    3. 缺失值可单独分箱处理，不需要填充
    4. 编码结果具有业务可解释性
    """
    data = df.copy()
    y = data[target_col].values.astype(int)

    bin_dict = create_bins(data, feature_cols, target_col, max_bins=max_bins)

    woe_results = {}
    iv_table_rows = []
    dropped_by_iv = []
    woe_df = pd.DataFrame(index=data.index)

    # 整体好坏样本计数（Good = 正常主体 y=0, Bad = 风险主体 y=1）
    total_good = int((1 - y).sum())
    total_bad = int(y.sum())

    if total_good == 0 or total_bad == 0:
        raise ValueError("目标变量必须同时包含 0 和 1 两类样本")

    for col in feature_cols:
        if col not in bin_dict:
            continue

        bins = bin_dict[col]
        if len(bins) < 2:
            continue

        try:
            # 按预定义边界将连续值映射到各分箱
            bin_labels = range(len(bins) - 1)
            binned = pd.cut(data[col], bins=bins, include_lowest=True, labels=bin_labels)

            woe_per_bin = []
            event_rate_per_bin = []
            count_per_bin = []
            count_risk_per_bin = []
            iv_components = []

            for label in bin_labels:
                mask = binned == label
                if mask.sum() == 0:
                    woe_per_bin.append(0.0)
                    event_rate_per_bin.append(0.0)
                    count_per_bin.append(0)
                    count_risk_per_bin.append(0)
                    continue

                n_bin = mask.sum()
                n_bad = int(y[mask].sum())
                n_good = n_bin - n_bad
                count_per_bin.append(n_bin)
                count_risk_per_bin.append(n_bad)

                # 拉普拉斯平滑，防止 WOE 无穷大
                pct_good = (n_good + 0.5) / (total_good + 1.0)
                pct_bad = (n_bad + 0.5) / (total_bad + 1.0)
                woe = np.log(pct_good / pct_bad)

                woe_per_bin.append(woe)
                event_rate_per_bin.append(n_bad / max(n_bin, 1))
                iv_components.append((pct_good - pct_bad) * woe)

            iv = sum(iv_components)

            # 检查单调性
            finite_woe = [w for w in woe_per_bin if not np.isinf(w) and not np.isnan(w)]
            monotonic = (
                (
                    all(x >= y for x, y in zip(finite_woe, finite_woe[1:]))
                    or all(x <= y for x, y in zip(finite_woe, finite_woe[1:]))
                )
                if len(finite_woe) > 1
                else True
            )

            # IV 筛选
            if iv < iv_threshold:
                dropped_by_iv.append(col)
                logger.info(f"特征 '{col}' IV={iv:.4f} 低于阈值 {iv_threshold}，已剔除")
                continue

            # 保存结果
            bin_result = WOEBinResult(
                feature=col,
                bins=bins,
                woe_values=woe_per_bin,
                iv=iv,
                event_rate_per_bin=event_rate_per_bin,
                count_per_bin=count_per_bin,
                count_risk_per_bin=count_risk_per_bin,
                monotonic=monotonic,
            )
            woe_results[col] = bin_result

            # 创建 WOE 编码列
            woe_col_name = f"{col}_woe"
            woe_mapped = pd.Series(np.nan, index=data.index)

            for label in bin_labels:
                mask = binned == label
                woe_val = woe_per_bin[label]
                woe_mapped[mask] = woe_val

            # 缺失值特殊处理：分配中性 WOE=0
            woe_mapped.fillna(0.0, inplace=True)
            woe_df[woe_col_name] = woe_mapped

            iv_table_rows.append(
                {
                    "feature": col,
                    "iv": iv,
                    "monotonic": monotonic,
                    "n_bins": len(bins) - 1,
                    "predictive_power": _iv_interpretation(iv),
                }
            )

        except Exception as e:
            logger.warning(f"特征 '{col}' WOE计算失败: {e}")
            dropped_by_iv.append(col)

    # 排序：IV 从高到低
    if iv_table_rows:
        iv_table = pd.DataFrame(iv_table_rows).sort_values("iv", ascending=False).reset_index(drop=True)
    else:
        iv_table = pd.DataFrame(columns=["feature", "iv", "monotonic", "n_bins", "predictive_power"])

    logger.info(f"WOE编码完成: {len(woe_results)}个特征通过IV筛选, 剔除{len(dropped_by_iv)}个低IV特征")
    return FeatureEngineeringResult(
        woe_data=woe_df,
        woe_bin_results=woe_results,
        iv_table=iv_table,
        dropped_by_iv=dropped_by_iv,
        dropped_by_vif=[],
        vif_table=pd.DataFrame(),
        selected_features=list(woe_df.columns),
    )


def _iv_interpretation(iv: float) -> str:
    """IV 值预测能力解读"""
    if iv < 0.02:
        return "无预测能力"
    elif iv < 0.1:
        return "弱"
    elif iv < 0.3:
        return "中等"
    elif iv < 0.5:
        return "强"
    else:
        return "极强"


# ==================== Step 4: VIF 多重共线性剔除 ====================


def calculate_vif(df: pd.DataFrame, cols: list) -> pd.DataFrame:
    """
    计算方差膨胀因子 (VIF)

    VIF_j = 1 / (1 - R²_j)，其中 R²_j 是以 X_j 为因变量、其余特征为自变量回归的拟合优度。

    参数:
        df: WOE 编码后的数据
        cols: 特征列名列表

    返回:
        DataFrame: feature / VIF / R_squared / tolerance
    """
    from statsmodels.stats.outliers_influence import variance_inflation_factor

    data = df[cols].dropna()

    try:
        vif_data = pd.DataFrame(
            {
                "feature": cols,
                "VIF": [variance_inflation_factor(data.values, i) for i in range(len(cols))],
            }
        )
        vif_data["R_squared"] = 1.0 - 1.0 / vif_data["VIF"]
        vif_data["tolerance"] = 1.0 / vif_data["VIF"]
        vif_data = vif_data.sort_values("VIF", ascending=False).reset_index(drop=True)
    except Exception:
        # statsmodels VIF 失败时使用手动计算
        vif_values = []
        for i, col in enumerate(cols):
            y_col = data[col].values
            x_cols = [c for j, c in enumerate(cols) if j != i]
            x_matrix = data[x_cols].values
            try:
                # OLS 回归
                x_aug = np.column_stack([np.ones(len(x_matrix)), x_matrix])
                beta = np.linalg.lstsq(x_aug, y_col, rcond=None)[0]
                y_pred = x_aug @ beta
                ss_res = np.sum((y_col - y_pred) ** 2)
                ss_tot = np.sum((y_col - y_col.mean()) ** 2)
                r2 = 1.0 - ss_res / max(ss_tot, EPS)
                vif = 1.0 / max(1.0 - r2, EPS)
            except Exception:
                vif = np.inf
            vif_values.append(vif)

        vif_data = pd.DataFrame({"feature": cols, "VIF": vif_values})
        vif_data["R_squared"] = 1.0 - 1.0 / vif_data["VIF"]
        vif_data["tolerance"] = 1.0 / vif_data["VIF"]
        vif_data = vif_data.sort_values("VIF", ascending=False).reset_index(drop=True)

    return vif_data


def filter_by_vif(
    result: FeatureEngineeringResult,
    vif_threshold: float = 10.0,
    target_col: str = "is_risk",
) -> FeatureEngineeringResult:
    """
    基于 VIF 逐步剔除高共线性特征

    算法：迭代计算 VIF → 剔除 VIF 最大的特征 → 重复直到所有特征 VIF ≤ threshold

    参数:
        result: WOE 编码结果
        vif_threshold: VIF 阈值
        target_col: 目标变量名

    返回:
        FeatureEngineeringResult (更新 selected_features 和 dropped_by_vif)
    """
    current_cols = list(result.woe_data.columns)
    if len(current_cols) <= 1:
        return result

    dropped_by_vif = []
    iteration = 0
    max_iterations = len(current_cols)

    while iteration < max_iterations:
        vif_table = calculate_vif(result.woe_data, current_cols)
        max_vif_row = vif_table.iloc[0]

        if max_vif_row["VIF"] <= vif_threshold:
            break

        removed = max_vif_row["feature"]
        current_cols.remove(removed)
        dropped_by_vif.append(removed)
        logger.info(f"剔除高 VIF 特征 '{removed}' (VIF={max_vif_row['VIF']:.2f} > {vif_threshold})")
        iteration += 1

    # 更新结果
    result.dropped_by_vif = dropped_by_vif
    result.vif_table = calculate_vif(result.woe_data, current_cols)
    result.selected_features = current_cols

    logger.info(
        f"VIF筛选完成: 保留{len(current_cols)}个特征, "
        f"剔除{len(dropped_by_vif)}个高共线性特征, "
        f"最终特征VIF均≤{vif_threshold}"
    )
    return result


# ==================== 便捷函数 ====================


def run_full_feature_engineering(
    df: pd.DataFrame,
    feature_cols: list,
    target_col: str = "is_risk",
    max_bins: int = 10,
    thresholds: tuple = (0.02, 10.0),
) -> FeatureEngineeringResult:
    """
    一键运行完整特征工程流水线

    流程:
        1. 缺失值处理
        2. 连续特征分箱 + WOE 编码 + IV 筛选
        3. VIF 多重共线性剔除

    参数:
        df: 输入数据
        feature_cols: 原始特征列名
        target_col: 目标变量列名
        max_bins: 最大分箱数
        thresholds: (iv_threshold, vif_threshold) 默认 (0.02, 10.0)

    返回:
        FeatureEngineeringResult
    """
    iv_threshold, vif_threshold = thresholds
    missing_threshold = 0.5  # 缺失率超过50%剔除

    # Step 1: 缺失值处理
    data, kept_features = handle_missing_values(df, feature_cols, threshold=missing_threshold)
    if not kept_features:
        raise ValueError("缺失值处理后无剩余特征，请检查数据质量或调整 missing_threshold")

    # Step 2: WOE 编码 + IV 筛选
    result = calculate_woe_iv(
        data,
        kept_features,
        target_col,
        max_bins=max_bins,
        iv_threshold=iv_threshold,
    )
    if not result.selected_features:
        raise ValueError("WOE/IV筛选后无剩余特征，请降低 iv_threshold")

    # Step 3: VIF 剔除
    result = filter_by_vif(result, vif_threshold=vif_threshold)
    if not result.selected_features:
        raise ValueError("VIF筛选后无剩余特征，请提高 vif_threshold")

    return result
