"""托管入口：单进程多智能体实例托管（Feat-Func-037b 第二篇）。

`create_hosted_a2a_app` 是本特性的装配根：把实例声明（`HostedAgentDefinitions`）、
整份运行期配置与宿主给的进程共享件，装配成一个 FastAPI 应用。装配同步完成、
全有或全无（任一实例注册失败则整个进程启动失败）；装配期不启动后台任务、不开
外部连接，需要异步启停的件只进生命周期（`hosted_runtime_lifespan`）。

与 `create_a2a_app` 的关系：不扩展它，而是新增本入口。旧入口（单实例）访问托管
路径一律 404；托管入口的形参面（§2.3.1）刻意不含会被「共享给所有实例」的有状态
组件，那些组件一律由本入口按实例自建（吃作用域客户端）或按进程自建（吃原客户端）。
"""

from __future__ import annotations

import dataclasses
import inspect
import logging
import os
from functools import partial
from typing import Any, Callable, Optional, Sequence

from fastapi import FastAPI

from agent_runtime.adapters.inbound.a2a.hosted_card import HostedCardFactory
from agent_runtime.adapters.inbound.a2a.hosted_ingress import (
    HostedCatalog,
    HostedIngressResolver,
    hosted_agent_list_route,
    hosted_default_card_routes,
    hosted_instance_card_route,
    is_valid_agent_id,
)
from agent_runtime.adapters.inbound.a2a.message_size import MessageSizePrecheck
from agent_runtime.adapters.outbound.cache_redis.scoped import (
    ScopedRuntimeRedisClient,
    hosted_namespace,
)
from agent_runtime.adapters.outbound.concurrency.task_quota import (
    HostedActiveTaskAggregator,
)
from agent_runtime.application.hosted_budget import SharedRemoteBudget
from agent_runtime.bootstrap.config.hosted_card_settings import hosted_card_settings
from agent_runtime.bootstrap.config.runtime_config import (
    LifecycleConfig,
    RuntimeConfig,
)
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.bootstrap.hosted_callback import hosted_push_callback_routes
from agent_runtime.bootstrap.hosted_guard import (
    hosted_default_guard_routes,
    hosted_instance_guard_route,
)
from agent_runtime.bootstrap.hosted_task_query import hosted_active_task_route
from agent_runtime.bootstrap.instance_assembly import (
    InstanceSpec,
    ProcessShared,
    assemble_instance,
    bind_instance_trajectory,
    build_instance_components,
    push_capability_enabled,
)
from agent_runtime.bootstrap.log_correlation import install_agent_identity
from agent_runtime.bootstrap.readiness import ReadinessView, RuntimeReadiness
from agent_runtime.ports.hosting import HostedAgentDefinitions

_LOGGER = logging.getLogger(__name__)

#: 托管运行器绑定点（能力探测，不用类型判断）。
_BIND_METHOD = "bind_hosted_runner"


#: 按实例的 A2A 路径前缀（§4.4.1）；根跨度中间件据它选实例。
_HOSTED_AGENT_PATH_PREFIX = "/a2a/agents/"


def _hosted_rpc_path_matches(path: str) -> bool:
    """报文尺寸预检的匹配面（§4.4.2 B）：三条 JSON-RPC 路径。

    把单实例「等于挂载点」扩为 `/a2a`、`/a2a/` 与 `/a2a/agents/{名}`；卡片、清单、
    定向回调不在尺寸预检面（各自批次处理）。
    """
    if path in ("/a2a", "/a2a/"):
        return True
    # 只认 `/a2a/agents/{名}` 这一段（与路由模式一致）：前缀匹配会把后代路径也拉进预检面。
    rest = path[len(_HOSTED_AGENT_PATH_PREFIX):] if path.startswith(_HOSTED_AGENT_PATH_PREFIX) else ""
    return bool(rest) and "/" not in rest


def _env_service_identity() -> Optional[str]:
    """环境变量 `APP_NAME`（去首尾空白，空即无）——与存量环境桥 `service_identity` 同一读法。

    **不从 `bootstrap.legacy_compat` 导入**：该包不进发行包（`pyproject.toml` 的
    `packages.find` 排除了它），托管入口在本体里，导入它会让装好的发行包一导入托管入口就失败。
    """
    value = os.environ.get("APP_NAME")
    if value is None:
        return None
    value = value.strip()
    return value or None


