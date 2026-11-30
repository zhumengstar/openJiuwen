# -*- coding: utf-8 -*-
"""A2A v1 协议网关：把 Case Agent 以标准 A2A 服务暴露。

端点（默认，可用 ENV 调整）：
- AgentCard：GET /.well-known/agent-card.json
- JSON-RPC：POST /a2a（message/send 阻塞式、message/stream SSE、tasks/get、tasks/cancel）
- REST：POST /a2a/rest/message:send、POST /a2a/rest/message:stream、GET /a2a/rest/tasks/{id} 等
- 版本协商（R51/P2-3）：A2A-Version 按 Major.Minor 判定，patch 忽略；
  未声明支持的版本（如 1.1/2.0）在进入业务前返回 VERSION_NOT_SUPPORTED。
- 能力卡基址（R51/ENV）：A2A_PUBLIC_URL 显式配置优先；未配置时按实际
  请求 scheme/host 发布，不固定端口。

执行模型：A2A message → TaskWorker.enqueue（与 /api/tasks 完全同一条执行链，
demo/real 模式均适用）；执行期间以 tasks.current_step 变化推送 WORKING 状态；
完成后以最新落版快照（case_snapshots）作为 artifact 返回。

输入约定（对 A2A 调用方）：
- parts 文本：调查指令（query），可在文本中携带 "caseId:CS-XXXX-NNN"
- message.metadata：{"caseId": "...", "kind": "initial|targeted|incremental|chat"}
  （metadata 优先于文本；kind 缺省 initial；caseId 缺省取案件清单第一个案件）
"""
from __future__ import annotations

import asyncio
import contextvars
import json
import logging
import os
import re
from typing import Any, Dict, Optional

from packaging.version import InvalidVersion, Version
from starlette.responses import JSONResponse

from a2a.types import a2a_pb2
from a2a.server.agent_execution.agent_executor import AgentExecutor
from a2a.server.agent_execution.context import RequestContext
from a2a.server.agent_execution.simple_request_context_builder import (
    SimpleRequestContextBuilder,
)
from a2a.server.events.event_queue import EventQueue
from a2a.server.request_handlers.default_request_handler import (
    LegacyRequestHandler,
)
from a2a.server.request_handlers.response_helpers import build_error_response
from a2a.server.routes.agent_card_routes import create_agent_card_routes
from a2a.server.routes.fastapi_routes import add_a2a_routes_to_fastapi
from a2a.server.routes.jsonrpc_routes import create_jsonrpc_routes
from a2a.server.routes.rest_routes import create_rest_routes
from a2a.server.tasks.inmemory_task_store import InMemoryTaskStore
from a2a.server.tasks.task_updater import TaskUpdater
from a2a.utils.constants import (
    PROTOCOL_VERSION_0_3,
    PROTOCOL_VERSION_1_0,
    VERSION_HEADER,
    TransportProtocol,
)
from a2a.utils.error_handlers import build_rest_error_payload
from a2a.utils.errors import VersionNotSupportedError
from starlette.routing import Mount, Route

logger = logging.getLogger(__name__)

JSONRPC_PATH = os.environ.get("A2A_JSONRPC_PATH", "/a2a")
REST_PREFIX = os.environ.get("A2A_REST_PREFIX", "/a2a/rest")
_MAX_WAIT_SECONDS = float(os.environ.get("A2A_MAX_WAIT_SECONDS", "900"))
_POLL_INTERVAL = 0.5
_KINDS = ("initial", "targeted", "incremental", "chat")
_CASE_RE = re.compile(r"caseId[:=]\s*(CS-\d{4}-\d+)", re.IGNORECASE)

# ------------------------------------------------ A2A 版本协商与能力卡基址
# R51/P2-3：能力卡声明 1.0；A2A 规范按 Major.Minor 协商（patch 忽略）。
# SDK 1.2.2 的 validate_version 只比较 major，1.1 会进入业务查询；
# 项目在协议边界按 Major.Minor 自行拒绝未声明支持的版本（不改 site-packages）。
SUPPORTED_PROTOCOL_VERSIONS = (PROTOCOL_VERSION_1_0,)

