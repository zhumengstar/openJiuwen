"""build-types.yml 消费：文件需求清单、模版存在性校验与下载白名单。

字段结构（L2 §9）：``builder.name/purpose/scenario`` 与
``files[].name/purpose/format/required/template/target``；模版文件位于
build-types.yml 同级的 ``templates/`` 目录，启动时校验引用的每个模版文件
存在，缺失则告警（不阻塞启动，VER-004）。

``GET /api/templates/{filename}`` 的路径安全单独校验（L2 §9）：filename
必须逐字节命中 build-types.yml 引用的模版文件名（白名单），含路径分隔符、
``..`` 或未命中时 404，不访问文件系统。
"""

from __future__ import annotations

import logging
from pathlib import Path, PurePosixPath
from typing import Any

import yaml
from finance_builder_base.contracts import ContractModel, ErrorDetail
from pydantic import Field, field_validator

from webui.backend.config import ConfigError

LOGGER = logging.getLogger(__name__)

#: 模版文件固定存放于 build-types.yml 同级 templates/ 目录（L2 §9）。
TEMPLATES_DIR_NAME = "templates"


class BuilderSection(ContractModel):
    name: str = Field(min_length=1)
    purpose: str = ""
    scenario: str = ""


class BuildTypeFile(ContractModel):
    name: str = Field(min_length=1)
    purpose: str = ""
    format: str = ""
    required: bool = True
    template: str | None = None
    target: str = Field(min_length=1)

    @field_validator("template")
    @classmethod
    def template_must_be_plain_filename(cls, value: str | None) -> str | None:
        if value is None:
            return value
        if value != PurePosixPath(value).name or value in ("", ".", ".."):
            raise ValueError("files[].template must be a plain filename, not a path")
        return value

    @field_validator("target")
    @classmethod
    def target_must_be_relative_dir(cls, value: str) -> str:
        if PurePosixPath(value).is_absolute() or "\\" in value:
            raise ValueError("files[].target must be a relative directory path")
        parts = PurePosixPath(value).parts
        if not parts or any(part in ("", "..") for part in parts):
            raise ValueError("files[].target must be a non-empty relative directory")
        return value


class BuildTypesConfig(ContractModel):
    builder: BuilderSection
    files: list[BuildTypeFile] = Field(min_length=1)

    def public_payload(self) -> dict[str, Any]:
        """返回给前端的文件需求清单内容（无敏感信息，L2 §4）。"""
        return {
            "builder": self.builder.model_dump(),
            "files": [file.model_dump() for file in self.files],
        }


class BuildTypesBundle:
    """build-types.yml 解析结果 + 模版存在性校验 + 下载白名单。

    与配置加载解耦：仅负责清单语义；路径安全白名单由 ``resolve_template``
    单点提供（逐字节命中模版文件名，其余一律拒绝）。
    """

    def __init__(self, config: BuildTypesConfig, base_dir: Path) -> None:
        self._config = config
        self._templates_dir = base_dir / TEMPLATES_DIR_NAME
        self.missing_templates: list[str] = self._collect_missing_templates()

    @property
    def config(self) -> BuildTypesConfig:
        return self._config

    @property
    def templates_dir(self) -> Path:
        return self._templates_dir

    def public_payload(self) -> dict[str, Any]:
        return self._config.public_payload()

    def _collect_missing_templates(self) -> list[str]:
        missing: list[str] = []
        for file in self._config.files:
            template = file.template
            if template is None:
                continue
            if not (self._templates_dir / template).is_file():
                missing.append(template)
        for name in missing:
            # 告警不阻塞启动（L2 §9、FEAT-001 VER-004）；对应模版下载 404。
            LOGGER.warning(
                "build-types template file is missing: %s",
                name,
            )
        return missing

    def resolve_template(self, filename: str) -> Path | None:
        """按白名单解析模版文件；不可下载时返回 None（调用方回 404）。

        白名单 = build-types.yml 引用的模版文件名集合；``filename`` 必须
        逐字节命中其中一项（含路径分隔符、``..`` 天然不命中，且此分支
        不访问文件系统）。命中白名单后再校验文件存在：启动时已告警的
        缺失模版，下载同样返回 404 而非 500（VER-004）。
        """
        allowed = {file.template for file in self._config.files if file.template is not None}
        if filename not in allowed:
            return None
        resolved = self._templates_dir / filename
        return resolved if resolved.is_file() else None


def load_build_types(path: str | Path) -> BuildTypesBundle:
    """加载 build-types.yml 并完成模版存在性校验。"""
    config_path = Path(path)
    if not config_path.is_file():
        raise ConfigError(
            ErrorDetail(
                code="webui.build_types_missing",
                message="build-types config file is missing",
                field="build_types.path",
            )
        )
    try:
        raw: Any = yaml.safe_load(config_path.read_text(encoding="utf-8"))
    except yaml.YAMLError as exc:
        raise ConfigError(
            ErrorDetail(
                code="webui.build_types_invalid",
                message="build-types config is not valid YAML",
                field="build_types.path",
            )
        ) from exc
    if not isinstance(raw, dict):
        raise ConfigError(
            ErrorDetail(
                code="webui.build_types_invalid",
                message="build-types config must be a mapping",
                field="build_types.path",
            )
        )
    try:
        config = BuildTypesConfig.model_validate(raw)
    except ValueError as exc:
        raise ConfigError(
            ErrorDetail(
                code="webui.build_types_invalid",
                message="build-types config failed validation",
            )
        ) from exc
    return BuildTypesBundle(config, config_path.parent)
