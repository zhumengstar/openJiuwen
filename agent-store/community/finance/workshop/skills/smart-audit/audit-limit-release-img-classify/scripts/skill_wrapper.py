"""
图像分类 Skill - 适配 skills_mcp_server 框架

将图片分类为4大类（身份类/来源类/关系证明/审查表）及其子类型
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
from skills_mcp_server.core.config import VLConfig, get_config_loader
from skills_mcp_server.core.decorator import skill

# 设置路径，使 classifier 可以被导入
setup_skill_path(Path(__file__).parent.parent)

# 导入核心逻辑
from classifier import ImageClassifier


def _resolve_vl_config(vl_config: dict | None = None) -> dict:
    """
    解析 vl_config：未提供时自动从服务端配置读取

    Args:
        vl_config: 调用方提供的配置（可选）

    Returns:
        完整的 vl_config dict
    """
    if vl_config is None:
        resolved = get_config_loader().resolve_vl_config()
        if resolved is None:
            return None
        return resolved.model_dump() if isinstance(resolved, VLConfig) else resolved

    if isinstance(vl_config, VLConfig):
        return vl_config.model_dump()

    return vl_config


@skill(
    name="audit_image_classify",
    description="将图片分类为4大类（身份类/来源类/关系证明/审查表）及其子类型。支持单张或多张图片分类。",
)
def classify_images(
    images: list[str],
    vl_config: dict | None = None,
) -> dict[str, Any]:
    """
    图像分类入口

    Args:
        images: 图片列表，支持文件路径或 base64 字符串
        vl_config: 视觉模型配置（可选，不传则使用服务端默认配置）
            - api_key: str
            - api_url: str
            - model: str (default: "__YOUR_VL_MODEL__")
            - timeout: int (default: 300)

    Returns:
        {
            "success": True,
            "data": {
                "图片分类": [
                    {"图片1": {"类型": "来源类", "图片名称": "微信聊天记录"}},
                    ...
                ]
            }
        }

        或失败时：
        {
            "success": False,
            "error": "错误信息"
        }
    """
    # 解析 vl_config
    resolved_config = _resolve_vl_config(vl_config)
    if resolved_config is None:
        return {"error": "服务端未配置 VL 模型，请检查 skills_config.yaml 或环境变量"}

    # 实例化分类器并执行
    classifier = ImageClassifier(resolved_config)
    return classifier.classify(images)


# 用于测试
if __name__ == "__main__":
    logger.info(f"已注册 Skills: {list_registered_skills()}")
    logger.info("\n图像分类 Skill 已就绪")
    logger.info("调用方式:")
    logger.info("  1. Python: from scripts.skill_wrapper import classify_images")
    logger.info("  2. HTTP: POST /skill/audit_image_classify")
    logger.info("  3. MCP: tools/call with name='audit_image_classify'")
