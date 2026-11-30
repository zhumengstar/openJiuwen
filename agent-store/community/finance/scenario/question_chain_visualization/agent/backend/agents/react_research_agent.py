"""ReActResearchAgent — 真正基于 LLM 决策调用 Skill 的深度研究 Agent

与 DeepResearchAgent（固定 PregelGraph）并存：
- DeepResearchAgent: 可控、可复现、适合批量任务
- ReActResearchAgent: 自主、灵活、适合交互式问答

通过 scenario/<场景>/skills/*.ref.yaml 解析 workshop 真源，加载 5 个原子 Skill 的执行指引，
LLM 自主决定何时调用 topic-decompose/web-search/result-analyze/gap-detect/report-generate。

说明：SKILL.md 通过 Python 原生文件读取并静态注入 system prompt，
不依赖 openjiuwen SkillManager 的 fs.read_file 通道——该通道的文件锁 wrapper
在 uvicorn + Python 3.13 环境下存在「锁持有者与释放者 task 不匹配」的缺陷，
会导致注册失败。静态注入可彻底绕开该问题，同时不再需要 read_file 工具。
"""
import logging
from pathlib import Path

from openjiuwen.core.single_agent.agents.react_agent import ReActAgent, ReActAgentConfig
from openjiuwen.core.single_agent import AgentCard

from agent_store import _RESEARCH_TOOLS
from config import config
from utils.openjiuwen_llm import _is_placeholder
from utils.prompt_loader import load_prompt
from utils.skill_refs import resolve_ref_skills

logger = logging.getLogger(__name__)

# 场景 skills 目录：仅存 *.ref.yaml，真源由 resolve_ref_skills 解析到 workshop
_SCENARIO_SKILLS_DIR = Path(__file__).resolve().parents[3] / 'skills'


def _extract_steps_section(text: str) -> str:
    """从 SKILL.md 正文中提取「## 步骤」章节内容（到下一个二级标题或文件尾）"""
    marker = '## 步骤'
    idx = text.find(marker)
    if idx < 0:
        return ''
    rest = text[idx:]
    next_idx = rest.find('\n## ', len(marker))
    section = rest[:next_idx] if next_idx > 0 else rest
    return section.strip()


def _load_skill_guides(skills_dir: Path) -> str:
    """用原生文件读取加载各 Skill 的「步骤」指引，拼接为可注入 prompt 的文本。

    Returns:
        拼接后的技能指引文本（无可用 Skill 时返回空串）
    """
    guides = []
    skill_dirs = resolve_ref_skills(skills_dir)
    if not skill_dirs:
        logger.warning(f'[ReActResearchAgent] 未解析到 Skill 真源: {skills_dir}')
        return ''
    for skill_dir in skill_dirs:
        skill_md = skill_dir / 'SKILL.md'
        try:
            text = skill_md.read_text(encoding='utf-8')
            steps = _extract_steps_section(text)
            if steps:
                guides.append(f'### Skill: {skill_dir.name}\n{steps}')
            else:
                guides.append(f'### Skill: {skill_dir.name}\n（该 SKILL.md 未包含「## 步骤」章节）')
        except Exception as e:
            logger.warning(f'[ReActResearchAgent] 读取 SKILL.md 失败: {skill_md}: {e}')
    return '\n\n'.join(guides)


def create_react_agent(card: AgentCard = None) -> ReActAgent:
    """构造 ReActAgent，注入场景 Tools + LLM 配置 + 场景 Skill 指引。

    Returns:
        配置完成的 ReActAgent 实例
    """
    if card is None:
        card = AgentCard(
            id='deep_research_react',
            name='深度研究 ReActAgent',
            description='自主决策调用 topic-decompose/web-search/result-analyze/gap-detect/report-generate 完成研究任务',
        )

    # 校验必需的 LLM 配置（与 DeepResearchAgent 共享 .env 配置）
    provider = config.get('LLM_PROVIDER', '')
    api_base = config.get('LLM_BASE_URL', '')
    api_key = config.get('LLM_API_KEY', '')
    model_name = config.get('LLM_MODEL', '')

    if _is_placeholder(provider) or _is_placeholder(api_base) or not model_name:
        raise ValueError(
            'ReActAgent 需要完整的 LLM 配置：请在 .env 中配置 '
            'LLM_PROVIDER / OPENAI_BASE_URL / OPENAI_API_KEY / LLM_MODEL'
        )

    # 用原生文件读取加载场景 Skill 指引（不经过 SDK fs 文件锁通道）
    skill_guides = _load_skill_guides(_SCENARIO_SKILLS_DIR)

    agent = ReActAgent(card=card)

    # 通过 ReActAgentConfig 注入模型与 Prompt 模板
    agent_config = ReActAgentConfig()
    agent_config.configure_model_client(
        provider=provider,
        api_key=api_key,
        api_base=api_base,
        model_name=model_name,
        verify_ssl=True,
    )
    agent_config.configure_max_iterations(15)

    system_content = load_prompt('react_research_system')
    if skill_guides:
        system_content += (
            '\n\n以下是各 Skill 的执行指引（来自对应 SKILL.md，请严格遵守）：\n\n'
            + skill_guides
        )
    else:
        logger.warning('[ReActResearchAgent] 未加载到任何 Skill 指引，将仅依赖基础 prompt')

    agent_config.configure_prompt_template([
        {'role': 'system', 'content': system_content},
    ])
    agent.configure(agent_config)

    # 把现有 5 个 @tool 注册为 Agent 可调用工具
    for tool_instance in _RESEARCH_TOOLS:
        agent.ability_manager.add_ability(tool_instance.card, tool_instance)

    logger.info(
        '[ReActResearchAgent] 已创建，model=%s, tools=%s, skill_guides=%d 字符',
        model_name, [t.card.name for t in _RESEARCH_TOOLS], len(skill_guides)
    )
    return agent
