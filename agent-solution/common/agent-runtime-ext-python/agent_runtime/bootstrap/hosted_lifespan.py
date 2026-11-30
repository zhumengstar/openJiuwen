# coding: utf-8

"""托管生命周期（Feat-Func-037b §4.6）与共享 Runner。

`hosted_runtime_lifespan` 是 ASGI 生命周期：启动（共享件 → 初始化钩子 → 逐实例
启动 → 发布目录 → 标记装载）→ 产出一个映射（Starlette 当请求作用域状态）→
关停（关目录 → 全实例先取消 → 逐个排水 → 关停钩子 → 逆序停处理器 → 逆序清理 →
逆序停共享件 → 标记进程下线）。

## 与旧 `runtime_lifespan` 的两处不同（§4.6.3、§13 登记）

1. **排水语义不同**：托管版直接调取消登记的公开方法 `cancel_all()` 与
   `await_drain(timeout_s)`，先全部取消、再按「到同一截止的剩余时间」逐个排水；
   旧函数先等宽限期、超时才 `cancel_all`、再等 1 秒。两函数各自独立，不复用旧
   函数的私有排水原语。
2. **共用一个截止时间**：关闭开始时算出 `截止 = 现在 + 关闭预算`；全部实例的
   `cancel_all` 先于任何一个排水；排水与共享件 `stop` 都取「到同一截止的剩余时间
   （不低于 0）」，多实例不会把预算乘上实例数。

启动失败（任何 `Exception`，以及启动期间被取消 `CancelledError`）进入回滚——执行
与正常关闭相同的关停序列，`handler.stop` 的日志注明 `rollback=true`；已进入启动
流程的实例（含启动抛错的那个）都登记为「已启动」，回滚时都会被 `stop`。然后
`Exception` 包成 `RuntimeError("Hosted runtime startup failed")` 并以原异常为原因
抛出，`CancelledError` 原样重抛；`KeyboardInterrupt`、`SystemExit` 不拦。
"""

from __future__ import annotations

import asyncio
import inspect
import logging
import sys
import time
from contextlib import asynccontextmanager
from functools import partial
from typing import Any, Callable, Optional, Sequence

from agent_runtime.ports.hosting import HostedAgentDefinitions, SharedLifecycle

_logger = logging.getLogger(__name__)

#: 处理器上「托管运行器绑定点」的方法名（§4.6.4：按能力探测，不用类型判断）。
#: 被技能中心代理包了一层的处理器不是 `AgentCoreHandler` 的子类，`isinstance` 会漏。
_HOSTED_RUNNER_BIND_METHOD = "bind_hosted_runner"


def _remaining(deadline: float) -> float:
    """到同一截止的剩余时间，不低于 0（§4.6.3）。"""
    return max(0.0, deadline - time.monotonic())


def _log_start(agent_id: str, result: str, exc_type: Optional[str] = None) -> None:
    if result == "failure":
        _logger.error(
            "Hosted agent agentId=%s operation=start result=failure type=%s",
            agent_id,
            exc_type,
        )
    else:
        _logger.info("Hosted agent agentId=%s operation=start result=%s", agent_id, result)


def _log_stop(agent_id: str, result: str, rollback: bool, exc_type: Optional[str] = None) -> None:
    if result == "failure":
        _logger.error(
            "Hosted agent agentId=%s operation=stop result=failure rollback=%s type=%s",
            agent_id,
            str(rollback).lower(),
            exc_type,
        )
    else:
        _logger.info(
            "Hosted agent agentId=%s operation=stop result=%s rollback=%s",
            agent_id,
            result,
            str(rollback).lower(),
        )


async def _call_step(step: Optional[Callable]) -> None:
    """执行一个启停步骤（可为同步或异步可调用）。"""
    if step is None:
        return
    result = step()
    if asyncio.iscoroutine(result):
        await result


async def _start_instance(inst: Any) -> None:
    """逐实例启动序列（§4.6.1）：批次初始化钩 → 批二链路 start → 续跑件 start → handler.start。

    日志先打 begin（在任一启动步骤之前），成功打 success、失败打 failure type。
    失败不在此吞掉——由调用方按「已登记为已启动」处理后回滚。
    """
    _log_start(inst.agent_id, "begin")
    try:
        await _call_step(inst.batch_init_hook)
        if inst.trajectory_link is not None and hasattr(inst.trajectory_link, "start"):
            inst.trajectory_link.start()
        if inst.continuation is not None:
            await inst.continuation.start()
        await inst.handler.start()
    except Exception as exc:  # noqa: BLE001  记类型后交由回滚
        _log_start(inst.agent_id, "failure", type(exc).__name__)
        raise
    _log_start(inst.agent_id, "success")


