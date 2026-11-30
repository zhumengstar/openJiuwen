import logging

logger = logging.getLogger(__name__)

import json
import warnings

import numpy as np
import pandas as pd
from hdbscan import HDBSCAN
from sentence_transformers import SentenceTransformer
from sklearn.metrics.pairwise import cosine_similarity

warnings.filterwarnings("ignore")  # 忽略无关警告


def chinese_text_clustering(json_input, output_excel_path="clustering_result.xlsx"):
    """
    中文文本聚类主函数
    :param json_input: 输入的JSON字符串/字典，格式包含originQuery.keyword和cnt字段
    :param output_excel_path: 输出Excel文件路径
    """
    # ---------------------- 1. 数据预处理 ----------------------
    # 处理输入（兼容JSON字符串或字典）
    if isinstance(json_input, str):
        data = json.loads(json_input)
    elif isinstance(json_input, list):
        data = json_input
    else:
        raise ValueError("输入必须是JSON字符串或包含指定格式的列表")

    # 提取文本和计数
    sentences = []
    cnt_list = []
    for item in data:
        keyword = item.get("originQuery.keyword", "")
        cnt = item.get("cnt", 0.0)
        if keyword:  # 过滤空文本
            sentences.append(keyword)
            cnt_list.append(cnt)

    if not sentences:
        raise ValueError("没有有效文本数据可聚类")

    # ---------------------- 2. 使用bge-m3向量化 ----------------------
    logger.info("加载bge-m3模型并生成文本向量...")
    # 加载bge-m3模型（使用你指定的本地路径）
    model = SentenceTransformer("./models/BAAI/bge-m3")
    # 生成向量（bge-m3会自动处理中文，生成高质量向量）
    embeddings = model.encode(
        sentences,
        normalize_embeddings=True,  # 归一化向量，提升余弦相似度计算效果
        batch_size=32,
        show_progress_bar=True,
    )

    # ---------------------- 3. 计算余弦相似度矩阵和距离矩阵 ----------------------
    logger.info("计算余弦相似度矩阵和距离矩阵...")
    # 余弦相似度矩阵（值范围：[-1,1]，越接近1越相似）
    cos_sim_matrix = cosine_similarity(embeddings)

    distance_matrix = 1 - cos_sim_matrix
    distance_matrix = distance_matrix.astype(np.float64)

    # ---------------------- 4. HDBSCAN聚类 ----------------------
    logger.info("执行HDBSCAN聚类...")
    # 初始化HDBSCAN（优化参数，提升鲁棒性）
    hdbscan_cluster = HDBSCAN(
        metric="precomputed",  # 使用预计算的距离矩阵
        min_cluster_size=2,  # 最小聚类大小（可根据数据量调整）
        min_samples=1,  # 最小样本数
        allow_single_cluster=False,  # 允许单聚类（避免少量数据报错）
        cluster_selection_epsilon=0.1,  # 聚类选择阈值（可调整）
    )

    # 处理极端情况：仅1条数据时直接标记为0类（避免HDBSCAN返回噪声）
    if len(sentences) == 1:
        cluster_labels = np.array([0])
    else:
        # 执行聚类
        cluster_labels = hdbscan_cluster.fit_predict(distance_matrix)

    # ---------------------- 5. 结果整理与输出 ----------------------
    logger.info("生成Excel结果文件...")
    # 整理结果数据
    result_df = pd.DataFrame(
        {
            "sentence": sentences,
            "cnt": cnt_list,
            "cluster": cluster_labels,  # -1表示噪声点（不属于任何聚类）
        }
    )

    # 保存到Excel
    result_df.to_excel(output_excel_path, index=False)
    logger.info(f"聚类完成！结果已保存至：{output_excel_path}")

    # 输出聚类统计信息
    cluster_stats = result_df["cluster"].value_counts()
    logger.info("\n聚类统计：")
    logger.info(f"总文本数：{len(sentences)}")
    logger.info(f"聚类数量（不含噪声）：{len(cluster_stats) - (1 if -1 in cluster_stats else 0)}")
    logger.info(f"噪声点数量：{cluster_stats.get(-1, 0)}")
    logger.info("\n各聚类包含文本数：")
    logger.info(cluster_stats)

    return result_df


# ---------------------- 示例使用 ----------------------
if __name__ == "__main__":
    # 读取本地JSON文件（保留你的原有逻辑）
    with open("./data_src/rewrite_result_count.json", encoding="utf-8") as f:
        sample_input = json.load(f)

    # 执行聚类
    result = chinese_text_clustering(json_input=sample_input, output_excel_path="chinese_clustering_result_01.xlsx")
