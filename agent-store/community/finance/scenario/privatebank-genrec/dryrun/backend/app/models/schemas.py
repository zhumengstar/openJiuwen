from typing import Optional, List
from pydantic import BaseModel


# ---------- 推荐接口 ----------
class RecommendRequest(BaseModel):
    customer_id: str
    instruction: str = ''
    top_k: int = 5


class ProductRecommend(BaseModel):
    rank: int
    product_id: str
    name: str
    category: str
    risk_level: str
    expected_return: str
    maturity: str
    sid: str
    match_score: float
    reason: str
    confidence: float


class RecommendResponse(BaseModel):
    session_id: str
    customer_id: str
    recommendations: List[ProductRecommend]
    latency_ms: int
    source: str


# ---------- 客户当前状态 ----------
class UserCurrentResponse(BaseModel):
    customer_id: str
    name: str
    age: int
    asset_tier: str
    risk_level: str
    risk_label: str
    lifecycle_stage: str
    annual_income: float
    occupation: str
    holdings: List[dict]
    recent_behaviors: List[dict]


# ---------- 对话接口 ----------
class ChatRequest(BaseModel):
    customer_id: str
    session_id: str = ''
    message: str


# ---------- 报告接口 ----------
class ReportRequest(BaseModel):
    customer_id: str
    instruction: str = ''


class ReportResponse(BaseModel):
    report_id: str
    customer: dict
    portfolio: dict
    allocation_plan: dict
    recommendations: list
    risk_assessment: dict
    generated_at: str


# ---------- 指标接口 ----------
class MetricsResponse(BaseModel):
    qps: float
    p95_latency_ms: float
    p50_latency_ms: float
    cache_hit_rate: float
    fallback_count: int
    maas_error_rate: float
    active_users: int
    uptime_hours: float
    timestamp: str


# ---------- 会话上下文 ----------
class SessionContextResponse(BaseModel):
    customer_id: str
    history_sids: List[str]
    candidate_sids: List[str]
    prompt: str
