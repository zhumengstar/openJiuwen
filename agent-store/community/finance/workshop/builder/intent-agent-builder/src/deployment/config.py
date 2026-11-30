"""Runtime 统一部署配置：YAML schema、加载校验、凭据占位与脱敏扫描（T001）。

Schema（L2 固定，首版 additive）：

.. code-block:: yaml

    state_root: runtime/state          # 持久化状态根目录（各 Agent 独立子目录）
    workspace_root: runtime/workspace  # 共享工作区根目录
    credentials:                       # 凭据只声明环境变量名，绝不出现凭据值
      llm_api_key:
        env: BUILDER_LLM_API_KEY
        required: true
    agents:                            # 五个声明槽位（可缺省，缺省在装配期定位失败）
      orchestrator:
        module: builder_orchestrator
        host: 127.0.0.1
        port: 8310
      intent-ingestion: {module: intent_ingestion, host: 127.0.0.1, port: 8311}
      data-factory: {module: data_factory, host: 127.0.0.1, port: 8312}
      intent-agent-developer: {module: developer, host: 127.0.0.1, port: 8313}
      evaluation: {module: evaluation_agent, host: 127.0.0.1, port: 8314}

VER-004：提交的 YAML 只含可公开配置与环境变量占位；``scan_yaml_public_safety``
对 API Key/Token/密码赋值与本机个人路径（用户目录/UNC）做静态扫描。
"""

from __future__ import annotations

import os
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import yaml
from finance_builder_base.contracts import (
    ContractModel,
    ErrorDetail,
    sanitize_public_text,
)
from pydantic import Field, field_validator

from deployment.errors import DeploymentConfigError
from transport_policy import require_loopback_host

# 五个声明槽位（L2 固定）；Orchestrator 的包尚不存在，装配期明确失败。
SLOT_ORCHESTRATOR = "orchestrator"
SLOT_INTENT_INGESTION = "intent-ingestion"
SLOT_DATA_FACTORY = "data-factory"
SLOT_INTENT_AGENT_DEVELOPER = "intent-agent-developer"
SLOT_EVALUATION = "evaluation"
SLOT_NAMES: tuple[str, ...] = (
    SLOT_ORCHESTRATOR,
    SLOT_INTENT_INGESTION,
    SLOT_DATA_FACTORY,
    SLOT_INTENT_AGENT_DEVELOPER,
    SLOT_EVALUATION,
)

_MODULE_PATTERN = r"^[a-zA-Z_][a-zA-Z0-9_]*(\.[a-zA-Z_][a-zA-Z0-9_]*)*$"
_HOST_PATTERN = r"^[a-zA-Z0-9._-]+$"
_ENV_NAME_PATTERN = r"^[a-zA-Z_][a-zA-Z0-9_]*$"


class AgentSlotConfig(ContractModel):
    """单个 Agent 槽位：业务模块名 + 静态监听地址。"""

    module: str = Field(pattern=_MODULE_PATTERN)
    host: str = Field(min_length=1, pattern=_HOST_PATTERN)
    port: int = Field(ge=1, le=65535)

    @field_validator("host")
    @classmethod
    def reject_external_cleartext_listener(cls, value: str) -> str:
        return require_loopback_host(value)


class CredentialEnvSpec(ContractModel):
    """单个凭据的环境变量占位：只记录环境变量名，绝不记录凭据值。"""

    env: str = Field(pattern=_ENV_NAME_PATTERN)
    required: bool = True


class DeploymentConfig(ContractModel):
    """统一部署配置：五个声明槽位 + 持久化/工作区根 + 凭据 env 占位。

    ``agents`` 允许缺省槽位——缺配置是装配期（VER-002）需要逐项定位的
    失败场景之一，加载期只拒绝未知槽位名与非法字段。
    """

    state_root: str = Field(min_length=1)
    workspace_root: str = Field(min_length=1)
    credentials: dict[str, CredentialEnvSpec] = Field(default_factory=dict)
    agents: dict[str, AgentSlotConfig] = Field(default_factory=dict)

    @field_validator("agents")
    @classmethod
    def reject_unknown_slots(cls, value: dict[str, AgentSlotConfig]) -> dict[str, AgentSlotConfig]:
        unknown = sorted(set(value) - set(SLOT_NAMES))
        if unknown:
            raise ValueError(
                "unknown agent slot(s): " + ", ".join(unknown) + "; declared slots: " + ", ".join(SLOT_NAMES)
            )
        return value


def _config_error(code: str, message: str, field: str | None = None) -> DeploymentConfigError:
    return DeploymentConfigError(ErrorDetail(code=code, message=message, field=field))


