# backend/app/api/recommend.py
from fastapi import APIRouter, Depends
from sqlalchemy.orm import Session
from app.api.deps import get_db
from app.models.schemas import RecommendRequest
from app.services.recommender import RecommenderService

router = APIRouter()


@router.post('/recommend')
async def recommend(req: RecommendRequest, db: Session = Depends(get_db)):
    svc = RecommenderService(db)
    result = await svc.recommend(req.customer_id, req.instruction, req.top_k)
    return result
