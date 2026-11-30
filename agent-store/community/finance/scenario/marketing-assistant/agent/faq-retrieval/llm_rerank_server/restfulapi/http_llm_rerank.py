import logging

from fastapi import FastAPI, HTTPException
from modelscope.pipelines import pipeline
from modelscope.utils.constant import Tasks
from pydantic import BaseModel, Field

# import numpy as np  # 解决NumPy初始化警告

# 配置日志
logger = logging.getLogger("faq-qa-service")
logger.setLevel(logging.ERROR)

# 初始化 FastAPI 应用
app = FastAPI(
    title="FAQ 问答服务（金融领域）",
    description="基于 modelscope 金融FAQ模型的RESTful API服务，支持批量查询匹配",
    version="1.0.0",
)


# 定义数据模型（请求/响应格式）- 修复Pydantic V2兼容问题
class SupportItem(BaseModel):
    """支持集（FAQ候选）数据模型"""

    text: str = Field(..., description="FAQ问题文本")
    label: str = Field(..., description="FAQ类别标签（字符串格式，如'1'、'2'）")


class FAQRequest(BaseModel):
    """请求数据模型"""

    # 修复：Pydantic V2 用 min_length 替代 min_items
    query_set: list[str] = Field(..., min_length=1, description="查询语句列表（至少1个）")
    support_set: list[SupportItem] = Field(..., min_length=1, description="FAQ候选列表（至少1个）")


class FAQRequestSingle(BaseModel):
    """单查询请求数据模型"""

    query: str = Field(..., description="单个查询语句")
    support_set: list[SupportItem] = Field(..., min_length=1, description="FAQ候选列表（至少1个）")


class LabelScore(BaseModel):
    """类别得分数据模型"""

    label: str = Field(..., description="类别标签")
    score: float = Field(..., ge=0, le=1, description="匹配得分（0-1之间）")
    related_faqs: list[str] = Field(..., description="该类别对应的所有FAQ文本")


class QueryResult(BaseModel):
    """单个查询的响应结果"""

    query: str = Field(..., description="原始查询语句")
    results: list[LabelScore] = Field(..., description="类别匹配结果（按得分降序）")


class FAQResponse(BaseModel):
    """整体响应数据模型"""

    code: int = Field(200, description="状态码（200成功，其他失败）")
    message: str = Field("success", description="状态信息")
    data: list[QueryResult] = Field(..., description="查询结果列表")


# 全局加载模型（启动时加载，避免重复加载）
try:
    logger.info("开始加载FAQ问答模型...")
    faq_pipeline = pipeline(
        Tasks.faq_question_answering,
        # model='../models/iic/nlp_structbert_faq-question-answering_chinese-finance-base',
        model="iic/nlp_structbert_faq-question-answering_chinese-finance-base",
        model_revision="v1.0.1",
        device="gpu:1",  # 如果显存不足，取消注释使用CPU运行
    )
    logger.info("模型加载成功！")
except Exception as e:
    logger.error(f"模型加载失败：{str(e)}", exc_info=True)
    raise RuntimeError(f"服务启动失败：模型加载异常 - {str(e)}") from e


# 健康检查接口
@app.get("/health", summary="健康检查", description="检查服务是否正常运行")
async def health_check():
    return {
        "code": 200,
        "message": "service is running",
        "data": {"model_status": "loaded" if "faq_pipeline" in locals() else "unloaded", "service_version": "1.0.0"},
    }


# 核心FAQ匹配接口
@app.post("/faq/match", summary="FAQ匹配查询", description="批量查询与FAQ候选列表的匹配", response_model=FAQResponse)
async def faq_match(request: FAQRequest):
    """
    批量查询匹配接口
    - 输入：查询列表 + FAQ候选列表
    - 输出：每个查询的类别匹配结果（按得分降序）
    """
    try:
        logger.info(f"收到FAQ匹配请求：查询数={len(request.query_set)}, FAQ候选数={len(request.support_set)}")

        # 转换请求数据格式（适配modelscope要求）
        support_set_dict = [item.dict() for item in request.support_set]

        # 执行模型预测
        outputs = faq_pipeline({"query_set": request.query_set, "support_set": support_set_dict})

        # 格式化响应结果
        response_data = []
        for i, (query, query_output) in enumerate(zip(request.query_set, outputs["output"])):
            # 构建类别到FAQ的映射
            label_to_faqs = {}
            for support_item in request.support_set:
                if support_item.label not in label_to_faqs:
                    label_to_faqs[support_item.label] = []
                label_to_faqs[support_item.label].append(support_item.text)

            # 格式化单个查询结果
            label_scores = []
            for result in query_output:
                label = result["label"]
                label_scores.append(
                    LabelScore(label=label, score=round(result["score"], 6), related_faqs=label_to_faqs.get(label, []))
                )

            response_data.append(QueryResult(query=query, results=label_scores))

        logger.info(f"请求处理完成：成功返回{len(response_data)}个查询结果")
        return FAQResponse(data=response_data)

    except HTTPException:
        # 主动抛出的HTTP异常直接返回
        raise
    except Exception as ex:
        logger.error(f"请求处理失败：{str(ex)}", exc_info=True)
        raise HTTPException(status_code=500, detail=f"服务内部错误：{str(ex)}") from ex


# 单查询简化接口（适用于只需要单个查询的场景）
@app.post(
    "/faq/single-match", summary="单查询FAQ匹配", description="单个查询与FAQ候选列表的匹配", response_model=FAQResponse
)
async def single_faq_match(request: FAQRequestSingle):
    """
    单查询简化接口
    - 适用于只需要查询单个语句的场景
    - 输入为JSON格式，包含query和support_set
    """
    return await faq_match(FAQRequest(query_set=[request.query], support_set=request.support_set))


if __name__ == "__main__":
    # 本地运行服务（修复模块名：脚本名为http_llm_rerank.py，所以用app="http_llm_rerank:app"）
    import uvicorn

    logger.info("启动FAQ问答服务...")
    uvicorn.run(
        app="http_llm_rerank:app",  # 关键修复：模块名改为脚本文件名（不含.py）
        host="0.0.0.0",  # 允许外部访问
        port=8000,  # 服务端口
        reload=False,  # 生产环境关闭热重载
        workers=1,  # 单进程（模型不支持多进程共享）
    )
