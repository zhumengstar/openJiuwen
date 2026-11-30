# coding: utf-8
"""A2A 入口的准入凭据租约：额度归还点从「HTTP 响应结束」移到「任务执行结束」。

Feat-DFX-002b 准入控制（详设 §2.3.5、§4.5）。领取仍在准入中间件（准入先于
任务创建，`CL-c3c19348d03d`）：中间件在 `try_acquire` 成功后**立即**构造租约
（其间无 `await`）放进请求作用域，经调用上下文构造件带进
`ServerCallContext.state`；执行器在 `execute` 开头接管（`adopt()`），在
`finally` 里归还（`release()`）。接管不到——请求没走到执行器，或晚到的执行器
赶上中间件已兜底归还——由中间件经 `release_if_unadopted` 兜底、或由执行器
经 `reacquire()` 重新占用。

状态机保证**每一次占用恰好归还一次**：已占用 → 已接管 → 已归还；已占用 →
已归还（中间件兜底）；已归还 → 已接管（晚到的执行器重新占用，开始一次新的
占用）。`adopt()` 与进入「已归还」都在任何挂起点之前改状态，所以兜底归还
与执行器归还不会对同一次占用各归还一次，并发的第二次 `release()` 看到的
已是终态。
"""
from __future__ import annotations

import asyncio
import logging
import uuid
from typing import Any, Optional

import anyio
from a2a.server.routes import DefaultServerCallContextBuilder

from agent_runtime.ports.task_admission import ActiveTaskTracker, TaskAdmissionGate

_logger = logging.getLogger(__name__)

#: 租约在 `ServerCallContext.state` 里的键（详设 §2.3.5 `lease_of`）。
LEASE_STATE_KEY = "admission_lease"

#: 租约状态：已占用 / 已接管 / 已归还。
HELD = "held"
ADOPTED = "adopted"
RELEASED = "released"


