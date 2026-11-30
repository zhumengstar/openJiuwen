# -*- coding: utf-8 -*-
"""FastAPI 主应用：只读面 + 健康 + 场景重置 + 任务 + AG-UI SSE + 案件事件总线。

API 前缀 /api；AG-UI 端点 /agui/run。
"""
from __future__ import annotations

import asyncio
import json
import os
import time
from pathlib import Path
from typing import Optional

from fastapi import FastAPI, HTTPException, Query, Request, Response
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, StreamingResponse

import seed as seed_mod
from state_store import StateStore, DEFAULT_DB_PATH, now_iso
from case_state import case_state
from agent import CaseAgent
from agent import model_request_count
from worker import TaskWorker, EventBus
from workspace import (
    WorkspaceManager, WorkspaceConflict, WorkspaceRuntime,
    WORKSPACE_BUSINESS, WORKSPACE_PRESENTATION, ACTIVE_TASK_STATUSES,
)
from approval import (
    GateError, evaluate_policy, replay_policy, submit_approval,
    list_conditions, waive_condition, create_contract_revision,
    latest_contract, consistency_check, disbursement_gate,
    execute_disbursement, list_disbursements, list_decisions,
    publish_policy_pack, create_policy_exception, list_policy_exceptions,
    correct_decision, set_case_stage,
)
from caseops import (
    update_evidence_status, generate_report, list_reports, get_report,
    recheck_version, recheck_scope,
)
from events import (
    deliver_event, verify_inbox_item, create_post_loan_action,
    assign_post_loan_action, complete_post_loan_action,
    list_post_loan_actions, list_external_events,
)
from dashboard import (
    dashboard, dashboard_disposition, graph, contagion_scan,
    portfolio, portfolio_scan, distill_playbook, list_playbooks,
    apply_playbook, list_playbook_applications,
    run_evaluation, latest_evaluation,
)

APP_VERSION = "0.2.0"


# 加载 backend/.env（存在时），不覆盖已设置的环境变量
def _load_dotenv() -> None:
    env_file = Path(__file__).parent / ".env"
    if not env_file.exists():
        return
    for line in env_file.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, _, v = line.partition("=")
        k, v = k.strip(), v.strip()
        if k and k not in os.environ:
            os.environ[k] = v

_load_dotenv()

# auth 需在 .env 加载后导入，确保 AUTH_USERNAME/AUTH_PASSWORD/AUTH_SECRET 生效
import auth  # noqa: E402

db_path = Path(os.environ.get("STATE_DB", DEFAULT_DB_PATH))

app = FastAPI(title="持续信用案件智能体", version=APP_VERSION)
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"], allow_methods=["*"], allow_headers=["*"],
)

# 授权门禁：默认生产库启用单账号登录，未登录不能访问任何后端路由；
# AUTH_REQUIRED=auto 时临时库（冒烟/测试）自动关闭，避免测试全面改造。
_AUTH_ENABLED = auth.auth_required(db_path)
_AUTH_PUBLIC = {"/api/auth/login", "/api/auth/logout"}


class AuthGuardMiddleware:
    """纯 ASGI 中间件：不缓冲 SSE，只在入口校验签名 Cookie。"""

    def __init__(self, app_inst):
        self.app = app_inst

    async def __call__(self, scope, receive, send):
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return
        path = scope.get("path") or ""
        if (not _AUTH_ENABLED or scope.get("method") == "OPTIONS"
                or path in _AUTH_PUBLIC):
            await self.app(scope, receive, send)
            return
        raw = dict(scope.get("headers") or []).get(b"cookie", b"").decode("latin-1")
        token = None
        for part in raw.split(";"):
            key, _, value = part.strip().partition("=")
            if key == auth.COOKIE_NAME:
                token = value
                break
        user = auth.verify_session(token)
        if not user:
            body = json.dumps({"detail": "未登录或登录已过期，请重新登录"},
                              ensure_ascii=False).encode()
            await send({
                "type": "http.response.start",
                "status": 401,
                "headers": [
                    (b"content-type", b"application/json; charset=utf-8"),
                    (b"content-length", str(len(body)).encode()),
                ],
            })
            await send({"type": "http.response.body", "body": body})
            return
        scope.setdefault("state", {})["auth_user"] = user
        await self.app(scope, receive, send)


app.add_middleware(AuthGuardMiddleware)

MODE = os.environ.get("AGENT_MODE", "demo")  # mock | demo | real（业务空间进程模式）

# ------------------------------------------------ r3 双工作空间（REQ-0038/0039）
# business = 既有 state.db 原地保留；presentation = 独立 demo_state.db。
# 全部业务路由经 X-Workspace 头路由到目标空间；缺省 business。
bus = EventBus()
spaces = WorkspaceManager(bus)

for _rt in (spaces.business, spaces.presentation):
    _rt.worker = TaskWorker(_rt.store, _rt.agent, bus,
                            workspace_id=_rt.workspace_id)

# 兼容旧代码／既有测试的模块级引用：默认指向业务空间
store = spaces.business.store
agent = spaces.business.agent
worker = spaces.business.worker

# 标准 A2A v1 协议网关：AgentCard + JSON-RPC(message/send|message/stream) + REST
# （A2A 是外部消费通道，固定绑定业务空间）
from a2a_gateway import mount_a2a  # noqa: E402

mount_a2a(app, spaces.business.store, spaces.business.worker)


def _ws(request: Request = None, header: str = None) -> WorkspaceRuntime:
    """从请求头解析目标工作空间（缺省 business）。

    SSE 端点（EventSource 无法携带自定义头）支持 ?workspace= 查询参数回退，
    优先级：显式 header 参数 > X-Workspace 请求头 > workspace 查询参数 > business。
    """
    if header is not None and header:
        return spaces.resolve(header)
    raw = ""
    if request is not None:
        raw = request.headers.get("X-Workspace") or ""
        if not raw:
            try:
                raw = request.query_params.get("workspace") or ""
            except Exception:
                raw = ""
    return spaces.resolve(raw)


def _ws_store(request: Request) -> StateStore:
    return _ws(request).store


def _ws_worker(request: Request) -> TaskWorker:
    return _ws(request).worker


# ---------------------------------------------------------------- 登录（本地单账号）
@app.post("/api/auth/login")
def auth_login(payload: dict, response: Response):
    data = payload if isinstance(payload, dict) else {}
    if not auth.verify_credentials(data.get("username"), data.get("password")):
        raise HTTPException(401, "用户名或密码错误")
    response.set_cookie(
        auth.COOKIE_NAME, auth.create_session(auth.USERNAME),
        max_age=auth.SESSION_TTL, httponly=True, samesite="lax", path="/",
        secure=os.environ.get("AUTH_COOKIE_SECURE") == "1",
    )
    return {"ok": True, "username": auth.USERNAME, "expiresIn": auth.SESSION_TTL}


@app.post("/api/auth/logout")
def auth_logout(response: Response):
    response.delete_cookie(auth.COOKIE_NAME, path="/")
    return {"ok": True}


@app.get("/api/auth/me")
def auth_me(request: Request):
    return {"ok": True, "username": getattr(request.state, "auth_user", "")}


