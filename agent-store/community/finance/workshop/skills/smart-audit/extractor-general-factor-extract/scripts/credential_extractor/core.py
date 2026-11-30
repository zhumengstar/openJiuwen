"""核心框架模块"""

import json
import sys
from pathlib import Path
from typing import Any

from loguru import logger

from .config_loader import ConfigLoader
from .models import (
    ErrorCode,
    ExtractResult,
    MatchedStatus,
    PromptConfig,
    VLConfig,
)
from .skill_registry import SkillRegistry
from .vl_client import VLClient

# 配置日志
logger.remove()
logger.add(
    sys.stderr,
    level="INFO",
    format="[<green>{time:YYYY-MM-DD HH:mm:ss}</green>] <level>{level}</level> | <cyan>{name}</cyan> | {message}",
)


class CredentialExtractor:
    """凭证信息提取器核心类"""

    def __init__(
        self,
        prompts_dir: str | None = None,
        skills_dir: str | None = None,
        storage_manager: Any | None = None,
    ):
        """
        初始化提取器

        Args:
            prompts_dir: Prompt 配置目录
            skills_dir: Skill 目录
            storage_manager: PromptStorageManager 实例（可选）
        """
        self.config_loader = ConfigLoader(prompts_dir, storage_manager)
        self.skill_registry = SkillRegistry(skills_dir)

        # 扫描注册 Skill
        self.skill_registry.scan_skills_directory()

    def extract(self, params: dict[str, Any]) -> ExtractResult:
        """执行凭证信息提取

        Args:
            params: dict with keys credential_type, images, vl_config,
                    llm_config, custom_prompt
        """
        credential_type = params["credential_type"]
        images = params["images"]
        vl_config = params["vl_config"]
        llm_config = params.get("llm_config")
        custom_prompt = params.get("custom_prompt")

        prompt_mode = "[自定义Prompt]" if custom_prompt else ""
        logger.info(f"开始提取凭证信息: 类型={credential_type}, 图片数={len(images)} {prompt_mode}")

        # 参数校验
        if not credential_type:
            return ExtractResult(
                success=False,
                matched_status=MatchedStatus(credential_type=""),
                error_code=ErrorCode.PARAM_VALIDATION_FAILED,
                error_message="凭证类型不能为空",
            )

        if not images:
            return ExtractResult(
                success=False,
                matched_status=MatchedStatus(credential_type=credential_type),
                error_code=ErrorCode.PARAM_VALIDATION_FAILED,
                error_message="图片列表不能为空",
            )

        # 构建 VL 配置
        try:
            vl_config_obj = VLConfig(**vl_config)
        except Exception as e:
            return ExtractResult(
                success=False,
                matched_status=MatchedStatus(credential_type=credential_type),
                error_code=ErrorCode.PARAM_VALIDATION_FAILED,
                error_message=f"VL 配置无效: {str(e)}",
            )

        matched_status = MatchedStatus(credential_type=credential_type)

        # 第一层：尝试匹配专用 Skill
        skill_config = self.skill_registry.find_skill(credential_type)
        if skill_config:
            matched_status.matched_skill = True
            logger.info(f"匹配到专用 Skill: {skill_config.name}")

            skill_result = self.skill_registry.execute_skill(
                credential_type, images, vl_config_obj, llm_config, custom_prompt
            )

            result = ExtractResult(
                success=skill_result.success,
                data=skill_result.data,
                matched_status=matched_status,
                error_code=skill_result.error_code,
                error_message=skill_result.error_message,
            )
            self._log_extract_result(credential_type, result)
            return result

        # 第二层：尝试匹配配置 Prompt（有 custom_prompt 则使用自定义的）
        if custom_prompt:
            prompt_config = PromptConfig(name="custom", prompt=custom_prompt)
            logger.info("使用传入的自定义 Prompt")
        else:
            prompt_config = self.config_loader.load_prompt_config(credential_type)
        if prompt_config:
            matched_status.matched_prompt = True
            logger.info(f"使用 Prompt: {prompt_config.name}")

            result = self._call_vl_with_prompt(images, prompt_config, vl_config_obj)
            extract_result = ExtractResult(
                success=result["success"],
                data=result.get("data"),
                matched_status=matched_status,
                error_code=result.get("error_code"),
                error_message=result.get("error_message"),
            )
            self._log_extract_result(credential_type, extract_result)
            return extract_result

        # 第三层：使用默认 Prompt
        logger.info(f"未匹配到专用处理逻辑，使用默认 Prompt")
        try:
            default_config = self.config_loader.load_default_config()
        except FileNotFoundError as e:
            return ExtractResult(
                success=False,
                matched_status=matched_status,
                error_code=ErrorCode.CONFIG_LOAD_FAILED,
                error_message=f"默认 Prompt 配置加载失败: {str(e)}",
            )

        result = self._call_vl_with_prompt(images, default_config, vl_config_obj)
        extract_result = ExtractResult(
            success=result["success"],
            data=result.get("data"),
            matched_status=matched_status,
            error_code=result.get("error_code"),
            error_message=result.get("error_message"),
        )
        self._log_extract_result(credential_type, extract_result)
        return extract_result

    @staticmethod
    def _call_vl_with_prompt(images: list[str], prompt_config: PromptConfig, vl_config: VLConfig) -> dict[str, Any]:
        """
        使用指定 Prompt 调用 VL 模型

        Args:
            images: 图片列表
            prompt_config: Prompt 配置
            vl_config: VL 配置

        Returns:
            结果字典
        """
        vl_client = VLClient(vl_config)
        try:
            result = vl_client.call_vl_model(images, prompt_config.prompt)
            return result
        finally:
            vl_client.close()

    @staticmethod
    def _log_extract_result(credential_type: str, result: ExtractResult) -> None:
        """
        打印提取结果到日志

        Args:
            credential_type: 凭证类型
            result: 提取结果
        """
        status = "成功" if result.success else "失败"
        if result.success:
            try:
                data_str = json.dumps(result.data, ensure_ascii=False, indent=2) if result.data else "{}"
                logger.info(f"提取{status}: 类型={credential_type} | 数据={data_str}")
            except Exception:
                logger.info(f"提取{status}: 类型={credential_type} | 数据={result.data}")
        else:
            logger.error(
                f"提取{status}: 类型={credential_type} | 错误码={result.error_code} | 错误信息={result.error_message}"
            )

    def list_available_types(self) -> list[str]:
        """
        列出所有可用的凭证类型

        Returns:
            凭证类型列表
        """
        types = set()

        # 来自 Prompt 配置
        types.update(self.config_loader.list_available_types())

        # 来自 Skill 注册
        types.update(self.skill_registry.list_registered_skills())

        return sorted(list(types))

    def sync_prompt(self, params: dict[str, Any]) -> dict[str, Any]:
        """同步 Prompt 配置到数据库

        Args:
            params: dict with keys credential_type, prompt_content,
                    overwrite, version, activate
        """
        credential_type = params["credential_type"]
        prompt_content = params["prompt_content"]
        overwrite = params.get("overwrite", True)
        version = params.get("version", "1.0.0")
        activate = params.get("activate", False)
        return self.config_loader.sync_prompt(credential_type, prompt_content, overwrite, version, activate)

    def activate_prompt(
        self,
        credential_type: str,
        version: str,
    ) -> dict[str, Any]:
        """
        激活指定版本的 Prompt

        Args:
            credential_type: 凭证类型名称
            version: 版本号

        Returns:
            激活结果字典
        """
        if self.config_loader.storage_manager:
            return self.config_loader.storage_manager.activate(credential_type, version)
        return {"success": False, "message": "未配置数据库存储"}

    def query_prompt(
        self,
        credential_type: str | None = None,
        version: str | None = None,
    ) -> list[dict[str, Any]]:
        """
        查询 Prompt 配置

        Args:
            credential_type: 凭证类型（可选）
            version: 版本号（可选）

        Returns:
            Prompt 记录列表
        """
        # 特殊处理：信用证的 vl_direct_prompt.md
        if credential_type == "信用证":
            return self._query_credit_letter_direct_prompt()

        all_prompts = self.config_loader.list_prompts(credential_type)
        if version and all_prompts:
            all_prompts = [p for p in all_prompts if p.get("version") == version]
        return all_prompts

    @staticmethod
    def _query_credit_letter_direct_prompt() -> list[dict[str, Any]]:
        """
        查询单张信用证的 Prompt 提示词

        Returns:
            包含 vl_direct_prompt.md 内容的单元素列表
        """
        skills_dir = Path(__file__).parent.parent.parent.parent / "credit-letter-extractor"
        prompt_file = skills_dir / "assets" / "prompts" / "vl_direct_prompt.md"

        if not prompt_file.exists():
            logger.warning(f"vl_direct_prompt.md 文件不存在: {prompt_file}")
            return []

        try:
            content = prompt_file.read_text(encoding="utf-8")
            return [
                {
                    "credential_type": "信用证",
                    "version": "direct",
                    "prompt_content": content,
                    "source": "file",
                }
            ]
        except Exception as e:
            logger.error(f"读取 vl_direct_prompt.md 失败: {e}")
            return []


