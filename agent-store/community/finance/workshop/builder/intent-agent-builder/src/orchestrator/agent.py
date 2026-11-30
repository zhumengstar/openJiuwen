"""可装配业务实例（FEAT-004 接入决策循环：空壳 worker 执行体在决策引擎装配后被替换）。

FEAT-001 交付装配行为：AgentApp 与 A2A 服务端共享同一个本实例；instance_token 与
probe_log 是装配探针，用于验证"同一实例"与"调用到达业务实例"。

调用边界（L1 已登记差异）：对外入口是 AgentApp ``/query``（SSE，面向 WebUI 后端），
空壳编排执行在该入口真实运行并响应断连取消；A2A 服务端仅供契约一致性验证，
0.1.1 编排入口不接受其它 Agent 经 A2A 调用。

可信 Builder Context 消费（Runtime FEAT-002 契约）：会话工作区由受信调用方随每次
调用提供（AgentApp 经 ``QueryRequest.space_id``、A2A 经 ``message.metadata`` 合并进
载荷的 ``workspace_root``，两处形状均已按 site-packages 源码核验），经
``receive_builder_context`` 校验后原样使用；Agent 不按 Session 自造目录、不创建
工作区，缺失或不存在一律显式拒绝。

Session 状态（FEAT-002）：每次 query 进入时先创建或装载全量 Session 模型
（``session/state.py``，L1 §3.3 字段），经 ``session/context.py`` 组装本轮工作
上下文并在三个时点写回（本轮结束/等待输入/取消：会话状态、停止位置、待答问题）；
写回前经 ``session/compaction.py`` 超阈值确定性压缩，持久化必经
``SessionStateStore.save`` 的统一纪律入口，其规范化结果原子替换内存缓存——
规范化后的模型是后续唯一有效状态（内存与持久化一致，凭据/绝对路径不留存内存）。同一 Session 的"装载 + 修改 + 持久化"
在按 Session 粒度的互斥临界区内完成（边界由 ``SessionLifecycle.session_critical_section``
持有，清理通知处理共用同一把锁），并发调用不会以过期副本覆盖持久化状态；锁表随
Session 生灭（清理后回收），不同 Session 互不阻塞。清理在临界区同步段内
（任何可等待 I/O 之前）原子弹出内存并推进清理代际；在途请求的后续保存检测
到代际推进即丢弃写入并如实记录，绝不把已清理的 Session 复活成空状态 +
artifact，临界区退出时内存与持久化一致。崩溃/断连后恢复到最近写回点。

安全约束：凭据只从 CredentialVault 取用，永不进入 Agent Message 与日志；
Session State 只保存小型结构化状态与工作区相对路径；宿主工作区绝对路径不进入
公共消息、日志或报告。

FEAT-003 编排通信接线（编排决策本身仍属 FEAT-004）：通信层
（``orchestrator/a2a/``）经 ``dispatch_downstream`` 对决策层暴露结构化下游
调用——独立 taskId、contextId=Builder Session、结构化产物校验转交、五态
如实映射、进度包装（阶段+Agent+状态）经 /query SSE 透传（不节流）；下游
INPUT_REQUIRED 反问经 ``forward_clarification`` 走时点二正式入口（待答问题 +
答轮路由表随三时点写回持久化，重启可恢复）；用户答轮（同 Session 后续 query）
按路由表续答原 A2A Task，路由缺失显式报错不冒充续答；本轮取消（断连信号）
级联：停止派发新请求、A2A 原生取消在途下游 Task、通知运行控制停止本 Session
的 Run 实例。运行控制经 ``RunControlBridge`` 进程内宿主 Runtime
``RunController``（行为确认①）。

FEAT-004 决策循环接线：装配决策引擎（``decision_engine`` 注入——规则/脚本引擎
只作为离线测试替身经此注入——或 ``config.decision.engine = llm`` 声明；
缺省未装配时保留就绪回显空壳，既有装配/取消契约不回退）后，/query 的
非答轮执行体由空壳切换为
``decision/loop.py`` 的编排循环——每轮从写回后的 Session 组装深度只读工作
上下文，决策引擎输出结构化 NextAction，经 FEAT-003 执行入口执行并写回，
直到结束/等待输入/取消/预算耗尽；Evaluation 三态结论从报告内容读取，
FAILED 按归因类别重路由修正并重新评估，达标/耗尽/无法判定如实终止；
用户可在任务开始时经消息 metadata 覆盖修正预算（非法值显式拒绝）。
"""

from __future__ import annotations

import asyncio
import logging
import uuid
from collections.abc import AsyncIterator
from contextlib import aclosing
from pathlib import Path
from typing import Any

from finance_builder_base.contracts import (
    ErrorDetail,
    ResourceKind,
    ResourceRef,
    sanitize_public_text,
)
from finance_builder_base.runtime import resolve_workspace_path

from deployment.context.adapter import (
    TRUSTED_SOURCE_ORCHESTRATOR,
    TRUSTED_SOURCE_WEBUI_BACKEND,
)
from deployment.runner import StopReason
from orchestrator.a2a.clarify import (
    ClarifyRoutingError,
    forward_clarification,
    questions_from_event,
    resolve_answer_route,
)
from orchestrator.a2a.client import (
    SPECIALIST_AGENT_ATTRS,
    DownstreamCallFailedError,
    DownstreamError,
    DownstreamEvent,
    DownstreamState,
    SpecialistA2AClient,
    require_structured_result,
    validate_material_refs,
)
from orchestrator.a2a.progress import (
    ProgressEvent,
    to_query_chunk,
)
from orchestrator.a2a.run_control import RunControlBridge
from orchestrator.config import (
    ConfigError,
    CredentialVault,
    OrchestratorDeploymentConfig,
)
from orchestrator.decision.engine import DecisionEngine
from orchestrator.decision.loop import (
    BudgetOverrideError,
    RetainedEvaluationRun,
    process_evaluation_terminal,
    run_decision_loop,
    validate_budget_override,
)
from orchestrator.session.checkpointer import SessionStateStore
from orchestrator.session.compaction import compact_session_history
from orchestrator.session.context import (
    begin_turn,
    cancel_turn,
    finish_turn,
    pause_for_input,
)
from orchestrator.session.lifecycle import SessionLifecycle
from orchestrator.session.state import (
    AGENT_ID_EVALUATION,
    MAX_RECENT_AGENT_RESULTS,
    AgentResultSummary,
    ClarifyRoute,
    EvaluationAttribution,
    PendingQuestion,
    SessionState,
)

logger = logging.getLogger(__name__)

READY_TEXT = "Orchestrator 已装配并就绪；编排业务能力将在后续版本提供。"
A2A_USAGE_NOTE = "A2A 服务端仅供契约一致性验证，0.1.1 编排入口不接受其它 Agent 调用。"
SHELL_PROGRESS_PATH = "orchestration/shell-progress.txt"


class DispatchSuppressedError(RuntimeError):
    """本轮已取消：停止派发新的专业 Agent 请求（L1 §6 取消语义）。"""


