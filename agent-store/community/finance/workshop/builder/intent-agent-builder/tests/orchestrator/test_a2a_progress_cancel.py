"""VER-004：下游流式进度包装透传（/query SSE）与取消级联契约。

进度：下游流式事件包装阶段/Agent/状态标识后经真实 HTTP /query SSE 透传
（不节流）。取消级联：断连 → 停止派发新请求、A2A 原生取消在途下游 Task、
通知运行控制停止本 Session 的 Run 实例（真实子进程核验）。
"""

from __future__ import annotations

import asyncio
import json
from typing import Any

import httpx

from orchestrator.a2a import SpecialistA2AClient
from orchestrator.agent import DispatchSuppressedError, OrchestratorAgent
from orchestrator.assembly import assemble
from orchestrator.config import OrchestratorDeploymentConfig
from orchestrator.session.state import AGENT_ID_EVALUATION, SessionStatus
from tests.orchestrator.conftest import (
    RunningAssembly,
    trusted_headers,
)
from tests.orchestrator.test_a2a_run_control import fixture_config, make_artifact


def _progress_then_complete_script():
    """首次反问；续答流式推进（多段工作中）后完成。"""
    from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

    seen: set[str] = set()

    def script(payload: dict[str, Any]) -> list[dict[str, Any]]:
        task_id = str(payload.get("task_id") or "")
        if task_id and task_id in seen:
            return [
                {"status": "working", "text": "阶段一：准备快照"},
                {"status": "working", "text": "阶段二：逐样本执行"},
                {
                    "status": "completed",
                    "artifacts": [
                        Artifact(
                            artifactId="result",
                            name="result",
                            parts=[Part(text="评测完成")],
                        ),
                        Artifact(
                            artifactId="artifact-report",
                            name="report",
                            parts=[Part(url="agents/a1/out/eval-report.json")],
                        ),
                    ],
                },
            ]
        seen.add(task_id)
        return [{"status": "input-required", "text": "请确认评测范围"}]

    return script


def _hang_on_continuation_script():
    """首次反问；续答挂起直到被取消（取消级联观测点）。"""
    seen: set[str] = set()

    def script(payload: dict[str, Any]) -> list[dict[str, Any]]:
        task_id = str(payload.get("task_id") or "")
        if task_id and task_id in seen:
            return [
                {"status": "working", "text": "开始执行（将挂起）"},
                {"status": "working", "hang": True},
            ]
        seen.add(task_id)
        return [{"status": "input-required", "text": "请补充材料"}]

    return script


def _config_with_fake(deployment_dict: dict[str, Any], fake: Any):
    raw = dict(deployment_dict)
    raw["downstream_agents"] = {"evaluation": {"url": fake.interface_url}}
    return OrchestratorDeploymentConfig.model_validate(raw)


async def _prepare_waiting_session(
    deployment_dict: dict[str, Any],
    workspace: Any,
    fake: Any,
    session_id: str,
):
    """装配 + 首轮 query + 决策层调用触发反问（会话进入等待输入且有路由）。"""
    config = _config_with_fake(deployment_dict, fake)
    assembly = await assemble(
        config,
        instance_overrides={"downstream_client": SpecialistA2AClient.from_config(config)},
    )
    instance: OrchestratorAgent = assembly.instance
    async for _chunk, _last in instance.handle_query(
        [{"role": "user", "content": "帮我评测候选 Agent"}],
        session_id,
        workspace_root=str(workspace),
    ):
        pass
    terminal = await instance.dispatch_downstream(
        session_key=session_id,
        session_generation=instance.lifecycle.session_generation(session_id),
        agent_id=AGENT_ID_EVALUATION,
        goal="评测 agents/a1 候选",
        workspace_root=str(workspace),
    )
    assert terminal.state.value == "waiting-input"
    return assembly, config