# 便捷函数
def extract(params: dict[str, Any]) -> dict[str, Any]:
    """
    便捷提取函数

    Args:
        params: dict with keys credential_type, images, vl_config,
                llm_config, custom_prompt, prompts_dir, skills_dir,
                storage_manager
    """
    credential_type = params["credential_type"]
    images = params["images"]
    vl_config = params["vl_config"]
    llm_config = params.get("llm_config")
    custom_prompt = params.get("custom_prompt")
    prompts_dir = params.get("prompts_dir")
    skills_dir = params.get("skills_dir")
    storage_manager = params.get("storage_manager")
    """
    便捷提取函数

    Args:
        credential_type: 凭证类型
        images: Base64 编码的图片列表
        vl_config: VL 模型配置字典
        llm_config: LLM 模型配置字典（可选，用于两阶段流程如信用证）
        custom_prompt: 自定义提取 Prompt，传入时将覆盖默认配置和专用 Skill 的 Prompt
        prompts_dir: Prompt 配置目录（可选）
        skills_dir: Skill 目录（可选）
        storage_manager: PromptStorageManager 实例（可选）

    Returns:
        提取结果字典
    """
    extractor = CredentialExtractor(prompts_dir, skills_dir, storage_manager)
    result = extractor.extract(credential_type, images, vl_config, llm_config, custom_prompt)
    return result.model_dump()