# ---------------------------------------------------------------- health
@app.get("/api/health")
def health(request: Request):
    rt = _ws(request)
    return {
        "ok": True,
        "mode": rt.execution_mode if rt is spaces.presentation else MODE,
        "agentReady": True,
        "appVersion": APP_VERSION,
        "seedVersion": rt.store.get_meta("seedVersion", ""),
        "dbPath": str(rt.db_path),
        "scenario": rt.store.get_meta("scenario", ""),
        "workspace": rt.workspace_id,
        "activeWorkspace": spaces.active,
        "modelRequests": model_request_count(),
        "now": now_iso(),
    }


# ---------------------------------------------------------------- workspace（r3 REQ-0038/0039/0041）
@app.get("/api/workspace")
def workspace_status():
    """双工作空间状态（只读）：激活空间、两空间数据/执行方式/冲突、real 可用性。"""
    return spaces.status()


@app.post("/api/workspace/switch")
def workspace_switch(payload: dict):
    """切换激活工作空间：只改观察与执行上下文，不重置、不复制、不调用模型。

    两侧任一空间存在非终态任务时 409（REQ-0039.5），保留原模式与任务。
    """
    target = payload.get("target", "")
    try:
        return spaces.switch(target)
    except ValueError as e:
        raise HTTPException(422, str(e)) from e
    except WorkspaceConflict as e:
        return JSONResponse(status_code=409, content={
            "detail": str(e), "workspace": e.workspace_id,
            "conflictTask": {"taskId": e.task.get("task_id"),
                             "caseId": e.task.get("case_id"),
                             "status": e.task.get("status")}})


@app.post("/api/demo/execution-mode")
def demo_execution_mode(payload: dict, request: Request = None):
    """演示空间执行方式选择（REQ-0041）：仅 presentation；冲突 409。"""
    rt = _ws(request)
    if rt is spaces.business:
        raise HTTPException(
            403, "执行方式选择仅作用于演示学习空间（presentation）；"
                 "业务空间引擎由 backend/.env AGENT_MODE 决定（REQ-0041）")
    mode = payload.get("mode", "")
    if mode not in ("demo", "real", "mock"):
        raise HTTPException(400, "mode must be demo|real|mock")
    rt = spaces.presentation
    active = rt.active_tasks()
    if active:
        return JSONResponse(status_code=409, content={
            "detail": f"演示空间存在非终态任务（{active[0]['case_id']}），"
                      "请先取消或等待完成后再切换执行方式",
            "conflictTask": {"taskId": active[0]["task_id"],
                             "caseId": active[0]["case_id"],
                             "status": active[0]["status"]}})
    if mode == "real" and not spaces.status()["realConfigured"]:
        raise HTTPException(
            422, "real 模式未配置 LLM 凭据（backend/.env），不可选择；"
                 "不收集凭证、不修改 .env、不静默回退")
    if mode == "mock":
        # mock 仅用于自动化测试，不作为普通用户学习入口（REQ-0041.1）
        raise HTTPException(422, "mock 为自动化测试专用，演示学习请使用 demo 或 real")
    prev = rt.execution_mode
    rt.set_execution_mode(mode)
    return {"ok": True, "from": prev, "to": mode,
            "note": "执行方式由服务端确认并绑定后续任务；业务空间引擎不受影响"}


# ---------------------------------------------------------------- cases
@app.get("/api/cases")
def list_cases(request: Request):
    st = _ws_store(request)
    cases = []
    for c in st.list_cases():
        pending = st.query_one(
            "SELECT COUNT(*) AS n FROM inbox_items WHERE case_id=? AND status='pending'",
            (c["case_id"],),
        )["n"]
        last_task = st.query_one(
            "SELECT * FROM tasks WHERE case_id=? ORDER BY created_at DESC LIMIT 1",
            (c["case_id"],),
        )
        cases.append({
            "caseId": c["case_id"], "borrower": c["borrower"],
            "industry": c["industry"], "region": c["region"], "product": c["product"],
            "amount": c["amount"], "term": c["term"], "stage": c["stage"],
            "status": c["status"], "riskLevel": c["current_risk_level"],
            "version": c["current_version"],
            "summary": c["summary"], "owner": c["owner"],
            "pendingInboxCount": pending,
            "activeTask": ({
                "taskId": last_task["task_id"], "status": last_task["status"],
                "kind": last_task["kind"],
            } if last_task else None),
            "createdAt": c["created_at"], "updatedAt": c["updated_at"],
            "lastEventAt": c["last_event_at"],
        })
    return cases


@app.get("/api/cases/{case_id}")
def get_case(case_id: str, request: Request):
    c = _ws_store(request).get_case(case_id)
    if not c:
        raise HTTPException(404, "case not found")
    st = case_state(_ws_store(request), case_id)
    return st


@app.get("/api/cases/{case_id}/state")
def get_case_state(case_id: str, request: Request):
    st = case_state(_ws_store(request), case_id)
    if st is None:
        raise HTTPException(404, "case not found")
    return st


# ---------------------------------------------------------------- versions
@app.get("/api/cases/{case_id}/versions")
def list_versions(case_id: str, request: Request):
    st = _ws_store(request)
    if not st.get_case(case_id):
        raise HTTPException(404, "case not found")
    return [
        {"version": v["version"], "reason": v["reason"],
         "riskLevel": v["risk_level"], "createdAt": v["created_at"]}
        for v in st.list_versions(case_id)
    ]


@app.get("/api/cases/{case_id}/versions/{version}")
def get_version(case_id: str, version: int, request: Request):
    st = _ws_store(request)
    v = st.get_version(case_id, version)
    if not v:
        raise HTTPException(404, "version not found")
    factors = st.query(
        "SELECT * FROM risk_factors WHERE case_id=? AND version=?", (case_id, version))
    from state_store import StateStore as _S
    return {
        "version": v["version"], "reason": v["reason"], "riskLevel": v["risk_level"],
        "createdAt": v["created_at"], "state": v["state"],
        "factors": [_S.factor_out(f) for f in factors],
    }


@app.get("/api/cases/{case_id}/versions/{version}/delta")
def version_delta(case_id: str, version: int, request: Request):
    """R12/G14-VERSION-MISSING：缺失版本不得当空快照计算 Delta。

    - 目标版本不存在 → 404（版本不存在，不能伪装成"全部移除"）；
    - 基线版本（version-1）不存在（含不足两个版本）→ 422（无法比较）；
    - 真实存在的相邻版本仍正确返回 added/changed/removed。
    """
    st = _ws_store(request)
    if version < 2:
        raise HTTPException(400, "delta requires version >= 2")
    if not st.get_case(case_id):
        raise HTTPException(404, "case not found")
    if not st.get_version(case_id, version):
        raise HTTPException(
            404, f"version {version} not found（案件不存在该风险版本，无法计算 Delta）")
    if not st.get_version(case_id, version - 1):
        raise HTTPException(
            422, f"baseline version {version - 1} not found（基线版本不存在，无法比较）")
    return st.factor_delta(case_id, version - 1, version)


