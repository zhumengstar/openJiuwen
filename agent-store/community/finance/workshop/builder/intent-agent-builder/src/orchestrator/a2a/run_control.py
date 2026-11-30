"""运行控制拉起转交（FEAT-003 / T003，VER-003/005 后段）。

语义（L1 §3.4 + Runtime FEAT-003 + 行为确认①）：Orchestrator 在受信边界内
**进程内宿主** Runtime 的 ``RunController`` 库（不改动 Runtime 包，不引入
常驻服务端点）：

- 受信请求（``RunRequest``：Builder Session + ``evaluation_run_id`` + 授权
  ``agents/`` 相对产物路径 + 运行配置）→ ``authorize_artifact`` 硬门禁 →
  Manifest/hash 产物身份固定（不一致标注 ``user-modified`` 照常拉起，身份
  不是门禁）→ 健康检查通过取得稳定入口与运行句柄后才转交 Evaluation；
- 一个 Evaluation Run 一个独立实例；Run 结束/取消/失败停止实例并最小清理；
- 越界（authorization）/启动失败（startup/port）/健康检查超时（health）
  明确区分——``RunControlLaunchError.phase`` 原样保留 Runtime 的失败阶段；
- Runtime 库的启动/停止为阻塞调用，本桥以 ``asyncio.to_thread`` 包裹，不阻塞
  Orchestrator 事件循环；句柄与错误均为公共安全（Runtime 侧已保证）。
"""

from __future__ import annotations

import asyncio
import os
from pathlib import Path
from typing import Any

from finance_builder_base.contracts import ContractModel, ErrorDetail
from pydantic import Field

from deployment.context.adapter import TRUSTED_SOURCE_ORCHESTRATOR
from deployment.runner import (
    RunConfig,
    RunController,
    RunHandle,
    RunnerError,
    RunRequest,
    StopReason,
)

_CANDIDATE_ENTRY_MODULE = "deployment.candidate_service"
_CANDIDATE_ENV_NAMES = (
    "QUERY_REWRITE_API_BASE",
    "QUERY_REWRITE_API_KEY",
    "QUERY_REWRITE_MODEL",
    "RERANKER_API_KEY",
    "KNOWLEDGE_TOKEN",
    "SSL_CERT_FILE",
)
_BUILDER_SRC_ROOT = str(Path(__file__).resolve().parents[2])
_BASE_SRC_ROOT = str(Path(__file__).resolve().parents[4] / "base" / "src")


class RunControlLaunchError(RuntimeError):
    """拉起失败：明确区分授权越界/启动失败/健康超时（``phase`` 保留 Runtime 阶段）。"""

    def __init__(self, phase: str, detail: ErrorDetail) -> None:
        super().__init__(f"{phase}: {detail.message}")
        self.phase = phase
        self.detail = detail

    def to_dict(self) -> dict[str, Any]:
        return {
            "phase": self.phase,
            "code": self.detail.code,
            "message": self.detail.message,
            "field": self.detail.field,
        }


class LaunchOutcome(ContractModel):
    """健康检查通过后的转交结果：稳定入口 + 运行句柄 + 产物身份（公共安全）。"""

    handle_id: str = Field(min_length=1)
    evaluation_run_id: str = Field(min_length=1)
    session_id: str = Field(min_length=1)
    a2a_rpc_url: str = Field(min_length=1)
    app_base_url: str = Field(min_length=1)
    agent_card_url: str = Field(min_length=1)
    artifact_locator: str = Field(min_length=1)
    artifact_sha256: str = Field(min_length=1)
    artifact_source: str = Field(pattern=r"^(developer|user-modified)$")


def _outcome_from_handle(handle: RunHandle) -> LaunchOutcome:
    return LaunchOutcome(
        handle_id=handle.handle_id,
        evaluation_run_id=handle.evaluation_run_id,
        session_id=handle.session_id,
        a2a_rpc_url=handle.entry.a2a_rpc_url,
        app_base_url=handle.entry.app_base_url,
        agent_card_url=handle.entry.agent_card_url,
        artifact_locator=handle.artifact.artifact.locator,
        artifact_sha256=handle.artifact.sha256,
        artifact_source=handle.artifact.source,
    )


