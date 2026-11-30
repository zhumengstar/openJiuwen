"""用户画像服务：加载画像 + 持仓 + 近程行为。"""
from sqlalchemy.orm import Session
from app.db.models import Customer, Holding, BehaviorLog, ProductSid, Product, RiskProfile
from app.cache.redis_client import redis_client

# 演示客户 KYC 档案（SOW / UBO / PEP / 预期交易行为），与 gen_customers.py 前5个画像对应
# 全部为合成演示数据：人员/机构/财富来源均为中性占位，不对应任何真实个人或机构
PRESET_KYC = {
    'CUST-00001': {
        'sow': [
            {'type': '示例财富来源A', 'amount': 600000, 'currency': 'CNY', 'ratio': 60,
             'year': '20XX', 'description': '示例：企业分红（演示数据）'},
            {'type': '示例财富来源B', 'amount': 300000, 'currency': 'CNY', 'ratio': 30,
             'year': '20XX', 'description': '示例：股权转让收益（演示数据）'},
            {'type': '示例财富来源C', 'amount': 100000, 'currency': 'CNY', 'ratio': 10,
             'year': '20XX', 'description': '示例：薪酬与奖金积累（演示数据）'},
        ],
        'ubo': {
            'structure': '个人直接持有',
            'entities': [],
        },
        'pep': {'is_pep': False, 'note': '无 PEP / 制裁 / 负面媒体风险（演示数据）', 'risk_level': 'Low'},
        'expected_flow': {'annual_amount': 1000000, 'currencies': ['CNY', 'USD'],
                          'in_countries': ['中国', '中国香港'], 'out_countries': ['中国'],
                          'purpose': '权益类投资、结构化产品配置'},
    },
    'CUST-00002': {
        'sow': [
            {'type': '示例财富来源A', 'amount': 600000, 'currency': 'CNY', 'ratio': 60,
             'year': '20XX', 'description': '示例：企业股权转让（演示数据）'},
            {'type': '示例财富来源B', 'amount': 250000, 'currency': 'CNY', 'ratio': 25,
             'year': '20XX', 'description': '示例：资产继承（演示数据）'},
            {'type': '示例财富来源C', 'amount': 150000, 'currency': 'CNY', 'ratio': 15,
             'year': '20XX', 'description': '示例：投资理财收益（演示数据）'},
        ],
        'ubo': {
            'structure': '个人 → 家族信托 → 投资账户',
            'entities': [
                {'name': '示例家族信托（受托人：示例信托）', 'type': 'Trust', 'jurisdiction': '中国香港',
                 'ownership': 100, 'note': '受托人为示例信托机构，客户为信托设立人兼受益人（演示数据）'},
            ],
        },
        'pep': {'is_pep': True, 'note': '示例关联PEP标记（演示数据，不对应任何真实个人）', 'risk_level': 'Medium'},
        'expected_flow': {'annual_amount': 500000, 'currencies': ['CNY', 'HKD'],
                          'in_countries': ['中国', '中国香港'], 'out_countries': ['中国'],
                          'purpose': '财富传承规划、稳健固收配置'},
    },
    'CUST-00003': {
        'sow': [
            {'type': '示例财富来源A', 'amount': 700000, 'currency': 'CNY', 'ratio': 70,
             'year': '20XX', 'description': '示例：薪酬与期权收益（演示数据）'},
            {'type': '示例财富来源B', 'amount': 300000, 'currency': 'CNY', 'ratio': 30,
             'year': '20XX', 'description': '示例：基金与不动产投资收益（演示数据）'},
        ],
        'ubo': {
            'structure': '个人直接持有',
            'entities': [],
        },
        'pep': {'is_pep': False, 'note': '无 PEP / 制裁 / 负面媒体风险（演示数据）', 'risk_level': 'Low'},
        'expected_flow': {'annual_amount': 1000000, 'currencies': ['CNY', 'USD'],
                          'in_countries': ['中国'], 'out_countries': ['中国', '美国'],
                          'purpose': '权益与平衡型基金配置、跨境资产布局'},
    },
    'CUST-00004': {
        'sow': [
            {'type': '示例财富来源A', 'amount': 500000, 'currency': 'CNY', 'ratio': 50,
             'year': '20XX', 'description': '示例：基金管理收益（演示数据）'},
            {'type': '示例财富来源B', 'amount': 300000, 'currency': 'CNY', 'ratio': 30,
             'year': '20XX', 'description': '示例：自有资金投资收益（演示数据）'},
            {'type': '示例财富来源C', 'amount': 200000, 'currency': 'CNY', 'ratio': 20,
             'year': '20XX', 'description': '示例：企业分红（演示数据）'},
        ],
        'ubo': {
            'structure': '个人 → 离岸公司 → 私募基金（GP/LP结构）',
            'entities': [
                {'name': '示例SPV控股公司', 'type': 'SPV', 'jurisdiction': 'BVI',
                 'ownership': 100, 'note': '持有基金GP份额与自有投资（演示数据）'},
                {'name': '示例私募基金（GP/LP）', 'type': 'Fund', 'jurisdiction': '开曼',
                 'ownership': 40, 'note': '客户为基金LP，通过示例SPV间接持有（演示数据）'},
            ],
        },
        'pep': {'is_pep': True, 'note': '示例关联PEP标记（演示数据，不对应任何真实个人）', 'risk_level': 'High'},
        'expected_flow': {'annual_amount': 500000, 'currencies': ['CNY', 'USD', 'HKD'],
                          'in_countries': ['中国', '中国香港', '新加坡'], 'out_countries': ['中国', '中国香港'],
                          'purpose': '另类资产、结构化产品、跨境配置'},
    },
    'CUST-00005': {
        'sow': [
            {'type': '示例财富来源A', 'amount': 700000, 'currency': 'CNY', 'ratio': 70,
             'year': '20XX', 'description': '示例：薪酬积累（演示数据）'},
            {'type': '示例财富来源B', 'amount': 200000, 'currency': 'CNY', 'ratio': 20,
             'year': '20XX', 'description': '示例：资产继承（演示数据）'},
            {'type': '示例财富来源C', 'amount': 100000, 'currency': 'CNY', 'ratio': 10,
             'year': '20XX', 'description': '示例：理财收益（演示数据）'},
        ],
        'ubo': {
            'structure': '个人直接持有',
            'entities': [],
        },
        'pep': {'is_pep': False, 'note': '无 PEP / 制裁 / 负面媒体风险（演示数据）', 'risk_level': 'Low'},
        'expected_flow': {'annual_amount': 200000, 'currencies': ['CNY'],
                          'in_countries': ['中国'], 'out_countries': ['中国'],
                          'purpose': '稳健保本配置、养老与保障规划'},
    },
}


