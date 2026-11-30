# coding: utf-8

"""composition root：装配自定义 REST 应用（RestChannel + ServeOrchestrator + Handler → FastAPI）。

洋葱最外层组装点：把各层实例接起来。handler 由调用方注入（bootstrap 真实接 agent-core
Runner 的 Handler，测试注入 stub）。channel 默认内建 MobileBankChannel。
"""
from __future__ import annotations

import logging
from functools import partial
from typing import Any, Optional

from fastapi import FastAPI

from agent_runtime.adapters.inbound.rest.channel import RestChannel
from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.adapters.inbound.rest.router import (
    build_active_task_router,
    build_rest_router,
)
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.bootstrap.config.guardrail_wiring import (
    attach_guardrail,
    build_guardrail_wiring,
    require_guardrail_orchestrator,
)
from agent_runtime.bootstrap.contract_check import ContractViolation, require
from agent_runtime.bootstrap.lifespan import DEFAULT_DRAIN_GRACE_S, runtime_lifespan
from agent_runtime.bootstrap.readiness import ReadinessView, RuntimeReadiness
from agent_runtime.ports.handler import AgentHandler
from agent_runtime.ports.session import SessionRequestStore
from agent_runtime.ports.task_admission import ActiveTaskTracker, TaskAdmissionGate

_logger = logging.getLogger(__name__)


