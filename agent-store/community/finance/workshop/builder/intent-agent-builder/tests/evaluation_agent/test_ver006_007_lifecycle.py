"""VER-006 / VER-007：A2A 原生取消传播与 Session 清理通知的契约测试。"""

from __future__ import annotations

import asyncio
import json

import httpx

from evaluation_agent.agent import SHELL_PROGRESS_PATH
from evaluation_agent.assembly import assemble
from tests.evaluation_agent.conftest import (
    RunningAssembly,
    a2a_cancel,
    a2a_send,
    a2a_stream_collect,
    task_id_from_event,
)


async def test_ver_006_a2a_cancel_stops_execution_and_preserves_files(deployment_config, injected_credentials):
    """VER-006：A2A 原生 Task 取消传播到执行过程；执行停止，已写文件保留。"""
    assembly = await assemble(
        deployment_config,
        instance_overrides={"execution_steps": 200, "step_delay_seconds": 0.05},
    )
    instance = assembly.instance
    discovered: dict[str, str] = {}

    def capture_task_id(event: dict) -> None:
        task_id = task_id_from_event(event)
        if task_id and "task_id" not in discovered:
            discovered["task_id"] = task_id

    async with RunningAssembly(assembly) as running:
        async with httpx.AsyncClient() as client:
            stream_task = asyncio.create_task(
                a2a_stream_collect(
                    client,
                    running.a2a_rpc_url,
                    "执行一个长时间评测",
                    "bs-cancel",
                    on_event=capture_task_id,
                )
            )
            # 等待 Task 建立、执行真正开始且已写入工作区进度文件
            workspace_file = assembly.lifecycle.workspace_root() / SHELL_PROGRESS_PATH
            for _ in range(200):
                task_id = discovered.get("task_id")
                has_task_id = bool(task_id)
                is_tracked_execution = task_id in instance.executions
                has_workspace_progress = workspace_file.is_file()
                if all((has_task_id, is_tracked_execution, has_workspace_progress)):
                    break
                await asyncio.sleep(0.05)
            else:
                stream_task.cancel()
                raise AssertionError("执行未开始或进度文件未写入，无法验证取消语义")

            task_id = discovered["task_id"]
            cancel_response = await a2a_cancel(client, running.a2a_rpc_url, task_id)
            wire = await asyncio.wait_for(stream_task, timeout=20.0)

    cancel_payload = cancel_response.json()
    assert cancel_response.status_code == 200
    assert "error" not in cancel_payload, f"A2A tasks/cancel 被拒: {json.dumps(cancel_payload)[:300]}"

    execution = instance.executions[task_id]
    assert execution["started"] is True
    assert execution["stopped_by_cancel"] is True, "取消信号未传播到执行过程"
    assert execution["completed"] is False, "取消后执行不应继续跑完"
    assert workspace_file.is_file(), "取消删除了已写入的工作区文件"
    assert "取消" in wire or "cancel" in wire.lower(), f"流式响应未体现取消语义: {wire[:300]}"


async def test_ver_007_session_cleanup_idempotent_and_preserves_workspace(deployment_config, injected_credentials):
    """VER-007：Session 清理后状态清空、工作区文件保留、重复清理幂等。"""
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-clean"

    async with RunningAssembly(assembly) as running:
        async with httpx.AsyncClient() as client:
            # 建立带持久化状态与工作区文件的 Agent Session
            wire = await a2a_stream_collect(
                client,
                running.a2a_rpc_url,
                "建立会话",
                session_id,
            )
            assert wire, "流式调用未返回任何事件"
            assert await assembly.state_store.load(session_id) is not None
            workspace_file = assembly.lifecycle.workspace_root() / SHELL_PROGRESS_PATH
            assert workspace_file.is_file()

            # 清理通知经 /reset_conversation 到达（只清理本 Agent Session）
            first = await client.post(
                f"{running.app_base}/reset_conversation",
                json={"conversation_id": session_id},
                timeout=5.0,
            )
            assert first.status_code == 200

            assert await assembly.state_store.load(session_id) is None
            assert session_id not in instance.sessions
            assert workspace_file.is_file(), "清理通知删除了工作区文件"

            # 重复清理：HTTP 路径与生命周期路径均幂等，不报错
            second = await client.post(
                f"{running.app_base}/reset_conversation",
                json={"conversation_id": session_id},
                timeout=5.0,
            )
            assert second.status_code == 200

    outcome_first = await assembly.lifecycle.handle_cleanup_notification(session_id)
    outcome_second = await assembly.lifecycle.handle_cleanup_notification(session_id)
    assert outcome_first.repeated is True  # 此前已经清理过一次
    assert outcome_second.repeated is True
    assert outcome_second.workspace_preserved is True
    assert workspace_file.is_file()

    # 对从未存在的 Session 清理也不报错（幂等边界）
    outcome_unknown = await assembly.lifecycle.handle_cleanup_notification("bs-unknown")
    assert outcome_unknown.repeated is False
    assert outcome_unknown.cleared_in_memory is False
    assert outcome_unknown.cleared_persisted is False


async def test_ver_007_reset_only_clears_own_session(deployment_config, injected_credentials):
    """VER-007 边界：/reset_conversation 只清理目标 Session，不影响其它会话。"""
    assembly = await assemble(deployment_config)
    async with RunningAssembly(assembly) as running:
        async with httpx.AsyncClient() as client:
            await a2a_send(client, running.a2a_rpc_url, "会话甲", "bs-keep-a")
            await a2a_send(client, running.a2a_rpc_url, "会话乙", "bs-keep-b")
            assert await assembly.state_store.load("bs-keep-a") is not None
            assert await assembly.state_store.load("bs-keep-b") is not None

            response = await client.post(
                f"{running.app_base}/reset_conversation",
                json={"conversation_id": "bs-keep-a"},
                timeout=5.0,
            )
            assert response.status_code == 200
            assert await assembly.state_store.load("bs-keep-a") is None
            kept = await assembly.state_store.load("bs-keep-b")
            assert kept is not None and kept["turns"] == 1
