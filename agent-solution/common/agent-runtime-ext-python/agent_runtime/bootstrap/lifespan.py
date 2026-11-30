# coding: utf-8

"""runtime 装配面：宿主生命周期钩子——处理器启停、在途排水、关停顺序。

## 归属

`agent-runtime` 是**嵌入宿主进程的 SDK**，不得擅自起后台线程或事件循环任务——那会绕过
宿主的生命周期治理（关停顺序、排水、信号处理都在宿主手里）。所以本钩子是 **opt-in**：
宿主不挂载，runtime 一个任务都不起。

`asyncio` 只出现在本层与 adapter 层；domain 与 ports 不引入任何调度设施。

## 本模块不做过期回收

Task 快照的回收由 Redis 按写入时的统一过期时间执行，runtime 侧无清扫器、无周期任务
（数据架构视图 §6 关键决策第 1 条：不设等待截止、主动清扫器、清扫领取键）。
本模块只负责关停时把在途工作收束干净。
"""
from __future__ import annotations

import asyncio
import logging
from contextlib import asynccontextmanager
from typing import Any, AsyncIterator

from agent_runtime.bootstrap.contract_check import require
from agent_runtime.bootstrap.readiness import RuntimeReadiness
from agent_runtime.ports.handler import AgentHandler

_logger = logging.getLogger(__name__)

#: 关停排水的默认宽限期。配置项 `runtime.lifecycle.shutdown_timeout_s`。
#:
#: 取 30 秒而非上位写的 10 秒，是**已裁定**的：上位设计与对标实现在此不一致
#: （L1 物理视图写 10 秒，对标的生命周期配置为 30000 毫秒），按门禁 T1
#: 「上位内部不一致时查 Java 实现、有则遵从」取实现值。见裁定台账「关停宽限取值取实现值」。
#:
#: **改小则排水形同虚设**。改大方向的风险由宿主承接而非在此压低取值——
#: 宿主义务 H-LIFE-3 明写「K8s 的 `terminationGracePeriodSeconds` 应不小于此值」。
DEFAULT_DRAIN_GRACE_S = 30.0

#: 初始化钩子失败时是否终止启动（`runtime.lifecycle.init_fail_fast`）。
#: **默认真**：装配失败带进运行期，服务会以「看起来正常、实则少了资源」的状态对外，
#: 那比起不来更难排查。降级启动是显式选择，不是兜底。
DEFAULT_INIT_FAIL_FAST = True


class _Drain(dict):
    """排水登记簿：在途执行在此挂号，关停时按 §9.3 的四步收束。

    **继承 dict 是协议要求，不是风格选择**：ASGI lifespan 里 yield 出的值会被 Starlette
    当作 `scope["state"]` 用（`routing.py` 直接对它做 `dict(...)`），非映射类型会以
    `TypeError: '_Drain' object is not iterable` 打断整个 app 启动。
    宿主既可以 `rt.track(...)`，也可以照常把它当 lifespan state 读写。

    宿主/adapter 用 `rt.track(task)` 把在途 asyncio Task 挂上来。不挂号的任务
    runtime 看不见，也就无从等待——这一点写进宿主义务而不是靠猜。沿革见台账 NAR-0602。
    """

    def __init__(self) -> None:
        # **显式调父类**：本类继承 `dict`（协议要求，见类文档），
        # 不调 `dict.__init__` 会被判 G.CLS.01。
        super().__init__()
        self._inflight: set[asyncio.Task] = set()
        self.timed_out = False
        self.timed_out_count = 0

    def track(self, task: asyncio.Task) -> asyncio.Task:
        self._inflight.add(task)
        task.add_done_callback(self._inflight.discard)
        return task

    async def drain(self, grace_s: float) -> None:
        """§9.3 ②③：宽限内等在途收束；超时取消剩余并**如实上报**。

        不静默丢——`timed_out` 标志与 `timed_out_count` 是给调用方与日志的确定性读数。

        本方法**不写 Task 状态、也不向客户端下发任何帧**：它只取消 asyncio Task、
        置标志计数、打 error 日志。设计侧 §9.3 同样只承诺「取消并如实上报」，**不承诺**
        下发 error 帧或写 FAILED；上游 Java 版 L1 physical.md §5.4 亦只承诺 shutdownNow()
        强停，无此二者。沿革见台账 NAR-0603。
        """
        pending = {task for task in self._inflight if not task.done()}
        if not pending:
            return                       # 无在途不空等满宽限
        _, still = await asyncio.wait(pending, timeout=grace_s)
        if not still:
            return
        self.timed_out = True
        self.timed_out_count = len(still)
        _logger.error("关停排水超时：%d 个在途执行未在 %.1fs 宽限内收束，已取消（不写 Task 终态、不下发帧）",
                      len(still), grace_s)
        for task in still:
            #: 取消后的清理里抛出的异常要有人取回，否则循环记「Task exception was never retrieved」（镜像检视
            #: 2026-10-27 实测）；放弃等待、之后才结束的任务同样由回调取回。原先 `gather(..., return_exceptions=True)`
            #: 也是取回而不记。
            task.add_done_callback(_consume_outcome)
            task.cancel()
        # **取消之后只等一个短窗口，不无限期等**：任务若在取消后的清理里继续等待（吞掉取消、等外部事件），
        # 无期限的等待会让整条关停停在这里，钩子、处理器停止、进程下线都不再执行。
        # 上游同法：`ShutdownPhaseExecutor` 取消后 `awaitDrain(1000L)`，返回值不看，照常继续关停。
        _, abandoned = await asyncio.wait(still, timeout=_CANCEL_SETTLE_S)
        if abandoned:
            _logger.error("取消后仍有 %d 个在途执行未在 %.1fs 内收束，放弃等待、继续关停",
                          len(abandoned), _CANCEL_SETTLE_S)


