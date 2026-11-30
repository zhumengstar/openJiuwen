"""停止与最小清理（T003，VER-003/004）。

语义（Runtime L1 §3.4 + FEAT-003 规格）：

- 正常完成、用户取消、启动异常、健康检查超时、活动调用异常五类场景共用
  同一停止路径：进程组终止为先、超时强杀兜底，然后在有界超时内以 bind
  探测确认登记的监听端口全部关闭（Windows 上 socket 回收可能滞后于进程
  退出信号；进程句柄退出 + 端口不可 bind 的双重确认），最后完成同一进程
  范围内的最小清理（释放端口登记、关闭句柄）；不触碰工作区产物与其它 Run；
- 停止只作用于**启动时登记的进程组句柄**（``RunRuntimeRecord.process``），
  绝不按 PID 猜测终止其它进程：POSIX 以 ``start_new_session`` 的进程组发
  信号（PID 复用的外来进程不在本组，天然免疫）；Windows 以 ``Popen`` 持有
  的进程句柄 ``TerminateProcess``（句柄语义，PID 复用不会误伤）；
- 未创建实例的场景（进程启动前失败）不执行任何终止动作，不误杀其它进程；
- 对同一运行句柄重复停止幂等：返回首次停止的结果并标注 ``already_stopped``。

Windows 差异说明：Windows 没有 POSIX 进程组信号语义，且 ``0.1.1`` 的服务化
模板（``evaluation_agent`` 替身）在进程内并列运行 AgentApp 与 A2A 服务端、
不派生孙进程，因此以登记的进程句柄终止即覆盖整棵实例树；模板未来若派生
孙进程，需要在模板层登记并由本模块扩展，仍不得按 PID 猜测。
"""

from __future__ import annotations

import os
import signal
import socket
import subprocess
import time
from dataclasses import dataclass, replace
from enum import Enum
from pathlib import Path


class StopReason(str, Enum):
    """五类停止场景（公共响应据此区分结束原因）。"""

    COMPLETED = "completed"
    CANCELLED = "cancelled"
    STARTUP_FAILED = "startup_failed"
    HEALTH_TIMEOUT = "health_timeout"
    CALL_ERROR = "call_error"


@dataclass(frozen=True, slots=True)
class StopResult:
    """一次停止的公共结果：句柄、Run、原因、动作清单（不含宿主绝对路径）。

    ``stopped=True`` 的判定是双重的：登记的进程句柄已退出 **且** 登记的
    监听端口经 bind 探测确认已释放；端口在有界超时内未释放时
    ``stopped=False`` 且 ``ports_released=False``（结果不缓存，可重试）。
    """

    handle_id: str
    evaluation_run_id: str
    reason: str
    pid: int | None
    stopped: bool
    already_stopped: bool
    ports_released: bool = True
    actions: tuple[str, ...] = ()


@dataclass(slots=True)
class RunRuntimeRecord:
    """启动时登记的运行时：停止/清理只通过这些登记句柄进行。"""

    handle_id: str
    evaluation_run_id: str
    process: subprocess.Popen | None = None
    ports: tuple[int, ...] = ()
    host: str = "127.0.0.1"
    log_path: Path | None = None
    stop_result: StopResult | None = None


def _port_bindable(host: str, port: int) -> bool:
    """以 bind 探测端口是否已释放（不设置 SO_REUSEADDR：存活监听者会阻止绑定）。

    选 bind 而非 connect：本机回环的 connect_ex 可能被代理类软件拦截而
    误报"仍可连接"；bind 只反映本机 socket 的真实占用状态。
    """
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        try:
            sock.bind((host, port))
        except OSError:
            return False
    return True


def _await_ports_released(host: str, ports: tuple[int, ...], timeout: float) -> tuple[int, ...]:
    """有界等待登记的监听端口全部释放；返回超时后仍被占用的端口。"""
    deadline = time.monotonic() + timeout
    held = tuple(port for port in ports if not _port_bindable(host, port))
    while held and time.monotonic() < deadline:
        time.sleep(0.1)
        held = tuple(port for port in held if not _port_bindable(host, port))
    return held


def terminate_process_group(process: subprocess.Popen, *, timeout: float = 8.0) -> list[str]:
    """终止启动时登记的进程组：终止信号为先、超时强杀兜底。

    只作用于登记的句柄/进程组；进程已退出时什么都不做（PID 复用的外来
    进程不受影响）。返回公共安全的动作清单。
    """
    actions: list[str] = []
    if process.poll() is not None:
        actions.append("instance process already exited; nothing to terminate")
        return actions
    if os.name == "nt":
        process.terminate()
        actions.append("terminated the registered process handle")
    else:
        os.killpg(process.pid, signal.SIGTERM)
        actions.append("sent SIGTERM to the registered process group")
    try:
        process.wait(timeout=timeout)
        return actions
    except subprocess.TimeoutExpired:
        pass
    if os.name == "nt":
        process.kill()
        actions.append("force-killed the registered process handle after timeout")
    else:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        actions.append("sent SIGKILL to the registered process group after timeout")
    process.wait(timeout=timeout)
    return actions


def stop_run(
    record: RunRuntimeRecord,
    reason: StopReason,
    *,
    timeout: float = 8.0,
    port_release_timeout: float = 5.0,
) -> StopResult:
    """停止本 Run 实例并完成同一进程范围内的最小清理；重复停止幂等。

    最小清理 = 终止登记的进程组 + 确认监听端口释放 + 释放本进程内的
    端口登记与句柄状态；工作区产物、其它 Run 与常驻 Agent 一律不触碰。
    未创建实例的记录（``process is None``）不执行任何终止动作，不误杀
    其它进程。

    端口释放是``stopped=True`` 的必要条件：进程句柄退出后，Windows 上
    socket 回收可能滞后于进程退出信号（启动器/进程树边界同理），因此
    以 bind 探测在有界超时内确认登记端口全部关闭后才宣告停止完成；
    超时仍被占用的端口不属于本 Run（进程已退出），不触碰、如实返回
    ``stopped=False``（结果不缓存，调用方可重试）。
    """
    if record.stop_result is not None:
        return replace(record.stop_result, already_stopped=True)

    actions: list[str] = []
    pid: int | None = None
    if record.process is not None:
        pid = int(record.process.pid)
        actions.extend(terminate_process_group(record.process, timeout=timeout))
    else:
        actions.append("no instance process was created by this run; nothing to terminate")
    if record.ports:
        held = _await_ports_released(record.host, record.ports, port_release_timeout)
        if held:
            actions.append(
                "instance process exited but ports "
                + ",".join(str(port) for port in held)
                + " are still occupied after "
                + f"{port_release_timeout:.1f}s; left untouched (not owned by this run)"
            )
            return StopResult(
                handle_id=record.handle_id,
                evaluation_run_id=record.evaluation_run_id,
                reason=reason.value,
                pid=pid,
                stopped=False,
                already_stopped=False,
                ports_released=False,
                actions=tuple(actions),
            )
        actions.append("confirmed ports released " + ",".join(str(port) for port in record.ports))
        actions.append("released port registration " + ",".join(str(port) for port in record.ports))
    else:
        actions.append("no ports were allocated by this run")

    record.stop_result = StopResult(
        handle_id=record.handle_id,
        evaluation_run_id=record.evaluation_run_id,
        reason=reason.value,
        pid=pid,
        stopped=True,
        already_stopped=False,
        ports_released=True,
        actions=tuple(actions),
    )
    return record.stop_result
