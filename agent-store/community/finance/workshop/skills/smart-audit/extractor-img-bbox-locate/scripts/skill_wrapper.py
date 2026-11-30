"""
图像字段边界框定位 Skill

适配 skills_mcp_server 框架，添加 @skill 装饰器

支持：
- 单字段定位：定位单个字段在图像中的 bbox
- 批量定位：一次请求定位所有字段坐标
- 多页凭证：自动分页定位，合并去重
- 长图切片：超高/超宽图像自动切片后映射回全局坐标
"""

import logging
from pathlib import Path
from typing import Any

logger = logging.getLogger(__name__)

from skills_mcp_server.common.skill_utils import run_async, setup_skill_path
from skills_mcp_server.core.config import VLConfig, get_config_loader
from skills_mcp_server.core.decorator import skill

# 设置 sys.path 包含 scripts/ 目录
setup_skill_path(Path(__file__).parent.parent)

# 导入核心实现
from field_locator import FieldLocator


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
    name="locate-field",
    description="图像单字段定位 - 在图像中精确定位单个字段区域的边界框，返回千分制 bbox 坐标 [x1, y1, x2, y2]",
)
def locate_field(
    field_name: str,
    field_value: str,
    images: list[str],
    vl_config: dict | None = None,
) -> dict[str, Any]:
    """定位单个字段在图像中的 bbox"""
    resolved = _resolve_vl_config(vl_config)
    if resolved is None:
        return {"error": "服务端未配置 VL 模型", "bbox": None}

    locator = FieldLocator(
        api_key=resolved["api_key"],
        base_url=resolved["api_url"],
        model=resolved["model"],
        timeout=resolved.get("timeout", 180),
    )

    result = run_async(locator.locate_field(image_base64=images[0], field_name=field_name, field_value=field_value))

    return {
        "success": result.success,
        "bbox": result.bbox,
        "error": result.error,
        "processing_time_ms": result.processing_time_ms,
    }


@skill(
    name="locate-all-fields",
    description="图像批量字段定位 - 一次性定位图像中所有字段的边界框，返回每个字段的 bbox 坐标",
)
def locate_all_fields_skill(
    fields: dict[str, str],
    images: list[str],
    vl_config: dict | None = None,
) -> dict[str, Any]:
    """批量定位所有字段的 bbox"""
    resolved = _resolve_vl_config(vl_config)
    if resolved is None:
        return {"error": "服务端未配置 VL 模型", "bboxes": None}

    locator = FieldLocator(
        api_key=resolved["api_key"],
        base_url=resolved["api_url"],
        model=resolved["model"],
        timeout=resolved.get("timeout", 180),
    )

    result = run_async(locator.locate_all_fields(images=images, fields=fields))

    return {
        "success": result.success,
        "bboxes": result.bboxes,
        "error": result.error,
        "processing_time_ms": result.processing_time_ms,
    }


if __name__ == "__main__":
    from skills_mcp_server.common.skill_utils import list_registered_skills

    logger.info(f"已注册 Skills: {list_registered_skills()}")
