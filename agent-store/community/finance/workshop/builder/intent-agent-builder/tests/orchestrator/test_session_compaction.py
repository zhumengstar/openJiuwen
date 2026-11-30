"""FEAT-002 VER-002：确定性上下文压缩的契约测试（T002/TEST-002）。

覆盖：阈值触发（未超阈值不压缩）；最近消息窗口原样保留；受保护字段（用户目标、
验收目标、当前步骤、待回答问题、有效材料引用）不参与裁剪；较早有效信息压缩为
确定性规则式摘要且多次压缩确定性并入；摘要本身受 Session State 纪律约束（脱敏、
有界）；LLM 摘要扩展点协议可用（本期默认规则式）。
"""

from __future__ import annotations

import asyncio

from finance_builder_base.contracts import (
    ResourceKind,
    ResourceRef,
    sanitize_public_text,
)

from orchestrator.assembly import assemble
from orchestrator.config import CompactionSection, OrchestratorDeploymentConfig
from orchestrator.session.compaction import (
    compact_session_history,
    merge_summaries,
    rule_based_summary,
)
from orchestrator.session.context import build_working_context
from orchestrator.session.state import (
    MAX_SUMMARY_EXCERPTS,
    ConversationMessage,
    PendingQuestion,
    SessionState,
    SessionStatus,
    enforce_state_discipline,
)


def _populated_session(message_count: int) -> SessionState:
    """受保护字段全部填充 + message_count 条对话历史的 Session。"""
    return SessionState(
        session_id="bs-compact",
        status=SessionStatus.RUNNING,
        user_goal="构建客服 Intent Agent（用户目标）",
        acceptance_goal="准确率不低于 0.9（验收目标）",
        history=[
            ConversationMessage(
                role="user" if index % 2 == 0 else "assistant",
                content=f"第 {index} 条消息",
            )
            for index in range(message_count)
        ],
        material_refs=[ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="materials/intents.csv")],
        current_step="evaluation",
        pending_questions=[PendingQuestion(question="请确认意图层级", reason="存在冲突")],
    )


def test_below_threshold_not_compacted():
    """未超阈值：不压缩，历史原样保留。"""
    config = CompactionSection(message_threshold=10, recent_window=4)
    state = _populated_session(10)
    assert compact_session_history(state, config) is False
    assert len(state.history) == 10
    assert state.summary is None


def test_compaction_preserves_protected_fields_and_recent_window():
    """VER-002 核心：压缩后受保护字段全部保留，最近消息原样保留。"""
    config = CompactionSection(message_threshold=10, recent_window=4)
    state = _populated_session(20)
    original_recent = list(state.history[-4:])

    assert compact_session_history(state, config) is True

    # 最近消息窗口原样保留（逐条相等）
    assert state.history == original_recent
    # 受保护字段不参与裁剪
    assert state.user_goal == "构建客服 Intent Agent（用户目标）"
    assert state.acceptance_goal == "准确率不低于 0.9（验收目标）"
    assert state.current_step == "evaluation"
    assert [q.question for q in state.pending_questions] == ["请确认意图层级"]
    assert [ref.locator for ref in state.material_refs] == ["materials/intents.csv"]
    # 较早有效信息压缩为规则式摘要（确定性：覆盖数准确、含早期用户 query 摘录）
    assert state.summary is not None
    assert state.summary.covered_messages == 16
    assert "第 0 条消息" in state.summary.user_queries
    assert "第 14 条消息" in state.summary.user_queries

    # 工作上下文同样保留受保护字段与最近消息（供决策层消费的只读视图）
    context = build_working_context(state, latest_query="继续")
    assert context.user_goal == state.user_goal
    assert context.acceptance_goal == state.acceptance_goal
    assert context.current_step == "evaluation"
    assert [q.question for q in context.pending_questions] == [q.question for q in state.pending_questions]
    assert [ref.locator for ref in context.material_refs] == ["materials/intents.csv"]
    assert [(m.role, m.content) for m in context.history] == [(m.role, m.content) for m in original_recent]
    assert context.summary is not None
    assert context.summary.covered_messages == state.summary.covered_messages

    # 摘要本身受纪律约束：经统一入口后与脱敏恒等、条数有界
    disciplined = enforce_state_discipline(state)
    assert sanitize_public_text(disciplined.summary.note) == disciplined.summary.note
    assert len(disciplined.summary.user_queries) <= MAX_SUMMARY_EXCERPTS


def test_rule_based_summary_is_deterministic():
    """规则式摘要确定性：同样输入两次摘要完全一致；多轮压缩合并有界。"""
    messages = [ConversationMessage(role="user", content=f"问题 {i}") for i in range(MAX_SUMMARY_EXCERPTS * 3)]
    first = rule_based_summary(messages)
    second = rule_based_summary(messages)
    assert first == second
    assert first.covered_messages == len(messages)
    assert len(first.user_queries) == MAX_SUMMARY_EXCERPTS  # 有界

    merged = merge_summaries(first, rule_based_summary(messages[:10]))
    assert merged.covered_messages == len(messages) + 10
    assert len(merged.user_queries) <= MAX_SUMMARY_EXCERPTS