def load_deployment_config(path: str | Path) -> DeploymentConfig:
    """从 YAML 加载统一部署配置；失败抛出公共安全的 DeploymentConfigError。"""
    config_path = Path(path)
    if not config_path.is_file():
        raise _config_error(
            "deployment.config_missing",
            "deployment config file is missing",
            "config_path",
        )
    try:
        raw: Any = yaml.safe_load(config_path.read_text(encoding="utf-8"))
    except yaml.YAMLError as exc:
        raise _config_error(
            "deployment.config_invalid",
            "deployment config is not valid YAML",
            "config_path",
        ) from exc
    if not isinstance(raw, dict):
        raise _config_error(
            "deployment.config_invalid",
            "deployment config must be a mapping",
            "config_path",
        )
    try:
        return DeploymentConfig.model_validate(raw)
    except ValueError as exc:
        # 只回显 pydantic 的 loc + msg（不含输入值），避免泄露字段内容。
        parts: list[str] = []
        errors = exc.errors() if hasattr(exc, "errors") else []
        for err in errors:
            loc = ".".join(str(part) for part in err.get("loc", ()))
            msg = str(err.get("msg", "invalid"))
            parts.append(f"{loc}: {msg}" if loc else msg)
        summary = "; ".join(parts) if parts else "validation failed"
        raise _config_error(
            "deployment.config_invalid",
            f"deployment config failed validation: {sanitize_public_text(summary)}",
        ) from exc


def resolve_credential_env(
    logical_name: str,
    spec: CredentialEnvSpec,
    *,
    environ: dict[str, str] | None = None,
) -> str | None:
    """按占位声明从环境变量解析凭据。

    必填凭据缺失时抛出 DeploymentConfigError——消息只含逻辑名与环境变量名，
    绝不包含凭据值；可选凭据缺失返回 None。
    """
    env = os.environ if environ is None else environ
    value = env.get(spec.env)
    if value is None or value == "":
        if spec.required:
            raise _config_error(
                "deployment.credential_missing",
                "required credential environment variable is not set",
                logical_name,
            )
        return None
    return value


# ------------------------------------------------------------------ 脱敏扫描


# 同行内 "敏感键: 值" 赋值（值至少一个非空白字符；环境变量名占位不匹配，
# 因为 env 占位的键是 env/logical-name，且值是变量名而非凭据材料——但
# 形如 ``api_key: sk-...`` 的直写必须被拦下）。
def _contains_credential_assignment(line: str) -> bool:
    return (
        re.search(
            r"(?i)(api[_-]?key|access[_-]?token|secret|password|authorization|token)"
            r"[ \t]*[:=][ \t]*[^\s#'\"|>{]",
            line,
        )
        is not None
    )


# 本机个人路径：Windows 用户目录、POSIX 用户目录、UNC 路径。
_WINDOWS_USER_PATH = re.compile(r"(?i)\b[a-z]:[\\/]+users[\\/]+[^\\/\s:'\"]+")
_POSIX_USER_PATH = re.compile(r"(?i)(?<![\w./])/(?:home|users)/[^/\s:'\"]+")
_UNC_PATH = re.compile(r"(?<!\\)\\\\[^\\\s]+\\[^\\\s]+")


@dataclass(frozen=True, slots=True)
class ScanFinding:
    """一条脱敏扫描发现；消息只含行号与类别，绝不回显命中文本。"""

    line: int
    kind: str
    message: str


def scan_yaml_public_safety(text: str) -> list[ScanFinding]:
    """静态扫描部署 YAML 文本：凭据赋值与本机个人路径一律不得出现。"""
    findings: list[ScanFinding] = []
    for line_number, line in enumerate(text.splitlines(), start=1):
        if _contains_credential_assignment(line):
            findings.append(
                ScanFinding(
                    line=line_number,
                    kind="credential",
                    message=(
                        f"line {line_number}: credential-like assignment is not "
                        "allowed in deployment YAML; use a credentials.env placeholder"
                    ),
                )
            )
        contains_windows_user_path = _WINDOWS_USER_PATH.search(line) is not None
        contains_posix_user_path = _POSIX_USER_PATH.search(line) is not None
        contains_unc_path = _UNC_PATH.search(line) is not None
        if any((contains_windows_user_path, contains_posix_user_path, contains_unc_path)):
            findings.append(
                ScanFinding(
                    line=line_number,
                    kind="personal_path",
                    message=(
                        f"line {line_number}: personal machine path is not allowed "
                        "in deployment YAML; use a deployment-relative path"
                    ),
                )
            )
    return findings


def assert_yaml_public_safe(text: str) -> None:
    """扫描不通过时抛出 DeploymentConfigError（不含命中文本本身）。"""
    findings = scan_yaml_public_safety(text)
    if findings:
        lines = ", ".join(str(f.line) for f in findings)
        raise _config_error(
            "deployment.yaml_not_public_safe",
            f"deployment YAML failed public-safety scan at line {lines}: {findings[0].kind} is not allowed",
        )
