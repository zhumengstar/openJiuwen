"""Builder 待测 Agent 运行控制（Runtime FEAT-003）。

范围受限的适配层：接受 Orchestrator 的受信请求，对当前任务授权范围内的
待测产物做路径授权校验与产物身份固定，为一个 Evaluation Run 拉起一个独立
实例（健康检查通过后转交稳定网络入口），并在 Run 结束/取消/失败时停止实例
并完成同一进程范围内的最小清理。

- ``request``：受信请求模型、路径授权硬门禁、产物身份固定与漂移标记；
- ``lifecycle``：实例启动（环境变量白名单、临时端口/端口段）、健康检查探活、
  运行句柄与入口返回；
- ``cleanup``：进程组终止为先、超时强杀兜底的停止与最小清理，重复停止幂等，
  绝不按 PID 猜测终止其它进程。
"""

from deployment.runner.cleanup import (
    StopReason,
    StopResult,
)
from deployment.runner.lifecycle import (
    RunController,
    RunEntry,
    RunHandle,
)
from deployment.runner.request import (
    PHASE_AUTHORIZATION,
    PHASE_CLEANUP,
    PHASE_HEALTH,
    PHASE_IDENTITY,
    PHASE_PORT,
    PHASE_STARTUP,
    SOURCE_DEVELOPER,
    SOURCE_USER_MODIFIED,
    ArtifactIdentity,
    ResolvedArtifact,
    RunConfig,
    RunnerError,
    RunRequest,
    authorize_artifact,
    compute_artifact_identity,
    hash_artifact_directory,
)

__all__ = [
    "PHASE_AUTHORIZATION",
    "PHASE_CLEANUP",
    "PHASE_HEALTH",
    "PHASE_IDENTITY",
    "PHASE_PORT",
    "PHASE_STARTUP",
    "SOURCE_DEVELOPER",
    "SOURCE_USER_MODIFIED",
    "ArtifactIdentity",
    "ResolvedArtifact",
    "RunConfig",
    "RunController",
    "RunEntry",
    "RunHandle",
    "RunnerError",
    "RunRequest",
    "StopReason",
    "StopResult",
    "authorize_artifact",
    "compute_artifact_identity",
    "hash_artifact_directory",
]
