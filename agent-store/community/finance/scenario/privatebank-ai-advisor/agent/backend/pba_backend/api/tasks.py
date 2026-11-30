# -*- coding: utf-8 -*-
"""任务 API（REQ-0068/0076）：创建/查询/取消/恢复 + 事件回放 + 容量背压。SSE 入口在 FEAT-04。"""
from __future__ import annotations

import hashlib
import json

from fastapi import APIRouter, Request
from pydantic import BaseModel, Field

from ..agent.capacity import BackpressureError, get_capacity_guard
from ..access import check_client_access, filter_accessible_clients
from ..auth import audit, current_principal
from ..db import (
    AgentEventRow,
    AgentTaskRow,
    EvalRunRow,
    ExecutionTicketRow,
    HumanInteractionRow,
    db_session,
    new_id,
    utcnow,
)
from ..errors import ConflictError, DependencyUnavailableError, ForbiddenError, NotFoundError, PBAError, ValidationError
from ..rbac import check_permission

router = APIRouter()


class BackpressureHttpError(PBAError):
    """429 背压（REQ-0076：超载提示 + retry_after，不无限创建）。"""

    status_code = 429
    code = "backpressure"

    def __init__(self, message: str, *, retry_after_s: int, current: dict):
        super().__init__(message, retryable=True, details={"retry_after_s": retry_after_s, "current": current})


def _skill_bundles_of(manifest: dict) -> dict[str, str]:
    """Run manifest → 逐 Skill bundle 摘要（``name → bundle_digest``）。"""
    out: dict[str, str] = {}
    for item in manifest.get("skills") or []:
        if not isinstance(item, dict):
            continue
        name = str(item.get("name") or "")
        digest = str(item.get("bundle_digest") or "")
        if name and digest:
            out[name] = digest
    return out