def test_summary_merge_at_cap_keeps_newest_excerpts():
    """摘要满上限后的有界保留：新压缩信息优先保留，最旧摘录淘汰，不全部消失。"""
    config = CompactionSection(message_threshold=4, recent_window=2)
    state = SessionState(session_id="bs-cap")
    # 第一次压缩：摘要填满 50 条（old-0..49）
    state.history = [ConversationMessage(role="user", content=f"old-{index}") for index in range(52)]
    assert compact_session_history(state, config) is True
    assert state.summary is not None
    assert len(state.summary.user_queries) == MAX_SUMMARY_EXCERPTS
    assert state.summary.covered_messages == 50

    # 第二次压缩：再并入 new-50/new-51（new-52/53 留在最近窗口）
    state.history = [
        *state.history,
        ConversationMessage(role="user", content="new-50"),
        ConversationMessage(role="user", content="new-51"),
        ConversationMessage(role="user", content="new-52"),
        ConversationMessage(role="user", content="new-53"),
    ]
    assert compact_session_history(state, config) is True

    assert state.summary.covered_messages == 54  # 覆盖数累计全部消息
    assert len(state.summary.user_queries) == MAX_SUMMARY_EXCERPTS
    # 新近压缩的信息保留在摘要中（最旧的 old-0..old-3 被淘汰）
    assert "new-50" in state.summary.user_queries
    assert "new-51" in state.summary.user_queries
    assert "old-0" not in state.summary.user_queries
    assert "old-3" not in state.summary.user_queries
    assert "old-4" in state.summary.user_queries

    # 第三次压缩同样不丢新近信息
    state.history = [
        *state.history,
        ConversationMessage(role="user", content="new-54"),
        ConversationMessage(role="user", content="new-55"),
        ConversationMessage(role="user", content="new-56"),
    ]
    assert compact_session_history(state, config) is True
    assert "new-54" in state.summary.user_queries
    assert state.summary.covered_messages == 57


def test_summary_sanitized_by_discipline():
    """被裁剪消息中的凭据/绝对路径不随摘要泄漏：摘要经纪律入口脱敏。"""
    config = CompactionSection(message_threshold=4, recent_window=2)
    state = _populated_session(2)
    state.history = [
        ConversationMessage(role="user", content="我的 api_key=sk-live-secret 在 D:/srv/x"),
        ConversationMessage(role="assistant", content="收到"),
        *_populated_session(2).history,
        ConversationMessage(role="assistant", content="继续"),
    ]
    assert compact_session_history(state, config) is True
    disciplined = enforce_state_discipline(state)
    assert "sk-live-secret" not in disciplined.summary.user_queries[0]
    assert "<redacted-credential>" in disciplined.summary.user_queries[0]


def test_llm_summary_extension_point():
    """LLM 摘要扩展点：可注入自定义摘要策略（本期默认规则式）。"""
    config = CompactionSection(message_threshold=4, recent_window=2)
    state = _populated_session(8)
    calls: list[int] = []

    def stub_summarizer(messages):
        calls.append(len(messages))
        return rule_based_summary(messages)

    assert compact_session_history(state, config, summarizer=stub_summarizer) is True
    assert calls == [6], "扩展点应收到全部被裁剪的较早消息"


async def test_compaction_triggered_end_to_end_via_query(deployment_dict, injected_credentials, workspace_factory):
    """端到端：低阈值配置下多轮 query 触发压缩，受保护字段与最近消息保留。"""
    workspace = workspace_factory("w-compact-e2e")
    config_dict = {
        **deployment_dict,
        "compaction": {"message_threshold": 4, "recent_window": 2},
    }
    config = OrchestratorDeploymentConfig.model_validate(config_dict)
    assembly = await assemble(config)
    instance = assembly.instance
    session_id = "bs-compact-e2e"

    for round_index in range(4):
        chunks = []
        async for message, _ in instance.handle_query(
            [{"role": "user", "content": f"第 {round_index} 轮"}],
            session_id,
            asyncio.Event(),
            workspace_root=str(workspace),
        ):
            chunks.append(message)
        assert chunks[-1]["stopped_by_disconnect"] is False

    state = instance.sessions[session_id]
    # 压缩已触发：历史被窗口约束，摘要记录了被裁剪的较早轮次
    assert state.summary is not None
    assert state.summary.covered_messages >= 3
    assert any("第 0 轮" in excerpt for excerpt in state.summary.user_queries)
    assert len(state.history) <= 3  # 最近窗口 2 + 本轮末条
    assert state.history[-1].role == "assistant"
    # 受保护字段：首轮建立的用户目标在压缩后仍保留
    assert state.user_goal == "第 0 轮"
    # 持久化与内存一致（写回的 Session 同样满足 VER-002）
    persisted = await assembly.state_store.restore_or_raise(session_id)
    assert persisted == state
