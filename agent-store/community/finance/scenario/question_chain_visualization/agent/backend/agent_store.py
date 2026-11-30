"""Agent Store — openjiuwen Agent 和 Tool 的注册中心

在 FastAPI 启动时调用 init_agent_store() 初始化 Runner，
注册 DeepResearchAgent 和 5 个核心 Tool 供外部系统调用。
"""
import logging

from openjiuwen.core.foundation.tool import tool
from openjiuwen.core.runner import Runner
from openjiuwen.core.single_agent import AgentCard

from agents.deep_research_agent import DeepResearchAgent
from agents.decomposer import decompose_topic
from agents.searcher import search_web
from agents.analyzer import analyze_results
from agents.gap_detector import detect_gaps
from agents.report_generator import generate_report
from config import config

logger = logging.getLogger(__name__)

# ==================== Tool 定义 ====================
# 将 5 个核心 agent 函数封装为 @tool，供其他 Agent 通过 ability_manager 复用


@tool(name='decompose_topic', description='将研究话题拆解为递进式子问题链')
async def decompose_tool(topic: str) -> list:
    """问题拆解工具

    Args:
        topic: 研究话题

    Returns:
        子问题列表，每个含 question 和 category
    """
    return await decompose_topic(topic)


@tool(name='search_web', description='多引擎网页搜索（Tavily 优先，Bing 补充）')
async def search_tool(query: str, max_results: int = 5) -> list:
    """网页搜索工具

    Args:
        query: 搜索关键词
        max_results: 最大结果数

    Returns:
        搜索结果列表，每个含 title/url/snippet
    """
    return await search_web(query, max_results=max_results)


@tool(name='analyze_results', description='分析搜索结果，提取结论和知识缺口')
async def analyze_tool(question: str, search_results: list) -> dict:
    """结果分析工具

    Args:
        question: 待分析的问题
        search_results: 搜索结果列表

    Returns:
        含 conclusion/is_conclusive/gap_description 的分析结果
    """
    return await analyze_results(question, search_results)


@tool(name='detect_gaps', description='检测知识缺口，生成追问子问题')
async def gap_detect_tool(question: str, conclusion: str,
                          is_conclusive: bool, depth: int,
                          max_depth: int = 3) -> dict:
    """缺口检测工具

    Args:
        question: 当前问题
        conclusion: 已有结论
        is_conclusive: 结论是否明确
        depth: 当前深度
        max_depth: 最大深度

    Returns:
        含 follow_up_questions 的缺口检测结果
    """
    return await detect_gaps(question, conclusion, is_conclusive, depth, max_depth)


@tool(name='generate_report', description='综合所有节点结论生成结构化研究报告')
async def report_tool(topic: str, nodes: list) -> dict:
    """报告生成工具

    Args:
        topic: 研究话题
        nodes: 问题链节点列表

    Returns:
        含 title/content/summary/key_findings 的研究报告
    """
    return await generate_report(topic, nodes)


# 所有 Tool 实例列表
_RESEARCH_TOOLS = [decompose_tool, search_tool, analyze_tool,
                   gap_detect_tool, report_tool]


# ==================== 初始化 ====================


async def init_agent_store():
    """初始化 Agent Store — 注册 Agent 和 Tools

    在 FastAPI lifespan/startup 中调用。
    """
    logger.info('=== [AgentStore] 开始初始化 ===')

    # 1. 启动 Runner
    await Runner.start()
    logger.info('[AgentStore] Runner 已启动')

    # 2. 注册 DeepResearchAgent
    #    add_agent 需要 AgentProvider（工厂函数），不是 agent 实例
    agent_card = AgentCard(
        id='deep_research',
        name='深度研究Agent',
        description='输入研究话题，自动拆解、搜索、分析、生成结构化研究报告',
    )
    Runner.resource_mgr.add_agent(
        agent_card,
        get_research_agent,
    )
    logger.info('[AgentStore] DeepResearchAgent 已注册')

    # 3. 注册 5 个 Tool
    Runner.resource_mgr.add_tool(_RESEARCH_TOOLS)
    logger.info(f'[AgentStore] {len(_RESEARCH_TOOLS)} 个 Tool 已注册: '
                f'{[t.card.name for t in _RESEARCH_TOOLS]}')

    # 4. 解析场景 skills/*.ref.yaml，定位 workshop 真源
    # 说明：不调用 SDK SkillManager.register（其 fs.read_file 的文件锁 wrapper
    # 在 uvicorn + Python 3.13 下存在「锁持有者与释放者 task 不匹配」缺陷）。
    # ReActAgent 的技能指引由 react_research_agent 通过原生 open() 静态注入。
    from pathlib import Path
    from utils.skill_refs import resolve_ref_skills

    scenario_skills_dir = Path(__file__).resolve().parents[2] / 'skills'
    skill_dirs = resolve_ref_skills(scenario_skills_dir)
    logger.info(f'[AgentStore] 场景 Skill 引用解析: {scenario_skills_dir} → '
                f'{len(skill_dirs)} 个 workshop 真源: {[d.name for d in skill_dirs]}')
    if not skill_dirs:
        logger.warning('[AgentStore] 警告：未解析到任何 Skill 真源，请检查 skills/*.ref.yaml')

    # 5. 注册 ReActResearchAgent（LLM 自主决策模式）
    try:
        from agents.react_research_agent import create_react_agent
        react_card = AgentCard(
            id='deep_research_react',
            name='深度研究 ReActAgent',
            description='自主决策调用 Skill 完成深度研究任务',
        )
        Runner.resource_mgr.add_agent(react_card, create_react_agent)
        logger.info('[AgentStore] ReActResearchAgent 已注册')
    except Exception as e:
        logger.warning(f'[AgentStore] ReActResearchAgent 注册失败（不影响工作流模式）: {e}')

    logger.info('=== [AgentStore] 初始化完成 ===')


# 模块级懒加载实例，确保 Runner 工厂与外部获取方共享同一个 Agent
_research_agent: DeepResearchAgent = None


def get_research_agent(card: AgentCard = None) -> DeepResearchAgent:
    """获取懒加载的 DeepResearchAgent 共享实例"""
    global _research_agent
    if _research_agent is None:
        _research_agent = DeepResearchAgent(card)
    return _research_agent