def _resolve_application_name(application_name: Optional[str]) -> str:
    """应用名：显式入参优先；`None` 时取环境桥的服务身份（`APP_NAME`）；仍空白即拒。

    名字进入存储前缀，是数据作用域的一部分——空白或不可解析都意味着前缀不稳定，
    而「两个应用共用同一 Redis」又要求不同应用名，故此处拒跑而不是给默认。
    """
    name = application_name if application_name is not None else _env_service_identity()
    if name is None or not str(name).strip():
        raise ConfigError("Hosted runtime requires a stable application identity")
    return str(name)


def _check_declarations(definitions: HostedAgentDefinitions, config: RuntimeConfig) -> None:
    """装配期三项声明级校验（§4.2，晚于构建期）。

    ① 两个条目处理器都具备托管运行器绑定点且框架资源键相等 → 拒（同一 Core
    智能体对象被托管两次，其上的会话级 Rail 会对同一会话重复触发）。
    ② 处理器已启动或已绑定过托管运行器 → 拒。
    ③ `config.a2a.agents` 含未登记的键 → 拒。
    """
    # ① 框架资源键（处理器的 `agent_id`）唯一性，只约束「具备绑定点」的处理器。
    seen_resource_keys: dict[Any, str] = {}
    for entry in definitions.entries:
        handler = entry.handler
        if not callable(getattr(handler, _BIND_METHOD, None)):
            continue
        resource_key = getattr(handler, "agent_id", None)
        if resource_key is None:
            continue
        if resource_key in seen_resource_keys:
            raise ValueError(f"Core agent hosted more than once: {entry.agent_id}")
        seen_resource_keys[resource_key] = entry.agent_id
    # ② 已启动或已绑定的处理器。
    for entry in definitions.entries:
        handler = entry.handler
        if getattr(handler, "hosted_runner", None) is not None or (
            getattr(handler, "started", False) is True
        ):
            raise RuntimeError("Core handler already started or bound to a hosted runtime")
    # ③ 配置引用了未登记的实例。
    registered = {e.agent_id for e in definitions.entries}
    for configured in config.a2a.agents:
        if configured not in registered:
            raise ConfigError(
                f"Instance configuration references an unregistered agent: {configured}"
            )


def _reject_database_tier(config: RuntimeConfig) -> None:
    """配置了数据库档（`runtime_db` 启用）则装配期失败（§2.3.1，不论 `cache` 是否给出）。"""
    runtime_db = getattr(config, "runtime_db", None)
    if runtime_db is not None and getattr(runtime_db, "runtime_db_enabled", False):
        raise ConfigError(
            "Hosted runtime does not support the database task-store tier (runtime_db enabled)"
        )


def _reject_guardrail(config: RuntimeConfig) -> None:
    """护栏启用（`guardrail.enabled` 为真）则装配期失败（Feat-Func-037b T114）。

    托管入口暂不装配护栏：护栏的受理件与安装件按单实例对象图设计（Feat-DFX-003b §4.4），
    多实例共享 `Runner` 时的安装点与审计身份未定。宁可启动失败，也不静默以无护栏运行。
    未启用时各实例的编排器照旧持有「仅剥除」受理件，请求里的确认片段照常被剥除。
    """
    from agent_runtime.bootstrap.config.guardrail_wiring import (
        is_guardrail_enabled,  # noqa: PLC0415
    )

    if is_guardrail_enabled(config):
        raise ConfigError(
            "Hosted runtime does not support the tool guardrail yet (guardrail.enabled is true)"
        )


