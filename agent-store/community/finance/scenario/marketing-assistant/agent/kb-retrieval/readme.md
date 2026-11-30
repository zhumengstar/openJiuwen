# 06 非结构化知识库检索

基于 **BGE-M3 + Milvus** 的企业非结构化文档语义检索方案，支持 PDF、Word 等格式的企业知识、法律条文、产品介绍文档的向量化入库与语义检索。

## 文件说明

| 文件 | 说明 |
|------|------|
| `doc_parser.py` | 文档解析与分块（PDF/Word → 文本块列表） |
| `milvus_store.py` | Milvus 集合管理、向量写入、语义检索 |
| `build_index.py` | 批量构建索引（目录下所有文档一键入库） |
| `retrieval_demo.py` | 检索 Demo，含 LLM Prompt 拼装示例 |
| `requirements.txt` | Python 依赖 |

## 快速开始

```bash
# 1. 安装依赖
pip install -r requirements.txt

# 2. 启动 Milvus（Docker）
docker run -d --name milvus \
  -p 19530:19530 -p 9091:9091 \
  milvusdb/milvus:v2.4.0 standalone

# 3. 构建知识库索引（将 docs/ 目录下的 PDF/Word 全部入库）
python build_index.py --docs-dir ./docs --chunk-size 300 --overlap 50

# 4. 检索测试
python retrieval_demo.py --query "车损险理赔需要哪些材料" --top-k 5 --use-llm
```

## 在查询流程中的位置

```
Query 改写（05）输出标准 Query
  ↓
非结构化知识库检索（本模块）
  ↓ 命中  → 知识库摘要 Prompt + LLM → 生成 Answer
  ↓ 未命中 → 进入意图识别（07）
```
