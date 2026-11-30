# -*- coding: utf-8 -*-
"""Agent/技能清单 API（REQ-0006/0007/0011/0068）：/api/agent/run（AG-UI SSE）、/api/agents、/api/skills。"""
from __future__ import annotations

import json
import os

from fastapi import APIRouter, Request
from fastapi.responses import StreamingResponse
from pydantic import BaseModel

from ..agent.runtime import MODEL_MODE_MOCK, RUNTIME_VERSION, assemble_agent
from ..agent.stream import run_agent_stream
from ..auth import current_principal
from ..db import AgentTaskRow, db_session
from ..errors import ConflictError, NotFoundError
from ..rbac import check_permission
from .. import skill_contract, skill_paths
from ..registry import AGENTS, SKILLS

router = APIRouter()

# L1（FEAT-20261029-55）：Skill 根目录经 skill_paths 解析（PBA_SKILLS_DIR 优先，
# 否则回退包内 skills/）。保留模块级名字作为只读注入点（测试以 setattr 指向
# 临时副本，见 R10 §T5 只读边界），端点内一律使用本模块全局值。
SKILLS_DIR = skill_paths.skills_root()


class AgentRunRequest(BaseModel):
    task_id: str
    query: str = ""


@router.post("/api/agent/run")
async def agent_run(body: AgentRunRequest, request: Request) -> StreamingResponse:
    """AG-UI SSE 入口（REQ-0008/0071）：事件带 event_id/seq/task_id，mock_llm 显式标识。

    R06 §4.2：执行入口与查询出口授权一致——GET 任务 403 的主体，
    调用本入口同样 403（复用 tasks._guard_task_access 对象守卫，
    不允许"查不到但跑得动"的授权旁路）。
    R15 §5：先校验后迁移——授权、终态检查与 Envelope/query 校验全部通过后
    才把任务迁移到 running；拒绝（409 等）保留原 pending 态，不产生伪造
    进展（轮询/页面不误以为已开始运行；合法重试不受影响）。
    """
    principal = current_principal(request)
    check_permission(principal, "agent:run")
    from .tasks import _guard_task_access, _require_startup_capacity_ready
    from ..agent.execution_context import build_context_from_task

    # R34/CAPACITY-REBUILD-FAIL-OPEN：启动资格准入（执行路径）——重建失败
    # 时容量空集虚高放行并发，执行层同样 fail-closed 拒绝新 run。
    _require_startup_capacity_ready(request)

    with db_session() as session:
        task = session.get(AgentTaskRow, body.task_id)
        if task is None:
            raise NotFoundError(f"任务 {body.task_id} 不存在")
        _guard_task_access(session, principal, task)
        # FEAT-20261025-38 S1（R27/TOOL-SCOPE-AUTH）：服务端执行上下文——
        # 任务绑定客户 + 主体可访问客户集随 SSE 入口绑定，贯穿主/子代理工具层
        # 范围校验（模型自报 client_id 不得越任务与授权范围）。会话关闭前构建。
        exec_ctx = build_context_from_task(task, principal)
        if task.state in ("succeeded", "failed", "cancelled"):
            raise ConflictError(f"任务已终态 {task.state}，请通过 /api/tasks/{body.task_id}/events 回放")
        # FEAT-20261027-47（R32 §3.1）：执行门禁——waiting 态任务存在待答人工
        # 交互，不得经新 run 绕过执行屏障（受控工具不得在无答复时执行）。
        # 续接唯一合法路径：interactions/{iid}/answer 受权答复 → 任务回 pending
        # → 重新调用本端点续接。
        if task.state == "waiting":
            raise ConflictError(
                f"任务 {body.task_id} 处于 waiting（待答人工交互）；执行已暂停，"
                "待答任务不得经新 run 绕过人工确认（R32 §3.1）。"
                "请先通过 /api/tasks/{id}/interactions/{iid}/answer 提交受权答复，"
                "任务回 pending 后再重新调用本端点续接"
            )
        # R14 §4.4（R01/G10）：评测绑定任务的实际执行 query 由执行票冻结——
        # 不接受任意 body.query 改写冻结任务目标（凭票+替换 query 的产物
        # 不能进入合格分子）。query 与冻结目标一致（或空）按冻结目标执行；
        # 不一致 → 409 显式拒绝。普通任务行为不变（body.query or objective）。
        query = body.query or task.objective
        eval_binding_raw = str(getattr(task, "eval_unit_binding", "") or "")
        if eval_binding_raw:
            try:
                eval_binding = json.loads(eval_binding_raw)
            except (TypeError, ValueError):
                eval_binding = None
            if isinstance(eval_binding, dict):
                envelope = eval_binding.get("envelope") or {}
                frozen_objective = str(envelope.get("frozen_objective") or "") or task.objective
                if body.query and body.query.strip() and body.query.strip() != frozen_objective.strip():
                    raise ConflictError(
                        f"任务 {body.task_id} 是评测执行票冻结的受控任务：实际执行 query 已由执行信封锁定"
                        f"（envelope.frozen_objective），不接受任意改写（R14 §4：票绑定的是实际执行的任务，"
                        "不只是申报格）；如需多轮/模拟器输入，请按声明的模拟器序列另行受控交付"
                    )
                query = frozen_objective
        # R44/D（REQ-0040/0083）：实际装载资产身份门禁——票冻结的逐 Skill
        # bundle 必须等于当前磁盘资产与进程内存已装载的引擎脚本；换 Skill 包/
        # 改脚本后旧票任务继续执行（"票 A 跑 B"）不得产出合格证据，受控拒绝。
        if exec_ctx.eval_skill_bundles:
            from ..engines._loader import verify_frozen_identity

            drift = verify_frozen_identity(exec_ctx.eval_skill_bundles)
            if drift:
                detail = "；".join(drift[:3])
                raise ConflictError(
                    f"任务 {body.task_id} 的 Skill 资产身份与执行票冻结版本不一致——{detail}"
                    "（REQ-0040/0083：执行票绑定签发时的真实 Skill bundle，"
                    "换包/改脚本后须重启服务并以一致资产重新创建 Run 签票）"
                )
        # R15 §5：全部校验通过后才做条件状态迁移（拒绝路径不再先改 running）
        if task.state != "running":
            task.state = "running"
            session.add(task)
            session.commit()
        client_id = task.client_id  # 会话关闭前取出，避免 DetachedInstanceError

    # FEAT-20261025-39 S1（R28 §3.1）：exec_ctx 直接传给 run_agent_stream，
    # ContextVar 的 set/reset 在流生成器内部完成（与被迭代的生成器同生命周期，
    # 绑定早于 Agent 装配与 pump/子任务创建，finally 覆盖完成/异常/取消/断开）。
    # 入口函数返回即解绑普通局部引用，不再在 StreamingResponse 返回前 reset。
    return StreamingResponse(
        run_agent_stream(body.task_id, query, client_id=client_id, exec_ctx=exec_ctx),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",  # 关闭代理缓冲，及时 flush（REQ-0071）
            "Connection": "keep-alive",
        },
    )


