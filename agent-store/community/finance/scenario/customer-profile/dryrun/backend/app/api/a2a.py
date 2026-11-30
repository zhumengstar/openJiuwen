"""A2A 协议出口（Agent2Agent Protocol 1.0，JSON-RPC 绑定）。

- `GET /.well-known/agent-card.json`：Agent Card（1.0 形态：supportedInterfaces/
  capabilities/skills/securitySchemes）。
- `POST /a2a`：JSON-RPC 2.0 方法 `SendMessage` / `SendStreamingMessage` /
  `GetTask` / `CancelTask`（A2A 1.0 SCREAMING_SNAKE_CASE 枚举：
  ROLE_USER/ROLE_AGENT、TASK_STATE_*）。

治理约束（AGENTS.md：缺 Principal 默认拒绝；不因换出口扩权）：
- 与既有 API 同一 Bearer 门卫；未认证 401，不进 JSON-RPC 层。
- 客户主体必须经 `message.metadata.customer_id` 显式声明（缺省 -32602 拒绝）。
- GetTask/CancelTask/SendStreamingMessage 与
  同步 Send 同权——任务元数据（owner/customer_id）与响应 payload 分离，
  热缓存与 AIRun 冷路径统一走 `_require_task_access`（归属 + 当前
  book/purpose 重验；转出 book 或撤权后旧任务不可继续披露）。
- 响应按官方 v1.0.0 逐方法合同——
  SendMessage result 为 `{task}` oneof 包装；GetTask/CancelTask 直接返回
  Task 本身（`rpc ... returns (Task)`）；GetTask 支持 historyLength
  （0=不返回历史，n=最近 n 条）；流帧为 task/statusUpdate/artifactUpdate
  oneof；A2A-Version 头按 Major.Minor 合同协商（本服务固定实现 1.0，
  可选 patch 段不参与判定）：缺失/空白/畸形/非 1.0 一律 HTTP 400 +
  VersionNotSupported(-32009)，先于任何 handler/模型/工具调用。
- 持续授权——
  同步答案组装前与流式每个增量发出前丢弃 ORM 快照、按新鲜权威状态重验
  授权；撤权后未披露的结果阻断为 failed 终态，已发送数据不虚报撤回。
- 复用 `_require_run_access`/`build_run_context`/`_finish_ai_run`/审计：
  与 `/api/agent/runs` 同一执行链、场景上下文与 AIRun 持久化（含
  result_text 最小结果文本，冷路径不伪造空 artifact）。
- Task 真源：进程内 registry + meta（运行中）+ AIRun 表（历史兜底）。
"""

from __future__ import annotations

import asyncio
import json
from datetime import UTC, datetime
from typing import Any

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse, StreamingResponse
from sqlalchemy import select
from sqlalchemy.orm import Session

from app.api.agent import _finish_ai_run, _require_run_access, _stream_tasks
from app.api.deps import get_db, get_principal
from app.config import APP_VERSION, get_settings
from app.core.ids import new_id
from app.db import models as m
from app.security.principal import PrincipalContext
from app.services.agent_runtime import build_runtime
from app.services.audit import audit
from app.services.skills import discover_skills

router = APIRouter()

JSONRPC_PARSE_ERROR = -32700
JSONRPC_INVALID_REQUEST = -32600
JSONRPC_METHOD_NOT_FOUND = -32601
JSONRPC_INVALID_PARAMS = -32602
JSONRPC_INTERNAL_ERROR = -32603
A2A_TASK_NOT_FOUND = -32001
A2A_TASK_NOT_CANCELABLE = -32002

TASK_STATE_SUBMITTED = "TASK_STATE_SUBMITTED"
TASK_STATE_WORKING = "TASK_STATE_WORKING"
TASK_STATE_COMPLETED = "TASK_STATE_COMPLETED"
TASK_STATE_FAILED = "TASK_STATE_FAILED"
TASK_STATE_CANCELED = "TASK_STATE_CANCELED"

# 运行中 Task registry（task_id → Task dict）；终态后仍保留供 GetTask 查询，
# 进程重启后由 AIRun 表兜底重建。
_a2a_tasks: dict[str, dict] = {}
# 任务元数据（owner/customer_id）与协议响应 payload 分离——授权
# 判定不依赖响应体，内部字段不进入对外 Task 对象。
_a2a_task_meta: dict[str, dict] = {}


