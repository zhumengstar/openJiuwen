---
name: hdbscan-clustering
description: HDBSCAN 特征空间聚类 — 在特征空间中进行密度聚类以发现涉案模式
---

# HDBSCAN 特征空间聚类

## HDBSCAN 原理简介

HDBSCAN（Hierarchical Density-Based Spatial Clustering of Applications with Noise）是在 DBSCAN 基础上扩展的层次密度聚类算法。

**核心思想**：
1. 将数据点映射到密度空间
2. 构建最小生成树（MST）
3. 通过层次聚类构建聚类树
4. 从树中提取最稳定的簇

> 优势：自动发现簇数、检测噪声点、层次化簇结构、对密度不均适应好

---

## 参数详解

### min_cluster_size（核心参数）
- **含义**：一个簇最少包含的样本数
- **默认**：5
- **调参**：
  - 涉案模式挖掘时，设为 `5~15`
  - 希望发现细粒度模式 → 较小值（3~5）
  - 希望发现通用模式 → 较大值（10~20）
  - **建议**：从 5 开始，每次 +3 递增，观察簇数量变化

### min_samples（关键参数）
- **含义**：一个点被视为核心点时其邻域内最少样本数
- **默认**：等于 `min_cluster_size`
- **调参**：
  - 值越大，对噪声容忍度越高，簇越少
  - 值越小，发现更多细节簇
  - **建议**：通常设为 `min_cluster_size` 的 50%~100%

### cluster_selection_epsilon（可选）
- **含义**：簇选择的最大距离阈值
- **默认**：0（不限制）
- **调参**：
  - 设为大于 0 的值可合并距离相近的簇
  - 涉案场景推荐从 0 开始，观察结果后再调整

### metric（距离度量）
- **常用**：`euclidean` / `manhattan` / `cosine`
- **建议**：
  - 标准化后的特征 → `euclidean`
  - 稀疏高维特征 → `cosine`
  - 当特征维度涵盖金额、频次等不同量纲时 → 标准化后用 `euclidean`

---

## 预处理流程

```python
from sklearn.preprocessing import StandardScaler, RobustScaler
from sklearn.decomposition import PCA
import umap

# 1. 缺失值处理
X = fill_missing_values(X)  # 均值填充或中位数填充

# 2. 异常值裁剪（可选）
X = np.clip(X, np.percentile(X, 1, axis=0), np.percentile(X, 99, axis=0))

# 3. 标准化（HDBSCAN 对距离敏感，务必标准化）
# RobustScaler 对异常值更鲁棒
scaler = RobustScaler()
X_scaled = scaler.fit_transform(X)

# 4. 降维（特征维度过高时，建议降至 10~50 维）
# UMAP 保持局部结构，优于 PCA
reducer = umap.UMAP(n_components=10, random_state=42)
X_reduced = reducer.fit_transform(X_scaled)
```

---

## 聚类运行

```python
import hdbscan

clusterer = hdbscan.HDBSCAN(
    min_cluster_size=5,
    min_samples=5,
    cluster_selection_epsilon=0.0,
    metric='euclidean',
    cluster_selection_method='eom',  # 'eom' (默认) 或 'leaf'
    prediction_data=True,  # 生成 soft cluster 概率
)
cluster_labels = clusterer.fit_predict(X_scaled)

# cluster_labels = -1 表示噪声点 (noise)
# cluster_labels = 0, 1, 2, ... 为各簇编号
```

**cluster_selection_method**：
| 方法 | 行为 | 适用场景 |
|------|------|---------|
| `eom` (Excess of Mass) | 选取最稳定、最突出的簇 | 通用场景（默认） |
| `leaf` | 选取层次中所有叶节点簇 | 发现细粒度、高度细分模式 |

---

## 聚类结果评估

### 内部评估指标（无需标签）

| 指标 | 说明 | 取值范围 | 用法 |
|------|------|---------|------|
| **Silhouette Score** | 轮廓系数：簇内紧密度 vs 簇间分离度 | [-1, 1] | > 0.3 可接受 > 0.5 良好 |
| **Davies-Bouldin Index** | 簇间相似度均值 | [0, ∞) | 越小越好 |
| **Calinski-Harabasz Index** | 簇间方差 / 簇内方差比值 | [0, ∞) | 越大越好 |
| **DBSCAN Noise Ratio** | 噪声占比 | [0, 1] | < 0.3 可接受 |

### 业务评估指标（需领域知识）

