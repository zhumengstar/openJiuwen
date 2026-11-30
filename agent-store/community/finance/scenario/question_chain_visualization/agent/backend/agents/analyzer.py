"""分析 Agent —— 对搜索结果进行分析，提取结论（使用 structured output）"""
import asyncio
import logging
import re
import random
import time
from pydantic import BaseModel, Field
from utils.openjiuwen_llm import call_llm, call_llm_structured, LLMOptions
from utils.prompt_loader import load_prompt
from config import config

logger = logging.getLogger(__name__)

# 最大分析重试次数（含首次调用，总共 MAX_RETRIES + 1 次）
MAX_ANALYZE_RETRIES = 2

# 可重试错误关键词（网络/超时/服务端瞬时错误/限流）
RETRYABLE_ERROR_KEYWORDS = (
    'timeout',
    'connection',
    'network',
    'temporarily unavailable',
    'rate limit',
    'burst_rate',       # 突发速率限制（limit_burst_rate）
    'too many requests',
    'request rate',     # "Request rate increased too quickly"
    '429',              # HTTP 429 状态码
    '502',
    '503',
    '504',
    '500',
)

# 内容审查/安全策略错误关键词（不应重试）
CONTENT_POLICY_KEYWORDS = (
    'data_inspection_failed',
    'inappropriate content',
    'content filter',
    'safety',
    'moderation',
    'policy violation',
    'content_policy',
)


class AnalysisResult(BaseModel):
    """分析结论"""
    conclusion: str = Field(description="基于搜索材料的简洁结论，200字以内")
    is_conclusive: bool = Field(
        description="当多个独立信源一致支持结论、或材料已覆盖问题核心事实时为 true；"
                    "仅当关键信息缺失、材料不相关或信源存在实质事实矛盾时为 false"
    )
    gap_description: str = Field(default="", description="如果结论不完善，描述缺少什么信息")


class AnalysisError(Exception):
    """分析调用失败异常"""
    pass


class ContentPolicyError(AnalysisError):
    """输入内容触发安全/审查策略，不应重试"""
    pass


def _is_content_policy_error(e: Exception) -> bool:
    """判断是否为内容审查类错误（重试无效）"""
    msg = str(e).lower()
    return any(kw in msg for kw in CONTENT_POLICY_KEYWORDS)


def _is_rate_limit_error(e: Exception) -> bool:
    """判断是否为限流错误（需要更长退避）"""
    msg = str(e).lower()
    return any(kw in msg for kw in ('burst_rate', 'request rate', 'rate limit', 'too many requests', '429'))


def _is_retryable_error(e: Exception) -> bool:
    """判断是否为可重试的瞬时错误"""
    if isinstance(e, asyncio.TimeoutError):
        return True
    msg = str(e).lower()
    return any(kw in msg for kw in RETRYABLE_ERROR_KEYWORDS)


