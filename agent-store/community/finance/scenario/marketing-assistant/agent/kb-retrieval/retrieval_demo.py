"""
非结构化知识库检索 Demo：展示从 Query 改写输出到 Milvus 语义检索的完整链路。

上游输入：Query 改写模块（05Query改写）输出的标准 Query
下游输出：检索结果交给 LLM 生成摘要式答案（见查询流程图）

用法：
    python retrieval_demo.py --query "车损险理赔需要哪些材料"
"""

import logging

logger = logging.getLogger(__name__)

import argparse

from milvus_store import MilvusKnowledgeStore

SUMMARY_PROMPT_TEMPLATE = """你是一名专业的金融保险顾问助手。
以下是从知识库中检索到的相关文档片段，请根据这些内容简明扼要地回答用户问题。
如果文档内容不足以回答，请说"知识库中未找到相关信息"，不要编造内容。

【检索到的文档片段】
{context}

【用户问题】
{query}

【回答】"""


def retrieve_and_summarize(query: str, top_k: int = 5, use_llm: bool = False):
    store = MilvusKnowledgeStore()

    logger.info(f"\n🔍 检索 Query：{query}\n")
    hits = store.search(query, top_k=top_k)

    if not hits:
        logger.info("未检索到相关文档块。")
        return

    logger.info(f"Top-{top_k} 检索结果：")
    logger.info("-" * 60)
    for i, hit in enumerate(hits, 1):
        logger.info(f"[{i}] 相似度: {hit['score']:.4f} | 来源: {hit['source']}")
        logger.info(f"    内容: {hit['text'][:120]}...")
        logger.info()

    if use_llm:
        context = "\n\n".join(f"[来源: {h['source']}]\n{h['text']}" for h in hits)
        prompt = SUMMARY_PROMPT_TEMPLATE.format(context=context, query=query)
        logger.info("=" * 60)
        logger.info("生成 Prompt（交由 LLM 生成摘要式答案）：")
        logger.info(prompt)


def main():
    parser = argparse.ArgumentParser(description="非结构化知识库检索Demo")
    parser.add_argument("--query", required=True, help="检索问题")
    parser.add_argument("--top-k", type=int, default=5)
    parser.add_argument("--use-llm", action="store_true", help="打印生成Prompt")
    parser.add_argument("--host", default="localhost")
    parser.add_argument("--port", default="19530")
    args = parser.parse_args()

    retrieve_and_summarize(args.query, args.top_k, args.use_llm)


if __name__ == "__main__":
    main()