# ---------------------------------------------------------------- audit
@app.get("/api/audit/chain")
def audit_chain(case_id: Optional[str] = Query(None, alias="caseId"),
                request: Request = None):
    if not case_id:
        raise HTTPException(400, "caseId query param required (chain is per-case)")
    return _ws_store(request).verify_audit_chain(case_id)


@app.get("/api/cases/{case_id}/audit")
def case_audit(case_id: str, limit: int = 200, request: Request = None):
    st = _ws_store(request)
    rows = st.query(
        "SELECT event_id, event_type, run_id, task_id, version_id, payload, hash, created_at"
        " FROM audit_events WHERE case_id=? ORDER BY rowid DESC LIMIT ?",
        (case_id, limit),
    )
    import json as _json
    return [
        {"eventId": r["event_id"], "eventType": r["event_type"],
         "runId": r["run_id"], "taskId": r["task_id"], "versionId": r["version_id"],
         "payload": _json.loads(r["payload"]), "hash": r["hash"],
         "createdAt": r["created_at"]}
        for r in rows
    ]


# ---------------------------------------------------------------- inbox
@app.get("/api/cases/{case_id}/inbox")
def case_inbox(case_id: str, request: Request = None):
    rows = _ws_store(request).query(
        "SELECT * FROM inbox_items WHERE case_id=? ORDER BY created_at DESC", (case_id,))
    return [
        {"itemId": r["item_id"], "type": r["type"], "priority": r["priority"],
         "title": r["title"], "detail": r["detail"], "status": r["status"],
         "referenceId": r["reference_id"], "slaHours": r["sla_hours"],
         "verificationResult": r["verification_result"], "createdAt": r["created_at"]}
        for r in rows
    ]


# ---------------------------------------------------------------- policy
@app.get("/api/policy/rules")
def policy_rules(request: Request = None):
    st = _ws_store(request)
    pack = st.query_one("SELECT * FROM policy_packs WHERE active=1 ORDER BY pack_id DESC")
    if not pack:
        return {"packId": None, "version": "", "rules": []}
    import json as _json
    rules = _json.loads(pack["rules_json"])
    return {"packId": pack["pack_id"], "version": pack["version"], "rules": rules}


@app.get("/api/policy/packs")
def policy_packs(request: Request = None):
    import json as _json
    st = _ws_store(request)
    return [
        {"packId": p["pack_id"], "version": p["version"],
         "effectiveFrom": p["effective_from"], "note": p["note"],
         "operator": p["operator"], "active": bool(p["active"]),
         "createdAt": p["created_at"], "rules": _json.loads(p["rules_json"])}
        for p in st.query("SELECT * FROM policy_packs ORDER BY pack_id")
    ]


@app.get("/api/policy/packs/{pack_id}")
def policy_pack(pack_id: int, request: Request = None):
    import json as _json
    p = _ws_store(request).query_one(
        "SELECT * FROM policy_packs WHERE pack_id=?", (pack_id,))
    if not p:
        raise HTTPException(404, "pack not found")
    return {"packId": p["pack_id"], "version": p["version"],
            "effectiveFrom": p["effective_from"], "note": p["note"],
            "operator": p["operator"], "active": bool(p["active"]),
            "createdAt": p["created_at"], "rules": _json.loads(p["rules_json"])}


@app.get("/api/cases/{case_id}/policy/hits")
def policy_hits(case_id: str, request: Request = None):
    rows = _ws_store(request).query(
        "SELECT * FROM rule_hits WHERE case_id=? ORDER BY created_at DESC", (case_id,))
    return [
        {"hitId": r["hit_id"], "ruleId": r["rule_id"], "packId": r["pack_id"],
         "inputValue": r["input_value"], "threshold": r["threshold"],
         "result": r["result"], "detail": r["detail"], "createdAt": r["created_at"]}
        for r in rows
    ]


@app.post("/api/policy/packs")
def policy_pack_publish(payload: dict, request: Request = None):
    """发布新政策包（REQ-0034）：即时切换活跃包，旧包保留。

    演示空间发布会更新演示空间政策（REQ-0039.3：允许共享内置规则模板，
    但发布、豁免、采用记录不写回业务空间——两空间政策包各自独立）。
    """
    try:
        return publish_policy_pack(
            _ws_store(request), payload.get("version", ""), payload.get("rules"),
            effective_from=payload.get("effectiveFrom"),
            note=payload.get("note", ""),
            operator=payload.get("operator", "政策管理岗"))
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


# ---------------------------------------------------------------- reset
@app.post("/api/demo/reset")
def demo_reset(payload: dict, request: Request = None):
    """全量/单案重置（G07 / REQ-0039.6）：仅演示空间；business 上下文拒绝。

    带 caseId 只重置该案，不触碰他案与政策包；场景装载与执行动作分开。
    """
    rt = _ws(request)
    if rt is spaces.business:
        raise HTTPException(
            403, "演示重置仅作用于演示学习空间（presentation）；"
                 "业务空间不提供重置入口（REQ-0039.6）")
    store_inst = rt.store
    scenario = payload.get("scenario", "standard-demo")
    case_id = payload.get("caseId")
    if scenario not in ("standard-demo", "case-story"):
        raise HTTPException(400, "scenario must be standard-demo | case-story")
    # R13/B2（REQ-0039.5/6）：waiting 与 queued/running/paused 同为非终态，
    # 重置前一律拒绝（409），保护待恢复工作不被清除（单案与全量共用）
    _ph = ",".join("?" for _ in ACTIVE_TASK_STATUSES)
    if case_id:
        if not store_inst.get_case(case_id):
            raise HTTPException(404, "case not found")
        running = store_inst.query_one(
            f"SELECT task_id FROM tasks WHERE case_id=?"
            f" AND status IN ({_ph})", (case_id, *ACTIVE_TASK_STATUSES))
        if running:
            raise HTTPException(409, "该案存在未完结任务（含等待材料），请先取消或等待完成")
        try:
            result = seed_mod.reset_case(store_inst, case_id, scenario)
        except KeyError as exc:
            raise HTTPException(404, "case not found") from exc
        return {"ok": True, "workspace": rt.workspace_id, **result}
    # 全量重置前检查全局活动任务（G07/R39：与单案分支同等保护）
    active = store_inst.query_one(
        f"SELECT task_id, case_id FROM tasks WHERE status IN ({_ph})",
        ACTIVE_TASK_STATUSES)
    if active:
        raise HTTPException(
            409, f"案件 {active['case_id']} 存在活动任务，请先取消或等待完成后再全量重置")
    result = seed_mod.seed(store_inst, scenario)
    # REQ-0043：演示空间重置后恢复内置 Playbook 模板（不删业务程序资产——
    # 本重置只作用于演示库；内置模板每次 seed 后确保存在）
    from dashboard import ensure_builtin_playbooks
    ensure_builtin_playbooks(store_inst)
    return {"ok": True, "workspace": rt.workspace_id, **result}


@app.post("/api/demo/scenario")
def demo_scenario(payload: dict, request: Request = None):
    """场景切换（10.7 契约 / REQ-0039.6）：等价全量重置到目标场景（仅演示空间）。"""
    return demo_reset(payload, request)