# R51/ENV：能力卡基址。未显式配置 A2A_PUBLIC_URL 时按实际请求的
# scheme/host 发布，避免固定 8000 让外部调用方去猜端口。
_CARD_BASE: contextvars.ContextVar[str] = contextvars.ContextVar(
    "a2a_card_base", default="")


def _major_minor(version: str) -> Optional[str]:
    """把 A2A-Version 归一为 Major.Minor；patch 部分不参与协商。"""
    try:
        v = Version(str(version).strip())
    except InvalidVersion:
        return None
    release = list(v.release)
    major = release[0] if release else 0
    minor = release[1] if len(release) > 1 else 0
    return f"{major}.{minor}"


def _requested_version(request) -> str:
    raw = (request.headers.get(VERSION_HEADER)
           or request.headers.get(VERSION_HEADER.lower()))
    return str(raw) if raw else PROTOCOL_VERSION_0_3


def _version_supported(version: str) -> bool:
    return _major_minor(version) in SUPPORTED_PROTOCOL_VERSIONS


def _version_error_message(version: str) -> str:
    return (f"A2A version '{version}' is not supported by this handler. "
            f"Expected version '{SUPPORTED_PROTOCOL_VERSIONS[0]}'.")


def _version_guarded(endpoint, *, rpc: bool):
    """协议边界版本门（RPC 与 REST 共用同一支持集合）。"""
    async def guarded(request):
        actual = _requested_version(request)
        if _version_supported(actual):
            return await endpoint(request)
        err = VersionNotSupportedError(message=_version_error_message(actual))
        if rpc:
            request_id = None
            try:
                body = await request.json()
                if isinstance(body, dict) and isinstance(body.get("id"),
                                                          (str, int)):
                    request_id = body.get("id")
            except Exception:  # noqa: BLE001
                request_id = None
            return JSONResponse(build_error_response(request_id, err))
        return JSONResponse(build_rest_error_payload(err), status_code=400)
    return guarded


def _apply_version_guard(routes, *, rpc: bool):
    """重建 Route（Starlette 在构造时固化 app，不能只替换 endpoint）。"""
    guarded = []
    for route in routes:
        if isinstance(route, Route):
            guarded.append(Route(
                route.path, _version_guarded(route.endpoint, rpc=rpc),
                methods=sorted(route.methods or [])))
        else:
            guarded.append(route)
    return guarded


def _request_base_url(request) -> str:
    host = request.headers.get("host")
    if not host:
        return "http://127.0.0.1:8710"
    scheme = request.headers.get("x-forwarded-proto") or request.url.scheme
    return f"{scheme}://{host}"


def _rewrite_card_base(card: a2a_pb2.AgentCard, base_url: str) -> None:
    base = base_url.rstrip("/")
    card.provider.url = base
    for iface in card.supported_interfaces:
        suffix = (REST_PREFIX if iface.protocol_binding
                  == TransportProtocol.HTTP_JSON else JSONRPC_PATH)
        iface.url = f"{base}{suffix}"


async def _card_modifier(card: a2a_pb2.AgentCard) -> a2a_pb2.AgentCard:
    """按当前请求基址返回能力卡副本（ETag 随发布内容变化）。"""
    base = _CARD_BASE.get()
    if not base:
        return card
    out = a2a_pb2.AgentCard()
    out.CopyFrom(card)
    _rewrite_card_base(out, base)
    return out


def _serve_card_with_base(routes, fixed_base: Optional[str]):
    """能力卡出口按请求基址发布（显式 A2A_PUBLIC_URL 优先）。"""
    out = []
    for route in routes:
        if not isinstance(route, Route):
            out.append(route)
            continue
        endpoint = route.endpoint

        async def guarded(request, _endpoint=endpoint, _base=fixed_base):
            _CARD_BASE.set(_base or _request_base_url(request))
            return await _endpoint(request)

        out.append(Route(route.path, guarded,
                         methods=sorted(route.methods or [])))
    return out


