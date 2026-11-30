"""Evaluation Agent 装配接入包（FEAT-001）。

AgentApp 与 A2A 服务端共享同一可装配业务实例；/health 就绪语义覆盖进程与
持久化依赖；凭据仅从环境变量/部署配置注入；持久化 Checkpointer 接线、重启
恢复、A2A 原生取消传播与 Session 清理通知处理。评测业务逻辑属 FEAT-002。
"""

from evaluation_agent.agent import EvaluationAgent
from evaluation_agent.assembly import (
    EvaluationAssembly,
    assemble,
    create_a2a_server,
    create_agent_app,
)
from evaluation_agent.config import (
    CredentialVault,
    EvaluationDeploymentConfig,
    load_deployment_config,
)

__all__ = [
    "CredentialVault",
    "EvaluationAgent",
    "EvaluationAssembly",
    "EvaluationDeploymentConfig",
    "assemble",
    "create_a2a_server",
    "create_agent_app",
    "load_deployment_config",
]