# ---------------------------------------------------------------- tasks
@app.post("/api/tasks")
def create_task(payload: dict, request: Request = None):
    rt = _ws(request)
    store_inst = rt.store
    worker_inst = rt.worker
    case_id = payload.get("caseId")
    if not store_inst.get_case(case_id):
        raise HTTPException(404, "case not found")
    kind = payload.get("kind", "initial")
    if kind not in ("initial", "targeted", "incremental", "chat"):
        raise HTTPException(400, "kind must be initial|targeted|incremental|chat")
    query = payload.get("query", "")
    trigger = payload.get("trigger", "chat")
    result = worker_inst.enqueue(case_id, kind, query, trigger)
    return {"ok": True, "workspace": rt.workspace_id, **result}


@app.get("/api/tasks")
def list_tasks(case_id: Optional[str] = Query(None, alias="caseId"),
               request: Request = None):
    return _ws_worker(request).list_tasks(case_id)


@app.get("/api/tasks/{task_id}")
def get_task(task_id: str, request: Request = None):
    t = _ws_worker(request).get_task(task_id)
    if not t:
        raise HTTPException(404, "task not found")
    from worker import TaskWorker as _W
    return _W.task_out(t)


@app.get("/api/tasks/{task_id}/events")
def task_events_route(task_id: str, limit: int = 0, request: Request = None):
    """任务完整持久轨迹（G02/R3）：task_events 表全量回放，含恢复边界。
    limit>0 时只返回最近 N 条并明确标注（摘要保留、另有完整入口）；
    纯读侧，不重做工具、不覆盖当前快照。
    """
    st = _ws_store(request)
    worker_inst = _ws_worker(request)
    t = worker_inst.get_task(task_id)
    if not t:
        raise HTTPException(404, "task not found")
    rows = st.query(
        "SELECT * FROM task_events WHERE task_id=? ORDER BY seq", (task_id,))
    total = len(rows)
    shown = rows if limit <= 0 else rows[-limit:]
    interruption_rows = st.query(
        "SELECT created_at FROM audit_events WHERE task_id=?"
        " AND event_type='task.interrupted' ORDER BY created_at", (task_id,))
    interruptions = []
    for r in interruption_rows:
        interruptions.append(r["created_at"])
    events = []
    for r in shown:
        try:
            data = json.loads(r["data_json"])
        except Exception:
            data = {}
        # MONEY-FACT-r1：回放/完整分析按当前权威事实核验历史 text；
        # 原始模型载荷保留在 task_events 供审计，展示层只给已核验正文
        # （未通过句移除并附可读提示），不把旧错值当有效结论重放。
        if r["kind"] == "text" and isinstance(data, dict) and data.get("content"):
            try:
                import money_facts
                safe, info = money_facts.sanitize_business_text(
                    (st, t["case_id"]), data.get("content", ""))
                if info.get("removed"):
                    data["rawAmountVerification"] = money_facts.audit_payload(info)
                    data["amountVerification"] = money_facts.audit_payload(info)
                    data["content"] = safe
            except Exception as e:  # noqa: BLE001
                # MONEY-FACT-r1 失败关闭：核验不可用时不回放原文，
                # 原始载荷仍在 task_events 供审计追溯。
                data["content"] = ("（金额核验未完成，本次文本已阻断，"
                                   "原始载荷见任务审计）")
                data["amountVerification"] = {"status": "ERROR",
                                              "message": str(e)[:160]}
        events.append({"seq": r["seq"], "kind": r["kind"], "data": data,
                       "ts": r["created_at"]})
    is_full = len(events) == total
    return {
        "taskId": task_id, "caseId": t["case_id"], "cycleId": t["cycle_id"],
        "status": t["status"], "kind": t["kind"],
        "total": total, "returned": len(events), "isFull": is_full,
        "interruptions": interruptions,
        "note": ("完整持久轨迹" if is_full
                 else f"最近 {len(events)} 条（共 {total} 条）"),
        "events": events,
    }


def _task_control(task_id: str, action: str, request: Request = None):
    result = _ws_worker(request).control(task_id, action)
    if not result.get("ok"):
        raise HTTPException(409, result.get("error", "control failed"))
    return result


@app.post("/api/tasks/{task_id}/pause")
def task_pause(task_id: str, request: Request = None):
    return _task_control(task_id, "pause", request)


@app.post("/api/tasks/{task_id}/resume")
def task_resume(task_id: str, request: Request = None):
    return _task_control(task_id, "resume", request)


@app.post("/api/tasks/{task_id}/cancel")
def task_cancel(task_id: str, request: Request = None):
    return _task_control(task_id, "cancel", request)


# ---------------------------------------------------------------- 阶段C：政策/审批/合同/放款

def _ensure_case(case_id: str, request: Request = None):
    st = _ws_store(request)
    if not st.get_case(case_id):
        raise HTTPException(404, "case not found")
    return st


@app.post("/api/policy/replay")
def policy_replay(payload: dict, request: Request = None):
    """政策重放：以当前案件事实对照选定政策包模拟评估，不改写正式轨迹。"""
    st = _ensure_case(payload.get("caseId"), request)
    pack_id = payload.get("packId")
    if pack_id is None:
        raise HTTPException(400, "packId required")
    try:
        return replay_policy(st, payload.get("caseId"), int(pack_id))
    except KeyError as exc:
        raise HTTPException(404, "pack not found") from exc


@app.post("/api/cases/{case_id}/policy/check")
def policy_check(case_id: str, request: Request = None):
    """正式政策评估：写 rule_hits 与审计。"""
    st = _ensure_case(case_id, request)
    try:
        return evaluate_policy(st, case_id)
    except KeyError as exc:
        raise HTTPException(404, "policy pack not found") from exc


@app.get("/api/cases/{case_id}/rule-hits")
def case_rule_hits(case_id: str, request: Request = None):
    _ensure_case(case_id, request)
    return policy_hits(case_id, request)  # 复用既有查询（/api/cases/{id}/policy/hits）


@app.post("/api/cases/{case_id}/approval")
def approval_submit(case_id: str, payload: dict, request: Request = None):
    """人工审批：approve / reject / conditional_approve + 结构化条件。"""
    st = _ensure_case(case_id, request)
    try:
        return submit_approval(st, case_id, payload)
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.get("/api/cases/{case_id}/decisions")
def approval_list(case_id: str, request: Request = None):
    st = _ensure_case(case_id, request)
    return list_decisions(st, case_id)


@app.post("/api/cases/{case_id}/decision-correction")
def decision_correction(case_id: str, payload: dict, request: Request = None):
    """决策更正（REQ-0032）：追加 correctionOf 记录，原决定保留。"""
    st = _ensure_case(case_id, request)
    try:
        return correct_decision(st, case_id, payload.get("decisionId", ""),
                                payload)
    except KeyError as exc:
        raise HTTPException(404, "decision not found") from exc
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.post("/api/cases/{case_id}/stage")
def case_stage_set(case_id: str, payload: dict, request: Request = None):
    """阶段迁移（REQ-0032）：后端验证合法迁移，非法 422。"""
    st = _ensure_case(case_id, request)
    try:
        return set_case_stage(st, case_id, payload.get("stage", ""),
                              operator=payload.get("operator", "信贷管理岗"),
                              reason=payload.get("reason", ""))
    except ValueError as e:
        return JSONResponse(status_code=422, content={"detail": str(e)})


