#!/usr/bin/env python3
"""
测试 QA 索引查询脚本
用于验证 faq_search_index_l2 索引是否成功入库并可以正常向量检索
"""

import logging

logger = logging.getLogger(__name__)

import os

import requests
from dotenv import load_dotenv
from opensearchpy import OpenSearch, RequestsHttpConnection

# --- 配置 ---
load_dotenv()

# OpenSearch 连接信息
OPENSEARCH_HOST = os.environ["OPENSEARCH_HOST"]
OPENSEARCH_PORT = int(os.environ["OPENSEARCH_PORT"])
OPENSEARCH_USER = os.environ["OPENSEARCH_USER"]
OPENSEARCH_PASSWORD = os.environ["OPENSEARCH_PASSWORD"]

# 索引名称（必须与 create_index_qa.py 中的一致）
INDEX_NAME = "faq_search_index_l2"

# Embedding服务配置
EMBEDDING_SERVICE_URL = "http://localhost:8004"

# --- 核心功能 ---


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


def get_embedding_from_service(text):
    """
    调用嵌入服务获取单个文本的向量
    :param text: 文本
    :return: 嵌入向量 (list)
    """
    try:
        response = requests.post(f"{EMBEDDING_SERVICE_URL}/emb/embed", json={"texts": [text]}, timeout=120)
        response.raise_for_status()
        result = response.json()

        if result.get("code") == 200:
            return result["data"][0]["embedding"]
        else:
            raise RuntimeError(f"嵌入服务返回错误: {result.get('message')}")
    except Exception as e:
        logger.info(f"❌ 调用嵌入服务失败: {e}")
        raise


def check_index_stats(client):
    """检查索引统计信息"""
    try:
        # 使用count API获取文档数量
        count_result = client.count(index=INDEX_NAME)
        doc_count = count_result["count"]
        logger.info(f"\n📊 索引统计信息:")
        logger.info(f"   索引名称: {INDEX_NAME}")
        logger.info(f"   文档总数: {doc_count}")
        logger.info(f"   状态: {'✅ 存在' if doc_count > 0 else '⚠️ 空索引'}")
        return doc_count
    except Exception as e:
        logger.info(f"❌ 获取索引统计信息失败: {e}")
        return 0


def vector_search(client, query_text, top_k=5):
    """使用向量搜索进行查询"""
    logger.info(f"\n{'=' * 70}")
    logger.info(f"🔍 向量搜索查询: '{query_text}'")
    logger.info(f"📊 返回前 {top_k} 条结果")
    logger.info(f"{'=' * 70}")

    # 生成查询向量
    query_embedding = get_embedding_from_service(query_text)

    # 构建KNN查询
    search_body = {"size": top_k, "query": {"knn": {"dense_vector": {"vector": query_embedding, "k": top_k}}}}

    try:
        response = client.search(index=INDEX_NAME, body=search_body)
        hits = response["hits"]["hits"]

        logger.info(f"\n✅ 搜索完成，找到 {len(hits)} 条结果")

        if len(hits) == 0:
            logger.info("⚠️ 未找到匹配结果，可能索引为空或查询不匹配")
            return

        for idx, hit in enumerate(hits):
            source = hit["_source"]
            score = hit["_score"]

            logger.info(f"\n{'─' * 70}")
            logger.info(f"📌 结果 #{idx + 1}")
            logger.info(f"🆔 文档ID: {hit['_id']}")
            logger.info(f"🎯 相似度得分: {score:.4f}")
            logger.info(f"🏢 公司ID: {source.get('comid', 'N/A')}")
            logger.info(f"📋 公司代码: {source.get('comcode', 'N/A')}")
            logger.info(f"🏷️  分组类型: {source.get('group_type', 'N/A')}")
            logger.info(f"🎯 用途: {source.get('purpose', 'N/A')}")
            logger.info(f"📝 主题: {source.get('topic', 'N/A')}")

            # 显示 pitch 内容
            pitch = source.get("pitch", "")
            if pitch:
                logger.info(f"\n💬 Pitch 内容:")
                logger.info(f"   {pitch[:200]}{'...' if len(pitch) > 200 else ''}")

            # 显示 text 内容
            text = source.get("text", "")
            if text:
                logger.info(f"\n📄 Text 内容:")
                logger.info(f"   {text[:200]}{'...' if len(text) > 200 else ''}")

            logger.info(f"{'─' * 70}")

    except Exception as e:
        logger.info(f"❌ 向量搜索失败: {e}")


