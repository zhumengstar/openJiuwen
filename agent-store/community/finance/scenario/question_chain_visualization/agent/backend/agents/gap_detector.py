"""知识缺口检测 Agent —— 基于已有结论识别需要进一步探索的方向（使用 structured output）"""
import json
import asyncio
import logging
import random
import time
from pydantic import BaseModel, Field, field_validator
from utils.openjiuwen_llm import call_llm_structured, LLMOptions
from utils.prompt_loader import load_prompt
from config import config

logger = logging.getLogger(__name__)

# 最大重试次数（含首次调用，总共 MAX_RETRIES + 1 次）
MAX_GAP_DETECT_RETRIES = 2

# 限流错误关键词（与 analyzer.py 保持一致）
_RATE_LIMIT_KEYWORDS = ('burst_rate', 'request rate', 'rate limit', 'too many requests', '429')

# 可重试错误关键词
_RETRYABLE_KEYWORDS = (
    'timeout', 'timed out', 'connection', 'network', 'temporarily unavailable',
    'rate limit', 'burst_rate', 'too many requests', 'request rate',
    '429', '502', '503', '504', '500', '181001',
    'unterminated string', 'expecting value', 'expecting \',\' delimiter',
    'expecting property name', 'jsondecodeerror', '结构化数据', '无法从 llm 响应中解析',
)

# 内容安全类错误重试没有意义，避免反复调用
_NON_RETRYABLE_KEYWORDS = (
    'data_inspection_failed', 'content filter', 'safety', 'moderation',
    'policy violation', 'content_policy',
)


class IncompleteGapResult(Exception):
    """模型判定存在缺口，却没有给出任何后续问题。"""


def _is_rate_limit_error(e: Exception) -> bool:
    """判断是否为限流错误（需要更长退避 + 通知全局标志）"""
    msg = str(e).lower()
    return any(kw in msg for kw in _RATE_LIMIT_KEYWORDS)


def _is_retryable_error(e: Exception) -> bool:
    """判断是否为可重试的瞬时错误或结构化输出失败。"""
    if isinstance(e, (asyncio.TimeoutError, IncompleteGapResult, json.JSONDecodeError)):
        return True
    msg = str(e).lower()
    if any(kw in msg for kw in _NON_RETRYABLE_KEYWORDS):
        return False
    return any(kw in msg for kw in _RETRYABLE_KEYWORDS)


class FollowUpQuestion(BaseModel):
    """后续研究问题"""
    question: str = Field(description="具体的后续研究问题")
    category: str = Field(
        description="该问题所属的主题分类关键词，2-4个字的简洁标签。例如：技术发展、市场规模、竞争格局、风险评估"
    )
    score: float = Field(
        default=0.5,
        ge=0.0,
        le=1.0,
        description=(
            '五维度加权平均分（0-1）：'
            '话题相关度30% + 信息增量25% + 问题具体性20% + 深度推进15% + 可验证性10%。'
            '每维度取0.0/0.25/0.5/0.75/1.0'
        ),
    )


class GapDetectResult(BaseModel):
    """知识缺口检测结果"""
    has_gaps: bool = Field(description="是否存在知识缺口")
    gap_summary: str = Field(default="", description="缺口的简要总结")
    follow_up_questions: list[FollowUpQuestion] = Field(
        default_factory=list,
        description="需要继续探索的后续问题列表，每个问题附带分类关键词"
    )

    @field_validator('follow_up_questions', mode='before')
    @classmethod
    def _fix_list_str(cls, v):
        """兼容部分 LLM 把 list 返回为 JSON 字符串的情况"""
        if isinstance(v, str):
            try:
                parsed = json.loads(v)
                if isinstance(parsed, list):
                    return parsed
                return [parsed]
            except (json.JSONDecodeError, TypeError):
                return [FollowUpQuestion(question=v, category='深入探索')]
        return v


