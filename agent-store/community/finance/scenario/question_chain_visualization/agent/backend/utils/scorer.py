"""评分工具 —— 对 gap_detect 生成的追问节点进行综合评分"""
import logging

logger = logging.getLogger(__name__)


def calc_follow_up_score(
    llm_score: float,
    parent_depth: int,
    parent_is_conclusive: bool,
    parent_source_count: int,
    parent_source_quality: float = 0.0,
) -> float:
    """综合评分：LLM 基础分 + 规则调整

    Args:
        llm_score: LLM 给出的基础评分（0-1），已做跨节点归一化
        parent_depth: 父节点深度（0=根节点的直接子节点）
        parent_is_conclusive: 父节点结论是否明确
        parent_source_count: 父节点搜索来源数量
        parent_source_quality: 父节点来源质量均分（0-1），来自 Source.relevance_score

    Returns:
        综合评分（0-1），用于排序和剪枝
    """
    # 确保 LLM 评分在合法范围
    score = max(0.0, min(1.0, llm_score))

    # 深度惩罚：越深降分越多（depth=1:-0.12, depth=2:-0.24, depth=3:-0.36）
    depth_penalty = parent_depth * 0.12
    score -= depth_penalty

    # 父节点质量加成：综合考虑结论状态、来源数量和质量
    if parent_is_conclusive:
        if parent_source_count >= 3 and parent_source_quality >= 0.5:
            score += 0.10  # 结论明确 + 来源充足且质量合格
        elif parent_source_count >= 3 or parent_source_quality >= 0.5:
            score += 0.07  # 结论明确 + 来源数量或质量达标
        else:
            score += 0.03  # 结论明确但来源不足
    else:
        # INCONCLUSIVE 节点：有来源但结论不完善，给予适度加成（最需要追问）
        if parent_source_count >= 3:
            score += 0.05
        elif parent_source_count > 0:
            score += 0.02

    return max(0.0, min(1.0, score))