class AdmissionLease:
    """一次准入占用的凭据租约。

    `credential` 为空表示未配准入闸（只有活跃任务登记）：归还只做解除登记。
    `log` 缺省用本模块的记录器；中间件传入自己模块的记录器，使
    `[CONCURRENCY]` 负载记录的记录器名不随归还点移动而变（运维按记录器名
    过滤的习惯不因本变更失效）。
    """

    def __init__(
        self,
        admission: Optional[TaskAdmissionGate],
        credential: Optional[str],
        tracking_id: str,
        diagnostic_id: str,
        active_task_query: Optional[ActiveTaskTracker],
        *,
        log: Optional[logging.Logger] = None,
    ) -> None:
        self._log = log or _logger
        self._admission = admission
        self._credential = credential
        #: 活跃任务登记的标识：占用凭据，或（无闸时）中间件现场生成的 `uuid4`。
        self._tracking_id = tracking_id
        #: 拒绝日志的 `conversationId` 字段与重新占用时的取用标识——中间件手上
        #: 只有请求体里能拿到的任意标识，与既有拒绝日志同源。
        self._diagnostic_id = diagnostic_id
        self._active_task_query = active_task_query
        self._state = HELD
        #: 正在进行的归还任务。事件循环对任务只持弱引用，引用留在租约自己身上，
        #: 不放进任何模块级或装配期容器（状态外置门禁不认模块级可变集合）。
        self._release_task: Optional[asyncio.Future[None]] = None

    @property
    def state(self) -> str:
        return self._state

    def adopt(self) -> bool:
        """执行器接管。仅「已占用」可被接管；成功则置「已接管」。

        同步、状态在任何挂起点之前改完——接管与兜底归还之间的竞态由状态裁决，
        不靠时序假设。
        """
        if self._state != HELD:
            return False
        self._state = ADOPTED
        return True

    async def release(self) -> None:
        """归还：先解除活跃任务登记、后放槽位并记 `task_released`。

        重复调用是空操作：状态先于第一次挂起置为「已归还」，并发的第二个
        调用方看到的已是终态（RL17）。归还本体放进独立任务，外层等待有
        两层保护，各有独立判据：协议库对执行任务用原生 `Task.cancel()`，
        只打断外层等待、本体跑完（`asyncio.shield`，RL08(a)）；取消作用域
        发起的取消不打断调用方的等待、`release()` 正常返回（anyio 屏蔽
        作用域，RL08(b)）。
        """
        if self._state == RELEASED:
            return
        self._state = RELEASED
        # **凭据与登记标识在挂起之前快照**（RALN-1）：归还本体第一次挂起后，晚到执行器可能已经
        # `reacquire()` 换了新凭据；挂起后再读实例字段，就会还掉新占用、把旧占用留到 TTL。
        self._release_task = asyncio.ensure_future(
            self._do_release(self._credential, self._tracking_id)
        )
        with anyio.CancelScope(shield=True):
            await asyncio.shield(self._release_task)

    async def _do_release(self, credential: Optional[str], tracking_id: str) -> None:
        """归还本体：两步各自吞掉异常、只记日志。

        顺序固定为**先解除活跃任务登记、后放槽位**（详设 §4.4 对照表）：槽位键是确定性的，
        先放槽位会让下一个占用者的登记被前一个占用者姗姗来迟的解除登记删掉。

        **两步各自吞掉异常、只记 `release_failed` 日志**（详设 §4.5 第 9 点）：归还发生在任务
        执行结束之后，任务的结果已经定了——归还失败不得改变结果，也不得让异常原文从响应里漏出去
        （不吞时处理器已成功，对外却变成 HTTP 200 加 `-32603`、message 是异常原文）。日志只含
        租约标识与异常类型名。解除登记失败不阻止放槽位；放槽位失败则槽位留着，靠 TTL
        （§4.3.3，3600 秒）兜底过期。沿革见台账 NAR-0009。
        """
        if self._active_task_query is not None:
            try:
                await self._active_task_query.on_task_released(tracking_id)
            except Exception as exc:  # noqa: BLE001  归还失败不改变任务结果
                self._log.warning(
                    "[CONCURRENCY] release_failed step=unregister taskId=%s errorType=%s",
                    tracking_id, type(exc).__name__,
                )
        if self._admission is not None and credential is not None:
            try:
                await self._admission.release(credential)
            except Exception as exc:  # noqa: BLE001  槽位等 TTL 兜底，见方法文档
                self._log.warning(
                    "[CONCURRENCY] release_failed step=slot taskId=%s errorType=%s",
                    tracking_id, type(exc).__name__,
                )
                return
            # 三条负载记录的最后一条（上位详设 §3.4，级别 INFO）。
            # **打在释放之后**：这一条要报的是释放后的水位，打在之前会少一个。
            # 计数读是诊断动作：释放已完成，读失败不得把异常从收尾路径抛出去，
            # 失败时记 `unknown`。
            try:
                current_active: Any = await self._admission.current_count()
            except Exception:  # noqa: BLE001  诊断读失败不能碰已完成的释放
                current_active = "unknown"
            self._log.info(
                "[CONCURRENCY] task_released taskId=%s conversationId=%s status=%s "
                "currentActive=%s maxConcurrent=%s",
                tracking_id, tracking_id, "released",
                current_active, self._admission.max_concurrent_tasks,
            )

    async def release_if_unadopted(self) -> None:
        """中间件的兜底：租约未被接管（请求没走到执行器）才归还。

        已被接管的由执行器 `finally` 负责——响应是否结束与额度无关，这正是
        本变更要修的基线缺陷（`returnImmediately` 下响应先返回、任务在后台
        继续，额度不能随响应还）。
        """
        if self._state == HELD:
            await self.release()

    async def reacquire(self) -> bool:
        """晚到的执行器：租约已被中间件兜底归还，重新占用。

        仅在「已归还」之后调用（对应 Java 执行器「接管不到预占用凭据则自己
        占用」）。重新占用成功后**在任何挂起点之前先置「已接管」**，其后再
        登记活跃任务——反过来先登记、最后才置「已接管」，登记抛错时状态仍是
        「已归还」，`release()` 直接返回，新占的槽位只能等 TTL 过期（MA29）。
        登记失败的异常照常上抛，已占的额度由调用方（执行器）`finally` 里的
        `release()` 归还（RL14）。

        **先等在途的兜底归还落地，再占用**（!881 检视 A1）：兜底归还的本体在独立任务里做两次存储往返，
        状态已是「已归还」而槽位可能还没删；此时就去占用，上限为 1 时必然看到自己刚要还的那个槽位
        仍被占而自拒——续传任务静默停在要求输入，或新任务被落失败。等的是归还任务本身（它已被屏蔽、
        必然跑完），本方法被取消时只是不再等，归还照样完成。上游没有这条路径：Java 不在响应收尾时
        兜底归还，归还也是同步的。挂起前快照凭据（RALN-1）仍保留，作纵深防御。

        返回假表示额度已满（记 `task_rejected`），调用方据此拒绝执行。
        """
        if self._state != RELEASED:
            raise RuntimeError("reacquire only after release")
        if self._release_task is not None:
            await asyncio.shield(self._release_task)
        credential: Optional[str] = None
        if self._admission is not None:
            credential = await self._admission.try_acquire(self._diagnostic_id)
            if credential is None:
                # 拒绝必须记日志，含当前活跃数与配置上限（`CL-b73491ddc867`，
                # 与中间件拒绝同一格式）。计数读是诊断动作：读失败记 `unknown`。
                try:
                    current_active: Any = await self._admission.current_count()
                except Exception:  # noqa: BLE001  诊断读失败不能碰已确定的拒绝
                    current_active = "unknown"
                self._log.warning(
                    '[CONCURRENCY] task_rejected conversationId=%s currentActive=%s '
                    'maxConcurrent=%s reason="limit_reached"',
                    self._diagnostic_id, current_active,
                    self._admission.max_concurrent_tasks,
                )
                return False
        # 换新凭据（真实闸每次占用返回新凭据）、更新登记标识。
        self._credential = credential
        # 登记标识换新（RALN-1b）：有凭据取凭据；只配跟踪器时现场生成，与中间件同一写法。
        # 沿用旧标识的话，在途的解除登记（用的是旧标识）会把这一次的新登记删掉。
        self._tracking_id = credential if credential is not None else uuid.uuid4().hex
        self._state = ADOPTED
        if self._active_task_query is not None:
            await self._active_task_query.on_task_working(
                self._tracking_id,
                task_id=self._diagnostic_id,
                conversation_id=self._diagnostic_id,
            )
        return True