async def _stop_intake(instances: Sequence[Any]) -> None:
    """首段：全部实例先「续跑件 shutdown、预算撤销属主、取消登记 cancel_all」，先于任何一个排水（§4.6.1）。"""
    for inst in instances:
        try:
            if inst.continuation is not None:
                await inst.continuation.shutdown()
        except Exception as exc:  # noqa: BLE001
            _logger.error(
                "Hosted shutdown failed agentId=%s operation=retry type=%s",
                inst.agent_id,
                type(exc).__name__,
            )
        try:
            if inst.budget_owner_cancel is not None:
                inst.budget_owner_cancel()
        except Exception as exc:  # noqa: BLE001
            _logger.error(
                "Hosted shutdown failed agentId=%s operation=dispatch type=%s",
                inst.agent_id,
                type(exc).__name__,
            )
        try:
            if inst.streams is not None:
                inst.streams.cancel_all()
        except Exception as exc:  # noqa: BLE001
            _logger.error(
                "Hosted shutdown failed agentId=%s operation=cancel type=%s",
                inst.agent_id,
                type(exc).__name__,
            )


async def _drain_instances(instances: Sequence[Any], deadline: float) -> None:
    """逐实例排水，取「到同一截止的剩余时间」；超时只记警告。"""
    for inst in instances:
        if inst.streams is None:
            continue
        active = getattr(inst.streams, "active_count", None)
        if active is None or active() == 0:
            continue
        try:
            drained = await inst.streams.await_drain(_remaining(deadline))
        except Exception as exc:  # noqa: BLE001  单步失败不阻断其余清理（本函数的承诺）
            _logger.error(
                "Hosted shutdown failed agentId=%s operation=drain type=%s",
                inst.agent_id,
                type(exc).__name__,
            )
            continue
        if not drained:
            _logger.warning(
                "Hosted shutdown wait expired agentId=%s remainingStreams=%s",
                inst.agent_id,
                active(),
            )


async def _run_shutdown_hooks(shutdown_hooks: Sequence[Callable]) -> None:
    """关停钩子逐个隔离失败，逆序执行（照 Java `HostedLifecycleCoordinator.runShutdownHooks`）。"""
    for hook in reversed(list(shutdown_hooks or ())):
        try:
            await _call_step(hook)
        except Exception as exc:  # noqa: BLE001
            _logger.error("Hosted shutdown hook failed type=%s", type(exc).__name__)


async def _stop_started_handlers(instances: Sequence[Any], started: set[int], rollback: bool) -> None:
    """已启动者逆序 handler.stop（回滚时 rollback=true）；只停「已登记为已启动」的。"""
    for inst in reversed(list(instances)):
        if id(inst) not in started:
            continue
        _log_stop(inst.agent_id, "begin", rollback)
        try:
            await inst.handler.stop()
        except Exception as exc:  # noqa: BLE001
            _log_stop(inst.agent_id, "failure", rollback, type(exc).__name__)
        else:
            _log_stop(inst.agent_id, "success", rollback)


async def _run_cleanups(instances: Sequence[Any]) -> None:
    """逆序实例、逆序动作（照 Java 的逆序收尾，C16）。

    动作可同步可异步（作用域客户端的 `aclose`、轨迹链路的 `stop` 是协程，不 await 等于没关，C13），
    每个只捕获普通异常并记类型。
    """
    for inst in reversed(list(instances)):
        for action in reversed(list(inst.cleanup or ())):
            try:
                outcome = action()
                if inspect.isawaitable(outcome):
                    await outcome
            except Exception as exc:  # noqa: BLE001
                _logger.error("Hosted resource cleanup failed type=%s", type(exc).__name__)


async def _stop_shared(shared_lifecycles: Sequence[SharedLifecycle], deadline: float) -> None:
    """逆序停共享件，带剩余预算；单个失败不阻断其余。"""
    for sl in reversed(list(shared_lifecycles or ())):
        try:
            await sl.stop(_remaining(deadline))
        except Exception as exc:  # noqa: BLE001
            _logger.error("Hosted shared resource stop failed type=%s", type(exc).__name__)


