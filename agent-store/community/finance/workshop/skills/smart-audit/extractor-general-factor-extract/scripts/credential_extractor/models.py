"""凭证信息提取器数据模型"""

from typing import Any

from pydantic import BaseModel, Field


# 错误码定义
class ErrorCode:
    """错误码常量"""

    PARAM_VALIDATION_FAILED = 1001  # 参数校验失败
    BASE64_DECODE_FAILED = 1002  # Base64 解码失败
    CONFIG_LOAD_FAILED = 1003  # 配置加载失败
    SKILL_CALL_FAILED = 1004  # Skill 调用失败
    VL_MODEL_CALL_FAILED = 1005  # VL 模型调用失败
    VL_MODEL_RESPONSE_ERROR = 1006  # VL 模型响应异常


class VLConfig(BaseModel):
    """VL 模型配置"""

    api_key: str = Field(..., description="API 密钥")
    api_url: str = Field(..., description="API 端点 URL")
    model: str = Field(..., description="模型名称")
    timeout: int = Field(default=600, description="请求超时秒数")
    max_retries: int = Field(default=0, description="最大重试次数")


class ExtractRequest(BaseModel):
    """提取请求入参"""

    credential_type: str = Field(..., min_length=1, description="凭证类型，如 '信用证'、'发票'")
    images: list[str] = Field(..., min_length=1, description="凭证图片列表，Base64 编码")
    vl_config: VLConfig = Field(..., description="VL 模型配置")
    custom_prompt: str | None = Field(default=None, description="自定义提取 Prompt，传入时将覆盖默认配置")


class MatchedStatus(BaseModel):
    """匹配状态"""

    matched_skill: bool = Field(default=False, description="是否匹配到专用 Skill")
    matched_prompt: bool = Field(default=False, description="是否匹配到配置 Prompt")
    credential_type: str = Field(..., description="使用的凭证类型")


class ExtractResult(BaseModel):
    """提取结果"""

    success: bool = Field(..., description="是否成功")
    data: dict[str, Any] | None = Field(default=None, description="提取的数据，结构由 prompt schema 定义")
    matched_status: MatchedStatus = Field(..., description="匹配状态")
    error_code: int | None = Field(default=None, description="错误码，失败时返回")
    error_message: str | None = Field(default=None, description="错误描述，失败时返回")


class PromptConfig(BaseModel):
    """Prompt 配置模型"""

    name: str = Field(..., description="配置名称")
    version: str = Field(default="1.0.0", description="版本号")
    description: str = Field(default="", description="描述")
    prompt: str = Field(..., description="Prompt 内容")
    output_schema: dict[str, Any] | None = Field(default=None, description="输出 Schema")


class SkillConfig(BaseModel):
    """Skill 配置模型"""

    name: str = Field(..., description="Skill 名称")
    credential_type: str = Field(..., description="匹配的凭证类型")
    version: str = Field(default="1.0.0", description="版本号")
    description: str = Field(default="", description="描述")
    entry: dict[str, str] | None = Field(default=None, description="入口配置，包含 module 和 function")


class SkillResult(BaseModel):
    """Skill 执行结果"""

    success: bool = Field(..., description="是否成功")
    data: dict[str, Any] | None = Field(default=None, description="提取的数据")
    error_code: int | None = Field(default=None, description="错误码")
    error_message: str | None = Field(default=None, description="错误描述")