def _consume_outcome(task: asyncio.Task) -> None:
    """取回已结束任务的结局（异常或取消），只取不记。"""
    if not task.cancelled():
        task.exception()


async def _stop_handlers_lifo(handlers: Any) -> None:
    """§9.3 ④：LIFO 调 `handler.stop()`。

    LIFO 不是风格问题——后注册的 handler 可能依赖先注册的资源（连接池、session），
    先停后者会让前者的 stop 落在已失效的依赖上。
    单个 stop 抛异常不得阻断其余：单点失败打死整条关停链，比「这一个没停干净」严重。
    """
    for handler in reversed(list(handlers or ())):
        # **直调，不探测**：启停都是处理器端口声明过的方法。探测的形态下，
        # 方法名拼错即静默跳过——处理器从未被停过，而没有任何信号。
        # 注入物是否满足端口在入口处已校验。
        try:
            await handler.stop()
        except Exception:  # noqa: BLE001
            _logger.warning("handler.stop() 失败，继续停其余（LIFO 不中断）", exc_info=True)


async def _start_handlers(handlers: Any) -> None:
    """启动阶段按注册顺序调 `handler.start()`。

    与关停的 LIFO 相对：先注册的先启动，后注册的可能依赖它的资源。

    **单个 start 抛出即中止启动**，与 stop 的「失败不阻断」相反——启动失败意味着该
    处理器不可用，带病进入流量比启动失败严重得多；而关停时已无新流量，尽力停干净即可。
    """
    for handler in list(handlers or ()):
        # 直调，理由同关停：按名探测时方法名拼错会被静默跳过，启动钩子从未被调用过
        # 而请求照常返回成功。沿革见台账 NAR-0604。
        await handler.start()