async def _call_gap_detect(question: str, conclusion: str, is_conclusive: bool, depth: int, max_depth: int) -> dict:
    """调用 LLM 检测缺口（使用 structured output，通过 openjiuwen function calling）"""
    messages = [
        {'role': 'system', 'content': load_prompt('gap_detector_system')},
        {'role': 'user', 'content': (
            f'原始问题：{question}\n'
            f'当前结论：{conclusion}\n'
            f'结论是否充分：{"是" if is_conclusive else "否"}\n'
            f'当前研究深度：{depth}/{max_depth}\n'
            '请输出完整 JSON：has_gaps、gap_summary（简短）、follow_up_questions（每项含 question/category/score）。'
        )}
    ]
    result: GapDetectResult = await call_llm_structured(
        messages, GapDetectResult,
        LLMOptions(temperature=0, timeout=90, max_retries=0, max_tokens=3072, enable_thinking=False),
    )

    follow_ups = [
        {'question': fq.question, 'category': fq.category, 'score': fq.score}
        for fq in result.follow_up_questions
    ] if result.follow_up_questions else []

    # 推理模型可能只返回 has_gaps，空追问不能当作有效结果静默通过
    if result.has_gaps and not follow_ups:
        raise IncompleteGapResult(
            f'has_gaps=true 但未返回后续问题: {result.gap_summary or "(无缺口描述)"}'
        )

    return {
        'has_gaps': result.has_gaps,
        'gap_summary': result.gap_summary or '',
        'follow_up_questions': follow_ups,
    }


async def _call_gap_detect_with_retry(
    question: str, conclusion: str, is_conclusive: bool,
    depth: int, max_depth: int,
) -> dict:
    """调用 gap 检测，对可重试错误进行退避重试（带随机抖动）"""
    last_error = None
    max_attempts = MAX_GAP_DETECT_RETRIES + 1
    incomplete_retried = False

    for attempt in range(max_attempts):
        try:
            return await _call_gap_detect(question, conclusion, is_conclusive, depth, max_depth)
        except IncompleteGapResult as e:
            last_error = e
            # 空追问最多再试一次，避免长时间空转
            if incomplete_retried or attempt >= max_attempts - 1:
                logger.error(f'[gap_detect] 模型未给出追问，交由上层兜底: {e}')
                raise
            incomplete_retried = True
            logger.warning(f'[gap_detect] has_gaps=true 但无追问，1s 后重试一次: {e}')
            await asyncio.sleep(1.0)
        except Exception as e:
            last_error = e

            if _is_retryable_error(e) and attempt < max_attempts - 1:
                if _is_rate_limit_error(e):
                    base_wait = 3 * (2 ** attempt)  # 3s, 6s
                    jitter = random.uniform(0, 1.0)
                    # 通知 research_graph 加大后续任务的交错间隔
                    try:
                        import research_graph
                        research_graph.mark_rate_limited()
                    except Exception as cb_err:
                        logger.debug('[gap_detect] 通知限速标志失败: %s', cb_err)
                else:
                    base_wait = 2 ** attempt  # 1s, 2s
                    jitter = random.uniform(0, 0.5)

                wait = base_wait + jitter
                logger.warning(
                    f'[gap_detect] 缺口检测失败，{wait:.1f}s 后重试 '
                    f'({attempt + 1}/{max_attempts}): {e}'
                )
                await asyncio.sleep(wait)
                continue

            # 不可重试错误：直接抛出
            logger.error(f'[gap_detect] 缺口检测失败且不可重试: {e}')
            raise

    raise RuntimeError(f'缺口检测在 {max_attempts} 次尝试后失败: {last_error}') from last_error


async def detect_gaps(question: str, conclusion: str, is_conclusive: bool, depth: int, max_depth: int) -> dict:
    """异步接口：检测知识缺口"""
    # 快速路径：仅当达到最大深度时才阻止
    if depth >= max_depth:
        return {'has_gaps': False, 'gap_summary': '', 'follow_up_questions': []}

    # 总超时 120s，覆盖最多 3 次调用 + 退避等待
    return await asyncio.wait_for(
        _call_gap_detect_with_retry(
            question, conclusion, is_conclusive, depth, max_depth,
        ),
        timeout=120,
    )
