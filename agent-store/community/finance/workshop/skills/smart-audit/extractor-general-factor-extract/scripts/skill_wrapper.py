"""
凭证信息提取 Skill - 通用凭证图像信息提取框架

适配 skills_mcp_server 框架，添加 @skill 装饰器

支持：
- 多种凭证类型（信用证、发票、提单等）
- 专用 Skill 或 Prompt 配置自动匹配
- 多张图片（多页凭证）
"""

import logging
from pathlib import Path
from typing import Any

logger = logging.getLogger(__name__)

from skills_mcp_server.common.skill_utils import setup_skill_path
from skills_mcp_server.core.config import VLConfig, get_config_loader
from skills_mcp_server.core.decorator import skill

# 设置 sys.path 包含 scripts/ 目录
setup_skill_path(Path(__file__).parent)

# 导入凭证提取器核心实现
from credential_extractor import (
    CredentialExtractor,
    activate_prompt,
    extract,
    query_prompt,
    sync_prompt,
)
from credential_extractor.storage import PromptStorageManager


def _get_storage_manager() -> PromptStorageManager:
    """从 skills_config.yaml 读取 prompt_storage 配置并创建 PromptStorageManager"""
    cfg = get_config_loader().get_app_config().prompt_storage
    return PromptStorageManager(
        mode=cfg.mode,
        sqlite_path=cfg.sqlite_path,
        mysql_connection_info=cfg.mysql_connection_info,
    )


def _resolve_vl_config(vl_config=None) -> dict:
    """解析 vl_config：不传时自动从服务端配置读取"""
    if vl_config is None:
        resolved = get_config_loader().resolve_vl_config()
        if resolved is None:
            return None
        return resolved.model_dump()
    if isinstance(vl_config, VLConfig):
        return vl_config.model_dump()
    return vl_config


@skill(
    name="credential-extractor",
    description="凭证信息提取 - 从凭证图像中提取关键信息，支持多种凭证类型（信用证、发票、提单等），自动匹配专用处理逻辑。信用证采用两阶段流程：VL模型提取HTML + LLM模型结构化提取",
)
def extract_credential_info(
    credential_type: str,
    images: list[str],
    vl_config: dict | None = None,
    llm_config: dict[str, Any] | None = None,
    custom_prompt: str | None = None,
) -> dict[str, Any]:
    """提取凭证信息"""
    resolved_vl = _resolve_vl_config(vl_config)
    if resolved_vl is None:
        return {"error": "服务端未配置 VL 模型"}
    storage_manager = _get_storage_manager()
    return extract(
        credential_type=credential_type,
        images=images,
        vl_config=resolved_vl,
        llm_config=llm_config,
        custom_prompt=custom_prompt,
        storage_manager=storage_manager,
    )


@skill(name="list-credential-types", description="列出凭证类型 - 列出所有支持的凭证类型")
def list_credential_types() -> dict[str, Any]:
    """列出所有支持的凭证类型"""
    extractor = CredentialExtractor()
    types = extractor.list_available_types()
    return {"types": types, "count": len(types)}


@skill(name="sync-prompt", description="同步 Prompt 配置 - 将自定义 Prompt 保存到 prompts 目录")
def sync_prompt_config(
    credential_type: str,
    prompt_content: str,
    overwrite: bool = True,
    version: str = "1.0.0",
    activate: bool = False,
) -> dict[str, Any]:
    """同步 Prompt 配置"""
    return sync_prompt(
        credential_type=credential_type,
        prompt_content=prompt_content,
        overwrite=overwrite,
        version=version,
        activate=activate,
        storage_manager=_get_storage_manager(),
    )


@skill(name="query-prompt", description="查询 Prompt 配置 - 查询凭证类型的 Prompt 配置")
def query_prompt_config(
    credential_type: str | None = None,
    version: str | None = None,
) -> dict[str, Any]:
    """查询 Prompt 配置"""
    result = query_prompt(
        credential_type=credential_type,
        version=version,
        storage_manager=_get_storage_manager(),
    )
    return {"prompts": result, "count": len(result)}


@skill(name="activate-prompt", description="激活 Prompt 配置 - 将指定版本的 Prompt 设为激活状态")
def activate_prompt_config(
    credential_type: str,
    version: str,
) -> dict[str, Any]:
    """激活指定版本的 Prompt"""
    return activate_prompt(
        credential_type=credential_type,
        version=version,
        storage_manager=_get_storage_manager(),
    )


if __name__ == "__main__":
    from skills_mcp_server.common.skill_utils import list_registered_skills

    logger.info(f"已注册 Skills: {list_registered_skills()}")