@asynccontextmanager
async def runtime_lifespan(
    app: Any = None,
    *,
    handlers: Any = None,
    drain_grace_s: float = DEFAULT_DRAIN_GRACE_S,
    streams: Any = None,
    init_hooks: Any = None,
    init_fail_fast: bool = DEFAULT_INIT_FAIL_FAST,
    shutdown_hooks: Any = None,
    readiness: Any = None,
) -> AsyncIterator["_Drain"]:
    """宿主挂载点。ASGI lifespan 形状，也可直接当 async context manager 用。

        app = FastAPI(lifespan=partial(runtime_lifespan, handlers=(handler,)))

    `app` 位置参数只为贴合 ASGI lifespan 签名，本模块不使用它——runtime 不往宿主的
    application 对象上挂任何状态。

    参数 handlers：参与生命周期的处理器。**不传即无对象可启停**——`start()` 无人调用，
    `stop()` 也停不到任何东西。
    参数 streams：编排层的在途流登记表。**不传即排水空转**——真正的在途执行登记在
    编排层，本模块自己的任务集合看不到它们。
    参数 init_hooks：宿主的初始化钩子，按注册顺序在处理器启动**之前**执行。

    **为什么必须提供这个参数**：框架的 lifespan 与 `on_event("startup")` 互斥，组合根挂上
    lifespan 后，宿主用 `on_event` 注册的启动逻辑（如注册工作流）不再执行且不报错。
    组合根剥夺了宿主的启动能力，就必须把能力还回去。

    钩子在处理器启动之前执行，因为处理器可能依赖钩子准备好的资源（如已注册的工作流）。
    沿革见台账 NAR-0605。
    """
    # 宿主自带应用框架时这是唯一入口——不校验则方法名拼错、缺方法一律静默跳过，
    # 处理器的启停钩子从未被调用而无任何信号。沿革见台账 NAR-0606。
    for handler in list(handlers or ()):
        require(handler, AgentHandler, param="handlers")
    _degraded = False

    # 就绪状态：不注入时本模块自建一个，使关停顺序与幂等在任何装配下都成立。
    # **不能省略**：省了之后「标记关停中」这一步无处落，关停顺序退化为四步。
    readiness = readiness if readiness is not None else RuntimeReadiness()
    drain = _Drain()
    # 初始化钩子按注册顺序**串行**执行；任一抛出时按 `init_fail_fast` 决定去留
    # （Feat-Func-000b §4.2.2）。**串行不是保守选择**：后一个钩子可能依赖前一个
    # 准备好的资源，并发执行会让这种依赖时灵时不灵。
    for hook in list(init_hooks or ()):
        try:
            await hook()
        except Exception:
            # **先置未装载，再判抛不抛**（上游同序：`InitPhaseExecutor.java` 的 `run`
            # 的 catch 内先 `markAgentLoaded(false)` 再判 `isInitFailFast()`）。
            #
            # 不置的后果在重入时现形：`readiness` 由装配处经 partial 绑定，
            # 该 app 的每一次生命周期共用同一实例。启动失败抛出之后那个实例上
            # 还留着上一次的真——第二次进来读到「启动已失败而装载态为真」，
            # 探测照样通过。
            readiness.mark_agent_loaded(False)
            if init_fail_fast:
                # 终止启动：装配阶段的失败不该被带进运行期——那会让服务以
                # 「看起来正常、实则少了资源」的状态对外提供服务。
                _logger.error("初始化钩子失败，按配置终止启动", exc_info=True)
                raise
            # 降级启动：记录后继续。**留痕是这条路径的全部价值**——
            # 没有日志的降级等于静默吞掉，运行期无从知道少了什么。
            _degraded = True
            _logger.error(
                "初始化钩子失败，按配置降级启动（该钩子准备的资源不可用）", exc_info=True
            )
    await _start_handlers(handlers)
    # **装载态按事实判，不是启动到这里就算装载成功**（宿主义务 H-LIFE-1B）。
    #
    # 降级启动的意思是「进程活着但不接活」：初始化钩子失败而快速失败关着时，
    # 那个钩子准备的资源不可用。此时报装载成功，宿主探测就会通过、
    # 编排系统把流量继续打进来——**而没有任何告警**：进程活着、探测通过、
    # 日志里只有一条几小时前的 error。
    #
    # 一个处理器都没有时同理：runtime 接不了任何活，报就绪等于骗编排系统。
    #
    # 上游同法（InitPhaseExecutor.java 的 run）：处理器为空置假、
    # 装载成功置真、装载失败置假并告警。
    _loaded = bool(list(handlers or ())) and not _degraded
    readiness.mark_agent_loaded(_loaded)
    if not _loaded:
        _logger.warning(
            "启动完成但 Agent 未装载（降级=%s，处理器数=%d）——"
            "就绪探测将返回未装载，编排系统不应把流量打进来",
            _degraded, len(list(handlers or ())),
        )
    try:
        yield drain
    finally:
        # §9.3 的关停顺序，五步且不可调换：
        # ① 标记关停中 → ② 排空在途 → ③ 关停钩子 → ④ 停止处理器 → ⑤ 标记进程下线。
        #
        # ①必须在排空之前：它让两个就绪读数同时转假，平台据此停止投新流量。
        # 顺序颠倒会让排空期间仍有新请求进来，排水永远收敛不了。
        #
        # ⑤必须在最后：进程下线是给存活探测看的，早于排空完成会让平台
        # 在在途请求还没跑完时就重启本副本。
        #
        # 本版不设关停幂等标志：详设 §4.2.3 那条幂等要防的是「关停被信号与应用钩子
        # 同时触发」，而本版关停只有一个触发点——宿主生命周期退出时的这个 `finally`。
        # 跨调用存活的标志还会让第二个生命周期启动了处理器却不再停它，造成资源泄漏。
        #
        # 加第二条触发路径（信号处理器、宿主可调的关停方法）时必须一并加回幂等标志：
        # 重复触发时跳过、不重跑排水与钩子（停止通常不是幂等的），且标志随每次启动重置。
        # - 用条件包住而不是提前返回：`finally` 块里的 `return` 会吞掉正在传播的异常。
        # - 判本流程自己的已关停标志，不判就绪状态的关停中标志（详设 §4.2.3：两者不可合并）。
        # - 合并的后果：宿主按宿主义务 H-LIFE-2 先让探针翻假、再进排水时，五步会被误判为
        #   已跑过而全部静默跳过，资源不被释放。沿革见台账 NAR-0607。
        readiness.mark_shutting_down()                   # ①
        await drain.drain(drain_grace_s)                 # ② 等本模块登记的在途任务
        await _drain_streams(streams, drain_grace_s)     # ② 等编排层登记的在途流
        await _run_shutdown_hooks(shutdown_hooks)        # ③ 宿主的关停钩子
        await _stop_handlers_lifo(handlers)              # ④ LIFO stop
        readiness.mark_process_down()                    # ⑤