def _now_iso() -> str:
    return datetime.now(UTC).isoformat()


def _jsonrpc_result(request_id: Any, result: dict) -> JSONResponse:
    return JSONResponse(
        {"jsonrpc": "2.0", "id": request_id, "result": result},
        headers={"A2A-Version": "1.0"},
    )


def _jsonrpc_error(
    request_id: Any, code: int, message: str, data: dict | None = None, *, status_code: int = 200
) -> JSONResponse:
    error: dict = {"code": code, "message": message}
    if data is not None:
        error["data"] = data
    return JSONResponse(
        {"jsonrpc": "2.0", "id": request_id, "error": error},
        headers={"A2A-Version": "1.0"},
        status_code=status_code,
    )


def _text_from_parts(parts: list) -> str:
    texts = []
    for part in parts or []:
        if isinstance(part, dict):
            text = part.get("text")
            if isinstance(text, str):
                texts.append(text)
    return "\n".join(texts).strip()


def _task_dict(
    task_id: str,
    context_id: str,
    state: str,
    *,
    message: str | None = None,
    artifacts: list[dict] | None = None,
    history: list[dict] | None = None,
) -> dict:
    status: dict = {"state": state, "timestamp": _now_iso()}
    if message:
        status["message"] = {
            "role": "ROLE_AGENT",
            "parts": [{"kind": "text", "text": message}],
            "messageId": new_id("a2amsg"),
            "kind": "message",
        }
    task: dict = {
        "id": task_id,
        "contextId": context_id,
        "status": status,
        "kind": "task",
    }
    if artifacts is not None:
        task["artifacts"] = artifacts
    if history is not None:
        task["history"] = history
    return task


def _agent_card() -> dict:
    """Agent Card 1.0（联动：skills 从 Agent Skills 目录映射）。"""
    base = get_settings().public_base_url.rstrip("/")
    skills = []
    for s in discover_skills():
        if not s.enabled:
            continue
        skills.append(
            {
                "id": s.name,
                "name": s.name,
                "description": s.description,
                "tags": ["customer-profile", "banking"],
            }
        )
    return {
        "name": "客户画像智能体",
        "description": "基于受控 Evidence/Claim/State 与授权门卫回答客户相关问题；只读工具不绕过服务端权限。",
        "supportedInterfaces": [{"url": f"{base}/a2a", "protocolBinding": "JSONRPC", "protocolVersion": "1.0"}],
        "version": APP_VERSION,
        "capabilities": {"streaming": True, "pushNotifications": False},
        "defaultInputModes": ["text/plain", "application/json"],
        "defaultOutputModes": ["text/plain", "application/json"],
        "skills": skills,
        "securitySchemes": {"bearerAuth": {"httpAuthSecurityScheme": {"scheme": "Bearer", "bearerFormat": "JWT"}}},
    }


def _task_from_ai_run(run: m.AIRun) -> dict:
    if run.status == "finished":
        state = TASK_STATE_COMPLETED
    elif run.status == "cancelled":
        state = TASK_STATE_CANCELED
    else:
        state = TASK_STATE_FAILED
    artifacts = None
    message: str | None = None
    if run.status == "finished":
        # 冷路径回读 AIRun.result_text 的真实答案
        # （artifactId 确定性派生，不每次伪造新 ID）；无结果文本时给明确的
        # 结果不可用语义，不生成伪空 artifact 冒充可恢复。
        result_text = str(run.result_text or "")
        if result_text:
            artifacts = [
                {
                    "artifactId": f"{run.run_id}-answer",
                    "name": "answer",
                    "parts": [{"kind": "text", "text": result_text}],
                }
            ]
        else:
            message = "result not retained"
    elif run.error_summary:
        message = run.error_summary
    task = _task_dict(run.run_id, f"a2a-{run.actor}", state, message=message, artifacts=artifacts)
    return task


def _register_task(run_id: str, *, owner: str, customer_id: str, task: dict) -> None:
    """登记任务与元数据；响应 payload 与授权元数据同步维护。"""
    _a2a_tasks[run_id] = task
    _a2a_task_meta[run_id] = {"owner": owner, "customer_id": customer_id}


