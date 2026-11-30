import logging

logger = logging.getLogger(__name__)

import os
import re
import uuid

import requests
from dotenv import load_dotenv
from opensearchpy import OpenSearch, RequestsHttpConnection, helpers
from tqdm import tqdm

NEW_INDEX_NAME = "markdown_documents_index"  # 新索引名
MD_FOLDER = "./documents/mineru_output"  # 你的md文件夹路径

DIMENSION = 1024
BATCH_SIZE = 64

load_dotenv()
OPENSEARCH_HOST = os.environ["OPENSEARCH_HOST"]
OPENSEARCH_PORT = int(os.environ["OPENSEARCH_PORT"])
OPENSEARCH_USER = os.environ["OPENSEARCH_USER"]
OPENSEARCH_PASSWORD = os.environ["OPENSEARCH_PASSWORD"]
BGE_M3_MODEL_PATH = os.environ.get("BGE_M3_MODEL_PATH", "BAAI/bge-m3")

# ----------------- 工具函数：MD 转纯文本 -----------------


def markdown_to_plain_text(md_text):
    text = re.sub(r"#+\s?", "", md_text)
    text = re.sub(r"\*\*(.*?)\*\*", r"\1", text)
    text = re.sub(r"\*(.*?)\*", r"\1", text)
    text = re.sub(r"\[(.*?)\]\(.*?\)", r"\1", text)
    text = re.sub(r"!\[.*?\]\(.*?\)", "", text)
    text = re.sub(r"^\s*[-\*\+]\s+", "", text, flags=re.MULTILINE)
    return text.strip()


# ----------------- OpenSearch 连接 -----------------


def get_opensearch_client():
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
            raise RuntimeError("无法连接 OpenSearch")
        logger.info("✅ OpenSearch 连接成功")
        return client
    except Exception as e:
        logger.info(f"❌ 连接失败: {e}")
        raise


# ----------------- 嵌入服务调用 -----------------
EMBEDDING_SERVICE_URL = "http://localhost:8004"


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
            import numpy as np

            return np.array(embeddings)
        else:
            raise RuntimeError(f"嵌入服务返回错误: {result.get('message')}")
    except Exception as e:
        logger.info(f"❌ 调用嵌入服务失败: {e}")
        raise


# ----------------- 创建索引 -----------------


def create_markdown_index(client):
    index_body = {
        "settings": {"index": {"knn": True, "knn.algo_param.ef_search": 100}},
        "mappings": {
            "properties": {
                "id": {"type": "keyword"},
                "title": {"type": "text", "analyzer": "standard"},
                "content_md": {"type": "text", "analyzer": "standard"},
                "content": {"type": "text", "analyzer": "standard"},
                "file_type": {"type": "keyword"},
                "dense_vector": {
                    "type": "knn_vector",
                    "dimension": DIMENSION,
                    "method": {"name": "hnsw", "space_type": "l2", "engine": "faiss"},
                },
            }
        },
    }

    # 全部改成关键字参数
    if client.indices.exists(index=NEW_INDEX_NAME):
        logger.info(f"⚠️ 索引 {NEW_INDEX_NAME} 已存在，删除重建")
        client.indices.delete(index=NEW_INDEX_NAME)

    client.indices.create(index=NEW_INDEX_NAME, body=index_body)
    logger.info(f"✅ 新索引 {NEW_INDEX_NAME} 创建成功")


# ----------------- 批量入库 -----------------


def bulk_index_markdown(client):
    docs = []
    for filename in os.listdir(MD_FOLDER):
        if not filename.endswith(".md"):
            continue

        file_path = os.path.join(MD_FOLDER, filename)
        with open(file_path, encoding="utf-8") as f:
            content_md = f.read()

        title = os.path.splitext(filename)[0]
        content_plain = markdown_to_plain_text(content_md)

        docs.append(
            {
                "id": str(uuid.uuid4()),
                "title": title,
                "content_md": content_md,
                "content": content_plain,
                "file_type": "docx",
            }
        )

    logger.info(f"📄 读取到 {len(docs)} 个 Markdown 文件")

    actions = []
    for i in tqdm(range(0, len(docs), BATCH_SIZE), desc="向量化入库"):
        batch = docs[i: i + BATCH_SIZE]
        texts = [f"{d['title']} {d['content']}" for d in batch]

        # 调用嵌入服务获取向量
        embeddings = get_embeddings_from_service(texts)

        for d, emb in zip(batch, embeddings):
            actions.append(
                {
                    "_op_type": "index",
                    "_index": NEW_INDEX_NAME,
                    "_source": {
                        "id": d["id"],
                        "title": d["title"],
                        "content_md": d["content_md"],
                        "content": d["content"],
                        "file_type": d["file_type"],
                        "dense_vector": emb.tolist(),
                    },
                }
            )

    success, failed = helpers.bulk(client, actions, chunk_size=50, request_timeout=120)
    logger.info(f"\n🎉 完成！成功：{success} 个，失败：{failed} 个")


# ----------------- 主函数 -----------------


def main():
    logger.info("--- 开始批量导入 Markdown ---")
    client = None
    try:
        client = get_opensearch_client()
        create_markdown_index(client)
        bulk_index_markdown(client)
        logger.info("\n✅ 全部完成！")
    except Exception as e:
        logger.info(f"❌ 失败：{e}")
    finally:
        if client:
            client.close()


if __name__ == "__main__":
    main()
