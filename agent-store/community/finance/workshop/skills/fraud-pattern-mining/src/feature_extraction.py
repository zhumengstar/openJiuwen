#!/usr/bin/env python3
"""
涉案模式挖掘 - 特征提取模块

解析 feature_trade 60维稀疏特征向量，按账户聚合为特征矩阵。
输入数据格式：包含 feature_trade 列的 CSV/XLSX，每行一条交易或行为记录。
"""

import logging
from collections import Counter

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)

# ===== 特征索引定义（基于 data 说明文档） =====

FEATURE_DEFINITIONS = {
    # Part 1: Per-Step 基础单笔交易特征 (Feat 1-9, indices 0-8)
    0: ("delta_t_txn_bin", "距上一笔交易时间差", "TIME_BINS"),
    1: ("amount_bin", "交易金额分桶", "AMOUNT_BINS"),
    2: ("balance_bin", "交易后余额分桶", "AMOUNT_BINS"),
    3: ("drcrf", "出入金方向", "CATEGORY"),
    4: ("delta_balance_sign", "余额变化方向", "CATEGORY"),
    5: ("drain_flag", "贴边余额标记(<10元)", "BINARY"),
    6: ("is_new_counterparty", "24h内新对手方标记", "BINARY"),
    7: ("servface_id", "渠道编码", "CATEGORY"),
    8: ("counterparty_hash", "对手ID映射", "HASH"),
    # Part 2: 24h 宏观交易画像 (Feat 10-20, indices 9-19)
    9: ("w24h_event_count_bin", "近24h事件总数", "COUNT_BINS"),
    10: ("w24h_txn_count_bin", "近24h交易笔数", "COUNT_BINS"),
    11: ("w24h_behavior_count_bin", "近24h行为条数", "COUNT_BINS"),
    12: ("w24h_txn_amount_sum_bin", "近24h交易总额", "AMOUNT_BINS"),
    13: ("w24h_outflow_amount_sum_bin", "近24h出金总额", "AMOUNT_BINS"),
    14: ("w24h_inflow_amount_sum_bin", "近24h入金总额", "AMOUNT_BINS"),
    15: ("w24h_netflow_sign", "近24h净流入符号", "CATEGORY"),
    16: ("w24h_netflow_abs_bin", "近24h净流入绝对值", "AMOUNT_BINS"),
    17: ("w24h_outflow_ratio_amt_bin", "近24h出金金额占比", "RATIO_BINS"),
    18: ("w24h_outflow_ratio_cnt_bin", "近24h出金笔数占比", "RATIO_BINS"),
    19: ("w24h_unique_cp_count_bin", "近24h唯一对手数", "COUNT_BINS"),
    # Part 3: 核心高危行为频次及距离 (Feat 21-34, indices 20-33)
    20: ("w24h_beh_sec_check_cnt_bin", "安全检测频次", "COUNT_BINS"),
    21: ("w24h_beh_progress_cnt_bin", "进度查询频次", "COUNT_BINS"),
    22: ("w24h_beh_screenshot_cnt_bin", "截屏动作频次", "COUNT_BINS"),
    23: ("w24h_beh_unfreeze_cnt_bin", "解控动作频次", "COUNT_BINS"),
    24: ("w24h_beh_limit_page_cnt_bin", "查限额频次", "COUNT_BINS"),
    25: ("w24h_beh_face_rec_cnt_bin", "人脸识别频次", "COUNT_BINS"),
    26: ("w24h_beh_acct_list_cnt_bin", "查账户列表频次", "COUNT_BINS"),
    27: ("gap_sec_check_bin", "距最近安全检测时间差", "TIME_BINS"),
    28: ("gap_progress_bin", "距最近进度查询时间差", "TIME_BINS"),
    29: ("gap_screenshot_bin", "距最近截屏动作时间差", "TIME_BINS"),
    30: ("gap_unfreeze_bin", "距最近解控动作时间差", "TIME_BINS"),
    31: ("gap_limit_page_bin", "距最近查限额时间差", "TIME_BINS"),
    32: ("gap_face_rec_bin", "距最近人脸识别时间差", "TIME_BINS"),
    33: ("gap_acct_list_bin", "距最近查账户列表时间差", "TIME_BINS"),
    # Indices 34-59: 扩展特征（未公开定义，保留）
}

