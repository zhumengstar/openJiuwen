# 部署embedding服务，提供文本向量化功能
# 基于FastAPI框架，使用SentenceTransformer加载BGE-M3模型进行文本嵌入
# 使用虚拟环境retrieval_env

import logging

import numpy as np
from fastapi import FastAPI, HTTPException, Query
from pydantic import BaseModel, Field
from sentence_transformers import SentenceTransformer

# 配置日志
logger = logging.getLogger("emb-service")
logger.setLevel(logging.ERROR)

# 初始化 FastAPI 应用
app = FastAPI(
    title="文本嵌入服务（BGE-M3）",
    description="基于 BGE-M3 模型的文本嵌入RESTful API服务，支持批量文本向量化",
    version="1.0.0",
)


# 定义数据模型（请求/响应格式）
class EmbRequest(BaseModel):
    """请求数据模型"""

    texts: list[str] = Field(..., min_length=1, description="待嵌入的文本列表（至少1个）")


class EmbRequestSingle(BaseModel):
    """单文本请求数据模型"""

    text: str = Field(..., description="单个待嵌入的文本")


class TextEmbedding(BaseModel):
    """文本嵌入结果数据模型"""

    text: str = Field(..., description="原始文本")
    embedding: list[float] = Field(..., description="嵌入向量")


class EmbResponse(BaseModel):
    """整体响应数据模型"""

    code: int = Field(200, description="状态码（200成功，其他失败）")
    message: str = Field("success", description="状态信息")
    data: list[TextEmbedding] = Field(..., description="文本嵌入结果列表")
    embedding_dim: int = Field(..., description="嵌入维度")


# 全局加载模型（启动时加载，避免重复加载）
MODEL_PATH = "${BGE_M3_MODEL_PATH}"

try:
    logger.info(f"开始加载BGE-M3嵌入模型: {MODEL_PATH}")
    model = SentenceTransformer(MODEL_PATH, device="cpu")
    logger.info(f"✅ 模型 {MODEL_PATH} 加载成功")
except Exception as e:
    logger.error(f"模型加载失败：{str(e)}", exc_info=True)
    raise RuntimeError(f"服务启动失败：模型加载异常 - {str(e)}") from e


# 健康检查接口
@app.get("/health", summary="健康检查", description="检查服务是否正常运行")
async def health_check():
    return {
        "code": 200,
        "message": "service is running",
        "data": {
            "model_status": "loaded",
            "model_path": MODEL_PATH,
            "device": "cpu",
            "service_version": "1.0.0",
            "model_name": "BGE-M3",
        },
    }


# 核心文本嵌入接口
@app.post("/emb/embed", summary="文本嵌入", description="批量文本向量化", response_model=EmbResponse)
async def text_embedding(request: EmbRequest):
    """
    批量文本嵌入接口
    - 输入：文本列表
    - 输出：每个文本的嵌入向量
    """
    try:
        logger.info(f"收到文本嵌入请求：文本数={len(request.texts)}")

        # 执行模型预测
        embeddings = model.encode(request.texts, convert_to_numpy=True)

        # 获取嵌入维度
        embedding_dim = embeddings.shape[1]

        # 格式化响应结果
        response_data = []
        for i, text in enumerate(request.texts):
            # 将numpy数组转换为列表
            embedding_list = embeddings[i].tolist()

            response_data.append(TextEmbedding(text=text, embedding=embedding_list))

        logger.info(f"请求处理完成：成功返回{len(response_data)}个文本嵌入结果")
        return EmbResponse(data=response_data, embedding_dim=embedding_dim)

    except HTTPException:
        # 主动抛出的HTTP异常直接返回
        raise
    except Exception as ex:
        logger.error(f"请求处理失败：{str(ex)}", exc_info=True)
        raise HTTPException(status_code=500, detail=f"服务内部错误：{str(ex)}") from ex


# 单文本简化接口（适用于只需要单个文本嵌入的场景）
@app.post("/emb/single-embed", summary="单文本嵌入", description="单个文本向量化", response_model=EmbResponse)
async def single_text_embedding(request: EmbRequestSingle):
    """
    单文本简化接口
    - 适用于只需要嵌入单个文本的场景
    - 输入为JSON格式，包含text
    """
    return await text_embedding(EmbRequest(texts=[request.text]))


# 相似度计算接口
@app.post("/emb/similarity", summary="计算相似度", description="计算两个文本之间的相似度")
async def compute_similarity(
    text1: str = Query(..., description="第一个文本"), text2: str = Query(..., description="第二个文本")
):
    """
    计算两个文本之间的余弦相似度
    """
    try:
        logger.info(f"收到相似度计算请求：'{text1[:50]}...' vs '{text2[:50]}...'")

        # 执行模型预测
        embeddings = model.encode([text1, text2], convert_to_numpy=True)
        emb1 = embeddings[0]
        emb2 = embeddings[1]

        # 计算余弦相似度
        similarity = float(np.dot(emb1, emb2) / (np.linalg.norm(emb1) * np.linalg.norm(emb2)))

        logger.info(f"相似度计算完成：{similarity:.4f}")
        return {
            "code": 200,
            "message": "success",
            "data": {"text1": text1, "text2": text2, "similarity": round(similarity, 6)},
        }

    except Exception as ex:
        logger.error(f"相似度计算失败：{str(ex)}", exc_info=True)
        raise HTTPException(status_code=500, detail=f"服务内部错误：{str(ex)}") from ex


if __name__ == "__main__":
    # 本地运行服务
    import uvicorn

    logger.info("启动BGE-M3嵌入服务...")
    uvicorn.run(app="emb_service:app", host="0.0.0.0", port=8004, reload=False, workers=1)
