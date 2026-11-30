# -*- coding: utf-8 -*-
"""健康分层（REQ-0069）：liveness/readiness/dependency_health/business_readiness。"""
from __future__ import annotations

import datetime as dt
import shutil
import subprocess
from typing import Any

from fastapi import APIRouter, Request
from sqlmodel import select

from ..agent.capacity import get_capacity_guard
from ..auth import current_principal
from ..config import get_settings
from ..db import EvalCaseRow, ExpertReviewRow, PilotPairRow, ProtocolRow, db_session, get_engine, init_db
from ..rbac import check_permission

router = APIRouter()

# 外部程序用绝对路径（不依赖 PATH 相对解析，规避工作目录劫持）
_GIT_BIN = shutil.which("git")


def _build_identity() -> dict[str, Any]:
    """FEAT-20261020-11（R04 §6.1）：可识别运行版本——git 提交 + 脏标记 + 进程启动时间。

    health 不再只有 development 环境名；评审可据 build_id 对账运行实例与源码。
    git 不可用时如实标 unknown，不伪造。
    """
    commit, dirty = "unknown", None
    if _GIT_BIN:
        try:
            commit = subprocess.run(
                [_GIT_BIN, "rev-parse", "--short", "HEAD"], capture_output=True, text=True, timeout=5, check=True
            ).stdout.strip()
            status = subprocess.run(
                [_GIT_BIN, "status", "--porcelain"], capture_output=True, text=True, timeout=5, check=True
            ).stdout.strip()
            dirty = bool(status)
        except Exception:  # noqa: BLE001
            pass
    return {
        "build_id": f"{commit}{'-dirty' if dirty else ''}",
        "git_commit": commit,
        "git_dirty": dirty,
        "started_at": _PROCESS_STARTED_AT,
    }


_PROCESS_STARTED_AT = dt.datetime.now(dt.timezone.utc).isoformat()


def _memory_health() -> dict[str, Any]:
    """FEAT-42：memory 段真实探测——装配成功才 available，失败如实 false（不冒充）。"""
    from ..memory import memory_health

    return memory_health()


# R05 §6.3：构建身份在进程启动时快照一次——health 每次请求不再
# 读取工作区 git（subprocess 开销 + 运行中工作区变化不影响已运行实例的身份）
_BUILD_IDENTITY_SNAPSHOT = _build_identity()


def _utcnow_iso() -> str:
    return dt.datetime.now(dt.timezone.utc).isoformat()


@router.get("/api/capacity")
def capacity(request: Request) -> dict[str, Any]:
    """容量观测（REQ-0076，只读无副作用）：当前占用/上限/模式标签。

    三次 GET 结果一致（无写入）；mock 容量标签显式，真实基准属 M4 不冒充。
    """
    principal = current_principal(request)
    check_permission(principal, "analysis:read")
    guard = get_capacity_guard()
    return guard.snapshot("demo-tenant", principal.username)


@router.get("/api/health")
def health(request: Request) -> dict[str, Any]:
    settings = get_settings()

    # readiness：数据库 + schema 迁移 + 启动资格（容量重建）
    # R34/CAPACITY-REBUILD-FAIL-OPEN：重建失败（占用未知）时不得报告就绪
    # ——空集不能当零占用放行新任务；依赖恢复并重启成功重建后再开放。
    readiness = {"ok": False, "database": "unknown", "schema": "unknown"}
    try:
        init_db(apply_migrations=False)
        with db_session() as session:
            session.exec(select(ProtocolRow).limit(1))
        readiness = {"ok": True, "database": "ok", "schema": settings.schema_version}
    except Exception as e:  # noqa: BLE001
        readiness = {"ok": False, "database": "error", "schema": "error", "detail": str(e)[:200]}

    capacity_rebuild = getattr(getattr(request.app.state, "startup", None), "get", lambda *_: None)("capacity_rebuild")
    capacity_rebuild_ok = isinstance(capacity_rebuild, dict) and capacity_rebuild.get("ok") is True
    if readiness["ok"] and not capacity_rebuild_ok:
        readiness = {
            **readiness,
            "ok": False,
            "capacity_rebuild": "failed",
            "detail": "启动容量重建失败：任务占用状态未知，不能以空集当零占用放行（R34/CAPACITY-REBUILD-FAIL-OPEN）；依赖恢复后重启服务重建",
        }
    elif readiness["ok"]:
        readiness = {**readiness, "capacity_rebuild": "ok"}

    # dependency_health：逐项状态
    dependencies = {
        "llm": {
            "mode": settings.model_mode,
            "available": True if settings.model_mode == "mock_llm" else settings.real_llm_available(),
            "note": "" if settings.model_mode == "mock_llm" or settings.real_llm_available() else "real_llm 未配置，显式不可用",
        },
        "memory": _memory_health(),
        "data_adapters": {"mode": settings.data_mode, "available": settings.data_mode != "real"},
        "observability": {"mode": "local-logs", "available": True},
    }

    # business_readiness：分演示/技术评测/影子试点/正式发布
    business = {
        "demo": {"ready": readiness["ok"]},
        "tech_evaluation": {"ready": readiness["ok"]},
        "shadow_pilot": {
            "ready": False,
            "blockers": ["真实数据接入未批准", "真实专家未参与", "影子试点协议未批准"],
        },
        "formal_release": {
            "ready": False,
            "blockers": ["IdP/职责分离未接入", "生产持久化/容量验收未完成", "真实B0/B4效果证据 not_established"],
        },
    }

    # 启动冒烟计数（REQ-0079：不能只有 login 正常）
    smoke = {}
    if readiness["ok"]:
        with db_session() as session:
            smoke = {
                "eval_cases": len(session.exec(select(EvalCaseRow)).all()),
                "expert_reviews": len(session.exec(select(ExpertReviewRow)).all()),
                "pilot_pairs": len(session.exec(select(PilotPairRow)).all()),
                "protocols": len(session.exec(select(ProtocolRow)).all()),
            }

    return {
        "liveness": {"ok": True},
        "readiness": readiness,
        "dependency_health": {"checked_at": _utcnow_iso(), "items": dependencies},
        "business_readiness": business,
        "startup_smoke": smoke,
        "version": {
            "build": settings.env,
            **_BUILD_IDENTITY_SNAPSHOT,
            "schema": settings.schema_version,
            "data_mode": settings.data_mode,
            "model_mode": settings.model_mode,
        },
    }
