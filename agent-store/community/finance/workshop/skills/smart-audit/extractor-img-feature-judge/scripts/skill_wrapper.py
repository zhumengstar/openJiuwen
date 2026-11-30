"""
图像特征维度分析和元素等级判断 Skill

适配 skills_mcp_server 框架，添加 @skill 装饰器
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

from analyzer import VLModelConfig, analyze_image


@skill(
    name="image-analyzer",
    description="图像特征维度分析和元素等级判断 - 对凭证图像进行多维度特征分析（图像质量属性+元素类型检测）并评估元素质量等级（L1-L4）",
)
def analyze_image_skill(
    image_input: str,
    vl_config: dict | None = None,
    include_crop_base64: bool = True,
    output_format: str = "json",
) -> dict[str, Any]:
    """
    分析图像特征维度和元素等级

    Args:
        image_input: 图像输入（文件路径或base64编码）
        vl_config: VL 模型配置（可选，不传时自动从服务端配置读取）
        include_crop_base64: 是否返回裁剪图像base64
        output_format: 输出格式（json 或 summary）

    Returns:
        分析结果，包含图像质量属性、元素类型检测、元素等级判断等
    """
    # 不传时自动从服务端配置读取
    if vl_config is None:
        resolved = get_config_loader().resolve_vl_config()
        if resolved is None:
            return {"error": "服务端未配置 VL 模型"}
        vl_config = resolved.model_dump()
    elif isinstance(vl_config, VLConfig):
        vl_config = vl_config.model_dump()

    vl_model_config = VLModelConfig(
        api_key=vl_config["api_key"], base_url=vl_config["api_url"], model=vl_config["model"]
    )

    result = analyze_image(image_input=image_input, vl_config=vl_model_config, include_crop_base64=include_crop_base64)

    if output_format == "json":
        return result.to_dict()
    else:
        return {
            "sample_id": result.sample_id,
            "image_size": result.image_size,
            "summary": {
                "quality_dimensions": len(result.image_quality),
                "elements_detected": result.statistics.get("总bbox数", 0),
                "grade_distribution": result.statistics.get("等级分布", {}),
            },
            "timestamp": result.timestamp,
        }


if __name__ == "__main__":
    logger.info(f"已注册 Skills: {list_registered_skills()}")
