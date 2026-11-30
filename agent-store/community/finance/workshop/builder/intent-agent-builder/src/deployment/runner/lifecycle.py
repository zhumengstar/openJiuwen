"""实例启动、健康检查探活、运行句柄与入口返回、环境白名单注入（T002，VER-002/005）。

语义（Runtime L1 §3.4 + FEAT-003 规格）：

- 一 Run 一实例：``start`` 先过 T001 的路径授权硬门禁与产物身份固定，
  再分配端口、以服务化模板启动独立子进程；``evaluation_run_id`` 已被
  （活跃或已停止的）Run 使用时拒绝重复占用，新 Run 必须用新 id；
- 端口优先临时端口（bind 0 探空），或配置端口段内首个可用对；实例按
  服务化模板约定占用相邻端口对（AgentApp / A2A），并避开受信请求声明的
  静态服务端口；bind 预检的理论 TOCTOU 竞态由启动失败路径兜底（与
  FEAT-001 同一约定）；
- 环境白名单：实例环境 = 最小 OS 引导变量 + 受信声明的 PYTHONPATH +
  ``env_whitelist``，**不继承宿主环境**，凭据只能经白名单注入；
- 健康检查经 ``/.well-known/agent-card.json`` 探活并核验调用入口
  （JSON-RPC 协议级应答）与 AgentApp 聚合健康；全部可用后才返回绑定
  ``evaluation_run_id`` 的运行句柄与稳定网络入口；进程早退或探活超时
  视为启动失败，先清理（T003 路径）再报错，绝不转交可用入口；
- 句柄与错误均为公共安全：不含凭据值与宿主绝对路径（stderr 摘要经
  ``sanitize_public_text`` 与用户目录遮蔽后才进入错误消息，同 FEAT-001）。
"""

from __future__ import annotations

import os
import re
import socket
import subprocess
import sys
import time
import uuid
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

import yaml
from finance_builder_base.contracts import ContractModel, ErrorDetail, sanitize_public_text
from finance_builder_base.runtime import spawn_process
from pydantic import Field

from deployment.assembly import _STDERR_TAIL_LIMIT, _USER_DIR_FRAGMENT
from deployment.probe import (
    probe_a2a_agent_card,
    probe_a2a_jsonrpc,
    probe_agent_app_health,
)
from deployment.runner.cleanup import (
    RunRuntimeRecord,
    StopReason,
    StopResult,
    stop_run,
)
from deployment.runner.request import (
    PHASE_AUTHORIZATION,
    PHASE_CLEANUP,
    PHASE_HEALTH,
    PHASE_PORT,
    PHASE_STARTUP,
    ArtifactIdentity,
    ResolvedArtifact,
    RunConfig,
    RunnerError,
    RunRequest,
    authorize_artifact,
    compute_artifact_identity,
)
from transport_policy import loopback_service_url

#: 子进程最小 OS 引导变量（不是凭据；凭据只能经 env_whitelist 注入）。
_BASE_ENV_NT = (
    "SystemRoot",
    "PATH",
    "PATHEXT",
    "COMSPEC",
    "TEMP",
    "TMP",
    "USERPROFILE",
    "APPDATA",
    "LOCALAPPDATA",
    "PROGRAMDATA",
)
_BASE_ENV_POSIX = ("PATH", "HOME", "LANG", "LC_ALL", "TMPDIR")

#: 派生服务化配置中的候选 Agent 标识允许字符。
_AGENT_ID_SAFE = re.compile(r"[^a-z0-9-]+")


def _reject(phase: str, code: str, message: str, field_name: str | None = None) -> RunnerError:
    try:
        detail = ErrorDetail(code=code, message=message, field=field_name)
    except ValueError:
        detail = ErrorDetail(code=code, message="run control failed (details redacted)", field=field_name)
    return RunnerError(phase, detail)