async def _run_shutdown_hooks(hooks: Any) -> None:
    """按注册的**逆序**执行关停钩子，**逐个隔离失败**。

    逆序同 `_stop_handlers_lifo` 的理由：后注册的钩子往往依赖先注册的资源，先关基础资源会让依赖它的
    刷写与清理落在已关闭的资源上。上游同法：`ShutdownPhaseExecutor` 执行前 `Collections.reverse(shutdownHooks)`。

    **一个钩子抛出不得影响其余**：关停阶段的钩子各自释放不同资源，
    因为第二个失败就跳过第三个，会留下真正的资源泄漏。这与初始化阶段相反——
    那里的失败要中断（资源没准备好就不该对外服务），这里的失败要继续（尽可能多释放）。
    """
    for hook in reversed(list(hooks or ())):
        try:
            await hook()
        except Exception:  # noqa: BLE001  隔离失败正是本函数的职责
            _logger.error("关停钩子失败，继续执行其余钩子", exc_info=True)


async def _drain_streams(streams: Any, grace_s: float) -> None:
    """对编排层的在途流登记表做排水：宽限期内**只等不断**，超时才全量取消。

    顺序不可调换（权威的关停顺序）：宽限期内中断在途执行，等于把「优雅关停」变成
    「立即强停」，而该策略的目的正是保护正在跑的执行。
    """
    if streams is None:
        return
    active = getattr(streams, "active_count", None)
    if active is None or active() == 0:
        return
    drained = await streams.await_drain(grace_s)
    if drained:
        return
    remaining = streams.cancel_all()
    _logger.error(
        "关停排水超时：%d 条在途流未在 %.1fs 宽限内收束，已全量取消"
        "（不写 Task 终态、不下发帧）", remaining, grace_s,
    )

    # **取消之后再等一个短窗口**（上游同法：`ShutdownPhaseExecutor.java` 的 `drainActiveStreams`
    # 的 `cancelAll(); awaitDrain(1000L);`）。
    #
    # `cancel_all()` 只置句柄上的标志——在途流要到下一轮检查到它才收尾并注销。
    # 不等这一下就直接进关停钩子，那些流仍在事件循环里跑，
    # 而钩子可能正在关它们要用的连接池：**对外表现是关停期偶发的连接错误，
    # 而它与关停顺序的关系不看代码根本推不出来**。
    #
    # 这个窗口固定取小值：它等的是「取消标志被看到」这一步，不是执行本身。
    settled = await streams.await_drain(_CANCEL_SETTLE_S)
    if not settled:
        _logger.warning(
            "取消后仍有在途流未在 %.1fs 内收束——关停钩子将在它们之前执行",
            _CANCEL_SETTLE_S,
        )


#: 取消之后等待在途流收束的短窗口（秒）。等的是「取消标志被看到」这一步，
#: 不是执行本身，故固定取小值。上游同位取 1 秒。
_CANCEL_SETTLE_S = 1.0

__all__ = ["runtime_lifespan", "DEFAULT_DRAIN_GRACE_S"]
