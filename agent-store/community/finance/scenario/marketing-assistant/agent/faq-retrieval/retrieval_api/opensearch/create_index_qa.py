import logging

logger = logging.getLogger(__name__)

import json
import os

import numpy as np
import requests
from dotenv import load_dotenv
from opensearchpy import OpenSearch, RequestsHttpConnection, helpers
from tqdm import tqdm

# --- 配置 ---
# 加载 .env 文件中的环境变量
load_dotenv()

# OpenSearch 连接信息
OPENSEARCH_HOST = os.environ["OPENSEARCH_HOST"]
OPENSEARCH_PORT = int(os.environ["OPENSEARCH_PORT"])
OPENSEARCH_USER = os.environ["OPENSEARCH_USER"]
OPENSEARCH_PASSWORD = os.environ["OPENSEARCH_PASSWORD"]

# Embedding服务配置
EMBEDDING_SERVICE_URL = "http://localhost:8004"
# BGE-M3 模型的向量维度
DIMENSION = 1024
# 批量处理大小，可根据显存大小调整
BATCH_SIZE = 64

# 数据文件和索引配置 - 需要修改时直接修改这里
DATA_FILE_PATH = "./documents/all_self_QA.json"  # 数据文件路径
INDEX_NAME = "faq_search_index_l1"  # 索引名称

# --- 脚本核心功能 ---


def get_opensearch_client():
    """初始化并返回一个 OpenSearch 客户端实例"""
    try:
        client = OpenSearch(
            hosts=[{"host": OPENSEARCH_HOST, "port": OPENSEARCH_PORT}],
            http_auth=(OPENSEARCH_USER, OPENSEARCH_PASSWORD),
            use_ssl=True,
            verify_certs=False,
            ssl_show_warn=False,
            connection_class=RequestsHttpConnection,
        )
        if not client.ping():
            raise RuntimeError("无法 PING 通 OpenSearch 服务。请检查连接配置。")
        logger.info("✅ OpenSearch 连接成功")
        return client
    except Exception as e:
        logger.info(f"❌ OpenSearch 连接失败: {e}")
        raise


def get_embeddings_from_service(texts):
    """
    调用嵌入服务获取文本向量
    :param texts: 文本列表
    :return: 嵌入向量列表 (numpy array)
    """
    try:
        response = requests.post(f"{EMBEDDING_SERVICE_URL}/emb/embed", json={"texts": texts}, timeout=120)
        response.raise_for_status()
        result = response.json()

        if result.get("code") == 200:
            embeddings = [item["embedding"] for item in result["data"]]
            return np.array(embeddings)
        else:
            raise RuntimeError(f"嵌入服务返回错误: {result.get('message')}")
    except Exception as e:
        logger.info(f"❌ 调用嵌入服务失败: {e}")
        raise


def create_opensearch_index(client, index_name):
    """在 OpenSearch 中创建索引"""
    index_body = {
        "settings": {"index": {"knn": True, "knn.algo_param.ef_search": 100}},
        "mappings": {
            "properties": {
                "pk": {"type": "keyword"},
                "comid": {"type": "keyword"},
                "comcode": {"type": "keyword"},
                "group_type": {"type": "keyword"},
                "purpose": {"type": "keyword"},
                "topic": {"type": "keyword"},
                "text": {"type": "text", "analyzer": "standard"},
                "pitch": {"type": "text", "analyzer": "standard"},
                "process": {"type": "keyword"},  # 添加 process 字段，兼容 all_gl.json 格式
                "dense_vector": {
                    "type": "knn_vector",
                    "dimension": DIMENSION,
                    "method": {
                        "name": "hnsw",
                        "space_type": "l2",
                        "engine": "faiss",
                        "parameters": {"ef_construction": 256, "m": 48},
                    },
                },
            }
        },
    }

    try:
        if client.indices.exists(index=index_name):
            logger.info(f"⚠️ 索引 '{index_name}' 已存在，将执行删除操作...")
            client.indices.delete(index=index_name)
            logger.info(f"🗑️ 索引 '{index_name}' 删除成功。")

        client.indices.create(index=index_name, body=index_body)
        logger.info(f"✅ 索引 '{index_name}' 创建成功。")

    except Exception as e:
        logger.info(f"❌ 索引创建失败: {e}")
        raise