def _value_to_str(value) -> Optional[str]:
    """google.protobuf.Value → 字符串（metadata 取值用）。"""
    try:
        kind = value.WhichOneof("kind")
    except AttributeError:
        return None
    if kind == "string_value":
        return value.string_value
    if kind == "number_value":
        return str(value.number_value)
    if kind == "bool_value":
        return str(value.bool_value).lower()
    return None


def _struct_get(struct, key: str) -> Optional[str]:
    if struct is None:
        return None
    try:
        if key not in struct.fields:
            return None
        return _value_to_str(struct.fields[key])
    except Exception:
        return None


def _extract_text(message) -> str:
    parts = []
    for p in (getattr(message, "parts", None) or []):
        text = getattr(p, "text", "")
        if text:
            parts.append(text)
    return "\n".join(parts).strip()


def build_agent_card(base_url: str, skills: list) -> a2a_pb2.AgentCard:
    """构造 A2A v1 AgentCard（proto）。

    skills: [(name, description)]，来自项目 skills 注册表，单一事实来源。
    """
    base_url = base_url.rstrip("/")
    card = a2a_pb2.AgentCard()
    card.name = "loanAgent Case Agent"
    card.description = (
        "持续信用案件智能体：持有信贷案件，随证据与事件持续调查，"
        "输出七因子风险评估版本。主 Agent 编排，5 个领域子代理经 task_tool 委派采集证据。"
    )
    card.version = "0.2.0"
    card.provider.url = base_url
    card.provider.organization = "loanAgent"
    card.capabilities.streaming = True
    card.capabilities.push_notifications = False
    card.default_input_modes.append("text/plain")
    card.default_input_modes.append("application/json")
    card.default_output_modes.append("text/plain")
    card.default_output_modes.append("application/json")
    iface_jsonrpc = card.supported_interfaces.add()
    iface_jsonrpc.url = f"{base_url}{JSONRPC_PATH}"
    iface_jsonrpc.protocol_binding = TransportProtocol.JSONRPC
    iface_jsonrpc.protocol_version = PROTOCOL_VERSION_1_0
    iface_rest = card.supported_interfaces.add()
    iface_rest.url = f"{base_url}{REST_PREFIX}"
    iface_rest.protocol_binding = TransportProtocol.HTTP_JSON
    iface_rest.protocol_version = PROTOCOL_VERSION_1_0
    for name, desc in skills:
        sk = card.skills.add()
        sk.id = name
        sk.name = name
        sk.description = (desc or "")[:500]
        sk.tags.append("credit-investigation")
        sk.input_modes.append("text/plain")
        sk.output_modes.append("application/json")
    return card


