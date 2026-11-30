"""
特征工程模块 (Feature Engineering)
债务风险评分卡标准流程：缺失值处理 → 连续特征分箱 → WOE 编码 → IV 值筛选 → VIF 共线性剔除

特征域 (Debt Risk Features):
    debt_amount, lgd, ead, maturity_years, collateral_coverage, seniority_level,
    industry_risk, issuer_rating, covenant_strength, interest_coverage,
    debt_service_coverage
"""

import logging
from dataclasses import dataclass, field

import numpy as np
import pandas as pd
from statsmodels.stats.outliers_influence import variance_inflation_factor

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

    适用于债务风险特征 (debt_amount, lgd, ead, maturity_years,
    collateral_coverage, seniority_level, industry_risk, issuer_rating,
    covenant_strength, interest_coverage, debt_service_coverage 等)。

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
            logger.warning(
                "特征 '%s' 缺失率 %.2f%% 超过阈值 %.2f%%，已剔除",
                col,
                missing_rate * 100,
                threshold * 100,
            )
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
        "缺失值处理完成: 原%d个特征, 剔除%d个, 保留%d个",
        len(feature_cols),
        len(feature_cols) - len(kept_features),
        len(kept_features),
    )
    return data, kept_features


# ==================== Step 2: 连续特征分箱 ====================


def _quantile_bins(
    series: pd.Series,
    max_bins: int = 10,
    min_bin_pct: float = 0.05,
) -> list:
    """
    分位数分箱（等频分箱）

    【算法思路】
    从 max_bins 开始向下迭代（递减搜索），每次尝试 pd.qcut 按分位数切分。
    如果某次分箱后每箱样本数都 ≥ min_samples（最低样本数），则接受该分箱方案。

    【为什么要递减搜索（从多到少）？】
    这是保证分箱质量的关键设计：
    1. 分箱数越多，信息保留越充分（细粒度区间能更好刻画特征与标签的关系）
    2. 但分箱数多了以后，某些箱样本太少 → 统计不稳定、WOE 不可靠
    3. 从最多 bins 开始向下试探：找到"尽可能多且每个箱都有足够样本"的平衡点
    4. 如果从少到多递增，会停留在第一个可接受的低分箱方案，损失信息

    示例: max_bins=10, min_bin_pct=0.05, 1000 个样本
      → 尝试 10 箱（每箱约 100 个样本）→ 满足 min_samples=50 → 接受 10 箱
      → 如果 10 箱中某箱只有 30 个 → 拒绝
      → 尝试 9 箱 → ... → 直到找到合适的箱数

    适用于债务风险连续型特征如 debt_amount, lgd, ead, maturity_years 等。
    """
    n = len(series)
    min_samples = max(int(n * min_bin_pct), 30)  # 每箱至少 30 个样本或 5%
    for n_bins in range(max_bins, 2, -1):  # 递减搜索：从多箱到少箱
        try:
            _, bins = pd.qcut(series, q=n_bins, retbins=True, duplicates="drop")
            # 去重后至少 2 个分界点（即至少 1 箱）
            if len(bins) >= 3:
                cuts = pd.cut(series, bins=bins, include_lowest=True)
                # 核心检查：每箱样本量是否满足最低要求
                if cuts.value_counts().min() >= min_samples:
                    return list(bins)
        except Exception as exc:
            logger.debug("特征 '%s' 分位数分箱失败: %s", series.name, exc)
            continue
    # 兜底：如果所有尝试都失败，使用等宽分箱
    _, bins = pd.cut(series, bins=min(max_bins, 5), retbins=True, duplicates="drop")
    return list(bins)