FEATURE_DIM = 60  # 总特征维度


def parse_feature_trade(ft_str: str, dim: int = FEATURE_DIM) -> np.ndarray:
    """
    解析 feature_trade 稀疏向量字符串。

    输入格式: "0:14 2:7 4:14 6:9 7:5 9:4 ..."
    输出: 60维密集数组，缺失维度填 0

    Parameters
    ----------
    ft_str : str
        稀疏特征字符串
    dim : int
        特征维度

    Returns
    -------
    np.ndarray of shape (dim,)
    """
    vec = np.zeros(dim, dtype=np.float32)
    if pd.isna(ft_str) or not isinstance(ft_str, str) or not ft_str.strip():
        return vec
    try:
        pairs = ft_str.strip().split()
        for pair in pairs:
            if ":" in pair:
                idx, val = pair.split(":", 1)
                i = int(idx)
                if 0 <= i < dim:
                    vec[i] = float(val)
    except (ValueError, IndexError):
        pass
    return vec


def extract_features_from_dataframe(
    df: pd.DataFrame,
    account_col: str = "customerid",
    ft_col: str = "feature_trade",
    time_col: str = "timestamp",
    record_type_col: str = "record_type",
) -> tuple[pd.DataFrame, list[str], dict]:
    """
    从原始数据中提取账户级特征。

    流程：
    1. 解析每行的 feature_trade 为60维向量
    2. 按账户聚合：对每个特征维度计算统计量
    3. 加入基础统计特征（记录数、交易/行为比例等）

    Parameters
    ----------
    df : pd.DataFrame
        原始数据，每行一条记录
    account_col : str
        账户标识列名（自动检测多种命名）
    ft_col : str
        feature_trade 列名
    time_col : str
        时间戳列名
    record_type_col : str
        记录类型列名（1=交易, 2=行为）

    Returns
    -------
    feature_df : pd.DataFrame
        账户级特征矩阵
    feature_names : List[str]
        特征名称列表
    metadata : Dict
        解析元数据
    """

    # 自动识别账户列
    account_col = _resolve_column(df, account_col, ["customerid", "anchroid_id", "account_id", "cust_id", "user_id"])
    time_col = _resolve_column(df, time_col, ["timestamp", "trans_time", "tx_time", "time", "date"])

    logger.info(f"  账户列: {account_col}")
    logger.info(f"  时间列: {time_col}")

    # 检查 feature_trade
    if ft_col not in df.columns:
        # 尝试其他可能的列名
        for candidate in ["feature_trade", "features", "ft", "feature", "feat_trade", "feature_vector"]:
            if candidate in df.columns:
                ft_col = candidate
                break

    has_ft = ft_col in df.columns
    logger.info(f"  feature_trade 列: {ft_col if has_ft else '未找到'}")

    # 账户分组
    account_ids = df[account_col].unique()
    n_accounts = len(account_ids)
    logger.info(f"  账户总数: {n_accounts}")

    all_features = []
    all_feature_names = []

    for acct in account_ids:
        acct_df = df[df[account_col] == acct].copy()
        if time_col in acct_df.columns and pd.api.types.is_object_dtype(acct_df[time_col]):
            acct_df[time_col] = pd.to_datetime(acct_df[time_col], errors="coerce")
        acct_df = acct_df.sort_values(time_col)
        n_records = len(acct_df)

        features = {}
        features["account_id"] = acct
        features["n_records"] = n_records

        # ---- 基础统计 ----
        if record_type_col in df.columns:
            rt_counts = acct_df[record_type_col].value_counts()
            features["n_txns"] = int(rt_counts.get(1, 0)) if 1 in rt_counts.index else int(rt_counts.get("1", 0))
            features["n_behaviors"] = int(rt_counts.get(2, 0)) if 2 in rt_counts.index else int(rt_counts.get("2", 0))
            features["behavior_ratio"] = features["n_behaviors"] / max(n_records, 1)
        else:
            features["n_txns"] = 0
            features["n_behaviors"] = 0
            features["behavior_ratio"] = 0.0

        # ---- 时间跨度 ----
        if time_col in acct_df.columns and pd.api.types.is_datetime64_any_dtype(acct_df[time_col]):
            time_span = (acct_df[time_col].max() - acct_df[time_col].min()).total_seconds()
            features["time_span_days"] = time_span / 86400
            features["daily_freq"] = n_records / max(features["time_span_days"], 0.01)

            # 行为时间分布：深夜交易比
            hours = acct_df[time_col].dt.hour
            features["night_ratio"] = ((hours >= 23) | (hours < 5)).mean()
            features["morning_ratio"] = ((hours >= 6) & (hours < 9)).mean()
        else:
            features["time_span_days"] = 0
            features["daily_freq"] = 0
            features["night_ratio"] = 0
            features["morning_ratio"] = 0

        # ---- 解析 feature_trade 并聚合 ----
        if has_ft:
            all_vectors = []
            for _, row in acct_df.iterrows():
                vec = parse_feature_trade(row.get(ft_col, ""))
                all_vectors.append(vec)

            if all_vectors:
                stacked = np.stack(all_vectors)

                # 对每个特征维度计算统计量
                for fi in range(FEATURE_DIM):
                    col_vals = stacked[:, fi]
                    non_zero = col_vals[col_vals > 0]

                    if fi in FEATURE_DEFINITIONS:
                        eng_name = FEATURE_DEFINITIONS[fi][0]
                    else:
                        eng_name = f"feat_{fi}"

                    # 基础统计
                    features[f"{eng_name}_mean"] = float(np.mean(col_vals))
                    features[f"{eng_name}_std"] = float(np.std(col_vals))
                    features[f"{eng_name}_min"] = float(np.min(col_vals))
                    features[f"{eng_name}_max"] = float(np.max(col_vals))
                    features[f"{eng_name}_nonzero_ratio"] = float(np.mean(col_vals > 0))

                    # 对特定类别特征，记录众数
                    if fi in [3, 4, 7]:  # 方向类特征
                        if len(non_zero) > 0:
                            vals_int = non_zero.astype(int)
                            mode_result = Counter(vals_int.tolist()).most_common(1)
                            features[f"{eng_name}_mode"] = float(mode_result[0][0]) if mode_result else 0
                        else:
                            features[f"{eng_name}_mode"] = 0.0

                # ---- 高阶派生特征 ----
                # 特征 5 (drain_flag) 占比 — 贴边余额比例
                if 5 in range(FEATURE_DIM):
                    drain_vals = stacked[:, 5]
                    features["drain_ratio"] = float(np.mean(drain_vals > 0))

                # 特征 23 (unfreeze_cnt) + 特征 30 (gap_unfreeze) — 解控后交易
                if 23 in range(FEATURE_DIM) and 30 in range(FEATURE_DIM):
                    unfreeze_cnt = stacked[:, 23]
                    gap_unfreeze = stacked[:, 30]
                    high_unfreeze = np.mean(unfreeze_cnt > 0)
                    small_gap = np.mean((gap_unfreeze > 0) & (gap_unfreeze <= 5))  # 解控后很短时间内交易
                    features["unfreeze_then_tx_score"] = float(high_unfreeze * small_gap)

                # 特征 20 (sec_check) + 特征 27 (gap_sec) — 安全检测后交易
                if 20 in range(FEATURE_DIM) and 27 in range(FEATURE_DIM):
                    sec = stacked[:, 20]
                    gap_sec = stacked[:, 27]
                    features["sec_check_then_tx_score"] = float(
                        np.mean(sec > 0) * np.mean((gap_sec > 0) & (gap_sec <= 5))
                    )

                # 特征 1 (amount_bin) + 特征 5 (drain_flag) — 快进快出
                if 1 in range(FEATURE_DIM) and 5 in range(FEATURE_DIM):
                    amt = stacked[:, 1]
                    drain = stacked[:, 5]
                    features["fast_in_out_score"] = float(np.mean(amt > 0) * np.mean(drain > 0))

                # 特征 2 (balance_bin) 低余额占比
                if 2 in range(FEATURE_DIM):
                    bal = stacked[:, 2]
                    features["low_balance_ratio"] = float(np.mean((bal > 0) & (bal <= 3)))  # 余额 < 50元

        all_features.append(features)

    feature_df = pd.DataFrame(all_features)

    # 生成特征名列表（排除 account_id）
    feature_names = [c for c in feature_df.columns if c != "account_id"]

    metadata = {
        "n_accounts": n_accounts,
        "n_records_total": len(df),
        "has_feature_trade": has_ft,
        "n_features": len(feature_names),
    }

    return feature_df, feature_names, metadata


