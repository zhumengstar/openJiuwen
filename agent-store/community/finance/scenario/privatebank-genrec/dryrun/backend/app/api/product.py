"""产品目录 API：返回全量产品清单；按 SID 查询产品详情（RAG 查询入口）；新增产品（生成语义 SID）。"""
import json
import re
from fastapi import APIRouter, Depends
from pydantic import BaseModel
from sqlalchemy.orm import Session
from app.api.deps import get_db
from app.db.models import Product, ProductSid

router = APIRouter()


class CreateProductRequest(BaseModel):
    name: str
    category: str = '固收理财'
    risk_level: str = 'R3'
    maturity: str = ''
    expected_return: str = ''
    min_amount: float = 0.0
    features: str = ''
    life_stage_tags: str = ''
    asset_class: str = ''
    issuer_name: str = ''
    issuer_type: str = ''
    capital_protection: str = '否'
    complexity: str = '中'
    liquidity: str = '中'
    min_risk_level: str = ''   # 空 = 未指定，由后端按产品风险自动联动 C1-C5


def _build_product_text(p, sid) -> str:
    """将产品字段压缩为紧凑文本（用于 LLM tool 返回）。"""
    return (f"产品ID={p.product_id} 名称={p.name} 细分类={p.category} 资产类别={p.asset_class} "
            f"风险等级={p.risk_level} 适配客户={p.min_risk_level}起 "
            f"期限={p.maturity} 预期收益={p.expected_return} 保本={p.capital_protection} "
            f"流动性={p.liquidity} 复杂度={p.complexity} "
            f"发行机构={p.issuer_name}({p.issuer_type}) "
            f"起购金额={p.min_amount}元 认购费={p.subscription_fee} "
            f"管理费={p.management_fee} 赎回费={p.redemption_fee} "
            f"SID={sid.sid_str if sid else '—'}")


def _row_to_dict(p, sid) -> dict:
    return {
        'product_id': p.product_id, 'name': p.name, 'category': p.category,
        'risk_level': p.risk_level, 'risk_level_num': p.risk_level_num,
        'maturity': p.maturity, 'expected_return': p.expected_return,
        'min_amount': p.min_amount, 'features': p.features,
        'life_stage_tags': p.life_stage_tags,
        'sid': sid.sid_str if sid else '',
        'sid_seg1': sid.sid_seg1 if sid else '',
        'sid_seg2': sid.sid_seg2 if sid else '',
        'sid_seg3': sid.sid_seg3 if sid else '',
        'currency': p.currency or '', 'asset_class': p.asset_class or '',
        'strategy': p.strategy or '', 'geography': p.geography or '',
        'issuer_name': p.issuer_name or '', 'issuer_type': p.issuer_type or '',
        'capital_protection': p.capital_protection or '否',
        'complexity': p.complexity or '中', 'liquidity': p.liquidity or '中',
        'subscription_fee': p.subscription_fee or '0',
        'management_fee': p.management_fee or '0',
        'redemption_fee': p.redemption_fee or '0',
        'target_client_type': p.target_client_type or '私银客户',
        'min_risk_level': p.min_risk_level or 'C1',
        'min_investment_horizon': p.min_investment_horizon or '',
    }


@router.get('/products')
async def list_products(db: Session = Depends(get_db)):
    rows = db.query(Product, ProductSid).outerjoin(
        ProductSid, Product.product_id == ProductSid.product_id
    ).order_by(Product.product_id).all()
    return [_row_to_dict(p, sid) for p, sid in rows]


@router.post('/products')
async def create_product(req: CreateProductRequest, db: Session = Depends(get_db)):
    """新增产品：入库 → 语义编码 + RQ 增量分配语义 SID（写 product_sid 表 + 入内存缓存）。"""
    from app.services.embedding_service import embedding_service
    ids = [p.product_id for p in db.query(Product).all()]
    nums = []
    for i in ids:
        m = re.search(r'(\d+)$', i)
        if m:
            nums.append(int(m.group(1)))
    nxt = max(nums, default=0) + 1
    pid = f'PROD-{nxt:05d}'
    risk_num = int(req.risk_level[1]) if len(req.risk_level) >= 2 and req.risk_level[1:].isdigit() else 3
    # 适配客户下限与产品风险同尺度联动：R1→C1 … R5→C5（未显式指定时）
    min_risk = (req.min_risk_level or '').strip() or f'C{risk_num}'
    p = Product(product_id=pid, name=req.name, category=req.category,
                risk_level=req.risk_level, risk_level_num=risk_num,
                maturity=req.maturity or '', expected_return=req.expected_return or '',
                min_amount=req.min_amount or 0, features=req.features or '',
                life_stage_tags=req.life_stage_tags or '', asset_class=req.asset_class or '',
                issuer_name=req.issuer_name or '', issuer_type=req.issuer_type or '',
                capital_protection=req.capital_protection or '否',
                complexity=req.complexity or '中', liquidity=req.liquidity or '中',
                min_risk_level=min_risk)
    db.add(p)
    db.commit()
    result = await embedding_service.add_product(db, p)
    if result.get('error'):
        return result
    return {
        'product_id': pid, 'name': req.name, 'category': req.category,
        'risk_level': req.risk_level, 'maturity': req.maturity or '',
        'expected_return': req.expected_return or '', 'min_amount': req.min_amount or 0,
        **result,
    }


@router.delete('/products/{product_id}')
async def delete_product(product_id: str, db: Session = Depends(get_db)):
    """删除产品：级联删除 product_sid + 从 embedding 内存缓存移除（原理页/推荐立即生效）。"""
    from app.services.embedding_service import embedding_service
    from app.db.models import Holding, BehaviorLog
    p = db.query(Product).filter(Product.product_id == product_id).first()
    if not p:
        return {'error': f'产品 {product_id} 不存在'}
    sid = ''
    ps = db.query(ProductSid).filter(ProductSid.product_id == product_id).first()
    if ps:
        sid = ps.sid_str
        db.delete(ps)
    # 清理引用该产品的持仓/行为记录
    db.query(Holding).filter(Holding.product_id == product_id).delete()
    db.query(BehaviorLog).filter(BehaviorLog.product_id == product_id).delete()
    db.delete(p)
    db.commit()
    if sid:
        await embedding_service.remove_product(sid)
    return {'ok': True, 'product_id': product_id}


@router.get('/products/sid/{sid}')
async def get_product_by_sid(sid: str, db: Session = Depends(get_db)):
    """RAG 查询入口：按 SID 编码查询产品完整信息。"""
    row = db.query(Product, ProductSid).join(
        ProductSid, Product.product_id == ProductSid.product_id
    ).filter(ProductSid.sid_str == sid).first()
    if not row:
        return {'error': f'SID {sid} not found', 'text': ''}
    p, s = row
    return {
        **_row_to_dict(p, s),
        'text': _build_product_text(p, s),
    }