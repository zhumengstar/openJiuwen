"""FEAT-002 VER-003：重启恢复、占位格式显式迁移与损坏显式报错的契约测试（T003/TEST-003）。

覆盖：重启后全量模型全部契约字段恢复；FEAT-001 占位 ``turns`` 格式显式一次性
迁移（turns 计数入摘要、artifacts 入产物引用、last_query 入历史，不静默丢数据）；
迁移失败、JSON 损坏、版本不兼容、字段校验失败均显式报错，不伪装空上下文。
"""

from __future__ import annotations

import json

import pytest

from orchestrator.assembly import assemble
from orchestrator.session.checkpointer import SessionRecoveryError
from orchestrator.session.state import SessionState, SessionStatus
from tests.orchestrator.conftest import user_turns
from tests.orchestrator.test_session_state_model import _full_session


async def test_restart_recovers_all_contract_fields(deployment_config, injected_credentials):
    """VER-003：进程重启后同一 Builder Session 的全部契约字段完整恢复。"""
    first = await assemble(deployment_config)
    original = _full_session("bs-restart-full")
    await first.state_store.save("bs-restart-full", original)

    # 模拟进程重启：同一部署配置全新装配（新实例、新存储连接、同一持久化目录）
    second = await assemble(deployment_config)
    assert second.instance.instance_token != first.instance.instance_token
    assert "bs-restart-full" not in second.instance.sessions

    restored = await second.instance.restore_session("bs-restart-full")
    assert restored == original, "重启后全量模型必须全字段无损恢复"
    assert restored.evaluation_attribution.related_agent == "intent-ingestion"
    assert restored.correction_budget.user_override == 5
    assert restored.best_candidate_artifact.locator == "artifacts/candidate-1/"
    assert second.instance.sessions["bs-restart-full"] == original


async def test_legacy_placeholder_state_migrated_explicitly(deployment_config, injected_credentials):
    """VER-003：FEAT-001 占位 turns 格式显式一次性迁移，不静默丢数据。"""
    assembly = await assemble(deployment_config)
    store = assembly.state_store
    legacy = {
        "turns": 3,
        "artifacts": ["orchestration/shell-progress.txt"],
        "last_query": "最后一轮的问题",
    }
    await store.kv.set("orchestrator:session:bs-legacy", json.dumps(legacy, ensure_ascii=False))

    migrated = await store.restore_or_raise("bs-legacy")

    # turns 计数并入摘要记录（不丢轮次信息），last_query 迁入对话历史
    assert migrated.summary is not None
    assert migrated.summary.covered_messages == 3
    assert "migrated-from-feat001-placeholder" in migrated.summary.note
    assert user_turns(migrated) == 1
    assert migrated.history[0].content == "最后一轮的问题"
    # artifacts 迁移为工作区相对产物引用
    assert [ref.locator for ref in migrated.artifact_refs] == ["orchestration/shell-progress.txt"]
    assert migrated.schema_version == "1.0"
    assert migrated.session_id == "bs-legacy", "占位迁移以读取 key 为身份绑定"

    # 迁移后的模型可经正常写回路径升级持久化（一次性升级，再读是新格式）
    await store.save("bs-legacy", migrated)
    raw = await store.kv.get("orchestrator:session:bs-legacy")
    assert json.loads(raw)["schema_version"] == "1.0"
    reloaded = await store.restore_or_raise("bs-legacy")
    assert reloaded == migrated


async def test_legacy_placeholder_migration_failure_is_explicit(deployment_config, injected_credentials):
    """VER-003：占位数据形状不符时迁移失败显式报错，不 fallback 空状态。"""
    assembly = await assemble(deployment_config)
    store = assembly.state_store
    bad_cases = {
        "bs-legacy-bad-turns": {"turns": "three", "artifacts": [], "last_query": ""},
        "bs-legacy-bad-artifact": {
            "turns": 1,
            "artifacts": ["/home/user/abs.csv"],
            "last_query": "",
        },
    }
    for session_id, payload in bad_cases.items():
        await store.kv.set(f"orchestrator:session:{session_id}", json.dumps(payload, ensure_ascii=False))
        with pytest.raises(SessionRecoveryError) as excinfo:
            await store.restore_or_raise(session_id)
        assert excinfo.value.detail.code == "orchestrator.session_recovery_failed"
        assert session_id not in assembly.instance.sessions