class CaseAgentExecutor(AgentExecutor):
    """A2A 执行器：message → worker.enqueue → 轮询进度 → 落版 artifact。"""

    def __init__(self, store, worker):
        self.store = store
        self.worker = worker
        self._a2a_to_internal: Dict[str, str] = {}

    def _resolve_request(self, message) -> Dict[str, str]:
        """解析 caseId/kind/query：metadata 优先，其次文本，最后默认值。"""
        text = _extract_text(message)
        case_id = _struct_get(getattr(message, "metadata", None), "caseId")
        kind = _struct_get(getattr(message, "metadata", None), "kind")
        if not case_id:
            m = _CASE_RE.search(text or "")
            if m:
                case_id = m.group(1)
        if not case_id:
            rows = self.store.list_cases()
            if not rows:
                raise ValueError("no case available: seed data missing")
            case_id = rows[0]["case_id"]
        if not self.store.get_case(case_id):
            raise ValueError(f"case not found: {case_id}")
        if kind not in _KINDS:
            kind = "initial"
        return {"caseId": case_id, "kind": kind, "query": text}

    def _result_payload(self, case_id: str, task: Dict[str, Any]) -> Dict[str, Any]:
        case = self.store.get_case(case_id) or {}
        snap = self.store.query_one(
            "SELECT * FROM case_snapshots WHERE case_id=? ORDER BY version DESC LIMIT 1",
            (case_id,))
        state = {}
        if snap and snap.get("state_json"):
            try:
                state = json.loads(snap["state_json"])
            except (TypeError, ValueError):
                state = {}
        summary = state.get("summary", "") or ""
        recommendation = case.get("agent_recommendation", "") or ""
        # MONEY-FACT-r1：A2A 冷读取不能复用未核验金额文本——按当前权威
        # 事实清洗后再作为协议业务正文返回（原始快照仍保留在库）。
        # R61/MF-16：校验/清洗异常必须失败关闭——不能回退原文当可信正文。
        try:
            import money_facts
            entity = (self.store, case_id)
            summary, s_info = money_facts.sanitize_business_text(entity, summary)
            recommendation, r_info = money_facts.sanitize_business_text(
                entity, recommendation)
        except Exception as e:  # noqa: BLE001
            logger.warning("[A2A] amount sanitize failed (fail-closed): %s", e)
            summary = ""
            recommendation = ("金额核验未完成，已阻断业务正文返回；"
                              "请按证据字段核对后再引用。")
            s_info = r_info = {"status": "ERROR", "removed": 1,
                               "issues": [{"status": "ERROR",
                                           "reason": str(e)[:160]}]}
        out = {
            "caseId": case_id,
            "taskId": task.get("task_id"),
            "cycleId": task.get("cycle_id"),
            "kind": task.get("kind"),
            "version": (snap or {}).get("version"),
            "riskLevel": (snap or {}).get("risk_level") or case.get("current_risk_level"),
            "reason": (snap or {}).get("reason"),
            "summary": summary,
            "recommendation": recommendation,
        }
        amount_removed = ((s_info or {}).get("removed")
                          or (r_info or {}).get("removed"))
        amount_error = ((s_info or {}).get("status") == "ERROR"
                        or (r_info or {}).get("status") == "ERROR")
        if amount_removed or amount_error:
            status = ("ERROR" if "ERROR" in ((s_info or {}).get("status"),
                                             (r_info or {}).get("status"))
                      else "MISMATCH")
            out["amountVerification"] = {
                "status": status,
                "partial": True,
                "removedSummary": (s_info or {}).get("removed", 0),
                "removedRecommendation": (r_info or {}).get("removed", 0),
            }
        return out

    async def execute(self, context: RequestContext, event_queue: EventQueue) -> None:
        updater = TaskUpdater(event_queue, context.task_id, context.context_id)
        try:
            req = self._resolve_request(context.message)
        except ValueError as e:
            await updater.failed(message=updater.new_agent_message(
                parts=[a2a_pb2.Part(text=f"请求参数无效：{e}")]))
            return
        # a2a-sdk 1.2.2：TaskUpdater 的状态方法均为 async 协程，必须 await
        await updater.start_work()
        info = self.worker.enqueue(
            req["caseId"], req["kind"], req["query"], trigger="a2a")
        self._a2a_to_internal[context.task_id] = info["taskId"]
        logger.info("[A2A] task accepted: a2a=%s internal=%s case=%s kind=%s",
                    context.task_id, info["taskId"], req["caseId"], req["kind"])

        last_step: Optional[str] = None
        waited = 0.0
        while True:
            task = self.worker.get_task(info["taskId"])
            if task is None:
                await asyncio.sleep(_POLL_INTERVAL)
                waited += _POLL_INTERVAL
            else:
                status = task["status"]
                if status == "completed":
                    payload = self._result_payload(req["caseId"], task)
                    await updater.add_artifact(
                        parts=[a2a_pb2.Part(text=json.dumps(
                            payload, ensure_ascii=False, indent=2))],
                        name="risk-version",
                        metadata={"caseId": req["caseId"],
                                  "version": str(payload.get("version") or "")})
                    await updater.complete(message=updater.new_agent_message(
                        parts=[a2a_pb2.Part(text=payload.get("summary") or "调查完成。")]))
                    return
                if status in ("failed", "interrupted"):
                    await updater.failed(message=updater.new_agent_message(parts=[
                        a2a_pb2.Part(text=f"调查任务{status}：{task.get('current_step') or ''}")]))
                    return
                if status == "cancelled":
                    await updater.cancel(message=updater.new_agent_message(
                        parts=[a2a_pb2.Part(text="调查任务已取消。")]))
                    return
                if task.get("current_step") and task["current_step"] != last_step:
                    last_step = task["current_step"]
                    await updater.update_status(
                        a2a_pb2.TaskState.TASK_STATE_WORKING,
                        message=updater.new_agent_message(
                            parts=[a2a_pb2.Part(text=last_step)]))
                await asyncio.sleep(_POLL_INTERVAL)
                waited += _POLL_INTERVAL
            if waited >= _MAX_WAIT_SECONDS:
                await updater.failed(message=updater.new_agent_message(parts=[
                    a2a_pb2.Part(text=f"调查任务超时（>{_MAX_WAIT_SECONDS:.0f}s），"
                                      f"内部任务 {info['taskId']} 继续在后台执行。")]))
                return

    async def cancel(self, context: RequestContext, event_queue: EventQueue) -> None:
        internal = self._a2a_to_internal.get(context.task_id)
        if internal:
            self.worker.control(internal, "cancel")
        updater = TaskUpdater(event_queue, context.task_id, context.context_id)
        await updater.cancel(message=updater.new_agent_message(
            parts=[a2a_pb2.Part(text="A2A 客户端请求取消，已下发取消指令。")]))


