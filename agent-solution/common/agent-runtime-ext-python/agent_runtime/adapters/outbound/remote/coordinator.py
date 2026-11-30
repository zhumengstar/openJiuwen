# coding: utf-8

"""远程调用编排 RemoteCallCoordinator（权威 FEAT-004 §5.1 父任务等待与恢复语义：
一个批次只触发一次父恢复，故控制面须唯一）。

一次远程调用的收敛点:解析目标(目录+配置)→受控 metadata 转发→驱动 RemoteAgentClient.stream
→归一为 QueryChunk 流。守 FEAT-004 §5 边界:
  - 远端不可用 → 可诊断失败(REMOTE_UNAVAILABLE)，不冒充可用；
  - metadata 受控转发(仅端点白名单键，非全透传)；
  - 超时 → 可分类失败(REMOTE_TIMEOUT) + 孤儿远端任务取消；
  - 取消 → 停止消费远程流 + 尽力级联 CancelTask(不夸大为强制中断)；
  - 嵌套远程调用 → 显式不支持(REMOTE_NESTED_UNSUPPORTED)，不静默展开。

编排不直写 Task 状态（总体设计 §8「并发与部署模型 · 不变量」：Task 由 a2a-sdk 单写者推进）：只产出 QueryChunk 流交上层控制面推进。不直接
import a2a-sdk(经注入的 RemoteAgentClient)——与 remote 适配包内聚。
"""
from __future__ import annotations

import asyncio
import contextvars
import logging
from typing import Any, AsyncIterator, Callable, Optional, Sequence

from agent_runtime.adapters.outbound.remote.config import (
    DEFAULT_REMOTE_TIMEOUT_S,
    RemoteAgentConfig,
)
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
from agent_runtime.adapters.outbound.remote.resilient_stream import (
    REMOTE_REPORTED_KIND,
    TaskNotFoundError,
    stream_with_fallback,
)
from agent_runtime.domain.message_part import MessagePart
from agent_runtime.domain.remote.delegation import CATEGORY_UNAVAILABLE
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.remote import CancellationSignal

#: 当前执行流是否已在一次远端调用之内。用协程上下文变量而非实例字段：实例字段分不清「真嵌套」
#: 与「并发同批」（多个成员共用同一协调件同时在途），后者会被误判成嵌套而整批失败；上下文变量
#: 随执行流走，真嵌套时继承外层标记，并发时各成员各有一份。存的是「哪个调用在途」而非布尔标记：
#: 调用方 `break` 提前退出时异步生成器的收尾推迟到回收时才跑，靠收尾复位的布尔标记会残留。
#: 标记覆盖整个出流过程，消费外层结果流时再发起调用同样算嵌套（判据锁着这条既有语义）。
#: 已知残余：`break` 提前退出后标记在该执行流里残留到收尾运行，后续调用会被误判成嵌套；生产的
#: 两个消费点（单成员调用器、远端工具）都消费到底或在收尾块里处置，故不触发；处置方向是把护栏的
#: 生命周期交给调用方。沿革见台账 NAR-0356。
_IN_CALL: contextvars.ContextVar[Optional[list]] = contextvars.ContextVar(
    "remote_call_in_flight", default=None
)

_logger = logging.getLogger(__name__)


async def _cancel_best_effort(client: Any, *, why: str) -> None:
    """尽力向远端发取消。**任何异常都吞掉。**

    取消是清理动作，不是本次调用的结果，失败了不该改变对外报什么——否则取消抛出的异常会盖掉
    原始的协议错误，把集成方引去查下游健康状态。客户端自己的 `cancel()` 也吞异常，但注入的客户端
    只需满足 `stream`，`cancel` 可能根本不存在。沿革见台账 NAR-0357。
    """
    cancel = getattr(client, "cancel", None)
    if cancel is None:
        return
    try:
        await cancel()
    except Exception:  # noqa: BLE001  见上：取消失败不得改变对外报的错误
        _logger.warning("%s：向远端发取消未成功，不影响本次调用的结论", why, exc_info=True)


