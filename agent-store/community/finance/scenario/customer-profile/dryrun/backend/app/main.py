"""FastAPI 应用装配。"""

from __future__ import annotations

import asyncio
import logging
from contextlib import asynccontextmanager
from datetime import UTC, datetime

from fastapi import FastAPI
from sqlalchemy import inspect as sa_inspect
from sqlalchemy import text as sa_text

from app.api import a2a, actions, agent, auth, channels, customers, events, governance, graph, professionals, prospects
from app.config import APP_VERSION, PROJECT_ROOT, get_settings
from app.core.errors import install_error_handlers
from app.db.base import init_db, session_scope
from app.services.recompute import run_worker, scan_boundaries

logger = logging.getLogger("cdp.worker")

WORKER_INTERVAL_SECONDS = 5.0
BOUNDARY_SCAN_SECONDS = 60.0
WORKER_BATCH_LIMIT = 20


async def _worker_loop(stop: asyncio.Event) -> None:
    """持续后台 worker：处理持久队列任务（接线）。

    幂等/去重由 RecomputeJob.dedupe_key 与状态机保证；失败任务按退避重试。
    """
    while not stop.is_set():
        try:
            await asyncio.to_thread(_run_worker_once)
        except Exception:  # noqa: BLE001 - worker 不因单次故障退出
            logger.exception("recompute worker iteration failed")
        try:
            await asyncio.wait_for(stop.wait(), timeout=WORKER_INTERVAL_SECONDS)
        except TimeoutError:
            pass


def _run_worker_once() -> None:
    with session_scope() as session:
        run_worker(session, datetime.now(UTC), limit=WORKER_BATCH_LIMIT)


def _dispatch_outbox_once() -> int:
    """Outbox 至少一个真实幂等消费者：事件审计标记派发。

    消费动作幂等：按 pending 状态选取，成功后标记 dispatched；重复派发无副作用
    （dispatched_at 只前进；此处为审计型消费者，不触达外部系统）。
    """
    from sqlalchemy import select

    from app.db import models as m

    dispatched = 0
    with session_scope() as session:
        rows = (
            session.execute(
                select(m.OutboxEvent).where(m.OutboxEvent.status == "pending").order_by(m.OutboxEvent.id).limit(50)
            )
            .scalars()
            .all()
        )
        now = datetime.now(UTC)
        for obx in rows:
            obx.status = "dispatched"
            obx.dispatched_at = now
            obx.attempts += 1
            dispatched += 1
    return dispatched


async def _boundary_loop(stop: asyncio.Event) -> None:
    """边界调度：TTL/同意到期扫描入队（接线）。"""
    while not stop.is_set():
        try:
            await asyncio.to_thread(_scan_boundaries_once)
            await asyncio.to_thread(_dispatch_outbox_once)
        except Exception:  # noqa: BLE001
            logger.exception("boundary/outbox iteration failed")
        try:
            await asyncio.wait_for(stop.wait(), timeout=BOUNDARY_SCAN_SECONDS)
        except TimeoutError:
            pass


def _scan_boundaries_once() -> None:
    with session_scope() as session:
        scan_boundaries(session, datetime.now(UTC))


def _startup_schema_check() -> None:
    """启动 schema 兼容检查取代裸 create_all。

    - 空库（无业务表）：create_all 建基线并打 alembic head 戳（新库起步）。
    - 既有库：核对 alembic 版本 = head；落后/分叉 → fail-fast 提示先迁移，
      不静默 create_all 追加新列掩盖 schema 漂移。
    - 非 alembic 管理的旧库（无 alembic_version 表但有业务表）：拒绝启动并提示。
    - CDP_SKIP_SCHEMA_CHECK=1（隔离测试/演练库）：跳过校验（显式声明，不默认）。
    """
    from app.config import env_flag

    if env_flag("CDP_SKIP_SCHEMA_CHECK"):
        init_db()
        logger.warning("schema check skipped by CDP_SKIP_SCHEMA_CHECK (isolated/test database)")
        return
    from alembic.config import Config as AlembicConfig

    from alembic import command
    from app.db import base as db_base

    engine = db_base.get_engine()
    inspector = sa_inspect(engine)
    tables = set(inspector.get_table_names())
    business_tables = tables - {"alembic_version"}
    if not business_tables:
        init_db()  # 空库：建基线
        # 打 head 戳：新库从当前 head 起步
        cfg = AlembicConfig(str(PROJECT_ROOT / "alembic.ini"))
        cfg.set_main_option("script_location", str(PROJECT_ROOT / "alembic"))
        command.stamp(cfg, "head")
        logger.info("empty database initialized and stamped at alembic head")
        return
    if "alembic_version" not in tables:
        raise RuntimeError(
            "database has business tables but no alembic_version; "
            "run `alembic stamp` after review or start from an empty database"
        )
    with engine.connect() as conn:
        current = conn.execute(sa_text("SELECT version_num FROM alembic_version")).scalar()
    from alembic.script import ScriptDirectory

    cfg = AlembicConfig(str(PROJECT_ROOT / "alembic.ini"))
    cfg.set_main_option("script_location", str(PROJECT_ROOT / "alembic"))
    head = ScriptDirectory.from_config(cfg).get_current_head()
    if current != head:
        raise RuntimeError(
            f"schema version mismatch: db={current} head={head}; run `alembic upgrade head` before start"
        )
    logger.info("schema check passed: %s == head", current)


@asynccontextmanager
async def lifespan(application: FastAPI):
    # 启动只校验/建表，不自动补种、不改授权、不刷新业务状态
    settings = get_settings()
    # 服务器模式拒绝开发默认凭据（fail-fast，不静默暴露）
    settings.validate_server_mode()
    # schema 兼容校验优先于建表——既有库时校验模型与 schema 一致
    # （alembic 版本核对）；空库/新库才 create_all 建基线。
    _startup_schema_check()
    if settings.enable_background_worker:
        stop = asyncio.Event()
        tasks = [
            asyncio.create_task(_worker_loop(stop), name="recompute-worker"),
            asyncio.create_task(_boundary_loop(stop), name="boundary-scan"),
        ]
        logger.info("background worker started")
        try:
            yield
        finally:
            stop.set()
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            logger.info("background worker stopped")
    else:
        yield


def create_app() -> FastAPI:
    application = FastAPI(title="客户画像系统2.0", version=APP_VERSION, lifespan=lifespan)
    install_error_handlers(application)

    application.include_router(auth.router, tags=["auth"])
    application.include_router(customers.router, tags=["customers"])
    application.include_router(events.router, tags=["events"])
    application.include_router(graph.router, tags=["graph"])
    application.include_router(actions.router, tags=["actions"])
    application.include_router(agent.router, tags=["agent"])
    application.include_router(a2a.router, tags=["a2a"])
    application.include_router(governance.router, tags=["governance"])
    application.include_router(prospects.router, tags=["prospects"])
    application.include_router(channels.router, tags=["channels"])
    application.include_router(professionals.router, tags=["professionals"])

    @application.get("/")
    def root() -> dict:
        return {"name": "客户画像系统2.0", "version": APP_VERSION, "docs": "/docs"}

    return application


app = create_app()
