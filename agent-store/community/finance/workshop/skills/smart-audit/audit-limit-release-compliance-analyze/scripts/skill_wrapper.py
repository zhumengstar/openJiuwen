"""
合规性审核 Skill - 适配 skills_mcp_server 框架

对已分类图片进行合规性审核，判断是否符合审核标准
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

# 设置路径
setup_skill_path(Path(__file__).parent.parent)

# 导入核心逻辑
from compliance_auditor import ComplianceAuditor


def _resolve_vl_config(vl_config: dict | None = None) -> dict:
    """解析 vl_config：未提供时自动从服务端配置读取"""
    if vl_config is None:
        resolved = get_config_loader().resolve_vl_config()
        if resolved is None:
            return None
        return resolved.model_dump() if isinstance(resolved, VLConfig) else resolved

    if isinstance(vl_config, VLConfig):
        return vl_config.model_dump()

    return vl_config


@skill(
    name="audit_compliance",
    description="对已分类图片进行合规性审核，判断是否符合审核标准。需要先调用 audit_image_classify 获取分类结果。",
)
def audit_compliance(
    images: list[str],
    image_list: list[dict],
    vl_config: dict | None = None,
) -> dict[str, Any]:
    """
    合规性审核入口

    Args:
        images: 图片列表，支持文件路径或 base64 字符串
        image_list: 分类结果列表，来自 audit_image_classify skill
            格式: [{"图片1": {"类型": "身份类", "图片名称": "本人身份证"}}, ...]
        vl_config: 视觉模型配置（可选）

    Returns:
        {
            "success": True,
            "data": {
                "详细推导过程": "...",
                "合规性审核推导过程总结": "...",
                "合规性审核结果": [{"图片1": "通过", "图片2": "不通过", ...}]
            }
        }
    """
    # 解析 vl_config
    resolved_config = _resolve_vl_config(vl_config)
    if resolved_config is None:
        return {"error": "服务端未配置 VL 模型"}

    # 实例化审核器并执行
    auditor = ComplianceAuditor(resolved_config)
    return auditor.audit(images, image_list)


if __name__ == "__main__":
    logger.info(f"已注册 Skills: {list_registered_skills()}")
    logger.info("\n合规性审核 Skill 已就绪")