class RunEntry(ContractModel):
    """实例的稳定网络入口（仅交给 Orchestrator，不进入公共消息）。"""

    app_base_url: str = Field(min_length=1)
    agent_card_url: str = Field(min_length=1)
    a2a_rpc_url: str = Field(min_length=1)


class RunHandle(ContractModel):
    """绑定 ``evaluation_run_id`` 的运行句柄（公共安全：无凭据、无宿主绝对路径）。"""

    handle_id: str = Field(min_length=1)
    evaluation_run_id: str = Field(min_length=1)
    session_id: str = Field(min_length=1)
    artifact: ArtifactIdentity
    entry: RunEntry
    pid: int = Field(ge=1)
    started_at: str = Field(min_length=1)


def _bind_free(host: str, port: int) -> bool:
    """以绑定判定端口空闲（本机对关闭端口的 connect 判定不可靠）。"""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        try:
            sock.bind((host, port))
        except OSError:
            return False
    return True


_PORT_BIND_RETRY_ATTEMPTS = 3
_PORT_BIND_FAILURE_MARKERS = (
    "address already in use",
    "error while attempting to bind",
    "permissionerror",
    "server_bind",
)


def _is_transient_port_bind_failure(phase: str, detail: str) -> bool:
    """Identify a child startup bind race without retrying unrelated failures."""
    if phase != PHASE_STARTUP:
        return False
    rendered = detail.casefold()
    return "bind" in rendered and any(marker in rendered for marker in _PORT_BIND_FAILURE_MARKERS)


def _allocate_port_pair(config: RunConfig) -> tuple[int, int]:
    """分配相邻端口对：临时端口（bind 0 探空）优先，或配置端口段内首个可用对。

    避开受信请求声明的静态服务端口；端口段耗尽/临时端口反复不可用时报
    ``PHASE_PORT`` 失败（此阶段尚未创建任何进程）。
    """
    avoid = set(config.static_ports)

    def usable(port: int) -> bool:
        return (
            port + 1 <= 65535
            and port not in avoid
            and (port + 1) not in avoid
            and _bind_free(config.host, port)
            and _bind_free(config.host, port + 1)
        )

    if config.port_range_start is not None:
        end = config.port_range_end or config.port_range_start
        for port in range(config.port_range_start, end + 1):
            if usable(port):
                return port, port + 1
        raise _reject(
            PHASE_PORT,
            "runner.port_unavailable",
            "no free port pair in the configured port range",
            "config.port_range_start",
        )
    for _ in range(50):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            sock.bind((config.host, 0))
            candidate = int(sock.getsockname()[1])
        if usable(candidate):
            return candidate, candidate + 1
    raise _reject(
        PHASE_PORT,
        "runner.port_unavailable",
        "no free ephemeral port pair available for the instance",
    )


def _instance_environ(config: RunConfig, *, host_environ: dict[str, str]) -> dict[str, str]:
    """实例环境：最小 OS 引导变量 + 受信 PYTHONPATH + env_whitelist（不继承宿主凭据）。"""
    base_names = _BASE_ENV_NT if os.name == "nt" else _BASE_ENV_POSIX
    if os.name == "nt":
        # Windows 环境键名大小写不固定（如 SYSTEMROOT / SystemRoot / Path），
        # 而 dict(os.environ) 是普通 dict（大小写敏感）——按大写归一后匹配。
        upper = {key.upper(): value for key, value in host_environ.items()}
        env = {name: upper[name.upper()] for name in base_names if name.upper() in upper}
    else:
        env = {name: host_environ[name] for name in base_names if host_environ.get(name)}
    env["PYTHONUTF8"] = "1"
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    if config.pythonpath:
        env["PYTHONPATH"] = os.pathsep.join(config.pythonpath)
    # 凭据与运行必需项只能经白名单注入；白名单之外一律不可见。
    env.update(config.env_whitelist)
    return env


