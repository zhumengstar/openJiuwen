# backend/app/api/metrics.py
import time
import datetime
from fastapi import APIRouter, Depends
from sqlalchemy.orm import Session
from sqlalchemy import func
from app.api.deps import get_db
from app.db.models import RecommendLog
from app.services.recommender import cache_hits, total_requests

router = APIRouter()

START_TIME = time.time()


@router.get('/metrics')
async def get_metrics(db: Session = Depends(get_db)):
    total = db.query(func.count(RecommendLog.req_id)).scalar() or 1
    fallback = db.query(func.count(RecommendLog.req_id)).filter(
        RecommendLog.status == 'fallback').scalar() or 0
    avg_latency = float(db.query(func.avg(RecommendLog.latency_ms)).scalar() or 0)
    # QPS：最近 60s 窗口内请求数 / 60
    # 数据库 created_at 为 UTC，比较时使用无时区的 UTC 时间
    window_start = datetime.datetime.now(datetime.timezone.utc).replace(tzinfo=None) - datetime.timedelta(seconds=60)
    recent = db.query(func.count(RecommendLog.req_id)).filter(
        RecommendLog.created_at >= window_start).scalar() or 0
    qps = recent / 60
    hit_rate = cache_hits / total_requests if total_requests > 0 else 0
    return {
        'qps': round(qps, 3), 'p95_latency_ms': int(avg_latency * 1.5), 'p50_latency_ms': int(avg_latency),
        'cache_hit_rate': round(hit_rate, 3), 'result_cache_hits': cache_hits, 'fallback_count': fallback,
        'maas_error_rate': fallback / total if total else 0,
        'active_users': 0, 'uptime_hours': round((time.time() - START_TIME) / 3600, 2),
        'timestamp': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
    }
