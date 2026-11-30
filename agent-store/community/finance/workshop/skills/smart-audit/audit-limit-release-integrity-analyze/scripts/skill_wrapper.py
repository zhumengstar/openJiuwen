"""完整性审核 Skill - 适配 skills_mcp_server 框架"""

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

setup_skill_path(Path(__file__).parent.parent)

from completeness_auditor import CompletenessAuditor


def _resolve_vl_config(vl_config: dict | None = None) -> dict:
    if vl_config is None:
        resolved = get_config_loader().resolve_vl_config()
        if resolved is None:
            return None
        return resolved.model_dump() if isinstance(resolved, VLConfig) else resolved
    if isinstance(vl_config, VLConfig):
        return vl_config.model_dump()
    return vl_config


@skill(name="audit_completeness", description="审核材料完整性，判断关系证明/身份类/来源类是否齐全")
def audit_completeness(params: dict[str, Any]) -> dict[str, Any]:
    """完整性审核入口

    Args:
        params: dict with keys images, image_list, risk_category,
                control_duration, transaction_info, vl_config
    """
    images = params["images"]
    image_list = params["image_list"]
    risk_category = params["risk_category"]
    control_duration = params["control_duration"]
    transaction_info = params.get("transaction_info")
    vl_config = params.get("vl_config")
    """
    完整性审核入口

    Args:
        images: 图片列表
        image_list: 分类结果
        risk_category: 风险分类（"普通" 或 "加强"）
        control_duration: 管控时间是否大于4个月（"是" 或 "否"）
        transaction_info: 可疑交易流水（可选）
        vl_config: 视觉模型配置（可选）
    """
    resolved_config = _resolve_vl_config(vl_config)
    if resolved_config is None:
        return {"error": "服务端未配置 VL 模型"}
    auditor = CompletenessAuditor(resolved_config)
    return auditor.audit(images, image_list, risk_category, control_duration, transaction_info)


if __name__ == "__main__":
    logger.info(f"已注册 Skills: {list_registered_skills()}")
    logger.info("\n完整性审核 Skill 已就绪")
