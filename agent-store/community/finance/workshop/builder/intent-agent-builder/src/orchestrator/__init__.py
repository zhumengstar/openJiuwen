"""Orchestrator 装配接入包（FEAT-001）。

AgentApp 与 A2A 服务端共享同一可装配业务实例；对外入口为 AgentApp ``/query``
（SSE，面向 WebUI 后端），A2A 服务端仅供契约一致性验证；/health 就绪语义覆盖
进程与持久化依赖；凭据仅从环境变量/部署配置注入；持久化 Checkpointer 接线、
重启恢复、断连取消传播与 Session 清理通知处理。编排业务逻辑属 FEAT-002~004。
"""

from orchestrator.agent import OrchestratorAgent
from orchestrator.assembly import (
    OrchestratorAssembly,
    assemble,
    create_a2a_server,
    create_agent_app,
)
from orchestrator.config import (
    CredentialVault,
    OrchestratorDeploymentConfig,
    load_deployment_config,
)

__all__ = [
    "CredentialVault",
    "OrchestratorAgent",
    "OrchestratorAssembly",
    "OrchestratorDeploymentConfig",
    "assemble",
    "create_a2a_server",
    "create_agent_app",
    "load_deployment_config",
]
