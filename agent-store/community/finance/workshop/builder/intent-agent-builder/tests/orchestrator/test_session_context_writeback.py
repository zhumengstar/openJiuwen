"""FEAT-002 VER-001 / VER-005：上下文组装与三时点写回的契约测试（T004/TEST-004）。

覆盖：同一 Builder Session 多次 query 共享恢复的 Session（目标、历史、产物引用
跨轮延续，工作上下文含最新 query + 必要历史 + 材料/结果引用）；不同 Builder
Session 上下文互不可见；本轮结束/等待输入/取消三个时点的写回（会话状态、停止
位置、待答问题）与最新工作上下文一致。
"""

from __future__ import annotations

import asyncio
import json

import pytest
from finance_builder_base.contracts import sanitize_public_text
from pydantic import ValidationError

from orchestrator.agent import SHELL_PROGRESS_PATH
from orchestrator.assembly import assemble
from orchestrator.session.context import STOP_ROUND_END, build_working_context
from orchestrator.session.state import PendingQuestion, SessionStatus
from tests.orchestrator.conftest import user_turns


async def _run_query(instance, session_id, text, workspace, cancel_event=None):
    messages = []
    async for message, _ in instance.handle_query(
        [{"role": "user", "content": text}],
        session_id,
        cancel_event or asyncio.Event(),
        workspace_root=str(workspace),
    ):
        messages.append(message)
    return messages


async def test_same_session_queries_share_restored_session(deployment_config, injected_credentials, workspace_factory):
    """VER-001：同一 Builder Session 多次 query 共享恢复的 Session，不重复提交。"""
    workspace = workspace_factory("w-share")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-share"

    await _run_query(instance, session_id, "构建客服 Intent Agent", workspace)
    await _run_query(instance, session_id, "补充材料 materials/faq.csv", workspace)

    state = instance.sessions[session_id]
    # 跨轮延续：首轮建立的用户目标保留，两轮历史都在，产物引用在
    assert state.user_goal == "构建客服 Intent Agent"
    assert user_turns(state) == 2
    assert state.history[-2].content == "补充材料 materials/faq.csv"
    assert [ref.locator for ref in state.artifact_refs] == [SHELL_PROGRESS_PATH]

    # 工作上下文：最新 query + 必要历史 + 结果/产物引用 + Session State
    context = build_working_context(state, latest_query="补充材料 materials/faq.csv")
    assert context.latest_query == "补充材料 materials/faq.csv"
    assert context.user_goal == "构建客服 Intent Agent"
    assert len(context.history) == 4
    assert [ref.locator for ref in context.artifact_refs] == [SHELL_PROGRESS_PATH]

    # 内存与持久化一致（写回的 Session 同样共享恢复）
    persisted = await assembly.state_store.restore_or_raise(session_id)
    assert persisted == state


async def test_different_sessions_are_isolated(deployment_config, injected_credentials, workspace_factory):
    """VER-001 边界：不同 Builder Session 的上下文互不可见。"""
    workspace_a = workspace_factory("w-iso-a")
    workspace_b = workspace_factory("w-iso-b")
    assembly = await assemble(deployment_config)
    instance = assembly.instance

    await _run_query(instance, "bs-iso-a", "甲会话的目标", workspace_a)
    await _run_query(instance, "bs-iso-b", "乙会话的目标", workspace_b)

    state_a = instance.sessions["bs-iso-a"]
    state_b = instance.sessions["bs-iso-b"]
    assert state_a.user_goal == "甲会话的目标"
    assert state_b.user_goal == "乙会话的目标"
    assert all("乙" not in message.content for message in state_a.history)
    assert all("甲" not in message.content for message in state_b.history)
    persisted_a = await assembly.state_store.restore_or_raise("bs-iso-a")
    persisted_b = await assembly.state_store.restore_or_raise("bs-iso-b")
    assert persisted_a.user_goal == "甲会话的目标"
    assert persisted_b.user_goal == "乙会话的目标"
    # 工作上下文视图按 Session 隔离
    context_a = build_working_context(state_a)
    assert context_a.user_goal == "甲会话的目标"
    assert all("乙" not in message.content for message in context_a.history)


async def test_write_back_at_round_end(deployment_config, injected_credentials, workspace_factory):
    """VER-005 时点一：本轮结束写回（状态等待输入、停止位置 round-end、历史一致）。"""
    workspace = workspace_factory("w-wb-end")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-wb-end"

    chunks = await _run_query(instance, session_id, "正常完成的一轮", workspace)
    assert chunks[-1]["stopped_by_disconnect"] is False

    state = instance.sessions[session_id]
    assert state.status is SessionStatus.WAITING_INPUT
    assert state.stop_position == STOP_ROUND_END
    assert state.history[-1].role == "assistant", "本轮回复必须写入历史"
    # 写回内容与最新工作上下文一致
    context = build_working_context(state, latest_query="正常完成的一轮")
    assert context.status is SessionStatus.WAITING_INPUT
    assert context.stop_position == STOP_ROUND_END
    persisted = await assembly.state_store.restore_or_raise(session_id)
    assert persisted == state


