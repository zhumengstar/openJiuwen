"""可装配业务实例（空壳探针 + FEAT-002 评测委托）。

FEAT-001 交付装配行为：AgentApp 与 A2A 服务端共享同一个本实例；instance_token 与
probe_log 是装配探针，用于验证"同一实例"与"调用到达业务实例"。普通文本消息仍走
空壳回显路径（装配契约探针保持有效）。

FEAT-002 起，A2A 载荷中携带结构化 ``evaluation_task`` 时，输入校验、快照固定与
逐样本执行全部委托给执行引擎（input/ + invoker/ + execution/），装配面不变。

FEAT-004 起，评测执行终态（COMPLETED/CANCELED）为结构化终态：结论 Data Part
（三态 + run 关联）+ Result/Report 产物的工作区相对引用 + 自然语言结论文本，
满足 Orchestrator FEAT-003 完成门禁（仅文本终态已切换，不留双形态兼容期）。

安全约束：凭据只从 CredentialVault 取用，永不进入 Agent Message 与日志；
Session State 只保存小型结构化状态与工作区相对路径。
"""

from __future__ import annotations

import asyncio
import uuid
from collections.abc import AsyncIterator
from pathlib import Path
from typing import Any

from finance_builder_base.contracts import sanitize_public_text
from finance_builder_base.runtime import resolve_workspace_path

from evaluation_agent.config import CredentialVault, EvaluationDeploymentConfig
from evaluation_agent.session.checkpointer import SessionStateStore
from evaluation_agent.session.lifecycle import CancellationRegistry, SessionLifecycle

READY_TEXT = "Evaluation Agent 已装配并就绪；评测业务能力将在后续版本提供。"
QUERY_USAGE_NOTE = "agent-app /query 仅供契约一致性验证，不作为生产编排入口。"
SHELL_PROGRESS_PATH = "evaluations/shell-progress.txt"


