"""Runtime 统一部署配置装配：一份 YAML 启动并检查五个常驻 Builder Agent。

组成：

- ``config``：统一部署配置 schema、加载校验、凭据 env 占位与脱敏扫描（VER-004）；
- ``slots``：四个现存 Agent 的装配注册（薄适配）与启动计划；
- ``assembly``：配置驱动的五槽位装配、逐槽位启动检查与失败定位（VER-001/002）；
- ``probe``：健康聚合与 AgentApp/A2A 最小契约探测（VER-003）；
- ``errors``：失败分类与公共安全错误类型（含 ``SlotNotImplemented``）。

Orchestrator 槽位：实现包尚不存在，配置了即明确的 ``SlotNotImplemented``，
绝不创建占位实现、绝不虚假 Ready。
"""

from deployment.assembly import (
    STATUS_FAILED,
    STATUS_NOT_IMPLEMENTED,
    STATUS_PLANNED,
    STATUS_READY,
    AssemblyReport,
    SlotReport,
    SlotRuntime,
    plan_deployment,
    start_slots,
)
from deployment.config import (
    SLOT_NAMES,
    AgentSlotConfig,
    CredentialEnvSpec,
    DeploymentConfig,
    assert_yaml_public_safe,
    load_deployment_config,
    resolve_credential_env,
    scan_yaml_public_safety,
)
from deployment.errors import (
    DeploymentConfigError,
    FailureReason,
    SlotError,
    SlotNotImplemented,
)
from deployment.probe import (
    ProbeResult,
    collect_health,
    run_contract_probes,
)
from deployment.slots import ADAPTERS, LaunchPlan, SlotAdapter

__all__ = [
    "ADAPTERS",
    "STATUS_FAILED",
    "STATUS_NOT_IMPLEMENTED",
    "STATUS_PLANNED",
    "STATUS_READY",
    "SLOT_NAMES",
    "AgentSlotConfig",
    "AssemblyReport",
    "CredentialEnvSpec",
    "DeploymentConfig",
    "DeploymentConfigError",
    "FailureReason",
    "LaunchPlan",
    "ProbeResult",
    "SlotAdapter",
    "SlotError",
    "SlotNotImplemented",
    "SlotReport",
    "SlotRuntime",
    "assert_yaml_public_safe",
    "collect_health",
    "load_deployment_config",
    "plan_deployment",
    "resolve_credential_env",
    "run_contract_probes",
    "scan_yaml_public_safety",
    "start_slots",
]
