# backend/app/api/chat.py — SSE 流式聊天（GET 查询参数，EventSource 只支持 GET）
import asyncio
import json
import time
from fastapi import APIRouter, Depends
from fastapi.responses import StreamingResponse
from sqlalchemy.orm import Session
from app.api.deps import get_db
from app.services.recommender import RecommenderService

router = APIRouter()


async def sse_generator(customer_id: str, message: str, db: Session):
    svc = RecommenderService(db)
    yield f'data: {json.dumps({"event": "chatDelta", "content": "正在分析您的需求..."}, ensure_ascii=False)}\n\n'
    try:
        result = await svc.recommend(customer_id, message)
    except Exception as e:
        yield f'data: {json.dumps({"event": "chatError", "content": str(e)}, ensure_ascii=False)}\n\n'
        return
    await asyncio.sleep(0.3)
    n = len(result.get('recommendations', []))
    yield f'data: {json.dumps({"event": "chatDelta", "content": "为您推荐了" + str(n) + "只产品"}, ensure_ascii=False)}\n\n'
    yield f'data: {json.dumps({"event": "chatDone", "content": result}, ensure_ascii=False)}\n\n'


@router.get('/chat')
async def chat(customer_id: str, message: str = '', db: Session = Depends(get_db)):
    return StreamingResponse(
        sse_generator(customer_id, message, db),
        media_type='text/event-stream',
        headers={'Cache-Control': 'no-cache', 'Connection': 'keep-alive'},
    )