def _uniform_bins(
    series: pd.Series,
    max_bins: int = 10,
    min_bin_pct: float = 0.05,
) -> list:
    """
    等距分箱（Equal-Width Binning）

    【算法说明】
    将特征值域 [min, max] 均匀等分为 n_bins 个区间，每个区间宽度相同。
    分箱边界为：min, min+width, min+2*width, ..., max

    【适用场景】
    适用于分布较为均匀的特征（如发行人评级 issuer_rating），
    或作为分位数分箱失败时的兜底方案。

    【局限性】
    - 若特征分布严重偏斜（如债务金额右偏），等距分箱会导致大量样本集中在少数箱中
    - 这种情况下优先使用分位数分箱 _quantile_bins
    - 唯一值太少（<2）时无法分箱，直接返回 min/max 边界
    """
    n_bins = min(max_bins, len(series.unique()))  # 箱数不超过唯一值数量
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

    将 debt_amount, lgd, ead, maturity_years, collateral_coverage,
    interest_coverage, debt_service_coverage 等连续特征按分位数或等距方法
    划分为若干区间，为后续 WOE 编码做准备。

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

    logger.info("%d 个特征分箱完成 (method=%s, max_bins=%d)", len(bin_dict), method, max_bins)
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
    WOE 编码 & IV 值计算 & IV 筛选 —— 债务风险评分卡建模的核心步骤。

    适用于债务风险特征域：
        debt_amount, lgd, ead, maturity_years, collateral_coverage,
        seniority_level, industry_risk, issuer_rating, covenant_strength,
        interest_coverage, debt_service_coverage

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

    例如: debt_amount 经 WOE 编码后，各金额区间的风险区分度可直接
    与 issuer_rating 等离散特征的 WOE 值在同一量纲下比较。
    """
    data = df.copy()
    y = data[target_col].values.astype(int)

    bin_dict = create_bins(data, feature_cols, target_col, max_bins=max_bins)

    woe_results = {}
    iv_table_rows = []
    dropped_by_iv = []
    woe_df = pd.DataFrame(index=data.index)

    # 整体好坏样本计数（Good = 正常债务 y=0, Bad = 风险债务 y=1）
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
                    # 空箱：无样本落入此区间，WOE 赋 0（中性）
                    woe_per_bin.append(0.0)
                    event_rate_per_bin.append(0.0)
                    count_per_bin.append(0)
                    count_risk_per_bin.append(0)
                    continue

                n_bin = mask.sum()
                n_bad = int(y[mask].sum())  # 该箱违约样本数
                n_good = n_bin - n_bad  # 该箱正常样本数
                count_per_bin.append(n_bin)
                count_risk_per_bin.append(n_bad)

                # ── 拉普拉斯平滑 (Laplace Smoothing) ──
                # 公式: pct_good = (n_good + 0.5) / (total_good + 1.0)
                # 为什么要平滑？
                #   1. 当某箱 n_bad=0 时，pct_bad=0 → WOE = ln(x/0) = +∞，数值崩溃
                #   2. 当某箱 n_good=0 时，pct_good=0 → WOE = ln(0/x) = -∞，数值崩溃
                #   3. 平滑参数 0.5 是最小先验（相当于每箱"预设"了 0.5 个好/坏样本）
                #   4. 分母 +1.0 是因为分子各 +0.5，保持概率之和不变
                pct_good = (n_good + 0.5) / (total_good + 1.0)
                pct_bad = (n_bad + 0.5) / (total_bad + 1.0)

                # ── WOE 计算 ──
                # WOE = ln( (Good%/Bad%) ) = ln(该箱好样本占比 / 该箱坏样本占比)
                # Good% = 该箱中正常样本占全体正常样本的比例
                # Bad%  = 该箱中违约样本占全体违约样本的比例
                # 解读: WOE > 0 → 该箱偏安全（好样本比例高于坏样本比例）
                #       WOE < 0 → 该箱偏危险（坏样本比例高于好样本比例）
                woe = np.log(pct_good / pct_bad)

                woe_per_bin.append(woe)
                event_rate_per_bin.append(n_bad / max(n_bin, 1))

                # ── IV 分量 ──
                # IV_i = (Good_i/Good_T - Bad_i/Bad_T) × WOE_i
                # 本质：好/坏分布差异 × 该箱的区分强度
                # 差异越大 + WOE 绝对值越大 = 该箱贡献更多信息量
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
                logger.info("特征 '%s' IV=%.4f 低于阈值 %.4f，已剔除", col, iv, iv_threshold)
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
            woe_col_name = "%s_woe" % col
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

        except Exception as exc:
            logger.warning("特征 '%s' WOE计算失败: %s", col, exc)
            dropped_by_iv.append(col)

    # 排序：IV 从高到低
    if iv_table_rows:
        iv_table = pd.DataFrame(iv_table_rows).sort_values("iv", ascending=False).reset_index(drop=True)
    else:
        iv_table = pd.DataFrame(columns=["feature", "iv", "monotonic", "n_bins", "predictive_power"])

    logger.info(
        "WOE编码完成: %d个特征通过IV筛选, 剔除%d个低IV特征",
        len(woe_results),
        len(dropped_by_iv),
    )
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
    """
    IV 值预测能力解读 —— 信用评分卡行业标准

    IV 是衡量单个特征对目标变量区分能力的综合指标。
    阈值划分遵循金融风控行业惯例（基于大量评分卡建模实践经验）：

        IV < 0.02  : 无预测能力 — 该特征与违约几乎无关，应剔除
        0.02-0.1   : 弱预测力 — 有一定区分度但远不足以独立建模
        0.1-0.3    : 中等预测力 — 常规评分卡特征水平，可纳入模型
        0.3-0.5    : 强预测力 — 重要特征，对模型贡献显著
        IV >= 0.5  : 极强预测力 — 需注意是否特征穿越（使用了未来信息）

    注意：实践中 IV > 0.5 的情况需谨慎检查是否存在数据泄露或标签穿越。
    """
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
    计算方差膨胀因子 (VIF) —— 检测多重共线性。

    【VIF 公式】
        VIF_j = 1 / (1 - R²_j) = 1 / Tolerance_j

    其中 R²_j 是将特征 X_j 作为因变量，其余特征作为自变量进行 OLS 回归的 R²。

    【为什么 VIF > 10 表示严重共线性？】
        VIF = 1   → R² = 0.00  → 该特征与其他特征完全独立（理想情况）
        VIF = 5   → R² = 0.80  → 80% 的方差可由其他特征解释，边缘共线性
        VIF = 10  → R² = 0.90  → 90% 的方差由其他特征解释，严重共线性
        VIF = 100 → R² = 0.99  → 该特征几乎完全可由其他特征线性表示

    【VIF > 10 的后果】
        1. 系数估计方差膨胀 → 系数的标准误会变得很大
        2. 符号反转 → 系数符号可能与金融直觉相反（如利息覆盖率与违约概率正相关）
        3. 显著性检验失效 → p 值不可靠，无法判断哪些特征真正重要
        4. 模型不稳定 → 样本微调导致系数剧烈变化

    【债务风险场景的典型共线性关系】
        - interest_coverage 与 debt_service_coverage：两者都衡量偿债能力
        - lgd 与 collateral_coverage：担保覆盖率直接影响违约损失率
        - debt_amount 与 ead：大额债务通常敞口也高
        VIF 可有效检测并剔除这些冗余特征。

    参数:
        df: WOE 编码后的数据
        cols: 特征列名列表

    返回:
        DataFrame: feature / VIF / R_squared / tolerance
        按 VIF 降序排列，VIF 最高的特征排在最前面（最应该被剔除）
    """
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
    except Exception as exc:
        logger.debug("statsmodels VIF 计算失败，回退至手动 OLS 计算: %s", exc)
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
            except Exception as inner_exc:
                logger.warning("特征 '%s' 手动VIF计算失败: %s", col, inner_exc)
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
    基于 VIF 逐步（迭代）剔除高共线性特征。

    【贪心迭代剔除算法】
        1. 计算当前所有特征的 VIF
        2. 按 VIF 降序排列，检查 VIF 最大的特征
        3. 若最大 VIF ≤ threshold → 终止，所有特征通过检验
        4. 若最大 VIF > threshold → 剔除该特征，回到步骤 1
        5. 重复直至所有剩余特征 VIF 均 ≤ threshold

    【为什么每次只剔除一个（而不是一批）？】
        VIF 是"条件依赖"关系：剔除特征 A 后，特征 B 的 VIF 可能大幅下降
        （因为 B 的方差解释来源 A 被移除了）。
        假如一次性剔除了 A 和 B，但剔除 A 后 B 的 VIF 实际上已经低于阈值，
        则会"过度剔除"——损失了 B 中可能有用的信号。

    【复杂度】
        最坏情况 O(n × k²)，其中 n 为特征数，k 为每次 OLS 回归的开销。
        但由于 IV 筛选已大幅减少特征数（通常 < 20），实际运行速度快。

    参数:
        result: WOE 编码结果
        vif_threshold: VIF 阈值（默认 10.0，行业标准）
        target_col: 目标变量名

    返回:
        FeatureEngineeringResult (更新 selected_features 和 dropped_by_vif)
    """
    current_cols = list(result.woe_data.columns)
    if len(current_cols) <= 1:
        return result

    dropped_by_vif = []
    iteration = 0
    max_iterations = len(current_cols)  # 安全上限：最多剔除到只剩 1 个特征

    while iteration < max_iterations:
        vif_table = calculate_vif(result.woe_data, current_cols)
        # VIF 表已按 VIF 降序排列，第 0 行是 VIF 最大的特征
        max_vif_row = vif_table.iloc[0]

        if max_vif_row["VIF"] <= vif_threshold:
            # 所有特征 VIF 均 ≤ 阈值，停止迭代
            break

        removed = max_vif_row["feature"]
        current_cols.remove(removed)
        dropped_by_vif.append(removed)
        logger.info(
            "剔除高 VIF 特征 '%s' (VIF=%.2f > %.2f)",
            removed,
            max_vif_row["VIF"],
            vif_threshold,
        )
        iteration += 1

    # 更新结果：最终保留的特征列表 + 最终 VIF 表
    result.dropped_by_vif = dropped_by_vif
    result.vif_table = calculate_vif(result.woe_data, current_cols)
    result.selected_features = current_cols

    logger.info(
        "VIF筛选完成: 保留%d个特征, 剔除%d个高共线性特征, 最终特征VIF均≤%.2f",
        len(current_cols),
        len(dropped_by_vif),
        vif_threshold,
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
    一键运行完整特征工程流水线 —— 债务风险评分卡建模的核心预处理流程。

    【适用特征域】
    debt_amount, lgd, ead, maturity_years, collateral_coverage, seniority_level,
    industry_risk, issuer_rating, covenant_strength, interest_coverage,
    debt_service_coverage

    【执行流程（三大步骤，层层筛选）】
        阶段 1: 缺失值处理
          - 剔除缺失率 > 50% 的特征（缺失过多无分析价值）
          - 对剩余缺失以中位数填充（稳健，不受极端值影响）

        阶段 2: WOE 编码 + IV 筛选
          - 对连续特征进行分位数/等距分箱
          - 每个分箱计算 WOE（证据权重），将非线性关系线性化
          - 计算每个特征的 IV（信息量），剔除 IV < 0.02 的无预测力特征

        阶段 3: VIF 共线性剔除
          - 对 WOE 编码后的特征计算 VIF
          - 逐步迭代剔除 VIF > 10 的特征（一次一个，避免过度剔除）
          - 最终保留的特征相互独立程度高、预测力强

    【数据流】
        Raw Data ──→ [缺失处理] ──→ [分箱+WOE+IV] ──→ [VIF剔除] ──→ Clean WOE Features

    参数:
        df: 输入数据（含特征列和目标列）
        feature_cols: 原始特征列名列表
        target_col: 目标变量列名（0=正常，1=违约）
        max_bins: 最大分箱数（默认 10）
        thresholds: (iv_threshold, vif_threshold)，默认 (0.02, 10.0)
            iv_threshold=0.02: IV 低于此值则剔除特征
            vif_threshold=10.0: VIF 高于此值则视为严重共线性

    返回:
        FeatureEngineeringResult: 包含 WOE 编码数据、IV 表、VIF 表、最终筛选特征

    异常:
        ValueError: 如果任一阶段后无特征剩余，说明阈值可能设置过严或数据质量有问题
    """
    iv_threshold, vif_threshold = thresholds
    missing_threshold = 0.5  # 缺失率超过50%剔除

    # ===== 阶段 1: 缺失值处理 =====
    data, kept_features = handle_missing_values(df, feature_cols, threshold=missing_threshold)
    if not kept_features:
        raise ValueError("缺失值处理后无剩余特征，请检查数据质量或调整 missing_threshold")

    # ===== 阶段 2: 分箱 → WOE 编码 → IV 筛选 =====
    result = calculate_woe_iv(
        data,
        kept_features,
        target_col,
        max_bins=max_bins,
        iv_threshold=iv_threshold,
    )
    if not result.selected_features:
        raise ValueError("WOE/IV筛选后无剩余特征，请降低 iv_threshold")

    # ===== 阶段 3: VIF 多重共线性剔除 =====
    result = filter_by_vif(result, vif_threshold=vif_threshold)
    if not result.selected_features:
        raise ValueError("VIF筛选后无剩余特征，请提高 vif_threshold")

    return result
