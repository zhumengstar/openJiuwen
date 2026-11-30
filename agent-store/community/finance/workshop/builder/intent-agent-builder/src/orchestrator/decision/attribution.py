"""归因类别词汇表与重路由映射（FEAT-004 / T001，US-002 / VER-002）。

模块内契约（行为确认①，接口先行）：Evaluation 未达标时按归因类别转交修正——

- 清单问题（``INTENT_MANIFEST``）→ Intent Ingestion Agent；
- 数据问题（``DATA``）→ Data Factory Agent；
- 产物问题（``ARTIFACT``）→ Intent Agent Developer。

本期决策层基于 Evaluation **报告内容**做确定性关键词分类
（``classify_attribution``）：分类结果是确定性的（同输入同输出），命中不足或
多类别并列命中时返回 None（不可分类），调用方据此反问用户或如实结束本轮，
绝不随机选 Agent 重试。Evaluation FEAT-005 交付结构化归因输出后，决策层切换为
直接消费其归因字段，本词汇表与重路由映射契约不变。
"""

from __future__ import annotations

from enum import Enum

from orchestrator.session.state import (
    AGENT_ID_DATA_FACTORY,
    AGENT_ID_INTENT_AGENT_DEVELOPER,
    AGENT_ID_INTENT_INGESTION,
)


class AttributionCategory(str, Enum):
    """归因类别词汇表（模块内契约，与 Evaluation 侧对齐）。"""

    INTENT_MANIFEST = "intent-manifest"
    DATA = "data"
    ARTIFACT = "artifact"


#: 归因类别 → 修正责任 Agent（重路由映射，L1 §3.4）。
REROUTE_TARGETS: dict[AttributionCategory, str] = {
    AttributionCategory.INTENT_MANIFEST: AGENT_ID_INTENT_INGESTION,
    AttributionCategory.DATA: AGENT_ID_DATA_FACTORY,
    AttributionCategory.ARTIFACT: AGENT_ID_INTENT_AGENT_DEVELOPER,
}

#: 各类别的确定性关键词（报告内容分类，接口先行形态；大小写不敏感）。
_CATEGORY_KEYWORDS: dict[AttributionCategory, tuple[str, ...]] = {
    AttributionCategory.INTENT_MANIFEST: (
        "清单",
        "intent-manifest",
        "manifest",
        "语义冲突",
        "intent 层级",
        "ingestion",
    ),
    AttributionCategory.DATA: (
        "数据",
        "数据集",
        "dataset",
        "data-factory",
    ),
    AttributionCategory.ARTIFACT: (
        "产物",
        "artifact",
        "developer",
        "组装",
        "生成的 agent",
        "agent 配置",
    ),
}


def classify_attribution(*texts: str) -> AttributionCategory | None:
    """按报告内容做确定性关键词分类；不可分类返回 None。

    计分制：各类别统计关键词命中次数，唯一最高且命中数大于零才成立；
    无命中或并列最高一律视为不可分类（None）——调用方不得据此随机重试。
    """
    corpus = "\n".join(text for text in texts if text).lower()
    if not corpus.strip():
        return None
    scores = {
        category: sum(corpus.count(keyword.lower()) for keyword in keywords)
        for category, keywords in _CATEGORY_KEYWORDS.items()
    }
    best = max(scores.values())
    if best <= 0:
        return None
    winners = [category for category, score in scores.items() if score == best]
    if len(winners) != 1:
        return None
    return winners[0]


def reroute_target(category: AttributionCategory) -> str:
    """归因类别 → 修正责任 Agent 标识（白名单内，映射全覆盖）。"""
    return REROUTE_TARGETS[category]
