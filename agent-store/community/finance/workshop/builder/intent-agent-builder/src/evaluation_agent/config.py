"""Evaluation Agent 部署配置与凭据进程注入。

消费 Runtime 统一部署配置的最小 YAML 夹具（字段以 Runtime FEAT-001 交付后对齐为准）。
凭据仅从环境变量或部署配置引用的环境变量名读取，不经 Agent Message 传递、不反问索要。
"""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any

import yaml
from finance_builder_base.contracts import ContractModel, ErrorDetail
from pydantic import Field, field_validator

from transport_policy import loopback_service_url, require_loopback_host

DEFAULT_AGENT_ID = "evaluation-agent"


class ConfigError(ValueError):
    """部署配置或凭据注入失败，message 公共安全（不含凭据值与服务端绝对路径）。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail


class AgentSection(ContractModel):
    id: str = DEFAULT_AGENT_ID
    name: str = DEFAULT_AGENT_ID
    version: str = "0.1.1"


class ListenSection(ContractModel):
    host: str = "127.0.0.1"
    port: int = Field(default=8091, ge=1, le=65535)

    @field_validator("host")
    @classmethod
    def reject_external_cleartext_listener(cls, value: str) -> str:
        return require_loopback_host(value)


class A2ASection(ContractModel):
    interface_url: str = loopback_service_url("127.0.0.1", 8092, "/a2a/jsonrpc/")


class PersistenceSection(ContractModel):
    """持久化配置；正式运行禁止 in_memory。"""

    state_root: str = Field(min_length=1)
    checkpointer_type: str = Field(default="persistence", pattern=r"^(persistence|in_memory)$")
    allow_in_memory: bool = False
    db_type: str = Field(default="sqlite", pattern=r"^(sqlite|shelve)$")


class CredentialSpec(ContractModel):
    """单个凭据的注入声明：只记录环境变量名，绝不记录凭据值。"""

    env: str = Field(min_length=1)
    required: bool = True


class EvaluationDeploymentConfig(ContractModel):
    """Evaluation Agent 统一部署配置（最小夹具形态）。"""

    agent: AgentSection = Field(default_factory=AgentSection)
    listen: ListenSection = Field(default_factory=ListenSection)
    a2a: A2ASection = Field(default_factory=A2ASection)
    persistence: PersistenceSection
    workspace_root: str = Field(min_length=1)
    credentials: dict[str, CredentialSpec] = Field(default_factory=dict)

    @property
    def state_dir_name(self) -> str:
        """本 Agent 在持久化状态根目录下的独立子目录名。"""
        return self.agent.id


def load_deployment_config(path: str | Path) -> EvaluationDeploymentConfig:
    """从 YAML 夹具加载部署配置；失败时抛出公共安全的 ConfigError。"""
    config_path = Path(path)
    if not config_path.is_file():
        raise ConfigError(
            ErrorDetail(
                code="evaluation.config_missing",
                message="deployment config file is missing",
                field="config_path",
            )
        )
    try:
        raw: Any = yaml.safe_load(config_path.read_text(encoding="utf-8"))
    except yaml.YAMLError as exc:
        raise ConfigError(
            ErrorDetail(
                code="evaluation.config_invalid",
                message="deployment config is not valid YAML",
                field="config_path",
            )
        ) from exc
    if not isinstance(raw, dict):
        raise ConfigError(
            ErrorDetail(
                code="evaluation.config_invalid",
                message="deployment config must be a mapping",
                field="config_path",
            )
        )
    try:
        return EvaluationDeploymentConfig.model_validate(raw)
    except ValueError as exc:
        raise ConfigError(
            ErrorDetail(
                code="evaluation.config_invalid",
                message="deployment config failed validation",
            )
        ) from exc


class CredentialVault:
    """进程内凭据保管：只进不出，repr/日志永不泄露值。

    凭据在进程启动（装配）时从环境变量注入；业务实例经 ``get`` 取用，
    不进入 Agent Message，不出现在日志中。
    """

    __slots__ = ("_secrets",)

    def __init__(self, secrets: dict[str, str]) -> None:
        object.__setattr__(self, "_secrets", dict(secrets))

    @staticmethod
    def __setattr__(name: str, value: Any) -> None:  # 冻结
        raise AttributeError("CredentialVault is immutable")

    def __repr__(self) -> str:
        names = sorted(self._secrets)
        return f"CredentialVault(<redacted>, names={names})"

    __str__ = __repr__

    def names(self) -> list[str]:
        return sorted(self._secrets)

    def get(self, name: str) -> str:
        try:
            return self._secrets[name]
        except KeyError:
            raise ConfigError(
                ErrorDetail(
                    code="evaluation.credential_missing",
                    message="required credential is not injected",
                    field=name,
                )
            ) from None

    def values_snapshot(self) -> tuple[str, ...]:
        """仅供安全自检（如测试扫描）使用；不用于日志或消息。"""
        return tuple(self._secrets.values())


def inject_credentials(
    specs: dict[str, CredentialSpec],
    *,
    environ: dict[str, str] | None = None,
) -> CredentialVault:
    """按配置声明从环境变量注入凭据。

    必填凭据缺失时抛出 ConfigError（消息只含逻辑名，不含任何凭据材料）；
    进程不会通过 Agent Message 反问索要凭据。
    """
    env = os.environ if environ is None else environ
    secrets: dict[str, str] = {}
    for logical_name, spec in specs.items():
        value = env.get(spec.env)
        if value is None or value == "":
            if spec.required:
                raise ConfigError(
                    ErrorDetail(
                        code="evaluation.credential_missing",
                        message="required credential environment variable is not set",
                        field=logical_name,
                    )
                )
            continue
        secrets[logical_name] = value
    return CredentialVault(secrets)