async def test_write_back_at_cancel(deployment_config, injected_credentials, workspace_factory):
    """VER-005 时点三：取消写回（状态已取消、停止位置为当前步骤；文件与历史保留）。"""
    workspace = workspace_factory("w-wb-cancel")
    assembly = await assemble(
        deployment_config,
        instance_overrides={"execution_steps": 5, "step_delay_seconds": 0.0},
    )
    instance = assembly.instance
    session_id = "bs-wb-cancel"

    cancelled = asyncio.Event()
    cancelled.set()
    chunks = await _run_query(instance, session_id, "会被取消的一轮", workspace, cancel_event=cancelled)
    assert chunks[-1]["stopped_by_disconnect"] is True

    state = instance.sessions[session_id]
    assert state.status is SessionStatus.CANCELLED
    assert state.stop_position == state.current_step != ""
    assert user_turns(state) == 1, "取消不丢弃本轮用户 query"
    assert (workspace / SHELL_PROGRESS_PATH).is_file(), "取消不删除已写入的工作区文件"
    persisted = await assembly.state_store.restore_or_raise(session_id)
    assert persisted == state

    # 取消后同一 Builder Session 的后续 query 在恢复现场上继续（L1 §3.5）
    chunks = await _run_query(instance, session_id, "取消后的继续", workspace)
    assert chunks[-1]["stopped_by_disconnect"] is False
    state = instance.sessions[session_id]
    assert state.status is SessionStatus.WAITING_INPUT
    assert user_turns(state) == 2


async def test_write_back_at_waiting_input(deployment_config, injected_credentials, workspace_factory):
    """VER-005 时点二：等待输入经正式写回入口（临界区/代际/压缩/纪律同等级链路）。

    反问决策由 FEAT-004 发起；本期交付正式写回入口 ``request_user_input``，
    本测试走该入口而非手工拼装私有内部。
    """
    workspace = workspace_factory("w-wb-waiting")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-wb-waiting"

    await _run_query(instance, session_id, "我的材料还没准备好", workspace)

    written = await instance.request_user_input(
        session_id,
        [PendingQuestion(question="请提供测试集", reason="缺少评测材料")],
    )
    assert written is True

    state = instance.sessions[session_id]
    assert state.status is SessionStatus.WAITING_INPUT
    assert state.stop_position == state.current_step != ""
    assert [q.question for q in state.pending_questions] == ["请提供测试集"]
    # 内存与持久化一致（正式入口的规范化模型是唯一有效状态）
    persisted = await assembly.state_store.restore_or_raise(session_id)
    assert persisted == state
    # 写回的待答问题与最新工作上下文一致
    context = build_working_context(persisted)
    assert [q.question for q in context.pending_questions] == ["请提供测试集"]
    assert context.status is SessionStatus.WAITING_INPUT


async def test_waiting_input_write_back_dropped_after_session_clear(
    deployment_config, injected_credentials, workspace_factory
):
    """VER-005 时点二边界：在途代际已推进（Session 已清理）时等待输入写回被丢弃。"""
    workspace = workspace_factory("w-wb-waiting-drop")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-wb-waiting-drop"

    await _run_query(instance, session_id, "建立会话", workspace)
    stale_generation = instance.lifecycle.session_generation(session_id)
    await instance.clear_session(session_id)

    written = await instance.request_user_input(
        session_id,
        [PendingQuestion(question="请提供测试集")],
        expected_generation=stale_generation,
    )
    assert written is False, "代际已推进的在途等待输入写回必须被丢弃"
    assert session_id not in instance.sessions
    assert await assembly.state_store.load(session_id) is None


async def test_memory_and_persisted_state_both_disciplined(deployment_config, injected_credentials, workspace_factory):
    """VER-004 加固：生产 query 后内存与持久化 Session 同时无凭据/绝对路径。"""
    workspace = workspace_factory("w-discipline-e2e")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-discipline-e2e"

    await _run_query(
        instance,
        session_id,
        "用 api_key=sk-live-value 处理 D:/private/data.csv 里的材料",
        workspace,
    )

    # 内存 Session 与持久化 Session 一致且同为规范化结果
    state = instance.sessions[session_id]
    persisted = await assembly.state_store.restore_or_raise(session_id)
    assert persisted == state
    memory_wire = json.dumps(state.model_dump(mode="json"), ensure_ascii=False)
    persisted_raw = await assembly.state_store.kv.get(f"orchestrator:session:{session_id}")
    for wire in (memory_wire, persisted_raw):
        assert "sk-live-value" not in wire
        assert "D:/private" not in wire
        assert sanitize_public_text(wire) == wire
    # 工作上下文视图同样不暴露原始违规内容
    context = build_working_context(state)
    context_wire = json.dumps(context.model_dump(mode="json"), ensure_ascii=False)
    assert "sk-live-value" not in context_wire


async def test_working_context_is_deeply_read_only(deployment_config, injected_credentials, workspace_factory):
    """VER-001 视图加固：经 WorkingContext 的修改尝试被拒绝（深度只读闭环）。

    不只断言"原 Session 未被连带修改"——修改视图本身的尝试必须抛错。
    """
    workspace = workspace_factory("w-view-immutable")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-view-immutable"

    await _run_query(instance, session_id, "构建客服 Intent Agent", workspace)
    state = instance.sessions[session_id]
    before = state.model_dump(mode="json")

    context = build_working_context(state, latest_query="构建客服 Intent Agent")

    # 视图自身 frozen：字段重赋值被拒绝
    with pytest.raises(ValidationError):
        context.user_goal = "mutated"
    # 集合为 tuple：不可追加
    with pytest.raises(AttributeError):
        context.history.append("mutated")
    # 嵌套模型为 frozen 快照 DTO：字段改写被拒绝
    with pytest.raises(ValidationError):
        context.history[0].content = "mutated"
    with pytest.raises(ValidationError):
        context.artifact_refs[0].locator = "mutated.txt"
    with pytest.raises(ValidationError):
        context.correction_budget.used_rounds = 99
    # 嵌套集合为 tuple：不可追加
    with pytest.raises(AttributeError):
        context.agent_result_refs.evaluation.append("injected")

    # 视图值与原 Session 内容一致（深拷贝快照，不是空壳）
    assert context.user_goal == "构建客服 Intent Agent"
    assert context.history[0].content == "构建客服 Intent Agent"
    assert state.model_dump(mode="json") == before, "视图操作不得改变 Session State"
