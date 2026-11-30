# backend/app/api/user.py
import re
from fastapi import APIRouter, Depends
from pydantic import BaseModel
from sqlalchemy.orm import Session
from app.api.deps import get_db
from app.db.models import Customer, Holding, BehaviorLog
from app.services.profile import ProfileService

router = APIRouter()


class CreateUserRequest(BaseModel):
    name: str
    age: int = 40
    gender: str = '未填写'
    asset_tier: str = '核心私银(1000万-5000万)'
    risk_level: str = 'C3'
    lifecycle_stage: str = '财富积累期'
    annual_income: float = 0.0
    occupation: str = ''


@router.get('/users')
async def list_users(db: Session = Depends(get_db)):
    customers = db.query(Customer).all()
    return [{'customer_id': c.customer_id, 'name': c.name, 'risk_level': c.risk_level,
             'asset_tier': c.asset_tier or '', 'occupation': c.occupation or ''} for c in customers]


@router.post('/users')
async def create_user(req: CreateUserRequest, db: Session = Depends(get_db)):
    """新增客户：自动生成 customer_id（CUST- 前缀 + 现有最大序号 + 1）。"""
    ids = [c.customer_id for c in db.query(Customer).all()]
    nums = []
    for i in ids:
        m = re.search(r'(\d+)$', i)
        if m:
            nums.append(int(m.group(1)))
    nxt = max(nums, default=0) + 1
    cid = f'CUST-{nxt:05d}'
    c = Customer(customer_id=cid, name=req.name, age=req.age, gender=req.gender or '未填写',
                 asset_tier=req.asset_tier, risk_level=req.risk_level,
                 lifecycle_stage=req.lifecycle_stage, annual_income=req.annual_income,
                 occupation=req.occupation or '')
    db.add(c)
    db.commit()
    return {'customer_id': cid, 'name': req.name, 'risk_level': req.risk_level,
            'asset_tier': req.asset_tier, 'occupation': req.occupation or ''}


@router.delete('/users/{customer_id}')
async def delete_user(customer_id: str, db: Session = Depends(get_db)):
    """删除客户：级联清理持仓/行为/风险测评/推荐留痕 + 画像缓存。"""
    from app.db.models import RiskProfile, RecommendLog
    from app.cache.redis_client import redis_client
    c = db.query(Customer).filter(Customer.customer_id == customer_id).first()
    if not c:
        return {'error': f'客户 {customer_id} 不存在'}
    db.query(Holding).filter(Holding.customer_id == customer_id).delete()
    db.query(BehaviorLog).filter(BehaviorLog.customer_id == customer_id).delete()
    db.query(RiskProfile).filter(RiskProfile.customer_id == customer_id).delete()
    db.query(RecommendLog).filter(RecommendLog.customer_id == customer_id).delete()
    db.delete(c)
    db.commit()
    await redis_client.del_profile(customer_id)
    await redis_client.del_history(customer_id)
    return {'ok': True, 'customer_id': customer_id}


@router.get('/user/current')
async def current_user(customer_id: str, db: Session = Depends(get_db)):
    svc = ProfileService(db)
    profile = await svc.get_profile_with_holdings(customer_id)
    behaviors = await svc.get_recent_behaviors(customer_id, 60)
    # 行为摘要（动作权重 × 时间衰减 + 置信度/β）：与推荐链路同源，供用户视图展示
    from app.services.behavior_profile import summarize_behaviors, merge_signals, score_behaviors
    profile['behavior_summary'] = summarize_behaviors(
        merge_signals(behaviors, profile.get('holdings', [])))
    # 明细列表：逐条附上「动作权重 × 时间衰减 = 贡献分」的分解
    recent = behaviors[:10]
    for b, s in zip(recent, score_behaviors(recent)):
        b.update(s)
    profile['recent_behaviors'] = recent
    return profile