def _resolve_column(df: pd.DataFrame, preferred: str, alternatives: list[str]) -> str:
    """从多个候选列名中选择数据集中存在的列"""
    if preferred in df.columns:
        return preferred
    for alt in alternatives:
        if alt in df.columns:
            return alt
    return preferred  # 返回优先列名，即使不存在


def load_input_file(filepath: str) -> pd.DataFrame:
    """
    自动识别文件格式并加载。
    支持：CSV, XLSX, XLS
    """
    import os

    ext = os.path.splitext(filepath)[1].lower()

    if ext == ".csv":
        # 尝试多种编码
        for enc in ["utf-8", "gbk", "gb2312", "gb18030", "latin-1"]:
            try:
                df = pd.read_csv(filepath, encoding=enc)
                break
            except UnicodeError:
                continue
        else:
            df = pd.read_csv(filepath, encoding="latin-1")
    elif ext in [".xlsx", ".xls"]:
        df = pd.read_excel(filepath)
    else:
        raise ValueError(f"不支持的文件格式: {ext}")

    return df


def normalize_columns(df: pd.DataFrame) -> pd.DataFrame:
    """
    统一列名格式，将各种命名风格映射为统一风格。

    输入列名可能：
    - 风格A: customerid, timestamp, amount, cash direction, ...
    - 风格B: anchroid_id, anchroid_cino, timestamp, amount, drcrf, ...
    """
    df = df.copy()

    # 列名统一映射
    rename_map = {}

    # 账户ID
    for col in df.columns:
        col_lower = col.lower().strip()
        if col_lower in ["customerid", "cust_id", "customer_id", "custid"]:
            rename_map[col] = "customerid"
        elif col_lower in ["anchroid_id", "account_id", "acct_id", "user_id", "uid"]:
            rename_map[col] = "customerid"

    # 时间戳
    for col in df.columns:
        col_lower = col.lower().strip()
        if col_lower in ["timestamp", "trans_time", "tx_time", "time", "txn_time", "transaction_time"]:
            rename_map[col] = "timestamp"

    df = df.rename(columns=rename_map)
    return df


