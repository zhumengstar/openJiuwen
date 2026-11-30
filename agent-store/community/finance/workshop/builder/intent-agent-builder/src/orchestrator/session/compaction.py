"""确定性上下文压缩（FEAT-002 / T002）。

规则（行为确认②：确定性规则式，LLM 摘要只留扩展点）：

- **阈值触发**：对话历史消息数超过配置阈值（``CompactionSection.message_threshold``）
  时才压缩，否则原样保留；
- **最近消息窗口**：最近 ``recent_window`` 条消息原样保留，不参与裁剪；
- **受保护字段不裁剪**：用户目标、验收目标、当前步骤、待回答问题、有效材料引用
  是 Session 模型的独立字段，压缩只作用于对话历史，天然全部保留；
- **规则式摘要**：被裁掉的较早消息压缩为结构化摘要（``CompactedSummary``：覆盖
  消息数 + 用户 query 摘录 + 助手回复摘录），多次压缩确定性地并入既有摘要；
  合并保留策略为**保留最近 N 条摘录**（摘要满后新压缩信息优先保留、最旧摘录
  淘汰），条数与单条长度有确定上界，摘要体积不随轮次无限增长；
- **摘要受纪律约束**：摘要本身是 Session State 的一部分，随整体经
  ``enforce_state_discipline`` 统一校验/规整化后才持久化。

LLM 摘要扩展点：``compact_session_history`` 接受可选 ``summarizer``（
``SummaryStrategy`` 协议），默认 ``rule_based_summary``；本期不实现 LLM 摘要。
"""

from __future__ import annotations

from typing import Protocol

from orchestrator.config import CompactionSection
from orchestrator.session.state import (
    MAX_SUMMARY_EXCERPTS,
    SUMMARY_EXCERPT_CHARS,
    CompactedSummary,
    ConversationMessage,
    SessionState,
    truncate_state_text,
)


class SummaryStrategy(Protocol):
    """摘要策略扩展点：把被裁剪的较早消息压缩为结构化摘要。

    默认实现为确定性规则式摘要（``rule_based_summary``）；LLM 摘要实现
    须满足同一协议且输出同样受 Session State 纪律约束（本期不实现）。
    """

    def __call__(self, messages: list[ConversationMessage]) -> CompactedSummary:
        ...


def _excerpt(content: str) -> str:
    return truncate_state_text(content.strip(), limit=SUMMARY_EXCERPT_CHARS)


def rule_based_summary(messages: list[ConversationMessage]) -> CompactedSummary:
    """确定性规则式摘要：按角色收集截断摘录，条数与长度均有确定上界。"""
    user_queries = [
        _excerpt(message.content) for message in messages if message.role == "user" and message.content.strip()
    ][:MAX_SUMMARY_EXCERPTS]
    assistant_notes = [
        _excerpt(message.content) for message in messages if message.role == "assistant" and message.content.strip()
    ][:MAX_SUMMARY_EXCERPTS]
    return CompactedSummary(
        covered_messages=len(messages),
        user_queries=user_queries,
        assistant_notes=assistant_notes,
        note="deterministic-rule-summary",
    )


def merge_summaries(existing: CompactedSummary | None, incoming: CompactedSummary) -> CompactedSummary:
    """多次压缩的摘要确定性合并：覆盖数累加，摘录保留最近 N 条（有界）。

    保留策略：合并后按时间序**保留最后 ``MAX_SUMMARY_EXCERPTS`` 条**——摘要
    满后新压缩的信息优先保留（最旧摘录淘汰），保证新近压缩的信息不会因
    达到上限而全部消失；全部被裁消息无论是否留有摘录都计入
    ``covered_messages``。
    """
    if existing is None:
        return incoming
    return CompactedSummary(
        covered_messages=existing.covered_messages + incoming.covered_messages,
        user_queries=(existing.user_queries + incoming.user_queries)[-MAX_SUMMARY_EXCERPTS:],
        assistant_notes=(existing.assistant_notes + incoming.assistant_notes)[-MAX_SUMMARY_EXCERPTS:],
        note=incoming.note,
    )


def compact_session_history(
    state: SessionState,
    config: CompactionSection,
    *,
    summarizer: SummaryStrategy | None = None,
) -> bool:
    """超阈值时压缩对话历史；返回是否发生了压缩。

    只裁剪对话历史：最近 ``recent_window`` 条原样保留，较早消息经摘要策略
    压缩并入 ``state.summary``。受保护字段（用户目标、验收目标、当前步骤、
    待回答问题、有效材料引用等）不在裁剪范围内，全部保留。
    """
    if len(state.history) <= config.message_threshold:
        return False
    window = config.recent_window
    older = list(state.history[:-window])
    recent = list(state.history[-window:])
    summarize: SummaryStrategy = summarizer or rule_based_summary
    state.summary = merge_summaries(state.summary, summarize(older))
    # 重新赋值触发 ContractModel 赋值校验（in-place 变更不触发）。
    state.history = recent
    return True