def _derived_service_config(
    request: RunRequest,
    resolved: ResolvedArtifact,
    ports: tuple[int, int],
    run_dir: Path,
) -> dict[str, Any]:
    """派生服务化模板配置（0.1.1 模板约定：AgentApp + A2A 并列，同 Evaluation 夹具形状）。

    只含可公开字段与环境变量名占位，绝不含凭据值；真实 Developer 模板的
    字段差异见 Feature Record 剩余风险。
    """
    config = request.config
    candidate = _AGENT_ID_SAFE.sub("-", resolved.host_path.name.lower()).strip("-") or "candidate"
    agent_id = f"candidate-{candidate}"
    payload = {
        "agent": {"id": agent_id, "name": agent_id, "version": "0.1.1"},
        "listen": {"host": config.host, "port": ports[0]},
        "a2a": {"interface_url": loopback_service_url(config.host, ports[1], "/a2a/jsonrpc/")},
        "persistence": {
            "state_root": str(run_dir / "state"),
            "checkpointer_type": "persistence",
            "db_type": "sqlite",
        },
        "workspace_root": str(run_dir / "workspace"),
        "credentials": {
            name: {"env": env_name, "required": True} for name, env_name in config.credential_specs.items()
        },
    }
    if config.entry_module == "deployment.candidate_service":
        # Produced only after authorize_artifact() resolves the trusted
        # workspace-relative agents/<id> reference. The absolute path remains
        # private to this per-run config and never enters public handles/messages.
        payload["artifact_root"] = str(resolved.host_path)
    return payload


def _sanitized_log_tail(log_path: Path | None) -> str:
    """读取进程日志尾部并脱敏（FEAT-001 同一模式：脱敏 + 用户目录遮蔽 + 截断）。"""
    if log_path is None or not log_path.is_file():
        return ""
    raw_tail = log_path.read_text(encoding="utf-8", errors="replace")[-_STDERR_TAIL_LIMIT * 4:]
    tail_lines = raw_tail.splitlines()
    if len(tail_lines) > 1:
        tail_lines = tail_lines[1:]
    tail = sanitize_public_text(" ".join(tail_lines).strip())
    tail = _USER_DIR_FRAGMENT.sub("<redacted-path>", tail)
    return tail[-_STDERR_TAIL_LIMIT:]


