"""
涉案模式挖掘 — 标准入口函数

符合 openJiuwen agent-store 规范的 run() 入口。
供社区集成调用，也可独立使用。
"""

import json
import os
import sys
from typing import Any

import numpy as np
import pandas as pd

# 确保 src/ 在导入路径中
_src_dir = os.path.dirname(os.path.abspath(__file__))
if _src_dir not in sys.path:
    sys.path.append(_src_dir)

from clustering import ClusteringConfig, compute_cluster_signatures, export_results, run_clustering
from dashboard import DashboardConfig
from dashboard import generate_dashboard as _render_dashboard
from feature_extraction import extract_features_from_dataframe, load_input_file, normalize_columns


def run(input_path: str, output_dir: str = "./output", min_cluster_size: int = 5, **kwargs) -> dict[str, Any]:
    """
    涉案模式挖掘主函数（符合 agent-store 标准）。

    Parameters
    ----------
    input_path : str
        输入数据文件路径（CSV/XLSX），需含 customerid、timestamp、feature_trade 等字段。
    output_dir : str
        输出目录路径（默认: ./output）。
    min_cluster_size : int
        HDBSCAN 最小簇大小（默认: 5）。

    Returns
    -------
    dict
        分析结果，包含 n_accounts、n_clusters、files 等字段。
    """
    output_dir = output_dir or "./output"
    os.makedirs(output_dir, exist_ok=True)

    # ---- Step 1: Load ----
    df = load_input_file(input_path)
    df = normalize_columns(df)

    # ---- Step 2: Feature Extraction ----
    feature_df, feature_names, metadata = extract_features_from_dataframe(df)
    feature_df.to_csv(f"{output_dir}/features.csv", index=False)

    # ---- Step 3: Clustering ----
    id_col = "account_id"
    account_ids = feature_df[id_col].tolist()
    x = feature_df[[c for c in feature_df.columns if c != id_col]].values.astype(float)

    try:
        cluster_cfg = ClusteringConfig(
            min_cluster_size=min_cluster_size,
            use_umap=True,
        )
        labels, probabilities, cluster_info = run_clustering(
            x,
            feature_names,
            config=cluster_cfg,
        )
        clustering_success = True
    except Exception:
        labels = np.full(len(account_ids), -1)
        clustering_success = False

    # ---- Step 4: Export ----
    if clustering_success:
        signatures = compute_cluster_signatures(x, labels, feature_names)
        export_results(labels, probabilities, account_ids, signatures, output_dir)
    else:
        pd.DataFrame({"account_id": account_ids, "cluster": -1}).to_csv(f"{output_dir}/cluster_result.csv", index=False)
        signatures = {}

    # ---- Step 5: Dashboard ----
    dashboard_path = None
    if clustering_success:
        try:
            dashboard_path = f"{output_dir}/fraud_pattern_dashboard.html"
            if "record_type" in df.columns:
                tx_count = int((df["record_type"] == 1).sum())
            else:
                tx_count = 0
            dash_cfg = DashboardConfig(
                cluster_result_csv=f"{output_dir}/cluster_result.csv",
                cluster_signatures_json=f"{output_dir}/cluster_signatures.json",
                output_path=dashboard_path,
                feature_dim=len(feature_names),
                algo_note=f"UMAP + HDBSCAN (min_cluster_size={min_cluster_size})",
                n_records=df.shape[0],
                n_txns=tx_count,
            )
            _render_dashboard(dash_cfg)
        except Exception:
            dashboard_path = None

    # ---- 汇总 ----
    result = {
        "status": "completed" if clustering_success else "partial",
        "n_accounts": metadata["n_accounts"],
        "n_features": len(feature_names),
        "has_feature_trade": metadata["has_feature_trade"],
        "output_dir": output_dir,
        "files": {
            "features": f"{output_dir}/features.csv",
            "cluster_result": f"{output_dir}/cluster_result.csv",
            "cluster_signatures": f"{output_dir}/cluster_signatures.json",
            "dashboard": dashboard_path,
        },
    }
    if clustering_success:
        result["n_clusters"] = cluster_info["n_clusters"]
        result["noise_ratio"] = cluster_info["noise_ratio"]
        result["cluster_sizes"] = cluster_info["cluster_sizes"]

    with open(f"{output_dir}/pipeline_summary.json", "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)

    return result