class _TaskDenied(Exception):
    """A2A 任务访问被拒（统一按 not found 呈现，不泄露任务存在性）。"""


def _require_task_access(session: Session, principal: PrincipalContext, task_id: str) -> str:
    """A2A 任务读/取消统一授权服务。

    热缓存（_a2a_task_meta）与 AIRun 冷路径同权：
    1. 任务归属者本人，或 lead（owner 在 owner_scope 内）/admin；
    2. 按任务 customer_id 重跑 `_require_run_access`——当前 book/purpose/
       Consent 实时裁决，转出 book 或撤权后旧任务不可继续披露
       （P-A2A-FOREIGN-GET / OWNER-SCOPE-CHANGED / FOREIGN-CANCEL）。
    归属登记缺失时默认拒绝（与 cancel_stream 的 run_owner_unregistered 同则）。
    """
    meta = _a2a_task_meta.get(task_id)
    if meta is not None:
        owner = str(meta.get("owner") or "")
        customer_id = str(meta.get("customer_id") or "")
    else:
        run = session.execute(select(m.AIRun).where(m.AIRun.run_id == task_id)).scalar_one_or_none()
        if run is None:
            raise _TaskDenied()
        owner = str(run.actor or "")
        customer_id = str(run.customer_id or "")
    roles = set(principal.roles)
    if owner != principal.actor_id and not ("admin" in roles or ("lead" in roles and owner in principal.owner_scope)):
        raise _TaskDenied()
    if not customer_id:
        raise _TaskDenied()
    try:
        _require_run_access(session, principal, customer_id)
    except Exception as exc:
        raise _TaskDenied() from exc
    return customer_id


@router.get("/.well-known/agent-card.json")
def agent_card() -> dict:
    return _agent_card()


@router.post("/a2a")
async def a2a_endpoint(
    request: Request,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
):
    """A2A 1.0 JSON-RPC 统一入口。"""
    try:
        body = await request.json()
    except Exception:
        return _jsonrpc_error(None, JSONRPC_PARSE_ERROR, "parse error")
    if not isinstance(body, dict):
        return _jsonrpc_error(None, JSONRPC_INVALID_REQUEST, "invalid request")
    request_id = body.get("id")

    # A2A-Version 是必填 transport 头，
    # 按 Major.Minor 合同协商（本服务固定实现 1.0，可选 patch 段 `1.0.0`
    # 不参与判定）。缺失/空白/畸形/非 1.0（含旧版 0.3、未来 2.0、1.1）
    # 统一 HTTP 400 + A2A VersionNotSupported(-32009)，判定先于任何业务
    # handler/模型/工具调用，不静默按 1.0 执行。
    client_version = str(request.headers.get("A2A-Version") or "").strip()
    version_parts = client_version.split(".")
    version_ok = (
        len(version_parts) in (2, 3)
        and version_parts[0] == "1"
        and version_parts[1] == "0"
        and (len(version_parts) == 2 or version_parts[2].isdigit())
    )
    if not version_ok:
        audit(
            session,
            at=datetime.now(UTC),
            actor=principal.actor_id,
            action="a2a.version_rejected",
            target=client_version or "<missing>",
            reason="unsupported_a2a_version",
        )
        session.commit()
        return _jsonrpc_error(
            request_id,
            -32009,  # A2A VersionNotSupported
            f"unsupported A2A-Version: {client_version or '<missing>'} (server implements 1.0)",
            {"type": "VersionNotSupportedError"},
            status_code=400,
        )

    if body.get("jsonrpc") != "2.0" or "method" not in body:
        return _jsonrpc_error(request_id, JSONRPC_INVALID_REQUEST, "invalid request")
    method = str(body.get("method") or "")
    raw_params = body.get("params")
    params = raw_params if isinstance(raw_params, dict) else {}

    handlers = {
        "SendMessage": _handle_send_message,
        "SendStreamingMessage": _handle_send_streaming_message,
        "GetTask": _handle_get_task,
        "CancelTask": _handle_cancel_task,
    }
    handler = handlers.get(method)
    if handler is None:
        audit(
            session,
            at=datetime.now(UTC),
            actor=principal.actor_id,
            action="a2a.method_not_found",
            target=method,
            reason="jsonrpc_method_not_found",
        )
        session.commit()
        return _jsonrpc_error(request_id, JSONRPC_METHOD_NOT_FOUND, f"method not found: {method}")
    return await handler(session, principal, request_id, params)


