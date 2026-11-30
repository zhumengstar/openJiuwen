"""OpenOneRec 原理演示 API。"""
import time

from fastapi import APIRouter, Depends
from pydantic import BaseModel
from sqlalchemy.orm import Session
from app.api.deps import get_db
from app.config import settings
from app.services.embedding_service import embedding_service
from app.services.onerec_demo import OneRecDemoService

router = APIRouter()


class OneRecRecommendRequest(BaseModel):
    instruction: str = ''
    customer_id: str = ''
    top_k: int = 4


class OneRecVsLlmRequest(BaseModel):
    instruction: str = ''
    customer_id: str = ''
    top_k: int = 4


@router.get('/onerec/demo')
async def onerec_demo(db: Session = Depends(get_db)):
    """SID 生成演示数据：产品向量 + RQ-Kmeans 三层语义 ID + PCA 2D。"""
    svc = OneRecDemoService(db)
    return await svc.build_demo()


@router.post('/onerec/recommend')
async def onerec_recommend(req: OneRecRecommendRequest, db: Session = Depends(get_db)):
    """生成式推荐演示：诉求 + 画像 → 语义近邻 + SID + 推荐理由。"""
    svc = OneRecDemoService(db)
    return await svc.recommend(req.instruction, req.customer_id, req.top_k)


@router.post('/onerec/vs_llm')
async def onerec_vs_llm(req: OneRecVsLlmRequest, db: Session = Depends(get_db)):
    """生成式推荐 vs LLM 文本推荐：提示词长度对比 + 双方产品列表。"""
    svc = OneRecDemoService(db)
    return await svc.vs_llm(req.instruction, req.customer_id, req.top_k)


@router.post('/onerec/rebuild_sids')
async def rebuild_sids(db: Session = Depends(get_db)):
    """清空 product_sid 表并重新生成全部产品的语义 SID。"""
    if not (settings.embedding_api_key or settings.dashscope_api_key):
        return {'ok': False, 'error': 'embedding 不可用：未配置 EMBEDDING_API_KEY'}
    start = time.perf_counter()
    ok = await embedding_service.rebuild_sids(db)
    duration_ms = int((time.perf_counter() - start) * 1000)
    if not ok:
        return {'ok': False, 'error': 'embedding 生成失败，请查看后端日志'}
    sids = list(embedding_service.vectors.keys())
    return {'ok': True, 'count': len(sids), 'duration_ms': duration_ms, 'sample': sids[:3]}
