"""MCP 服务模块"""

import json
import os

from fastmcp import FastMCP
from pydantic import BaseModel, Field

from .core import CredentialExtractor

# 创建 MCP 服务实例
mcp = FastMCP("credential-extractor")


def _require_admin() -> None:
    """写操作鉴权守卫：仅当环境变量 FCC_ADMIN_TOKEN 已配置且非空时允许执行。

    公开 MCP 工具不应无鉴权暴露生产写入口。部署时设置 FCC_ADMIN_TOKEN，
    调用方需在同一进程环境内配置该变量方可执行 sync/activate 等写操作。
    """
    token = os.getenv("FCC_ADMIN_TOKEN", "").strip()
    if not token:
        raise PermissionError(
            "生产写操作已被禁止：未配置 FCC_ADMIN_TOKEN。"
            "请在受控的管理环境设置 FCC_ADMIN_TOKEN 后再调用 sync_prompt_config / activate_prompt_config。"
        )


class VLConfigInput(BaseModel):
    """VL 配置输入"""

    api_key: str = Field(..., description="API 密钥")
    api_url: str = Field(..., description="API 端点 URL")
    model: str = Field(..., description="模型名称")
    timeout: int = Field(default=60, description="请求超时秒数")


@mcp.tool()
def extract_credential_info(
    credential_type: str, images: list[str], vl_config: VLConfigInput, custom_prompt: str | None = None
) -> str:
    """
    提取凭证图像中的关键信息。

    支持多种凭证类型（如信用证、发票、提单等），返回结构化数据和匹配状态。

    Args:
        credential_type: 凭证类型名称（如 "信用证"、"发票"）
        images: Base64 编码的凭证图片列表
        vl_config: VL 模型配置
        custom_prompt: 自定义提取 Prompt，传入时将覆盖默认配置和专用 Skill 的 Prompt

    Returns:
        JSON 格式的提取结果，包含 success、data、matched_status、error_code、error_message
    """
    extractor = CredentialExtractor()

    vl_config_dict = vl_config.model_dump()
    result = extractor.extract(credential_type, images, vl_config_dict, custom_prompt=custom_prompt)

    return json.dumps(result.model_dump(), indent=2, ensure_ascii=False)


@mcp.tool()
def list_credential_types() -> str:
    """
    列出所有支持的凭证类型。

    Returns:
        JSON 格式的凭证类型列表
    """
    extractor = CredentialExtractor()
    types = extractor.list_available_types()

    return json.dumps({"types": types, "count": len(types)}, indent=2, ensure_ascii=False)


@mcp.tool()
def sync_prompt_config(
    credential_type: str,
    prompt_content: str,
    overwrite: bool = False,
    version: str = "1.0.0",
    activate: bool = False,
) -> str:
    """
    同步 Prompt 配置到数据库。

    Args:
        credential_type: 凭证类型名称
        prompt_content: Prompt 内容（Markdown 格式）
        overwrite: 是否覆盖已存在的版本（默认 False，需显式确认）
        version: 版本号（默认 "1.0.0"）
        activate: 是否立即激活该版本

    Returns:
        JSON 格式的同步结果
    """
    _require_admin()
    extractor = CredentialExtractor()
    result = extractor.sync_prompt(credential_type, prompt_content, overwrite, version, activate)

    return json.dumps(result, indent=2, ensure_ascii=False)


@mcp.tool()
def query_prompt_config(
    credential_type: str | None = None,
    version: str | None = None,
) -> str:
    """
    查询 Prompt 配置。

    Args:
        credential_type: 凭证类型名称（可选），不传则列出所有
        version: 版本号（可选），不传则列出所有版本

    Returns:
        JSON 格式的 Prompt 配置列表
    """
    extractor = CredentialExtractor()
    result = extractor.query_prompt(credential_type, version)

    return json.dumps({"prompts": result, "count": len(result)}, indent=2, ensure_ascii=False)


@mcp.tool()
def activate_prompt_config(
    credential_type: str,
    version: str,
) -> str:
    """
    激活指定版本的 Prompt。

    每个凭证类型同时只能有一个激活版本。

    Args:
        credential_type: 凭证类型名称
        version: 版本号

    Returns:
        JSON 格式的激活结果
    """
    _require_admin()
    extractor = CredentialExtractor()
    result = extractor.activate_prompt(credential_type, version)

    return json.dumps(result, indent=2, ensure_ascii=False)


def run_mcp_server():
    """运行 MCP 服务"""
    mcp.run()


if __name__ == "__main__":
    run_mcp_server()