def _extract_message_params(params: dict) -> tuple[str, str]:
    """从 A2A params 提取 (text, customer_id)；缺失/非法时抛 ValueError（→ -32602）。

    按 A2A v1 Message 合同校验——
    messageId 必填非空、role 必须是 proto Role 枚举 JSON 名
    （ROLE_USER/ROLE_AGENT）、parts 非空且至少一个非空 text。校验在任何
    业务/模型副作用之前完成；错误文本只指出协议字段，不泄露内部细节。
    """
    message = params.get("message")
    if not isinstance(message, dict):
        raise ValueError("params.message is required")
    message_id = message.get("messageId")
    if not isinstance(message_id, str) or not message_id.strip():
        raise ValueError("params.message.messageId is required")
    role = message.get("role")
    if not isinstance(role, str) or role not in {"ROLE_USER", "ROLE_AGENT"}:
        raise ValueError("params.message.role must be ROLE_USER or ROLE_AGENT")
    parts = message.get("parts")
    if not isinstance(parts, list) or not parts:
        raise ValueError("params.message.parts is required")
    text = _text_from_parts(parts)
    if not text:
        raise ValueError("message text is empty")
    raw_meta = message.get("metadata")
    metadata = raw_meta if isinstance(raw_meta, dict) else {}
    raw_params_meta = params.get("metadata")
    params_metadata = raw_params_meta if isinstance(raw_params_meta, dict) else {}
    customer_id = str(metadata.get("customer_id") or params_metadata.get("customer_id") or "")
    if not customer_id:
        raise ValueError("message.metadata.customer_id is required")
    return text, customer_id


