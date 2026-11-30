from sqlalchemy import Column, String, Integer, Float, Text, DateTime, Date, JSON, func, BigInteger, SmallInteger
from app.db.session import Base


class Customer(Base):
    """客户主数据表"""
    __tablename__ = 'customer'

    customer_id = Column(String(20), primary_key=True)
    name = Column(String(50), nullable=False)
    age = Column(Integer, nullable=False)
    gender = Column(String(10), default='未填写')
    asset_tier = Column(String(50), nullable=False)
    risk_level = Column(String(4), nullable=False)
    lifecycle_stage = Column(String(30), nullable=False)
    annual_income = Column(Float, default=0)
    occupation = Column(String(50), default='')
    service_grid_id = Column(String(20), default=None)
    created_at = Column(DateTime, server_default=func.now())


class Product(Base):
    """产品目录表（字段参照 docs/KYC/privatebank_fields.md 私银产品规范精简）"""
    __tablename__ = 'product'

    product_id = Column(String(20), primary_key=True)
    name = Column(String(100), nullable=False)
    category = Column(String(30), nullable=False)
    risk_level = Column(String(4), nullable=False)
    risk_level_num = Column(Integer, nullable=False)
    maturity = Column(String(20), default='')
    expected_return = Column(String(30), default='')
    min_amount = Column(Float, default=0)
    features = Column(String(500), default='')
    life_stage_tags = Column(String(100), default='')
    attributes_text = Column(Text)
    image_url = Column(String(255), default='')

    # ── 基本信息 ──
    currency = Column(String(10), default='CNY')               # 产品币种
    asset_class = Column(String(20), default='')               # 资产类别
    strategy = Column(String(50), default='')                  # 投资策略
    geography = Column(String(30), default='')                 # 投资区域

    # ── 发行机构 ──
    issuer_name = Column(String(60), default='')               # 发行机构名称
    issuer_type = Column(String(20), default='')               # 机构类型（银行/理财子/公募基金/保险/信托/券商）

    # ── 风险与收益 ──
    capital_protection = Column(String(4), default='否')       # 是否保本（是/否）
    complexity = Column(String(10), default='中')              # 产品复杂度（低/中/高）
    liquidity = Column(String(10), default='中')               # 流动性（高/中/低）

    # ── 费用 ──
    subscription_fee = Column(String(10), default='0')         # 认购费
    management_fee = Column(String(10), default='0')           # 管理费(年化)
    redemption_fee = Column(String(10), default='0')           # 赎回费

    # ── 适当性（连接客户风险承受能力 C1-C5） ──
    target_client_type = Column(String(30), default='私银客户')  # 目标客户类型
    min_risk_level = Column(String(4), default='C1')           # 适配客户风险等级下限
    min_investment_horizon = Column(String(20), default='')    # 最短持有期


class ProductSid(Base):
    """产品SID映射表"""
    __tablename__ = 'product_sid'

    id = Column(Integer, primary_key=True, autoincrement=True)
    product_id = Column(String(20), nullable=False)
    sid_str = Column(String(64), nullable=False)
    sid_seg1 = Column(String(8), nullable=False)
    sid_seg2 = Column(String(8), nullable=False)
    sid_seg3 = Column(String(8), nullable=False)
    token_count = Column(SmallInteger, default=3)
    created_at = Column(DateTime, server_default=func.now())


class Holding(Base):
    """客户持仓表"""
    __tablename__ = 'holding'

    id = Column(Integer, primary_key=True, autoincrement=True)
    customer_id = Column(String(20), nullable=False)
    product_id = Column(String(20), nullable=False)
    amount = Column(Float, default=0)
    open_date = Column(Date)
    status = Column(String(20), default='active')


class BehaviorLog(Base):
    """行为日志表"""
    __tablename__ = 'behavior_log'

    id = Column(BigInteger, primary_key=True, autoincrement=True)
    customer_id = Column(String(20), nullable=False)
    product_id = Column(String(20), nullable=False)
    action_type = Column(String(20), nullable=False)
    timestamp = Column(DateTime, nullable=False)
    duration_seconds = Column(Integer, default=0)
    source = Column(String(20), default='browse')


class RecommendLog(Base):
    """推荐留痕表"""
    __tablename__ = 'recommend_log'

    req_id = Column(String(64), primary_key=True)
    customer_id = Column(String(20), nullable=False)
    prompt_hash = Column(String(64), default='')
    candidates = Column(JSON)
    result = Column(JSON)
    auditor = Column(String(50), default='')
    status = Column(String(20), default='ok')
    latency_ms = Column(Integer, default=0)
    created_at = Column(DateTime, server_default=func.now())


class RiskProfile(Base):
    """风险测评记录表"""
    __tablename__ = 'risk_profile'

    id = Column(Integer, primary_key=True, autoincrement=True)
    customer_id = Column(String(20), nullable=False)
    risk_level = Column(String(4), nullable=False)
    risk_label = Column(String(20), nullable=False)
    age_group = Column(String(10), default='')
    total_assets = Column(Float, default=0)
    experience_level = Column(String(10), default='')
    assess_date = Column(Date)
    expire_date = Column(Date)
    questionnaire_snapshot = Column(JSON)


class ServiceGrid(Base):
    """112网格服务关系表"""
    __tablename__ = 'service_grid'

    grid_id = Column(String(20), primary_key=True)
    rm_id = Column(String(20), nullable=False)
    ia_ids = Column(JSON, nullable=False)
    customer_ids = Column(JSON, nullable=False)