async def _shutdown_sequence(
    instances: Sequence[Any],
    shared_lifecycles: Sequence[SharedLifecycle],
    shutdown_hooks: Sequence[Callable],
    *,
    shutdown_timeout_s: float,
    catalog: Any,
    readiness: Any,
    rollback: bool,
    started: set[int],
    run_shutdown_hooks: bool = True,
) -> None:
    """与正常关闭相同的关停序列；`rollback=True` 时 `handler.stop` 日志注明。

    共用一个截止时间；单步失败只记类型不阻断其余清理（不吞 `CancelledError`）。
    初始化钩子阶段未开始前的回滚不执行关停钩子（上游「钩子已开始」标志的 Python 对等物，§4.6.1）。
    """
    deadline = time.monotonic() + max(0.0, shutdown_timeout_s)
    catalog.close()
    readiness.mark_shutting_down()
    await _stop_intake(instances)
    await _drain_instances(instances, deadline)
    if run_shutdown_hooks:
        await _run_shutdown_hooks(shutdown_hooks)
    await _stop_started_handlers(instances, started, rollback)
    await _run_cleanups(instances)
    await _stop_shared(shared_lifecycles, deadline)
    readiness.mark_process_down()


def hosted_runtime_lifespan(
    app: Any,
    *,
    catalog: Any,
    instances: Sequence[Any],
    shared_lifecycles: Sequence[SharedLifecycle] = (),
    init_hooks: Sequence[Callable] = (),
    shutdown_hooks: Sequence[Callable] = (),
    init_fail_fast: Optional[bool] = None,
    shutdown_timeout_s: Optional[float] = None,
    readiness: Any = None,
):
    """托管 ASGI 生命周期：返回一个异步上下文管理器，**产出一个映射**（§2.3）。

    参数见模块文档。`init_fail_fast`／`shutdown_timeout_s` 缺省取
    `LifecycleConfig` 的默认值；`readiness` 缺省自建（使关停顺序与幂等在任何
    装配下都成立）。
    """
    from agent_runtime.bootstrap.config.runtime_config import LifecycleConfig
    from agent_runtime.bootstrap.readiness import RuntimeReadiness

    _init_fail_fast = (
        init_fail_fast if init_fail_fast is not None else LifecycleConfig().init_fail_fast
    )
    _shutdown_timeout_s = (
        shutdown_timeout_s
        if shutdown_timeout_s is not None
        else LifecycleConfig().shutdown_timeout_s
    )
    _readiness = readiness if readiness is not None else RuntimeReadiness()
    _instances = list(instances or ())

    @asynccontextmanager
    async def _scope():
        # **重复进入已启动或已停止的生命周期为空操作**（详设 §4.6.1；照 Java
        # `HostedLifecycleCoordinator` 的 initialized/stopped 保护，C17）：目录已发布或已关闭即
        # 只产出映射，不重新启动、不再发布、退出时也不再走关停。
        if getattr(catalog, "is_published", False) or getattr(catalog, "is_closed", False):
            yield {"catalog": catalog, "instances": list(_instances)}
            return
        started: set[int] = set()
        hooks_began = False
        # 三处关停（启动被取消、启动失败的回滚、正常退出）共用同一组实参，只差是否回滚、是否跑关停钩子。
        shutdown = partial(
            _shutdown_sequence,
            _instances,
            shared_lifecycles,
            shutdown_hooks,
            shutdown_timeout_s=_shutdown_timeout_s,
            catalog=catalog,
            readiness=_readiness,
            started=started,
        )
        try:
            # 共享件启动（含共享 Runner 一次）。
            for sl in _instances_shared(shared_lifecycles):
                await sl.start()

            # 初始化钩子，逐个串行；失败按 init_fail_fast 决定去留（先置未装载，
            # 再判抛不抛——与旧生命周期的次序一致，重入时装载态不得为真）。
            hooks_began = True
            for hook in list(init_hooks or ()):
                try:
                    await _call_step(hook)
                except Exception:  # noqa: BLE001
                    _readiness.mark_agent_loaded(False)
                    # 只记异常类型：详设日志禁令（异常 message 与堆栈不入日志，C19）。
                    if _init_fail_fast:
                        _logger.error(
                            "托管初始化钩子失败，按配置终止启动 type=%s",
                            type(sys.exc_info()[1]).__name__,
                        )
                        raise
                    # 降级启动：记录后继续（留痕是这条路径的全部价值）。
                    _logger.error(
                        "托管初始化钩子失败，按配置降级启动（该钩子准备的资源不可用）type=%s",
                        type(sys.exc_info()[1]).__name__,
                    )
            # 逐实例启动（登记顺序）；任一失败即回滚。进入启动流程即登记为「已
            # 启动」（含启动抛错的那个，§4.6.1：回滚时都会被 stop）。
            for inst in _instances:
                started.add(id(inst))
                await _start_instance(inst)

            # 全部启动成功后发布目录（重复/不符即 RuntimeError，同样走回滚）。
            catalog.publish(_instances)
            _readiness.mark_agent_loaded(True)
        except asyncio.CancelledError:
            # 启动期间被取消：执行回滚（与正常关闭相同的关停序列），原样重抛。
            await shutdown(rollback=True, run_shutdown_hooks=hooks_began)
            raise
        except Exception as original:  # noqa: BLE001  包成 startup failed
            try:
                await shutdown(rollback=True, run_shutdown_hooks=hooks_began)
            except Exception as rollback_exc:  # noqa: BLE001  不吞原异常
                _logger.error("Hosted rollback failed type=%s", type(rollback_exc).__name__)
            raise RuntimeError("Hosted runtime startup failed") from original

        try:
            yield {"catalog": catalog, "instances": list(_instances)}
        finally:
            await shutdown(rollback=False)

    return _scope()


