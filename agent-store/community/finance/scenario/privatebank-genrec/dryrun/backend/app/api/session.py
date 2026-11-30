# backend/app/api/session.py
from fastapi import APIRouter, Depends
from sqlalchemy.orm import Session as DBSession
from app.api.deps import get_db
from app.db.models import ProductSid, BehaviorLog, Customer
from app.services.candidate_pool import CandidatePool

router = APIRouter()


@router.get('/session/context')
async def get_session_context(customer_id: str, db: DBSession = Depends(get_db)):
    # 一次 JOIN 查询替代 N+1：行为日志联表 SID
    rows = db.query(BehaviorLog, ProductSid).join(
        ProductSid, BehaviorLog.product_id == ProductSid.product_id
    ).filter(
        BehaviorLog.customer_id == customer_id
    ).order_by(BehaviorLog.timestamp.desc()).limit(30).all()
    history_sids = [sid.sid_str for _, sid in rows]

    # 候选池 SID：按客户风险等级从候选池查询
    customer = db.query(Customer).filter(Customer.customer_id == customer_id).first()
    risk_level = customer.risk_level if customer else 'C3'
    candidates = CandidatePool(db).get_candidates(risk_level, limit=30)
    candidate_sids = [c['sid'] for c in candidates if c.get('sid')]

    return {'customer_id': customer_id, 'history_sids': history_sids,
            'candidate_sids': candidate_sids, 'prompt': ''}
