"""
Milvus 向量库管理模块：创建集合、写入向量、执行检索。
使用 BGE-M3 模型生成稠密向量（1024维）。
"""

from FlagEmbedding import BGEM3FlagModel
from pymilvus import Collection, CollectionSchema, DataType, FieldSchema, connections, utility

COLLECTION_NAME = "unstructured_kb"
DIM = 1024  # BGE-M3 稠密向量维度
MAX_TEXT_LEN = 512  # Milvus varchar 字段最大长度


class MilvusKnowledgeStore:
    def __init__(
        self,
        host: str = "localhost",
        port: str = "19530",
        model_path: str = "BAAI/bge-m3",
    ):
        connections.connect(host=host, port=port)
        self.model = BGEM3FlagModel(model_path, use_fp16=True)
        self._ensure_collection()

    # ------------------------------------------------------------------ #
    # 集合管理
    # ------------------------------------------------------------------ #
    def _ensure_collection(self):
        if utility.has_collection(COLLECTION_NAME):
            self.col = Collection(COLLECTION_NAME)
            self.col.load()
            return

        fields = [
            FieldSchema("id", DataType.INT64, is_primary=True, auto_id=True),
            FieldSchema("text", DataType.VARCHAR, max_length=MAX_TEXT_LEN),
            FieldSchema("source", DataType.VARCHAR, max_length=256),
            FieldSchema("chunk_index", DataType.INT64),
            FieldSchema("embedding", DataType.FLOAT_VECTOR, dim=DIM),
        ]
        schema = CollectionSchema(fields, description="非结构化知识库")
        self.col = Collection(COLLECTION_NAME, schema)
        self.col.create_index(
            "embedding",
            {"index_type": "IVF_FLAT", "metric_type": "IP", "params": {"nlist": 1024}},
        )
        self.col.load()

    @staticmethod
    def drop():
        """清空并删除集合（谨慎使用）"""
        if utility.has_collection(COLLECTION_NAME):
            utility.drop_collection(COLLECTION_NAME)

    # ------------------------------------------------------------------ #
    # 写入
    # ------------------------------------------------------------------ #
    def insert(self, chunks: list[dict], batch_size: int = 64) -> int:
        """将文档块向量化后写入 Milvus，返回写入条数"""
        total = 0
        for i in range(0, len(chunks), batch_size):
            batch = chunks[i: i + batch_size]
            texts = [c["text"][:MAX_TEXT_LEN] for c in batch]
            embeddings = self._embed(texts)
            self.col.insert(
                [
                    texts,
                    [c["source"] for c in batch],
                    [c["chunk_index"] for c in batch],
                    embeddings,
                ]
            )
            total += len(batch)
        self.col.flush()
        return total

    # ------------------------------------------------------------------ #
    # 检索
    # ------------------------------------------------------------------ #
    def search(self, query: str, top_k: int = 5) -> list[dict]:
        """语义检索，返回 top_k 个最相关文档块"""
        query_vec = self._embed([query])[0]
        results = self.col.search(
            data=[query_vec],
            anns_field="embedding",
            param={"metric_type": "IP", "params": {"nprobe": 32}},
            limit=top_k,
            output_fields=["text", "source", "chunk_index"],
        )
        hits = []
        for hit in results[0]:
            hits.append(
                {
                    "score": round(hit.score, 4),
                    "text": hit.entity.get("text"),
                    "source": hit.entity.get("source"),
                    "chunk_index": hit.entity.get("chunk_index"),
                }
            )
        return hits

    # ------------------------------------------------------------------ #
    # 内部工具
    # ------------------------------------------------------------------ #
    def _embed(self, texts: list[str]) -> list[list[float]]:
        out = self.model.encode(texts, batch_size=32, return_dense=True)
        return out["dense_vecs"].tolist()