async def _call_analyze(question: str, search_results: list[dict]) -> dict:
    """调用 LLM 分析（优先使用 structured output，失败时降级为纯文本+解析）"""
    has_materials = bool(search_results)

    materials = []
    if has_materials:
        for i, r in enumerate(search_results[:8]):
            label = '【全文】' if r.get('content_type') == 'full' else '【仅标题摘要】'
            materials.append(
                f'[{i + 1}]{label}标题：{r["title"]}\n    内容：{r.get("snippet", "")}\n    链接：{r["url"]}'
            )

    if has_materials:
        system_prompt = load_prompt('analyzer_system')
        user_prompt = f'研究问题：{question}\n\n搜索材料：\n' + '\n'.join(materials)
    else:
        system_prompt = load_prompt('analyzer_no_material_system')
        user_prompt = f'研究问题：{question}\n\n（未获取到搜索结果，请基于你的专业知识回答）'

    messages = [
        {'role': 'system', 'content': system_prompt},
        {'role': 'user', 'content': user_prompt}
    ]

    # 优先使用 structured output（格式保证更好）
    try:
        result: AnalysisResult = await call_llm_structured(
            messages, AnalysisResult,
            LLMOptions(temperature=config['LLM_TEMPERATURE'], timeout=60, max_retries=0, enable_thinking=False),
        )
        return {
            'conclusion': result.conclusion,
            'is_conclusive': result.is_conclusive,
            'gap_description': result.gap_description or ''
        }
    except Exception as e:
        # 限流错误时不要降级重试（降级的纯文本调用同样会被 429），直接抛出给外层重试
        if _is_rate_limit_error(e):
            raise
        logger.warning(f'[analyzer] structured output 调用失败，降级为纯文本解析: {e}')

    # 降级方案：纯文本调用 + 正则解析
    text = await call_llm(
        messages,
        LLMOptions(temperature=config['LLM_TEMPERATURE'], timeout=60, max_retries=0, enable_thinking=False),
    )
    text = text.strip()

    # 从文本中提取结论和是否充分
    is_conclusive = '[结论不完善]' not in text and '缺少' not in text and '不足' not in text
    gap_description = ''
    if not is_conclusive:
        gap_match = re.search(r'(?:缺少|不足|需要|缺乏)[^。\n]{0,100}', text)
        if gap_match:
            gap_description = gap_match.group(0)
        else:
            gap_description = '搜索材料不足以得出明确结论'

    return {
        'conclusion': re.sub(r'\s*\[结论不完善\]\s*', '', text).strip()[:300],
        'is_conclusive': is_conclusive,
        'gap_description': gap_description
    }


async def _call_analyze_with_retry(question: str, search_results: list[dict]) -> dict:
    """调用分析，对可重试错误进行退避重试。

    内容审查错误自动降级：去掉搜索材料，仅用 LLM 自身知识回答。
    """
    last_error = None
    max_attempts = MAX_ANALYZE_RETRIES + 1
    has_materials = bool(search_results)

    for attempt in range(max_attempts):
        try:
            return await _call_analyze(question, search_results)
        except Exception as e:
            last_error = e

            # 内容审查/安全策略错误：降级重试（去掉搜索材料，仅用 LLM 知识）
            if _is_content_policy_error(e) and has_materials:
                logger.warning(f'[analyzer] 内容审查拦截，降级重试（去掉搜索材料，改用 LLM 知识）: {e}')
                search_results = []  # 清空敏感材料，走无材料分支
                has_materials = False
                await asyncio.sleep(1)
                continue

            if _is_content_policy_error(e):
                logger.warning(f'[analyzer] 内容审查错误，已无材料可降级: {e}')
                raise ContentPolicyError(f'输入内容触发安全策略: {e}') from e

            # 可重试错误：按退避策略重试（带随机抖动，避免多任务重试同时到达）
            if _is_retryable_error(e) and attempt < max_attempts - 1:
                # 限流错误：更长退避 + 设置全局标志让后续任务加大间隔
                if _is_rate_limit_error(e):
                    base_wait = 3 * (2 ** attempt)  # 3s, 6s
                    jitter = random.uniform(0, 1.0)  # 0~1s 随机抖动
                    # 通知 research_graph 加大后续任务的交错间隔
                    try:
                        import research_graph
                        research_graph.mark_rate_limited()
                    except Exception:
                        pass  # 容错：标志设置失败不影响主流程
                else:
                    base_wait = 2 ** attempt  # 1s, 2s
                    jitter = random.uniform(0, 0.5)  # 0~0.5s 随机抖动

                wait = base_wait + jitter
                logger.warning(
                    f'[analyzer] 分析失败，{wait:.1f}s 后重试 '
                    f'({attempt + 1}/{max_attempts}): {e}'
                )
                await asyncio.sleep(wait)
                continue

            # 其他不可重试错误：直接抛出
            logger.error(f'[analyzer] 分析失败且不可重试: {e}')
            raise AnalysisError(f'分析调用失败: {e}') from e

    # 理论上不会到达此处，防御性处理
    raise AnalysisError(f'分析在 {max_attempts} 次尝试后失败: {last_error}') from last_error


async def analyze_results(question: str, search_results: list[dict]) -> dict:
    """异步接口：分析搜索结果"""
    # 总超时 120s，覆盖最多 3 次调用 + 退避等待
    return await asyncio.wait_for(
        _call_analyze_with_retry(question, search_results),
        timeout=120,
    )