@app.post("/api/cases/{case_id}/policy-exception")
def policy_exception_create(case_id: str, payload: dict, request: Request = None):
    """案件政策例外（REQ-0034）：保留原命中，记录理由。"""
    st = _ensure_case(case_id, request)
    try:
        return create_policy_exception(
            st, case_id, payload.get("ruleId", ""),
            payload.get("reason", ""), payload.get("operator", "审批人"))
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.get("/api/cases/{case_id}/policy-exceptions")
def policy_exceptions_list(case_id: str, request: Request = None):
    st = _ensure_case(case_id, request)
    return list_policy_exceptions(st, case_id)


@app.get("/api/cases/{case_id}/approval-conditions")
def conditions_list(case_id: str, request: Request = None):
    st = _ensure_case(case_id, request)
    return list_conditions(st, case_id)


@app.post("/api/cases/{case_id}/approval-conditions/{condition_id}/waive")
def condition_waive(case_id: str, condition_id: str, payload: dict,
                    request: Request = None):
    st = _ensure_case(case_id, request)
    try:
        return waive_condition(st, case_id, condition_id,
                               payload.get("reason", ""),
                               payload.get("operator", "审批人"))
    except KeyError as exc:
        raise HTTPException(404, "condition not found") from exc
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.post("/api/cases/{case_id}/contracts/revisions")
def contract_create(case_id: str, payload: dict, request: Request = None):
    """新增合同修订：fields 必填，如 {"collateral_ratio": 0.58}。"""
    st = _ensure_case(case_id, request)
    fields = payload.get("fields")
    if not isinstance(fields, dict) or not fields:
        raise HTTPException(400, "fields must be non-empty object")
    return create_contract_revision(
        st, case_id, fields,
        payload.get("operator", "合同管理岗"), payload.get("reason", ""))


@app.get("/api/cases/{case_id}/contracts/latest")
def contract_latest(case_id: str, request: Request = None):
    st = _ensure_case(case_id, request)
    c = latest_contract(st, case_id)
    return c if c else {}


@app.post("/api/cases/{case_id}/consistency-check")
def consistency_endpoint(case_id: str, payload: dict | None = None,
                         request: Request = None):
    """审批条件 vs 合同要素比对。

    body 可选 persist（缺省 true，旧契约不变）：
    - persist=false：纯计算预览（读侧零业务写，R27/BROWSE-CHECK——
      页面加载/浏览不得自动落 contract_comparisons 与 contract.checked）；
    - persist=true：持久化比对与审计（显式检查动作留痕）。
    """
    st = _ensure_case(case_id, request)
    persist = True
    if isinstance(payload, dict):
        persist = bool(payload.get("persist", True))
    return consistency_check(st, case_id, persist=persist)


@app.get("/api/cases/{case_id}/disbursement/gate")
def gate_check(case_id: str, request: Request = None):
    """只查门禁，不执行放款。"""
    st = _ensure_case(case_id, request)
    ok, reasons = disbursement_gate(st, case_id)
    return {"passed": ok, "reasons": reasons}


@app.post("/api/cases/{case_id}/disbursement")
def disbursement(case_id: str, payload: dict, request: Request = None):
    """执行放款：门禁阻断时 422。幂等（idempotencyKey）。"""
    st = _ensure_case(case_id, request)
    try:
        return execute_disbursement(
            st, case_id,
            idempotency_key=payload.get("idempotencyKey"),
            operator=payload.get("operator", "放款操作岗"))
    except GateError as e:
        return JSONResponse(status_code=422, content={
            "detail": "放款门禁未通过", "reasons": e.reasons})


@app.get("/api/cases/{case_id}/disbursements")
def disbursement_list(case_id: str, request: Request = None):
    st = _ensure_case(case_id, request)
    return list_disbursements(st, case_id)


# ---------------------------------------------------------------- 阶段D：外部事件/收件箱/贷后

def _enqueue_incremental(rt, case_id: str, query: str):
    """事件驱动增量调查（同案件单并发由 worker 保证；按目标空间入队）。"""
    try:
        return rt.worker.enqueue(case_id, "incremental", query, trigger="event")
    except Exception:  # noqa: BLE001
        return None


@app.post("/api/cases/{case_id}/events/deliver")
def external_event_deliver(case_id: str, payload: dict, request: Request = None):
    """投递模拟外部事件并五类路由。"""
    rt = _ws(request)
    st = _ensure_case(case_id, request)
    try:
        return deliver_event(
            st, case_id,
            payload.get("type", ""),
            payload.get("detail", ""),
            source_system=payload.get("sourceSystem", "模拟事件源"),
            confidence=payload.get("confidence", "medium"),
            dedupe_key=payload.get("dedupeKey"),
            enqueue_incremental=lambda cid, q: _enqueue_incremental(rt, cid, q),
        )
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.get("/api/cases/{case_id}/external-events")
def external_events_list(case_id: str, request: Request = None):
    st = _ensure_case(case_id, request)
    return list_external_events(st, case_id)


@app.post("/api/cases/{case_id}/inbox/{item_id}/verify")
def inbox_verify(case_id: str, item_id: str, payload: dict,
                 request: Request = None):
    st = _ensure_case(case_id, request)
    try:
        return verify_inbox_item(st, case_id, item_id,
                                 payload.get("result", ""),
                                 payload.get("operator", "贷后管理岗"))
    except KeyError as exc:
        raise HTTPException(404, "inbox item not found") from exc
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.get("/api/cases/{case_id}/post-loan-actions")
def post_loan_actions_list(case_id: str, request: Request = None):
    st = _ensure_case(case_id, request)
    return list_post_loan_actions(st, case_id)


@app.post("/api/cases/{case_id}/post-loan-actions")
def post_loan_action_create(case_id: str, payload: dict, request: Request = None):
    st = _ensure_case(case_id, request)
    try:
        return create_post_loan_action(
            st, case_id,
            payload.get("type", "monitor"),
            payload.get("title", ""),
            owner=payload.get("owner", "贷后管理岗"),
            source=payload.get("source", "agent"),
            due_at=payload.get("dueAt"),
        )
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.post("/api/cases/{case_id}/post-loan-actions/{action_id}/assign")
def post_loan_action_assign(case_id: str, action_id: str, payload: dict,
                            request: Request = None):
    st = _ensure_case(case_id, request)
    try:
        return assign_post_loan_action(st, case_id, action_id,
                                       payload.get("assignee", ""))
    except KeyError as exc:
        raise HTTPException(404, "action not found") from exc
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.post("/api/cases/{case_id}/post-loan-actions/{action_id}/complete")
def post_loan_action_complete(case_id: str, action_id: str, payload: dict,
                              request: Request = None):
    st = _ensure_case(case_id, request)
    try:
        return complete_post_loan_action(st, case_id, action_id,
                                         payload.get("result", ""),
                                         payload.get("operator", "贷后管理岗"))
    except KeyError as exc:
        raise HTTPException(404, "action not found") from exc
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.get("/api/cases/{case_id}/post-loan-plans")
def post_loan_plans_list(case_id: str, request: Request = None):
    """贷后监测计划便利读取（REQ-0017）。"""
    st = _ensure_case(case_id, request)
    rows = st.query(
        "SELECT * FROM post_loan_plans WHERE case_id=? ORDER BY created_at",
        (case_id,))
    plans = []
    for r in rows:
        plans.append(
            {"planId": r["plan_item_id"], "subject": r["subject"],
             "requiredEvidence": r["required_evidence"], "owner": r["owner"],
             "deadline": r["deadline"],
             "completionCriteria": r["completion_criteria"],
             "status": r["status"], "createdAt": r["created_at"]}
        )
    return plans