async def _handle_send_message(
    session: Session, principal: PrincipalContext, request_id: Any, params: dict
) -> JSONResponse:
    try:
        text, customer_id = _extract_message_params(params)
    except ValueError as exc:
        return _jsonrpc_error(request_id, JSONRPC_INVALID_PARAMS, str(exc))
    now = datetime.now(UTC)
    run_id = new_id("run")
    context_id = f"a2a-{principal.actor_id}"
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="a2a.send",
        target=run_id,
        reason="a2a_send_message",
        context={"customer_id": customer_id},
    )

    from app.api.agent import build_run_context, build_tools

    runtime = build_runtime()
    tools = build_tools(session, principal, customer_id)
    try:
        _require_run_access(session, principal, customer_id)
    except Exception:
        # 授权拒绝：不暴露内部细节，A2A 侧以 failed Task 呈现（缺上下文默认拒绝）
        task = _task_dict(run_id, context_id, TASK_STATE_FAILED, message="access denied")
        _register_task(run_id, owner=principal.actor_id, customer_id=customer_id, task=task)
        _finish_ai_run(
            session,
            run_id=run_id,
            principal=principal,
            customer_id=customer_id,
            runtime_mode=runtime.mode,
            tools=tools,
            started_at=now,
            status="failed",
            error_summary="a2a_access_denied",
            adapter_mode="shadow",
            tool_trace=[],
            result_text="",
        )
        session.commit()
        return _jsonrpc_result(request_id, {"task": task})

    # 与 AG-UI 出口共用场景上下文
    # （purpose/active Skills/记忆召回与当前权威 State 重验）。
    from app.services.memory_adapter import MemoryAdapter

    adapter = MemoryAdapter()
    try:
        context, _ = build_run_context(
            session, principal, customer_id=customer_id, query=text, tools=tools, adapter=adapter
        )
    except Exception as exc:  # noqa: BLE001 - 上下文构建失败也必须持久 failed 终态
        error_summary = f"agent_error:a2a_context:{type(exc).__name__}"[:240]
        task = _task_dict(run_id, context_id, TASK_STATE_FAILED, message=error_summary)
        _register_task(run_id, owner=principal.actor_id, customer_id=customer_id, task=task)
        _finish_ai_run(
            session,
            run_id=run_id,
            principal=principal,
            customer_id=customer_id,
            runtime_mode=runtime.mode,
            tools=tools,
            started_at=now,
            status="failed",
            error_summary=error_summary,
            adapter_mode=adapter.mode,
            tool_trace=[],
            result_text="",
        )
        session.commit()
        return _jsonrpc_result(request_id, {"task": task})

    # OpenJiuwenRuntime.run 内部 asyncio.run：async 端点事件循环内直接同步调用
    # 必然 RuntimeError；线程池桥接（memory_adapter 同模式）。
    # 意外异常同样形成持久 failed 终态，
    # 不留无记录 500。
    # audit INSERT 经 autoflush 已进入当前写事务，
    # SQLite WAL 单写者会让外部撤权/归属变更请求阻塞到本请求结束——持续
    # 授权重验因此读不到运行期间的真实变更（live 并发撤权场景失效）。
    # 进入 runtime 前提交 pending 写并释放写锁；审计行提前落库，语义不变。
    session.commit()
    # run_id 进入运行时上下文——整次时限与取消登记据此识别同一 run。
    context["run_id"] = run_id
    try:
        result = await asyncio.to_thread(runtime.run, query=text, tools=tools, context=context)
    except Exception as exc:  # noqa: BLE001
        error_summary = f"agent_error:a2a_send:{type(exc).__name__}"[:240]
        task = _task_dict(run_id, context_id, TASK_STATE_FAILED, message=error_summary)
        _register_task(run_id, owner=principal.actor_id, customer_id=customer_id, task=task)
        _finish_ai_run(
            session,
            run_id=run_id,
            principal=principal,
            customer_id=customer_id,
            runtime_mode=runtime.mode,
            tools=tools,
            started_at=now,
            status="failed",
            error_summary=error_summary,
            adapter_mode=adapter.mode,
            tool_trace=[],
            result_text="",
        )
        session.commit()
        return _jsonrpc_result(request_id, {"task": task})
    # 持续授权——开始授权
    # 不等于结束授权。runtime 运行期间客户可能已转出 book/被撤权；丢弃 ORM
    # identity map 快照，答案组装前按新鲜权威状态重验。已生成未披露的结果
    # 直接阻断；已发送第三方的数据不能声称可撤回，不虚报撤回能力。
    # 先 commit 结束本请求早先 SELECT/audit 建立的读事务
    # （WAL 快照隔离会跨 runtime 存续），否则 expire_all 后的重验仍读
    # 旧快照，外部进程/其他请求已提交的归属变更被绕过。
    session.commit()
    session.expire_all()
    try:
        _require_run_access(session, principal, customer_id)
    except Exception:
        task = _task_dict(run_id, context_id, TASK_STATE_FAILED, message="access denied")
        _register_task(run_id, owner=principal.actor_id, customer_id=customer_id, task=task)
        _finish_ai_run(
            session,
            run_id=run_id,
            principal=principal,
            customer_id=customer_id,
            runtime_mode=runtime.mode,
            tools=tools,
            started_at=now,
            status="failed",
            error_summary="a2a_continued_access_denied",
            adapter_mode=adapter.mode,
            tool_trace=[],
            result_text="",
        )
        session.commit()
        return _jsonrpc_result(request_id, {"task": task})
    failed = bool(result.get("error"))
    answer = str(result.get("answer") or "")
    tool_results = list(result.get("tool_results") or [])
    if not failed:
        # A2A 出口与 AG-UI 同口径——权威统计表与
        # 结束门禁收口后才是对外最终答案，不以模型汇总作为数字真源。
        from app.api.agent import _finalize_answer

        try:
            answer, _ = _finalize_answer(session, principal, answer, tool_results)
        except Exception:  # noqa: BLE001 - 收口失败降级为 failed，不伪造表格
            failed = True
            answer = ""
    artifacts = None
    if not failed:
        artifacts = [
            {
                "artifactId": f"{run_id}-answer",
                "name": "answer",
                "parts": [{"kind": "text", "text": answer}],
            }
        ]
    task = _task_dict(
        run_id,
        context_id,
        TASK_STATE_FAILED if failed else TASK_STATE_COMPLETED,
        message=str(result.get("error") or "")[:240] if failed else None,
        artifacts=artifacts,
        history=[
            {
                "role": "ROLE_USER",
                "parts": [{"kind": "text", "text": text}],
                "messageId": new_id("a2amsg"),
                "taskId": run_id,
                "contextId": context_id,
                "kind": "message",
            }
        ],
    )
    _register_task(run_id, owner=principal.actor_id, customer_id=customer_id, task=task)
    _finish_ai_run(
        session,
        run_id=run_id,
        principal=principal,
        customer_id=customer_id,
        runtime_mode=runtime.mode,
        tools=tools,
        started_at=now,
        status="failed" if failed else "finished",
        error_summary=str(result.get("error") or "")[:240],
        adapter_mode=adapter.mode,
        tool_trace=list(result.get("tool_results") or []),
        result_text="" if failed else answer,
    )
    session.commit()
    return _jsonrpc_result(request_id, {"task": task})


