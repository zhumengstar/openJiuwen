import logging

logger = logging.getLogger(__name__)

import os

import numpy as np
import requests
from dotenv import load_dotenv
from opensearchpy import OpenSearch, RequestsHttpConnection

load_dotenv()

# --- 配置 ---

# 嵌入服务URL
EMBEDDING_SERVICE_URL = os.environ.get("EMBEDDING_SERVICE_URL", "http://localhost:8004")

# OpenSearch 索引配置
OPENSEARCH_INDEX = os.environ.get("OPENSEARCH_INDEX_FILTER", "faq_search_index_l2")

# 全局变量，将在启动时被初始化
opensearch_client = None

# 阈值配置
DENSE_SEARCH_MIN_SCORE_FILTER = float(os.environ.get("DENSE_SEARCH_MIN_SCORE_FILTER", 0.73))
RERANK_MIN_SCORE_FILTER = float(os.environ.get("RERANK_MIN_SCORE_FILTER", 0.5))

# 重排序服务URL
RERANK_API_URL = os.environ.get("RERANK_API_URL")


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


def filter_startup_event():
    """
    在服务启动时执行的初始化逻辑。
    """
    global opensearch_client

    logger.info(f"DEBUG: startup_event called in process ID: {os.getpid()}")

    # 1. OpenSearch 客户端
    try:
        opensearch_client = OpenSearch(
            hosts=[{"host": os.environ["OPENSEARCH_HOST"], "port": int(os.environ["OPENSEARCH_PORT"])}],
            http_auth=(os.environ["OPENSEARCH_USER"], os.environ["OPENSEARCH_PASSWORD"]),
            use_ssl=True,
            verify_certs=False,
            ssl_show_warn=False,
            connection_class=RequestsHttpConnection,
        )
        # 检查连接
        if not opensearch_client.ping():
            raise RuntimeError("无法 PING 通 OpenSearch 服务。")
        logger.info("✅ OpenSearch 连接成功")
    except Exception as e:
        logger.info(f"❌ OpenSearch 连接失败: {e}")
        raise RuntimeError(f"OpenSearch 连接失败: {e}") from e


class Retriever:
    @staticmethod
    def search(query: str, top_k: int = 20):
        """
        执行检索并返回结果和重排信息

        Returns:
            dict: {
                'results': List[Document],
                'reranked': bool,
                'rerank_info': str
            }
        """
        if not opensearch_client:
            raise RuntimeError("服务未正确初始化，无法执行搜索。")

        # --- 步骤1: 向量化查询 ---
        logger.info(f"DEBUG: search method called in process ID: {os.getpid()}")
        logger.info("DEBUG: Using fastAPI embedding service.")
        try:
            # 调用嵌入服务获取查询向量
            embeddings = get_embeddings_from_service([query])
            query_embedding = embeddings[0]
            logger.info("DEBUG: embedding service call completed successfully.")
        except Exception as e:
            logger.info(f"ERROR: During embedding service call: {e}")
            import traceback

            traceback.print_exc()
            raise

        # --- 步骤2: OpenSearch 向量检索 ---
        search_body = {
            "size": top_k,
            "query": {"knn": {"dense_vector": {"vector": query_embedding.tolist(), "k": top_k}}},
        }

        response = opensearch_client.search(index=OPENSEARCH_INDEX, body=search_body)

        hits = response["hits"]["hits"]
        # 应用稠密检索阈值过滤
        filtered_hits = [hit for hit in hits if hit.get("_score", 0) >= DENSE_SEARCH_MIN_SCORE_FILTER]
        if not filtered_hits:
            return {"results": [], "reranked": False, "rerank_info": "无结果通过稠密检索阈值过滤"}

        # 准备重排序的输入
        support_set = [
            {"text": hit["_source"].get("text", hit["_source"].get("pitch", "")) or "", "label": str(i)}
            for i, hit in enumerate(filtered_hits)
        ]
        original_docs = {str(i): hit["_source"] for i, hit in enumerate(filtered_hits)}

        # --- 步骤3: 调用API进行重排序 ---
        if not RERANK_API_URL:
            logger.info("⚠️ 未配置重排序服务URL，将直接返回召回结果。")
            return {
                "results": [
                    {
                        "content": doc.get("pitch", doc.get("text")) or "",
                        "score": hit.get("_score", 0.0),
                        "topic": (doc.get("topic") or ""),
                        "purpose": (doc.get("purpose") or ""),
                    }
                    for hit, doc in zip(filtered_hits, original_docs.values())
                ],
                "reranked": False,
                "rerank_info": "未配置重排序服务",
            }

        rerank_request = {"query_set": [query], "support_set": support_set}

        try:
            rerank_response = requests.post(RERANK_API_URL, json=rerank_request, timeout=30)
            rerank_response.raise_for_status()
            rerank_data = rerank_response.json()

            if rerank_data and rerank_data.get("data"):
                reranked_scores = {res["label"]: res["score"] for res in rerank_data["data"][0].get("results", [])}

                # 过滤低于阈值的重排序结果
                filtered_reranked_scores = {}
                for label, score in reranked_scores.items():
                    if score >= RERANK_MIN_SCORE_FILTER:
                        filtered_reranked_scores[label] = score

                # 打印重排序提醒
                logger.info(
                    f"🔄 [重排序] 已执行重排序！召回 {len(filtered_hits)} 条，"
                    f"重排序后保留 {len(filtered_reranked_scores)} 条（阈值: {RERANK_MIN_SCORE_FILTER}）"
                )

                combined_results = []
                for label, doc in original_docs.items():
                    if label in filtered_reranked_scores:
                        combined_results.append(
                            {
                                "content": doc.get("pitch", doc.get("text")) or "",
                                "score": filtered_reranked_scores[label],
                                "topic": (doc.get("topic") or ""),
                                "purpose": (doc.get("purpose") or ""),
                            }
                        )

                final_results = sorted(combined_results, key=lambda x: x["score"], reverse=True)
                return {
                    "results": final_results,
                    "reranked": True,
                    "rerank_info": (
                        f"召回 {len(filtered_hits)} 条，"
                        f"重排序后保留 {len(filtered_reranked_scores)} 条（阈值: {RERANK_MIN_SCORE_FILTER}）"
                    ),
                }

        except requests.RequestException as e:
            logger.info(f"❌ 调用重排序服务失败: {e}")

        # 降级：返回未重排序的结果
        return {
            "results": [
                {
                    "content": doc.get("pitch", doc.get("text")) or "",
                    "score": hit.get("_score", 0.0),
                    "topic": (doc.get("topic") or ""),  # 确保即使为None也返回空字符串
                    "purpose": (doc.get("purpose") or ""),  # 确保即使为None也返回空字符串
                }
                for hit, doc in zip(filtered_hits, original_docs.values())
            ],
            "reranked": False,
            "rerank_info": "重排序服务调用失败，使用原始召回结果",
        }


filter_retriever_instance = Retriever()