# ---------------------------------------------------------------- 证据/报告/重查（REQ-0030/0031/0032）

@app.post("/api/cases/{case_id}/evidence/{evidence_id}/status")
def evidence_status(case_id: str, evidence_id: str, payload: dict,
                    request: Request = None):
    """证据生命周期：supersede/invalidate + 双维度验收。"""
    st = _ensure_case(case_id, request)
    try:
        return update_evidence_status(st, case_id, evidence_id, payload)
    except KeyError as exc:
        raise HTTPException(404, "evidence not found") from exc
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.get("/api/cases/{case_id}/reports")
def reports_list(case_id: str, request: Request = None):
    st = _ensure_case(case_id, request)
    return list_reports(st, case_id)


@app.post("/api/cases/{case_id}/reports")
def report_create(case_id: str, payload: dict, request: Request = None):
    """生成审查报告：basis=live|version，投影已有状态（记录 executionMode）。

    R13/B4（REQ-0039.7/0041.5）：身份在生成时持久写入 reports 表，
    列表/详情读回生成时值，不按读取时工作空间临时补值。
    """
    rt = _ws(request)
    st = _ensure_case(case_id, request)
    try:
        return generate_report(
            st, case_id, basis=payload.get("basis", "live"),
            based_on_version=payload.get("basedOnVersion"),
            operator=payload.get("operator", "信贷调查岗"),
            workspace=rt.workspace_id,
            execution_mode=rt.execution_mode)
    except KeyError as e:
        raise HTTPException(404, f"not found: {e}") from e
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.get("/api/cases/{case_id}/reports/{report_id}")
def report_detail(case_id: str, report_id: str, request: Request = None):
    st = _ensure_case(case_id, request)
    try:
        # R13/B4：workspace/executionMode 从生成时持久值读回（get_report 统一出口）
        return get_report(st, case_id, report_id)
    except KeyError as exc:
        raise HTTPException(404, "report not found") from exc


@app.post("/api/cases/{case_id}/risk-versions/{version}/recheck")
def version_recheck(case_id: str, version: int, payload: dict,
                    request: Request = None):
    """历史重查（REQ-0032）：以历史快照为基线，落新版本不改旧版本。"""
    rt = _ws(request)
    st = _ensure_case(case_id, request)
    try:
        return recheck_version(
            st, case_id, version,
            operator=payload.get("operator", "信贷调查岗"),
            reason=payload.get("reason", ""),
            enqueue=lambda cid, kind, q, trigger: rt.worker.enqueue(
                cid, kind, q, trigger))
    except KeyError as e:
        raise HTTPException(404, f"not found: {e}") from e
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.get("/api/cases/{case_id}/risk-versions/{version}/recheck-scope")
def version_recheck_scope(case_id: str, version: int, request: Request = None):
    """重查范围预览（G04/G05 R4）：弹窗展示基线/目标假设/范围说明。"""
    st = _ensure_case(case_id, request)
    try:
        return recheck_scope(st, case_id, version)
    except KeyError as e:
        raise HTTPException(404, f"not found: {e}") from e
    except ValueError as e:
        raise HTTPException(400, str(e)) from e


@app.get("/api/cases/{case_id}/audit-chain")
def case_audit_chain(case_id: str, request: Request = None):
    st = _ensure_case(case_id, request)
    rows = st.query(
        "SELECT * FROM audit_events WHERE case_id=? ORDER BY rowid", (case_id,))
    out = []
    for r in rows:
        item = {"eventId": r["event_id"], "eventType": r["event_type"],
                "runId": r["run_id"], "taskId": r["task_id"],
                "payload": json.loads(r["payload"] or "{}"),
                "prevHash": r["prev_hash"], "hash": r["hash"],
                "createdAt": r["created_at"]}
        out.append(item)
    return out


