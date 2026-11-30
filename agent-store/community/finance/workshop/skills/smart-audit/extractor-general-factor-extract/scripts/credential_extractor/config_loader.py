"""配置加载器模块"""

import base64
import re
from pathlib import Path
from typing import Any

import yaml
from loguru import logger

from .models import PromptConfig


class ConfigLoader:
    """Prompt 配置加载器，支持 .yaml 和 .md 格式"""

    def __init__(
        self,
        prompts_dir: str | None = None,
        storage_manager: Any | None = None,
    ):
        """
        初始化配置加载器

        Args:
            prompts_dir: Prompt 配置目录路径，默认为 src/prompts
            storage_manager: PromptStorageManager 实例（可选）
        """
        if prompts_dir:
            self.prompts_dir = Path(prompts_dir)
        else:
            # 默认查找 assets/prompts 目录
            self.prompts_dir = Path(__file__).parent.parent.parent / "assets" / "prompts"

        self.storage_manager = storage_manager
        self.cache: dict = {}

    @staticmethod
    def _parse_markdown_with_frontmatter(content: str) -> tuple[dict, str]:
        """
        解析包含 YAML frontmatter 的 Markdown 文件

        Args:
            content: Markdown 文件内容

        Returns:
            (frontmatter_dict, markdown_body)
        """
        # 匹配 YAML frontmatter (以 --- 开始和结束)
        pattern = r"^---\s*\n(.*?)\n---\s*\n(.*)$"
        match = re.match(pattern, content, re.DOTALL)

        if match:
            frontmatter_str = match.group(1)
            body = match.group(2).strip()
            frontmatter = yaml.safe_load(frontmatter_str)
            return frontmatter, body
        else:
            # 没有 frontmatter，整个内容作为 body
            return {}, content.strip()

    def _find_config_file(self, credential_type: str) -> Path | None:
        """
        查找凭证类型的配置文件（优先 .md，其次 .yaml）

        Args:
            credential_type: 凭证类型名称

        Returns:
            配置文件路径或 None
        """
        # 优先查找 .md 文件
        md_file = self.prompts_dir / f"{credential_type}.md"
        if md_file.exists():
            return md_file

        # 尝试小写匹配 .md
        md_file_lower = self.prompts_dir / f"{credential_type.lower()}.md"
        if md_file_lower.exists():
            return md_file_lower

        # 其次查找 .yaml 文件（兼容旧格式）
        yaml_file = self.prompts_dir / f"{credential_type}.yaml"
        if yaml_file.exists():
            return yaml_file

        # 尝试小写匹配 .yaml
        yaml_file_lower = self.prompts_dir / f"{credential_type.lower()}.yaml"
        if yaml_file_lower.exists():
            return yaml_file_lower

        return None

    def _load_from_file(self, credential_type: str) -> PromptConfig | None:
        """从文件系统加载 Prompt 配置"""
        config_file = self._find_config_file(credential_type)
        if not config_file:
            return None

        try:
            with open(config_file, encoding="utf-8") as f:
                content = f.read()

            # 根据文件类型解析
            if config_file.suffix == ".md":
                frontmatter, body = self._parse_markdown_with_frontmatter(content)
                raw_config = frontmatter.copy()
                raw_config["prompt"] = body
                if "name" not in raw_config:
                    raw_config["name"] = credential_type
            else:
                raw_config = yaml.safe_load(content)

            config = PromptConfig(**raw_config)
            self.cache[f"prompt:{credential_type}"] = config
            logger.info(f"成功加载 Prompt 配置: {credential_type} (格式: {config_file.suffix})")
            return config

        except Exception as e:
            logger.error(f"加载 Prompt 配置失败: {credential_type}, 错误: {e}")
            return None

    def load_prompt_config(self, credential_type: str) -> PromptConfig | None:
        """
        加载指定凭证类型的 Prompt 配置（优先 DB，miss 回退到文件）

        Args:
            credential_type: 凭证类型名称

        Returns:
            PromptConfig 或 None（未找到）
        """
        cache_key = f"prompt:{credential_type}"
        if cache_key in self.cache:
            return self.cache[cache_key]

        # 1. 优先从数据库加载
        if self.storage_manager:
            db_result = self.storage_manager.load(credential_type)
            if db_result:
                config = PromptConfig(
                    name=credential_type,
                    version=db_result.get("version", "1.0.0"),
                    prompt=db_result["prompt_content"],
                )
                self.cache[cache_key] = config
                logger.info(f"成功加载 Prompt 配置: {credential_type} v{config.version} (来源: DB)")
                return config

        # 2. 回退到文件系统
        config = self._load_from_file(credential_type)
        if config:
            return config

        logger.warning(f"未找到凭证类型 [{credential_type}] 的 Prompt 配置")
        return None

    def load_default_config(self) -> PromptConfig:
        """
        加载默认 Prompt 配置

        Returns:
            PromptConfig
        """
        cache_key = "prompt:default"
        if cache_key in self.cache:
            return self.cache[cache_key]

        # 优先查找 .md 格式
        md_file = self.prompts_dir / "default.md"
        yaml_file = self.prompts_dir / "default.yaml"

        config_file = None
        if md_file.exists():
            config_file = md_file
        elif yaml_file.exists():
            config_file = yaml_file

        if not config_file:
            logger.error("默认 Prompt 配置文件不存在")
            raise FileNotFoundError(f"默认配置文件不存在: {self.prompts_dir}")

        try:
            with open(config_file, encoding="utf-8") as f:
                content = f.read()

            # 根据文件类型解析
            if config_file.suffix == ".md":
                frontmatter, body = self._parse_markdown_with_frontmatter(content)
                raw_config = frontmatter.copy()
                raw_config["prompt"] = body
                if "name" not in raw_config:
                    raw_config["name"] = "default"
            else:
                raw_config = yaml.safe_load(content)

            config = PromptConfig(**raw_config)
            self.cache[cache_key] = config
            logger.info(f"成功加载默认 Prompt 配置 (格式: {config_file.suffix})")
            return config

        except Exception as e:
            logger.error(f"加载默认 Prompt 配置失败: {e}")
            raise

    def list_available_types(self) -> list:
        """
        列出所有可用的凭证类型

        Returns:
            凭证类型名称列表
        """
        types = []
        if self.prompts_dir.exists():
            # 收集所有 .md 文件
            for f in self.prompts_dir.glob("*.md"):
                if f.stem != "default":
                    types.append(f.stem)
            # 收集所有 .yaml 文件（排除已有 .md 的）
            for f in self.prompts_dir.glob("*.yaml"):
                if f.stem != "default" and f.stem not in types:
                    types.append(f.stem)
        return types

    @staticmethod
    def validate_base64(base64_str: str) -> bool:
        """
        校验 Base64 字符串是否有效

        Args:
            base64_str: Base64 编码字符串

        Returns:
            是否有效
        """
        try:
            clean_str = base64_str.strip()
            if not clean_str:
                return False
            base64.b64decode(clean_str, validate=True)
            return True
        except Exception:
            return False

    def sync_prompt(
        self,
        credential_type: str,
        prompt_content: str,
        overwrite: bool = True,
        version: str = "1.0.0",
        activate: bool = False,
    ) -> dict[str, Any]:
        """
        同步 Prompt 配置到数据库

        Args:
            credential_type: 凭证类型名称
            prompt_content: Prompt 内容（Markdown 格式）
            overwrite: 是否覆盖已存在的版本
            version: 版本号（默认 "1.0.0"）
            activate: 是否立即激活该版本

        Returns:
            {
                "success": bool,
                "version": str,
                "message": str,
                "size": int,
            }
        """
        if not credential_type:
            return {"success": False, "message": "凭证类型不能为空"}

        if not prompt_content or not prompt_content.strip():
            return {"success": False, "message": "Prompt 内容不能为空"}

        content = prompt_content.strip()

        # 如果配置了数据库存储，写入数据库
        if self.storage_manager:
            # 检查版本是否已存在
            existing = self.storage_manager.storage.load(credential_type, version)
            if existing and not overwrite:
                return {
                    "success": False,
                    "version": version,
                    "message": f"凭证类型 [{credential_type}] 的版本 {version} 已存在，设置 overwrite=true 以覆盖",
                }

            result = self.storage_manager.save(credential_type, content, version, "api", activate)
            result["version"] = version
            result["size"] = len(content)
            # 清除缓存
            self.cache.pop(f"prompt:{credential_type}", None)
            return result

        # 否则回退到文件系统（兼容无数据库模式）
        if not self.prompts_dir.exists():
            self.prompts_dir.mkdir(parents=True, exist_ok=True)
            logger.info(f"创建 Prompts 目录: {self.prompts_dir}")

        target_file = self.prompts_dir / f"{credential_type}.md"
        if target_file.exists() and not overwrite:
            return {
                "success": False,
                "version": version,
                "file_path": str(target_file),
                "message": f"凭证类型 [{credential_type}] 的 Prompt 已存在，设置 overwrite=true 以覆盖",
            }

        try:
            with open(target_file, "w", encoding="utf-8") as f:
                f.write(content)

            file_size = target_file.stat().st_size
            action = "覆盖" if target_file.exists() else "创建"
            logger.info(f"{action} Prompt 文件: {target_file} ({file_size} bytes)")
            self.cache.pop(f"prompt:{credential_type}", None)
            return {
                "success": True,
                "version": version,
                "file_path": str(target_file),
                "size": file_size,
                "message": f"成功{action} Prompt: {credential_type} v{version}",
            }
        except Exception as e:
            logger.error(f"保存 Prompt 文件失败: {credential_type}, 错误: {e}")
            return {"success": False, "version": version, "message": f"保存 Prompt 文件失败: {str(e)}"}

    def list_prompts(self, credential_type: str | None = None) -> list[dict[str, Any]]:
        """
        列出 Prompt 配置（DB 优先，合并文件系统记录作为兜底）

        Args:
            credential_type: 凭证类型（可选），不传则列出所有

        Returns:
            Prompt 记录列表
        """
        result: list[dict[str, Any]] = []

        # 1. 从数据库加载
        if self.storage_manager:
            if credential_type:
                result = self.storage_manager.list_versions(credential_type)
            else:
                result = self.storage_manager.list_all()

        # 2. 合并文件系统中的记录（兜底未同步到 DB 的 prompt）
        if credential_type:
            file_types = [credential_type]
        else:
            file_types = self.list_available_types()
        for t in file_types:
            try:
                config = self._load_from_file(t)
                if config:
                    file_version = getattr(config, "version", "1.0.0")
                    # 去重：检查 DB 是否已有该记录
                    exists = any(r.get("credential_type") == t and r.get("version") == file_version for r in result)
                    if not exists:
                        result.append(
                            {
                                "credential_type": t,
                                "version": file_version,
                                "prompt_content": config.prompt,
                                "source": "file",
                            }
                        )
            except Exception:
                logger.debug("忽略可预期异常，回退处理")

        return result