def _load_eval_ticket(session, eval_ticket: str, principal) -> tuple[object, dict]:
    """R13 §4（R01/G10）：解析执行票，返回 (票行, 绑定 JSON 字段)。

    合同：`<ticket_id>:<ticket_token>`（签发端点原样返回的两段拼接）。
    服务端核验：票存在、token 匹配。绑定字段全部取自票面（票面由 Run
    冻结快照派生，不采信请求自报 inputs）。一次性核销（used 检查/标记）
    由调用方在确认新建后执行——幂等命中同票重试须先于核销判定。

    R14 §4.4（R01/G10 升级）：服务端按 Run 冻结快照构造不可变
    ExecutionEnvelope——frozen_objective 来自冻结案例 payload.task.objective
    （快照口径，不读当前案例行），请求自报 objective/inputs 不采信。
    """
    ticket_id, sep, token = str(eval_ticket or "").partition(":")
    if not sep or not ticket_id or not token:
        raise ValidationError(
            f"eval_ticket 格式非法：须为 ticket_id:ticket_token（执行票签发端点返回的原样两段），收到 {str(eval_ticket)[:48]!r}"
        )
    ticket = session.get(ExecutionTicketRow, ticket_id)
    if ticket is None:
        raise ValidationError(
            f"执行票 {ticket_id} 不存在；评测任务须经 /api/evaluation/runs/<run_id>/execution-tickets 受控签发（R13 §4）")
    if ticket.ticket_token != token:
        raise ValidationError(f"执行票 {ticket_id} 票据令牌不匹配，不能凭票创建评测任务（R13 §4）")
    run = session.get(EvalRunRow, ticket.run_id)
    if run is None:
        raise ValidationError(f"执行票 {ticket_id} 指向的评测 Run {ticket.run_id} 不存在（R13 §4）")
    # R14 §4.4：从 Run 冻结快照解析案例 objective（快照口径——Run 创建时固化，
    # 不读当前 EvalCaseRow；快照缺该案例或缺 objective 字段按空串，评分端将拒绝）
    frozen_objective = ""
    snap_case = None
    for c in json.loads(run.input_snapshot or "{}").get("cases", []):
        if c.get("case_id") == ticket.case_id:
            snap_case = c
            break
    if snap_case is not None:
        frozen_objective = str(snap_case.get("frozen_objective") or "")
    snap = snap_case or {}
    # R43/D（REQ-0040/0083）：Run 冻结的资产身份（manifest_hash 覆盖 Skill
    # 完整 bundle）随执行票固化进绑定与信封——运行实例绑定真实资产身份。
    try:
        _run_manifest = json.loads(run.version_manifest or "{}")
    except (TypeError, ValueError):
        _run_manifest = {}
    run_manifest_hash = str(_run_manifest.get("manifest_hash") or "") if isinstance(_run_manifest, dict) else ""
    run_skill_bundles = _skill_bundles_of(_run_manifest) if isinstance(_run_manifest, dict) else {}
    # R44/D：兑换即核验——票面冻结的逐 Skill bundle 必须等于当前实际装载的
    # Skill 资产；换 Skill 包后再用旧票创建任务 → 拒绝（不产生"票 A 跑 B"证据）。
    if run_skill_bundles:
        from .. import skill_paths

        current_bundles = skill_paths.current_skill_bundles(run_skill_bundles.keys())
        drift = [
            f"{name}: 票 {wanted} ≠ 当前装载 {current_bundles.get(name)!r}"
            for name, wanted in run_skill_bundles.items()
            if current_bundles.get(name) != wanted
        ]
        if drift:
            detail = "；".join(drift[:3])
            raise ValidationError(
                f"执行票 {ticket_id} 签发时的 Skill 资产身份与当前装载不一致——{detail}"
                "（REQ-0040/0083：执行票绑定的是签发时的真实 Skill bundle，"
                "换包/改脚本后旧票不能用于产生合格执行证据，请重新创建 Run 并签票）"
            )
    binding = {
        "run_id": ticket.run_id,
        "case_id": ticket.case_id,
        "case_revision": ticket.case_revision,
        "baseline": ticket.baseline,
        "run_index": ticket.run_index,
        "input_hash": ticket.input_hash,
        "binding_hash": ticket.binding_hash,
        "ticket_id": ticket.ticket_id,
        "manifest_hash": run_manifest_hash,
        # R44/D：逐 Skill bundle 身份（执行/评分端据此核验实际装载资产）
        "skill_bundles": run_skill_bundles,
        # R14 §4.4：不可变执行信封——实际执行任务的服务端冻结内容。
        # envelope.frozen_objective 即任务行 objective（创建时服务端覆写），
        # 运行接口与评分端双向核验，任意替换 query/objective 的证据链断裂。
        "envelope": {
            "schema_version": "pba-exec-envelope-1",
            "run_id": ticket.run_id,
            "case_id": ticket.case_id,
            "case_revision": ticket.case_revision,
            "baseline": ticket.baseline,
            "run_index": ticket.run_index,
            "input_hash": ticket.input_hash,
            "frozen_objective": frozen_objective,
            "binding_hash": ticket.binding_hash,
            "ticket_id": ticket.ticket_id,
            # R43/D（REQ-0040/0083）：Run 冻结资产身份固化进信封，运行实例
            # 与评分端都能核对"实际装配的 Skill bundle"是否等于冻结版本。
            "manifest_hash": run_manifest_hash,
            # R44/D：逐 Skill bundle 身份随信封冻结——执行门禁比对"实际装载"
            # （磁盘 + 进程内存引擎脚本），不一致受控拒绝而非静默沿用旧资产。
            "skill_bundles": run_skill_bundles,
            # R41/C3：变体有效输入与执行计划同样固化进信封——执行上下文
            # 从任务行还原这些字段后，工具故障/输入扰动才在真实执行链生效
            # （旧字段保持不变，旧绑定解析时按空计划处理）。
            "variant_plan": snap.get("variant_plan") or {},
            "fault_plan": list(snap.get("fault_plan") or []),
            "fault_plan_unsupported": list(snap.get("fault_plan_unsupported") or []),
            "environment": snap.get("environment") or {},
            "user_simulator_ref": str(snap.get("user_simulator_ref") or ""),
            "visible_inputs_ref": str(snap.get("visible_inputs_ref") or ""),
            "hidden_facts_ref": str(snap.get("hidden_facts_ref") or ""),
            "deterministic_assertions": list(snap.get("deterministic_assertions") or []),
        },
    }
    return ticket, binding


class CreateTaskRequest(BaseModel):
    objective: str
    scenario: str = "general"
    client_id: str | None = None
    inputs: dict = {}
    idempotency_key: str | None = None
    # R13 §4（R01/G10）：评测执行票受控创建——凭票写入 eval_unit_binding。
    # 普通任务不携带；带票时票面绑定校验通过才落绑定，自报 inputs 不采信。
    eval_ticket: str | None = None


