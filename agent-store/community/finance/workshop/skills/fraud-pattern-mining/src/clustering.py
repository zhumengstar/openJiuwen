"""
涉案模式挖掘 - HDBSCAN 聚类模块

对账户级特征矩阵进行密度聚类，自动发现涉案模式。
"""

import json
import logging
import os
from dataclasses import dataclass

import numpy as np
import pandas as pd
from sklearn.metrics import silhouette_score
from sklearn.preprocessing import RobustScaler

logger = logging.getLogger(__name__)

try:
    import hdbscan

    HAS_HDBSCAN = True
except ImportError:
    HAS_HDBSCAN = False
    logger.warning("hdbscan 未安装。请运行: pip install hdbscan")


@dataclass
class ClusteringConfig:
    """HDBSCAN 聚类参数配置"""

    min_cluster_size: int = 5
    min_samples: int | None = None
    use_umap: bool = True
    umap_n_components: int = 8
    metric: str = "euclidean"
    cluster_selection_method: str = "eom"
    cluster_selection_epsilon: float = 0.0


def run_clustering(
    features: np.ndarray,
    feature_names: list[str],
    config: ClusteringConfig | None = None,
) -> tuple[np.ndarray, np.ndarray, dict]:
    """
    执行 HDBSCAN 聚类。

    Parameters
    ----------
    features : np.ndarray
        特征矩阵 (n_samples, n_features)
    feature_names : list
        特征名称列表
    config : ClusteringConfig, optional
        聚类参数配置，不传则使用默认值

    Returns
    -------
    labels : np.ndarray
        聚类标签 (-1 = 噪声)
    probabilities : np.ndarray
        簇归属概率
    info : dict
        聚类信息
    """
    if not HAS_HDBSCAN:
        raise ImportError("需要安装 hdbscan 库")

    if config is None:
        config = ClusteringConfig()

    n_samples = features.shape[0]
    min_samples = config.min_samples or config.min_cluster_size

    # 1. 缺失值处理
    x = np.nan_to_num(features, nan=0.0, posinf=0.0, neginf=0.0)

    # 2. 标准化
    scaler = RobustScaler()
    x_scaled = scaler.fit_transform(x)

    # 3. UMAP 降维（可选）
    reducer = None
    if config.use_umap:
        try:
            import umap

            n_neighbors = min(15, max(3, n_samples - 1))
            reducer = umap.UMAP(
                n_components=min(config.umap_n_components, x_scaled.shape[1] - 1, n_samples - 2),
                random_state=42,
                n_neighbors=n_neighbors,
                min_dist=0.1,
            )
            x_input = reducer.fit_transform(x_scaled)
            logger.info(f"  UMAP 降维: {x_scaled.shape[1]} → {x_input.shape[1]}")
        except ImportError:
            logger.info("  umap 未安装，跳过降维")
            x_input = x_scaled
    else:
        x_input = x_scaled

    # 4. HDBSCAN 聚类
    clusterer = hdbscan.HDBSCAN(
        min_cluster_size=config.min_cluster_size,
        min_samples=min_samples,
        metric=config.metric,
        cluster_selection_method=config.cluster_selection_method,
        cluster_selection_epsilon=config.cluster_selection_epsilon,
        prediction_data=True,
    )
    labels = clusterer.fit_predict(x_input)
    probabilities = clusterer.probabilities_

    # 5. 结果统计
    unique_labels = set(labels)
    n_clusters = len(unique_labels - {-1})
    noise_mask = labels == -1
    noise_ratio = noise_mask.mean()

    cluster_info = {
        "n_samples": n_samples,
        "n_clusters": n_clusters,
        "noise_count": int(noise_mask.sum()),
        "noise_ratio": float(noise_ratio),
        "cluster_sizes": {
            int(label_val): int((labels == label_val).sum()) for label_val in unique_labels if label_val != -1
        },
        "params": {
            "min_cluster_size": config.min_cluster_size,
            "min_samples": min_samples,
            "use_umap": config.use_umap,
        },
    }

    # 6. 轮廓系数
    if n_clusters >= 2:
        non_noise = labels != -1
        if non_noise.sum() > 1:
            try:
                cluster_info["silhouette_score"] = float(silhouette_score(x_input[non_noise], labels[non_noise]))
            except Exception:
                cluster_info["silhouette_score"] = None
    else:
        cluster_info["silhouette_score"] = None

    return labels, probabilities, cluster_info


