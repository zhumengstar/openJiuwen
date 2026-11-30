"""
提示词生成 Skill - 适配 skills_mcp_server 框架

根据规则文档生成结构化的审核提示词，支持迭代优化
"""

import logging
from pathlib import Path
from typing import Any

logger = logging.getLogger(__name__)

# 导入框架工具
from skills_mcp_server.common.skill_utils import (
    list_registered_skills,
    setup_skill_path,
)
from skills_mcp_server.core.config import get_config_loader
from skills_mcp_server.core.decorator import skill

# 设置路径
setup_skill_path(Path(__file__).parent.parent)

# 导入核心逻辑
from prompt_generator import PromptGenerator


def _resolve_llm_config(llm_config: dict | None = None) -> dict:
    """
    解析 llm_config：未提供时自动从服务端配置读取

    注意：这个skill使用文本LLM（非视觉模型），所以用 llm_config 而非 vl_config
    """
    if llm_config is not None:
        return llm_config

    # 从服务端配置读取
    config_loader = get_config_loader()
    app_config = config_loader.get_app_config()

    # 复用 vl_config 的配置
    if app_config.vl_config and app_config.vl_config.api_key:
        return {
            "api_key": app_config.vl_config.api_key,
            "base_url": app_config.vl_config.api_url,
            "model": app_config.vl_config.model,
        }

    # 未配置，返回空 dict，让调用方报错
    return {}


@skill(name="audit_prompt_generate", description="根据规则文档生成结构化的审核提示词，支持迭代优化直到达到目标分数")
def generate_prompt(
    rule_document: str,
    optimize: bool = False,
    target_score: float = 8.0,
    max_iterations: int = 3,
    llm_config: dict | None = None,
) -> dict[str, Any]:
    """
    提示词生成入口

    Args:
        rule_document: 规则文档（Markdown格式）
        optimize: 是否启用迭代优化（默认False，仅生成一次）
        target_score: 目标分数（默认8.0，仅optimize=True时生效）
        max_iterations: 最大迭代次数（默认3，仅optimize=True时生效）
        llm_config: 文本LLM配置（可选，不传则使用服务端默认配置）
            - api_key: str
            - base_url: str
            - model: str (default: "__YOUR_LLM_MODEL__")
            - temperature: float
            - max_tokens: int

    Returns:
        快速模式（optimize=False）：
        {
            "success": True,
            "data": {
                "prompt": "生成的提示词",
                "score": null,
                "iterations": 0
            }
        }

        优化模式（optimize=True）：
        {
            "success": True,
            "data": {
                "prompt": "最终提示词",
                "score": 8.5,
                "iterations": 2,
                "history": [...]
            }
        }
    """
    # 解析 llm_config
    resolved_config = _resolve_llm_config(llm_config)
    if not resolved_config.get("api_key"):
        return {"error": "未配置 api_key，请在 llm_config 或服务端配置中提供"}

    # 实例化生成器
    generator = PromptGenerator(resolved_config)

    # 根据模式调用，直接返回 data 部分（框架会自动包装成 SkillResponse）
    if optimize:
        result = generator.generate_and_optimize(
            rule_document, target_score=target_score, max_iterations=max_iterations
        )
    else:
        result = generator.generate(rule_document)

    # 如果业务层返回了 {"error": "..."}，直接返回
    if isinstance(result, dict) and result.get("success") is False:
        return {"error": result.get("error", "未知错误")}

    # 返回 data 部分（去掉业务层的 success/data 包装）
    if isinstance(result, dict) and "data" in result:
        return result["data"]

    return result


if __name__ == "__main__":
    logger.info(f"已注册 Skills: {list_registered_skills()}")
    logger.info("\n提示词生成 Skill 已就绪")
    logger.info("调用方式:")
    logger.info("  1. Python: from scripts.skill_wrapper import generate_prompt")
    logger.info("  2. HTTP: POST /skill/audit_prompt_generate")
    logger.info("  3. MCP: tools/call with name='audit_prompt_generate'")