async def test_unsupported_schema_version_is_explicit(deployment_config, injected_credentials):
    """VER-003：schema_version 不兼容显式报错（区别于一般损坏），不伪装恢复。"""
    assembly = await assemble(deployment_config)
    store = assembly.state_store
    state = SessionState(session_id="bs-future")
    payload = state.to_persisted_dict()
    payload["schema_version"] = "99.0"
    await store.kv.set("orchestrator:session:bs-future", json.dumps(payload, ensure_ascii=False))
    with pytest.raises(SessionRecoveryError) as excinfo:
        await store.restore_or_raise("bs-future")
    assert excinfo.value.detail.code == "orchestrator.session_version_unsupported"


async def test_field_validation_failure_is_explicit_not_empty_fallback(deployment_config, injected_credentials):
    """VER-003：持久化字段校验失败（非法引用/白名单外字段）显式报错。"""
    assembly = await assemble(deployment_config)
    store = assembly.state_store
    state = SessionState(session_id="bs-invalid")
    payload = state.to_persisted_dict()
    payload["material_refs"] = [{"kind": "workspace-path", "locator": "/etc/passwd"}]
    await store.kv.set("orchestrator:session:bs-invalid", json.dumps(payload, ensure_ascii=False))
    with pytest.raises(SessionRecoveryError) as excinfo:
        await store.restore_or_raise("bs-invalid")
    assert excinfo.value.detail.code == "orchestrator.session_recovery_failed"
    assert "bs-invalid" not in assembly.instance.sessions


async def test_identity_mismatch_rejected_on_load_and_save(deployment_config, injected_credentials):
    """VER-003 隔离加固：恢复/写入身份必须与存储 key 绑定，不一致按损坏报错。"""
    assembly = await assemble(deployment_config)
    store = assembly.state_store

    # load 侧：key A 的载荷写着 B 的身份 → 显式报错，不返回 B 的目标、不占 A 的槽位
    foreign = SessionState(session_id="bs-b", user_goal="B-private-goal")
    await store.kv.set(
        "orchestrator:session:bs-a",
        json.dumps(foreign.to_persisted_dict(), ensure_ascii=False),
    )
    with pytest.raises(SessionRecoveryError) as load_error:
        await store.load("bs-a")
    assert load_error.value.detail.code == "orchestrator.session_identity_mismatch"
    assert "bs-a" not in assembly.instance.sessions

    # save 侧：模型身份与 key 不符 → 拒绝写入，不落盘
    with pytest.raises(SessionRecoveryError) as save_error:
        await store.save("bs-c", SessionState(session_id="bs-d"))
    assert save_error.value.detail.code == "orchestrator.session_identity_mismatch"
    assert await store.load("bs-c") is None


async def test_recovered_session_continues_after_restart(deployment_config, injected_credentials, workspace_factory):
    """VER-003+VER-001 衔接：重启恢复后同 Session 继续 query，历史在恢复现场上延续。"""
    workspace = workspace_factory("w-restart-continue")
    first = await assemble(deployment_config)
    result = await first.instance.a2a_invoke(
        {
            "query": "重启前的一轮",
            "task_id": "t-rc-1",
            "sessionId": "bs-restart-continue",
            "workspace_root": str(workspace),
        }
    )
    assert result.sessionId == "bs-restart-continue"

    second = await assemble(deployment_config)
    result = await second.instance.a2a_invoke(
        {
            "query": "重启后的一轮",
            "task_id": "t-rc-2",
            "sessionId": "bs-restart-continue",
            "workspace_root": str(workspace),
        }
    )
    assert result.sessionId == "bs-restart-continue"
    state = second.instance.sessions["bs-restart-continue"]
    assert user_turns(state) == 2, "重启后未在恢复的 Session 现场上继续"
    assert state.user_goal == "重启前的一轮"
    assert state.status is SessionStatus.WAITING_INPUT
    persisted = await second.state_store.restore_or_raise("bs-restart-continue")
    assert persisted == state