if __name__ == "__main__":
    import json
    import sys

    logger.setLevel(logging.INFO)
    logger.propagate = False
    logger_handler = logging.StreamHandler(sys.stderr)
    logger_handler.setFormatter(logging.Formatter("%(message)s"))
    logger.addHandler(logger_handler)

    if len(sys.argv) < 2:
        logger.info("Usage: python feature_extraction.py <input.csv|xlsx> [output.csv]")
        sys.exit(1)

    input_path = sys.argv[1]
    output_path = sys.argv[2] if len(sys.argv) > 2 else "account_features.csv"

    logger.info(f"加载数据: {input_path}")
    df = load_input_file(input_path)
    logger.info(f"  原始数据: {df.shape[0]} 行 x {df.shape[1]} 列")
    logger.info(f"  列名: {list(df.columns)}")

    df = normalize_columns(df)

    logger.info("\n提取特征...")
    feature_df, feature_names, metadata = extract_features_from_dataframe(df)

    logger.info(f"\n特征提取完成:")
    logger.info(f"  账户数: {metadata['n_accounts']}")
    logger.info(f"  特征维数: {metadata['n_features']}")
    logger.info(f"  使用 feature_trade: {metadata['has_feature_trade']}")

    logger.info(f"\n保存特征矩阵: {output_path}")
    feature_df.to_csv(output_path, index=False)

    # 保存元数据
    meta_path = output_path.replace(".csv", "_metadata.json")
    with open(meta_path, "w") as f:
        json.dump(metadata, f, ensure_ascii=False, indent=2)

    logger.info(f"  元数据: {meta_path}")
    logger.info("完成！")