async def _handle_send_streaming_message(
    session: Session, principal: PrincipalContext, request_id: Any, params: dict
) -> JSONResponse | StreamingResponse:
    try:
        text, customer_id = _extract_message_params(params)
    except ValueError as exc:
        return _jsonrpc_error(request_id, JSONRPC_INVALID_PARAMS, str(exc))
    now = datetime.now(UTC)
    run_id = new_id("run")
    context_id = f"a2a-{principal.actor_id}"
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="a2a.stream",
        target=run_id,
        reason="a2a_send_streaming_message",
        context={"customer_id": customer_id},
    )
    session.commit()

    from app.api.agent import build_run_context, build_tools
    from app.services.memory_adapter import MemoryAdapter

    runtime = build_runtime()
    tools = build_tools(session, principal, customer_id)
    # 流式与同步 Send 同权——
    # 范围外客户在进入运行时前拒绝，不靠工具后置门卫兜底。
    try:
        _require_run_access(session, principal, customer_id)
    except Exception:
        task = _task_dict(run_id, context_id, TASK_STATE_FAILED, message="access denied")
        _register_task(run_id, owner=principal.actor_id, customer_id=customer_id, task=task)
        _finish_ai_run(
            session,
            run_id=run_id,
            principal=principal,
            customer_id=customer_id,
            runtime_mode=runtime.mode,
            tools=tools,
            started_at=now,
            status="failed",
            error_summary="a2a_access_denied",
            adapter_mode="shadow",
            tool_trace=[],
            result_text="",
        )
        session.commit()
        return _jsonrpc_result(request_id, {"task": task})

    adapter = MemoryAdapter()
    try:
        context, _ = build_run_context(
            session, principal, customer_id=customer_id, query=text, tools=tools, adapter=adapter
        )
    except Exception as exc:  # noqa: BLE001 - 上下文失败持久 failed 终态
        error_summary = f"agent_error:a2a_context:{type(exc).__name__}"[:240]
        task = _task_dict(run_id, context_id, TASK_STATE_FAILED, message=error_summary)
        _register_task(run_id, owner=principal.actor_id, customer_id=customer_id, task=task)
        _finish_ai_run(
            session,
            run_id=run_id,
            principal=principal,
            customer_id=customer_id,
            runtime_mode=runtime.mode,
            tools=tools,
            started_at=now,
            status="failed",
            error_summary=error_summary,
            adapter_mode=adapter.mode,
            tool_trace=[],
            result_text="",
        )
        session.commit()
        return _jsonrpc_result(request_id, {"task": task})

    _register_task(
        run_id,
        owner=principal.actor_id,
        customer_id=customer_id,
        task=_task_dict(run_id, context_id, TASK_STATE_WORKING),
    )
    # 同同步路径——runtime 前提交 pending 写事务，
    # 运行期间外部归属变更/撤权才可提交，增量前重验才有新鲜状态可读。
    session.commit()

    async def gen():
        final_state = TASK_STATE_COMPLETED
        error_summary = ""
        answer_text = ""
        tool_events: list[dict] = []

        def sse(payload: dict) -> str:
            return (
                f"data: {json.dumps({'jsonrpc': '2.0', 'id': request_id, 'result': payload}, ensure_ascii=False)}\n\n"
            )

        try:
            # StreamResponse oneof——首帧 Task、增量 artifactUpdate、
            # 终帧 statusUpdate（官方 v1.0.0 proto：TaskArtifactUpdateEvent 的
            # append/lastChunk 是事件级字段，不放进 artifact 内部）。
            yield sse({"task": _a2a_tasks[run_id]})
            # A2A 流式与同步/AG-UI 消费同一收口结果——文本先缓冲，
            # 定稿（权威统计/结束门禁）后才作为 artifact 发出，不把已知错误
            # 叙述先写进 artifactUpdate 再追加对照表。
            async for event in runtime.stream(query=text, tools=tools, context=context):
                if event.type == "text_delta":
                    chunk = str(event.data.get("text") or "")
                    if chunk:

                        # 每个增量披露前按新鲜权威状态重验；撤权后未发送的
                        # 增量阻断并转 FAILED 终态，已发送的不撤回不虚报。
                        # 先结束读事务再重验（同同步路径，防
                        # WAL 快照隔离让外部已提交的归属变更不可见）。
                        session.commit()
                        session.expire_all()
                        try:
                            _require_run_access(session, principal, customer_id)
                        except Exception:
                            final_state = TASK_STATE_FAILED
                            error_summary = "a2a_continued_access_denied"
                            break
                        answer_text += chunk
                elif event.type == "tool_call":
                    tool_events.append({"tool": event.data.get("tool")})
                elif event.type == "tool_result":
                    tool_events.append(
                        {"tool": event.data.get("tool"), "has_result": True, "result": event.data.get("result")}
                    )
                elif event.type == "error":
                    final_state = TASK_STATE_FAILED
                    error_summary = str(event.data.get("message") or "")[:240]
            if final_state == TASK_STATE_COMPLETED:
                from app.api.agent import _finalize_answer

                try:
                    answer_text, _fidelity = _finalize_answer(session, principal, answer_text, tool_events)
                except Exception:  # noqa: BLE001 - 收口失败不伪造表格
                    final_state = TASK_STATE_FAILED
                    error_summary = "agent_error:a2a_finalize"
                    answer_text = ""
                else:
                    if answer_text:
                        yield sse(
                            {
                                "artifactUpdate": {
                                    "taskId": run_id,
                                    "contextId": context_id,
                                    "artifact": {
                                        "artifactId": f"{run_id}-answer",
                                        "name": "answer",
                                        "parts": [{"kind": "text", "text": answer_text}],
                                    },
                                    "append": True,
                                },
                            }
                        )
        except asyncio.CancelledError:
            final_state = TASK_STATE_CANCELED
            raise
        except Exception as exc:  # noqa: BLE001 - A2A 流终态必须持久
            final_state = TASK_STATE_FAILED
            error_summary = f"agent_error:a2a_stream:{type(exc).__name__}"[:240]
        finally:
            artifacts = None
            if final_state == TASK_STATE_COMPLETED and answer_text:
                # 热缓存与
                # 冷路径（AIRun.result_text）结果一致——完成终态保留已累积的
                # 回答 artifacts，GetTask 热读取不丢结果。
                artifacts = [
                    {
                        "artifactId": f"{run_id}-answer",
                        "name": "answer",
                        "parts": [{"kind": "text", "text": answer_text}],
                    }
                ]
            _a2a_tasks[run_id] = _task_dict(
                run_id, context_id, final_state, message=error_summary or None, artifacts=artifacts
            )
            _finish_ai_run(
                session,
                run_id=run_id,
                principal=principal,
                customer_id=customer_id,
                runtime_mode=runtime.mode,
                tools=tools,
                started_at=now,
                status={
                    TASK_STATE_COMPLETED: "finished",
                    TASK_STATE_FAILED: "failed",
                    TASK_STATE_CANCELED: "cancelled",
                }[final_state],
                error_summary=error_summary,
                adapter_mode=adapter.mode,
                tool_trace=tool_events,
                result_text=answer_text if final_state == TASK_STATE_COMPLETED else "",
            )
            session.commit()
            _stream_tasks.pop(run_id, None)
        yield sse(
            {
                "statusUpdate": {
                    "taskId": run_id,
                    "contextId": context_id,
                    "status": _a2a_tasks[run_id]["status"],
                    "metadata": {"final": True},
                }
            }
        )

    current = asyncio.current_task()
    if current is not None:
        _stream_tasks[run_id] = current
    return StreamingResponse(gen(), media_type="text/event-stream", headers={"A2A-Version": "1.0"})


