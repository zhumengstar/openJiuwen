#!/usr/bin/env python3
"""
测试 QA 索引查询脚本
用于验证 faq_search_index_l2 索引是否成功入库并可以正常向量检索
"""

import logging

logger = logging.getLogger(__name__)

import os

from dotenv import load_dotenv
from opensearchpy import OpenSearch, RequestsHttpConnection

load_dotenv()

# ===================== 【必须和你入库的索引一致】 =====================
SEARCH_INDEX = "markdown_documents_index"
# ====================================================================


def get_opensearch_client():
    client = OpenSearch(
        hosts=[{"host": os.environ["OPENSEARCH_HOST"], "port": int(os.environ["OPENSEARCH_PORT"])}],
        http_auth=(os.environ["OPENSEARCH_USER"], os.environ["OPENSEARCH_PASSWORD"]),
        use_ssl=True,
        verify_certs=False,
        ssl_show_warn=False,
        connection_class=RequestsHttpConnection,
    )
    return client


def search(keyword):
    client = get_opensearch_client()

    query = {
        "size": 3,  # 只显示前3条
        "query": {
            "multi_match": {
                "query": keyword,
                "fields": ["title^3", "content"],  # 标题权重更高
            }
        },
    }

    response = client.search(index=SEARCH_INDEX, body=query)

    logger.info("\n" + "=" * 60)
    logger.info(f"🔍 搜索关键词：{keyword}")
    logger.info(f"✅ 找到结果：{len(response['hits']['hits'])} 条")
    logger.info("=" * 60)

    for idx, hit in enumerate(response["hits"]["hits"]):
        source = hit["_source"]
        logger.info(f"\n📌 结果 {idx + 1}")
        logger.info(f"🆔 文档ID：{hit['_id']}")
        logger.info(f"📝 标题：{source['title']}")
        logger.info(f"📄 文件类型：{source['file_type']}")
        logger.info(f"🎯 匹配得分：{hit['_score']}")

        # 纯文本内容（检索用）
        logger.info("\n📄 【纯文本 content（检索用）】")
        logger.info(source.get("content", "无")[:300] + "...")  # 显示前300字符

        # Markdown内容（展示用）
        logger.info("\n📄 【Markdown content_md（原始格式）】")
        logger.info(source.get("content_md", "无")[:300] + "...")

        logger.info("-" * 60)


if __name__ == "__main__":
    search("退保")  # 你可以随便改关键词测试
