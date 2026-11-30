"""
凭证分类 Skill - 支持72类凭证分类

适配 skills_mcp_server 框架，添加 @skill 装饰器

支持：
- 单张或多张图片（文件路径或 base64 编码）
- 多张图片作为多页凭证整体分析，返回单一结果
"""

import logging
from pathlib import Path
from typing import Any

logger = logging.getLogger(__name__)

from skills_mcp_server.common.skill_utils import (
    list_registered_skills,
    setup_skill_path,
)
from skills_mcp_server.core.config import VLConfig, get_config_loader
from skills_mcp_server.core.decorator import skill

# 设置 sys.path 包含 scripts/ 目录
setup_skill_path(Path(__file__).parent.parent)

from classifier import VoucherClassifier


@skill(
    name="classification",
    description="凭证分类 - 将凭证图片分类到72种预定义类型。支持单张图片或多页凭证（多张图片整体分析返回单一结果），返回 is_in_list 标识是否在预定义列表中",
)
def classify_voucher(
    images: list[str],
    vl_config: dict | None = None,
) -> dict[str, Any]:
    """
    分类凭证图片

    Args:
        images: 图片列表（文件路径或base64编码）
        vl_config: VL 模型配置（可选，不传时自动从服务端配置读取）

    Returns:
        分类结果，包含 voucher_type、confidence、is_in_list
    """
    # 不传时自动从服务端配置读取
    if vl_config is None:
        vl_config = get_config_loader().resolve_vl_config()
        if vl_config is None:
            return {"error": "服务端未配置 VL 模型"}
        vl_config = vl_config.model_dump()

    # 兼容 VLConfig 对象和 dict
    if isinstance(vl_config, VLConfig):
        vl_config = vl_config.model_dump()

    classifier = VoucherClassifier(api_key=vl_config["api_key"], api_url=vl_config["api_url"], model=vl_config["model"])
    return classifier.classify(images)


if __name__ == "__main__":
    logger.info(f"已注册 Skills: {list_registered_skills()}")
