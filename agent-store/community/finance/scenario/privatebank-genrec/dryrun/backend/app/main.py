# backend/app/main.py
"""FastAPI 应用入口。"""
import asyncio
import logging
import os
import subprocess
import sys
from contextlib import asynccontextmanager
from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from app.config import settings
from app.db.session import engine, Base, SessionLocal
from app.cache.redis_client import redis_client
from app.services.embedding_service import embedding_service
from app.api import recommend, user, session, chat, health, metrics, report, product, onerec

logging.basicConfig(level=logging.INFO, format='%(asctime)s [%(name)s] %(levelname)s: %(message)s')

logger = logging.getLogger('genrec.main')

APP_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SEED_SCRIPT = os.path.join(APP_ROOT, 'scripts', 'seed_data.py')


async def _ensure_seed_data():
    """启动时若库中无数据则调用 scripts/seed_data.py 灌入模拟数据；失败只记日志，不阻断启动。

    seed_data.py 自带 --if-empty 默认语义：库中已有数据时直接跳过（约 0.3s 退出）。
    """
    if settings.seed_init_mode != 'auto':
        return
    if not os.path.exists(SEED_SCRIPT):
        logger.warning(f'未找到种子脚本，跳过数据初始化：{SEED_SCRIPT}')
        return
    try:
        proc = await asyncio.to_thread(
            subprocess.run, [sys.executable, SEED_SCRIPT],
            cwd=APP_ROOT, capture_output=True, text=True, timeout=180)
        if proc.returncode != 0:
            tail = (proc.stderr or proc.stdout or '').strip()[-300:]
            logger.warning(f'种子数据导入失败（exit {proc.returncode}）：{tail}')
            return
        lines = (proc.stderr or proc.stdout or '').strip().splitlines()
        logger.info(f'种子数据检查完成：{lines[-1] if lines else "no output"}')
    except subprocess.TimeoutExpired:
        logger.warning('种子数据导入超时（180s），已放弃；服务继续启动')
    except Exception as e:
        logger.warning(f'种子数据启动初始化跳过：{type(e).__name__}: {e}')


async def ensure_product_sid():
    """启动时若 product_sid 为空则生成语义 SID；失败只记日志，不阻断启动。

    公开（非下划线开头）以便测试直接调用，避免对受保护成员的跨模块访问。
    """
    if settings.sid_init_mode != 'auto':
        return
    db = SessionLocal()
    try:
        from app.db.models import ProductSid
        if db.query(ProductSid).count() > 0:
            return
        # 整批 60 条产品实测约 84s（慢时更久），预算需覆盖一次重试（2×120s）再留余量
        await asyncio.wait_for(embedding_service.ensure_initialized(db), timeout=300)
    except Exception as e:
        logger.warning(f'product_sid 启动初始化跳过：{type(e).__name__}: {e}')
    finally:
        db.close()


@asynccontextmanager
async def lifespan(_app: FastAPI):
    await redis_client.init()
    Base.metadata.create_all(bind=engine)
    await _ensure_seed_data()       # 先灌模拟数据（库为空才灌）
    await ensure_product_sid()      # 再按产品数据生成语义 SID
    yield
    await redis_client.close()

app = FastAPI(title='GenRec Demo', version='1.0.0', lifespan=lifespan)
app.add_middleware(CORSMiddleware, allow_origins=['*'], allow_methods=['*'], allow_headers=['*'])

app.include_router(health.router)
app.include_router(user.router, prefix='/api')
app.include_router(recommend.router, prefix='/api')
app.include_router(session.router, prefix='/api')
app.include_router(chat.router, prefix='/api')
app.include_router(metrics.router, prefix='/api')
app.include_router(report.router, prefix='/api')
app.include_router(product.router, prefix='/api')
app.include_router(onerec.router, prefix='/api')
