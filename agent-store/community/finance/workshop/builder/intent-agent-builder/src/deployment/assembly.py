"""配置驱动的五槽位装配与逐槽位启动检查（T002）。

语义（Runtime L1 + VER-001/002）：

- 任一失败指向具体 Agent 与具体原因（缺配置 / 端口冲突 / 依赖不可用 /
  目录不可用 / 未实现 / 启动失败），逐项独立呈现，绝不汇总成虚假整体成功；
- Orchestrator 槽位配置了但实现缺失 → 明确的 ``SlotNotImplemented``，
  其余槽位照常装配；
- 启动检查先在配置期做静态检测（端口冲突、依赖、持久化目录），
  ``start_slots`` 再做真实进程启动与就绪等待。
"""

from __future__ import annotations

import os
import re
import socket
import subprocess
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path

from finance_builder_base.contracts import ErrorDetail, sanitize_public_text
from finance_builder_base.runtime import spawn_process

from deployment.config import SLOT_NAMES, AgentSlotConfig, DeploymentConfig
from deployment.errors import FailureReason, SlotError, SlotNotImplemented
from deployment.slots import (
    ADAPTERS,
    LaunchPlan,
    SlotAdapter,
    materialize_argv,
    subprocess_environ,
)

STATUS_PLANNED = "planned"
STATUS_READY = "ready"
STATUS_FAILED = "failed"
STATUS_NOT_IMPLEMENTED = "not_implemented"

_STDERR_TAIL_LIMIT = 400
# 截断可能切掉盘符，兜底遮蔽用户目录片段，保证错误消息不含本机个人路径。
_USER_DIR_FRAGMENT = re.compile(r"(?i)[\\/]?users[\\/][^\\/\s]*")


def _slot_error(slot: str, reason: FailureReason, code: str, message: str, field_name: str | None = None) -> SlotError:
    return SlotError(slot, reason, ErrorDetail(code=code, message=message, field=field_name))


@dataclass(slots=True)
class SlotRuntime:
    """一个已启动的槽位进程句柄。"""

    slot: str
    process: subprocess.Popen
    launch: LaunchPlan
    log_path: Path | None

    @property
    def pid(self) -> int:
        return int(self.process.pid)

    def stop(self, timeout: float = 8.0) -> None:
        if self.process.poll() is not None:
            return
        self.process.terminate()
        try:
            self.process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait(timeout=timeout)


@dataclass(slots=True)
class SlotReport:
    """单槽位装配/启动结果：状态、失败定位、启动计划与运行句柄。"""

    slot: str
    status: str
    error: SlotError | None = None
    launch: LaunchPlan | None = None
    runtime: SlotRuntime | None = None

    def to_dict(self) -> dict[str, object]:
        data: dict[str, object] = {"slot": self.slot, "status": self.status}
        if self.error is not None:
            data["error"] = self.error.to_dict()
        if self.launch is not None:
            data["endpoints"] = [{"kind": ep.kind, "url": ep.base_url} for ep in self.launch.endpoints]
        if self.runtime is not None:
            data["pid"] = self.runtime.pid
        return data


@dataclass(slots=True)
class AssemblyReport:
    """五个槽位的装配报告；整体就绪只在全部槽位就绪时为真。"""

    slots: dict[str, SlotReport] = field(default_factory=dict)

    @property
    def overall_ready(self) -> bool:
        return all(report.status == STATUS_READY for report in self.slots.values())

    def to_dict(self) -> dict[str, object]:
        return {
            "overall_ready": self.overall_ready,
            "slots": {name: report.to_dict() for name, report in self.slots.items()},
        }

    def require_all_ready(self) -> None:
        """任一技能未就绪即抛出首个失败（Orchestrator 缺失时为 SlotNotImplemented）。"""
        for name in SLOT_NAMES:
            report = self.slots.get(name)
            if report is not None and report.error is not None:
                raise report.error
            if report is None or report.status != STATUS_READY:
                raise _slot_error(
                    name,
                    FailureReason.HEALTH_FAILED,
                    "deployment.slot_not_ready",
                    "slot is not ready and has no recorded error",
                )


def _check_directory(config_key: str, path: Path) -> str | None:
    """目录不可用 → 返回公共安全描述；可用则确保目录存在并返回 None。"""
    try:
        if path.exists() and not path.is_dir():
            return f"{config_key} exists and is not a directory"
        path.mkdir(parents=True, exist_ok=True)
        probe = path / ".deployment-write-probe"
        probe.write_text("ok", encoding="utf-8")
        probe.unlink()
    except OSError:
        return f"{config_key} is not usable (cannot create or write)"
    return None


