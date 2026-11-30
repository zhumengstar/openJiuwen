#!/usr/bin/env python3
"""
涉案模式挖掘 Pipeline — 全流程自动化

流程:
  加载数据 → 解析 feature_trade → 特征聚合 → HDBSCAN 聚类 → 看板生成

使用方式:
  python scripts/pipeline.py --input data.csv --output ./output
"""

import argparse
import json
import logging
import os
import sys
import traceback
import warnings
from dataclasses import dataclass

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)

warnings.filterwarnings("ignore")

# 从 src/ 导入内部模块


@dataclass
class PipelineConfig:
    """Pipeline 运行参数配置"""

    input_path: str = ""
    output_dir: str = "./output"
    min_cluster_size: int = 5
    min_samples: int | None = None
    use_umap: bool = True
    grid_search_enabled: bool = False
    enable_dashboard: bool = True
    data_date_range: str = ""
    n_records: int = 0
    n_txns: int = 0
    total_inflow: float = 0.0
    total_outflow: float = 0.0


_src_path = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "src")
if _src_path not in sys.path:
    sys.path.append(_src_path)
from clustering import ClusteringConfig, compute_cluster_signatures, export_results, grid_search, run_clustering
from dashboard import DashboardConfig
from dashboard import generate_dashboard as render_dashboard
from feature_extraction import extract_features_from_dataframe, load_input_file, normalize_columns