class RunController:
    """单次评测运行实例的运行控制：授权 → 身份 → 启动 → 探活 → 句柄；停止 → 清理。

    句柄与端口登记只在授权校验通过后才发生；授权阶段失败时不分配活动端口、
    运行句柄或子进程（可由 ``active_handles``/``allocated_ports``/``records``
    外部核验）。
    """

    def __init__(
        self,
        *,
        workspace_root: str | Path,
        state_root: str | Path,
        environ: dict[str, str] | None = None,
        python: str | None = None,
    ) -> None:
        self._workspace_root = Path(workspace_root)
        self._state_root = Path(state_root)
        self._environ = os.environ if environ is None else environ
        self._python = python or sys.executable
        self._records: dict[str, RunRuntimeRecord] = {}
        self._handles: dict[str, RunHandle] = {}
        self._run_ids: dict[str, str] = {}  # evaluation_run_id -> handle_id（含已停止）

    @property
    def workspace_root(self):
        return self._workspace_root

    # ---------------------------------------------------------- 只读核验面

    @property
    def active_handles(self) -> tuple[RunHandle, ...]:
        """当前活跃（已返回且未停止）的运行句柄。"""
        return tuple(
            self._handles[handle_id]
            for handle_id, record in self._records.items()
            if handle_id in self._handles and record.stop_result is None
        )

    @property
    def allocated_ports(self) -> tuple[int, ...]:
        """当前仍被活跃实例占用的端口登记。"""
        ports: list[int] = []
        for record in self._records.values():
            if record.stop_result is None and record.process is not None:
                ports.extend(record.ports)
        return tuple(ports)

    @property
    def records(self) -> tuple[dict[str, Any], ...]:
        """全部启动登记的公共安全快照（核验清理与不误杀用）。"""
        return tuple(
            {
                "handle_id": record.handle_id,
                "evaluation_run_id": record.evaluation_run_id,
                "pid": record.process.pid if record.process is not None else None,
                "process_alive": (record.process is not None and record.process.poll() is None),
                "stopped": record.stop_result is not None,
            }
            for record in self._records.values()
        )

    # -------------------------------------------------------------- 启动

    def start(self, request: RunRequest) -> RunHandle:
        """为一个 Evaluation Run 启动独立实例；健康检查通过后才返回句柄与入口。

        失败语义：授权失败（先于一切分配）、端口分配失败、进程启动失败、
        健康检查超时——后两者先走 T003 停止与清理再报错，绝不转交可用入口。
        """
        if not isinstance(request, RunRequest):
            raise _reject(
                PHASE_AUTHORIZATION,
                "runner.untrusted_request",
                "instance management requires a structured trusted run request; "
                "plain natural-language messages cannot trigger it",
            )
        if request.evaluation_run_id in self._run_ids:
            raise _reject(
                PHASE_AUTHORIZATION,
                "runner.run_already_active",
                "evaluation_run_id is already used by a run instance (active or "
                "stopped); a new Evaluation Run must use a new evaluation_run_id",
                "evaluation_run_id",
            )

        # 1) 路径授权硬门禁 + 产物身份固定（此阶段失败 → 零分配）。
        resolved = authorize_artifact(request, self._workspace_root)
        identity = compute_artifact_identity(resolved)

        # 2) 分配端口并启动。端口探测与子进程 bind 之间无法原子化；只对已经
        # 识别出的 bind 竞争有限重试，其余启动或健康失败都如实返回。
        for startup_attempt in range(_PORT_BIND_RETRY_ATTEMPTS):
            ports = _allocate_port_pair(request.config)
            record = RunRuntimeRecord(
                handle_id=uuid.uuid4().hex,
                evaluation_run_id=request.evaluation_run_id,
                ports=ports,
                host=request.config.host,
            )
            self._records[record.handle_id] = record
            try:
                self._spawn(request, resolved, record)
            except RunnerError:
                stop_run(record, StopReason.STARTUP_FAILED)
                raise

            phase, failure = self._await_ready(record, request.config)
            if failure is None:
                break
            stop_run(
                record,
                StopReason.STARTUP_FAILED if phase == PHASE_STARTUP else StopReason.HEALTH_TIMEOUT,
            )
            retry_available = startup_attempt + 1 < _PORT_BIND_RETRY_ATTEMPTS
            if retry_available and _is_transient_port_bind_failure(phase, failure):
                continue
            code = "runner.startup_failed" if phase == PHASE_STARTUP else "runner.health_timeout"
            raise _reject(phase, code, failure)
        else:  # pragma: no cover - loop returns or raises on every branch
            raise RuntimeError("port bind retry loop exited unexpectedly")

        handle = RunHandle(
            handle_id=record.handle_id,
            evaluation_run_id=request.evaluation_run_id,
            session_id=request.session_id,
            artifact=identity,
            entry=RunEntry(
                app_base_url=loopback_service_url(request.config.host, ports[0]),
                agent_card_url=loopback_service_url(request.config.host, ports[1], "/.well-known/agent-card.json"),
                a2a_rpc_url=loopback_service_url(request.config.host, ports[1], "/a2a/jsonrpc/"),
            ),
            pid=int(record.process.pid),  # type: ignore[union-attr]
            started_at=datetime.now(UTC).isoformat(),
        )
        self._handles[handle.handle_id] = handle
        self._run_ids[request.evaluation_run_id] = handle.handle_id
        return handle

    def _spawn(
        self,
        request: RunRequest,
        resolved: ResolvedArtifact,
        record: RunRuntimeRecord,
    ) -> None:
        """写派生配置并以白名单环境启动子进程；登记进程组句柄。"""
        config = request.config
        run_dir = self._state_root / "runner" / request.evaluation_run_id
        log_dir = run_dir / "logs"
        try:
            log_dir.mkdir(parents=True, exist_ok=True)
            derived = _derived_service_config(request, resolved, record.ports, run_dir)
            derived_path = run_dir / "service.derived.yaml"
            derived_path.write_text(yaml.safe_dump(derived, allow_unicode=True), encoding="utf-8")
        except OSError as exc:
            raise _reject(
                PHASE_STARTUP,
                "runner.state_dir_unusable",
                sanitize_public_text(f"run state directory is not usable: {type(exc).__name__}"),
            ) from exc

        argv = [self._python, "-m", config.entry_module, "--config", str(derived_path)]
        env = _instance_environ(config, host_environ=self._environ)
        popen_kwargs: dict[str, Any] = {}
        if os.name == "nt":
            popen_kwargs["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
        else:
            popen_kwargs["start_new_session"] = True
        log_path = log_dir / "process.log"
        try:
            with log_path.open("wb") as log_file:
                process = spawn_process(
                    argv,
                    env=env,
                    stdout=log_file,
                    stderr=subprocess.STDOUT,
                    cwd=str(run_dir),
                    **popen_kwargs,
                )
        except OSError as exc:
            raise _reject(
                PHASE_STARTUP,
                "runner.spawn_failed",
                sanitize_public_text(f"failed to spawn the instance process: {type(exc).__name__}"),
            ) from exc
        record.process = process
        record.log_path = log_path

    @staticmethod
    def _await_ready(record: RunRuntimeRecord, config: RunConfig) -> tuple[str, str | None]:
        """探活等待：AgentCard + 调用入口 + AgentApp 聚合健康全部可用才算就绪。"""
        process = record.process
        if process is None:
            raise RuntimeError("readiness probe requires a started instance process")
        app_base = loopback_service_url(config.host, record.ports[0])
        a2a_base = loopback_service_url(config.host, record.ports[1])
        deadline = time.monotonic() + config.health_timeout_seconds
        while time.monotonic() < deadline:
            if process.poll() is not None:
                detail = f"instance process exited early with code {process.returncode}"
                tail = _sanitized_log_tail(record.log_path)
                if tail:
                    detail = f"{detail}: {tail}"
                return PHASE_STARTUP, detail[:_STDERR_TAIL_LIMIT]
            card = probe_a2a_agent_card(a2a_base, timeout=1.5)
            if card.ok:
                rpc = probe_a2a_jsonrpc(a2a_base, timeout=1.5)
                health = probe_agent_app_health(app_base, timeout=1.5)
                if rpc.ok and health.ok:
                    return PHASE_HEALTH, None
            time.sleep(0.2)
        return PHASE_HEALTH, "readiness probe timed out"

    # -------------------------------------------------------------- 停止

    def stop(
        self,
        handle_id: str,
        *,
        reason: StopReason = StopReason.COMPLETED,
        timeout: float = 8.0,
        port_release_timeout: float = 5.0,
    ) -> StopResult:
        """停止并清理一个运行句柄；对同一句柄重复停止幂等。

        只作用于启动时登记的进程组句柄；``stopped=True`` 只在进程句柄退出
        且登记端口经 bind 探测确认关闭后返回（端口释放确认有界超时由
        ``port_release_timeout`` 控制）。未知句柄报 ``PHASE_CLEANUP`` 错误，
        绝不按 PID 猜测终止其它进程。
        """
        record = self._records.get(handle_id)
        if record is None:
            raise _reject(
                PHASE_CLEANUP,
                "runner.unknown_handle",
                "run handle is not registered by this controller",
                "handle_id",
            )
        return stop_run(record, reason, timeout=timeout, port_release_timeout=port_release_timeout)