def mount_a2a(app, store, worker, base_url: Optional[str] = None) -> a2a_pb2.AgentCard:
    """把 A2A 路由挂到 FastAPI 应用（app.py 启动时调用一次）。"""
    import skills as skill_mod

    # R51/ENV：显式 A2A_PUBLIC_URL/入参优先；否则能力卡按实际请求基址发布
    fixed_base = base_url or os.environ.get("A2A_PUBLIC_URL")
    default_base = fixed_base or "http://127.0.0.1:8710"
    skill_list = [(name, spec.get("description", ""))
                  for name, spec in skill_mod.SKILL_REGISTRY.items()]
    card = build_agent_card(default_base, skill_list)
    executor = CaseAgentExecutor(store, worker)
    handler = LegacyRequestHandler(
        agent_executor=executor,
        task_store=InMemoryTaskStore(),
        agent_card=card,
        request_context_builder=SimpleRequestContextBuilder(),
    )
    # create_rest_routes 会附加 Mount('/{tenant}') 多租户路由：Starlette 的
    # Mount 前缀匹配即 FULL，'/{tenant}' 会吞掉其后注册的全部业务路由
    # （/api/* 全部 404）。本项目单租户部署，过滤掉该 Mount。
    rest_routes = [r for r in create_rest_routes(handler, path_prefix=REST_PREFIX)
                   if not isinstance(r, Mount)]
    # R51/P2-3：RPC/REST 共享 Major.Minor 协商边界（1.0 合法、patch 忽略、
    # 1.1/2.0 在进入业务前拒绝）。R52/P2：必须接收重建后的 Route 列表，
    # 否则实际挂载的仍是 SDK 原路由（只比 major）。
    rest_routes = _apply_version_guard(rest_routes, rpc=False)
    jsonrpc_routes = _apply_version_guard(
        create_jsonrpc_routes(handler, rpc_url=JSONRPC_PATH), rpc=True)
    # R51/ENV：能力卡按请求基址（或 A2A_PUBLIC_URL）发布
    card_routes = _serve_card_with_base(
        create_agent_card_routes(card, card_modifier=_card_modifier),
        fixed_base)
    add_a2a_routes_to_fastapi(
        app,
        agent_card_routes=card_routes,
        jsonrpc_routes=jsonrpc_routes,
        rest_routes=rest_routes,
    )
    return card
