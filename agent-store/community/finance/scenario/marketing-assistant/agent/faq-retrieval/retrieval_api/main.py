# 使用虚拟环境retrieval_env
# 主要功能：启动FastAPI服务，提供检索接口


from fastapi import FastAPI, HTTPException
from models import QueryRequest, QueryResponse
from retriever import retriever_instance
from retriever import startup_event as retriever_startup_event
from retriever_filter import filter_retriever_instance
from retriever_filter import filter_startup_event as filter_retriever_startup_event

app = FastAPI(
    title="智能检索召回API",
    description="结合Qwen向量化和重排序模型的检索引擎",
    version="1.0.0",
)


@app.on_event("startup")
def startup_event():
    """
    在应用启动时，调用retriever模块和filter_retriever模块的初始化函数。
    如果初始化失败，异常将向上抛出，导致服务启动失败。
    """
    retriever_startup_event()
    filter_retriever_startup_event()


@app.post("/search", response_model=QueryResponse, summary="执行检索和重排序")
async def search(request: QueryRequest):
    """
    接收一个查询语句，执行以下步骤:
    1. 使用BGE-M3模型将查询向量化。
    2. 在OpenSearch中进行向量检索，召回Top-K个相关文档。
    3. 调用重排序服务对召回结果进行重新排序。
    4. 返回最终排序后的结果。
    """
    try:
        result_dict = retriever_instance.search(request.query, request.top_k)
        return QueryResponse(
            results=result_dict["results"],
            reranked=result_dict.get("reranked", False),
            rerank_info=result_dict.get("rerank_info", ""),
        )
    except Exception as e:
        # 打印更详细的错误信息
        import traceback

        traceback.print_exc()
        raise HTTPException(status_code=500, detail=str(e)) from e


@app.post("/searchfilter", response_model=QueryResponse, summary="执行过滤库检索（不重排序）")
async def search_filter(request: QueryRequest):
    try:
        result_dict = filter_retriever_instance.search(request.query, request.top_k)
        return QueryResponse(
            results=result_dict.get("results", []),
            reranked=result_dict.get("reranked", False),
            rerank_info=result_dict.get("rerank_info", ""),
        )
    except Exception as e:
        import traceback

        traceback.print_exc()
        raise HTTPException(status_code=500, detail=f"/searchfilter error: {str(e)}") from e


@app.get("/", summary="API根路径")
def read_root():
    return {
        "message": "欢迎使用检索召回API，请访问 /docs 查看API文档。",
        "endpoints": {"search": "QA库检索（包含重排序）", "search_filter": "过滤库检索（不包含重排序）"},
    }


# 运行命令: cd .
# nohup uvicorn main:app --host 0.0.0.0 --port 8080 > ./faq_service.log 2>&1 &
# echo $! > ./app.pid

# 查看是否监听 ss -tlnp | grep :8080
# 查看是否响应 curl -I http://localhost:8080/ 2>&1 | head -n 10