@router.get("/api/agents")
def list_agents(request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:read")
    assembled = False
    model_mode = MODEL_MODE_MOCK
    try:
        _, model_mode = assemble_agent()
        assembled = True
    except Exception:  # noqa: BLE001
        assembled = False  # real_llm 未配置等：如实报告未装配，不冒充
    return {
        "main_agent": AGENTS["main"],
        "subagents": AGENTS["subagents"],
        "runtime": "openjiuwen.harness.factory.create_deep_agent",
        "runtime_version": RUNTIME_VERSION,
        "assembled": assembled,
        "model_mode": model_mode,
    }


@router.get("/api/agent-cards")
def agent_cards(request: Request) -> dict:
    """A2A 互操作边界（REQ-0009，G09）：官方 a2a-sdk 1.2.2 `lf.a2a.v1.AgentCard` 合同。

    M2 本地范围：卡片以官方 SDK 类型构造并 ProtoJSON 序列化（无顶层 id 等私有字段），
    与装配实例同源（registry），能力声明真实（SSE streaming=True）。
    双本地进程互操作已验证（FEAT-20261026-43：uvicorn 独立进程 + 官方 SDK 客户端，
    任务提交/查询/流/取消/产物/错误/重连/发现合同全绿）；
    跨外部银行对端注册/发现/互调属 M4 生产集成。

    R31/A2A-ADVERTISED-ENDPOINT（FEAT-20261026-46 S10）：宣告地址指向实际
    A2A 独立服务端点（PBA_A2A_BASE_URL，默认 8153），并真实探测运行状态：
    探测 /.well-known/agent-card.json——未运行显式 not_running，不冒充可调用；
    运行中带 verified 卡片（与 A2A 服务同一能力声明源 build_card 同构）。
    """
    from a2a.types import AgentCapabilities, AgentCard, AgentInterface, AgentSkill
    from google.protobuf.json_format import MessageToDict

    principal = current_principal(request)
    check_permission(principal, "analysis:read")

    a2a_base_url = os.environ.get("PBA_A2A_BASE_URL", "http://127.0.0.1:8153").rstrip("/")

    # 真实探测 A2A 端点（card fetch，短超时；不冒充可达）
    status = "running"
    probe_detail = ""
    try:
        import urllib.request

        with urllib.request.urlopen(
            f"{a2a_base_url}/.well-known/agent-card.json", timeout=1.5
        ) as resp:
            probe_detail = f"HTTP {resp.status}"
    except Exception as e:  # noqa: BLE001
        status = "not_running"
        probe_detail = f"{type(e).__name__}: probe {a2a_base_url}/.well-known/agent-card.json failed"

    def _skill(tag: str) -> AgentSkill:
        return AgentSkill(id=tag, name=tag, description=tag, tags=["pba"])

    card_url = f"{a2a_base_url}/" if status == "running" else a2a_base_url
    cards: list[AgentCard] = [
        AgentCard(
            name=AGENTS["main"]["name"],
            description=AGENTS["main"]["role"],
            version=RUNTIME_VERSION,
            supported_interfaces=[
                AgentInterface(url=card_url, protocol_version="1.0", protocol_binding="HTTP+JSON")
            ],
            capabilities=AgentCapabilities(streaming=True),
            default_input_modes=["text"],
            default_output_modes=["text"],
            skills=[_skill(sa["name"]) for sa in AGENTS["subagents"]],
        )
    ]
    return {
        "cards": [MessageToDict(c, preserving_proto_field_name=True) for c in cards],
        "count": len(cards),
        "interop": "a2a-sdk-1.2.2 lf.a2a.v1.AgentCard",
        "a2a_status": status,
        "a2a_base_url": a2a_base_url,
        "a2a_probe": probe_detail,
        "note": (
            "A2A 服务为独立进程（python -m pba_backend.a2a_server --port 8153）；"
            "卡片宣告地址指向该端点。not_running 表示当前未启动，SDK 合同验证与"
            "当前地址可用是两回事（R31/A2A-ADVERTISED-ENDPOINT）"
        ) if status == "running" else (
            "A2A 服务未运行：卡片地址不可调用（显式 not_running，不冒充）；"
            "启动后 /api/agent-cards 探测自动转 running（R31/A2A-ADVERTISED-ENDPOINT）"
        ),
        "scope_note": "M2 双本地进程互操作已验证（官方SDK uvicorn 子进程+客户端合同测试）；跨外部银行对端属 M4 生产集成",
    }


@router.get("/api/skills")
def list_skills(request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "analysis:read")
    skills = []
    for s in SKILLS:
        loaded = skill_paths.skill_md_in(SKILLS_DIR, s["name"]).exists()
        skills.append({**s, "skill_md_present": loaded})
    return {"skills": skills, "count": len(skills), "skills_dir": str(SKILLS_DIR)}


def _parse_frontmatter(text: str) -> dict:
    """解析 SKILL.md YAML frontmatter（兼容入口，实现收敛到 skill_contract）。"""
    return skill_contract.parse_frontmatter(text)


@router.get("/api/skills/verify")
def verify_skills(request: Request) -> dict:
    """Skill 本地生命周期验证（REQ-0083）：14 个 SKILL.md 契约校验。

    检查：文件存在、frontmatter 可解析、name/description/version/owner 齐全、
    name 与注册表一致，以及 L2 机器契约——``requires.tools`` 必须能被宿主的
    逻辑工具 provider 解析（agent/tool_catalog.py），``requires.engines`` 的版本
    必须与引擎 ``ENGINE_VERSION`` 真值一致。缺字段/漂移逐项报告；加载回退控制
    见 skill_contract.FALLBACK_POLICY（缺文件时回退注册表 desc，不热替换已冻结
    Run 的 Skill 版本）。
    """
    principal = current_principal(request)
    check_permission(principal, "analysis:read")
    return skill_contract.verify_all(SKILLS_DIR, SKILLS)


class AgentStateMigrationRequest(BaseModel):
    task_id: str


@router.post("/api/agent/state/migrate-legacy")
async def migrate_legacy_agent_state(body: AgentStateMigrationRequest, request: Request) -> dict:
    """FEAT-20261028-50 S6（R35 §4）：存量随机 Agent ID 状态键迁移（admin 显式触发）。

    修复上线前的 waiting 任务在同一会话可能存在随机 UUID 的 agent 状态键。
    规则（不凭"最新/第一条"随意选）：目标稳定键已存在幂等跳过；恰一
    个历史键绑定迁移；多个历史键标 needs_evidence 待补证（返回候选键
    审计），不自动迁移。
    """
    principal = current_principal(request)
    check_permission(principal, "user:admin")
    from ..agent.runtime import ensure_persistent_checkpointer, migrate_legacy_agent_state_keys

    ensure_persistent_checkpointer()
    with db_session() as s:
        row = s.get(AgentTaskRow, body.task_id)
        if row is None:
            raise NotFoundError(f"任务 {body.task_id} 不存在")
    result = await migrate_legacy_agent_state_keys(body.task_id)
    return {"task_id": body.task_id, **result}
