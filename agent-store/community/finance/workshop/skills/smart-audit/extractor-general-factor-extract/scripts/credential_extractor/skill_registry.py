"""Skill 注册器模块"""

import importlib.util
from collections.abc import Callable
from pathlib import Path
from typing import Any

import yaml
from loguru import logger

from .models import ErrorCode, SkillConfig, SkillResult, VLConfig


class SkillRegistry:
    """Skill 注册和管理"""

    def __init__(self, skills_dir: str | None = None):
        """
        初始化 Skill 注册器

        Args:
            skills_dir: Skill 目录路径，默认为 skills/
        """
        if skills_dir:
            self.skills_dir = Path(skills_dir)
        else:
            # 默认查找项目根目录下的 skills 目录
            self.skills_dir = Path(__file__).parent.parent.parent.parent.parent / "skills"

        self.registered_skills: dict[str, SkillConfig] = {}
        self._skill_functions: dict[str, Callable] = {}

    def scan_skills_directory(self) -> dict[str, SkillConfig]:
        """
        扫描 Skill 目录，发现并注册所有 Skill

        优先从 sub-skills.yaml 加载声明的子技能，
        其次扫描 skills/ 目录（向后兼容）。

        Returns:
            已注册的 Skill 配置字典
        """
        # 1. 从 sub-skills.yaml 加载子技能
        sub_skills_config = Path(__file__).parent.parent / "configs" / "sub-skills.yaml"
        if sub_skills_config.exists():
            self._register_sub_skills_from_config(sub_skills_config)

        # 2. 扫描 skills/ 目录（向后兼容）
        if not self.skills_dir.exists():
            logger.info(f"Skill 目录不存在: {self.skills_dir}")
            return self.registered_skills

        logger.info(f"开始扫描 Skill 目录: {self.skills_dir}")

        for skill_path in self.skills_dir.iterdir():
            if skill_path.is_dir():
                self._register_skill(skill_path)

        logger.info(f"共注册 {len(self.registered_skills)} 个 Skill")
        return self.registered_skills

    def _register_sub_skills_from_config(self, config_file: Path) -> bool:
        """
        从 sub-skills.yaml 注册子技能

        Args:
            config_file: sub-skills.yaml 路径

        Returns:
            是否注册成功
        """
        try:
            with open(config_file, encoding="utf-8") as f:
                config = yaml.safe_load(f)

            sub_skills = config.get("sub_skills", [])
            logger.info(f"从 sub-skills.yaml 加载 {len(sub_skills)} 个子技能")

            for sub in sub_skills:
                base_path = Path(__file__).parent.parent.parent.parent / sub["path"]
                skill_yaml_path = base_path / sub.get("skill_yaml", "SKILL.yaml")

                if not skill_yaml_path.exists():
                    logger.warning(f"子技能配置文件不存在: {skill_yaml_path}")
                    continue

                with open(skill_yaml_path, encoding="utf-8") as f:
                    raw_config = yaml.safe_load(f)

                skill_config = SkillConfig(**raw_config)
                credential_type = skill_config.credential_type

                # 加载 Skill 函数
                if skill_config.entry:
                    # 入口文件在 scripts/ 目录下
                    skill_dir = base_path / "scripts"
                    func = self._load_skill_function(skill_dir, skill_config.entry)
                    if func:
                        self._skill_functions[credential_type] = func

                self.registered_skills[credential_type] = skill_config
                logger.info(f"成功注册子技能: {credential_type} ({skill_config.name})")

            return True

        except Exception as e:
            logger.error(f"加载 sub-skills.yaml 失败: {e}")
            return False

    def _register_skill(self, skill_path: Path) -> bool:
        """
        注册单个 Skill

        Args:
            skill_path: Skill 目录路径

        Returns:
            是否注册成功
        """
        config_file = skill_path / "SKILL.yaml"
        if not config_file.exists():
            # 向后兼容扫描属 best-effort 兜底：目录无根级 SKILL.yaml 视为
            # 非此机制注册的普通目录，正常跳过，不作为告警上抛
            logger.debug(f"跳过非 Skill 目录（无根级 SKILL.yaml）: {skill_path}")
            return False

        try:
            with open(config_file, encoding="utf-8") as f:
                raw_config = yaml.safe_load(f)

            config = SkillConfig(**raw_config)
            credential_type = config.credential_type

            # 加载 Skill 函数
            if config.entry:
                func = self._load_skill_function(skill_path, config.entry)
                if func:
                    self._skill_functions[credential_type] = func

            self.registered_skills[credential_type] = config
            logger.info(f"成功注册 Skill: {credential_type} ({config.name})")
            return True

        except Exception as e:
            logger.error(f"注册 Skill 失败: {skill_path}, 错误: {e}")
            return False

    @staticmethod
    def _load_skill_function(self, skill_path: Path, entry: dict[str, str]) -> Callable | None:
        """
        加载 Skill 入口函数

        Args:
            skill_path: Skill 目录路径
            entry: 入口配置 {module, function}

        Returns:
            函数对象或 None
        """
        module_name = entry.get("module")
        function_name = entry.get("function")

        if not module_name or not function_name:
            logger.warning(f"Skill 入口配置不完整: {entry}")
            return None

        module_file = skill_path / f"{module_name}.py"
        if not module_file.exists():
            logger.warning(f"Skill 模块文件不存在: {module_file}")
            return None

        try:
            spec = importlib.util.spec_from_file_location(module_name, module_file)
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)

            func = getattr(module, function_name, None)
            if func and callable(func):
                return func
            else:
                logger.warning(f"Skill 函数不存在: {function_name}")
                return None

        except Exception as e:
            logger.error(f"加载 Skill 函数失败: {module_file}, 错误: {e}")
            return None

    def find_skill(self, credential_type: str) -> SkillConfig | None:
        """
        查找匹配的 Skill

        Args:
            credential_type: 凭证类型

        Returns:
            SkillConfig 或 None
        """
        return self.registered_skills.get(credential_type)

    def execute_skill(
        self,
        credential_type: str,
        images: list,
        vl_config: VLConfig,
        llm_config: dict[str, Any] | None = None,
        custom_prompt: str | None = None,
    ) -> SkillResult:
        """
        执行 Skill

        Args:
            credential_type: 凭证类型
            images: 图片列表
            vl_config: VL 配置
            llm_config: LLM 配置（可选，用于两阶段流程）
            custom_prompt: 自定义 Prompt（可选，传入时覆盖 Skill 内部的 Prompt）

        Returns:
            SkillResult
        """
        func = self._skill_functions.get(credential_type)
        if not func:
            logger.warning(f"Skill 没有可执行函数: {credential_type}")
            return SkillResult(
                success=False,
                error_code=ErrorCode.SKILL_CALL_FAILED,
                error_message=f"Skill 没有可执行函数: {credential_type}",
            )

        try:
            logger.info(f"开始执行 Skill: {credential_type}")
            # 根据函数签名判断参数
            import inspect

            sig = inspect.signature(func)
            params = list(sig.parameters.keys())

            # 构建 kwargs
            kwargs = {"images": images, "vl_config": vl_config.model_dump()}

            # 如果函数支持 llm_config 参数，传递它
            if "llm_config" in params and llm_config is not None:
                kwargs["llm_config"] = llm_config
                logger.info(f"Skill 支持 llm_config 参数，已传递")

            # 如果函数支持 custom_prompt 参数，传递它
            if "custom_prompt" in params and custom_prompt is not None:
                kwargs["custom_prompt"] = custom_prompt
                logger.info(f"Skill 支持 custom_prompt 参数，已传递")

            result = func(**kwargs)

            # 校验返回结果
            if isinstance(result, dict):
                return SkillResult(
                    success=result.get("success", True),
                    data=result.get("data"),
                    error_code=result.get("error_code"),
                    error_message=result.get("error_message"),
                )
            elif isinstance(result, SkillResult):
                return result
            else:
                return SkillResult(
                    success=False,
                    error_code=ErrorCode.SKILL_CALL_FAILED,
                    error_message=f"Skill 返回类型不正确: {type(result)}",
                )

        except Exception as e:
            logger.error(f"执行 Skill 失败: {credential_type}, 错误: {e}")
            return SkillResult(
                success=False, error_code=ErrorCode.SKILL_CALL_FAILED, error_message=f"执行 Skill 异常: {str(e)}"
            )

    def list_registered_skills(self) -> list:
        """
        列出所有已注册的 Skill

        Returns:
            Skill 名称列表
        """
        return list(self.registered_skills.keys())