class ProfileService:
    def __init__(self, db: Session):
        self.db = db

    async def get_current_user(self, customer_id: str) -> dict:
        # 优先读缓存
        cached = await redis_client.get_profile(customer_id)
        if cached:
            return cached
        # 读数据库
        c = self.db.query(Customer).filter(Customer.customer_id == customer_id).first()
        if not c:
            return {}
        data = {
            'customer_id': c.customer_id, 'name': c.name, 'age': c.age,
            'gender': c.gender or '',
            'asset_tier': c.asset_tier, 'risk_level': c.risk_level,
            'lifecycle_stage': c.lifecycle_stage, 'annual_income': float(c.annual_income or 0),
            'occupation': c.occupation or '',
        }
        await redis_client.set_profile(customer_id, data)
        return data

    async def get_profile_with_holdings(self, customer_id: str) -> dict:
        profile = await self.get_current_user(customer_id)
        # 持仓联表产品 + SID：拿产品名/类别/期限/预期收益 + 购买日期 + SID
        rows = self.db.query(Holding, Product, ProductSid).join(
            Product, Holding.product_id == Product.product_id
        ).outerjoin(
            ProductSid, Holding.product_id == ProductSid.product_id
        ).filter(
            Holding.customer_id == customer_id, Holding.status == 'active'
        ).all()
        profile['holdings'] = [
            {
                'product_id': h.product_id,
                'name': p.name,
                'category': p.category,
                'risk_level': p.risk_level,
                'maturity': p.maturity,
                'expected_return': p.expected_return,
                'sid': sid.sid_str if sid else '',
                'open_date': h.open_date.isoformat() if h.open_date else '',
                'amount': float(h.amount),
            }
            for h, p, sid in rows
        ]
        # 风险测评信息（KYC 补充维度）
        rp = self.db.query(RiskProfile).filter(RiskProfile.customer_id == customer_id).first()
        if rp:
            profile['risk_profile'] = {
                'risk_label': rp.risk_label or '',
                'total_assets': float(rp.total_assets or 0),
                'experience_level': rp.experience_level or '',
                'assess_date': rp.assess_date.isoformat() if rp.assess_date else '',
                'expire_date': rp.expire_date.isoformat() if rp.expire_date else '',
            }
        # KYC 档案（SOW / UBO / PEP / 预期交易行为）
        profile['kyc_info'] = self.get_kyc_info(customer_id)
        return profile

    @staticmethod
    def get_kyc_info(customer_id: str) -> dict:
        return PRESET_KYC.get(customer_id, {
            'sow': [], 'ubo': {'structure': '信息待完善', 'entities': []},
            'pep': {'is_pep': False, 'note': '', 'risk_level': 'Low'},
            'expected_flow': {},
        })

    async def get_recent_behaviors(self, customer_id: str, limit: int = 10) -> list:
        cached = await redis_client.get_history(customer_id)
        if cached:
            return cached[:limit]
        rows = self.db.query(BehaviorLog, ProductSid, Product).join(
            ProductSid, BehaviorLog.product_id == ProductSid.product_id
        ).outerjoin(
            Product, BehaviorLog.product_id == Product.product_id
        ).filter(
            BehaviorLog.customer_id == customer_id
        ).order_by(BehaviorLog.timestamp.desc()).limit(limit).all()
        behaviors = []
        for b, sid, p in rows:
            behaviors.append({
                'product_id': b.product_id,
                'name': p.name if p else b.product_id,
                'category': p.category if p else '',
                'action_type': b.action_type,
                'risk_level': p.risk_level if p else '',
                'sid': sid.sid_str if sid else '',
                'timestamp': b.timestamp.isoformat() if b.timestamp else '',
            })
        await redis_client.set_history(customer_id, behaviors)
        return behaviors[:limit]