async def _handle_get_task(
    session: Session, principal: PrincipalContext, request_id: Any, params: dict
) -> JSONResponse:
    task_id = str(params.get("id") or "")
    if not task_id:
        return _jsonrpc_error(request_id, JSONRPC_INVALID_PARAMS, "params.id is required")
    # 热缓存与冷路径统一授权（归属 + 当前 book/purpose 重验）；
    # 拒绝时按 not found 呈现，不泄露任务存在性与内容。
    try:
        _require_task_access(session, principal, task_id)
    except _TaskDenied:
        audit(
            session,
            at=datetime.now(UTC),
            actor=principal.actor_id,
            action="a2a.get_task_denied",
            target=task_id,
            reason="task_access_denied",
        )
        session.commit()
        return _jsonrpc_error(
            request_id, A2A_TASK_NOT_FOUND, f"task not found: {task_id}", {"type": "TaskNotFoundError"}
        )
    task = _a2a_tasks.get(task_id)
    if task is None:
        run = session.execute(select(m.AIRun).where(m.AIRun.run_id == task_id)).scalar_one_or_none()
        if run is not None:
            task = _task_from_ai_run(run)
        else:
            return _jsonrpc_error(
                request_id, A2A_TASK_NOT_FOUND, f"task not found: {task_id}", {"type": "TaskNotFoundError"}
            )
    # 官方 v1.0.0 proto
    # `rpc GetTask(GetTaskRequest) returns (Task)`——result 直接为 Task 本身，
    # 不套 SendMessage 的 oneof 包装。
    # historyLength（proto optional int32）：缺省/-1 不限制；0 不返回历史
    # 消息；n 返回最近 n 条。
    raw_len = params.get("historyLength")
    if isinstance(raw_len, int) and not isinstance(raw_len, bool) and raw_len >= 0:
        task = dict(task)
        if raw_len == 0:
            task.pop("history", None)
        else:
            history = list(task.get("history") or [])
            if len(history) > raw_len:
                task["history"] = history[-raw_len:]
    return _jsonrpc_result(request_id, task)