def index_data(client):
    """读取JSON文件，批量生成向量并批量索引到OpenSearch"""
    logger.info(f"📄 开始读取数据文件: {DATA_FILE_PATH}")
    with open(DATA_FILE_PATH, encoding="utf-8") as f:
        data = json.load(f)
    logger.info(f"🔍 共读取到 {len(data)} 条记录。")

    # 提取有效的pitch文本
    valid_docs = []
    for doc in data:
        pitch = doc.get("pitch")
        if pitch and pitch != "null" and str(pitch).strip():
            valid_docs.append(doc)
        else:
            pass

    logger.info(f"ℹ️ 其中 {len(valid_docs)} 条记录需要向量化，其余记录使用零向量。")

    actions = []
    logger.info(f"⏳ 开始处理数据 (每批 {BATCH_SIZE} 条)...")

    # 先处理需要向量化的文档
    if valid_docs:
        for i in tqdm(range(0, len(valid_docs), BATCH_SIZE), desc="向量化进度"):
            batch_docs = valid_docs[i: i + BATCH_SIZE]
            pitch_texts = [doc["pitch"] for doc in batch_docs]

            # 调用嵌入服务获取向量
            embeddings = get_embeddings_from_service(pitch_texts)

            # 为当前批次准备 bulk 操作
            for doc, embedding in zip(batch_docs, embeddings):
                source_data = {
                    "pk": doc.get("pk"),
                    "comid": doc.get("comid"),
                    "comcode": doc.get("comcode"),
                    "group_type": doc.get("group_type"),
                    "purpose": doc.get("purpose"),
                    "topic": doc.get("topic"),
                    "text": doc.get("text"),
                    "pitch": doc.get("pitch"),
                    "dense_vector": embedding.tolist(),
                }
                if "process" in doc:
                    source_data["process"] = doc.get("process")

                action = {"_op_type": "index", "_index": INDEX_NAME, "_source": source_data}
                actions.append(action)

    # 处理不需要向量化的文档（使用零向量）
    zero_vector_docs = []
    for doc in data:
        pitch = doc.get("pitch")
        if not pitch or pitch == "null" or not str(pitch).strip():
            zero_vector_docs.append(doc)
    if zero_vector_docs:
        zero_vector = [0.0] * DIMENSION
        for doc in zero_vector_docs:
            source_data = {
                "pk": doc.get("pk"),
                "comid": doc.get("comid"),
                "comcode": doc.get("comcode"),
                "group_type": doc.get("group_type"),
                "purpose": doc.get("purpose"),
                "topic": doc.get("topic"),
                "text": doc.get("text"),
                "pitch": doc.get("pitch"),
                "dense_vector": zero_vector,
            }
            if "process" in doc:
                source_data["process"] = doc.get("process")

            action = {"_op_type": "index", "_index": INDEX_NAME, "_source": source_data}
            actions.append(action)

    logger.info(f"⚙️ 准备了 {len(actions)} 个操作，开始批量索引到 OpenSearch...")
    try:
        success, failed = helpers.bulk(client, actions, chunk_size=500, request_timeout=200)
        logger.info(f"✅ 批量索引完成！成功: {success}, 失败: {failed}")
        if failed:
            logger.info("⚠️ 注意：有部分文档索引失败，请检查OpenSearch日志。")
    except Exception as e:
        logger.info(f"❌ 批量索引过程中发生严重错误: {e}")
        raise


def main():
    """主执行函数"""
    logger.info("--- 开始执行数据索引任务 ---")
    logger.info(f"📁 数据文件: {DATA_FILE_PATH}")
    logger.info(f"📋 索引名称: {INDEX_NAME}")

    client = None
    try:
        client = get_opensearch_client()
        create_opensearch_index(client, INDEX_NAME)
        index_data(client)
        logger.info("\n🎉 所有任务执行完毕！")
    except Exception as e:
        logger.info(f"\n💥 任务执行失败: {e}")
    finally:
        if client:
            client.close()
            logger.info("🔌 OpenSearch 连接已关闭。")


if __name__ == "__main__":
    main()