def _build_process_shared(
    config: RuntimeConfig,
    *,
    cache: Optional[Any],
    task_store_ttl: Optional[Any],
    push_http_client: Optional[Any],
    webhook_settings: Optional[Any],
    push_callback_authorizer: Optional[Any],
    remote_http_client: Optional[Any],
    security: Optional[Any],
    execution_wait_s: float,
    consume_wait_s: float,
    max_message_bytes: Optional[int],
) -> ProcessShared:
    """进程级共享件（§4.3.3 右列）：准入闸、预算、批一轨迹装配、就绪视图、HTTP 客户端。"""
    from agent_runtime.bootstrap.concurrency_wiring import build_task_concurrency
    from agent_runtime.bootstrap.trajectory import maybe_assemble

    # 准入闸吃**原**客户端（槽位池是整个 Redis 库共享，本就天然跨实例，§4.7.1）。
    admission, _global_tracker = build_task_concurrency(config, cache)
    # 进程级远端委派预算（§4.7.2）：三参数取 `a2a.remote-invocation`。
    ri = getattr(config.a2a, "remote_invocation", None)
    remote_budget = (
        SharedRemoteBudget(
            max_concurrency=getattr(ri, "max_concurrency", 16),
            max_queue_size=getattr(ri, "max_queue_size", 256),
            queue_timeout_s=getattr(ri, "queue_timeout_seconds", 30),
        )
        if ri is not None
        else None
    )
    # 批一轨迹装配：进程一份（§4.9，框架类级注册表只注册一次）。
    trajectory = maybe_assemble(config)
    # 就绪视图：进程一份。
    readiness = RuntimeReadiness()
    # max_message_bytes 缺省取配置。
    resolved_max_bytes = max_message_bytes
    if resolved_max_bytes is None:
        a2a_cfg = getattr(config, "a2a", None)
        resolved_max_bytes = getattr(a2a_cfg, "max_message_bytes", None) if a2a_cfg else None
    return ProcessShared(
        config=config,
        readiness=readiness,
        admission=admission,
        trajectory=trajectory,
        remote_budget=remote_budget,
        remote_http_client=remote_http_client,
        security=security,
        push_http_client=push_http_client,
        webhook_settings=webhook_settings,
        task_store_ttl=task_store_ttl,
        execution_wait_s=execution_wait_s,
        consume_wait_s=consume_wait_s,
        max_message_bytes=resolved_max_bytes,
        push_callback_authorizer=push_callback_authorizer,
    )


def _prepare_shared_lifecycles(
    shared_lifecycles: Sequence[Any], definitions: HostedAgentDefinitions, resolved_name: str
) -> list[Any]:
    """补齐共享生命周期件并在装配期逐个 prepare，返回最终清单。

    **内置的共享运行器件**（§2.3.1 形参表 `shared_lifecycles` 行「内置的 `SharedRunnerLifecycle`
    不需要宿主传入」，照 Java 内置的 `CoreRunnerLifecycleCoordinator`）：有处理器具备托管运行器
    绑定点、宿主又没给时补一份，排在最前；缺了它每个处理器各自启动一次 `Runner`（T76）。
    技能中心协调器从各代理收集，同一个对象只并入一次；宿主已自行登记的不重复。
    """
    from agent_runtime.bootstrap.hosted_lifespan import SharedRunnerLifecycle

    shared_lifecycles = list(shared_lifecycles or ())
    if not any(isinstance(_x, SharedRunnerLifecycle) for _x in shared_lifecycles) and any(
        callable(getattr(_entry.handler, "bind_hosted_runner", None)) for _entry in definitions.entries
    ):
        shared_lifecycles.insert(0, SharedRunnerLifecycle())
    for _entry in definitions.entries:
        _hand_over = getattr(_entry.handler, "hand_over_coordinator", None)
        _coord = _hand_over() if callable(_hand_over) else None
        if _coord is not None and all(_coord is not _x for _x in shared_lifecycles):
            shared_lifecycles.append(_coord)
    for _sl in shared_lifecycles:
        _prepare = getattr(_sl, "prepare", None)
        if callable(_prepare):
            _prepare(resolved_name, definitions)
    return shared_lifecycles


def _roll_back_assembled(instances: Sequence[Any]) -> None:
    """装配中途失败：已装配实例的同步清理动作逆序执行，逐个隔离失败（照 Java `HostedRuntimeAssembler.cleanup`）。"""
    for inst in reversed(instances):
        for action in reversed(list(inst.cleanup)):
            try:
                outcome = action()
                if inspect.iscoroutine(outcome):
                    outcome.close()
            except Exception as cleanup_exc:  # noqa: BLE001  隔离清理失败，原异常照旧上抛
                _LOGGER.error(
                    "Hosted assembly rollback cleanup failed type=%s",
                    type(cleanup_exc).__name__,
                )