async def _handle_cancel_task(
    session: Session, principal: PrincipalContext, request_id: Any, params: dict
) -> JSONResponse:
    task_id = str(params.get("id") or "")
    if not task_id:
        return _jsonrpc_error(request_id, JSONRPC_INVALID_PARAMS, "params.id is required")
    try:
        _require_task_access(session, principal, task_id)
    except _TaskDenied:
        # 非归属者不得取消他人活动任务；
        # 取消与读取/执行同等授权，拒绝时同样不泄露存在性。
        audit(
            session,
            at=datetime.now(UTC),
            actor=principal.actor_id,
            action="a2a.cancel_denied",
            target=task_id,
            reason="task_access_denied",
        )
        session.commit()
        return _jsonrpc_error(
            request_id, A2A_TASK_NOT_FOUND, f"task not found: {task_id}", {"type": "TaskNotFoundError"}
        )
    task = _a2a_tasks.get(task_id)
    if task is None:
        return _jsonrpc_error(
            request_id, A2A_TASK_NOT_FOUND, f"task not found: {task_id}", {"type": "TaskNotFoundError"}
        )
    state = str(task.get("status", {}).get("state") or "")
    if state in {TASK_STATE_COMPLETED, TASK_STATE_FAILED, TASK_STATE_CANCELED}:
        return _jsonrpc_error(
            request_id,
            A2A_TASK_NOT_CANCELABLE,
            f"task in terminal state: {state}",
            {"type": "TaskNotCancelableError"},
        )
    stream_task = _stream_tasks.get(task_id)
    if stream_task is not None and not stream_task.done():
        stream_task.cancel()
    task["status"]["state"] = TASK_STATE_CANCELED
    task["status"]["timestamp"] = _now_iso()
    audit(
        session,
        at=datetime.now(UTC),
        actor=principal.actor_id,
        action="a2a.cancel",
        target=task_id,
        reason="a2a_cancel_task",
    )
    session.commit()
    # 官方 v1.0.0 proto
    # CancelTask 直接返回 Task，不套 SendMessage 的 oneof 包装。
    return _jsonrpc_result(request_id, task)