class RunControlBridge:
    """进程内宿主 RunController 的受信桥：拉起转交与停止清理。

    工作区按调用逐次提供（受信调用方持有的会话工作区，原样使用）；每个
    工作区一个 ``RunController`` 实例（句柄登记与 ``evaluation_run_id``
    占用判定随控制器生命周期）。
    """

    def __init__(
        self,
        *,
        state_root: str | Path,
        environ: dict[str, str] | None = None,
        python: str | None = None,
    ) -> None:
        self._state_root = Path(state_root)
        self._environ = environ
        self._python = python
        self._controllers: dict[str, RunController] = {}

    def _controller_for(self, workspace_root: str | Path) -> RunController:
        key = str(Path(workspace_root))
        controller = self._controllers.get(key)
        if controller is None:
            controller = RunController(
                workspace_root=workspace_root,
                state_root=self._state_root,
                environ=self._environ,
                python=self._python,
            )
            self._controllers[key] = controller
        return controller

    def _default_candidate_config(self) -> RunConfig:
        """Build the minimum trusted config for a generated Intent Agent."""
        host_environ = os.environ if self._environ is None else self._environ
        env_whitelist = {name: host_environ[name] for name in _CANDIDATE_ENV_NAMES if host_environ.get(name)}
        return RunConfig(
            entry_module=_CANDIDATE_ENTRY_MODULE,
            pythonpath=(_BUILDER_SRC_ROOT, _BASE_SRC_ROOT),
            env_whitelist=env_whitelist,
        )

    # -------------------------------------------------------------- 拉起

    async def launch_for_evaluation(
        self,
        *,
        workspace_root: str | Path,
        session_id: str,
        evaluation_run_id: str,
        artifact_path: str,
        run_config: RunConfig | None = None,
    ) -> LaunchOutcome:
        """受信拉起：授权 → 身份固定 → 启动 → 健康入口，全部通过才返回转交结果。

        产物身份漂移（用户修改版）不拒绝拉起，``artifact_source`` 如实标注；
        授权越界/启动失败/健康超时以 ``RunControlLaunchError.phase``
        （authorization/startup/port/health）明确区分，绝不转交不可用入口。
        """
        try:
            request = RunRequest(
                source=TRUSTED_SOURCE_ORCHESTRATOR,
                session_id=session_id,
                evaluation_run_id=evaluation_run_id,
                artifact_path=artifact_path,
                config=run_config or self._default_candidate_config(),
            )
        except ValueError as exc:
            # 请求模型校验失败（非受信来源/越界相对路径等）属授权阶段拒绝。
            raise RunControlLaunchError(
                "authorization",
                ErrorDetail(
                    code="orchestrator.run_request_invalid",
                    message="run request failed trusted validation",
                    field="artifact_path",
                ),
            ) from exc
        controller = self._controller_for(workspace_root)
        try:
            handle = await asyncio.to_thread(controller.start, request)
        except RunnerError as exc:
            raise RunControlLaunchError(exc.phase, exc.detail) from exc
        return _outcome_from_handle(handle)

    # -------------------------------------------------------------- 停止

    async def stop_run(
        self,
        handle_id: str,
        *,
        reason: StopReason = StopReason.COMPLETED,
    ) -> bool:
        """停止并最小清理一个运行句柄；未知句柄返回 False（不猜杀其它进程）。"""
        for controller in self._controllers.values():
            if any(h.handle_id == handle_id for h in controller.active_handles) or any(
                record.get("handle_id") == handle_id for record in controller.records
            ):
                try:
                    await asyncio.to_thread(controller.stop, handle_id, reason=reason)
                    return True
                except RunnerError:
                    return False
        return False

    async def stop_runs_for_session(self, session_id: str, *, reason: StopReason) -> int:
        """取消级联：停止本 Builder Session 全部活跃 Run 实例并最小清理。"""
        stopped = 0
        for controller in self._controllers.values():
            for handle in controller.active_handles:
                if handle.session_id != session_id:
                    continue
                try:
                    await asyncio.to_thread(controller.stop, handle.handle_id, reason=reason)
                    stopped += 1
                except RunnerError:
                    # 停止失败不阻塞级联的其余实例；实例状态可经 records 核验。
                    continue
        return stopped