def create_rest_app(
    handler: AgentHandler,
    *,
    channel: Optional[RestChannel] = None,
    init_hooks: Any = None,
    #: 宿主的关停钩子（LIFO 执行，在轨迹 provider 与批二刷写之后）。
    shutdown_hooks: Any = None,
    session_store: Any = None,
    # 与标准协议入口**共用**的编排器（权威 `CL-d97028854c2a`、`:208`）。
    # 同进程同时起两条入口的宿主必须注入它——取 `create_a2a_app` 产出应用的
    # `app.state.orchestrator`；只起本入口的宿主若要远端委派，自行构造
    # `ServeOrchestrator(handler, batch_runner=...)` 注入。见下方 docstring。
    orchestrator: Optional[ServeOrchestrator] = None,
    #: 任务存储。注入即让本入口的续接状态**复用标准 Task**（权威 `CL-81951e981550`）；
    #: 未注入则退回入口自持的登记表并在装配期告警。
    #: 同进程同时起两条入口的宿主应传**协议入口用的那一个**——共用才谈得上「不共享私有状态」。
    task_store: Optional[Any] = None,
    # 关停排水的宽限期（`runtime.lifecycle.shutdown_timeout_s`，Feat-Func-000b §6.2）。
    # 与标准协议入口同一个配置项——两条入口的关停行为必须一致。
    shutdown_timeout_s: float = DEFAULT_DRAIN_GRACE_S,
    #: 任务级准入闸（Feat-DFX-002b 准入控制）。未注入即不设上限（同"不接部署"与
    #: "接了但 max_concurrent_tasks=-1"两种形态一致）。与标准协议入口
    #: **应共用同一个实例**——各自持有互不知情的准入闸，并发上限会变成
    #: "两条入口分别各有一个上限"而不是"整实例一个上限"。
    admission: Optional[TaskAdmissionGate] = None,
    #: 活跃任务查询（Feat-DFX-002b 活跃任务查询）。未注入即 `GET /v1/current_active_tasks`
    #: 按权威契约"ext 模块未加载"分支应答（200、空列表）。与标准协议入口
    #: **应共用同一个实例**，理由同 `admission`：各自持有互不知情的跟踪器，
    #: 会让"整实例的活跃任务视图"分裂成两条入口各自一半。
    active_task_query: Optional[ActiveTaskTracker] = None,
    #: 轨迹装配件（DFX-001 批一）。**显式注入优先**：同进程同时起两条入口的宿主
    #: 应传 `create_a2a_app` 产出应用的 `app.state.trajectory`——两条入口共用
    #: 同一棵轨迹树与同一个 provider（各建一个会产两份 BatchSpanProcessor）。
    #: 不传则按 `config` 的 `openjiuwen.service.otel.*` 段自行装配；
    #: 两者都不给即无轨迹（默认关闭，零行为零开销）。
    trajectory: Optional[Any] = None,
    #: 批二全链路与审计装配件（DFX-001 trajectory.link.*）。**显式注入优先**：
    #: 同进程起两条入口的宿主传 A2A 侧装配出的同一个（共用一份执行树/审计存储
    #: 与同一个后台刷写任务）。不传则按 `config` 的 `trajectory.link.*` 段自行装配
    #: （需 `redis`）；两者都不给即批二关闭。
    trajectory_link: Optional[Any] = None,
    #: 批二装配用的 Redis 客户端（仅当未显式注入 trajectory_link 时消费）。
    redis: Optional[Any] = None,
    #: 批二审计查询端点是否挂入（默认不挂；鉴权归宿主运维面）。
    expose_trajectory_manage: bool = False,
    #: 管理端点的租户证实钩子（`(request) -> str`，宿主按认证身份实现）——
    #: 注入后门禁以证实值为准；不注入保持声明-比对口径（manage_routes 模块说明）。
    trajectory_manage_tenant_of: Optional[Any] = None,
    #: 整份运行时配置（含 `otel` 段）。SDK 不自己读配置文件——读不读、去哪读归宿主。
    config: Optional[Any] = None,
    #: 护栏审计的落地实现（DFX-003 §4.9.6）。与标准协议入口同名同义：优先于扩展点配置，
    #: 最后缺省。**只在本入口自建编排器时使用**——注入外部编排器时护栏归建它的一方。
    guardrail_audit_sink: Optional[Any] = None,
) -> FastAPI:
    """自定义 REST 入口的组合根。

    **挂生命周期**：本工厂与标准协议入口经同一个 lifespan，`handler.start()` 在启动时被调用，
    关停时排水并停处理器，两条入口的生命周期行为才一致。

    **参数 orchestrator：执行链路归一的接法**。权威 `CL-d97028854c2a` 与 `:208` 要求本入口
    复用标准 Agent 执行链路、不得形成私有执行路径。注入即与标准入口共用同一个编排器，
    同一 handler 同一输入在两条入口上的远端委派行为一致。

    不注入才按 handler 自建——自建那份**没有批次执行件**，远端委派会直接得到
    `REMOTE_ORCHESTRATION_NOT_CONFIGURED` 错误块，因此只适用于不发远端委派的装配。
    沿革见台账 NAR-0621。
    """
    # 装配期契约校验，理由同 A2A 装配：宿主是外部代码，放行会把故障推迟到请求期。
    require(handler, AgentHandler, param="handler")
    require(session_store, SessionRequestStore, param="session_store")
    # 通道是对外错误信封与请求解析的产出方——注入一个不满足它的对象时，
    # 故障要到第一个请求打进来才现形，而对外只有一个通用内部错误码。
    require(channel, RestChannel, param="channel")

    # 编排器是**我方应用层的具体类**，不在端口面内——按类校验，不套端口那套逐成员判定。
    # 那套判定的依据是「成员是不是实现方自己提供的」，拿它去判一个真正的编排器实例，
    # 会因为成员正是该类提供的而**把合法注入物判成非法**。
    if orchestrator is not None and not isinstance(orchestrator, ServeOrchestrator):
        raise ContractViolation(
            f"参数 `orchestrator` 的注入物 {type(orchestrator).__name__} 不是编排器"
            f"（{ServeOrchestrator.__name__}）。本参数的用途是与标准协议入口共用同一个"
            f"执行链路实例，替身在此无意义。"
        )

    channel = channel if channel is not None else MobileBankChannel()
    # ── 工具安全护栏（DFX-003 §4.4、§4.2.5）──
    #
    # 两种形态，护栏归**建编排器的一方**：
    # ① 自建编排器：本入口做 wiring 与 attach，并把受理件交给它；
    # ② 外部注入编排器（同进程同时起两条入口时，宿主取 A2A 入口的
    #    `app.state.orchestrator`）：**不建 wiring**——同一个 handler 只由建编排器的
    #    那个入口装一次；此时只做生产边界校验，启用护栏而编排器没有受理实现就启动失败。
    #
    # `task_store_present` 是**这一入口的真实事实**：没有任务存储时既没有 Task 可迁、
    # 也没有待决清单，护栏启用后连确认的挂起都无处记录，故启动失败（详设 §4.2.5）。
    if orchestrator is None:
        guardrail_wiring = build_guardrail_wiring(
            config,
            audit_sink=guardrail_audit_sink,
            task_store_present=task_store is not None,
        )
        attach_guardrail(handler, guardrail_wiring)
        orchestrator = ServeOrchestrator(
            handler, confirmation_handoff=guardrail_wiring.confirmation_handoff
        )
    require_guardrail_orchestrator(config, orchestrator)

    # 轨迹能力装配（DFX-001 批一）。显式注入优先，否则按配置段装配，默认关闭。
    from agent_runtime.bootstrap.trajectory import (  # noqa: PLC0415
        maybe_assemble,
        maybe_assemble_link,
    )

    _trajectory = trajectory if trajectory is not None else maybe_assemble(config)
    if _trajectory is not None:
        _setter = getattr(handler, "set_trajectory", None)
        if callable(_setter):
            _setter(_trajectory)
        else:
            _logger.warning(
                "OTel 已装配但 handler 无 set_trajectory 入口（%s）——框架内轨迹不生效",
                type(handler).__name__,
            )

    # 响应元数据提供者（Feat-Func-001b §6.3）：自定义 REST 工厂**不注入**提供者。
    # 部署配置了提供者却只装配本入口时，装配期给出警告——REST 无 A2A 入口、响应元数据不会
    # 导出；不注入，使 REST-only 部署既不白跑宿主代码，也不会被提供者的异常拖失败。
    # **判据是配置键非空即警告（用例 37）**：直读配置键、不解析——配置了名但实现未装时
    # resolve_extension 会抛，REST 不消费提供者、不该为其拼写错误付启动失败。
    _rm_section = getattr(getattr(config, "extensions", None) or {}, "get", lambda *_: None)(
        "response_metadata_provider"
    )
    _rm_impl = getattr(_rm_section, "impl", "") if _rm_section is not None else ""
    if _rm_impl:
        _logger.warning(
            "响应元数据提供者已配置，但本应用没有 A2A 入口，响应元数据不会导出（提供者不注入）"
        )

    # **执行环境送达开关**（Feat-DFX-002b §6.2）：与标准协议入口同面、同位置
    # （`set_trajectory` 注入点之后）。缺省关闭时连注入口都不碰（判据 V14）。
    from agent_runtime.bootstrap.agentcore_wiring import inject_request_context  # noqa: PLC0415

    inject_request_context(handler, config)

    # 批二装配（X5：与标准协议入口同面）。**与批一可独立启停**。
    _link = trajectory_link if trajectory_link is not None else maybe_assemble_link(
        config, redis=redis, session_store=session_store
    )
    if _trajectory is not None and _link is not None:
        _trajectory.tool_observer = _link.audit.record_tool_call
        # cascade.turn_index（同 a2a_app 的批二装配段注释）
        from agent_runtime.adapters.outbound.trajectory.processors import (  # noqa: PLC0415
            TurnIndexSpanProcessor,
        )

        _trajectory.provider.add_span_processor(TurnIndexSpanProcessor())
    # 执行树装饰：本入口拿到的是**两条入口共用的那份存储**——A2A 侧装配时已装饰过
    # （同一 _link 注入），重复装饰会把同一次 save 采两遍。仅当存储尚未装饰时包。
    if _link is not None and task_store is not None:
        from agent_runtime.adapters.outbound.trajectory.runtree import (  # noqa: PLC0415
            RunTreeTaskStoreDecorator,
        )

        if not isinstance(task_store, RunTreeTaskStoreDecorator):
            task_store = _link.decorate_task_store(task_store)
    #: 就绪视图：**这个入口同样要导出**（宿主义务 H-LIFE-1B）。
    #: 不导出时 `runtime_lifespan` 自建一个谁也拿不到的实例，
    #: 宿主在这条入口上就无从履行「把只读视图接到探测路由」那一半。
    _readiness = RuntimeReadiness()

    async def _link_start() -> None:
        """批二启动钩：启动后台刷写任务（在事件循环内执行，由 init_hooks 调用）。"""
        if _link is not None:
            _link.start()

    app = FastAPI(
        lifespan=partial(
            runtime_lifespan,
            readiness=_readiness,
            # 本装配面不绑关停幂等载体：关停只有一个触发点（生命周期
            # 退出时的 `finally`）。跨调用存活的标志会让第二个生命周期启动了处理器
            # 却不再停它，造成资源泄漏；两个装配面（本文件与 `a2a_app.py`）同一形态。
            # 判据：`test_the_assembled_rest_app_starts_and_stops_handlers_once_per_cycle`。
            # 沿革见台账 NAR-0622。
            handlers=(handler,),
            init_hooks=(*((init_hooks or ())), *((_link_start,) if _link is not None else ())),
            streams=orchestrator.active_streams,
            drain_grace_s=shutdown_timeout_s,
            # 轨迹 provider 的停机收尾（forceFlush→shutdown）+ 批二刷空并退出。
            shutdown_hooks=(
                # **按「被依赖的先注册」排**：关停钩子按注册逆序执行（`lifespan._run_shutdown_hooks`，照上游
                # `ShutdownPhaseExecutor` 的 `Collections.reverse`）。宿主的钩子关 TaskStore 与缓存，是被依赖方，
                # 注册在最前、最后执行；内部收尾倒序注册，执行顺序为轨迹 provider → 批二刷空 → 宿主钩子，
                # 与改逆序之前一致。倒过来排时缓存先关，批二随后刷空的审计写入落不进去。
                *((shutdown_hooks or ())),  # 宿主的关停钩子随本装配一并透传（L10）
                *((_link.stop,) if _link is not None else ()),
                *((_trajectory.shutdown,) if _trajectory is not None else ()),
            ),
        )
    )
    # 会话上下文写侧的存储件（Feat-Func-004b §2.3.1.1）。**不注入即不写**——
    # 那是「宿主没配共享存储」，不是错误；南向此时读到空上下文，走既有兜底。
    app.state.readiness = ReadinessView(_readiness)

    app.include_router(
        build_rest_router(
            channel, orchestrator, session_store=session_store, task_store=task_store,
            admission=admission, active_task_query=active_task_query,
        )
    )
    # 活跃任务查询（Feat-DFX-002b 活跃任务查询）：独立路由，不论 `active_task_query` 是否
    # 注入都要挂上——未注入时它自己按"ext 模块未加载"分支应答，不是不存在。
    #
    # **必须挂在轨迹中间件那一段之前**：那一段以 `return TraceRootMiddleware(...)`
    # 收尾，路由挂在它之后就永远执行不到——而应用照常起得来、只是少一个端点。
    app.include_router(build_active_task_router(active_task_query))
    if _link is not None and expose_trajectory_manage:
        # 批二：审计查询端点（可选挂入，默认不挂；鉴权归宿主运维面）。
        from agent_runtime.adapters.inbound.trajectory.manage_routes import (  # noqa: PLC0415
            build_trajectory_manage_routes,
        )

        app.routes.extend(build_trajectory_manage_routes(
            _link.store, tenant_of=trajectory_manage_tenant_of
        ))
    if _trajectory is not None or _link is not None:
        # http.request SERVER 根 span（DFX-001 批一）——纯 ASGI 中间件套在最外层。
        # **批二单开（批一关闭）也要套**（X4）：中间件是标识归一的唯一归一点，
        # 只开 link 时缺了它，执行树/审计拿不到归一后的 trace_id。
        # 此时 tracer 用 NoOp——span non-recording，归一与载体写入照常。
        from opentelemetry import trace as _ot_trace  # noqa: PLC0415

        from agent_runtime.adapters.inbound.trajectory.middleware import (  # noqa: PLC0415
            TraceRootMiddleware,
        )

        if _trajectory is not None:
            app.state.trajectory = _trajectory
        return TraceRootMiddleware(
            app,
            tracer=_trajectory.tracer if _trajectory is not None else _ot_trace.NoOpTracer(),
            agent_name=getattr(handler, "agent_id", "") or "",
            identity_lookup=_link.identity_lookup if _link is not None else None,
        )
    return app
