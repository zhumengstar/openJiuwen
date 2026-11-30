"""Orchestrator 部署配置与凭据进程注入。

消费 Runtime 统一部署配置的最小 YAML 夹具（字段以 Runtime FEAT-001 交付后对齐为准）。
凭据仅从环境变量或部署配置引用的环境变量名读取，不经 Agent Message 传递、不反问索要。

受信通道（决策 2）：AgentApp 与 A2A 端点强制绑定 loopback（127.0.0.1/localhost/::1），
非 loopback 配置在加载校验期拒绝启动；部署级共享 provisioning token 经
``trusted_channel.token_env`` 声明的环境变量在装配时注入（值绝不进入 YAML、
日志、消息或事件），未配置时受信通道 fail-closed（视为未就绪）。
"""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any

import yaml
from finance_builder_base.contracts import ContractModel, ErrorDetail
from pydantic import Field, ValidationInfo, field_validator

from orchestrator.session.state import DEFAULT_CORRECTION_BUDGET
from transport_policy import (
    is_loopback_host,
    loopback_service_url,
    require_loopback_host,
    require_permitted_service_url,
)

DEFAULT_AGENT_ID = "orchestrator"

#: 受信通道 provisioning token 的默认环境变量名（Runtime 拉起时注入）。
DEFAULT_PROVISIONING_TOKEN_ENV = "ORCHESTRATOR_PROVISIONING_TOKEN"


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
    port: int = Field(default=8090, ge=1, le=65535)

    @field_validator("host")
    @classmethod
    def host_must_be_loopback(cls, value: str) -> str:
        return require_loopback_host(value)


class A2ASection(ContractModel):
    interface_url: str = loopback_service_url("127.0.0.1", 8095, "/a2a/jsonrpc/")

    @field_validator("interface_url")
    @classmethod
    def interface_url_must_be_loopback(cls, value: str) -> str:
        from urllib.parse import urlsplit

        hostname = urlsplit(value).hostname or ""
        if not is_loopback_host(hostname):
            raise ValueError(
                "trusted channel requires a loopback A2A interface address (127.0.0.1); non-loopback binds are rejected"
            )
        return value


class TrustedChannelSection(ContractModel):
    """受信通道（决策 2）：只声明 provisioning token 的环境变量名，绝不记录值。"""

    token_env: str = Field(default=DEFAULT_PROVISIONING_TOKEN_ENV, min_length=1)


class DownstreamAgentEndpoint(ContractModel):
    """单个下游专业 Agent 的静态 A2A 入口（部署配置提供，不做动态服务发现）。"""

    url: str = Field(min_length=1)

    @field_validator("url")
    @classmethod
    def url_must_be_loopback(cls, value: str) -> str:
        return require_permitted_service_url(value)


class DownstreamAgentsSection(ContractModel):
    """四个专业 Agent 的静态服务地址（FEAT-003；缺省 None 表示该 Agent 未部署）。

    调用时地址缺失即"下游未就绪"明确错误，不在加载期强求四个全部配置。
    """

    intent_ingestion: DownstreamAgentEndpoint | None = None
    data_factory: DownstreamAgentEndpoint | None = None
    intent_agent_developer: DownstreamAgentEndpoint | None = None
    evaluation: DownstreamAgentEndpoint | None = None
    request_timeout_seconds: float = Field(default=120.0, gt=0)


class PersistenceSection(ContractModel):
    """持久化配置；正式运行禁止 in_memory。"""

    state_root: str = Field(min_length=1)
    checkpointer_type: str = Field(default="persistence", pattern=r"^(persistence|in_memory)$")
    allow_in_memory: bool = False
    db_type: str = Field(default="sqlite", pattern=r"^(sqlite|shelve)$")


class CompactionSection(ContractModel):
    """上下文压缩配置（FEAT-002）：阈值与最近消息窗口为部署配置项（默认值 L2 固定）。"""

    message_threshold: int = Field(default=40, ge=2)
    recent_window: int = Field(default=12, ge=1)

    @field_validator("recent_window")
    @classmethod
    def window_must_be_below_threshold(cls, value: int, info: ValidationInfo) -> int:
        threshold = info.data.get("message_threshold")
        if threshold is not None and value >= threshold:
            raise ValueError("compaction recent_window must be below message_threshold")
        return value