class OrchestratorAgent:
    """Orchestrator 可装配业务实例（空壳实现）。"""

    def __init__(
        self,
        *,
        config: OrchestratorDeploymentConfig,
        credentials: CredentialVault,
        state_store: SessionStateStore,
        lifecycle: SessionLifecycle,
        sessions: dict[str, SessionState],
        execution_steps: int = 2,
        step_delay_seconds: float = 0.0,
        downstream_client: SpecialistA2AClient | None = None,
        run_control: RunControlBridge | None = None,
        decision_engine: DecisionEngine | None = None,
    ) -> None:
        self.config = config
        self.credentials = credentials
        self.state_store = state_store
        self.lifecycle = lifecycle
        self.sessions = sessions
        # 空壳执行的步数/步延时：装配测试用它制造可取消的执行窗口。
        self.execution_steps = execution_steps
        self.step_delay_seconds = step_delay_seconds
        self.instance_token = uuid.uuid4().hex
        self.probe_log: list[dict[str, str]] = []
        self.executions: dict[str, dict[str, Any]] = {}
        # FEAT-003 编排通信：下游 A2A 客户端与进程内宿主运行控制（装配期不触网，
        # 客户端在首次调用时探活装配）。
        self.downstream_client = downstream_client or SpecialistA2AClient.from_config(config)
        self.run_control = run_control or RunControlBridge(state_root=config.persistence.state_root)
        # 在途下游调用登记（按 Session）：取消级联据此取消在途 Task。
        self.active_downstream: dict[str, dict[str, str]] = {}
        # FEAT-004 保留的 Evaluation Run 关联（按 Session）：Evaluation 反问
        # （WAITING_INPUT）时保留待测实例并登记关联（句柄 + 待测产物 + Run 标识）；
        # 续答终态/Session 清理时停止（取消级联经 stop_runs_for_session 覆盖已
        # 登记句柄，登记随之移除）。登记/摘除都在该 Session 临界区内并复检代际
        # （Major 2 修复：清理与登记不交错）。内存态：进程重启后关联与
        # RunController 句柄一同失效，停止请求对未知句柄如实返回 False。
        self.evaluation_run_handles: dict[str, RetainedEvaluationRun] = {}
        # FEAT-004 决策引擎：显式注入优先（规则/脚本引擎只作为离线测试替身
        # 经此注入）；否则按部署配置段声明装配（llm=openjiuwen LLM 引擎，
        # 构造期不触网）；未配置保留就绪回显空壳执行体（既有装配/取消契约不回退）。
        if decision_engine is not None:
            self.decision_engine: DecisionEngine | None = decision_engine
        elif config.decision.engine == "llm":
            from orchestrator.decision.llm import build_llm_decision_engine

            try:
                self.decision_engine = build_llm_decision_engine(config.decision, credentials)
            except ValueError as exc:
                raise ConfigError(
                    ErrorDetail(
                        code="orchestrator.decision_engine_config_invalid",
                        message="decision llm engine configuration is incomplete",
                    )
                ) from exc
        else:
            self.decision_engine = None
        # 答轮 worker 任务的强引用表（事件循环对 Task 只弱引用：无强引用时
        # 断连后生成器被关闭，worker 会被 GC 回收，级联与写回随之丢失）。
        self._background_workers: set[asyncio.Task] = set()
        # 按 Session 粒度的互斥临界区由 SessionLifecycle 持有
        # （session_critical_section）：请求状态写入与清理通知共用同一边界。

    # ------------------------------------------------------------------ 探针

    def _probe(self, entry: str) -> None:
        self.probe_log.append({"entry": entry, "instance_token": self.instance_token})

    # ---------------------------------------------------------- Session 状态

    @staticmethod
    def _session_key(session_id: str | None, fallback: str) -> str:
        return session_id or fallback

    async def ensure_session_state(self, session_key: str) -> SessionState:
        """返回该 Session 的内存状态；首次进入正常入口时自动装载持久化状态。

        调用方必须持有该 Session 的临界区（``lifecycle.session_critical_section``）。
        进程重启后内存为空：先从持久化存储按 Builder Session 关联恢复（全量模型
        校验/显式迁移在 ``SessionStateStore.load`` 内完成），不存在才创建全新
        Session；状态损坏或版本不兼容时 ``load`` 显式报错，不静默创建空上下文
        伪装恢复成功。
        """
        state = self.sessions.get(session_key)
        if state is None:
            persisted = await self.state_store.load(session_key)
            state = persisted if persisted is not None else SessionState(session_id=session_key)
            if persisted is None:
                # 全新 Session 的系统默认预算取自部署配置决策段（FEAT-004）。
                state.correction_budget.system_default = self.config.decision.default_correction_budget
            self.sessions[session_key] = state
        return state

    @staticmethod
    def _editable_copy(state: SessionState) -> SessionState:
        """copy-on-write 候选：深拷贝当前状态供本轮修改。

        所有写回路径只在深拷贝候选上更新/压缩/规整，**持久化成功后**才原子
        替换缓存；纪律校验或存储写入失败时缓存保持原已提交状态（内容、状态
        字段、持久化值均不变化）。
        """
        return state.model_copy(deep=True)

    async def _begin_turn(self, session_key: str, query: str) -> int:
        """本轮开始：装载 Session、登记 query 并持久化，在同一临界区内完成。

        返回本请求捕获的清理代际：捕获与本轮开始保存在同一临界区内（清理通知
        无法插入其间），之后的清理必然推进代际，在途请求的后续保存据此识别
        "Session 已被清理"。copy-on-write：候选状态持久化成功后，其规范化模型
        原子替换内存缓存——统一纪律入口的结果是后续唯一有效状态（内存与持久化
        一致）；写回失败时缓存保持原已提交状态。
        """
        async with self.lifecycle.session_critical_section(session_key):
            state = await self.ensure_session_state(session_key)
            candidate = self._editable_copy(state)
            begin_turn(candidate, query)
            compact_session_history(candidate, self.config.compaction)
            generation = self.lifecycle.session_generation(session_key)
            self.sessions[session_key] = await self.state_store.save(session_key, candidate)
            return generation

    async def write_back_turn_end(
        self,
        session_key: str,
        session_generation: int,
        *,
        cancelled: bool,
        reply: str = "",
        at_step: str | None = None,
    ) -> bool:
        """时点写回（本轮结束/取消）：代际复检通过后更新状态并持久化。

        清理通知若插在本在途请求的开始保存与结束写回之间，代际已推进：
        本轮写回被丢弃（返回 False），绝不把已清理的 Session 复活成空状态。
        copy-on-write：持久化成功才以规范化模型原子替换内存缓存；失败时
        缓存保持原已提交状态。
        """
        async with self.lifecycle.session_critical_section(session_key):
            if self.lifecycle.session_generation(session_key) != session_generation:
                return False
            state = await self.ensure_session_state(session_key)
            candidate = self._editable_copy(state)
            if cancelled:
                cancel_turn(candidate, at_step=at_step)
            else:
                finish_turn(candidate, reply)
            compact_session_history(candidate, self.config.compaction)
            self.sessions[session_key] = await self.state_store.save(session_key, candidate)
            return True

    async def request_user_input(
        self,
        session_key: str,
        questions: list[PendingQuestion],
        *,
        at_step: str | None = None,
        expected_generation: int | None = None,
        routes: list[ClarifyRoute] | None = None,
    ) -> bool:
        """时点二·等待输入的正式写回入口（与结束/取消同等级链路）。

        在按 Session 临界区内于 copy-on-write 候选上登记待答问题、超阈值压缩、
        经统一纪律入口持久化，成功后以规范化模型原子替换内存缓存（失败时缓存
        保持原已提交状态）。``expected_generation`` 供在途请求复检清理代际：
        代际已推进（Session 已清理）时写回被丢弃并返回 False；缺省为独立调用
        （不携带在途代际）。反问决策本身属 FEAT-004。

        ``routes``（FEAT-003）：下游反问的答轮路由表条目，与待答问题在同一
        次纪律化写回中持久化（行为确认②），重启后答轮仍可路由回原 A2A Task。
        """
        async with self.lifecycle.session_critical_section(session_key):
            if (
                expected_generation is not None
                and self.lifecycle.session_generation(session_key) != expected_generation
            ):
                return False
            state = await self.ensure_session_state(session_key)
            candidate = self._editable_copy(state)
            if routes:
                replacement_groups: set[tuple[str, str, str]] = set()
                for route in routes:
                    replacement_groups.add((route.agent_id, route.task_id, route.context_id))
                retained_routes: list[ClarifyRoute] = []
                for route in candidate.clarify_routes:
                    route_group = (route.agent_id, route.task_id, route.context_id)
                    if route_group not in replacement_groups:
                        retained_routes.append(route)
                candidate.clarify_routes = retained_routes
            pause_for_input(candidate, questions, at_step=at_step)
            if routes:
                candidate.clarify_routes = [*candidate.clarify_routes, *routes]
            compact_session_history(candidate, self.config.compaction)
            self.sessions[session_key] = await self.state_store.save(session_key, candidate)
            return True

    async def restore_session(self, session_key: str) -> SessionState:
        """按 Builder Session 关联恢复；失败显式报错，不伪装成功。"""
        async with self.lifecycle.session_critical_section(session_key):
            state = await self.state_store.restore_or_raise(session_key)
            self.sessions[session_key] = state
            return state

    # ------------------------------------------------- FEAT-004 决策写回

    async def retain_evaluation_run(
        self,
        session_key: str,
        record: RetainedEvaluationRun,
        *,
        expected_generation: int,
    ) -> bool:
        """登记保留的 Evaluation Run 关联（反问待答期间实例保持存活）。

        Major 2 修复：登记与反问路由写入共享同一代际复检——在本 Session 临界
        区内复检 ``expected_generation``，代际已推进（清理插在反问写入与登记
        之间）即拒绝登记并返回 False，调用方就地停止该句柄实例，绝不残留
        "Session 已清但句柄与待测进程存活"的状态。登记成功返回 True；答轮终态
        （``release_evaluation_run``）、Session 清理（``clear_session``）负责
        停止；取消级联经 ``stop_runs_for_session`` 覆盖后由
        ``discard_evaluation_run`` 移除登记，保证每个 Run 恰好清理一次。
        """
        async with self.lifecycle.session_critical_section(session_key):
            if self.lifecycle.session_generation(session_key) != expected_generation:
                return False
            self.evaluation_run_handles[session_key] = record
            return True

    async def release_evaluation_run(self, session_key: str, *, reason: StopReason) -> bool:
        """停止并移除本 Session 保留的 Evaluation Run 实例（恰好一次）。

        摘除关联在该 Session 临界区内原子完成（与清理通知同一把锁，不交错），
        停止 I/O 在临界区外执行。无登记（未保留或重启后关联已失效）返回
        False，不伪装清理成功；bridge 对未知/已停句柄同样如实返回 False。
        """
        async with self.lifecycle.session_critical_section(session_key):
            record = self.evaluation_run_handles.pop(session_key, None)
        if record is None:
            return False
        return await self.run_control.stop_run(record.handle_id, reason=reason)

    async def discard_evaluation_run(self, session_key: str) -> None:
        """移除登记但不停止：取消级联（stop_runs_for_session）已覆盖该句柄。

        摘除同样在 Session 临界区内完成（与登记/清理不交错）。
        """
        async with self.lifecycle.session_critical_section(session_key):
            self.evaluation_run_handles.pop(session_key, None)

    async def write_back_evaluation_outcome(
        self,
        session_key: str,
        session_generation: int,
        *,
        attribution: EvaluationAttribution | None = None,
        best_candidate: ResourceRef | None = None,
        consume_round: bool = False,
    ) -> bool:
        """评估结果与预算消耗的写回入口（临界区 + 代际复检 + 纪律入口）。

        决策循环只经本入口更新 Evaluation 归因、最佳候选产物引用与已用轮次
        （FEAT-002 字段只消费不演进）；代际已推进（Session 已清理）时丢弃并
        返回 False，绝不复活已清理 Session。
        """
        async with self.lifecycle.session_critical_section(session_key):
            if self.lifecycle.session_generation(session_key) != session_generation:
                return False
            state = await self.ensure_session_state(session_key)
            candidate = self._editable_copy(state)
            if attribution is not None:
                candidate.evaluation_attribution = attribution
            if best_candidate is not None:
                candidate.best_candidate_artifact = best_candidate
            if consume_round:
                candidate.correction_budget.used_rounds += 1
            compact_session_history(candidate, self.config.compaction)
            self.sessions[session_key] = await self.state_store.save(session_key, candidate)
            return True

    async def apply_budget_override(
        self,
        session_key: str,
        session_generation: int,
        value: int,
    ) -> bool:
        """任务开始时的用户预算覆盖写回（US-004 / VER-004）。

        仅任务开始时接受覆盖：已有已用轮次或 Evaluation 归因（修正闭环已
        启动）时显式拒绝（``BudgetOverrideError``），不静默改预算。覆盖值
        随 Session 持久化，后续轮次沿用。代际已推进时丢弃并返回 False。
        """
        async with self.lifecycle.session_critical_section(session_key):
            if self.lifecycle.session_generation(session_key) != session_generation:
                return False
            state = await self.ensure_session_state(session_key)
            if state.correction_budget.used_rounds > 0 or state.evaluation_attribution is not None:
                raise BudgetOverrideError(
                    ErrorDetail(
                        code="orchestrator.budget_override_not_at_start",
                        message="correction budget override is only accepted at "
                        "task start (a correction loop is already underway)",
                        field="correction_budget_override",
                    )
                )
            candidate = self._editable_copy(state)
            candidate.correction_budget.user_override = value
            compact_session_history(candidate, self.config.compaction)
            self.sessions[session_key] = await self.state_store.save(session_key, candidate)
            return True

    # ------------------------------------------------- FEAT-003 下游调用

    @staticmethod
    def _discard_clarification_group(candidate: SessionState, route: ClarifyRoute) -> None:
        """清除与 ``route`` 共用同一 A2A Task 的全部待答问题和路由。"""
        route_group = (route.agent_id, route.task_id, route.context_id)
        group_question_ids: set[str] = set()
        for item in candidate.clarify_routes:
            item_group = (item.agent_id, item.task_id, item.context_id)
            if item_group == route_group:
                group_question_ids.add(item.question_id)
        retained_questions: list[PendingQuestion] = []
        for question in candidate.pending_questions:
            if question.question_id not in group_question_ids:
                retained_questions.append(question)
        candidate.pending_questions = retained_questions
        candidate.clarify_routes = [
            item for item in candidate.clarify_routes if item.question_id not in group_question_ids
        ]

    async def write_back_answered(
        self,
        session_key: str,
        session_generation: int,
        *,
        route: ClarifyRoute,
        reply: str,
    ) -> bool:
        """答轮完成写回：本轮结束 + 清除原 A2A Task 的整组反问路由。"""
        async with self.lifecycle.session_critical_section(session_key):
            if self.lifecycle.session_generation(session_key) != session_generation:
                return False
            state = await self.ensure_session_state(session_key)
            candidate = self._editable_copy(state)
            finish_turn(candidate, reply)
            self._discard_clarification_group(candidate, route)
            compact_session_history(candidate, self.config.compaction)
            self.sessions[session_key] = await self.state_store.save(session_key, candidate)
            return True

    async def _discard_answered_question(
        self,
        session_key: str,
        session_generation: int,
        *,
        route: ClarifyRoute,
    ) -> bool:
        """清除原 A2A Task 的整组反问，保留后续 Agent 刚写入的等待状态。"""
        async with self.lifecycle.session_critical_section(session_key):
            if self.lifecycle.session_generation(session_key) != session_generation:
                return False
            state = await self.ensure_session_state(session_key)
            candidate = self._editable_copy(state)
            self._discard_clarification_group(candidate, route)
            compact_session_history(candidate, self.config.compaction)
            self.sessions[session_key] = await self.state_store.save(session_key, candidate)
            return True

    async def _record_downstream_result(
        self,
        session_key: str,
        session_generation: int,
        *,
        agent_id: str,
        event: DownstreamEvent,
    ) -> bool:
        """下游结构化结果引用写入 Session（临界区 + 代际复检 + 纪律入口）。

        引用挂到对应专业 Agent 的结果槽位并登记产物引用；代际已推进
        （Session 已清理）时丢弃并返回 False，绝不复活已清理 Session。
        """
        refs = event.handover.refs
        if not refs:
            return True
        slot_attr = SPECIALIST_AGENT_ATTRS.get(agent_id)
        if slot_attr is None:
            return True
        async with self.lifecycle.session_critical_section(session_key):
            if self.lifecycle.session_generation(session_key) != session_generation:
                return False
            state = await self.ensure_session_state(session_key)
            candidate = self._editable_copy(state)
            slot = getattr(candidate.agent_result_refs, slot_attr)
            setattr(candidate.agent_result_refs, slot_attr, [*slot, *refs])
            artifact_refs = list(candidate.artifact_refs)
            for ref in refs:
                if ref not in artifact_refs:
                    artifact_refs.append(ref)
            candidate.artifact_refs = artifact_refs
            compact_session_history(candidate, self.config.compaction)
            self.sessions[session_key] = await self.state_store.save(session_key, candidate)
            return True

    async def record_downstream_summary(
        self,
        session_key: str,
        session_generation: int,
        *,
        summary: AgentResultSummary,
    ) -> bool:
        """Persist a bounded professional result for the next user turn."""

        async with self.lifecycle.session_critical_section(session_key):
            if self.lifecycle.session_generation(session_key) != session_generation:
                return False
            state = await self.ensure_session_state(session_key)
            candidate = self._editable_copy(state)
            candidate.recent_agent_results = [
                *candidate.recent_agent_results,
                summary,
            ][-MAX_RECENT_AGENT_RESULTS:]
            compact_session_history(candidate, self.config.compaction)
            self.sessions[session_key] = await self.state_store.save(session_key, candidate)
            return True

    async def register_provided_materials(
        self,
        session_key: str,
        session_generation: int,
        material_refs: Any,
    ) -> bool:
        """用户已提供材料登记进 Session（临界区 + 代际复检 + 纪律入口）。

        材料随派发提供即视为"已提供材料"（L1 §3.3 Session 内容），登记后
        答轮续答与评测任务组装（``assemble_evaluation_task`` 的用户材料
        来源）都能从 Session 恢复，不依赖单次调用的瞬时参数。代际已推进
        时丢弃并返回 False。
        """
        try:
            refs = validate_material_refs(material_refs)
        except (ValueError, DownstreamError):
            return True
        if not refs:
            return True
        async with self.lifecycle.session_critical_section(session_key):
            if self.lifecycle.session_generation(session_key) != session_generation:
                return False
            state = await self.ensure_session_state(session_key)
            candidate = self._editable_copy(state)
            # 来源过滤（评审复审意见）：已登记的派生产物（结果槽位/产物引用）
            # 不是用户提供材料——LLM 普通调用也可能转交既有产物引用，按来源
            # 排除，不依赖调用方路径判断。
            derived = {(ref.kind.value, ref.locator) for ref in candidate.artifact_refs}
            refs_by_slot = candidate.agent_result_refs
            for slot_refs in (
                refs_by_slot.intent_ingestion,
                refs_by_slot.data_factory,
                refs_by_slot.intent_agent_developer,
                refs_by_slot.evaluation,
            ):
                derived.update((ref.kind.value, ref.locator) for ref in slot_refs)
            merged = list(candidate.material_refs)
            for ref in refs:
                if (ref.kind.value, ref.locator) in derived:
                    continue
                if ref not in merged:
                    merged.append(ref)
            candidate.material_refs = merged
            compact_session_history(candidate, self.config.compaction)
            self.sessions[session_key] = await self.state_store.save(session_key, candidate)
            return True

    async def _run_downstream_call(
        self,
        *,
        session_key: str,
        agent_id: str,
        stage: str,
        outcome: dict[str, Any],
        cancel_event: asyncio.Event | None = None,
        heartbeat_seconds: float = 1.0,
        **call_kwargs: Any,
    ) -> AsyncIterator[ProgressEvent]:
        """一次下游流式调用：逐事件产出包装后的进度（如实透传、不节流）。

        在途调用登记在 ``active_downstream``（取消级联的取消目标）；终态
        事件写入 ``outcome["event"]``（流提前结束时为 None）。取消信号与
        下游事件竞速：下游静默挂起时取消也能即时生效（``outcome["cancelled"]``
        置位），随后由调用方执行取消级联。等待超过 ``heartbeat_seconds`` 无
        下游事件时产出本地心跳进度（working/空文本，非下游事件、不节流）——
        /query 端点按块检测断连（0.1.0 源码核验），静默挂起时没有心跳就
        永远观察不到断连取消信号。
        """
        self.active_downstream[session_key] = {
            "agent_id": agent_id,
            "task_id": str(call_kwargs.get("task_id") or ""),
        }
        try:
            notes: list[str] = []
            refs: list[Any] = []
            data_parts: list[dict[str, Any]] = []
            terminal: DownstreamEvent | None = None
            stream = self.downstream_client.stream_call(agent_id, session_id=session_key, **call_kwargs)
            async with aclosing(stream):
                get_next = asyncio.ensure_future(stream.__anext__())
                cancel_waiter = asyncio.ensure_future(cancel_event.wait()) if cancel_event is not None else None
                try:
                    while True:
                        if cancel_event is not None and cancel_event.is_set():
                            outcome["cancelled"] = True
                            return
                        waiters: set[asyncio.Task] = {get_next}
                        if cancel_waiter is not None:
                            waiters.add(cancel_waiter)
                        done, _pending = await asyncio.wait(
                            waiters,
                            return_when=asyncio.FIRST_COMPLETED,
                            timeout=heartbeat_seconds,
                        )
                        if cancel_event is not None and cancel_event.is_set():
                            # 取消优先于在途事件：放弃读取，调用方级联取消。
                            outcome["cancelled"] = True
                            return
                        if not done:
                            # 本地心跳：给 /query 端点写入机会以检测断连。
                            yield ProgressEvent(
                                stage=stage,
                                agent_id=agent_id,
                                state=DownstreamState.WORKING,
                                task_id=self.active_downstream.get(session_key, {}).get("task_id", ""),
                                text="",
                            )
                            continue
                        try:
                            event = get_next.result()
                        except StopAsyncIteration:
                            break
                        get_next = asyncio.ensure_future(stream.__anext__())
                        if event.task_id:
                            self.active_downstream[session_key]["task_id"] = event.task_id
                            outcome["task_id"] = event.task_id
                        if event.text:
                            notes.append(event.text)
                        refs = [*refs, *event.handover.refs]
                        data_parts = [*data_parts, *event.handover.data_parts]
                        yield ProgressEvent(
                            stage=stage,
                            agent_id=event.agent_id,
                            state=event.state,
                            task_id=event.task_id,
                            text=event.text,
                        )
                        # 续答原 Task 时服务端先回显当前状态（1.0.0 核验：续答流
                        # 首个事件是存量 Task 的 waiting-input 快照），不能据首个
                        # final 事件提前收口——终态以流结束前的最后一个非"工作中"
                        # 事件为准。
                        if event.state is not DownstreamState.WORKING:
                            terminal = event
                finally:
                    if cancel_waiter is not None:
                        cancel_waiter.cancel()
                    if not get_next.done():
                        # 取消在途读取后必须等其收尾：否则 aclosing 退出时
                        # aclose 撞上仍在运行的流（"already running"），
                        # 取消级联路径被异常截断。
                        get_next.cancel()
                        try:
                            await get_next
                        except (asyncio.CancelledError, Exception):  # noqa: BLE001
                            pass
            if terminal is not None:
                # 终态事件本身可能不携带文本/产物（它们随 artifact 更新事件
                # 先行到达）：终态聚合全流的结构化交接与用户可读摘录。
                merged = terminal.handover.model_copy(update={"refs": refs, "data_parts": data_parts})
                terminal = terminal.model_copy(
                    update={
                        "handover": merged,
                        "text": terminal.text or "\n".join(notes)[:500],
                    }
                )
                # 完成门禁（VER-001/005）：仅文本的 COMPLETED 不是结构化成功
                # 结果，抛出 IncompleteResultError（DownstreamError 子类），
                # 由调用方如实呈现，不记录/展示为成功。
                require_structured_result(terminal)
            outcome["event"] = terminal
        finally:
            self.active_downstream.pop(session_key, None)

    async def _cancel_downstream(
        self,
        session_key: str,
        *,
        agent_id: str = "",
        task_id: str = "",
    ) -> None:
        """取消级联（L1 §3.5）：A2A 原生取消在途下游 Task + 通知运行控制停止实例。

        在途登记（``active_downstream``）在流消费结束时即被回收，级联必须
        使用调用方捕获的 taskId/agent（续答场景即路由表中的原 taskId）。
        """
        active = self.active_downstream.get(session_key) or {}
        target_agent = agent_id or active.get("agent_id", "")
        target_task = task_id or active.get("task_id", "")
        if target_agent and target_task:
            await self.downstream_client.cancel_task(target_agent, target_task)
        await self.run_control.stop_runs_for_session(session_key, reason=StopReason.CANCELLED)

    async def dispatch_downstream(
        self,
        *,
        session_key: str,
        session_generation: int,
        agent_id: str,
        goal: str,
        material_refs: Any = (),
        stage: str = "",
        workspace_root: str | None = None,
        cancel_event: asyncio.Event | None = None,
        emit: Any = None,
        extra_metadata: dict[str, Any] | None = None,
        register_materials: bool = False,
    ) -> DownstreamEvent:
        """决策层（FEAT-004）的结构化下游调用入口：进度透出 + 反问转达 + 结果写回。

        - 本轮已取消时拒绝派发新请求（``DispatchSuppressedError``，L1 §6）；
        - 逐下游事件包装为进度并经 ``emit`` 透出（不节流）；取消信号到达即
          停止消费、级联取消在途 Task 并通知运行控制停止本 Session 实例，
          随后写回取消（时点三，代际复检）；
        - 终态 WAITING_INPUT：反问经 ``forward_clarification`` 走时点二正式
          入口（待答问题 + 路由表随 Session 持久化）；
        - 终态 COMPLETED：结构化结果引用写入 Session；FAILED 如实上抛
          ``DownstreamCallFailedError``（不伪装为业务成功）；
        - ``extra_metadata``（FEAT-004）：合并进 A2A 消息 metadata 的结构化
          转交信息（如 Evaluation 的 Run 标识与拉起入口），只进不出、不回显。
        """
        if cancel_event is not None and cancel_event.is_set():
            raise DispatchSuppressedError("turn already cancelled; no new downstream dispatch")
        # 用户材料登记只在用户材料派发路径开启（call_agent 分支传入
        # register_materials=True）；评测/修正派发的内部产物引用不登记为
        # 用户材料（Session 数据分工：material_refs 是用户提供材料）。
        if register_materials:
            registered = await self.register_provided_materials(session_key, session_generation, material_refs)
            if not registered:
                raise DispatchSuppressedError(
                    "session was cleared before material registration; downstream dispatch suppressed"
                )
        outcome: dict[str, Any] = {}
        cancelled = False
        stream = self._run_downstream_call(
            session_key=session_key,
            stage=stage,
            outcome=outcome,
            cancel_event=cancel_event,
            agent_id=agent_id,
            goal=goal,
            material_refs=material_refs,
            workspace_root=workspace_root,
            extra_metadata=extra_metadata,
        )
        async with aclosing(stream):
            async for progress in stream:
                if emit is not None:
                    emit(progress)
                if cancel_event is not None and cancel_event.is_set():
                    cancelled = True
                    break
        cancelled = cancelled or bool(outcome.get("cancelled"))
        if cancelled:
            await self._cancel_downstream(
                session_key,
                agent_id=agent_id,
                task_id=str(outcome.get("task_id") or ""),
            )
            await self.write_back_turn_end(session_key, session_generation, cancelled=True, at_step=stage or None)
            active_task = outcome.get("event")
            return DownstreamEvent(
                agent_id=agent_id,
                task_id=active_task.task_id if active_task else "",
                context_id=session_key,
                state=DownstreamState.CANCELLED,
                final=True,
            )
        terminal = outcome.get("event")
        if terminal is None:
            raise DownstreamError(
                ErrorDetail(
                    code="orchestrator.a2a_no_terminal_event",
                    message="downstream stream ended without a terminal event",
                )
            )
        if terminal.state is DownstreamState.FAILED:
            raise DownstreamCallFailedError(
                ErrorDetail(
                    code="orchestrator.a2a_task_failed",
                    message=terminal.text[:200] or "downstream task ended in a failed state",
                )
            )
        if terminal.state is DownstreamState.WAITING_INPUT:
            await forward_clarification(
                self,
                session_key,
                agent_id=agent_id,
                task_id=terminal.task_id,
                context_id=terminal.context_id or session_key,
                questions=questions_from_event(terminal),
                at_step=stage or None,
                expected_generation=session_generation,
            )
            return terminal
        if terminal.state is DownstreamState.CANCELLED:
            await self.run_control.stop_runs_for_session(session_key, reason=StopReason.CANCELLED)
            # 下游主动取消同样是取消终态：时点三取消写回（同代际复检链路），
            # 不得让 Session 停在"运行中"与返回的 CANCELLED 互相矛盾。
            await self.write_back_turn_end(session_key, session_generation, cancelled=True, at_step=stage or None)
            return terminal
        await self._record_downstream_result(session_key, session_generation, agent_id=agent_id, event=terminal)
        return terminal

    # ------------------------------------------------------------- 执行记录

    def executions_for_session(self, session_key: str) -> list[dict[str, Any]]:
        """该 Session 的全部执行记录（每次调用一条，互不复用）。"""
        return [execution for execution in self.executions.values() if execution.get("session") == session_key]

    # ------------------------------------------------------------- 执行体

    async def _run_shell_execution(
        self,
        *,
        session_key: str,
        session_root: Path,
        task_id: str,
        cancel_event: asyncio.Event,
        session_generation: int,
    ) -> AsyncIterator[str]:
        """空壳编排执行：写一份工作区进度文件后逐步推进，响应断连取消信号。

        取消即停止执行；已写入的工作区文件保留，不做任何清理。断连时
        openjiuwen /query 端点先 set cancel_event 再关闭流，finally 兜底
        保证执行记录如实反映"被停止"，即使生成器在 yield 处被关闭。
        执行记录按调用唯一定键、每次调用全新创建，跨轮与并发互不复用；
        进度文件写入调用方提供的受信工作区（原样使用，WorkspaceContext
        相对 locator 安全解析，防路径逃逸）；Agent 不创建会话工作区本身，
        只在工作区内写入产物相对路径。

        清理竞态防护（评审 Major 2）：``session_generation`` 是本在途请求在
        本轮开始临界区内捕获的清理代际；产物保存与结束写回前复检代际，清理
        通知若插在两次保存之间，本轮后续状态写入被丢弃并如实记录
        （``dropped_after_session_clear``），绝不把已清理的 Session 复活成
        空状态 + artifact。
        """
        progress_path = resolve_workspace_path(session_root, SHELL_PROGRESS_PATH, must_exist=False)
        progress_path.parent.mkdir(parents=True, exist_ok=True)
        progress_path.write_text(f"shell orchestration started for task {task_id}\n", encoding="utf-8")
        # 每次调用创建全新执行记录；不用 setdefault 复用上一轮/并发调用的记录。
        execution = self.executions[task_id] = {
            "started": True,
            "stopped_by_cancel": False,
            "completed": False,
            "dropped_after_session_clear": False,
            "session": session_key,
        }
        async with self.lifecycle.session_critical_section(session_key):
            if self.lifecycle.session_generation(session_key) != session_generation:
                # 清理通知插在本在途请求的开始保存与产物保存之间：Session 已
                # 被清理，本轮产物状态写入丢弃并记录，绝不重建空状态。
                execution["dropped_after_session_clear"] = True
            else:
                state = await self.ensure_session_state(session_key)
                artifact = ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=SHELL_PROGRESS_PATH)
                if artifact not in state.artifact_refs:
                    # copy-on-write：候选持久化成功后才原子替换缓存。
                    candidate = self._editable_copy(state)
                    candidate.artifact_refs = [*candidate.artifact_refs, artifact]
                    self.sessions[session_key] = await self.state_store.save(session_key, candidate)
        try:
            yield f"已写入工作区进度文件（相对路径 {SHELL_PROGRESS_PATH}）。"
            stopped = False
            for step in range(self.execution_steps):
                if cancel_event.is_set():
                    stopped = True
                    break
                try:
                    await asyncio.wait_for(cancel_event.wait(), timeout=self.step_delay_seconds)
                    stopped = True
                    break
                except TimeoutError:
                    pass
                yield f"执行步骤 {step + 1}/{self.execution_steps} 完成。"
            if stopped:
                # 时点三·取消写回：状态写回"已取消"并记录停止位置；已写入的
                # 工作区文件与历史保留。代际复检失败（Session 已清理）时丢弃。
                execution["stopped_by_cancel"] = True
                written = await self.write_back_turn_end(session_key, session_generation, cancelled=True)
                if not written:
                    execution["dropped_after_session_clear"] = True
                return
            execution["completed"] = True
            # 时点一·本轮结束写回：回复入历史，状态写回"等待用户输入"。
            written = await self.write_back_turn_end(
                session_key,
                session_generation,
                cancelled=False,
                reply=f"本轮执行完成（{self.execution_steps} 个步骤）。",
            )
            if not written:
                execution["dropped_after_session_clear"] = True
        except asyncio.CancelledError:
            # 执行任务被取消：执行停止，已写文件保留；会话状态保持最近写回点
            # （被取消的任务内不再可安全等待 I/O，崩溃恢复语义见 behavior ③）。
            execution["stopped_by_cancel"] = True
            raise
        finally:
            # 断连兜底：/query 端点已 set 取消事件但生成器在 yield 处被关闭时，
            # 执行记录也必须如实标记为被取消。
            if cancel_event.is_set():
                execution["stopped_by_cancel"] = True

    # ----------------------------------------------------- FEAT-004 决策轮

    async def _run_decision_turn(
        self,
        *,
        session_key: str,
        session_generation: int,
        query: str,
        workspace_root: Path,
        cancel_event: asyncio.Event,
        conversation_id: str,
        task_id: str,
    ) -> AsyncIterator[tuple[dict[str, Any], bool]]:
        """决策轮（FEAT-004）：编排循环在独立 worker 任务中运行，本生成器只转发。

        与答轮同一形态：断连时 /query 端点停止消费并关闭本生成器，取消级联与
        时点三写回由 worker 独立完成（强引用持有，不依赖本生成器收尾时机）。
        """
        queue: asyncio.Queue = asyncio.Queue()
        worker = asyncio.create_task(
            self._decision_turn_worker(
                queue=queue,
                session_key=session_key,
                session_generation=session_generation,
                query=query,
                workspace_root=workspace_root,
                cancel_event=cancel_event,
                conversation_id=conversation_id,
                task_id=task_id,
            )
        )
        self._background_workers.add(worker)
        worker.add_done_callback(self._background_workers.discard)
        try:
            while True:
                item = await queue.get()
                if item is None:  # worker 结束哨兵
                    break
                yield item
        finally:
            # 绝不因本生成器被关闭而取消 worker（同答轮：断连时取消级联与
            # 时点三写回必须独立完成）。
            pass

    async def _decision_turn_worker(
        self,
        *,
        queue: asyncio.Queue,
        session_key: str,
        session_generation: int,
        query: str,
        workspace_root: Path,
        cancel_event: asyncio.Event,
        conversation_id: str,
        task_id: str,
    ) -> None:
        """决策轮执行体：进度入队透传，终局如实呈现（不伪装成功/技术失败）。"""

        def _emit(progress: ProgressEvent) -> None:
            queue.put_nowait(
                (
                    to_query_chunk(
                        progress,
                        conversation_id=conversation_id,
                        instance_token=self.instance_token,
                    ),
                    False,
                )
            )

        try:
            outcome = await run_decision_loop(
                self,
                engine=self.decision_engine,
                session_key=session_key,
                session_generation=session_generation,
                query=query,
                workspace_root=workspace_root,
                cancel_event=cancel_event,
                emit=_emit,
                task_id=task_id,
            )
            result: dict[str, Any] = {
                "type": "result",
                "text": sanitize_public_text(outcome.reply),
                "conversation_id": conversation_id,
                "instance_token": self.instance_token,
                "stopped_by_disconnect": outcome.kind == "cancelled",
            }
            if outcome.kind == "waiting":
                result["waiting_input"] = True
            if outcome.error_code:
                result["downstream_error"] = outcome.error_code
            if outcome.passed is not None:
                result["evaluation_passed"] = outcome.passed
            queue.put_nowait((result, True))
        except Exception:  # noqa: BLE001 — 兜底：内部错误如实呈现，不伪装成功
            queue.put_nowait(
                (
                    {
                        "type": "result",
                        "text": "本轮编排未完成（内部错误）；已如实记录，可重试。",
                        "conversation_id": conversation_id,
                        "instance_token": self.instance_token,
                        "stopped_by_disconnect": False,
                        "downstream_error": "orchestrator.decision_loop_error",
                    },
                    True,
                )
            )
        finally:
            queue.put_nowait(None)  # 结束哨兵

    # ------------------------------------------------------- AgentApp 入口

    async def _run_answer_continuation(
        self,
        *,
        session_key: str,
        session_generation: int,
        question: PendingQuestion,
        route: ClarifyRoute,
        answer: str,
        workspace_root: Path,
        cancel_event: asyncio.Event,
        conversation_id: str,
        task_id: str,
        material_refs: tuple = (),
    ) -> AsyncIterator[tuple[dict[str, Any], bool]]:
        """用户答轮（US-002）：按路由表续答原 Agent 的同一 A2A Task。

        执行体在独立 worker 任务（``_answer_continuation_worker``）中运行，
        本生成器只转发其产出——断连时 /query 端点停止消费并关闭本生成器
        （0.1.0 核验：端点检测断连后 break 并 set cancel_event，asyncgen
        收尾时机由事件循环决定），取消级联与时点三写回由 worker 独立完成，
        不依赖本生成器的收尾时机（避免 aclose 竞态丢写回）。
        """
        queue: asyncio.Queue = asyncio.Queue()
        worker = asyncio.create_task(
            self._answer_continuation_worker(
                queue=queue,
                session_key=session_key,
                session_generation=session_generation,
                question=question,
                route=route,
                answer=answer,
                workspace_root=workspace_root,
                cancel_event=cancel_event,
                conversation_id=conversation_id,
                task_id=task_id,
                material_refs=material_refs,
            )
        )
        # 强引用持有：事件循环对 Task 只弱引用，断连后本生成器被关闭时
        # worker 必须存活以独立完成取消级联与时点三写回。
        self._background_workers.add(worker)
        worker.add_done_callback(self._background_workers.discard)
        try:
            while True:
                item = await queue.get()
                if item is None:  # worker 结束哨兵
                    break
                yield item
        finally:
            # 绝不因本生成器被关闭而取消 worker：断连时 uvicorn 可能先取消
            # 请求处理任务（CancelledError 经生成器链传播早于端点 set
            # cancel_event），此时取消 worker 会截断取消级联。worker 的退出
            # 只跟随下游流结束/取消信号竞速（heartbeat 内有界观察）；调用方
            # 放弃且永不取消的场景由下游请求超时兜底（有界）。
            pass

    async def _answer_continuation_worker(
        self,
        *,
        queue: asyncio.Queue,
        session_key: str,
        session_generation: int,
        question: PendingQuestion,
        route: ClarifyRoute,
        answer: str,
        workspace_root: Path,
        cancel_event: asyncio.Event,
        conversation_id: str,
        task_id: str,
        material_refs: tuple = (),
    ) -> None:
        """答轮续答执行体（独立任务）：进度入队、终态处理、取消级联与写回。

        断连取消级联：A2A 原生取消在途下游 Task + 通知运行控制停止本 Session
        的 Run 实例 + 时点三取消写回；再次反问经时点二正式入口转达；完成时
        清除已答问题与路由并写回本轮结束。下游失败如实呈现，不伪装为成功。
        """
        execution = self.executions[task_id] = {
            "started": True,
            "stopped_by_cancel": False,
            "completed": False,
            "dropped_after_session_clear": False,
            "session": session_key,
            "downstream_agent": route.agent_id,
            "downstream_task": route.task_id,
        }
        stage = "clarify-answer"

        def _chunk(payload: dict[str, Any], last: bool) -> tuple[dict[str, Any], bool]:
            payload["conversation_id"] = conversation_id
            payload["instance_token"] = self.instance_token
            return payload, last

        try:
            outcome: dict[str, Any] = {}
            stream = self._run_downstream_call(
                session_key=session_key,
                agent_id=route.agent_id,
                stage=stage,
                outcome=outcome,
                cancel_event=cancel_event,
                goal=answer,
                task_id=route.task_id,
                workspace_root=str(workspace_root),
                material_refs=material_refs,
            )
            try:
                async with aclosing(stream):
                    async for progress in stream:
                        queue.put_nowait(
                            _chunk(
                                to_query_chunk(
                                    progress,
                                    conversation_id=conversation_id,
                                    instance_token=self.instance_token,
                                ),
                                False,
                            )
                        )
                        if cancel_event.is_set():
                            break
            except DownstreamError as exc:
                # 下游失败（业务/技术/未就绪）如实呈现；问题与路由保留可重答。
                execution["downstream_error"] = exc.detail.code
                reply = f"下游 {route.agent_id} 续答未完成（{exc.detail.code}）；问题仍待回答，可重试。"
                # 续答失败终态：停止本 Session 保留的 Evaluation Run 实例（若有）。
                await self.release_evaluation_run(session_key, reason=StopReason.CALL_ERROR)
                await self.write_back_turn_end(session_key, session_generation, cancelled=False, reply=reply)
                queue.put_nowait(
                    _chunk(
                        {
                            "type": "result",
                            "text": sanitize_public_text(reply),
                            "stopped_by_disconnect": False,
                            "downstream_error": exc.detail.code,
                        },
                        True,
                    )
                )
                return

            if cancel_event.is_set() or outcome.get("cancelled"):
                # 取消级联：停止派发（已中断消费）、取消在途 Task、停止 Run 实例。
                execution["stopped_by_cancel"] = True
                await self._cancel_downstream(session_key, agent_id=route.agent_id, task_id=route.task_id)
                # 级联的 stop_runs_for_session 已覆盖保留的 Evaluation Run 句柄：
                # 只移除登记，不再重复停止（每个 Run 恰好清理一次）。
                await self.discard_evaluation_run(session_key)
                written = await self.write_back_turn_end(session_key, session_generation, cancelled=True, at_step=stage)
                if not written:
                    execution["dropped_after_session_clear"] = True
                queue.put_nowait(
                    _chunk(
                        {
                            "type": "result",
                            "text": "执行已按断连取消信号停止，已写入的工作区文件保留。",
                            "stopped_by_disconnect": True,
                        },
                        True,
                    )
                )
                return

            terminal = outcome.get("event")
            if terminal is None:
                reply = "下游响应中断（未到达终态）；问题仍待回答，可重试。"
                await self.release_evaluation_run(session_key, reason=StopReason.CALL_ERROR)
                await self.write_back_turn_end(session_key, session_generation, cancelled=False, reply=reply)
                queue.put_nowait(
                    _chunk(
                        {
                            "type": "result",
                            "text": reply,
                            "stopped_by_disconnect": False,
                            "downstream_error": "orchestrator.a2a_no_terminal_event",
                        },
                        True,
                    )
                )
                return
            if terminal.state is DownstreamState.WAITING_INPUT:
                # 再次反问：时点二正式入口转达（待答问题 + 新路由随 Session 持久化）。
                questions = questions_from_event(terminal)
                forwarded = await forward_clarification(
                    self,
                    session_key,
                    agent_id=route.agent_id,
                    task_id=terminal.task_id,
                    context_id=terminal.context_id or session_key,
                    questions=questions,
                    at_step=stage,
                    expected_generation=session_generation,
                )
                if not forwarded:
                    execution["dropped_after_session_clear"] = True
                text = "下游 Agent 请求补充信息：\n" + "\n".join(f"- {item}" for item in questions)
                queue.put_nowait(
                    _chunk(
                        {
                            "type": "result",
                            "text": sanitize_public_text(text),
                            "stopped_by_disconnect": False,
                            "waiting_input": True,
                        },
                        True,
                    )
                )
                return
            if terminal.state is DownstreamState.COMPLETED:
                await self._record_downstream_result(
                    session_key,
                    session_generation,
                    agent_id=route.agent_id,
                    event=terminal,
                )
                retained = self.evaluation_run_handles.get(session_key)
                if route.agent_id == AGENT_ID_EVALUATION and retained is not None:
                    # Evaluation 续答终态（决策循环拉起的 Run）：与首次调用共享
                    # 结论解析/写回/预算/重路由
                    # （decision.loop.process_evaluation_terminal），不当普通
                    # 专业 Agent 结果处理（Major 1 修复）。无保留关联（未循
                    # 决策循环拉起，或进程重启后内存态关联已失效）时按通用答轮
                    # 处理——如实呈现下游结果，不产出评测结论字段（已登记边界）。
                    await self._handle_evaluation_answer_terminal(
                        queue=queue,
                        session_key=session_key,
                        session_generation=session_generation,
                        question=question,
                        route=route,
                        terminal=terminal,
                        retained=retained,
                        answer=answer,
                        workspace_root=workspace_root,
                        cancel_event=cancel_event,
                        conversation_id=conversation_id,
                        task_id=task_id,
                        execution=execution,
                    )
                    return
                # 续答完成终态：停止本 Session 保留的 Evaluation Run 实例（若有）。
                await self.release_evaluation_run(session_key, reason=StopReason.COMPLETED)
                summary = terminal.text or "下游任务已完成。"
                locators = [ref.locator for ref in terminal.handover.refs]
                if locators:
                    summary = f"{summary} 产物引用：{', '.join(locators)}"
                written = await self.write_back_answered(
                    session_key,
                    session_generation,
                    route=route,
                    reply=summary,
                )
                if not written:
                    execution["dropped_after_session_clear"] = True
                execution["completed"] = True
                queue.put_nowait(
                    _chunk(
                        {
                            "type": "result",
                            "text": sanitize_public_text(summary),
                            "stopped_by_disconnect": False,
                        },
                        True,
                    )
                )
                return
            if terminal.state is DownstreamState.CANCELLED:
                execution["stopped_by_cancel"] = True
                await self.run_control.stop_runs_for_session(session_key, reason=StopReason.CANCELLED)
                # 级联已覆盖保留的 Evaluation Run 句柄：只移除登记，不重复停止。
                await self.discard_evaluation_run(session_key)
                await self.write_back_turn_end(session_key, session_generation, cancelled=True, at_step=stage)
                queue.put_nowait(
                    _chunk(
                        {
                            "type": "result",
                            "text": "下游任务已取消。",
                            "stopped_by_disconnect": True,
                        },
                        True,
                    )
                )
                return
            # FAILED：如实呈现，问题与路由保留可重答。
            reply = f"下游任务失败：{terminal.text[:200] or '未给出原因'}"
            await self.release_evaluation_run(session_key, reason=StopReason.CALL_ERROR)
            await self.write_back_turn_end(session_key, session_generation, cancelled=False, reply=reply)
            queue.put_nowait(
                _chunk(
                    {
                        "type": "result",
                        "text": sanitize_public_text(reply),
                        "stopped_by_disconnect": False,
                        "downstream_error": "orchestrator.a2a_task_failed",
                    },
                    True,
                )
            )
        except asyncio.CancelledError:
            # worker 被取消（非取消信号的异常放弃路径）：如实标记，不再等 I/O。
            execution["stopped_by_cancel"] = True
            raise
        except Exception:  # noqa: BLE001 — 兜底：内部错误如实呈现，不伪装成功
            # 运维可诊断性：该兜底此前吞掉全部异常且无日志，现场无法定位
            # （2026-08-27 真机走查：stop 后续答必现 continuation_error，日志零痕迹）。
            # traceback 仅供运维日志，不进入公共消息。
            logger.exception(
                "continuation worker failed session=%s route=%s stage=%s",
                session_key,
                route.agent_id,
                stage,
            )
            execution["downstream_error"] = "orchestrator.continuation_error"
            await self.release_evaluation_run(session_key, reason=StopReason.CALL_ERROR)
            queue.put_nowait(
                _chunk(
                    {
                        "type": "result",
                        "text": "续答执行未完成（内部错误）；问题仍待回答，可重试。",
                        "stopped_by_disconnect": False,
                        "downstream_error": "orchestrator.continuation_error",
                    },
                    True,
                )
            )
        finally:
            queue.put_nowait(None)  # 结束哨兵

    # -------------------------------------- FEAT-004 Evaluation 续答终态

    def _terminal_result_chunk(
        self,
        *,
        conversation_id: str,
        kind: str,
        reply: str,
        passed: bool | None,
        error_code: str,
    ) -> dict[str, Any]:
        """决策/评测终局的 /query 结果块（公共安全，如实标注结论与错误码）。"""
        result: dict[str, Any] = {
            "type": "result",
            "text": sanitize_public_text(reply),
            "conversation_id": conversation_id,
            "instance_token": self.instance_token,
            "stopped_by_disconnect": kind == "cancelled",
        }
        if kind == "waiting":
            result["waiting_input"] = True
        if error_code:
            result["downstream_error"] = error_code
        if passed is not None:
            result["evaluation_passed"] = passed
        return result

    async def _handle_evaluation_answer_terminal(
        self,
        *,
        queue: asyncio.Queue,
        session_key: str,
        session_generation: int,
        question: PendingQuestion,
        route: ClarifyRoute,
        terminal: Any,
        retained: RetainedEvaluationRun,
        answer: str,
        workspace_root: Path,
        cancel_event: asyncio.Event,
        conversation_id: str,
        task_id: str,
        execution: dict[str, Any],
    ) -> None:
        """Evaluation 续答的完成终态：与首次调用共享同一套评测规则（Major 1）。

        经 ``process_evaluation_terminal`` 做结论解析/写回/预算/重路由；
        ``finalize`` 为"清除已答问题并写回"。修正派发（correction-dispatched）
        后按首轮 FAILED 链路在同一答轮内继续决策循环（重新评估由决策引擎
        驱动）。实例停止恰好一次：修正路径由共享入口在派发前释放（Run 结束
        即停止）；其余终态在本方法释放；取消路径由级联覆盖。
        """
        artifact = ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=retained.artifact_locator)

        async def _finalize(reply: str) -> bool:
            written = await self.write_back_answered(
                session_key,
                session_generation,
                route=route,
                reply=reply,
            )
            if not written:
                execution["dropped_after_session_clear"] = True
            return written

        async def _release() -> None:
            await self.release_evaluation_run(session_key, reason=StopReason.COMPLETED)

        def _emit(progress: ProgressEvent) -> None:
            queue.put_nowait(
                (
                    to_query_chunk(
                        progress,
                        conversation_id=conversation_id,
                        instance_token=self.instance_token,
                    ),
                    False,
                )
            )

        outcome = await process_evaluation_terminal(
            self,
            session_key=session_key,
            session_generation=session_generation,
            event=terminal,
            artifact=artifact,
            workspace_root=workspace_root,
            cancel_event=cancel_event,
            emit=_emit,
            execution=execution,
            finalize=_finalize,
            release_run=_release,
        )
        if outcome.kind == "waiting":
            # 修正 Agent 已写入新的待答问题；这里只移除已回答的 Evaluation
            # 问题与旧路由，不能调用 finish_turn 覆盖新的 WAITING_INPUT 状态。
            cleared = await self._discard_answered_question(
                session_key,
                session_generation,
                route=route,
            )
            if not cleared:
                execution["dropped_after_session_clear"] = True
        if outcome.kind == "correction-dispatched":
            # 修正已转交（实例已在派发前停止）：清除已答问题，继续决策循环。
            await _finalize("已收到答复；评测未达标，修正已转交，继续编排。")
            if self.decision_engine is None:
                reply = "修正已转交；决策引擎未装配，无法继续重新评估，本轮如实结束。"
                queue.put_nowait(
                    (
                        self._terminal_result_chunk(
                            conversation_id=conversation_id,
                            kind="finished",
                            reply=reply,
                            passed=None,
                            error_code="orchestrator.decision_engine_missing",
                        ),
                        True,
                    )
                )
                execution["completed"] = True
                return
            loop_outcome = await run_decision_loop(
                self,
                engine=self.decision_engine,
                session_key=session_key,
                session_generation=session_generation,
                query=answer,
                workspace_root=workspace_root,
                cancel_event=cancel_event,
                emit=_emit,
                task_id=f"{task_id}-decision",
            )
            execution["completed"] = loop_outcome.kind == "finished"
            execution["stopped_by_cancel"] = execution["stopped_by_cancel"] or loop_outcome.kind == "cancelled"
            queue.put_nowait(
                (
                    self._terminal_result_chunk(
                        conversation_id=conversation_id,
                        kind=loop_outcome.kind,
                        reply=loop_outcome.reply,
                        passed=loop_outcome.passed,
                        error_code=loop_outcome.error_code,
                    ),
                    True,
                )
            )
            return
        if outcome.kind != "cancelled":
            # 续答的 Evaluation Run 已结束：恰好停止一次（取消路径由级联覆盖）。
            await self.release_evaluation_run(session_key, reason=StopReason.COMPLETED)
        execution["completed"] = outcome.kind == "finished"
        execution["stopped_by_cancel"] = execution["stopped_by_cancel"] or outcome.kind == "cancelled"
        queue.put_nowait(
            (
                self._terminal_result_chunk(
                    conversation_id=conversation_id,
                    kind=outcome.kind,
                    reply=outcome.reply,
                    passed=outcome.passed,
                    error_code=outcome.error_code,
                ),
                True,
            )
        )

    async def handle_query(
        self,
        messages: Any,
        conversation_id: str,
        cancel_event: asyncio.Event | None = None,
        *,
        workspace_root: str | None = None,
    ) -> AsyncIterator[tuple[dict[str, Any], bool]]:
        """AgentApp /query 钩子（对外生产入口，SSE 面向 WebUI 后端）。

        断连取消信号（cancel_event）传播到空壳编排执行过程：执行停止，
        已写入的工作区文件保留。受信工作区由 WebUI 后端随请求提供
        （``QueryRequest.space_id``），缺失或不可用时显式拒绝，不自造目录。
        """
        self._probe("agent-app-query")
        query = _extract_query_text(messages)
        session_key = self._session_key(conversation_id, "agent-app-default")
        context = self.lifecycle.receive_session_context(
            session_id=session_key,
            workspace_root=workspace_root,
            source=TRUSTED_SOURCE_WEBUI_BACKEND,
        )
        session_root = self.lifecycle.session_workspace_root(context)
        session_generation = await self._begin_turn(session_key, query)
        if cancel_event is None:
            cancel_event = asyncio.Event()
        # 每次调用唯一的执行标识：跨轮与并发调用不复用同一执行记录。
        task_id = f"query-{session_key}-{uuid.uuid4().hex[:12]}"
        # FEAT-004 预算覆盖入口（US-004）：任务开始时经消息 metadata 的
        # correction_budget_override 提供；非法值/非任务开始时显式拒绝。
        override_raw = _extract_budget_override(messages)
        if override_raw is not None:
            try:
                override_value = validate_budget_override(
                    override_raw,
                    max_override=self.config.decision.max_budget_override,
                )
                await self.apply_budget_override(session_key, session_generation, override_value)
            except BudgetOverrideError as exc:
                reply = f"修正预算覆盖被拒绝（{exc.detail.code}）：{exc.detail.message}"
                await self.write_back_turn_end(session_key, session_generation, cancelled=False, reply=reply)
                yield (
                    {
                        "type": "result",
                        "text": sanitize_public_text(reply),
                        "conversation_id": conversation_id,
                        "instance_token": self.instance_token,
                        "stopped_by_disconnect": False,
                        "downstream_error": exc.detail.code,
                    },
                    True,
                )
                return
        # FEAT-003 答轮路由（US-002）：同 Session 后续 query 若对应下游反问的
        # 待答问题，按路由表续答原 A2A Task；路由缺失显式报错，不冒充续答。
        state = self.sessions.get(session_key)
        route_info = None
        if state is not None and state.pending_questions:
            try:
                route_info = resolve_answer_route(state)
            except ClarifyRoutingError as exc:
                reply = f"反问路由缺失，无法续答原任务（{exc.detail.code}）；请说明如何继续。"
                await self.write_back_turn_end(session_key, session_generation, cancelled=False, reply=reply)
                yield (
                    {
                        "type": "result",
                        "text": reply,
                        "conversation_id": conversation_id,
                        "instance_token": self.instance_token,
                        "stopped_by_disconnect": False,
                        "downstream_error": exc.detail.code,
                    },
                    True,
                )
                return
        if route_info is not None:
            question, route = route_info
            async for chunk, last in self._run_answer_continuation(
                session_key=session_key,
                session_generation=session_generation,
                question=question,
                route=route,
                answer=query,
                workspace_root=session_root,
                cancel_event=cancel_event,
                conversation_id=conversation_id,
                task_id=task_id,
                material_refs=tuple(state.material_refs),
            ):
                yield chunk, last
            return
        if self.decision_engine is not None:
            # FEAT-004：决策引擎已装配，执行体切换为编排循环（决策 → FEAT-003
            # 执行入口 → 写回 → 再决策，直到结束/等待输入/取消/预算耗尽）。
            async for chunk, last in self._run_decision_turn(
                session_key=session_key,
                session_generation=session_generation,
                query=query,
                workspace_root=session_root,
                cancel_event=cancel_event,
                conversation_id=conversation_id,
                task_id=task_id,
            ):
                yield chunk, last
            return
        async for text in self._run_shell_execution(
            session_key=session_key,
            session_root=session_root,
            task_id=task_id,
            cancel_event=cancel_event,
            session_generation=session_generation,
        ):
            yield (
                {
                    "type": "content",
                    "text": sanitize_public_text(text),
                    "conversation_id": conversation_id,
                    "instance_token": self.instance_token,
                },
                False,
            )

        execution = self.executions.get(task_id, {})
        stopped = bool(execution.get("stopped_by_cancel"))
        final_text = (
            "执行已按断连取消信号停止，已写入的工作区文件保留。"
            if stopped
            else f"{READY_TEXT}（收到：{query[:80] or '空消息'}）"
        )
        yield (
            {
                "type": "result",
                "text": final_text,
                "conversation_id": conversation_id,
                "instance_token": self.instance_token,
                "stopped_by_disconnect": stopped,
            },
            True,
        )

    # ----------------------------------------------------------- A2A 入口

    def _a2a_session_context(self, payload: dict[str, Any], task_id: str) -> tuple[str, Any]:
        """A2A 调用的会话键与受信 Builder Context（契约验证入口同样校验工作区）。

        ``message.contextId`` 经 0.1.16 a2a_transformer 映射为载荷 ``sessionId``；
        ``message.metadata`` 合并进载荷顶层，受信工作区经其中的
        ``workspace_root`` 提供，缺失或不可用显式拒绝。
        """
        session_key = self._session_key(
            payload.get("sessionId") if isinstance(payload.get("sessionId"), str) else None,
            task_id,
        )
        raw_workspace = payload.get("workspace_root")
        context = self.lifecycle.receive_session_context(
            session_id=session_key,
            workspace_root=raw_workspace if isinstance(raw_workspace, str) else None,
            source=TRUSTED_SOURCE_ORCHESTRATOR,
        )
        return session_key, context

    async def a2a_invoke(self, payload: dict[str, Any]):
        """A2A 非流式调用（invoke_handler，形状按 openjiuwen==0.1.16 核验）。

        仅供契约一致性验证：回显就绪文本并携带实例探针，不承载编排入口。
        """
        from openjiuwen.core.controller.schema.task import TaskStatus
        from openjiuwen.core.single_agent.schema.agent_result import (
            AgentResult,
            Artifact,
            Part,
        )

        self._probe("a2a-invoke")
        query = str(payload.get("query") or "")
        task_id = str(payload.get("task_id") or uuid.uuid4().hex)
        session_key, _context = self._a2a_session_context(payload, task_id)
        session_generation = await self._begin_turn(session_key, query)
        reply = f"{READY_TEXT}（收到：{query[:80] or '空消息'}） {A2A_USAGE_NOTE}"
        await self.write_back_turn_end(session_key, session_generation, cancelled=False, reply=reply)
        return AgentResult(
            task_id=task_id,
            sessionId=session_key,
            status=TaskStatus.COMPLETED,
            artifacts=[
                Artifact(
                    artifactId="result",
                    name="result",
                    parts=[
                        Part(
                            text=sanitize_public_text(
                                f"{READY_TEXT}（收到：{query[:80] or '空消息'}） {A2A_USAGE_NOTE}"
                            )
                        )
                    ],
                    metadata={"instance_token": self.instance_token},
                )
            ],
            metadata={"instance_token": self.instance_token},
        )

    async def a2a_stream(self, payload: dict[str, Any]) -> AsyncIterator[Any]:
        """A2A 流式调用（stream_handler）；仅供契约一致性验证。"""
        from openjiuwen.core.controller.schema.task import TaskStatus
        from openjiuwen.core.single_agent.schema.agent_result import (
            AgentResult,
            Artifact,
            Part,
        )

        self._probe("a2a-stream")
        query = str(payload.get("query") or "")
        task_id = str(payload.get("task_id") or uuid.uuid4().hex)
        session_key, _context = self._a2a_session_context(payload, task_id)
        session_generation = await self._begin_turn(session_key, query)
        reply = f"{READY_TEXT}（收到：{query[:80] or '空消息'}） {A2A_USAGE_NOTE}"
        await self.write_back_turn_end(session_key, session_generation, cancelled=False, reply=reply)
        yield AgentResult(
            task_id=task_id,
            sessionId=session_key,
            status=TaskStatus.COMPLETED,
            artifacts=[
                Artifact(
                    artifactId="result",
                    name="result",
                    parts=[
                        Part(
                            text=sanitize_public_text(
                                f"{READY_TEXT}（收到：{query[:80] or '空消息'}） {A2A_USAGE_NOTE}"
                            )
                        )
                    ],
                    metadata={"instance_token": self.instance_token},
                )
            ],
            metadata={"instance_token": self.instance_token},
        )

    # ----------------------------------------------------- Session 清理入口

    async def clear_session(self, conversation_id: str) -> None:
        """/reset_conversation 与 Session 清理通知共用入口。

        只清理本 Agent Session 的内部上下文与持久化状态，不删除工作区文件；幂等。
        清理在 ``SessionLifecycle`` 的 Session 临界区内进行（与 turn/artifact
        保存同一把锁），不与同 Session 在途调用的"修改+持久化"交错；同步段
        在任何可等待 I/O 之前完成内存弹出与代际推进。Session 清理同时停止本
        Session 保留的 Evaluation Run 实例（FEAT-004）。

        Major 2 修复（清理与登记竞态）：先在清理临界区内完成 Session 清理并
        推进代际——此后任何携带旧代际的登记必被 ``retain_evaluation_run``
        拒绝（调用方就地停止实例）；再摘除并停止保留的 Run 关联。两个方向
        的交错都不残留：登记先于清理→清理后摘除停止；清理先于登记→登记被
        拒绝且实例就地停止。清理幂等、删除失败回滚与代际复检语义不变。
        """
        await self.lifecycle.handle_cleanup_notification(conversation_id)
        await self.release_evaluation_run(conversation_id, reason=StopReason.CANCELLED)


def _extract_query_text(messages: Any) -> str:
    if isinstance(messages, str):
        return messages
    if isinstance(messages, list):
        for message in messages:
            if isinstance(message, dict):
                content = message.get("content")
                if isinstance(content, str):
                    return content
            elif isinstance(message, str):
                return message
    return ""


def _extract_budget_override(messages: Any) -> Any:
    """从消息 metadata 提取预算覆盖值（FEAT-004 入口）；未提供返回 None。

    只识别 ``metadata.correction_budget_override``；值本身的合法性由
    ``validate_budget_override`` 显式校验（非法值拒绝而非忽略）。
    """
    if not isinstance(messages, list):
        return None
    for message in messages:
        if not isinstance(message, dict):
            continue
        metadata = message.get("metadata")
        if isinstance(metadata, dict) and "correction_budget_override" in metadata:
            return metadata["correction_budget_override"]
    return None