| 指标 | 说明 |
|------|------|
| **簇内纯净度** | 簇内黑样本比例（如已知部分标签） |
| **模式可解释性** | 领域专家是否能理解该簇的含义 |
| **规则可落地性** | 能否从簇特征提炼出可执行的规则 |
| **稳定性** | 多次运行结果的 Jaccard 相似度 > 0.7 |

---

## 聚类结果后处理

### 2D 可视化
```python
import matplotlib.pyplot as plt
import seaborn as sns

# 用 UMAP 降到 2D 用于可视化
viz_reducer = umap.UMAP(n_components=2, random_state=42)
X_viz = viz_reducer.fit_transform(X_scaled)

plt.figure(figsize=(12, 8))
sns.scatterplot(
    x=X_viz[:, 0], y=X_viz[:, 1],
    hue=cluster_labels,
    palette='tab20',
    legend='full',
    alpha=0.7
)
plt.title('HDBSCAN Clustering Result (UMAP 2D Projection)')
plt.show()
```

### 簇内特征分布分析
对每个簇，计算每个特征的均值，与全局均值对比，找出差异化最大的 Top-K 特征：

```python
def get_cluster_signature(X, labels, feature_names):
    """计算每个簇的特征签名"""
    unique_labels = set(labels) - {-1}  # 排除噪声
    global_mean = np.mean(X, axis=0)
    global_std = np.std(X, axis=0)
    
    signatures = {}
    for label in unique_labels:
        mask = labels == label
        cluster_mean = np.mean(X[mask], axis=0)
        # 计算差异倍数 (Effect Size)
        effect_size = (cluster_mean - global_mean) / (global_std + 1e-10)
        top_features = np.argsort(np.abs(effect_size))[-10:][::-1]
        
        signatures[label] = {
            'size': mask.sum(),
            'top_features': [(feature_names[i], round(cluster_mean[i], 4), round(effect_size[i], 4))
                           for i in top_features]
        }
    return signatures
```

### 簇中心样本提取
```python
def get_cluster_centroids(X_scaled, X_original, labels, cluster_id, n=5):
    """提取距簇中心最近的 n 个样本"""
    mask = labels == cluster_id
    cluster_points = X_scaled[mask]
    centroid = np.mean(cluster_points, axis=0)
    dists = np.linalg.norm(cluster_points - centroid, axis=1)
    closest_idx = np.argsort(dists)[:n]
    # 返回原始数据的索引
    original_idx = np.where(mask)[0][closest_idx]
    return original_idx
```

---

## 参数调优策略

### 网格搜索 + 内部评估

```python
from sklearn.metrics import silhouette_score

def tune_hdbscan(X, min_sizes=[5, 10, 15, 20], min_samples_ratios=[0.5, 0.75, 1.0]):
    best_score, best_params = -1, {}
    
    for min_size in min_sizes:
        for ratio in min_samples_ratios:
            min_samp = max(2, int(min_size * ratio))
            clusterer = hdbscan.HDBSCAN(
                min_cluster_size=min_size,
                min_samples=min_samp,
                metric='euclidean'
            )
            labels = clusterer.fit_predict(X)
            
            n_clusters = len(set(labels) - {-1})
            noise_ratio = (labels == -1).mean()
            
            if n_clusters >= 2:
                score = silhouette_score(X, labels)
                # 综合考虑轮廓系数、簇数和噪声比
                adjusted = score * (1 - noise_ratio) * np.log(n_clusters + 1)
                
                if adjusted > best_score:
                    best_score = adjusted
                    best_params = {
                        'min_cluster_size': min_size,
                        'min_samples': min_samp,
                        'n_clusters': n_clusters,
                        'silhouette': score,
                        'noise_ratio': noise_ratio
                    }
    return best_params
```

---

## 常见问题

### Q1: 噪声点太多（> 50%）
- **原因**：`min_cluster_size` 太大 或 `min_samples` 太大
- **解决**：逐步减小这两个参数

### Q2: 所有样本聚为一类
- **原因**：特征区分度不够，或 `cluster_selection_epsilon` 太大
- **解决**：检查特征有效性，降低 epsilon 或改用 `leaf` 选择方法

### Q3: 同一涉案模式被拆分成多个簇
- **原因**：模式内有子类型，或参数过小
- **解决**：增大 `min_cluster_size`，或在 LLM 语义总结阶段判断是否可合并

### Q4: 不同模式的样本混在一起
- **原因**：特征表达力不足
- **解决**：增加新特征、提升降维参数、或优化特征标准化方案
