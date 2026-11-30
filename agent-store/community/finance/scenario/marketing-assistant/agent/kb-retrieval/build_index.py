"""
知识库构建脚本：批量解析目录下的 PDF/Word 文档，向量化后写入 Milvus。

用法：
    python build_index.py --docs-dir ./docs --host localhost --port 19530
"""

import logging

logger = logging.getLogger(__name__)

import argparse
from pathlib import Path

from doc_parser import parse_document
from milvus_store import MilvusKnowledgeStore
from tqdm import tqdm


def main():
    parser = argparse.ArgumentParser(description="构建非结构化知识库索引")
    parser.add_argument("--docs-dir", required=True, help="文档目录（含 PDF/Word 文件）")
    parser.add_argument("--host", default="localhost")
    parser.add_argument("--port", default="19530")
    parser.add_argument("--chunk-size", type=int, default=300, help="分块字符数")
    parser.add_argument("--overlap", type=int, default=50, help="分块重叠字符数")
    parser.add_argument("--drop", action="store_true", help="写入前清空已有集合")
    args = parser.parse_args()

    store = MilvusKnowledgeStore(host=args.host, port=args.port)
    if args.drop:
        logger.info("清空已有集合...")
        store.drop()
        store._ensure_collection()  # pylint: disable=protected-access

    docs_dir = Path(args.docs_dir)
    files = list(docs_dir.glob("**/*.pdf")) + list(docs_dir.glob("**/*.docx"))
    logger.info(f"发现 {len(files)} 个文档，开始解析...")

    total_chunks = 0
    for f in tqdm(files, desc="解析文档"):
        try:
            chunks = parse_document(str(f), args.chunk_size, args.overlap)
            written = store.insert(chunks)
            total_chunks += written
        except Exception as e:
            logger.info(f"  [跳过] {f.name}: {e}")

    logger.info(f"\n完成！共写入 {total_chunks} 个文档块到 Milvus 集合 [{store.col.name}]")


if __name__ == "__main__":
    main()