def run_pipeline(
    cfg: PipelineConfig,
) -> dict:
    """
    全流程运行。
    """
    os.makedirs(cfg.output_dir, exist_ok=True)

    logger.info("=" * 60)
    logger.info("  涉案模式挖掘 Pipeline")
    logger.info("=" * 60)

    # ========== Step 1: Load ==========
    logger.info(f"\n[1/4] 加载数据: {cfg.input_path}")
    df = load_input_file(cfg.input_path)
    df = normalize_columns(df)
    logger.info(f"  原始数据: {df.shape[0]} 行 x {df.shape[1]} 列")
    logger.info(f"  列名: {list(df.columns)}")

    # ========== Step 2: Feature Extraction ==========
    logger.info(f"\n[2/4] 特征提取：解析 feature_trade → 账户级特征")
    feature_df, feature_names, metadata = extract_features_from_dataframe(df)
    logger.info(f"  账户数: {metadata['n_accounts']}")
    logger.info(f"  特征维数: {metadata['n_features']}")

    feature_df.to_csv(f"{cfg.output_dir}/features.csv", index=False)
    logger.info(f"  特征矩阵: {cfg.output_dir}/features.csv")

    # ========== Step 3: Clustering ==========
    logger.info(f"\n[3/4] HDBSCAN 聚类")
    id_col = "account_id"
    account_ids = feature_df[id_col].tolist()
    features_matrix = feature_df[[c for c in feature_df.columns if c != id_col]].values.astype(np.float64)

    # Grid search (optional)
    min_cluster_size = cfg.min_cluster_size
    min_samples = cfg.min_samples
    if cfg.grid_search_enabled and features_matrix.shape[0] >= 10:
        logger.info("  执行参数网格搜索...")
        search_result = grid_search(features_matrix)
        if search_result["best_params"]:
            bp = search_result["best_params"]
            _min_size = bp["min_cluster_size"]
            _min_samp = bp["min_samples"]
            _sil = bp.get("silhouette", "N/A")
            logger.info(f"  最佳: min_cluster_size={_min_size}, min_samples={_min_samp}, silhouette={_sil}")
            min_cluster_size = _min_size
            min_samples = _min_samp

    # Run clustering
    clustering_success = False
    signatures = {}
    try:
        cluster_cfg = ClusteringConfig(
            min_cluster_size=min_cluster_size,
            min_samples=min_samples,
            use_umap=cfg.use_umap,
        )
        labels, probabilities, cluster_info = run_clustering(
            features_matrix,
            feature_names,
            config=cluster_cfg,
        )
        clustering_success = True
    except Exception as e:
        logger.warning(f"  聚类失败: {e}")
        labels = np.full(len(account_ids), -1)

    if clustering_success:
        logger.info(f"\n  结果: {cluster_info['n_clusters']} 簇, 噪声={cluster_info['noise_ratio']:.1%}")
        if cluster_info.get("silhouette_score") is not None:
            logger.info(f"  轮廓系数: {cluster_info['silhouette_score']:.3f}")
        for cid, size in sorted(cluster_info["cluster_sizes"].items()):
            logger.info(f"  簇 {cid}: {size} 个账户")

    # ========== Step 4: Export ==========
    logger.info(f"\n[4/4] 导出结果")
    if clustering_success:
        signatures = compute_cluster_signatures(features_matrix, labels, feature_names)
        export_results(labels, probabilities, account_ids, signatures, cfg.output_dir)
    else:
        pd.DataFrame({"account_id": account_ids, "cluster": -1}).to_csv(
            f"{cfg.output_dir}/cluster_result.csv", index=False
        )

    # ========== Step 5: Dashboard ==========
    dashboard_path = None
    if cfg.enable_dashboard and clustering_success:
        try:
            dashboard_path = f"{cfg.output_dir}/fraud_pattern_dashboard.html"
            feat_dim = len(feature_names)

            # 计算统计量
            total_records = cfg.n_records or df.shape[0]
            if "record_type" in df.columns:
                tx_count = cfg.n_txns or int((df["record_type"] == 1).sum())
            else:
                tx_count = cfg.n_txns or 0

            dash_cfg = DashboardConfig(
                cluster_result_csv=f"{cfg.output_dir}/cluster_result.csv",
                cluster_signatures_json=f"{cfg.output_dir}/cluster_signatures.json",
                output_path=dashboard_path,
                data_date_range=cfg.data_date_range,
                feature_dim=feat_dim,
                algo_note=f"UMAP 降维 + HDBSCAN 密度聚类 (min_cluster_size={min_cluster_size})",
                n_records=total_records,
                n_txns=tx_count,
                total_inflow=cfg.total_inflow or 0.0,
                total_outflow=cfg.total_outflow or 0.0,
            )
            render_dashboard(dash_cfg)
        except Exception as e:
            logger.warning(f"  看板生成失败: {e}")
            traceback.print_exc()

    # ========== Summary ==========
    logger.info(f"\n" + "=" * 60)
    if clustering_success:
        logger.info(f"  完成！发现 {cluster_info['n_clusters']} 个潜在涉案模式")
    logger.info(f"  输出目录: {cfg.output_dir}")
    logger.info("=" * 60)

    result = {
        "status": "completed" if clustering_success else "partial",
        "n_accounts": metadata["n_accounts"],
        "n_features": len(feature_names),
        "has_feature_trade": metadata["has_feature_trade"],
        "output_dir": cfg.output_dir,
        "files": {
            "features": f"{cfg.output_dir}/features.csv",
            "cluster_result": f"{cfg.output_dir}/cluster_result.csv",
            "cluster_signatures": f"{cfg.output_dir}/cluster_signatures.json",
            "dashboard": dashboard_path,
        },
    }
    if clustering_success:
        result["n_clusters"] = cluster_info["n_clusters"]
        result["noise_ratio"] = cluster_info["noise_ratio"]
        result["cluster_sizes"] = cluster_info["cluster_sizes"]

    with open(f"{cfg.output_dir}/pipeline_summary.json", "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)

    return result


def main():
    parser = argparse.ArgumentParser(description="涉案模式挖掘 Pipeline")
    parser.add_argument("--input", required=True, help="输入文件 (CSV/XLSX)")
    parser.add_argument("--output", default="./output", help="输出目录")
    parser.add_argument("--min_cluster_size", type=int, default=5, help="HDBSCAN 最小簇大小")
    parser.add_argument("--min_samples", type=int, default=None, help="HDBSCAN min_samples")
    parser.add_argument("--no_umap", action="store_true", help="禁用 UMAP")
    parser.add_argument("--grid_search", action="store_true", help="启用网格搜索")
    parser.add_argument("--no_dashboard", action="store_true", help="不生成看板")
    parser.add_argument("--data_range", default="", help="数据时间范围（看板显示用）")
    args = parser.parse_args()

    cfg = PipelineConfig(
        input_path=args.input,
        output_dir=args.output,
        min_cluster_size=args.min_cluster_size,
        min_samples=args.min_samples,
        use_umap=not args.no_umap,
        grid_search_enabled=args.grid_search,
        enable_dashboard=not args.no_dashboard,
        data_date_range=args.data_range,
    )
    run_pipeline(cfg)


if __name__ == "__main__":
    main()