def plan_deployment(
    config: DeploymentConfig,
    *,
    environ: dict[str, str] | None = None,
    adapters: dict[str, SlotAdapter] | None = None,
    python: str | None = None,
) -> AssemblyReport:
    """按统一配置装配五个声明槽位（静态启动检查，不启动进程）。

    逐槽位独立判定：缺配置 / 未实现 / 端口冲突 / 依赖不可用 / 目录不可用，
    任一失败只影响对应槽位，其余槽位照常给出启动计划。
    """
    env = os.environ if environ is None else environ
    registry = ADAPTERS if adapters is None else adapters
    python = python or sys.executable
    report = AssemblyReport()

    # 1) 缺配置：槽位未在 YAML 声明。
    configured: dict[str, AgentSlotConfig] = {}
    for name in SLOT_NAMES:
        slot = config.agents.get(name)
        if slot is None:
            report.slots[name] = SlotReport(
                slot=name,
                status=STATUS_FAILED,
                error=_slot_error(
                    name,
                    FailureReason.MISSING_CONFIG,
                    "deployment.slot_missing",
                    "agent slot is not declared in the deployment config",
                    f"agents.{name}",
                ),
            )
        else:
            configured[name] = slot

    # 2) 未实现：配置了但未注册适配器（当前：Orchestrator）。绝不虚假 Ready。
    implementable: dict[str, tuple[AgentSlotConfig, SlotAdapter]] = {}
    for name, slot in configured.items():
        adapter = registry.get(name)
        if adapter is None:
            report.slots[name] = SlotReport(
                slot=name,
                status=STATUS_NOT_IMPLEMENTED,
                error=SlotNotImplemented(
                    name,
                    ErrorDetail(
                        code="deployment.slot_not_implemented",
                        message=(
                            "agent slot is declared but its implementation does "
                            "not exist yet; refusing to fake a ready state"
                        ),
                        field=f"agents.{name}.module",
                    ),
                ),
            )
        else:
            implementable[name] = (slot, adapter)

    # 3) 端口冲突：跨槽位（含派生端点）静态地址去重。
    owners: dict[tuple[str, int], list[str]] = {}
    endpoints_by_slot = {}
    for name, (slot, adapter) in implementable.items():
        try:
            endpoints = adapter.endpoints(slot)
        except ValueError as exc:
            report.slots[name] = SlotReport(
                slot=name,
                status=STATUS_FAILED,
                error=_slot_error(
                    name,
                    FailureReason.INVALID_CONFIG,
                    "deployment.slot_invalid",
                    sanitize_public_text(f"slot endpoint derivation failed: {exc}"),
                    f"agents.{name}",
                ),
            )
            continue
        endpoints_by_slot[name] = endpoints
        for ep in endpoints:
            owners.setdefault((ep.host, ep.port), []).append(f"{name}/{ep.kind}")
    conflicts = {key: names for key, names in owners.items() if len(names) > 1}
    if conflicts:
        conflicted_slots: dict[str, list[str]] = {}
        for (host, port), names in conflicts.items():
            for owner in names:
                slot_name = owner.split("/", 1)[0]
                conflicted_slots.setdefault(slot_name, []).append(f"{host}:{port} shared by {', '.join(sorted(names))}")
        for slot_name, details in conflicted_slots.items():
            report.slots[slot_name] = SlotReport(
                slot=slot_name,
                status=STATUS_FAILED,
                error=_slot_error(
                    slot_name,
                    FailureReason.PORT_CONFLICT,
                    "deployment.port_conflict",
                    "; ".join(details),
                    f"agents.{slot_name}.port",
                ),
            )

    # 4) + 5) 逐槽位：依赖检查 → 持久化/工作区目录检查 → 生成启动计划。
    for name, (slot, adapter) in implementable.items():
        if name in report.slots:
            continue
        missing = adapter.missing_dependencies(config, env)
        if missing:
            report.slots[name] = SlotReport(
                slot=name,
                status=STATUS_FAILED,
                error=_slot_error(
                    name,
                    FailureReason.DEPENDENCY_UNAVAILABLE,
                    "deployment.dependency_unavailable",
                    "; ".join(missing),
                    f"agents.{name}.module",
                ),
            )
            continue
        dir_problem = _check_directory("state_root", Path(config.state_root))
        if dir_problem is None:
            dir_problem = _check_directory("workspace_root", Path(config.workspace_root))
        if dir_problem is None:
            dir_problem = _check_directory("state_root/<slot>", Path(config.state_root) / name)
        if dir_problem is not None:
            report.slots[name] = SlotReport(
                slot=name,
                status=STATUS_FAILED,
                error=_slot_error(
                    name,
                    FailureReason.DIRECTORY_UNAVAILABLE,
                    "deployment.directory_unavailable",
                    dir_problem,
                    f"agents.{name}",
                ),
            )
            continue
        try:
            launch = adapter.build_launch(slot, config, python=python)
        except Exception as exc:  # 薄适配失败：指向槽位，不侵入业务代码
            report.slots[name] = SlotReport(
                slot=name,
                status=STATUS_FAILED,
                error=_slot_error(
                    name,
                    FailureReason.INVALID_CONFIG,
                    "deployment.launch_plan_failed",
                    sanitize_public_text(f"failed to build launch plan: {type(exc).__name__}"),
                    f"agents.{name}",
                ),
            )
            continue
        report.slots[name] = SlotReport(slot=name, status=STATUS_PLANNED, launch=launch)

    return report