def _filter_metadata(metadata: dict, allowed: tuple[str, ...]) -> dict:
    """受控转发:仅保留端点白名单声明的键（默认空=不转发，非全透传，§5 MUST）。"""
    allow = set(allowed)
    return {k: v for k, v in metadata.items() if k in allow}


class RemoteCallCoordinator:
    """远程调用编排(单一控制面)。

    client_factory：`(url, *, event_rail=None) → RemoteAgentClient`（注入，判据用替身）。
    **类型写 `Callable[..., Any]` 而不是逐参列出**：工厂的参数面随传输件演进，
    写死会让每次加一个可选参数都要改这里，而这一层并不消费那些参数、只是转交。
    """

    def __init__(
        self,
        config: RemoteAgentConfig,
        directory: RemoteAgentDirectory,
        client_factory: Callable[..., Any],
    ) -> None:
        self._config = config
        #: 远端目录与客户端工厂都是构造依赖，属对外接口（测试与宿主据此观察装配结果）。
        self.directory = directory
        self.client_factory = client_factory
        self._active = False  # 嵌套护栏
        # 最近一次调用的远端任务标识。客户端在消费事件流时捕获，本对象只做转出——
        # 异步回调按它认领批次成员（Feat-Func-004b §4.8.1），不写进它则认领永远匹配不到。
        self._last_remote_task_id = ""

    @property
    def last_remote_task_id(self) -> str:
        """最近一次调用捕获到的远端任务标识；未捕获到时为空串。

        **调用结束后才有值**：远端在受理时才分配标识，它随首个事件到达。
        取空不是错误——远端可能不返回任务对象（一次性应答形态）。
        """
        return self._last_remote_task_id

    # **不设 `cancel()` 与 `cancelled`**：协作式取消的标志按调用传入
    # （`call` 的 `cancel_signal` 参数），不做实例状态。
    #
    # 成员调用要据它区分「取消」与「远端静默结束」——两者都表现为流正常结束、
    # 无内容无错误，而存量对前者报 `cancelled`、对后者报协议错误
    # （`.legacy-oracle/applications/a2a_service/orchestrator/handlers/
    # remote_agent_handler.py` 的 `_drive_workflow_va` 的取消令牌分支，其 `cancel_event` 同样是
    # 逐次调用传入的参数、不是处理件的实例属性）。
    #
    # 做成实例位时消费方只能属性探测，而该属性不在 `RemoteAgentCaller` 的方法面上：
    # 按端口写出来的宿主实现没有它，探测恒取默认值，一次取消在对外面上被报成
    # 「完成」，并把半截文本当完整答复送出去。

    async def call(
        self,
        agent_id: str,
        message: str,
        *,
        context_id: str = "",
        metadata: Optional[dict] = None,
        session_context: Optional[dict] = None,
        on_remote_task_id: Optional[Callable[[str], None]] = None,
        cancel_signal: Optional[CancellationSignal] = None,
        event_rail: Optional[Any] = None,
        parts: Sequence[MessagePart] = (),
        task_id: str = "",
    ) -> AsyncIterator[QueryChunk]:
        """发起一次远端调用。

        参数 parts：本次委派要带给远端的中立片段（Feat-Func-036b §4.8），原样透给传输件、不解释也
        不改写——逆映射成协议库片段是传输层的事。缺省空元组，纯文本调用的形态不变。

        参数 session_context：会话上下文五字段，原样透传给传输件构造数据片段（Feat-Func-004b
        §2.3.1）。本件是控制面，不读存储也不构造该结构。

        参数 task_id：续轮要续接的远端 Task 标识，首轮为空（上游 `RemoteCall.taskId`），原样透传；
        本件只在一种情形据它收窄取消：续轮的投递远端一次都没受理时，
        不对它发取消（`_owns_remote_task`）。

        参数 cancel_signal：本次调用的协作式取消标志，在下方消费点逐帧检查（权威 FEAT-002「协作式
        取消」MUST）。按调用传入而非读实例属性：实例位会被同一实例的并发调用互相重置，且不在
        `RemoteAgentCaller` 的方法面上。沿革见台账 NAR-0358。
        """
        # 本次调用的活动登记：一个单元素列表，收尾时置假。
        # 用可变对象而非布尔值，是为了让**外层的收尾**能被内层看见——
        # 上下文变量的值一经置入就不再随外层变化，可变对象则共享同一份状态。
        outer = _IN_CALL.get()
        if outer is not None and outer[0]:
            yield QueryChunk.of_error(
                "不支持嵌套远程调用", code="REMOTE_NESTED_UNSUPPORTED"
            )
            return
        entry = self.directory.get(agent_id)
        if entry is None or not entry.available:
            yield QueryChunk.of_error(
                f"远端 {agent_id} 不可用", code="REMOTE_UNAVAILABLE"
            )
            return

        ep = self._config.endpoint(agent_id)
        forwarded = _filter_metadata(metadata or {}, ep.forward_metadata_keys if ep else ())
        # 兜底取同一个默认常量：「目录里有该智能体、配置里没有对应端点声明」时超时语义与配了端点时
        # 相同，另写一个较小的数会让长调用在这条路径上被提前判超时且无提示。沿革见台账 NAR-0359。
        timeout_s = ep.timeout_s if ep else DEFAULT_REMOTE_TIMEOUT_S
        # 投射轨按调用交给传输件（FEAT-027）：轨持有的判重与终态保护状态属于这一次调用。开关在本层
        # 生效、不在建轨那一层（详设 §6.2）：成员调用件先建轨、再进本方法，经批次上下文捎布尔值给
        # 建轨方关不掉任何东西。轨照建，关掉时传 None，传输件按没有投射轨的形态运行。
        # 沿革见台账 NAR-0360。
        projected_rail = event_rail if self._config.agent_event_enabled else None
        client = self.client_factory(entry.url, event_rail=projected_rail)

        def _owns_remote_task() -> bool:
            """失败或超时时，客户端手里的远端任务是不是这次投递被受理后在跑的那一个。

            **续轮的投递远端一次都没受理时不是**：传输件在投递之前就预置了续轮的远端任务标识，那是远端
            **等输入的原任务**。这时发取消，会把远端那条仍在等输入的任务关掉——权威 FEAT-008 对远端续接
            失败写的是「本地 Task 应按上游调用失败语义进入失败表面；远端 Task 生命周期继续由远端 Runtime
            管理」，上游对调用失败也不向远端发取消。首轮的标识只从远端事件里来，拿到即已受理；注入的客户端
            不提供受理信号时不收窄，与本判断加入之前相同。协作式取消不经本判断：那是调用方要停下整条链路。
            """
            if not task_id:
                return True
            acknowledged = getattr(client, "delivery_acknowledged", None)
            return True if acknowledged is None else bool(acknowledged)

        active_flag = [True]
        _IN_CALL.set(active_flag)
        self._active = True   # 保留：既有判据与诊断按它观察「是否在途」
        self._last_remote_task_id = ""  # 每次调用重置，避免上一次的标识串到这一次
        try:
            try:
                async with asyncio.timeout(timeout_s):
                    # 同 member_caller：只在取到时传，不把可选能力变成对传输件的
                    # 强制签名要求。
                    # 值类型显式标注，理由同 `member_caller`：两个可选项的值形状不同
                    # （会话上下文是字典、片段是元组），不标注会被推断成先放进去的那种。
                    _extra: dict[str, Any] = (
                        {} if session_context is None
                        else {"session_context": session_context}
                    )
                    # 续轮的远端任务标识同法：首轮为空时不传。
                    if task_id:
                        _extra["task_id"] = task_id
                    # 同上：只在非空时传，不把可选能力变成对传输件的强制签名要求。
                    if parts:
                        _extra["parts"] = parts

                    def _open() -> AsyncIterator[QueryChunk]:
                        return client.stream(
                            message, context_id=context_id, metadata=forwarded, **_extra
                        )

                    # 断流降级包在传输之外（§7.4）：传输件保持「给请求、出流」的纯粹，
                    # 「断在哪一步、要不要退避、订阅还是查询」这些编排判断留在本层。
                    # **超时窗口把降级一并罩住**——首投重发、退避与重订阅都算在这一次调用的
                    # 时间预算里，否则降级会把上限撑成「超时 × 重试次数」。
                    #
                    # 首投重发时降级件会再调一次 `_open`：同一个客户端实例、同一组入参，
                    # 出站请求逐次相同（消息标识按实例取一次），与上游原样重发同形。
                    # 「远端回没回过事件」只在客户端提供时才转交；注入的客户端未必有它，
                    # 此时降级件退回按远端标识近似。
                    _acknowledged = (
                        (lambda: bool(client.delivery_acknowledged))
                        if hasattr(client, "delivery_acknowledged") else None
                    )
                    async for result in stream_with_fallback(
                        _open,
                        resubscribe=getattr(client, "subscribe", None),
                        fetch_final=getattr(client, "fetch_final", None),
                        remote_task_id_of=lambda: getattr(client, "remote_task_id", "") or "",
                        delivery_acknowledged=_acknowledged,
                    ):
                        if cancel_signal is not None and cancel_signal.cancelled:
                            await client.cancel()  # 级联取消
                            return
                        # **失败终态的孤儿远端任务取消**（详设 §8.5）。
                        #
                        # 断流降级三级全部无果时，降级件产出一帧 `REMOTE_UNAVAILABLE`
                        # 后**正常收束**——不抛异常。所以这条路径接不到下面那个
                        # `except`，取消要在这里发：此刻已判定远端不可达，
                        # 而远端 Task 仍在跑，不取消它就留成孤儿，
                        # 直到它自己超时才收束，期间持续占用下游预算。
                        #
                        # 判的是**错误码**不是「是不是错误帧」：错误帧还有别的来源
                        # （下游自己报的业务错误），那些远端已经自行收束，
                        # 再发取消是对一个已终结的任务重复动作。
                        #
                        # **远端在流内自己报的错不算**（待修清单 N72）：它带 `REMOTE_REPORTED_KIND`，码也可能是
                        # `REMOTE_UNAVAILABLE`，但远端已给出结论、自行收束，上游对流内错误同样不向远端发取消。
                        unrecoverable = (
                            result.type == QueryChunk.TYPE_ERROR
                            and result.code == CATEGORY_UNAVAILABLE
                            and result.data.get("kind") != REMOTE_REPORTED_KIND
                        )
                        if (
                            self._config.cancel_propagation_enabled
                            and unrecoverable
                            and _owns_remote_task()
                        ):
                            await _cancel_best_effort(
                                client, why="远端流中断且无法恢复"
                            )
                            _logger.warning(
                                "远端流中断且无法恢复，已向远端发取消：目标=%s 会话=%s 远端任务=%s",
                                agent_id, context_id,
                                getattr(client, "remote_task_id", "") or "未知",
                            )
                        yield result
            # **只写 `TimeoutError`**：`asyncio.TimeoutError` 自 Python 3.11 起
            # 就是它的别名（同一个类），并列写等于重复捕获同一个异常。
            except TimeoutError:
                if _owns_remote_task():
                    await client.cancel()  # 孤儿远端任务取消
                else:
                    _logger.info("续轮投递未被远端受理即超时，不取消远端等待输入的原任务：%s", task_id)
                # **超时的诊断信息只能在这里落**：对外面上这条的情境键取的是存量的
                # 固定字面量 `sub agent timeout`（`adapters/inbound/rest/projection.py`
                # 的超时分支，存量该位无条件写死），所有超时对外长得一模一样。
                # 不在此记，就没有任何地方能分辨是哪个远端、等了多久——
                # 「内部原文只进日志」这条红线的前半句是收窄对外面，
                # 后半句是**日志里得真有**。
                _logger.warning(
                    "远端调用超时：目标=%s 会话=%s 超时窗=%.3fs 远端任务=%s（对外报 %s）",
                    agent_id, context_id, timeout_s,
                    getattr(client, "remote_task_id", "") or "未知",
                    "REMOTE_TIMEOUT",
                )
                yield QueryChunk.of_error("远端调用超时", code="REMOTE_TIMEOUT")
            except Exception:  # noqa: BLE001  见下：只借道发取消，随即原样重抛
                # 失败终态的孤儿远端任务取消：非超时的异常（传输故障、流解析失败、投影抛出）
                # 同样向远端传播取消，否则远端 Task 留成孤儿直到自己超时。借道不吞：
                # 取消发完立刻原样重抛，批次执行件靠异常把该成员归档为失败。`CancelledError`
                # 继承自 `BaseException`、不走这里，协作式取消由上面的取消信号分支处理。
                # 沿革见台账 NAR-0361。
                if self._config.cancel_propagation_enabled and _owns_remote_task():
                    await _cancel_best_effort(client, why="远端调用失败")
                    _logger.warning(
                        "远端调用失败，已向远端发取消：目标=%s 会话=%s 远端任务=%s",
                        agent_id, context_id,
                        getattr(client, "remote_task_id", "") or "未知",
                    )
                raise
        finally:
            # 无论正常结束、超时还是取消，都把捕获到的标识转出——超时与取消同样
            # 需要它：那两条路径下远端任务仍在，认领与级联取消都要用。
            captured = getattr(client, "remote_task_id", "") or ""
            self._last_remote_task_id = captured
            # **一知道就通知观察者**（对齐上游同名接口的 MUST）。读属性的形态在并发下
            # 会被后一次调用覆盖，回调随调用发生、天然无此问题。
            if captured and on_remote_task_id is not None:
                try:
                    on_remote_task_id(captured)
                except Exception:  # noqa: BLE001  观察者出错不该让调用失败
                    _logger.warning("远端标识观察者抛出异常，标识未能转出", exc_info=True)
            # 置假而非清空：即使本收尾块在另一个上下文里跑，改的也是同一个可变对象，
            # 泄漏在别处的那份登记随之失效。
            active_flag[0] = False
            self._active = False

    async def get_task_payload(
        self, agent_id: str, task_id: str,
    ) -> Optional[dict]:
        """按远端任务标识查完整结果，返回回调载荷形态的 dict（详设 §4.3 回查补齐）。

        返回 None 表示任务不存在或仍在非终态；抛异常表示传输层失败。
        """
        entry = self.directory.get(agent_id)
        if entry is None or not entry.available:
            raise ValueError(f"远端 {agent_id} 不可用，无法回查")
        ep = self._config.endpoint(agent_id)
        timeout_s = ep.timeout_s if ep else DEFAULT_REMOTE_TIMEOUT_S
        client = self.client_factory(entry.url)
        try:
            return await asyncio.wait_for(
                client.get_task_payload(task_id), timeout=timeout_s,
            )
        except asyncio.TimeoutError:
            raise ConnectionError(
                f"回查超时：目标={agent_id} 远端任务={task_id} 超时窗={timeout_s}s"
            ) from None
        except TaskNotFoundError:
            # **按类型认**（照上游 `RuntimeBusEventConsumer` 的 `catch (TaskNotFoundError missing)`）：
            # 按类名字符串比，同名的别的异常也会被吞成「任务不存在」，协议库改名或包装时又静默走错分支。
            # 类型取自同包的 `resilient_stream`——本模块不直接导入协议库，协议库类型集中在那里。
            return None