# ---------------------------------------------------------------- AG-UI SSE
@app.post("/agui/run")
async def agui_run(request: Request):
    """AG-UI 协议端点（G03 契约）：标准事件结构 + camelCase 标识 + 单终态。

    REQ-0039.2：SSE 订阅按 workspace 限定——X-Workspace 头路由到目标空间
    的 store/worker/事件主题；缺省 business。
    """
    from ag_ui.core import (
        RunAgentInput, RunStartedEvent, RunFinishedEvent, RunErrorEvent,
        TextMessageStartEvent, TextMessageContentEvent, TextMessageEndEvent,
        ToolCallStartEvent, ToolCallArgsEvent, ToolCallEndEvent,
        ToolCallResultEvent, StepStartedEvent, StepFinishedEvent,
        StateSnapshotEvent, CustomEvent, EventType,
    )
    rt = _ws(request)
    store_inst = rt.store
    worker_inst = rt.worker
    body = await request.json()
    try:
        inp = RunAgentInput.model_validate(body)
    except Exception as e:
        raise HTTPException(400, f"invalid RunAgentInput: {e}") from e

    run_id = getattr(inp, "run_id", None) or f"run-{int(time.time()*1000)}"
    thread_id = str(getattr(inp, "thread_id", "") or "")
    # 提取 caseId 与查询
    case_id = ""
    query = ""
    state = getattr(inp, "state", None) or {}
    if isinstance(state, dict):
        case_id = state.get("caseId", "")
    for m in (getattr(inp, "messages", None) or []):
        if getattr(m, "role", "") == "user":
            query = getattr(m, "content", "") or ""
            break
    if not case_id and thread_id.startswith("case-"):
        case_id = thread_id[5:]
    if not case_id:
        raise HTTPException(400, "caseId required in state or threadId")
    # G03/R22：threadId 与 state.caseId 一致性校验，身份不匹配拒绝执行
    if thread_id.startswith("case-") and thread_id[5:] != case_id:
        raise HTTPException(
            400, f"threadId({thread_id[5:]}) 与 state.caseId({case_id}) 不一致")

    msg_id = f"msg-{run_id[-8:]}"

    async def gen():
        def enc(evt):
            # AG-UI 标准 Schema 字段为 camelCase（threadId/runId/toolCallId）
            return f"data: {evt.model_dump_json(by_alias=True)}\n\n"

        yield enc(RunStartedEvent(
            type=EventType.RUN_STARTED, thread_id=thread_id, run_id=run_id))
        yield enc(StepStartedEvent(
            type=EventType.STEP_STARTED, step_name="investigation"))
        try:
            # 创建任务并入队（chat 问答不落版本）
            task_info = worker_inst.enqueue(case_id, "chat", query, trigger="chat")
            task_id = task_info["taskId"]
            queue = bus.subscribe(f"{rt.workspace_id}:run:{task_info['runId']}")
            yield enc(CustomEvent(type=EventType.CUSTOM, name="task_created",
                                  value={"taskId": task_id, "runId": task_info["runId"]}))
            # 等任务终态并转发事件
            deadline = time.time() + 300
            last_beat = time.time()
            started_msg = False
            tc_seq = 0
            pending_tc = None
            final_status = None
            while time.time() < deadline:
                try:
                    item = await asyncio.wait_for(queue.get(), timeout=1.0)
                    last_beat = time.time()
                except asyncio.TimeoutError:
                    if time.time() - last_beat > 10:
                        yield ": keep-alive\n\n"
                        last_beat = time.time()
                    t = worker_inst.get_task(task_id)
                    if t and t["status"] in ("completed", "failed", "cancelled"):
                        final_status = t["status"]
                        break
                    continue
                evt = item.get("event", {})
                kind = evt.get("kind", "")
                if kind == "text":
                    if not started_msg:
                        yield enc(TextMessageStartEvent(
                            type=EventType.TEXT_MESSAGE_START, message_id=msg_id,
                            role="assistant"))
                        started_msg = True
                    yield enc(TextMessageContentEvent(
                        type=EventType.TEXT_MESSAGE_CONTENT, message_id=msg_id,
                        delta=evt.get("content", "")))
                elif kind == "tool_call":
                    tc_seq += 1
                    tc_id = f"tc-{tc_seq}"
                    pending_tc = tc_id
                    yield enc(ToolCallStartEvent(
                        type=EventType.TOOL_CALL_START, tool_call_id=tc_id,
                        tool_call_name=evt.get("name", "tool")))
                    yield enc(ToolCallArgsEvent(
                        type=EventType.TOOL_CALL_ARGS, tool_call_id=tc_id,
                        delta=json.dumps(evt.get("args", {}), ensure_ascii=False)))
                    yield enc(ToolCallEndEvent(
                        type=EventType.TOOL_CALL_END, tool_call_id=tc_id))
                elif kind == "tool_result":
                    tc_id = pending_tc or f"tc-{tc_seq}"
                    yield enc(ToolCallResultEvent(
                        type=EventType.TOOL_CALL_RESULT,
                        message_id=f"toolmsg-{tc_id}", tool_call_id=tc_id,
                        content=json.dumps(
                            {"name": evt.get("name"), "status": evt.get("status")},
                            ensure_ascii=False), role="tool"))
                elif kind in ("anomaly", "hypothesis", "risk_matrix"):
                    yield enc(CustomEvent(
                        type=EventType.CUSTOM, name=kind,
                        value={k: v for k, v in evt.items()
                               if k not in ("kind", "ts")}))
                elif kind == "version_landed":
                    yield enc(CustomEvent(
                        type=EventType.CUSTOM, name="version_landed",
                        value={"version": evt.get("version"),
                               "riskLevel": evt.get("riskLevel"),
                               "reason": evt.get("reason")}))
                elif kind == "run_status" and evt.get("status") == "completed":
                    final_status = "completed"
                    break
            bus.unsubscribe(f"{rt.workspace_id}:run:{task_info['runId']}", queue)
            # 以任务表终态为准（防事件丢失）
            t = worker_inst.get_task(task_id)
            if t and t["status"] in ("completed", "failed", "cancelled"):
                final_status = t["status"]
            if started_msg:
                yield enc(TextMessageEndEvent(
                    type=EventType.TEXT_MESSAGE_END, message_id=msg_id))
                started_msg = False
            if final_status in ("failed", "cancelled"):
                # 取消/失败为失败终态：单次 RUN_ERROR，同一 run 不再发成功结束
                yield enc(RunErrorEvent(
                    type=EventType.RUN_ERROR,
                    message="任务已取消" if final_status == "cancelled" else "任务执行失败",
                    code="CANCELLED" if final_status == "cancelled" else "RUN_ERROR"))
                return
            if final_status != "completed":
                # deadline 到期仍未完成：失败终态，不误发成功结束
                yield enc(RunErrorEvent(
                    type=EventType.RUN_ERROR,
                    message="任务未在超时时间内完成",
                    code="TIMEOUT"))
                return
            # 成功终态：九段快照 + STEP_FINISHED + RUN_FINISHED
            st = case_state(store_inst, case_id)
            if st:
                yield enc(StateSnapshotEvent(
                    type=EventType.STATE_SNAPSHOT, snapshot=st["snapshot"]))
            yield enc(StepFinishedEvent(
                type=EventType.STEP_FINISHED, step_name="investigation"))
            yield enc(RunFinishedEvent(
                type=EventType.RUN_FINISHED, thread_id=thread_id, run_id=run_id))
        except Exception as e:  # noqa: BLE001
            yield enc(RunErrorEvent(
                type=EventType.RUN_ERROR, message=str(e)[:300],
                code="RUN_ERROR"))

    return StreamingResponse(gen(), media_type="text/event-stream",
                             headers={"Cache-Control": "no-cache",
                                      "X-Accel-Buffering": "no"})


# ---------------------------------------------------------------- 案件事件总线 SSE
@app.get("/api/cases/{case_id}/events")
async def case_events(case_id: str, request: Request):
    """案件级事件总线：task_status / run_progress / version_landed / inbox_updated，15s 心跳。

    REQ-0039.2：订阅主题按 workspace 限定，两空间同 caseId 互不串流。
    """
    rt = _ws(request)
    if not rt.store.get_case(case_id):
        raise HTTPException(404, "case not found")
    queue = bus.subscribe(f"{rt.workspace_id}:case:{case_id}")

    async def gen():
        yield ": connected\n\n"
        last_beat = time.time()
        try:
            while True:
                if await request.is_disconnected():
                    break
                try:
                    item = await asyncio.wait_for(queue.get(), timeout=1.0)
                    # REQ-0016/R24：命名事件（task_status/run_progress/version_landed/inbox_updated）
                    topic = str(item.get("topic") or "message")
                    yield (f"event: {topic}\n"
                           f"data: {json.dumps(item, ensure_ascii=False)}\n\n")
                    last_beat = time.time()
                except asyncio.TimeoutError:
                    if time.time() - last_beat > 15:
                        yield "event: heartbeat\ndata: {}\n\n"
                        last_beat = time.time()
        finally:
            bus.unsubscribe(f"{rt.workspace_id}:case:{case_id}", queue)

    return StreamingResponse(gen(), media_type="text/event-stream",
                             headers={"Cache-Control": "no-cache",
                                      "X-Accel-Buffering": "no"})


@app.get("/api/cases/{case_id}/events/stream")
async def case_events_stream(case_id: str, request: Request):
    """契约路径别名（10.3）：与 /api/cases/{id}/events 相同。"""
    return await case_events(case_id, request)


