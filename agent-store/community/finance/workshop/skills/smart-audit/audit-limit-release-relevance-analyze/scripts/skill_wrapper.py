"""相关性审核 Skill - 适配 skills_mcp_server 框架"""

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

from relevance_auditor import RelevanceAuditor


def _resolve_vl_config(vl_config: dict | None = None) -> dict:
    if vl_config is None:
        resolved = get_config_loader().resolve_vl_config()
        if resolved is None:
            return None
        return resolved.model_dump() if isinstance(resolved, VLConfig) else resolved
    if isinstance(vl_config, VLConfig):
        return vl_config.model_dump()
    return vl_config


@skill(name="audit_relevance", description="审核材料与案件的相关性，判断强相关/弱相关/不相关")
def audit_relevance(params: dict[str, Any]) -> dict[str, Any]:
    """相关性审核入口"""
    images = params["images"]
    image_list = params["image_list"]
    applicant_info = params["applicant_info"]
    transaction_info = params["transaction_info"]
    risk_category = params["risk_category"]
    control_duration = params["control_duration"]
    vl_config = params.get("vl_config")
    """相关性审核入口"""
    resolved_config = _resolve_vl_config(vl_config)
    if resolved_config is None:
        return {"error": "服务端未配置 VL 模型"}
    auditor = RelevanceAuditor(resolved_config)
    return auditor.audit(
        {
            "images": images,
            "image_list": image_list,
            "applicant_info": applicant_info,
            "transaction_info": transaction_info,
            "risk_category": risk_category,
            "control_duration": control_duration,
        }
    )


if __name__ == "__main__":
    logger.info(f"已注册 Skills: {list_registered_skills()}")
    logger.info("\n相关性审核 Skill 已就绪")
