"""WebUI 部署配置：消费 Runtime 统一 YAML 中与 WebUI 有关的字段。

语义固定（L2 §9）：WebUI 监听地址、Orchestrator 基址（仅后端）、
状态目录、共享工作区根目录；另有部署包自带的 build-types.yml 路径。

安全约束（L1 §3.7）：Orchestrator 地址只保留在后端配置中，不下发给浏览器
（FEAT-001 VER-002/VER-003）；错误消息公共安全，不含服务端绝对路径。
"""

from __future__ import annotations

from pathlib import Path
from typing import Any
from urllib.parse import urlparse

import yaml
from finance_builder_base.contracts import ContractModel, ErrorDetail
from pydantic import Field, field_validator

DEFAULT_WEBUI_ID = "webui"


class ConfigError(ValueError):
    """部署配置加载或校验失败，message 公共安全（不含凭据与服务端绝对路径）。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail


class AgentSection(ContractModel):
    id: str = DEFAULT_WEBUI_ID
    name: str = DEFAULT_WEBUI_ID
    version: str = "0.1.1"


class ListenSection(ContractModel):
    host: str = "127.0.0.1"
    port: int = Field(default=8080, ge=1, le=65535)


class OrchestratorSection(ContractModel):
    """Orchestrator 基址（AgentApp 会话式入口）；仅后端持有，禁止下发浏览器。"""

    base_url: str = Field(min_length=1)
    #: 受信通道鉴权令牌（L2 §9：仅后端配置/环境，永不下发浏览器）。
    #: 缺省 None 表示 Orchestrator 未启用受信鉴权。
    token: str | None = Field(default=None)

    @field_validator("base_url")
    @classmethod
    def base_url_must_be_http(cls, value: str) -> str:
        parsed = urlparse(value)
        if parsed.scheme not in ("http", "https") or not parsed.netloc:
            raise ValueError("orchestrator.base_url must be an absolute http(s) URL")
        return value


class BuildTypesSection(ContractModel):
    """部署包自带 build-types.yml 的路径（模版目录在其同级 templates/）。"""

    path: str = Field(min_length=1)


class WebUIDeploymentConfig(ContractModel):
    """WebUI 统一部署配置（L2 §9 语义固定四项 + build-types 路径）。"""

    agent: AgentSection = Field(default_factory=AgentSection)
    listen: ListenSection = Field(default_factory=ListenSection)
    orchestrator: OrchestratorSection
    state_root: str = Field(min_length=1)
    workspace_root: str = Field(min_length=1)
    build_types: BuildTypesSection


def load_deployment_config(path: str | Path) -> WebUIDeploymentConfig:
    """从 YAML 加载部署配置；失败时抛出公共安全的 ConfigError。"""
    config_path = Path(path)
    if not config_path.is_file():
        raise ConfigError(
            ErrorDetail(
                code="webui.config_missing",
                message="deployment config file is missing",
                field="config_path",
            )
        )
    try:
        raw: Any = yaml.safe_load(config_path.read_text(encoding="utf-8"))
    except yaml.YAMLError as exc:
        raise ConfigError(
            ErrorDetail(
                code="webui.config_invalid",
                message="deployment config is not valid YAML",
                field="config_path",
            )
        ) from exc
    if not isinstance(raw, dict):
        raise ConfigError(
            ErrorDetail(
                code="webui.config_invalid",
                message="deployment config must be a mapping",
                field="config_path",
            )
        )
    try:
        return WebUIDeploymentConfig.model_validate(raw)
    except ValueError as exc:
        raise ConfigError(
            ErrorDetail(
                code="webui.config_invalid",
                message="deployment config failed validation",
            )
        ) from exc