def _task_payload(row: AgentTaskRow) -> dict:
    return {
        "id": row.id,
        "tenant_id": row.tenant_id,
        "client_id": row.client_id,
        "scenario": row.scenario,
        "state": row.state,
        "objective": row.objective,
        "input_hash": row.input_hash,
        "idempotency_key": row.idempotency_key,
        "created_by": row.created_by,
        "created_at": row.created_at,
        "updated_at": row.updated_at,
        "error_code": row.error_code,
        "error_message": row.error_message,
    }


def _require_startup_capacity_ready(request: Request) -> None:
    """R34/CAPACITY-REBUILD-FAIL-OPEN：启动资格准入（写路径准入）。

    lifespan 启动容量重建失败时（ok=False），任务占用状态未知，不能以
    容量空集当零占用放行新任务（否则并发上限被虚高放行）。fail-closed：
    拒绝创建/执行新任务（503，retryable=true），依赖恢复后重启服务重建。
    重建成功（ok=True）不拦；未记录（无 lifespan 场景，如测试直调）不拦。
    """
    capacity_rebuild = getattr(getattr(request.app.state, "startup", None), "get", lambda *_: None)("capacity_rebuild")
    if isinstance(capacity_rebuild, dict) and capacity_rebuild.get("ok") is not True:
        raise DependencyUnavailableError(
            "启动容量重建失败：任务占用状态未知，不能以空集当零占用放行新任务"
            "（R34/CAPACITY-REBUILD-FAIL-OPEN）；依赖恢复后重启服务重建容量",
            dependency="capacity_rebuild",
        )


def _guard_task_access(session, principal, row: AgentTaskRow) -> None:
    """R05/N01：任务对象授权——绑客户的任务按 ClientAccess 校验；
    无客户的独立任务仅创建者本人或 admin 可访问。
    R06 §4.2：旧库无 created_by 的行无法回溯归属，按"待归属"隔离——
    仅 admin 可见/可访问（治理回填），不再默认全员共享。
    前端过滤不能替代服务端守卫；四个演示账户都有授权只是种子巧合。"""
    if row.client_id:
        check_client_access(session, principal, row.client_id)
        return
    if principal.role != "admin" and row.created_by != principal.username:
        owner = row.created_by or "（历史空归属）"
        raise ForbiddenError(f"任务 {row.id} 是其他用户的无客户独立任务（创建者 {owner}），不可访问")