class EvaluationAgent:
    """Evaluation 可装配业务实例（空壳实现）。"""

    def __init__(
        self,
        *,
        config: EvaluationDeploymentConfig,
        credentials: CredentialVault,
        state_store: SessionStateStore,
        lifecycle: SessionLifecycle,
        cancel_registry: CancellationRegistry,
        sessions: dict[str, dict[str, Any]],
        execution_steps: int = 2,
        step_delay_seconds: float = 0.0,
    ) -> None:
        self.config = config
        self.credentials = credentials
        self.state_store = state_store
        self.lifecycle = lifecycle
        self.cancel_registry = cancel_registry
        self.sessions = sessions
        # 空壳执行的步数/步延时：装配测试用它制造可取消的执行窗口。
        self.execution_steps = execution_steps
        self.step_delay_seconds = step_delay_seconds
        self.instance_token = uuid.uuid4().hex
        self.probe_log: list[dict[str, str]] = []
        self.executions: dict[str, dict[str, Any]] = {}

    # ------------------------------------------------------------------ 探针

    def _probe(self, entry: str) -> None:
        self.probe_log.append({"entry": entry, "instance_token": self.instance_token})

    # ---------------------------------------------------------- Session 状态

    @staticmethod
    def _session_key(session_id: str | None, fallback: str) -> str:
        return session_id or fallback

    async def _record_turn(self, session_key: str, query: str) -> dict[str, Any]:
        state = self.sessions.setdefault(
            session_key,
            {"turns": 0, "artifacts": [], "last_query": ""},
        )
        state["turns"] += 1
        state["last_query"] = query[:200]
        await self.state_store.save(session_key, dict(state))
        return state

    async def restore_session(self, session_key: str) -> dict[str, Any]:
        """按 Builder Session 关联恢复；失败显式报错，不伪装成功。"""
        state = await self.state_store.restore_or_raise(session_key)
        self.sessions[session_key] = dict(state)
        return state

    # ------------------------------------------------------------- 执行体

    async def _run_shell_execution(
        self,
        *,
        session_key: str,
        task_id: str,
        cancel_event: asyncio.Event,
    ) -> AsyncIterator[str]:
        """空壳执行：写一份工作区进度文件后逐步推进，响应取消信号。

        取消即停止执行；已写入的工作区文件保留，不做任何清理。
        """
        workspace_root = self.lifecycle.workspace_root()
        workspace_root.mkdir(parents=True, exist_ok=True)  # 空壳容忍夹具中尚未创建的工作区
        progress_path = resolve_workspace_path(workspace_root, SHELL_PROGRESS_PATH, must_exist=False)
        progress_path.parent.mkdir(parents=True, exist_ok=True)
        progress_path.write_text(f"shell execution started for task {task_id}\n", encoding="utf-8")
        execution = self.executions.setdefault(
            task_id, {"started": True, "stopped_by_cancel": False, "completed": False}
        )
        state = self.sessions.setdefault(session_key, {"turns": 0, "artifacts": [], "last_query": ""})
        if SHELL_PROGRESS_PATH not in state["artifacts"]:
            state["artifacts"].append(SHELL_PROGRESS_PATH)
            await self.state_store.save(session_key, dict(state))
        yield f"已写入工作区进度文件（相对路径 {SHELL_PROGRESS_PATH}）。"

        try:
            for step in range(self.execution_steps):
                if cancel_event.is_set():
                    execution["stopped_by_cancel"] = True
                    return
                try:
                    await asyncio.wait_for(cancel_event.wait(), timeout=self.step_delay_seconds)
                    execution["stopped_by_cancel"] = True
                    return
                except TimeoutError:
                    pass
                yield f"执行步骤 {step + 1}/{self.execution_steps} 完成。"
            execution["completed"] = True
        except asyncio.CancelledError:
            # a2a-sdk 取消正在运行的 producer task：执行停止，已写文件保留。
            execution["stopped_by_cancel"] = True
            raise

    # ------------------------------------------------------- AgentApp 入口

    async def handle_query(
        self,
        messages: Any,
        conversation_id: str,
        cancel_event: asyncio.Event | None = None,
    ) -> AsyncIterator[tuple[dict[str, Any], bool]]:
        """AgentApp /query 钩子（仅契约验证用途）。"""
        self._probe("agent-app-query")
        query = _extract_query_text(messages)
        session_key = self._session_key(conversation_id, "agent-app-default")
        await self._record_turn(session_key, query)
        chunk = {
            "type": "content",
            "text": f"{READY_TEXT}（收到：{query[:80] or '空消息'}）",
            "usage": QUERY_USAGE_NOTE,
            "conversation_id": conversation_id,
            "instance_token": self.instance_token,
        }
        yield chunk, True

    # ----------------------------------------------------------- A2A 入口

    @staticmethod
    def _extract_evaluation_task(payload: dict[str, Any]) -> Any:
        """从 A2A 载荷中提取结构化评测任务（消息 metadata 经 transformer 合并进来）。

        openjiuwen 0.1.16 的 transformer 把 metadata 以 protobuf Struct 值合入载荷，
        这里统一解码为普通 dict；不存在该键时返回 None（走空壳探针路径）。
        """
        if "evaluation_task" not in payload:
            return None
        value = payload.get("evaluation_task")
        if isinstance(value, dict):
            return value
        try:
            from google.protobuf import json_format
            from google.protobuf.struct_pb2 import Struct, Value

            if isinstance(value, (Struct, Value)):
                return json_format.MessageToDict(value)
        except ImportError:  # pragma: no cover — protobuf 是运行时依赖
            pass
        return value

    def _request_workspace_root(self, payload: dict[str, Any]) -> Path:
        """Resolve one call-local Session workspace inside the configured root."""

        configured_root = self.lifecycle.workspace_root().resolve()
        raw_root = payload.get("workspace_root")
        if raw_root is None:
            return configured_root
        if not isinstance(raw_root, str) or not raw_root.strip():
            raise ValueError("workspace_root must be a non-empty string")
        requested_root = Path(raw_root).resolve()
        try:
            requested_root.relative_to(configured_root)
        except ValueError as exc:
            raise ValueError("workspace_root is outside the configured root") from exc
        if not requested_root.is_dir():
            raise ValueError("workspace_root is not an existing directory")
        return requested_root

    async def _prepare_evaluation(self, task_spec: Any, *, workspace_root: Path | None = None):
        """校验并固定输入快照；输入不足/无效时返回携带反问项的错误。"""
        from evaluation_agent.input import (
            EvaluationInputError,
            build_snapshot,
            validate_evaluation_task,
        )

        try:
            task = validate_evaluation_task(task_spec)
            snapshot = await build_snapshot(task, workspace_root or self.lifecycle.workspace_root())
        except EvaluationInputError as exc:
            return None, exc
        return snapshot, None

    async def _execute_evaluation(
        self,
        snapshot: Any,
        *,
        task_id: str,
        workspace_root: Path | None = None,
        on_progress: Any = None,
        heartbeat_seconds: float = 5.0,
    ):
        """按快照执行 Run（委托执行引擎；取消复用 FEAT-001 的取消注册表）。"""
        from evaluation_agent.execution import EvaluationRunEngine, new_run_id
        from evaluation_agent.invoker import (
            A2ASampleInvoker,
            A2AWithAgentAppFallbackInvoker,
            AgentAppSampleInvoker,
        )

        run_id = new_run_id()
        primary = A2ASampleInvoker(
            endpoint_url=snapshot.target_endpoint,
            run_id=run_id,
            request_timeout_seconds=snapshot.constraints.sample_timeout_seconds + 5.0,
        )
        fallback = None
        if snapshot.agent_app_endpoint is not None:
            fallback = AgentAppSampleInvoker(
                endpoint_url=snapshot.agent_app_endpoint,
                run_id=run_id,
                request_timeout_seconds=snapshot.constraints.sample_timeout_seconds + 5.0,
            )
        invoker = A2AWithAgentAppFallbackInvoker(primary=primary, fallback=fallback)
        cancel_event = await self.cancel_registry.register(task_id)
        engine = EvaluationRunEngine(
            workspace_root=workspace_root or self.lifecycle.workspace_root(),
            run_id=run_id,
            invoker=invoker,
            constraints=snapshot.constraints,
            cancel_event=cancel_event,
            on_progress=on_progress,
            heartbeat_seconds=heartbeat_seconds,
        )
        return await engine.run(snapshot)

    @staticmethod
    def _clarification_text(error: Any) -> str:
        lines = ["输入不足以开始可复核评测，请经 Orchestrator 补充以下材料："]
        for item in error.items:
            lines.append(f"- {item.field}：{item.reason}")
        return "\n".join(lines)

    def _evaluation_terminal_result(self, *, task_id: str, session_key: str, status: Any, outcome: Any):
        """评测执行终态（COMPLETED/CANCELED）：结构化终态 + 自然语言结论。

        FEAT-004（DF-01 修复）：终态除文本结论外携带——

        - 结论 Data Part（``verdict``）：三态结论（passed/failed/indeterminate，
          取消 Run 如实为 cancelled）、完成度、run 关联（run_id/snapshot_id）与
          脱敏摘要——字段名与 Orchestrator 完成门禁
          （``orchestrator/a2a/client.py::require_structured_result``）及结论解析
          （``orchestrator/decision/loop.py::_verdict_from_mapping`` 读取
          ``conclusion``/``completed``/``completion_note``/``summary``）逐一
          源码核验对齐；
        - Result/Report 产物的工作区相对引用（URL Part 相对路径形态，Orchestrator
          侧归类为 WORKSPACE_PATH 引用，``summary.json``/``result.jsonl`` 后缀
          与 loop.py 的报告引用识别一致）。
        """
        from openjiuwen.core.single_agent.schema.agent_result import (
            AgentResult,
            Artifact,
            Part,
        )

        final_text = sanitize_public_text(outcome.final_text or "")
        conclusion = outcome.conclusion.value if outcome.conclusion is not None else "indeterminate"
        verdict = {
            "run_id": outcome.run_id,
            "snapshot_id": outcome.snapshot_id,
            "conclusion": conclusion,
            "completed": bool(outcome.completed),
            "completion_note": final_text.splitlines()[0] if final_text else "",
            "summary": final_text,
        }
        artifacts = [
            Artifact(
                artifactId="result",
                name="result",
                parts=[Part(text=final_text)],
                metadata={"instance_token": self.instance_token},
            ),
            Artifact(
                artifactId="verdict",
                name="verdict",
                parts=[Part(data=verdict)],
            ),
        ]
        # 报告摘要在前：Orchestrator 结论解析取首个 summary.json/result.jsonl
        # 后缀引用作为报告引用（loop.py 源码核验），优先呈现报告摘要。
        for artifact_id, name, locator, media_type in (
            (
                "evaluation-report-summary",
                "report-summary",
                outcome.report_summary_path,
                "application/json",
            ),
            ("evaluation-report", "report", outcome.report_path, "text/markdown"),
            ("evaluation-result", "result", outcome.result_path, "application/x-ndjson"),
        ):
            if locator:
                artifacts.append(
                    Artifact(
                        artifactId=artifact_id,
                        name=name,
                        parts=[Part(url=locator, media_type=media_type)],
                    )
                )
        return AgentResult(
            task_id=task_id,
            sessionId=session_key,
            status=status,
            artifacts=artifacts,
            metadata={"instance_token": self.instance_token},
        )

    @staticmethod
    def _evaluation_summary_text(outcome: Any) -> str:
        lines = [
            f"评测执行完成（run_id={outcome.run_id}，快照 {outcome.snapshot_id[:16]}…，"
            f"{'已取消' if outcome.cancelled else '正常结束'}）。",
        ]
        for tally in outcome.tallies:
            lines.append(
                f"- 测试集 {tally.testset_id}：共 {tally.total}，已执行 {tally.executed}"
                f"（正确 {tally.matched} / 错误 {tally.mismatched}），"
                f"业务错误 {tally.business_error}，技术失败 {tally.technical_failure}，"
                f"未执行 {tally.not_executed}"
            )
        lines.append(f"输入快照：{outcome.snapshot_path}；逐样本执行记录：{outcome.records_path}。")
        return "\n".join(lines)

    def _evaluation_result(self, *, task_id: str, session_key: str, status: Any, text: str):
        from openjiuwen.core.single_agent.schema.agent_result import (
            AgentResult,
            Artifact,
            Part,
        )

        return AgentResult(
            task_id=task_id,
            sessionId=session_key,
            status=status,
            artifacts=[
                Artifact(
                    artifactId="result",
                    name="result",
                    parts=[Part(text=sanitize_public_text(text))],
                    metadata={"instance_token": self.instance_token},
                )
            ],
            metadata={"instance_token": self.instance_token},
        )

    async def a2a_invoke(self, payload: dict[str, Any]):
        """A2A 非流式调用（invoke_handler，形状按 openjiuwen==0.1.16 核验）。"""
        from openjiuwen.core.controller.schema.task import TaskStatus
        from openjiuwen.core.single_agent.schema.agent_result import (
            AgentResult,
            Artifact,
            Part,
        )

        self._probe("a2a-invoke")
        query = str(payload.get("query") or "")
        task_id = str(payload.get("task_id") or uuid.uuid4().hex)
        session_key = self._session_key(
            payload.get("sessionId") if isinstance(payload.get("sessionId"), str) else None,
            task_id,
        )
        evaluation_task = self._extract_evaluation_task(payload)
        if evaluation_task is not None:
            try:
                workspace_root = self._request_workspace_root(payload)
            except ValueError:
                return self._evaluation_result(
                    task_id=task_id,
                    session_key=session_key,
                    status=TaskStatus.INPUT_REQUIRED,
                    text=(
                        "输入不足以开始可复核评测，请经 Orchestrator 补充以下材料：\n"
                        "- workspace_root：工作区地址无效或超出服务允许范围"
                    ),
                )
            return await self._run_evaluation_invoke(
                evaluation_task,
                task_id=task_id,
                session_key=session_key,
                workspace_root=workspace_root,
            )
        await self._record_turn(session_key, query)
        result = AgentResult(
            task_id=task_id,
            sessionId=session_key,
            status=TaskStatus.COMPLETED,
            artifacts=[
                Artifact(
                    artifactId="result",
                    name="result",
                    parts=[Part(text=f"{READY_TEXT}（收到：{query[:80] or '空消息'}）")],
                    metadata={"instance_token": self.instance_token},
                )
            ],
            metadata={"instance_token": self.instance_token},
        )
        return result

    async def _run_evaluation_invoke(
        self,
        task_spec: Any,
        *,
        task_id: str,
        session_key: str,
        workspace_root: Path | None = None,
    ):
        """评测任务的非流式入口：校验/快照/执行全部委托执行引擎。"""
        from openjiuwen.core.controller.schema.task import TaskStatus

        from evaluation_agent.invoker import EntryNotReadyError

        snapshot, error = await self._prepare_evaluation(task_spec, workspace_root=workspace_root)
        if error is not None:
            return self._evaluation_result(
                task_id=task_id,
                session_key=session_key,
                status=TaskStatus.INPUT_REQUIRED,
                text=self._clarification_text(error),
            )
        try:
            outcome = await self._execute_evaluation(snapshot, task_id=task_id, workspace_root=workspace_root)
        except EntryNotReadyError as exc:
            return self._evaluation_result(
                task_id=task_id,
                session_key=session_key,
                status=TaskStatus.FAILED,
                text=f"转交入口未就绪，未执行任何样本：{exc.reason}",
            )
        return self._evaluation_terminal_result(
            task_id=task_id,
            session_key=session_key,
            status=TaskStatus.CANCELED if outcome.cancelled else TaskStatus.COMPLETED,
            outcome=outcome,
        )

    async def _run_evaluation_stream(
        self,
        task_spec: Any,
        *,
        task_id: str,
        session_key: str,
        workspace_root: Path | None = None,
    ) -> AsyncIterator[Any]:
        """评测任务的流式入口：进度事件流式回报，终态给出汇总或反问。"""
        import asyncio as _asyncio

        from openjiuwen.core.controller.schema.task import TaskStatus

        from evaluation_agent.invoker import EntryNotReadyError

        snapshot, error = await self._prepare_evaluation(task_spec, workspace_root=workspace_root)
        if error is not None:
            yield self._evaluation_result(
                task_id=task_id,
                session_key=session_key,
                status=TaskStatus.INPUT_REQUIRED,
                text=self._clarification_text(error),
            )
            return

        queue: _asyncio.Queue = _asyncio.Queue()
        run_task = _asyncio.create_task(
            self._execute_evaluation(
                snapshot,
                task_id=task_id,
                workspace_root=workspace_root,
                on_progress=queue.put_nowait,
                heartbeat_seconds=5.0,
            )
        )
        while not (run_task.done() and queue.empty()):
            try:
                event = await _asyncio.wait_for(queue.get(), timeout=0.2)
            except TimeoutError:
                continue
            yield self._evaluation_result(
                task_id=task_id,
                session_key=session_key,
                status=TaskStatus.WORKING,
                text=(
                    f"评测进度：测试集 {event.testset_id} "
                    f"{event.testset_completed}/{event.testset_total}，"
                    f"总进度 {event.run_completed}/{event.run_total}。"
                ),
            )
        try:
            outcome = run_task.result()
        except EntryNotReadyError as exc:
            yield self._evaluation_result(
                task_id=task_id,
                session_key=session_key,
                status=TaskStatus.FAILED,
                text=f"转交入口未就绪，未执行任何样本：{exc.reason}",
            )
            return
        yield self._evaluation_terminal_result(
            task_id=task_id,
            session_key=session_key,
            status=TaskStatus.CANCELED if outcome.cancelled else TaskStatus.COMPLETED,
            outcome=outcome,
        )

    async def a2a_stream(self, payload: dict[str, Any]) -> AsyncIterator[Any]:
        """A2A 流式调用（stream_handler）；取消信号经 CancellationRegistry 传播。"""
        from openjiuwen.core.controller.schema.task import TaskStatus
        from openjiuwen.core.single_agent.schema.agent_result import (
            AgentResult,
            Artifact,
            Part,
        )

        self._probe("a2a-stream")
        query = str(payload.get("query") or "")
        task_id = str(payload.get("task_id") or uuid.uuid4().hex)
        session_key = self._session_key(
            payload.get("sessionId") if isinstance(payload.get("sessionId"), str) else None,
            task_id,
        )
        evaluation_task = self._extract_evaluation_task(payload)
        if evaluation_task is not None:
            try:
                workspace_root = self._request_workspace_root(payload)
            except ValueError:
                yield self._evaluation_result(
                    task_id=task_id,
                    session_key=session_key,
                    status=TaskStatus.INPUT_REQUIRED,
                    text=(
                        "输入不足以开始可复核评测，请经 Orchestrator 补充以下材料：\n"
                        "- workspace_root：工作区地址无效或超出服务允许范围"
                    ),
                )
                return
            async for result in self._run_evaluation_stream(
                evaluation_task,
                task_id=task_id,
                session_key=session_key,
                workspace_root=workspace_root,
            ):
                yield result
            return
        await self._record_turn(session_key, query)
        cancel_event = await self.cancel_registry.register(task_id)

        index = 0
        async for text in self._run_shell_execution(
            session_key=session_key, task_id=task_id, cancel_event=cancel_event
        ):
            index += 1
            yield AgentResult(
                task_id=task_id,
                sessionId=session_key,
                status=TaskStatus.WORKING,
                artifacts=[
                    Artifact(
                        artifactId=f"progress-{index}",
                        name="progress",
                        parts=[Part(text=sanitize_public_text(text))],
                    )
                ],
                metadata={"instance_token": self.instance_token},
            )

        execution = self.executions.get(task_id, {})
        stopped = bool(execution.get("stopped_by_cancel"))
        final_status = TaskStatus.CANCELED if stopped else TaskStatus.COMPLETED
        final_text = "执行已按取消信号停止，已写入的工作区文件保留。" if stopped else READY_TEXT
        yield AgentResult(
            task_id=task_id,
            sessionId=session_key,
            status=final_status,
            artifacts=[
                Artifact(
                    artifactId="result",
                    name="result",
                    parts=[Part(text=final_text)],
                    metadata={"instance_token": self.instance_token},
                )
            ],
            metadata={"instance_token": self.instance_token},
        )

    # ----------------------------------------------------- Session 清理入口

    async def clear_session(self, conversation_id: str) -> None:
        """/reset_conversation 与 Session 清理通知共用入口。

        只清理本 Agent Session 的内部上下文与持久化状态，不删除工作区文件；幂等。
        """
        await self.lifecycle.handle_cleanup_notification(conversation_id)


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
