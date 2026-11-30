"""FEAT-002 VER-004 前段：Session 全量模型与 State 纪律统一入口的契约测试（T001/TEST-001）。

覆盖：合法模型往返序列化无损；字段白名单（白名单外字段拒绝）；材料/结果引用
只存工作区相对路径（绝对路径与 ``..`` 逃逸在模型期拒绝）；自由文本中的凭据
模式与服务端绝对路径在写回前规整化（脱敏）；体积超限显式拒绝；持久化内容
扫描无违规。
"""

from __future__ import annotations

import pytest
from finance_builder_base.contracts import ResourceKind, ResourceRef, sanitize_public_text
from pydantic import ValidationError

from orchestrator.assembly import assemble
from orchestrator.session.state import (
    MAX_STATE_BYTES,
    AgentResultRefs,
    AgentResultSummary,
    ConversationMessage,
    CorrectionBudget,
    EvaluationAttribution,
    PendingQuestion,
    SessionState,
    SessionStateDisciplineError,
    SessionStatus,
    enforce_state_discipline,
)


def _full_session(session_id: str = "bs-model") -> SessionState:
    """全字段填充的合法 Session State（L1 §3.3 全部契约字段）。"""
    return SessionState(
        session_id=session_id,
        status=SessionStatus.RUNNING,
        user_goal="构建一个客服 Intent Agent",
        acceptance_goal="评测准确率不低于 0.9",
        history=[
            ConversationMessage(role="user", content="构建一个客服 Intent Agent"),
            ConversationMessage(role="assistant", content="本轮执行完成（2 个步骤）。"),
        ],
        material_refs=[
            ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="materials/intents.csv"),
            ResourceRef(kind=ResourceKind.HTTP, locator="https://example.com/spec"),
        ],
        agent_result_refs=AgentResultRefs(
            intent_ingestion=[ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="results/ingestion.json")],
            evaluation=[ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="results/eval.json")],
        ),
        recent_agent_results=[
            AgentResultSummary(
                agent_id="intent-ingestion",
                state="completed",
                payload_json='[{"status":"not_conflict"}]',
            )
        ],
        artifact_refs=[
            ResourceRef(
                kind=ResourceKind.WORKSPACE_PATH,
                locator="orchestration/shell-progress.txt",
            )
        ],
        current_step="evaluation",
        next_step_candidates=["intent-agent-developer"],
        stop_position="round-end",
        evaluation_attribution=EvaluationAttribution(
            summary="意图层级冲突",
            categories=["intent-hierarchy"],
            related_agent="intent-ingestion",
        ),
        correction_budget=CorrectionBudget(system_default=3, user_override=5, used_rounds=1),
        best_candidate_artifact=ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="artifacts/candidate-1/"),
        pending_questions=[PendingQuestion(question="缺少测试集", reason="无法评测")],
    )


async def test_full_model_round_trip_lossless(deployment_config, injected_credentials):
    """全量模型经统一纪律入口 + 持久化往返：全部契约字段无损恢复。"""
    assembly = await assemble(deployment_config)
    store = assembly.state_store
    original = _full_session()

    await store.save("bs-model", original)
    restored = await store.restore_or_raise("bs-model")

    assert restored == original, "全量模型往返序列化必须无损"
    assert restored.correction_budget.effective_limit == 5
    assert restored.agent_result_refs.intent_ingestion[0].locator == "results/ingestion.json"
    assert restored.recent_agent_results[0].agent_id == "intent-ingestion"
    assert restored.recent_agent_results[0].payload_json == ('[{"status":"not_conflict"}]')
    assert restored.pending_questions[0].question == "缺少测试集"


def test_recent_agent_results_are_bounded_and_require_json_containers():
    """跨轮结果只接受最多三个、有效 JSON 容器形状的有界摘要。"""

    valid = AgentResultSummary(
        agent_id="data-factory",
        state="completed",
        payload_json="[]",
    )
    with pytest.raises(ValidationError):
        SessionState(session_id="bs-too-many-results", recent_agent_results=[valid] * 4)
    with pytest.raises(ValidationError):
        AgentResultSummary(
            agent_id="intent-ingestion",
            state="completed",
            payload_json="not-json",
        )
    with pytest.raises(ValidationError):
        AgentResultSummary(
            agent_id="intent-ingestion",
            state="completed",
            payload_json='"not-a-container"',
        )


def test_legacy_session_without_recent_agent_results_loads_without_migration():
    """新增摘要字段对旧 Checkpoint 向后兼容，缺失时恢复为空窗口。"""

    restored = SessionState.model_validate({"session_id": "bs-legacy"})

    assert restored.recent_agent_results == []


def test_unknown_field_rejected_by_whitelist():
    """字段白名单：白名单外字段在模型校验期显式拒绝。"""
    with pytest.raises(ValidationError):
        SessionState.model_validate({"session_id": "bs-x", "arbitrary_blob": "not-in-contract"})
    with pytest.raises(ValidationError):
        ConversationMessage.model_validate({"role": "user", "content": "x", "raw_prompt": "not-in-contract"})


def test_absolute_path_and_escape_references_rejected():
    """材料/结果引用只存工作区相对路径：绝对路径与 .. 逃逸在模型期拒绝。"""
    for locator in ("D:/srv/materials/a.csv", "/home/user/a.csv", "../outside/a.csv"):
        with pytest.raises(ValidationError):
            ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=locator)


async def test_free_text_credentials_and_paths_normalized_on_write(deployment_config, injected_credentials):
    """自由文本违规内容写回前规整化：凭据模式与绝对路径被脱敏，持久化无残留。"""
    assembly = await assemble(deployment_config)
    store = assembly.state_store
    state = SessionState(
        session_id="bs-discipline",
        user_goal="把日志写到 D:/srv/secret/out.log 并用 api_key=sk-abc123 调用",
        history=[ConversationMessage(role="user", content="密码是 password: hunter2，文件在 /home/user/材料.csv")],
    )

    await store.save("bs-discipline", state)
    restored = await store.restore_or_raise("bs-discipline")

    # 规整化：凭据模式与绝对路径被脱敏（不是放行，也不是整轮拒绝）
    assert "sk-abc123" not in restored.user_goal
    assert "hunter2" not in restored.history[0].content
    assert "<redacted-credential>" in restored.user_goal
    assert "<redacted-path>" in restored.history[0].content

    # 持久化内容纪律扫描：与脱敏结果恒等，无任何违规残留
    raw = await store.kv.get("orchestrator:session:bs-discipline")
    assert sanitize_public_text(raw) == raw
    assert len(raw.encode("utf-8")) <= MAX_STATE_BYTES


async def test_oversized_state_rejected(deployment_config, injected_credentials):
    """体积上限：超限写入显式拒绝，不落盘、不截断伪装成功。"""
    assembly = await assemble(deployment_config)
    store = assembly.state_store
    state = SessionState(
        session_id="bs-oversize",
        history=[ConversationMessage(role="user", content="x" * (MAX_STATE_BYTES + 1024))],
    )
    with pytest.raises(SessionStateDisciplineError) as excinfo:
        await store.save("bs-oversize", state)
    assert excinfo.value.detail.code == "orchestrator.session_state_too_large"
    assert await store.load("bs-oversize") is None, "超限写入不得落盘"


def test_discipline_entry_is_deterministic_and_idempotent():
    """统一纪律入口：合法状态恒等通过，规整化幂等。"""
    state = _full_session()
    once = enforce_state_discipline(state)
    twice = enforce_state_discipline(once)
    assert once == twice
    assert once.user_goal == state.user_goal