def sync_prompt(params: dict[str, Any]) -> dict[str, Any]:
    """
    便捷同步 Prompt 配置函数

    Args:
        params: dict with keys credential_type, prompt_content,
                overwrite, version, activate, prompts_dir,
                skills_dir, storage_manager
    """
    credential_type = params["credential_type"]
    prompt_content = params["prompt_content"]
    overwrite = params.get("overwrite", True)
    version = params.get("version", "1.0.0")
    activate = params.get("activate", False)
    prompts_dir = params.get("prompts_dir")
    skills_dir = params.get("skills_dir")
    storage_manager = params.get("storage_manager")
    """
    便捷同步 Prompt 配置函数

    Args:
        credential_type: 凭证类型名称
        prompt_content: Prompt 内容（Markdown 格式）
        overwrite: 是否覆盖已存在的版本
        version: 版本号
        activate: 是否立即激活该版本
        prompts_dir: Prompt 配置目录（可选）
        skills_dir: Skill 目录（可选）
        storage_manager: PromptStorageManager 实例（可选）

    Returns:
        同步结果字典
    """
    extractor = CredentialExtractor(prompts_dir, skills_dir, storage_manager)
    return extractor.sync_prompt(credential_type, prompt_content, overwrite, version, activate)


def activate_prompt(
    credential_type: str,
    version: str,
    prompts_dir: str | None = None,
    skills_dir: str | None = None,
    storage_manager: Any | None = None,
) -> dict[str, Any]:
    """
    便捷激活 Prompt 版本函数

    Args:
        credential_type: 凭证类型名称
        version: 版本号
        prompts_dir: Prompt 配置目录（可选）
        skills_dir: Skill 目录（可选）
        storage_manager: PromptStorageManager 实例（可选）

    Returns:
        激活结果字典
    """
    extractor = CredentialExtractor(prompts_dir, skills_dir, storage_manager)
    return extractor.activate_prompt(credential_type, version)


def query_prompt(
    credential_type: str | None = None,
    version: str | None = None,
    prompts_dir: str | None = None,
    skills_dir: str | None = None,
    storage_manager: Any | None = None,
) -> list[dict[str, Any]]:
    """
    便捷查询 Prompt 配置函数

    Args:
        credential_type: 凭证类型（可选）
        version: 版本号（可选）
        prompts_dir: Prompt 配置目录（可选）
        skills_dir: Skill 目录（可选）
        storage_manager: PromptStorageManager 实例（可选）

    Returns:
        Prompt 记录列表
    """
    extractor = CredentialExtractor(prompts_dir, skills_dir, storage_manager)
    return extractor.query_prompt(credential_type, version)