def _export_app_state(
    app: FastAPI, default_instance: Any, *, instances: Sequence[Any], shared: Any, catalog: Any,
    lifecycle_settings: dict[str, Any],
) -> None:
    """`app.state` 导出：默认实例五项、进程级三项、托管两项。"""
    app.state.agent_card = default_instance.card
    app.state.execution_handler = default_instance.request_handler
    app.state.orchestrator = default_instance.orchestrator
    app.state.request_handler = default_instance.guarded_dispatch
    app.state.task_store = default_instance.task_store
    app.state.readiness = ReadinessView(shared.readiness)
    app.state.runtime_lifecycle_settings = lifecycle_settings
    if shared.trajectory is not None:
        app.state.trajectory = shared.trajectory
    app.state.hosted_catalog = catalog
    app.state.hosted_instances = {i.agent_id: i for i in instances}


def _mount_trajectory_manage(
    app: FastAPI, default_instance: Any, instances_by_id: dict[str, Any],
    tenant_of: Optional[Callable[..., str]],
) -> None:
    """轨迹管理端点：默认实例的存储作缺省，`agentId` 选中对应实例的存储；实例没开批二链路即视为未知名。"""
    from agent_runtime.adapters.inbound.trajectory.manage_routes import (  # noqa: PLC0415
        build_trajectory_manage_routes,
    )

    def _store_by_agent(agent_id: Optional[str]) -> Any:
        inst = default_instance if agent_id is None else instances_by_id.get(agent_id)
        link = inst.trajectory_link if inst is not None else None
        return link.store if link is not None else None

    app.routes.extend(
        build_trajectory_manage_routes(
            default_instance.trajectory_link.store,
            tenant_of=tenant_of,
            resolve_store_by_agent=_store_by_agent,
        )
    )


def _wrap_trace_root(
    app: FastAPI, shared: Any, default_instance: Any, instances_by_id: dict[str, Any], resolved_name: str
) -> FastAPI:
    """套根跨度中间件，按路径选实例（C12；详设 §4.4.7）。

    `/a2a/agents/{名}` 且名字已登记用该实例；未知或非法名走进程级、代理名取应用名，不从路径
    里取名、也不伪装成默认实例；其余路径用默认实例。
    """
    from opentelemetry import trace as _ot_trace  # noqa: PLC0415

    from agent_runtime.adapters.inbound.asgi_paths import route_path  # noqa: PLC0415
    from agent_runtime.adapters.inbound.trajectory.middleware import (  # noqa: PLC0415
        TraceRootMiddleware,
    )

    def _lookup_of(inst: Any) -> Optional[Callable]:
        return inst.trajectory_link.identity_lookup if inst.trajectory_link is not None else None

    def _resolve_instance(scope: dict) -> tuple:
        path = route_path(scope)
        if path.startswith(_HOSTED_AGENT_PATH_PREFIX):
            name = path[len(_HOSTED_AGENT_PATH_PREFIX):].split("/", 1)[0]
            inst = instances_by_id.get(name) if is_valid_agent_id(name) else None
            if inst is None:
                return resolved_name, None
            return inst.agent_id, _lookup_of(inst)
        return default_instance.agent_id, _lookup_of(default_instance)

    return TraceRootMiddleware(  # type: ignore[return-value]
        app,
        tracer=shared.trajectory.tracer if shared.trajectory is not None else _ot_trace.NoOpTracer(),
        filter_path=lambda p: p.startswith(("/a2a",)),
        agent_name=resolved_name,
        resolve_instance=_resolve_instance,
    )


