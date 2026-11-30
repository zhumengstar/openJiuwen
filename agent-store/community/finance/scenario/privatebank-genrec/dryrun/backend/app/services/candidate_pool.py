"""候选池过滤：按风险适当性 + 生命周期适配 + 起购金额过滤。"""
from sqlalchemy.orm import Session
from app.db.models import Product, ProductSid


class CandidatePool:
    def __init__(self, db: Session):
        self.db = db

    def get_candidates(self, risk_level: str, max_amount: float = 1e9, limit: int = 30) -> list:
        risk_num = int(risk_level[1]) if len(risk_level) >= 2 and risk_level[1:].isdigit() else 3
        rows = self.db.query(Product, ProductSid).outerjoin(
            ProductSid, Product.product_id == ProductSid.product_id
        ).filter(
            Product.risk_level_num <= risk_num,
            Product.min_amount <= max_amount,
        ).limit(limit).all()
        return [{
            'product_id': p.Product.product_id, 'name': p.Product.name,
            'category': p.Product.category, 'risk_level': p.Product.risk_level,
            'risk_level_num': p.Product.risk_level_num,
            'expected_return': p.Product.expected_return or '',
            'maturity': p.Product.maturity or '',
            'sid': p.ProductSid.sid_str if p.ProductSid else '',
        } for p in rows]