def hybrid_search(client, query_text, top_k=5):
    """混合搜索：向量搜索 + 文本搜索"""
    logger.info(f"\n{'=' * 70}")
    logger.info(f"🔍 混合搜索查询: '{query_text}'")
    logger.info(f"📊 返回前 {top_k} 条结果")
    logger.info(f"{'=' * 70}")

    # 生成查询向量
    query_embedding = get_embedding_from_service(query_text)

    # 构建混合查询
    search_body = {
        "size": top_k,
        "query": {
            "bool": {
                "should": [
                    {"knn": {"dense_vector": {"vector": query_embedding, "k": top_k}}},
                    {"multi_match": {"query": query_text, "fields": ["text", "pitch"], "type": "best_fields"}},
                ]
            }
        },
    }

    try:
        response = client.search(index=INDEX_NAME, body=search_body)
        hits = response["hits"]["hits"]

        logger.info(f"\n✅ 搜索完成，找到 {len(hits)} 条结果")

        if len(hits) == 0:
            logger.info("⚠️ 未找到匹配结果，可能索引为空或查询不匹配")
            return

        for idx, hit in enumerate(hits):
            source = hit["_source"]
            score = hit["_score"]

            logger.info(f"\n{'─' * 70}")
            logger.info(f"📌 结果 #{idx + 1}")
            logger.info(f"🆔 文档ID: {hit['_id']}")
            logger.info(f"🎯 相似度得分: {score:.4f}")
            logger.info(f"🏢 公司ID: {source.get('comid', 'N/A')}")
            logger.info(f"📋 公司代码: {source.get('comcode', 'N/A')}")
            logger.info(f"🏷️  分组类型: {source.get('group_type', 'N/A')}")
            logger.info(f"🎯 用途: {source.get('purpose', 'N/A')}")
            logger.info(f"📝 主题: {source.get('topic', 'N/A')}")

            # 显示 pitch 内容
            pitch = source.get("pitch", "")
            if pitch:
                logger.info(f"\n💬 Pitch 内容:")
                logger.info(f"   {pitch[:200]}{'...' if len(pitch) > 200 else ''}")

            logger.info(f"{'─' * 70}")

    except Exception as e:
        logger.info(f"❌ 混合搜索失败: {e}")


def main():
    """主执行函数"""
    logger.info("=" * 70)
    logger.info("🧪 QA 索引查询测试脚本")
    logger.info("=" * 70)

    client = None

    try:
        # 1. 连接 OpenSearch
        client = get_opensearch_client()

        # 2. 检查索引状态
        doc_count = check_index_stats(client)

        if doc_count == 0:
            logger.info("\n⚠️ 索引为空，请先运行 create_index_qa.py 进行数据入库")
            return

        # 3. 执行测试查询
        test_queries = ["退保", "多少钱", "怎么办", "续保", "金融科技"]

        logger.info(f"\n📝 将执行 {len(test_queries)} 个测试查询...")

        for query in test_queries:
            # 向量搜索
            vector_search(client, query, top_k=3)

            # 混合搜索（可选）
            # hybrid_search(client, query, top_k=3)

        logger.info("\n" + "=" * 70)
        logger.info("🎉 所有测试查询执行完毕！")
        logger.info("=" * 70)

    except Exception as e:
        logger.info(f"\n💥 测试执行失败: {e}")
        import traceback

        traceback.print_exc()
    finally:
        if client:
            client.close()
            logger.info("\n🔌 OpenSearch 连接已关闭。")


if __name__ == "__main__":
    main()