def _address_in_use(host: str, port: int) -> bool:
    """以绑定预检端口占用（本机对关闭端口的 connect 判定不可靠）。"""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        try:
            sock.bind((host, port))
        except OSError:
            return True
    return False


def _await_ready(url: str, process: subprocess.Popen, timeout: float) -> str | None:
    """轮询就绪地址直到 200；超时/进程早退返回公共安全原因。"""
    import httpx

    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if process.poll() is not None:
            return f"process exited early with code {process.returncode}"
        try:
            response = httpx.get(url, timeout=1.5)
            if response.status_code == 200:
                return None
        except httpx.HTTPError:
            pass
        time.sleep(0.2)
    return "readiness probe timed out"


def start_slots(
    report: AssemblyReport,
    config: DeploymentConfig,
    *,
    config_path: str | Path | None = None,
    environ: dict[str, str] | None = None,
    timeout_per_slot: float = 30.0,
    slots: list[str] | None = None,
) -> AssemblyReport:
    """启动全部 planned 槽位并就绪等待；逐槽位记录结果，不虚假汇总。

    启动前做运行时端口占用预检（占用即端口冲突）；启动失败/就绪超时
    指向具体槽位，stderr 摘要经脱敏与凭据值遮蔽后才进入错误消息。
    """
    names = slots if slots is not None else [name for name in SLOT_NAMES if report.slots[name].status == STATUS_PLANNED]
    for name in names:
        slot_report = report.slots[name]
        if slot_report.status != STATUS_PLANNED or slot_report.launch is None:
            continue
        launch = slot_report.launch
        # 运行时端口占用预检：被占用 = 端口冲突，指向具体槽位与端点。
        busy = [ep for ep in launch.endpoints if _address_in_use(ep.host, ep.port)]
        if busy:
            ep = busy[0]
            slot_report.status = STATUS_FAILED
            slot_report.error = _slot_error(
                name,
                FailureReason.PORT_CONFLICT,
                "deployment.port_in_use",
                f"listen address {ep.host}:{ep.port} ({ep.kind}) is already in use",
                f"agents.{name}.port",
            )
            continue

        argv = materialize_argv(launch, config_path) if config_path else launch.argv
        log_dir = Path(config.state_root) / name / "logs"
        log_dir.mkdir(parents=True, exist_ok=True)
        log_path = log_dir / "process.log"
        with log_path.open("wb") as log_file:
            process = spawn_process(
                list(argv),
                env=subprocess_environ(launch, base=environ),
                stdout=log_file,
                stderr=subprocess.STDOUT,
            )
        runtime = SlotRuntime(slot=name, process=process, launch=launch, log_path=log_path)
        failure = _await_ready(launch.ready_url, process, timeout_per_slot)
        if failure is None:
            slot_report.status = STATUS_READY
            slot_report.runtime = runtime
            continue
        runtime.stop()
        slot_report.status = STATUS_FAILED
        detail = failure
        if process.returncode is not None and log_path.is_file():
            raw_tail = log_path.read_text(encoding="utf-8", errors="replace")[-_STDERR_TAIL_LIMIT * 4:]
            # 丢弃可能被截断的首行，保证路径片段完整后再脱敏。
            tail_lines = raw_tail.splitlines()
            if len(tail_lines) > 1:
                tail_lines = tail_lines[1:]
            tail = sanitize_public_text(" ".join(tail_lines).strip())
            tail = _USER_DIR_FRAGMENT.sub("<redacted-path>", tail)
            tail = tail[-_STDERR_TAIL_LIMIT:]
            if tail:
                detail = f"{failure}: {tail}"
        slot_report.error = _slot_error(
            name,
            FailureReason.STARTUP_FAILED,
            "deployment.startup_failed",
            detail[:_STDERR_TAIL_LIMIT],
            f"agents.{name}",
        )
    return report
