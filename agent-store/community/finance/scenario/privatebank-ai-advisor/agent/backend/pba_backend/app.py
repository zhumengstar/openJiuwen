# -*- coding: utf-8 -*-
"""PBA 后端应用入口：FastAPI（端口 8010，REQ-0081）。"""
from __future__ import annotations

import datetime as dt
import uuid
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse

from .api import agents, analysis, auth, clients, evaluation, health, memory, reports, reviews, tasks
from .auth import ensure_demo_accounts
from .config import get_settings
from .db import init_db
from .errors import PBAError


@asynccontextmanager
async def lifespan(application: FastAPI):
    settings = get_settings()
    # 启动：迁移 + 账户初始化（失败必须显式，不能等业务页 500，REQ-0079）
    init_result = init_db()
    created = ensure_demo_accounts()
    # R33/CAPACITY-COLD-REBUILD（REQ-0067/0076）：readiness 接收新任务前，
    # 从 DB 持久任务状态按真实 task_id 重建容量守卫占位——重启后 10 个
    # pending 任务仍计入 queued，第 11 个仍被 429 背压（不归零泄漏额度）。
    # waiting 按占位处理（人工等待中未终态），running 重建后视为 running
    # 占位（单进程演示：进程已重启，活跃流已断，任务实际等待人工/重跑，
    # 后续由生命周期端点按 task_id 幂等释放，不误减其他任务）。
    rebuild = _rebuild_capacity_from_db()
    application.state.startup = {
        "at": dt.datetime.now(dt.timezone.utc).isoformat(),
        "schema": init_result,
        "demo_accounts_created": created,
        "data_mode": settings.data_mode,
        "model_mode": settings.model_mode,
        "capacity_rebuild": rebuild,
    }
    yield


def _rebuild_capacity_from_db() -> dict:
    """R33/CAPACITY-COLD-REBUILD：启动准入前按真实 task_id 重建守卫。"""
    from .agent.capacity import get_capacity_guard
    from .db import AgentTaskRow, db_session

    try:
        with db_session() as session:
            rows = (
                session.query(AgentTaskRow)
                .filter(
                    AgentTaskRow.tenant_id == "demo-tenant",
                    AgentTaskRow.state.in_(("pending", "running", "waiting")),
                )
                .all()
            )
            running_ids = [r.id for r in rows if r.state == "running"]
            queued_ids = [r.id for r in rows if r.state in ("pending", "waiting")]
        guard = get_capacity_guard()
        guard.rebuild_from_db(
            "demo-tenant",
            running_states=["running"],
            queued_states=["pending", "waiting"],
            counts={"running": len(running_ids), "queued": len(queued_ids)},
            running_task_ids=running_ids,
            queued_task_ids=queued_ids,
        )
        return {"ok": True, "running": len(running_ids), "queued": len(queued_ids)}
    except Exception as exc:  # noqa: BLE001
        # 重建失败如实留痕（不冒充成功）；守卫保持空集意味着额度泄漏风险，
        # 显式暴露在 startup 状态中，供健康检查/运维核对
        return {"ok": False, "error": f"{type(exc).__name__}: {exc}"}


app = FastAPI(
    title="PBA 昇衡智投后端",
    version="0.1.0",
    description="私银AI战略资产配置、另类资产估值与流动性预警系统（重建版）",
    lifespan=lifespan,
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["http://localhost:5180", "http://127.0.0.1:5180"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.middleware("http")
async def request_id_middleware(request: Request, call_next):
    request.state.request_id = request.headers.get("x-request-id") or str(uuid.uuid4())
    response = await call_next(request)
    response.headers["x-request-id"] = request.state.request_id
    return response


@app.middleware("http")
async def nonfinite_json_reject_middleware(request: Request, call_next):
    """R38/W3（FEAT-20261028-52）：JSON 请求体非有限数 fail-closed。

    Python json 宽松接受 NaN/Infinity/-Infinity 字面量，pydantic v2 默认
    allow_inf_nan=True 会把 NaN 放进 float 字段，引擎若吞下则以伪数值
    输出（fail-open）。本中间件对 JSON 请求体用严格解析探测一次：
    parse_constant 遇到三个非有限字面量即返回 422 code=nonfinite_input
    （结构化错误合同，含 request_id）。非 JSON 请求（SSE/上传）直通；
    无 body 直通。合法 JSON（含 0/负数/科学计数）不受影响。其他坏
    JSON 交 FastAPI 原生 422 路径（不在此冒充）。
    """
    if request.method in ("POST", "PUT", "PATCH") and "application/json" in (request.headers.get("content-type") or ""):
        body = await request.body()
        if body:
            import json as _json

            _bad: str | None = None

            def _reject_constant(name: str):
                nonlocal _bad
                _bad = name
                raise ValueError(name)

            try:
                _json.loads(body, parse_constant=_reject_constant)
            except ValueError:
                if _bad is not None:
                    from .errors import error_body

                    request_id = getattr(request.state, "request_id", str(uuid.uuid4()))
                    return JSONResponse(
                        status_code=422,
                        content=error_body(_make_nonfinite_error(_bad), request_id),
                    )
                # 无 _bad：普通 json 解析错误（坏语法/编码）→ 原生 422 路径
    return await call_next(request)


def _make_nonfinite_error(name: str):
    from .errors import NonFiniteNumberError

    return NonFiniteNumberError(
        f"请求体含非有限数字面量 {name}（NaN/Infinity 不是合法 JSON 数值；请提交有限数值）"
    )


@app.middleware("http")
async def observability_middleware(request: Request, call_next):
    """结构化访问日志（REQ-0075）：method/path/status/duration/request_id；敏感头不打。"""
    import logging
    import time as _time

    logger = logging.getLogger("pba.access")
    started = _time.perf_counter()
    response = await call_next(request)
    duration_ms = round((_time.perf_counter() - started) * 1000, 1)
    # 健康探针不打日志（避免噪音）；敏感查询串不打
    path = request.url.path
    if not path.startswith("/api/health"):
        logger.info(
            "%s %s -> %s %sms rid=%s",
            request.method,
            path,
            response.status_code,
            duration_ms,
            getattr(request.state, "request_id", "-"),
        )
    response.headers["x-response-time-ms"] = str(duration_ms)
    return response


@app.exception_handler(PBAError)
async def handle_pba_error(request: Request, exc: PBAError):
    from .errors import error_body

    request_id = getattr(request.state, "request_id", str(uuid.uuid4()))
    return JSONResponse(status_code=exc.status_code, content=error_body(exc, request_id))


app.include_router(health.router)
app.include_router(auth.router)
app.include_router(clients.router)
app.include_router(tasks.router)
app.include_router(agents.router)
app.include_router(analysis.router)
app.include_router(evaluation.router)
app.include_router(reports.router)
app.include_router(reviews.router)
app.include_router(memory.router)