class DecisionLLMSection(ContractModel):
    """LLM 决策引擎参数（FEAT-004）：api key 只按 CredentialVault 逻辑名引用。"""

    provider: str = "openai"
    model: str = ""
    api_base: str = ""
    credential: str = Field(default="llm_api_key", min_length=1)
    temperature: float = Field(default=0.0, ge=0.0, le=2.0)
    timeout_seconds: float = Field(default=120.0, gt=0)
    verify_ssl: bool = False
    max_context_chars: int = Field(default=6000, ge=500)


class DecisionSection(ContractModel):
    """决策配置段（FEAT-004）：引擎选择、系统默认预算、覆盖上限与 LLM 参数。

    ``engine`` 只接受两档：空值（缺省）表示未装配决策引擎——/query 执行体保留
    就绪回显空壳（FEAT-001 登记的渐进替换形态，既有装配/取消契约不回退）；
    ``llm`` 启用 LLM 决策引擎的真实决策循环。规则/脚本引擎不作为部署模式
    （部署配置无脚本内容字段，配置了也不可能工作），只作为离线测试替身经
    构造参数注入；其它取值在配置校验期显式拒绝。
    """

    engine: str = Field(default="", pattern=r"^(|llm)$")
    default_correction_budget: int = Field(default=DEFAULT_CORRECTION_BUDGET, ge=1)
    max_budget_override: int = Field(default=10, ge=1)
    # DF-04（真实实验发现）：每轮决策步数上限与无进展熔断——下游以"完成但业务
    # 失败"形态反复失败时，没有这两个上限循环会空转（实测单轮 2485 次调用）。
    max_steps_per_turn: int = Field(default=12, ge=1)
    max_repeat_no_progress: int = Field(default=4, ge=1)
    llm: DecisionLLMSection = Field(default_factory=DecisionLLMSection)


class CredentialSpec(ContractModel):
    """单个凭据的注入声明：只记录环境变量名，绝不记录凭据值。"""

    env: str = Field(min_length=1)
    required: bool = True


class OrchestratorDeploymentConfig(ContractModel):
    """Orchestrator 统一部署配置（最小夹具形态）。"""

    agent: AgentSection = Field(default_factory=AgentSection)
    listen: ListenSection = Field(default_factory=ListenSection)
    a2a: A2ASection = Field(default_factory=A2ASection)
    trusted_channel: TrustedChannelSection = Field(default_factory=TrustedChannelSection)
    downstream_agents: DownstreamAgentsSection = Field(default_factory=DownstreamAgentsSection)
    persistence: PersistenceSection
    compaction: CompactionSection = Field(default_factory=CompactionSection)
    decision: DecisionSection = Field(default_factory=DecisionSection)
    workspace_root: str = Field(min_length=1)
    credentials: dict[str, CredentialSpec] = Field(default_factory=dict)

    @property
    def state_dir_name(self) -> str:
        """本 Agent 在持久化状态根目录下的独立子目录名。"""
        return self.agent.id


def load_deployment_config(path: str | Path) -> OrchestratorDeploymentConfig:
    """从 YAML 夹具加载部署配置；失败时抛出公共安全的 ConfigError。"""
    config_path = Path(path)
    if not config_path.is_file():
        raise ConfigError(
            ErrorDetail(
                code="orchestrator.config_missing",
                message="deployment config file is missing",
                field="config_path",
            )
        )
    try:
        raw: Any = yaml.safe_load(config_path.read_text(encoding="utf-8"))
    except yaml.YAMLError as exc:
        raise ConfigError(
            ErrorDetail(
                code="orchestrator.config_invalid",
                message="deployment config is not valid YAML",
                field="config_path",
            )
        ) from exc
    if not isinstance(raw, dict):
        raise ConfigError(
            ErrorDetail(
                code="orchestrator.config_invalid",
                message="deployment config must be a mapping",
                field="config_path",
            )
        )
    try:
        return OrchestratorDeploymentConfig.model_validate(raw)
    except ValueError as exc:
        raise ConfigError(
            ErrorDetail(
                code="orchestrator.config_invalid",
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
                    code="orchestrator.credential_missing",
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
                        code="orchestrator.credential_missing",
                        message="required credential environment variable is not set",
                        field=logical_name,
                    )
                )
            continue
        secrets[logical_name] = value
    return CredentialVault(secrets)
