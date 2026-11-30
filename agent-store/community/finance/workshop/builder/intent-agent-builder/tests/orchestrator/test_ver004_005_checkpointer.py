"""VER-004 / VER-005 前段：持久化 Checkpointer、重启恢复与恢复失败的契约测试。"""

from __future__ import annotations

import pytest

from orchestrator.assembly import assemble
from orchestrator.session.checkpointer import (
    CheckpointerConfigError,
    SessionRecoveryError,
    SessionStateStore,
    create_checkpointer,
    session_state_dir,
)
from orchestrator.session.state import SessionState
from tests.orchestrator.conftest import user_turns


def _with_checkpointer(config_dict: dict, checkpointer_type: str, allow: bool) -> dict:
    updated = {**config_dict, "persistence": {**config_dict["persistence"]}}
    updated["persistence"]["checkpointer_type"] = checkpointer_type
    updated["persistence"]["allow_in_memory"] = allow
    return updated


async def test_ver_004_in_memory_checkpointer_rejected(deployment_dict, deployment_config):
    """VER-004：正式运行配置使用 in_memory Checkpointer 启动时报错。"""
    from orchestrator.config import OrchestratorDeploymentConfig

    config = OrchestratorDeploymentConfig.model_validate(_with_checkpointer(deployment_dict, "in_memory", allow=False))
    with pytest.raises(CheckpointerConfigError) as excinfo:
        await create_checkpointer(config)
    assert excinfo.value.detail.code == "orchestrator.checkpointer_in_memory"


async def test_ver_004_in_memory_warns_only_when_explicitly_allowed(deployment_dict):
    """VER-004：显式 allow_in_memory（本地调试）时告警而非静默。"""
    from orchestrator.config import OrchestratorDeploymentConfig

    config = OrchestratorDeploymentConfig.model_validate(_with_checkpointer(deployment_dict, "in_memory", allow=True))
    with pytest.warns(UserWarning, match="in_memory"):
        checkpointer = await create_checkpointer(config)
    assert checkpointer is not None


async def test_ver_005_persistence_checkpointer_uses_independent_dir(deployment_config, injected_credentials):
    """VER-005 前置：持久化 Checkpointer 接线到本 Agent 独立存储目录（SQLite）。"""
    checkpointer = await create_checkpointer(deployment_config)
    assert checkpointer is not None
    store = SessionStateStore.for_config(deployment_config)
    await store.ping()  # 触发建表
    state_dir = session_state_dir(deployment_config)
    assert state_dir.name == deployment_config.agent.id
    assert state_dir.parent.samefile(deployment_config.persistence.state_root)
    assert (state_dir / "checkpointer.db").is_file()


async def test_ver_005_restart_recovers_builder_session(deployment_config, injected_credentials, workspace_factory):
    """VER-005：进程重启后按同一 Builder Session 关联恢复已有 Agent Session。"""
    workspace = workspace_factory("w-restart")
    first = await assemble(deployment_config)
    result = await first.instance.a2a_invoke(
        {
            "query": "重启恢复探针",
            "task_id": "t-restart-1",
            "sessionId": "bs-restart",
            "workspace_root": str(workspace),
        }
    )
    assert result.sessionId == "bs-restart"

    # 模拟进程重启：同一部署配置全新装配（新实例、新存储连接、同一持久化目录）
    second = await assemble(deployment_config)
    assert second.instance.instance_token != first.instance.instance_token
    assert "bs-restart" not in second.instance.sessions

    restored = await second.instance.restore_session("bs-restart")
    assert user_turns(restored) == 1
    assert restored.history[0].content == "重启恢复探针"
    assert user_turns(second.instance.sessions["bs-restart"]) == 1


async def test_ver_005_recovery_failure_is_explicit(deployment_config, injected_credentials):
    """VER-005：恢复失败（状态损坏 / 会话缺失）显式报错，不伪装恢复成功。"""
    assembly = await assemble(deployment_config)
    store = assembly.state_store

    await store.save("bs-corrupted", SessionState(session_id="bs-corrupted"))
    await store.kv.set("orchestrator:session:bs-corrupted", "{corrupted-not-json")
    with pytest.raises(SessionRecoveryError) as corrupted:
        await store.restore_or_raise("bs-corrupted")
    assert corrupted.value.detail.code == "orchestrator.session_recovery_failed"

    with pytest.raises(SessionRecoveryError) as missing:
        await store.restore_or_raise("bs-never-existed")
    assert missing.value.detail.code == "orchestrator.session_not_found"
    # 伪装检查：失败后内存中不得出现凭空创建的空会话
    assert "bs-never-existed" not in assembly.instance.sessions
    assert "bs-corrupted" not in assembly.instance.sessions