def _instances_shared(shared_lifecycles: Sequence[SharedLifecycle]) -> Sequence[SharedLifecycle]:
    """共享件启动列表（宿主追加的件；内置 SharedRunnerLifecycle 由装配一并传入）。"""
    return list(shared_lifecycles or ())


class SharedRunnerLifecycle:
    """进程级共享框架 `Runner` 的启停（§4.6.4，实现 `SharedLifecycle`）。

    `prepare`：对每个「具备托管运行器绑定点」的处理器校验并绑定托管运行器
    （已启动或已绑定、不同的运行器来源 → 拒绝，在改动 `Runner` 之前）。
    `start`：**await** `Runner.start()` 一次（等完成再放行请求）。
    `stop`：在全部实例停止后调用一次 `Runner.stop()`。
    """

    def __init__(self, runner: Any = None) -> None:
        # 缺省取框架的 `Runner`（§2.3.1 形参表「`__init__(runner=Runner)`」）：托管装配内置的那一份
        # 不需要宿主传入。延迟导入，未装框架的部署在不用它时不受影响。
        if runner is None:
            from openjiuwen.core.runner import Runner  # noqa: PLC0415  框架是可选依赖

            runner = Runner
        self._runner = runner
        self._bound: list[Any] = []
        self._prepared = False
        self._started = False
        self._stopped = False

    def prepare(self, application_name: str, definitions: HostedAgentDefinitions) -> None:
        if self._prepared:
            raise RuntimeError("SharedRunnerLifecycle already prepared")
        # **先全部校验、再全部绑定**（照 Java `CoreRunnerLifecycleCoordinator.prepare`）：任何一个
        # 处理器不合格（已启动、已绑定、运行器来源不同）都在改动任何处理器之前抛出。
        handlers = []
        for entry in definitions.entries:
            handler = entry.handler
            if not callable(getattr(handler, _HOSTED_RUNNER_BIND_METHOD, None)):
                continue
            validate = getattr(handler, "validate_hosted_runner", None)
            if callable(validate):
                validate(self._runner)
            handlers.append(handler)
        for handler in handlers:
            getattr(handler, _HOSTED_RUNNER_BIND_METHOD)(self._runner)
            self._bound.append(handler)
        self._prepared = True

    async def start(self) -> None:
        # 照 Java `CoreRunnerLifecycleCoordinator.start`：未 prepare 不启；没有绑定任何核心处理器时
        # 不碰 `Runner`。
        if not self._prepared:
            raise RuntimeError("SharedRunnerLifecycle started before prepare")
        if self._started or not self._bound:
            return
        await self._runner.start()
        self._started = True

    async def stop(self, remaining_wait_s: Optional[float] = None) -> None:
        # 只停自己启动过的（照 Java：`isStarted` 为真才 `Runner.stop()`）。启动失败回滚时也会走到
        # 这里，`Runner.stop()` 会释放整个资源管理器（§4.11），没启动过就调它会拆掉别人的登记。
        if self._stopped or not self._started:
            return
        self._stopped = True
        await self._runner.stop()


__all__ = ["hosted_runtime_lifespan", "SharedRunnerLifecycle"]
