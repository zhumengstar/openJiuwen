"""问题拆解 Agent —— 将复杂问题拆解为子问题链（使用 structured output 保证格式正确）"""
import asyncio
import json
import logging
from pydantic import BaseModel, Field
from utils.openjiuwen_llm import call_llm_structured, LLMOptions
from utils.prompt_loader import load_prompt
from config import config

logger = logging.getLogger(__name__)


class SubQuestion(BaseModel):
    """子问题"""
    question: str = Field(description="具体的研究子问题")
    category: str = Field(
        description="该子问题所属的主题分类关键词，2-4个字的简洁标签，用于连线显示。例如：技术发展、市场规模、竞争格局、风险评估"
    )


class DecomposeResult(BaseModel):
    """拆解结果"""
    questions: list[SubQuestion] = Field(
        description='逐步深入、逻辑关联的子问题链（数量不超过请求指定的上限），由浅入深排列，每个子问题附带分类关键词'
    )


async def _call_decompose(topic: str, max_count: int) -> list[dict]:
    """调用 LLM 拆解话题（使用 structured output，通过 openjiuwen function calling）"""
    system_prompt = load_prompt('decomposer_system').format(max_count=max_count)
    messages = [
        {'role': 'system', 'content': system_prompt},
        {'role': 'user', 'content': f'研究话题：{topic}\n请拆解为深度递进的子问题链，并为每个子问题标注分类关键词。'},
    ]

    result: DecomposeResult = await call_llm_structured(
        messages, DecomposeResult,
        LLMOptions(temperature=config['LLM_TEMPERATURE'], timeout=30, max_retries=0, enable_thinking=False),
    )

    # 部分模型网关可能返回字符串形式的 JSON 数组，需要手动解析
    questions = result.questions
    if isinstance(questions, str):
        logger.warning(f'[decompose] questions 字段为字符串，尝试 JSON 解析')
        try:
            parsed = json.loads(questions)
            if isinstance(parsed, list):
                questions = [SubQuestion(**q) if isinstance(q, dict) else q for q in parsed]
        except (json.JSONDecodeError, TypeError) as e:
            logger.error(f'[decompose] JSON 解析失败: {e}')
            raise

    # 转换为 dict 列表，包含 question 和 category
    return [{'question': q.question, 'category': q.category} for q in questions]


async def decompose_topic(topic: str, max_count: int = None) -> list[dict]:
    """异步接口：将研究话题拆解为子问题链"""
    # 显式参数优先，仅在未传参时读取最新全局配置
    if max_count is None:
        max_count = config['MAX_SUB_QUESTIONS']
    try:
        result = await asyncio.wait_for(
            _call_decompose(topic, max_count),
            timeout=60,
        )
        if result:
            return result[:max_count]
    except Exception as e:
        logger.error(f'结构化调用失败: {e}，回退到兜底方案')

    # 兜底方案
    return [{'question': f'{topic} 的详细情况是什么？', 'category': '基本事实'}]