@router.post("/api/tasks")
def create_task(body: CreateTaskRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:run" if body.scenario != "general" else "agent:run")
    # R34/CAPACITY-REBUILD-FAIL-OPEN：启动资格准入——重建失败时不能以
    # 空集当零占用放行新任务（503 fail-closed，依赖恢复后重启重建）。
    _require_startup_capacity_ready(request)
    # R08 §3.2：创建即校验客户授权——撤权主体不能创建无权客户的绑客任务
    # （此前仅靠执行守卫拦，创建出口可 200 留下任务行）。
    if body.client_id:
        with db_session() as session:
            check_client_access(session, principal, body.client_id)
    # R08 §3.2：语义指纹覆盖决定任务语义的 inputs+objective+scenario+client_id
    # ——相同键不同目标/场景是冲突（409），不是幂等复用；旧行 input_hash 仅
    # inputs，命中时按行字段比对兼容，不重算旧 hash。
    inputs_json = json.dumps(body.inputs or {}, ensure_ascii=False, sort_keys=True)
    input_hash = hashlib.sha256(inputs_json.encode("utf-8")).hexdigest()
    semantic_json = json.dumps(
        {
            "objective": body.objective or "",
            "scenario": body.scenario or "",
            "client_id": body.client_id or "",
            "inputs": body.inputs or {},
        },
        ensure_ascii=False,
        sort_keys=True,
    )
    semantic_hash = hashlib.sha256(semantic_json.encode("utf-8")).hexdigest()

    # 容量准入（REQ-0076）：并发/队列/速率三限，超限 429 背压
    guard = get_capacity_guard()
    try:
        guard.admit("demo-tenant", principal.username)
    except BackpressureError as e:
        raise BackpressureHttpError(str(e), retry_after_s=e.retry_after_s, current=e.current) from e

    # 幂等：相同 idempotency_key 返回既有任务（REQ-0068；幂等重用不占新额度）
    # R06 §4.2：幂等作用域绑定主体与请求摘要——同 key 跨主体/跨客户/不同输入
    # 是键冲突（409），不是"复用"；不能借 admin 的 key 拿回无权任务
    # R08 §3.2：命中前先执行当前对象授权——撤权后不能借键取回任务（403）；
    # 语义指纹（objective/scenario/client_id）不一致返回 409。
    # R13 §4：凭票创建的评测任务参与幂等时，eval_ticket 一致性纳入语义校验
    # （同键换票是冲突，不是复用——防止借幂等键换绑执行格）。
    with db_session() as session:
        # R13 §4（R01/G10）：执行票兑换——绑定字段全部取自票面（Run 冻结快照
        # 派生），普通任务 inputs 自报的 case/run/baseline/run_index 不采信。
        # R14 §4.4：凭票任务 objective 服务端覆写为冻结目标（envelope.frozen_objective），
        # 请求自报 objective 不采信——票绑定的不仅是"申报格"，还有"实际执行的任务"。
        ticket = None
        binding_json = ""
        effective_objective = body.objective
        if body.eval_ticket:
            ticket, binding = _load_eval_ticket(session, body.eval_ticket, principal)
            binding_json = json.dumps(binding, ensure_ascii=False, sort_keys=True)
            frozen_objective = str((binding.get("envelope") or {}).get("frozen_objective") or "")
            if frozen_objective:
                effective_objective = frozen_objective
        # 幂等语义指纹按实际生效 objective（冻结目标）计算——重试同票同键命中一致
        semantic_json = json.dumps(
            {
                "objective": effective_objective or "",
                "scenario": body.scenario or "",
                "client_id": body.client_id or "",
                "inputs": body.inputs or {},
            },
            ensure_ascii=False,
            sort_keys=True,
        )
        semantic_hash = hashlib.sha256(semantic_json.encode("utf-8")).hexdigest()
        if body.idempotency_key:
            existing = (
                session.query(AgentTaskRow)
                .filter(AgentTaskRow.tenant_id == "demo-tenant", AgentTaskRow.idempotency_key == body.idempotency_key)
                .first()
            )
            if existing:
                if existing.created_by != principal.username:
                    raise ConflictError(
                        f"幂等键 {body.idempotency_key} 已被主体 {existing.created_by} 使用；"
                        "幂等作用域绑定租户+主体+请求摘要，跨主体复用键返回冲突（409），不返回他人任务"
                    )
                # R08 §3.2：命中即查当前授权（主体相同 ≠ 仍有权）
                _guard_task_access(session, principal, existing)
                if (existing.client_id or None) != (body.client_id or None):
                    raise ConflictError(
                        f"幂等键 {body.idempotency_key} 已绑定客户 {existing.client_id or '（无）'}，"
                        f"与本次请求客户 {body.client_id or '（无）'} 不一致；同键必须同客户（409）"
                    )
                # R14 §4.4：语义比对按实际生效 objective（凭票=信封冻结目标）——
                # 任务行 objective 是服务端覆写的冻结值，重试同票同键时请求
                # 自报 objective 与其不一致不是冲突（自报值本就不采信）。
                semantic_mismatch = (
                    (existing.objective or "") != (effective_objective or "")
                    or (existing.scenario or "") != (body.scenario or "")
                )
                if semantic_mismatch:
                    raise ConflictError(
                        f"幂等键 {body.idempotency_key} 已绑定其他任务语义（objective/scenario 不一致）；"
                        "相同键不同目标或场景是冲突，不是幂等复用（409）"
                    )
                if (existing.input_hash or None) != (input_hash or None):
                    raise ConflictError(
                        f"幂等键 {body.idempotency_key} 已绑定其他输入摘要（input_hash 不一致）；"
                        "相同键不同输入是冲突，不是幂等复用（409）"
                    )
                # R13 §4：凭票请求命中幂等键时，须命中同一执行格绑定——
                # 同键换票/无票任务与凭票请求互撞都是冲突，不换绑执行格
                if ticket is not None and (existing.eval_unit_binding or "") != binding_json:
                    raise ConflictError(
                        f"幂等键 {body.idempotency_key} 已绑定其他执行格（eval_unit_binding 不一致）；"
                        "同键换执行票是冲突，不是幂等复用（409，R13 §4）"
                    )
                return {"task": _task_payload(existing), "idempotent_reuse": True}
        # R13 §4：一次性核销——确定新建前检查未用（幂等重试已在上方命中返回）
        if ticket is not None and ticket.used_at:
            raise ValidationError(
                f"执行票 {ticket.ticket_id} 已被任务 {ticket.used_task_id or '（未知）'} 使用"
                "（一次性票据，不能复用为多格/多次执行，R13 §4）"
            )
        task = AgentTaskRow(
            id=new_id("task"),
            tenant_id="demo-tenant",
            client_id=body.client_id,
            scenario=body.scenario,
            state="pending",
            objective=effective_objective,
            input_hash=input_hash,
            idempotency_key=body.idempotency_key,
            created_by=principal.username,
            eval_unit_binding=binding_json,
        )
        session.add(task)
        # R13 §4：一次性票据核销——任务创建即用掉（同事务提交，原子作废）
        if ticket is not None:
            ticket.used_at = utcnow().isoformat()
            ticket.used_task_id = task.id
        # FEAT-20261027-47（R32/CAPACITY-ANSWER-ACCOUNTING）：额度按 task_id
        # 登记（幂等）——答复/续接重复 enqueue 不再累计泄漏
        guard.enqueue("demo-tenant", task.id)
        audit(
            session,
            actor=principal.username,
            action="task.create",
            entity_type="task",
            entity_id=task.id,
            new_ref=semantic_hash)
        session.commit()
        session.refresh(task)
        return {"task": _task_payload(task), "idempotent_reuse": False}


@router.get("/api/tasks/{task_id}")
def get_task(task_id: str, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:read")
    with db_session() as session:
        row = session.get(AgentTaskRow, task_id)
        if row is None:
            raise NotFoundError(f"任务 {task_id} 不存在")
        _guard_task_access(session, principal, row)
        return {"task": _task_payload(row)}


@router.get("/api/tasks")
def list_tasks(request: Request, limit: int = 20, state: str | None = None) -> dict:
    """任务清单（FEAT-20261020-11，R03/F10；R05/N01 授权过滤）：
    刷新/重进页面后恢复最近任务入口。只返回主体有权访问的任务——
    绑客户的任务按 ClientAccess 过滤；无客户独立任务按创建者（admin 全量；
    空 created_by 的历史任务仅 admin 可见，R06 §4.2 待归属隔离）。
    """
    principal = current_principal(request)
    check_permission(principal, "analysis:read")
    limit = max(1, min(limit, 100))
    with db_session() as session:
        accessible = set(filter_accessible_clients(session, principal))
        q = session.query(AgentTaskRow).filter(AgentTaskRow.tenant_id == "demo-tenant")
        if state:
            q = q.filter(AgentTaskRow.state == state)
        # R06 §4.2：SQL 级授权过滤，不做"拉三倍后内存筛"
        if principal.role != "admin":
            if accessible:
                q = q.filter(
                    (AgentTaskRow.client_id.in_(accessible))
                    | ((AgentTaskRow.client_id.is_(None)) & (AgentTaskRow.created_by == principal.username))
                )
            else:
                q = q.filter((AgentTaskRow.client_id.is_(None)) & (AgentTaskRow.created_by == principal.username))
        else:
            if accessible:
                q = q.filter(
                    (AgentTaskRow.client_id.in_(accessible))
                    | (AgentTaskRow.client_id.is_(None))
                )
            else:
                q = q.filter(AgentTaskRow.client_id.is_(None))
        rows = q.order_by(AgentTaskRow.created_at.desc()).limit(limit).all()
        return {"items": [_task_payload(r) for r in rows]}


@router.post("/api/tasks/{task_id}/cancel")
def cancel_task(task_id: str, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "agent:cancel")
    with db_session() as session:
        row = session.get(AgentTaskRow, task_id)
        if row is None:
            raise NotFoundError(f"任务 {task_id} 不存在")
        _guard_task_access(session, principal, row)
        if row.state in ("succeeded", "failed", "cancelled"):
            raise ConflictError(f"任务已处于终态 {row.state}，不能取消")
        old = row.state
        row.state = "cancelled"
        row.updated_at = utcnow().isoformat()
        # R31/HUMAN-WAIT-HANDSHAKE：等待中取消 → open 交互联动取消
        # （迟到答复不能复活已取消的交互/任务）
        from ..agent.interactions import cancel_open_interactions

        n_cancelled_itx = cancel_open_interactions(session, task_id)
        audit(
            session,
            actor=principal.username,
            action="task.cancel",
            entity_type="task",
            entity_id=task_id,
            old_ref=old,
            new_ref="cancelled")
        session.commit()
        get_capacity_guard().release("demo-tenant", task_id)  # 终态释放自己持有的额度（REQ-0076，按 task 幂等）
        return {"task": {"id": row.id, "state": row.state}, "interactions_cancelled": n_cancelled_itx}


@router.post("/api/tasks/{task_id}/resume")
def resume_task(task_id: str, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "agent:run")
    with db_session() as session:
        row = session.get(AgentTaskRow, task_id)
        if row is None:
            raise NotFoundError(f"任务 {task_id} 不存在")
        _guard_task_access(session, principal, row)
        # R31/HUMAN-WAIT-HANDSHAKE：waiting 态不能绕过答复直接 resume——
        # 恢复入口仍限 cancelled/failed；waiting 任务的续接必须经
        # interactions/{iid}/answer（受权答复握手），不存在"无人答复恢复"。
        if row.state == "waiting":
            raise ConflictError(
                f"任务 {task_id} 处于 waiting（待答人工交互）；不能直接 resume——"
                "须通过 /api/tasks/{id}/interactions/{iid}/answer 受权答复后续接（R31 §4.3）"
            )
        if row.state not in ("cancelled", "failed"):
            raise ConflictError(f"任务状态 {row.state} 不支持恢复，仅 cancelled/failed 可恢复")
        old = row.state
        row.state = "pending"
        row.updated_at = utcnow().isoformat()
        audit(
            session,
            actor=principal.username,
            action="task.resume",
            entity_type="task",
            entity_id=task_id,
            old_ref=old,
            new_ref="pending")
        session.commit()
        get_capacity_guard().enqueue("demo-tenant", task_id)  # 恢复重新占位（按 task 幂等，不重复累计）
        return {"task": {"id": row.id, "state": row.state}}


class InteractionAnswerRequest(BaseModel):
    answer: str = Field(min_length=1)  # 受权答复内容
    version: int = 1  # 交互版本（陈旧答复校验基准）


@router.get("/api/tasks/{task_id}/interactions")
def list_interactions(task_id: str, request: Request) -> dict:
    """待答人工交互列表（R31/HUMAN-WAIT-HANDSHAKE）：前端答复入口的数据源。"""
    principal = current_principal(request)
    check_permission(principal, "analysis:read")
    with db_session() as session:
        task = session.get(AgentTaskRow, task_id)
        if task is None:
            raise NotFoundError(f"任务 {task_id} 不存在")
        _guard_task_access(session, principal, task)
        from ..agent.interactions import expire_overdue_interactions, interaction_payload

        expire_overdue_interactions(session)
        rows = (
            session.query(HumanInteractionRow)
            .filter(HumanInteractionRow.tenant_id == "demo-tenant", HumanInteractionRow.task_id == task_id)
            .order_by(HumanInteractionRow.created_at)
            .all()
        )
        return {"task_id": task_id, "task_state": task.state, "interactions": [interaction_payload(r) for r in rows]}


@router.post("/api/tasks/{task_id}/interactions/{interaction_id}/answer")
def answer_interaction(task_id: str, interaction_id: str, body: InteractionAnswerRequest, request: Request) -> dict:
    """受权人工答复入口（R31/HUMAN-WAIT-HANDSHAKE，REQ-0036@r2）。

    校验（全部通过才落答复）：
    - 主体权限 analysis:run（admin/expert）+ 任务对象授权（_guard_task_access：
      绑客户任务按 ClientAccess，撤权主体不能答复）；
    - 任务处于 waiting 态（非等待任务无待答交互可答）；
    - 交互属该任务、state=open、version 匹配（陈旧拒绝）；
    - 幂等：answered 同主体同内容返回既有（不重复写）；不同主体/内容 → 409；
    - cancelled/expired 交互的迟到答复 → 409（不复活）。

    合法答复 → 交互 answered 留痕 + 审计 + 任务回 pending（全部 open 交互
    已答后），前端以新 run（/api/agent/run）续接——事件链带答复来源与
    恢复引用（run_started 后 pb.human_answer.v1 CUSTOM 事件）。
    """
    from ..agent.interactions import (
        InteractionStateError,
        apply_answer,
        expire_overdue_interactions,
        interaction_payload,
        task_waiting_gate,
    )

    principal = current_principal(request)
    check_permission(principal, "analysis:run")
    with db_session() as session:
        task = session.get(AgentTaskRow, task_id)
        if task is None:
            raise NotFoundError(f"任务 {task_id} 不存在")
        _guard_task_access(session, principal, task)
        expire_overdue_interactions(session)
        itx = session.get(HumanInteractionRow, interaction_id)
        if itx is None or itx.tenant_id != "demo-tenant" or itx.task_id != task_id:
            raise NotFoundError(f"交互 {interaction_id} 不存在或不属于任务 {task_id}")
        if not task_waiting_gate(session, task_id):
            # 幂等重试豁免：交互此前已 answered 且请求同主体同内容 → 返回既有
            # （不因任务已推进/续接完成而拒绝重放；R31 §4.3.3 幂等合同）。
            # 仅对"此前已答复"豁免——交互仍 open 时不得绕过 waiting 门写答复。
            if itx.state == "answered" and itx.answered_by == principal.username and itx.answer == body.answer:
                return {
                    "interaction": interaction_payload(itx),
                    "task": {"id": task.id, "state": task.state, "old_state": task.state},
                    "resumed": False,
                    "note": "幂等重试：答复已存在（任务已推进），返回既有答复",
                }
            raise ConflictError(
                f"任务 {task_id} 状态 {task.state} 不是 waiting（无待答交互）；"
                "受权答复只能作用于等待人工的任务（R31 §4.3）"
            )
        try:
            row = apply_answer(
                session,
                interaction_id,
                answered_by=principal.username,
                answer=body.answer,
                version=body.version,
            )
        except InteractionStateError as e:
            if e.code == "not_found":
                raise NotFoundError(e.message) from e
            raise ConflictError(e.message) from e
        # 全部 open 交互已答/失效 → 任务回 pending（前端重新 /api/agent/run 续接）
        from ..agent.interactions import all_open_answered

        resumed = False
        old_state = task.state
        if all_open_answered(session, task_id):
            task.state = "pending"
            task.updated_at = utcnow().isoformat()
            session.add(task)
            resumed = True
            # FEAT-20261027-47：答复回 pending 不新增占位——任务创建时已按
            # task_id 登记额度，此处幂等 enqueue（同 task 不重复计数）。
            get_capacity_guard().enqueue("demo-tenant", task_id)
        audit(
            session,
            actor=principal.username,
            action="interaction.answer",
            entity_type="human_interaction",
            entity_id=interaction_id,
            old_ref=f"open:v{body.version}",
            new_ref=f"answered:v{row.version}",
            payload_safe={"task_id": task_id, "answer": body.answer[:200], "resumed": resumed},
        )
        session.commit()
        session.refresh(row)
        return {
            "interaction": interaction_payload(row),
            "task": {"id": task.id, "state": task.state, "old_state": old_state},
            "resumed": resumed,
            "note": "答复已落库；任务回 pending，请重新调用 /api/agent/run 续接（事件含答复来源与恢复引用）" if resumed else "仍有待答交互，任务保持 waiting",
        }


@router.get("/api/tasks/{task_id}/events")
def list_events(task_id: str, request: Request, after: int = 0) -> dict:
    """事件回放：seq > after（REQ-0074 游标）。"""
    principal = current_principal(request)
    check_permission(principal, "analysis:read")
    with db_session() as session:
        task = session.get(AgentTaskRow, task_id)
        if task is None:
            raise NotFoundError(f"任务 {task_id} 不存在")
        _guard_task_access(session, principal, task)
        rows = (
            session.query(AgentEventRow)
            .filter(AgentEventRow.task_id == task_id, AgentEventRow.seq > after)
            .order_by(AgentEventRow.seq)
            .all()
        )
        return {
            "task_id": task_id,
            "after": after,
            "events": [
                {
                    "event_id": r.event_id,
                    "seq": r.seq,
                    "event_type": r.event_type,
                    "agent": r.agent,
                    "run_id": r.run_id,
                    "payload": json.loads(r.payload or "{}"),
                    "server_time": r.server_time,
                }
                for r in rows
            ],
        }
