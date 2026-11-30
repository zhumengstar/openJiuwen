# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Run observability endpoints: pages, configuration, status and Modeling.

Page reads are open to every signed-in user: admins see every run, other
users only the runs they started in workspaces they can access;
configuration is admin-only. While local observability
is disabled the page reads answer ``409 OBSERVABILITY_DISABLED``; the Modeling
fallback is a service contract and keeps answering from history.

Reads scan fact files, so they run on worker threads behind their own small
capacity limiter instead of the business ``short_io`` pool: heavy dashboard
queries queue among themselves and never delay business requests.
"""

from __future__ import annotations

import asyncio
from dataclasses import replace
import threading
import time
from typing import Any, Callable, Optional, TypeVar
import weakref

import anyio
import anyio.to_thread

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse

from api.auth.auth import AuthUser, get_auth_manager, require_admin_user, require_authenticated_user
from api.auth.service_auth import modeling_service_authorized
from api.request_parsing import read_optional_json_object
from integration.observability import ObservabilityConfigError, current_config, save_config, storage_usage
from integration.observability.query import (  # the package-level read models
    DEFAULT_PAGE_SIZE,
    MAX_PAGE_SIZE,
    RUN_STATUSES,
    RunFilters,
    VisibleScope,
    build_overview,
    build_run_detail,
    list_runs,
    locate_run,
    modeling_run_tools,
    next_session_run,
    resolve_window,
    today_utc,
)
from utils.logging import get_logger
from workspace.workspaces import resolve_workspace_id

performance_router = APIRouter()

READ_CONCURRENCY = 2
# Status and configuration are cheap and decide what the user sees (the
# navigation entry, the switch): they never queue behind page scans.
LIGHT_CONCURRENCY = 2
_T = TypeVar("_T")
# One limiter per event loop and kind: anyio limiters must not cross loops (tests run several).
_limiters: "weakref.WeakKeyDictionary[asyncio.AbstractEventLoop, dict[str, anyio.CapacityLimiter]]" = (
    weakref.WeakKeyDictionary()
)


async def _run_limited(kind: str, capacity: int, function: Callable[..., _T], *args: Any) -> _T:
    loop = asyncio.get_running_loop()
    per_loop = _limiters.setdefault(loop, {})
    limiter = per_loop.get(kind)
    if limiter is None:
        limiter = per_loop[kind] = anyio.CapacityLimiter(capacity)
    return await anyio.to_thread.run_sync(function, *args, limiter=limiter)


async def _read(function: Callable[..., _T], *args: Any) -> _T:
    """Page reads: scans of the fact files, at most two at a time."""
    return await _run_limited("pages", READ_CONCURRENCY, function, *args)


async def _light(function: Callable[..., _T], *args: Any) -> _T:
    return await _run_limited("light", LIGHT_CONCURRENCY, function, *args)

logger = get_logger("api.routes.performance")
_RUN_NOT_FOUND = {"error": "Run not found"}
_DISABLED = {"code": "OBSERVABILITY_DISABLED", "detail": "本地观测已关闭"}


def _now_ms() -> int:
    return int(time.time() * 1000)


def _text(request: Request, name: str) -> Optional[str]:
    return str(request.query_params.get(name) or "").strip() or None


class _InvalidFilter(ValueError):
    pass


def _integer(request: Request, name: str) -> Optional[int]:
    """An integer parameter; a value that does not parse is rejected, not dropped."""
    value = _text(request, name)
    if value is None:
        return None
    try:
        return int(value)
    except ValueError as exc:
        raise _InvalidFilter("{} must be an integer".format(name)) from exc


def _overview_filters(request: Request) -> RunFilters:
    """The four filters the overview (and its day rollups) can apply."""
    status = _text(request, "status")
    if status is not None and status not in RUN_STATUSES:
        # Dropping it would silently widen the result to every status.
        raise _InvalidFilter("status must be one of: {}".format(", ".join(sorted(RUN_STATUSES))))
    return RunFilters(
        user=_text(request, "user"),
        workspace=_text(request, "workspace"),
        status=status,
        model=_text(request, "model"),
    )


def _visible_filters(filters: RunFilters, scope: VisibleScope) -> RunFilters:
    """Non-admin users only ever read their own runs: a user condition does not apply to them."""
    return replace(filters, user=None) if scope.initiator is not None and filters.user is not None else filters


def _list_filters(request: Request) -> RunFilters:
    shared = _overview_filters(request)
    return RunFilters(
        user=shared.user,
        workspace=shared.workspace,
        status=shared.status,
        model=shared.model,
        session=_text(request, "session"),
        tool=_text(request, "tool"),
        from_ms=_integer(request, "from"),
        to_ms=_integer(request, "to"),
        min_ms=_integer(request, "min_ms"),
    )


def _window(request: Request, now_ms: int):
    return resolve_window(_text(request, "window"), now_ms=now_ms, retention_days=current_config().retention_days)


def _status_body(user: AuthUser) -> dict[str, Any]:
    config = current_config()
    body: dict[str, Any] = {"enabled": config.enabled, "retention_days": config.retention_days}
    if user.role == "admin":
        body["storage"] = storage_usage().as_dict()
    return body


ACCOUNTS_CACHE_S = 60
# A failed listing is retried after this long instead of on every overview.
ACCOUNTS_FAILURE_RETRY_S = 30
ACCOUNTS_WARNING_INTERVAL_S = 600
_accounts_cache: dict[str, Any] = {"at": float("-inf"), "names": [], "warned_at": float("-inf")}
_accounts_lock = threading.Lock()


def _account_names(request: Request) -> list[str]:
    """Every account, so the admin's user filter also lists users without runs.

    The account list may come from a remote auth service: it is cached for a
    minute, a failure keeps the last list for half a minute, and failures are
    logged at most every ten minutes. Callers run it on its own one-slot
    limiter, so a slow auth service never holds up the status endpoint.
    """
    now = time.monotonic()
    with _accounts_lock:
        if now - _accounts_cache["at"] < ACCOUNTS_CACHE_S:
            return list(_accounts_cache["names"])
    try:
        names = [str(user.get("username") or "") for user in get_auth_manager(request).list_users()]
    except Exception:
        with _accounts_lock:
            warn = now - _accounts_cache["warned_at"] >= ACCOUNTS_WARNING_INTERVAL_S
            if warn:
                _accounts_cache["warned_at"] = now
            _accounts_cache["at"] = now - ACCOUNTS_CACHE_S + ACCOUNTS_FAILURE_RETRY_S
            names = list(_accounts_cache["names"])
        if warn:
            logger.warning("Failed to list accounts for the observability user filter", exc_info=True)
        return names
    with _accounts_lock:
        _accounts_cache.update(at=now, names=names)
    return names


def _config_body() -> dict[str, Any]:
    return {**current_config().ui_values(), "storage": storage_usage().as_dict()}


@performance_router.get("/api/local-observability/status")
async def get_local_observability_status(current_user: AuthUser = Depends(require_authenticated_user)):
    return await _light(_status_body, current_user)


@performance_router.get("/api/local-observability/config", dependencies=[Depends(require_admin_user)])
async def get_local_observability_config():
    return await _light(_config_body)


@performance_router.patch("/api/local-observability/config", dependencies=[Depends(require_admin_user)])
async def update_local_observability_config(request: Request):
    payload = await read_optional_json_object(request)
    if not payload:
        return JSONResponse({"detail": "请求体不能为空"}, status_code=400)

    def update() -> dict[str, Any]:
        save_config(payload)
        return _config_body()

    try:
        return await _light(update)
    except ObservabilityConfigError as exc:
        return JSONResponse({"detail": str(exc)}, status_code=400)


@performance_router.get("/api/local-observability/overview")
async def get_local_observability_overview(
    request: Request,
    current_user: AuthUser = Depends(require_authenticated_user),
):
    if not current_config().enabled:
        return JSONResponse(_DISABLED, status_code=409)
    now_ms = _now_ms()
    try:
        window, filters = _window(request, now_ms), _overview_filters(request)
    except _InvalidFilter as exc:
        return JSONResponse({"detail": str(exc)}, status_code=400)
    known_users = (
        await _run_limited("accounts", 1, _account_names, request) if current_user.role == "admin" else ()
    )

    def read() -> dict[str, Any]:
        # Listing workspaces reads files, so the scope is built off the event loop.
        scope = VisibleScope.for_user(current_user)
        return build_overview(
            scope, window, _visible_filters(filters, scope), today=today_utc(now_ms), known_users=known_users
        )

    return await _read(read)


@performance_router.get("/api/local-observability/runs")
async def list_local_observability_runs(
    request: Request,
    current_user: AuthUser = Depends(require_authenticated_user),
):
    if not current_config().enabled:
        return JSONResponse(_DISABLED, status_code=409)
    try:
        window, filters = _window(request, _now_ms()), _list_filters(request)
        requested = _integer(request, "limit")
        # Out-of-range sizes take the nearest bound, so 0 and -1 both mean one row.
        limit = DEFAULT_PAGE_SIZE if requested is None else min(max(requested, 1), MAX_PAGE_SIZE)
    except _InvalidFilter as exc:
        return JSONResponse({"detail": str(exc)}, status_code=400)

    def read() -> dict[str, Any]:
        scope = VisibleScope.for_user(current_user)
        return list_runs(
            scope,
            window,
            _visible_filters(filters, scope),
            sort=_text(request, "sort") or "start_ms",
            order=_text(request, "order") or "desc",
            cursor=_text(request, "cursor"),
            limit=limit,
        )

    return await _read(read)


@performance_router.get("/agentic/performance/runs/{run_id}")
async def get_run_performance(
    run_id: str,
    request: Request,
    current_user: AuthUser = Depends(require_authenticated_user),
):
    if not current_config().enabled:
        return JSONResponse(_DISABLED, status_code=409)

    def read() -> Optional[dict[str, Any]]:
        scope = VisibleScope.for_user(current_user)
        hinted = _text(request, "workspace")
        candidates = scope.narrowed(hinted) + [workspace for workspace in scope.narrowed(None) if workspace != hinted]
        now_ms = _now_ms()
        found = locate_run(
            candidates,
            run_id,
            now_ms=now_ms,
            retention_days=current_config().retention_days,
            initiator=scope.initiator,
        )
        if found is None:
            return None
        detail = build_run_detail(*found)
        detail["run"].update(scope.workspace_display().get(found[0], {}))
        if found[1].get("status") == "awaiting_input":
            detail["next_run"] = next_session_run(*found, now_ms=now_ms, initiator=scope.initiator)
        return detail

    body = await _read(read)
    if body is None:
        return JSONResponse(_RUN_NOT_FOUND, status_code=404)
    return body


@performance_router.get("/agentic/internal/modeling/performance/runs/{run_id}")
async def get_modeling_run_performance(run_id: str, request: Request):
    """Return one run's direct tool calls to the trusted Modeling service."""
    if not modeling_service_authorized(request):
        return JSONResponse({"error": "Forbidden"}, status_code=403)
    try:
        workspace_id = resolve_workspace_id(request)
    except KeyError as exc:
        return JSONResponse({"detail": str(exc)}, status_code=404)
    except ValueError as exc:
        return JSONResponse({"detail": str(exc)}, status_code=400)
    session_id = _text(request, "session_id")

    def read() -> Optional[dict[str, Any]]:
        found = locate_run(
            [workspace_id],
            run_id,
            now_ms=_now_ms(),
            retention_days=current_config().retention_days,
        )
        if found is None or (session_id and found[1].get("session_id") != session_id):
            return None
        return modeling_run_tools(*found)

    # One indexed lookup: it must not queue behind page scans.
    body = await _light(read)
    if body is None:
        return JSONResponse(_RUN_NOT_FOUND, status_code=404)
    return body
