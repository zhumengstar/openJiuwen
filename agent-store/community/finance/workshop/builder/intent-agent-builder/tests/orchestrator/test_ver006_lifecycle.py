"""VER-006：Session 清理通知处理（幂等、保留工作区文件）的契约测试。"""

from __future__ import annotations

import httpx

from orchestrator.agent import SHELL_PROGRESS_PATH
from orchestrator.assembly import assemble
from tests.orchestrator.conftest import (
    RunningAssembly,
    post_query,
    trusted_headers,
    user_turns,
)


async def test_ver_006_session_cleanup_idempotent_and_preserves_workspace(
    deployment_config, injected_credentials, workspace_factory
):
    """VER-006：Session 清理后状态清空、工作区文件保留、重复清理幂等。"""
    workspace = workspace_factory("w-clean")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-clean"

    async with RunningAssembly(assembly) as running:
        async with httpx.AsyncClient() as client:
            # 建立带持久化状态与工作区文件的 Agent Session（经对外 /query 入口）
            chunks = await post_query(running.app_base, session_id, "建立会话", workspace=workspace)
            assert chunks, "/query 未返回任何消息块"
            assert await assembly.state_store.load(session_id) is not None
            workspace_file = workspace / SHELL_PROGRESS_PATH
            assert workspace_file.is_file()

            # 清理通知经 /reset_conversation 到达（只清理本 Agent Session）
            first = await client.post(
                f"{running.app_base}/reset_conversation",
                json={"conversation_id": session_id},
                headers=trusted_headers(),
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
                headers=trusted_headers(),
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


async def test_ver_006_reset_only_clears_own_session(deployment_config, injected_credentials, workspace_factory):
    """VER-006 边界：/reset_conversation 只清理目标 Session，不影响其它会话。"""
    workspace = workspace_factory("w-keep")
    assembly = await assemble(deployment_config)
    async with RunningAssembly(assembly) as running:
        async with httpx.AsyncClient() as client:
            await post_query(running.app_base, "bs-keep-a", "会话甲", workspace=workspace)
            await post_query(running.app_base, "bs-keep-b", "会话乙", workspace=workspace)
            assert await assembly.state_store.load("bs-keep-a") is not None
            assert await assembly.state_store.load("bs-keep-b") is not None

            response = await client.post(
                f"{running.app_base}/reset_conversation",
                json={"conversation_id": "bs-keep-a"},
                headers=trusted_headers(),
                timeout=5.0,
            )
            assert response.status_code == 200
            assert await assembly.state_store.load("bs-keep-a") is None
            kept = await assembly.state_store.load("bs-keep-b")
            assert kept is not None and user_turns(kept) == 1