def create_hosted_a2a_app(
    definitions: HostedAgentDefinitions,
    *,
    config: RuntimeConfig,
    application_name: Optional[str] = None,
    cache: Optional[Any] = None,
    task_store_ttl: Optional[Any] = None,
    push_http_client: Optional[Any] = None,
    webhook_settings: Optional[Any] = None,
    push_callback_authorizer: Optional[Any] = None,
    remote_http_client: Optional[Any] = None,
    security: Optional[Any] = None,
    shared_lifecycles: Sequence[Any] = (),
    expose_trajectory_manage: bool = False,
    trajectory_manage_tenant_of: Optional[Callable[..., str]] = None,
    execution_wait_s: float = 300.0,
    consume_wait_s: float = 600.0,
    max_message_bytes: Optional[int] = None,
    init_hooks: Sequence[Callable] = (),
    shutdown_hooks: Sequence[Callable] = (),
    init_fail_fast: Optional[bool] = None,
    shutdown_timeout_s: Optional[float] = None,
) -> FastAPI:
    """装配一个托管多智能体应用（§2.3.1，20 形参：1 位置 + 19 关键字）。

    返回 `FastAPI`（开启轨迹时是包了根跨度中间件的对象，属性透传）。
    `app.state` 沿用旧模式导出：默认实例的五项绑定默认实例、进程级三项是进程对象，
    另加 `hosted_catalog` 与 `hosted_instances`（§2.3.1 返回值段）。
    """
    # —— 校验（顺序：声明级 → 应用名 → 数据库档）——
    _check_declarations(definitions, config)
    resolved_name = _resolve_application_name(application_name)
    _reject_database_tier(config)
    _reject_guardrail(config)

    # —— 进程级共享件 ——
    shared = _build_process_shared(
        config,
        cache=cache,
        task_store_ttl=task_store_ttl,
        push_http_client=push_http_client,
        webhook_settings=webhook_settings,
        push_callback_authorizer=push_callback_authorizer,
        remote_http_client=remote_http_client,
        security=security,
        execution_wait_s=execution_wait_s,
        consume_wait_s=consume_wait_s,
        max_message_bytes=max_message_bytes,
    )
    if cache is None:
        _LOGGER.warning(
            "Hosted runtime assembled without a shared Redis client — every instance "
            "falls back to an in-memory task store; state does not survive restart "
            "and instances do not share storage (development/test shape)."
        )

    # —— 生命周期参数：显式给出优先，缺省取配置 ——
    _lc = getattr(config, "lifecycle", None) or LifecycleConfig()
    _init_fail_fast = init_fail_fast if init_fail_fast is not None else _lc.init_fail_fast
    _shutdown_timeout_s = (
        shutdown_timeout_s if shutdown_timeout_s is not None else _lc.shutdown_timeout_s
    )

    # —— 逐实例预建作用域客户端、合并端点、构造部件（部件不依赖卡片）——
    # **共享件的 prepare 在装配期、组装实例之前执行**（详设 §4.6.1 时序与 §4.6.4，照 Java
    # `HostedLifecycleCoordinator.runInitPhase`：先 prepare 全部共享件，再组装各实例）：只做校验与
    # 绑定，失败抛原异常、不包装；绑定不可撤销，装配失败后同一批处理器不得复用于重试。
    # 技能中心协调器被多个代理共用时**作为共享生命周期件一次启停**（§4.6.4 表「技能中心协调器」行，
    # C18）：自动从各代理收集，同一个对象只并入一次；宿主已自行登记的不重复。
    from agent_runtime.bootstrap.remote_wiring import (
        merge_remote_endpoints,
        resolve_remote_invocation,
    )

    shared_lifecycles = _prepare_shared_lifecycles(shared_lifecycles, definitions, resolved_name)

    _global_endpoints = resolve_remote_invocation(config)[1]
    components_by_id: dict[str, Any] = {}
    merged_by_id: dict[str, tuple] = {}
    scoped_by_id: dict[str, Optional[Any]] = {}
    instances = []
    try:
        # 逐实例：作用域客户端 → 合并端点 → 部件（不需要卡片）。
        for entry in definitions.entries:
            scoped = (
                ScopedRuntimeRedisClient(cache, hosted_namespace(resolved_name, entry.agent_id))
                if cache is not None
                else None
            )
            scoped_by_id[entry.agent_id] = scoped
            override = config.a2a.agents.get(entry.agent_id)
            local_endpoints = override.remote_agents if override is not None else ()
            # 局部端点重名或半写按详设 E19 是配置错误、定位配置路径（RH-5，与 C27 同类）。
            try:
                merged = merge_remote_endpoints(_global_endpoints, local_endpoints)
            except ValueError as exc:
                raise ConfigError(f"a2a.agents.{entry.agent_id}.remote-agents: {exc}") from exc
            merged_by_id[entry.agent_id] = merged
            spec_for_components = InstanceSpec(
                agent_id=entry.agent_id,
                handler=entry.handler,
                local_agent_id=entry.agent_id,
                card=None,
                remote_endpoints=merged,
            )
            components_by_id[entry.agent_id] = build_instance_components(
                spec_for_components, shared, scoped
            )

        # —— 卡片工厂（push 判定读各实例部件；配置键 ⊆ 登记 ID 在工厂内校验）——
        def _push_capability_of(agent_id: str) -> bool:
            return push_capability_enabled(components_by_id[agent_id], shared)

        # 工厂在 adapters 层，不能依赖配置树（arch 门禁 DEP-DIRECTION）：这里把配置
        # 解成 `ports` 的 `HostedCardSettings` 再交出去。三条构造期校验仍在工厂里。
        # 构造期校验（公开地址、`json-rpc-path` 等）失败按详设 E20 抛 `ConfigError`（C27）：工厂在
        # adapters 层，不依赖装配层的错误类型，这里转一次。
        try:
            card_factory = HostedCardFactory(
                definitions, hosted_card_settings(config), _push_capability_of
            )
        except ValueError as exc:
            raise ConfigError(str(exc)) from exc
        assembly_base_url = (config.a2a_access.public_url or "").rstrip("/")

        # —— 逐实例：卡片 → 完整 spec → 装配（含属主撤销回调）——
        for entry in definitions.entries:
            card = card_factory.card(
                entry.agent_id,
                assembly_base_url,
                is_default_entry=(entry.agent_id == definitions.default_agent_id),
            )
            spec = InstanceSpec(
                agent_id=entry.agent_id,
                handler=entry.handler,
                local_agent_id=entry.agent_id,
                card=card,
                remote_endpoints=merged_by_id[entry.agent_id],
            )
            # 执行环境送达开关按实例注入（Feat-DFX-002b 工厂篇 §6.2，Feat-Func-037b T117）：
            # 注入在组装之外、与旧入口同一个函数；没有注入口的处理器记警告、装配不失败。
            from agent_runtime.bootstrap.agentcore_wiring import (
                inject_request_context,  # noqa: PLC0415
            )

            inject_request_context(entry.handler, config)
            # 框架轨迹按实例接（§4.9）；旧入口自己绑，不经这里。
            bind_instance_trajectory(spec, components_by_id[entry.agent_id])
            instance = assemble_instance(spec, components_by_id[entry.agent_id], shared)
            # 装配期同步清理件：作用域客户端若带 aclose 则登记（当前适配件无，
            # 留作前向兼容；装配期不开外部连接，故登记的都是同步动作）。
            if scoped_by_id[entry.agent_id] is not None and hasattr(
                scoped_by_id[entry.agent_id], "aclose"
            ):
                instance.cleanup.append(scoped_by_id[entry.agent_id].aclose)
            # 实例级轨迹链路的写出任务随关停收尾（C13；旧入口登记 `_link.stop` 同理）。
            if instance.trajectory_link is not None and hasattr(instance.trajectory_link, "stop"):
                instance.cleanup.append(instance.trajectory_link.stop)
            if shared.remote_budget is not None:
                # 属主撤销：本实例停止时其远端排队项以取消结算（§4.7.2 ③）。
                instance = dataclasses.replace(
                    instance,
                    budget_owner_cancel=(
                        lambda inst=instance: shared.remote_budget.cancel_owner(inst.agent_id)
                    ),
                )
            instances.append(instance)
    except Exception:
        # 第 k 个实例装配抛错：已装配的前 k-1 个实例的同步清理动作逆序执行，
        # 原异常原样传出（§4.3.2，T34）。装配期不开后台任务/外部连接，故无残留。
        # **清理异常逐个隔离、动作逆序**（照 Java `HostedRuntimeAssembler.cleanup`；C16）：清理动作
        # 自己抛错不得顶替原装配异常、也不得挡住其余清理。装配在同步上下文里，异步清理动作
        # （作用域客户端的 `aclose`）此时尚无打开的连接，关闭协程对象即可，不留未等待告警。
        _roll_back_assembled(instances)
        raise

    # —— 目录与选路件 ——
    catalog = HostedCatalog(definitions)
    resolver = HostedIngressResolver(catalog)

    # —— 活跃任务聚合查询（§4.7.3）：进程级读闸一次，各实例跟踪器按登记顺序拼接 ——
    active_task_aggregator = HostedActiveTaskAggregator(
        shared.admission, [(i.agent_id, i.tracker) for i in instances]
    )

    # —— 应用与生命周期 ——
    from agent_runtime.bootstrap.hosted_lifespan import hosted_runtime_lifespan

    app = FastAPI(
        lifespan=partial(
            hosted_runtime_lifespan,
            catalog=catalog,
            instances=instances,
            shared_lifecycles=list(shared_lifecycles or ()),
            init_hooks=list(init_hooks or ()),
            # 进程级批一轨迹关一次（C13；旧入口把 `_trajectory.shutdown` 挂在关停钩子上，同形）。
            # 放在最前：关停钩子逆序执行，它因此最后关，宿主钩子在关停期间仍可上报轨迹。
            shutdown_hooks=([shared.trajectory.shutdown] if shared.trajectory is not None else [])
            + list(shutdown_hooks or ()),
            init_fail_fast=_init_fail_fast,
            shutdown_timeout_s=_shutdown_timeout_s,
            readiness=shared.readiness,
        )
    )
    # 托管路由：实例清单、卡片（默认与按实例）、JSON-RPC 守卫（实例与默认）。
    # 定向回调、活跃任务与轨迹管理端点随各自批次接线。
    app.routes.extend(
        [
            *hosted_default_card_routes(card_factory, resolver),
            hosted_instance_card_route(card_factory, resolver),
            hosted_agent_list_route(catalog),
            hosted_instance_guard_route(catalog, shared),
            *hosted_default_guard_routes(catalog, shared),
            *hosted_push_callback_routes(
                catalog,
                {i.agent_id: i for i in instances},
                definitions.default_agent_id,
            ),
            hosted_active_task_route(catalog, active_task_aggregator),
        ]
    )

    # 请求体整体大小预检（Func-036 §2.2 步骤 1）：Content-Length 缺失或超上限回
    # 413，先于 JSON 解析与守卫。托管无旧准入中间件，本条直接最外层。
    app.add_middleware(
        MessageSizePrecheck,
        mount_path="/a2a",
        max_message_bytes=shared.max_message_bytes,
        path_matches=_hosted_rpc_path_matches,
    )

    # —— app.state 导出（默认实例五项 + 进程级三项 + 托管两项）——
    default_id = definitions.default_agent_id
    default_instance = next(i for i in instances if i.agent_id == default_id)
    _export_app_state(
        app, default_instance, instances=instances, shared=shared, catalog=catalog,
        lifecycle_settings={"init_fail_fast": _init_fail_fast, "shutdown_timeout_s": _shutdown_timeout_s},
    )

    # 轨迹管理端点（C11；详设 §4.9「既有轨迹查询的可选 agentId 选中对应实例」）：默认实例的
    # 存储作缺省，`agentId` 选中对应实例的存储；实例没开批二链路即视为未知名（404）。
    instances_by_id = {i.agent_id: i for i in instances}
    if expose_trajectory_manage and default_instance.trajectory_link is not None:
        _mount_trajectory_manage(app, default_instance, instances_by_id, trajectory_manage_tenant_of)

    # 日志关联：进程级常量落一次（幂等）。
    install_agent_identity(resolved_name)

    # **根跨度中间件按路径选实例**（C12；详设 §4.4.7）：任一批轨迹开启即套（与旧入口同条件）。
    # `/a2a/agents/{名}` 且名字已登记用该实例；未知或非法名走进程级、代理名取应用名，不从路径
    # 里取名、也不伪装成默认实例；其余路径用默认实例。
    if shared.trajectory is not None or any(i.trajectory_link is not None for i in instances):
        return _wrap_trace_root(app, shared, default_instance, instances_by_id, resolved_name)
    return app


__all__ = ["create_hosted_a2a_app"]
