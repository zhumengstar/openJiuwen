"""认证与状态入口。"""

from __future__ import annotations

import importlib.metadata as md

from fastapi import APIRouter, Depends
from pydantic import BaseModel
from sqlalchemy import or_
from sqlalchemy.orm import Session

from app.api.deps import get_db, get_principal
from app.config import (
    APP_VERSION,
    BUILD_ID,
    DERIVATION_VERSION,
    SCHEMA_VERSION,
    SOURCE_COMMIT,
    get_settings,
)
from app.security.principal import PrincipalContext
from app.services.auth import authenticate, issue_token, list_accounts
from app.services.memory_adapter import MemoryAdapter, memory_status

router = APIRouter()


class TokenRequest(BaseModel):
    username: str
    password: str


@router.get("/auth/users")
def list_users(session: Session = Depends(get_db)) -> dict:
    return {
        "users": [
            {"username": item["username"], "roles": item["roles"], "display": item["display"], "demo": True}
            for item in list_accounts(session)
        ],
        "note": "演示角色选择不替代服务器认证",
    }


@router.post("/auth/token")
def token(req: TokenRequest, session: Session = Depends(get_db)) -> dict:
    principal = authenticate(req.username, req.password, session)
    jwt_token, expires = issue_token(principal)
    return {
        "access_token": jwt_token,
        "token_type": "bearer",
        "expires_at": expires.isoformat(),
        "actor": principal.actor_id,
        "roles": list(principal.roles),
    }


def _sdk_version(name: str) -> str:
    try:
        return md.version(name)
    except Exception:
        return "unavailable"


@router.get("/api/status")
def status(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    settings = get_settings()
    # 健康=真实采样推导，配置存在≠healthy。状态分开：
    # not_configured / unsampled / healthy / degraded（模型错误）/ rule_fallback（未配置走规则）
    from datetime import UTC, datetime, timedelta

    from sqlalchemy import func, select

    from app.db import models as m

    configured = bool(settings.llm_api_key)
    # 有 key 但配置组合无效（如空
    # base_url——SDK 构造即失败）单列 misconfigured，不冒充"已配置待采样"，
    # 也不把本地配置错误混进 provider 健康分母。
    config_problem = settings.llm_config_problem()
    since = datetime.now(UTC) - timedelta(hours=1)
    # 按当前配置指纹分组采样（/H-PROVIDER-SAMPLE）：
    # 只统计与当前 provider/model 匹配的 AIRun；规则降级样本（rule_fallback）
    # 与切配置前的旧样本不冒充当前 provider 健康。
    base = (settings.llm_base_url or "").rstrip("/")
    host = base.split("//")[-1] if base else "default"
    fingerprint = f"{host}/{settings.llm_model}"
    ok_cnt = (
        session.execute(
            select(func.count())
            .select_from(m.AIRun)
            .where(
                m.AIRun.started_at >= since,
                m.AIRun.status == "finished",
                m.AIRun.model == fingerprint,
            )
        ).scalar()
        or 0
    )
    # provider 故障分母只计 provider_error
    # （授权拒绝/管道失败/取消不再判坏模型）；旧数据（空类别）保守计入。
    fail_cnt = (
        session.execute(
            select(func.count())
            .select_from(m.AIRun)
            .where(
                m.AIRun.started_at >= since,
                m.AIRun.status == "failed",
                m.AIRun.model == fingerprint,
                or_(
                    m.AIRun.error_category == "provider_error",
                    m.AIRun.error_category == "",
                    m.AIRun.error_category.is_(None),
                ),
            )
        ).scalar()
        or 0
    )
    if not configured:
        state = "not_configured"
    elif config_problem:
        state = "misconfigured"
    elif ok_cnt == 0 and fail_cnt == 0:
        state = "unsampled"
    elif fail_cnt > 0 and ok_cnt == 0:
        state = "degraded"
    elif fail_cnt > 0:
        state = "degraded_partial"
    else:
        state = "healthy"
    # 上次成功/失败时间
    # （当前指纹最近一次，不限窗口）——支撑业务侧"最近1小时无新调用，
    # 上次成功：时间"与"连接待验证"的区分；授权失败/取消不是 provider
    # 故障（合同保持），不进 last_provider_failure_at。
    last_success = session.execute(
        select(m.AIRun.started_at)
        .where(m.AIRun.status == "finished", m.AIRun.model == fingerprint)
        .order_by(m.AIRun.started_at.desc())
        .limit(1)
    ).scalar_one_or_none()
    last_provider_failure = session.execute(
        select(m.AIRun.started_at)
        .where(
            m.AIRun.status == "failed",
            m.AIRun.model == fingerprint,
            or_(
                m.AIRun.error_category == "provider_error",
                m.AIRun.error_category == "",
                m.AIRun.error_category.is_(None),
            ),
        )
        .order_by(m.AIRun.started_at.desc())
        .limit(1)
    ).scalar_one_or_none()
    llm_health = {
        "configured": configured,
        "state": state,
        "model": settings.llm_model,
        "provider_fingerprint": fingerprint,
        "samples_last_1h": {"ok": ok_cnt, "failed": fail_cnt},
        "last_success_at": last_success.isoformat() if last_success else None,
        "last_provider_failure_at": last_provider_failure.isoformat() if last_provider_failure else None,
        "config_problem": config_problem,
        "note": "健康由真实运行采样推导，且仅统计当前 provider/model 指纹样本；"
        "规则降级成功与旧配置样本不冒充当前 provider 健康；"
        "misconfigured=配置组合无效（本地问题，非 provider 故障）",
    }
    from app.services.agent_runtime import build_runtime

    runtime = build_runtime()
    adapter = MemoryAdapter()
    return {
        "app": {
            "version": APP_VERSION,
            "build": BUILD_ID,
            "commit": SOURCE_COMMIT,
            "schema": SCHEMA_VERSION,
            "derivation": DERIVATION_VERSION,
        },
        "sdk": {
            "openjiuwen": _sdk_version("openjiuwen"),
            "jiuwen_memory": _sdk_version("JiuwenMemory"),
            "agent_mode": runtime.mode,
        },
        "llm_health": llm_health,
        "memory": memory_status(adapter),
        "auth": {"actor": principal.actor_id, "roles": list(principal.roles)},
    }
