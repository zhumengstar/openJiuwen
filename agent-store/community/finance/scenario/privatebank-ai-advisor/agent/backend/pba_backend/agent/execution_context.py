# -*- coding: utf-8 -*-
"""FEAT-20261025-38 S1（R27/TOOL-SCOPE-AUTH）：服务端执行上下文。

SSE 执行入口（run_agent_stream）绑定不可被模型覆盖的执行上下文
（actor/role/tenant/task/run/任务绑定客户/主体可访问客户集/权威截止），
经 ContextVar 贯穿主 Agent → 子代理（TaskTool 同步 await 同一 asyncio
task，ContextVar 自动继承）→ 工具层范围校验。

合同（R27 §4.1 修复方案）：
- 工具参数 client_id 未与当前任务和调用人范围比较前，不得读取客户数据；
- 存在但无权 / 有权但不在任务范围 / 空 ID（绑定任务降 standalone）/
  未知客户 / 撤权后调用 → 拒绝且不泄漏详情（统一口径）；
- 授权实时查库（ClientAccess 删除立即生效，不缓存结果）。
"""
from __future__ import annotations

import contextvars
import json
from dataclasses import dataclass, field
from typing import Any


@dataclass
class ExecutionContext:
    """单次 Agent 运行的服务端权威身份（模型不可自报覆盖）。"""

    task_id: str
    run_id: str
    actor: str = ""
    role: str = ""
    tenant_id: str = "demo-tenant"
    # 任务绑定客户（AgentTaskRow.client_id；空=standalone 任务）
    task_client_id: str = ""
    # 主体可访问客户集（入口时解析；工具层实时复核其中权限，撤权即拒）
    allowed_clients: set[str] = field(default_factory=set)
    as_of: str = ""
    # ---- FEAT-20261029-55（R41/C3）：评测执行格与本任务范围的执行计划 ----
    # 全部取自任务行 eval_unit_binding（凭票创建时服务端写入的不可变信封），
    # 不采信请求自报；无票任务为空（不注入任何故障）。
    eval_ticket_id: str = ""
    eval_run_id: str = ""
    eval_case_id: str = ""
    eval_baseline: str = ""
    # R44/D（REQ-0040/0083）：Run 冻结资产身份——执行门禁核对实际装载的
    # Skill bundle；无票任务为空（不阻断普通任务）。
    eval_manifest_hash: str = ""
    eval_skill_bundles: dict = field(default_factory=dict)
    variant_plan: dict = field(default_factory=dict)
    fault_plan: list = field(default_factory=list)
    environment: dict = field(default_factory=dict)
    user_simulator_ref: str = ""
    # 实际应用到执行链的故障留痕（工具失败/输入扰动）；SSE 循环持久化
    fault_events: list = field(default_factory=list)
    fault_applied_keys: set = field(default_factory=set)

    def is_admin(self) -> bool:
        return self.role == "admin"


_EXECUTION_CONTEXT: contextvars.ContextVar[ExecutionContext | None] = contextvars.ContextVar(
    "pba_execution_context", default=None
)


def set_execution_context(ctx: ExecutionContext | None) -> contextvars.Token:
    """绑定/解绑执行上下文（stream 入口调用；token 供 finally 恢复）。"""
    return _EXECUTION_CONTEXT.set(ctx)


def reset_execution_context(token: contextvars.Token) -> None:
    _EXECUTION_CONTEXT.reset(token)


def get_execution_context() -> ExecutionContext | None:
    """当前工具调用所处的执行上下文（无 SSE 入口绑定时 None——单测直调兼容）。"""
    return _EXECUTION_CONTEXT.get()


def _eval_binding_fields(task_row: Any) -> dict:
    """从任务行 eval_unit_binding 还原本任务的执行计划（R41/C3）。

    凭票创建时服务端把 Run 冻结快照派生的绑定与信封写入任务行；此处只读
    任务行事实字段（不读请求自报），无绑定/损坏一律返回空计划——无计划的
    任务不注入任何故障（正常对照行为不变）。
    """
    raw = str(getattr(task_row, "eval_unit_binding", "") or "")
    if not raw:
        return {}
    try:
        binding = json.loads(raw)
    except (TypeError, ValueError):
        return {}
    if not isinstance(binding, dict):
        return {}
    envelope = binding.get("envelope") if isinstance(binding.get("envelope"), dict) else {}
    variant_plan = envelope.get("variant_plan")
    return {
        "eval_ticket_id": str(binding.get("ticket_id") or envelope.get("ticket_id") or ""),
        "eval_run_id": str(binding.get("run_id") or envelope.get("run_id") or ""),
        "eval_case_id": str(binding.get("case_id") or envelope.get("case_id") or ""),
        "eval_baseline": str(binding.get("baseline") or envelope.get("baseline") or ""),
        "eval_manifest_hash": str(binding.get("manifest_hash") or envelope.get("manifest_hash") or ""),
        "eval_skill_bundles": dict(envelope.get("skill_bundles") or {})
        if isinstance(envelope.get("skill_bundles"), dict)
        else {},
        "variant_plan": variant_plan if isinstance(variant_plan, dict) else {},
        "fault_plan": list(envelope.get("fault_plan") or []),
        "environment": envelope.get("environment") if isinstance(envelope.get("environment"), dict) else {},
        "user_simulator_ref": str(envelope.get("user_simulator_ref") or ""),
    }


def build_context_from_task(task_row: Any, principal: Any) -> ExecutionContext:
    """从任务行 + 主体构建执行上下文（agents.py SSE 入口调用）。

    allowed_clients 由 access.filter_accessible_clients 解析（admin=全量）；
    工具层每次调用仍实时查 ClientAccess（撤权立即生效）。
    FEAT-20261025-39 S1（R28 §3.1）：as_of 取任务绑定客户的权威截止
    （ClientProfileRow.as_of；standalone 任务为空），run_id 由
    run_agent_stream 生成后 bind_run_id 回填——字段不再是空占位。
    """
    from ..db import ClientProfileRow, db_session
    from ..access import filter_accessible_clients

    task_client_id = str(getattr(task_row, "client_id", "") or "")
    as_of = ""
    with db_session() as session:
        allowed = set(filter_accessible_clients(session, principal))
        if task_client_id:
            row = (
                session.query(ClientProfileRow)
                .filter(ClientProfileRow.tenant_id == "demo-tenant", ClientProfileRow.client_id == task_client_id)
                .first()
            )
            as_of = str(getattr(row, "as_of", "") or "") if row is not None else ""
    if not as_of and task_client_id:
        # 兜底：客户行缺 as_of 时用种子权威截止（非空占位，S1）
        from ..seed import REF_AS_OF

        as_of = REF_AS_OF
    return ExecutionContext(
        task_id=str(getattr(task_row, "id", "") or ""),
        run_id="",
        actor=getattr(principal, "username", ""),
        role=getattr(principal, "role", ""),
        tenant_id="demo-tenant",
        task_client_id=task_client_id,
        allowed_clients=allowed,
        as_of=as_of,
        **_eval_binding_fields(task_row),
    )


def bind_run_id(ctx: ExecutionContext, run_id: str) -> None:
    """S1：run_agent_stream 生成 run_id 后回填（流迭代前调用）。"""
    ctx.run_id = run_id