@app.get("/api/tasks/{task_id}/stream")
async def task_stream(task_id: str, request: Request):
    """任务级 SSE：转发该任务 run 的事件流（按 workspace 限定）。"""
    rt = _ws(request)
    t = rt.worker.get_task(task_id)
    if not t:
        raise HTTPException(404, "task not found")
    queue = bus.subscribe(f"{rt.workspace_id}:run:{t['run_id']}")

    async def gen():
        yield ": connected\n\n"
        last_beat = time.time()
        try:
            while True:
                if await request.is_disconnected():
                    break
                cur = rt.worker.get_task(task_id)
                try:
                    item = await asyncio.wait_for(queue.get(), timeout=1.0)
                    # 任务级 SSE 命名事件：run 事件桥统一 run_progress
                    yield (f"event: run_progress\n"
                           f"data: {json.dumps(item, ensure_ascii=False)}\n\n")
                    last_beat = time.time()
                except asyncio.TimeoutError:
                    if time.time() - last_beat > 15:
                        yield "event: heartbeat\ndata: {}\n\n"
                        last_beat = time.time()
                if cur and cur["status"] in ("completed", "failed", "cancelled"):
                    payload = {"topic": "task_status",
                               "event": {"status": cur["status"]}}
                    yield (f"event: task_status\n"
                           f"data: {json.dumps(payload, ensure_ascii=False)}\n\n")
                    break
        finally:
            bus.unsubscribe(f"{rt.workspace_id}:run:{t['run_id']}", queue)

    return StreamingResponse(gen(), media_type="text/event-stream",
                             headers={"Cache-Control": "no-cache",
                                      "X-Accel-Buffering": "no"})


# ---------------------------------------------------------------- 阶段E：驾驶舱 / 图谱 / 组合 / Playbook / 评测
@app.get("/api/dashboard")
def dashboard_view(request: Request = None):
    """驾驶舱六类异常表（实时聚合，按工作空间）。"""
    return dashboard(_ws_store(request))


@app.post("/api/dashboard/disposition")
def dashboard_disposition_post(payload: dict, request: Request = None):
    """驾驶舱处置登记（G16/R3：负责人/实际截止/状态/关闭理由，upsert+审计）。"""
    try:
        return dashboard_disposition(
            _ws_store(request),
            item_key=payload.get("itemKey", ""),
            category=payload.get("category", ""),
            status=payload.get("status", "in_progress"),
            owner=payload.get("owner", "信贷管理岗"),
            title=payload.get("title", ""),
            due_at=payload.get("dueAt") or None,
            close_reason=payload.get("closeReason", ""),
            case_id=payload.get("caseId", ""),
            operator=payload.get("operator", "信贷管理岗"),
        )
    except ValueError as e:
        raise HTTPException(422, str(e)) from e


@app.get("/api/graph")
def graph_view(request: Request = None):
    """关联图谱：实体 + 关系 + 簇。"""
    return graph(_ws_store(request))


@app.post("/api/graph/contagion-scan")
def contagion_scan_post(request: Request = None):
    """风险传播扫描（写审计）。"""
    return contagion_scan(_ws_store(request))


@app.get("/api/portfolio")
def portfolio_view(request: Request = None):
    """组合风险聚合（只读）。"""
    return portfolio(_ws_store(request))


@app.post("/api/portfolio/scan")
def portfolio_scan_post(request: Request = None):
    """组合风险扫描（写审计）。"""
    return portfolio_scan(_ws_store(request))


@app.get("/api/playbooks")
def playbooks_list(request: Request = None):
    return list_playbooks(_ws_store(request))


@app.post("/api/playbooks/distill")
def playbook_distill(payload: dict, request: Request = None):
    """从案件沉淀 Playbook。"""
    st = _ws_store(request)
    case_id = payload.get("case_id") or payload.get("caseId", "")
    if not st.get_case(case_id):
        raise HTTPException(404, "case not found")
    cycle_id = payload.get("cycle_id") or payload.get("cycleId")
    try:
        return distill_playbook(st, case_id, payload.get("name", ""),
                                cycle_id=cycle_id)
    except KeyError as exc:
        raise HTTPException(404, "cycle not found") from exc


@app.post("/api/playbooks/{playbook_id}/apply")
def playbook_apply(playbook_id: str, payload: dict, request: Request = None):
    """跨案 Playbook 采用/拒绝（G13/R3）：经验复用为参考线索，不冒充目标案事实。

    REQ-0043.4：来源 case/cycle 仅作引用，不能越工作空间隐式读取事实——
    playbook 与目标案同库（同工作空间）才可操作。
    """
    try:
        result = apply_playbook(
            _ws_store(request), playbook_id,
            target_case_id=payload.get("targetCaseId", ""),
            decision=payload.get("decision", ""),
            reason=payload.get("reason", ""),
            operator=payload.get("operator", "信贷调查岗"))
        # R32/PLAN-EXECUTION-STATUS：目标案沿用最近周期采用（无 playbook_apply
        # 承载周期）且该周期已落版 → 采用即挂接到已产出周期，一并闭合
        # （不产生新对象；周期事实按 land_version 防重不再重放）。
        if (result.get("decision") == "adopt"
                and result.get("planId")
                and not result.get("_cycleCreated")):
            from agent import close_playbook_apply_cycles_for_store
            close_playbook_apply_cycles_for_store(
                _ws_store(request), payload.get("targetCaseId", ""))
        return result
    except KeyError as e:
        raise HTTPException(404, str(e).strip("'")) from e
    except ValueError as e:
        raise HTTPException(422, str(e)) from e


@app.get("/api/playbook-applications")
def playbook_applications(case_id: Optional[str] = Query(None, alias="caseId"),
                          request: Request = None):
    """Playbook 采用/拒绝记录（含理由与计划关联）。"""
    return list_playbook_applications(_ws_store(request), case_id)


@app.post("/api/evaluation/run")
def evaluation_run(payload: Optional[dict] = None, request: Request = None):
    """演示评测：输出 JSON 报告（reports 表 basis=evaluation，不污染正式报告）。

    R13/B4：workspace/executionMode 生成时持久写入（不只在响应临时出现）。
    """
    ids = None
    if payload:
        ids = payload.get("caseIds") or payload.get("case_ids")
    rt = _ws(request)
    return run_evaluation(rt.store, ids,
                          workspace=rt.workspace_id,
                          execution_mode=rt.execution_mode)


@app.get("/api/evaluation/latest")
def evaluation_latest(request: Request = None):
    return latest_evaluation(_ws_store(request))


@app.on_event("startup")
def startup():
    from dashboard import ensure_builtin_playbooks
    # G02/R30：进程重启恢复——孤儿 running/paused 转 interrupted，排队任务重新入队
    for _rt in (spaces.business, spaces.presentation):
        _rt.worker.recover_interrupted()
        _rt.worker.start()
        # R13/B5（REQ-0039.4）：演示空间首次启动不自动装载种子——
        # 显示"尚未初始化"，由用户明确点击装载场景；已有演示数据不覆盖。
        # business 保持原行为（空库自动 seed，业务开箱可用）。
        if _rt is spaces.business and not _rt.store.get_meta("seedVersion"):
            seed_mod.seed(_rt.store, "standard-demo")
        # REQ-0043：内置 Playbook 模板随进程启动确保存在（幂等，不覆盖已有）
        ensure_builtin_playbooks(_rt.store)