async def test_ver004_progress_passthrough_over_query_sse(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """VER-004：答轮续答的下游进度经 /query SSE 如实透传（阶段+Agent+状态）。"""
    workspace = workspace_factory("w-ver004")
    fake = fake_agent_factory(AGENT_ID_EVALUATION, script=_progress_then_complete_script())
    async with fake:
        assembly, _config = await _prepare_waiting_session(deployment_dict, workspace, fake, "bs-ver004")
        async with RunningAssembly(assembly) as running:
            async with httpx.AsyncClient() as client:
                chunks: list[dict[str, Any]] = []
                async with client.stream(
                    "POST",
                    f"{running.app_base}/query",
                    json={
                        "messages": [{"role": "user", "content": "范围是全量测试集"}],
                        "conversation_id": "bs-ver004",
                        "space_id": str(workspace),
                    },
                    headers=trusted_headers(),
                    timeout=httpx.Timeout(20.0, read=20.0),
                ) as response:
                    assert response.status_code == 200
                    async for line in response.aiter_lines():
                        if line.startswith("data:"):
                            chunks.append(json.loads(line[5:].strip()))
        progress = [c for c in chunks if c.get("type") == "progress"]
        assert progress, "下游流式进度必须经 /query SSE 透传"
        for chunk in progress:
            assert chunk["stage"] == "clarify-answer"
            assert chunk["agent"] == AGENT_ID_EVALUATION
            assert chunk["task_id"], "进度必须携带下游 Task 标识"
        states = [c["state"] for c in progress]
        assert states.count("working") >= 2, "多段工作中事件如实透传（不节流）"
        assert states[-1] == "completed"
        texts = [c["text"] for c in progress]
        assert "阶段一：准备快照" in texts and "阶段二：逐样本执行" in texts
        final = chunks[-1]
        assert final["type"] == "result" and final["stopped_by_disconnect"] is False


async def test_ver004_no_new_dispatch_after_cancel(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """VER-004/L1 §6：本轮已取消时拒绝派发新的专业 Agent 请求。"""
    workspace = workspace_factory("w-ver004-suppress")
    fake = fake_agent_factory(AGENT_ID_EVALUATION)
    async with fake:
        config = _config_with_fake(deployment_dict, fake)
        assembly = await assemble(
            config,
            instance_overrides={"downstream_client": SpecialistA2AClient.from_config(config)},
        )
        instance = assembly.instance
        session_id = "bs-ver004-suppress"
        async for _chunk, _last in instance.handle_query(
            [{"role": "user", "content": "建立会话"}],
            session_id,
            workspace_root=str(workspace),
        ):
            pass
        import pytest

        with pytest.raises(DispatchSuppressedError):
            await instance.dispatch_downstream(
                session_key=session_id,
                session_generation=instance.lifecycle.session_generation(session_id),
                agent_id=AGENT_ID_EVALUATION,
                goal="评测",
                workspace_root=str(workspace),
                cancel_event=_set_event(),
            )
        assert fake.received == [], "已取消轮次不得派发任何下游请求"


def _set_event() -> asyncio.Event:
    event = asyncio.Event()
    event.set()
    return event


async def test_ver004_downstream_cancelled_writes_back_session_cancel(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """VER-004 回归（评审 Major 2）：下游主动取消 → dispatch 返回 CANCELLED 且 Session 同代际写回"已取消"（内存与持久化一致），不得停在 RUNNING。"""
    workspace = workspace_factory("w-ver004-downstream-cancel")
    fake = fake_agent_factory(
        AGENT_ID_EVALUATION,
        script=lambda payload: [{"status": "canceled", "text": "下游主动取消"}],
    )
    async with fake:
        config = _config_with_fake(deployment_dict, fake)
        assembly = await assemble(
            config,
            instance_overrides={"downstream_client": SpecialistA2AClient.from_config(config)},
        )
        instance = assembly.instance
        session_id = "bs-ver004-downstream-cancel"
        async for _chunk, _last in instance.handle_query(
            [{"role": "user", "content": "建立会话"}],
            session_id,
            workspace_root=str(workspace),
        ):
            pass
        terminal = await instance.dispatch_downstream(
            session_key=session_id,
            session_generation=instance.lifecycle.session_generation(session_id),
            agent_id=AGENT_ID_EVALUATION,
            goal="评测 agents/a1 候选",
            workspace_root=str(workspace),
        )
        assert terminal.state.value == "cancelled"
        state = instance.sessions[session_id]
        assert state.status is SessionStatus.CANCELLED, "下游主动取消必须写回 Session 取消态（时点三）"
        persisted = await assembly.state_store.restore_or_raise(session_id)
        assert persisted.status is SessionStatus.CANCELLED
        assert persisted == state, "内存与持久化状态必须一致"


async def test_ver004_disconnect_cascade_cancels_task_and_stops_run(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """VER-004 取消级联：断连 → 在途下游 Task 被 A2A 原生取消 + Run 实例停止。"""
    workspace = workspace_factory("w-ver004-cancel")
    fake = fake_agent_factory(AGENT_ID_EVALUATION, script=_hang_on_continuation_script())
    async with fake:
        assembly, _config = await _prepare_waiting_session(deployment_dict, workspace, fake, "bs-ver004-cancel")
        instance = assembly.instance
        session_id = "bs-ver004-cancel"
        # 本 Session 的活跃 Run 实例（取消级联的运行控制停止对象）。
        make_artifact(workspace, "a1")
        outcome = await instance.run_control.launch_for_evaluation(
            workspace_root=workspace,
            session_id=session_id,
            evaluation_run_id="run-ver004",
            artifact_path="agents/a1",
            run_config=fixture_config(),
        )
        from urllib.parse import urlparse

        run_port = urlparse(outcome.agent_card_url).port
        route = instance.sessions[session_id].clarify_routes[0]
        async with RunningAssembly(assembly) as running:
            async with httpx.AsyncClient() as client:
                async with client.stream(
                    "POST",
                    f"{running.app_base}/query",
                    json={
                        "messages": [{"role": "user", "content": "材料已补充"}],
                        "conversation_id": session_id,
                        "space_id": str(workspace),
                    },
                    headers=trusted_headers(),
                    timeout=httpx.Timeout(20.0, read=20.0),
                ) as response:
                    assert response.status_code == 200
                    async for line in response.aiter_lines():
                        if line.startswith("data:"):
                            chunk = json.loads(line[5:].strip())
                            # 等到下游 handler 真正在途（首条携带执行文本的
                            # working 事件意味着 fake 已进入挂起步骤）再断连：
                            # 续答流的首个事件是存量 Task 的 waiting-input 快照
                            # 回显，此刻断连会抢先于在途执行。
                            is_progress_event = chunk.get("type") == "progress"
                            is_working_state = chunk.get("state") == "working"
                            has_execution_text = bool(chunk.get("text"))
                            if all((is_progress_event, is_working_state, has_execution_text)):
                                break
            # 等服务端察觉断连并级联取消
            for _ in range(300):
                if fake.cancelled_task_ids:
                    break
                await asyncio.sleep(0.05)

        assert fake.cancelled_task_ids == [route.task_id], "在途下游 Task 必须被 A2A 原生取消"
        # 等取消写回（时点三）完成：执行记录标记 + 会话状态写回"已取消"。
        for _ in range(300):
            executions = [
                e for e in instance.executions_for_session(session_id) if e.get("downstream_task") == route.task_id
            ]
            state = instance.sessions.get(session_id)
            execution_was_cancelled = bool(executions) and executions[0]["stopped_by_cancel"]
            session_was_cancelled = state is not None and state.status is SessionStatus.CANCELLED
            if execution_was_cancelled and session_was_cancelled:
                break
            await asyncio.sleep(0.05)
        executions = [
            e for e in instance.executions_for_session(session_id) if e.get("downstream_task") == route.task_id
        ]
        assert executions and executions[0]["stopped_by_cancel"] is True
        # 运行控制侧：本 Session 的 Run 实例被通知停止（端口释放）。
        for _ in range(100):
            import socket

            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
                sock.settimeout(0.5)
                if sock.connect_ex(("127.0.0.1", run_port)) != 0:
                    break
            await asyncio.sleep(0.1)
        else:
            raise AssertionError("取消级联未停止本 Session 的 Run 实例")
        state = instance.sessions[session_id]
        assert state.status is SessionStatus.CANCELLED
        # 幂等收尾：确保实例停止后句柄释放（Windows 文件锁在句柄关闭后释放）。
        await instance.run_control.stop_run(outcome.handle_id)