def compute_cluster_signatures(
    features: np.ndarray,
    labels: np.ndarray,
    feature_names: list[str],
    n_top: int = 10,
) -> dict:
    """
    计算每个簇的特征签名（与全局均值的差异度）。
    """
    global_mean = np.mean(features, axis=0)
    global_std = np.std(features, axis=0)

    signatures = {}
    for label in np.unique(labels):
        if label == -1:
            continue
        mask = labels == label
        cluster_mean = np.mean(features[mask], axis=0)
        # effect_size: 该簇均值与全局均值的标准化差异
        effect_size = (cluster_mean - global_mean) / (global_std + 1e-10)

        top_idx = np.argsort(np.abs(effect_size))[-n_top:][::-1]

        sig = {
            "size": int(mask.sum()),
            "ratio": float(mask.sum() / len(labels)),
            "top_features": [
                {
                    "idx": int(i),
                    "name": feature_names[i] if i < len(feature_names) else f"feat_{i}",
                    "cluster_mean": float(round(cluster_mean[i], 4)),
                    "global_mean": float(round(global_mean[i], 4)),
                    "effect_size": float(round(effect_size[i], 4)),
                }
                for i in top_idx
            ],
        }
        signatures[int(label)] = sig

    return signatures


def grid_search(
    features_matrix: np.ndarray,
    min_sizes: list[int] = None,
    metric: str = "euclidean",
) -> dict:
    """
    网格搜索最优 HDBSCAN 参数。
    """
    if min_sizes is None:
        min_sizes = [3, 5, 8, 10, 15]

    best_score = -1
    best_params = {}

    for min_size in min_sizes:
        for ratio in [0.5, 0.75, 1.0]:
            min_samp = max(2, int(min_size * ratio))
            clusterer = hdbscan.HDBSCAN(
                min_cluster_size=min_size,
                min_samples=min_samp,
                metric=metric,
            )
            labels = clusterer.fit_predict(features_matrix)
            n_clusters = len(set(labels) - {-1})
            noise_ratio = (labels == -1).mean()

            if n_clusters >= 2:
                non_noise = labels != -1
                if non_noise.sum() > 1:
                    try:
                        score = silhouette_score(features_matrix[non_noise], labels[non_noise])
                        adjusted = score * (1 - noise_ratio) * np.log(n_clusters + 1)
                        if adjusted > best_score:
                            best_score = adjusted
                            best_params = {
                                "min_cluster_size": min_size,
                                "min_samples": min_samp,
                                "n_clusters": n_clusters,
                                "silhouette": float(score),
                                "noise_ratio": float(noise_ratio),
                                "adjusted_score": float(adjusted),
                            }
                    except Exception as exc:
                        logger.warning(f"grid_search silhouette failed: {exc}")

    return {"best_params": best_params}


def export_results(
    labels: np.ndarray,
    probabilities: np.ndarray,
    account_ids: list[str],
    signatures: dict,
    output_dir: str,
) -> None:
    """
    导出聚类结果 CSV 和特征签名 JSON。
    """
    os.makedirs(output_dir, exist_ok=True)

    # 聚类结果
    result_df = pd.DataFrame(
        {
            "account_id": account_ids,
            "cluster": labels,
            "probability": probabilities,
        }
    )
    result_df.to_csv(f"{output_dir}/cluster_result.csv", index=False)
    logger.info(f"  聚类结果: {output_dir}/cluster_result.csv")

    # 特征签名
    with open(f"{output_dir}/cluster_signatures.json", "w", encoding="utf-8") as f:
        json.dump(signatures, f, ensure_ascii=False, indent=2)
    logger.info(f"  特征签名: {output_dir}/cluster_signatures.json")