def lease_of(call_context: Any) -> Optional[AdmissionLease]:
    """从服务端调用上下文取租约。

    没有（总线入口、自动续跑等不经中间件的调用）返回空——执行器不动额度。
    自动续跑由 `A2ATaskContinuation` 自己占用并在执行结束之后归还，本来
    就是任务级，不走租约。
    """
    state = getattr(call_context, "state", None)
    if not isinstance(state, dict):
        return None
    lease = state.get(LEASE_STATE_KEY)
    return lease if isinstance(lease, AdmissionLease) else None


class LeaseCarryingContextBuilder(DefaultServerCallContextBuilder):
    """缺省调用上下文构造之上，把中间件放进请求作用域的租约带进上下文。

    协议库的 JSON-RPC 路由按 `context_builder` 构造 `ServerCallContext`；
    基类取自协议库公开包 `a2a.server.routes`，本件只多带租约这一项——其余
    字段与缺省构造逐字相同。请求作用域里没有租约（不经中间件的路径）时
    上下文与缺省构造的结果一致。
    """

    def build(self, request: Any) -> Any:
        ctx = super().build(request)
        scope_state = request.scope.get("state")
        lease = scope_state.get(LEASE_STATE_KEY) if isinstance(scope_state, dict) else None
        if isinstance(lease, AdmissionLease):
            ctx.state[LEASE_STATE_KEY] = lease
        return ctx
