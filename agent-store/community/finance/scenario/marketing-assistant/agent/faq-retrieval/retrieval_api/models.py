from pydantic import BaseModel


class QueryRequest(BaseModel):
    query: str
    top_k: int = 20  # 召回数量可以多一些，给重排序留出空间


class Document(BaseModel):
    content: str
    score: float
    # 可以增加其他从OpenSearch返回的字段
    topic: str | None = ""
    purpose: str | None = ""


class QueryResponse(BaseModel):
    results: list[Document]
    reranked: bool = False
    rerank_info: str = ""
